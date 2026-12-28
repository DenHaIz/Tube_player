package com.tube.player.account

import com.grack.nanojson.JsonArray
import com.grack.nanojson.JsonObject
import com.grack.nanojson.JsonParser
import com.grack.nanojson.JsonWriter
import com.tube.player.adblock.AdBlock
import com.tube.player.net.Http
import com.tube.player.net.limitedString
import com.tube.player.youtube.ChannelItem
import com.tube.player.youtube.FeedItem
import com.tube.player.youtube.toFeedItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.localization.TimeAgoPatternsManager
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
import org.schabi.newpipe.extractor.services.youtube.extractors.YoutubeChannelInfoItemExtractor
import org.schabi.newpipe.extractor.services.youtube.extractors.YoutubeStreamInfoItemExtractor
import org.schabi.newpipe.extractor.services.youtube.extractors.YoutubeStreamInfoItemLockupExtractor
import org.schabi.newpipe.extractor.stream.StreamInfoItemExtractor
import org.schabi.newpipe.extractor.stream.StreamInfoItemsCollector

/**
 * Запросы InnerTube от имени аккаунта (клиент WEB, как сайт youtube.com и Metrolist/InnerTune):
 * cookie youtube.com + `Authorization: SAPISIDHASH`. Нужны только для того, что требует входа:
 * рекомендации, лента подписок, список подписок, лайки. Ответ разбирается готовыми экстракторами NewPipe,
 * реклама и промо из выдачи выбрасываются.
 */
class InnerTube(private val client: () -> OkHttpClient, private val account: () -> Account?) {

    class NotSignedIn : IllegalStateException("not signed in")

    /**
     * Рекомендации аккаунта (главная youtube.com): первая страница (`token` = null) или следующая — по токену
     * из `continuationItemRenderer` предыдущей. Вторым — токен следующей страницы (null — конец).
     */
    suspend fun homePage(token: String? = null): Pair<List<FeedItem>, String?> {
        val root = if (token == null) browse("FEwhat_to_watch") else post("browse", JsonObject.builder().value("continuation", token).done())
        return items(root) to continuation(root)
    }

    /** Лента подписок аккаунта. */
    suspend fun subscriptionsFeed(): List<FeedItem> = items(browse("FEsubscriptions"))

    /** Каналы, на которые подписан аккаунт, — для импорта в локальные подписки. */
    suspend fun subscribedChannels(): List<ChannelItem> {
        val root = browse("FEchannels")
        val found = ArrayList<ChannelItem>()
        walk(root) { key, value ->
            if (key == "channelRenderer") {
                runCatching { YoutubeChannelInfoItemExtractor(value) }.getOrNull()?.let { e ->
                    runCatching { ChannelItem(e.url, e.name, e.thumbnails.firstOrNull()?.url?.let { if (it.startsWith("//")) "https:$it" else it }, e.subscriberCount) }
                        .getOrNull()?.let(found::add)
                }
                false
            } else {
                true
            }
        }
        return found.distinctBy { it.url }
    }

    /** Имя и аватар для экрана аккаунта. */
    suspend fun accountInfo(): Triple<String?, String?, String?> {
        val root = post("account/account_menu", JsonObject())
        var name: String? = null
        var handle: String? = null
        var avatar: String? = null
        walk(root) { key, value ->
            if (key == "activeAccountHeaderRenderer") {
                name = YoutubeParsingHelper.getTextFromObject(value.getObject("accountName"))
                handle = YoutubeParsingHelper.getTextFromObject(value.getObject("channelHandle"))
                avatar = value.getObject("accountPhoto").getArray("thumbnails").let { a -> if (a.isEmpty()) null else a.getObject(a.size - 1).getString("url") }
                false
            } else {
                true
            }
        }
        return Triple(name, handle, avatar)
    }

    suspend fun like(videoId: String) = post("like/like", JsonObject.builder().`object`("target").value("videoId", videoId).end().done())
    suspend fun dislike(videoId: String) = post("like/dislike", JsonObject.builder().`object`("target").value("videoId", videoId).end().done())
    suspend fun removeLike(videoId: String) = post("like/removelike", JsonObject.builder().`object`("target").value("videoId", videoId).end().done())
    suspend fun subscribe(channelId: String) = post("subscription/subscribe", JsonObject.builder().array("channelIds").value(channelId).end().done())
    suspend fun unsubscribe(channelId: String) = post("subscription/unsubscribe", JsonObject.builder().array("channelIds").value(channelId).end().done())

    /**
     * Отметить просмотр в истории аккаунта — как сайт (и `yt-dlp --mark-watched`): со страницы видео (с cookie
     * аккаунта) берутся ссылки статистики `videostatsPlaybackUrl`/`videostatsWatchtimeUrl` и запрашиваются с номером
     * сеанса `cpn` и просмотренными секундами. Без этого YouTube не знает, что смотрели в приложении, и его
     * рекомендации неделями стоят на месте. Ссылки — только на youtube.com (иначе cookie не отправляем).
     */
    suspend fun markWatched(videoId: String, seconds: Long): Boolean = withContext(Dispatchers.IO) {
        val acc = account() ?: return@withContext false
        if (!videoId.matches(VideoId)) return@withContext false
        val http = client().newBuilder().followRedirects(false).followSslRedirects(false).build()
        val page = Request.Builder()
            .url("https://www.youtube.com/watch?v=$videoId")
            .header("User-Agent", Http.USER_AGENT)
            .header("Cookie", acc.cookies)
            .build()
        val html = http.newCall(page).execute().use { response ->
            if (!response.isSuccessful) return@withContext false
            response.body.limitedString(8L shl 20)
        }
        val playback = trackingUrl(html, "videostatsPlaybackUrl") ?: return@withContext false
        val watchtime = trackingUrl(html, "videostatsWatchtimeUrl")
        val cpn = cpn()
        val at = seconds.coerceAtLeast(1).toString()
        fun ping(url: okhttp3.HttpUrl, watch: Boolean): Boolean {
            val target = url.newBuilder()
                .setQueryParameter("ver", "2")
                .setQueryParameter("cpn", cpn)
                .setQueryParameter("cmt", at)
                .apply { if (watch) setQueryParameter("st", "0").setQueryParameter("et", at) }
                .build()
            val request = Request.Builder().url(target)
                .header("User-Agent", Http.USER_AGENT)
                .header("Cookie", acc.cookies)
                .header("Referer", "https://www.youtube.com/watch?v=$videoId")
                .tag(AdBlock.Exempt::class.java, AdBlock.Exempt)
                .build()
            return http.newCall(request).execute().use { it.isSuccessful }
        }
        val ok = ping(playback, watch = false)
        watchtime?.let { runCatching { ping(it, watch = true) } }
        ok
    }

    private suspend fun browse(browseId: String) = post("browse", JsonObject.builder().value("browseId", browseId).done())

    private suspend fun post(endpoint: String, extra: JsonObject): JsonObject = withContext(Dispatchers.IO) {
        val acc = account() ?: throw NotSignedIn()
        val sapisid = acc.sapisid ?: throw NotSignedIn()
        val body = YoutubeParsingHelper.prepareDesktopJsonBuilder(NewPipe.getPreferredLocalization(), NewPipe.getPreferredContentCountry()).done()
        extra.forEach { (k, v) -> body[k] = v }
        val request = Request.Builder()
            .url("https://www.youtube.com/youtubei/v1/$endpoint?prettyPrint=false")
            .post(JsonWriter.string(body).toByteArray().toRequestBody(null))
            .header("Content-Type", "application/json")
            .header("User-Agent", Http.USER_AGENT)
            .header("Cookie", acc.cookies)
            .header("Authorization", SapisidHash.header(sapisid))
            .header("Origin", "https://www.youtube.com")
            .header("X-Origin", "https://www.youtube.com")
            .header("Referer", "https://www.youtube.com/")
            .header("X-Goog-AuthUser", "0")
            .header("X-Youtube-Client-Name", "1")
            .header("X-Youtube-Client-Version", YoutubeParsingHelper.getClientVersion())
            .apply { acc.visitorData?.let { header("X-Goog-Visitor-Id", it) } }
            .build()
        // Без переходов: cookie аккаунта заданы заголовком, и OkHttp понёс бы их на адрес из перенаправления.
        client().newBuilder().followRedirects(false).followSslRedirects(false).build().newCall(request).execute().use { response ->
            if (response.code == 401 || response.code == 403) throw NotSignedIn()
            if (!response.isSuccessful) error("InnerTube $endpoint: HTTP ${response.code}")
            JsonParser.`object`().from(response.body.limitedString(20L shl 20))
        }
    }

    companion object {
        private val VideoRenderers = setOf("videoRenderer", "gridVideoRenderer", "compactVideoRenderer")
        private val VideoId = Regex("""[A-Za-z0-9_-]{11}""")
        private const val CpnAlphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_"

        /** Номер сеанса воспроизведения (как у плеера сайта): 16 символов base64url. */
        fun cpn(random: java.util.Random = java.security.SecureRandom()): String =
            String(CharArray(16) { CpnAlphabet[random.nextInt(64)] })

        /**
         * Ссылка статистики из страницы видео (`"videostatsPlaybackUrl":{"baseUrl":"…"}`), только https на youtube.com —
         * на неё уйдут cookie аккаунта.
         */
        fun trackingUrl(html: String, name: String): okhttp3.HttpUrl? {
            val raw = Regex(""""$name":\{"baseUrl":"([^"]+)"""").find(html)?.groupValues?.get(1) ?: return null
            val url = raw.replace("\\u0026", "&").replace("\\/", "/")
            val parsed = url.toHttpUrlOrNull() ?: return null
            if (!parsed.isHttps) return null
            val host = parsed.host.lowercase()
            return parsed.takeIf { host == "youtube.com" || host.endsWith(".youtube.com") }
        }

        /**
         * Видео из ответа browse/next: обычные и новые (lockupViewModel), без рекламы и промо.
         * Разбор дат — через сервис YouTube: он берёт шаблоны по языку, если для «ru-RU» отдельных нет
         * (прямой `TimeAgoPatternsManager` для «ru-RU» отдаёт null — даты терялись). Просмотры новых карточек
         * NewPipe понимает только с K/M/B — «13 тыс. просмотров» было бы 13; пересчитываем по тексту ([views]).
         */
        /**
         * Токен следующей страницы ленты — из последнего `continuationItemRenderer` (у чипов-фильтров свои
         * `continuationCommand`, они перезагружают ленту, а не продолжают её — их не берём).
         */
        fun continuation(root: JsonObject): String? {
            var token: String? = null
            walk(root) { key, value ->
                if (key == "continuationItemRenderer") {
                    value.getObject("continuationEndpoint").getObject("continuationCommand").getString("token")?.let { token = it }
                    false
                } else {
                    true
                }
            }
            return token
        }

        fun items(root: JsonObject): List<FeedItem> {
            val collector = StreamInfoItemsCollector(ServiceList.YouTube.serviceId)
            val parser = runCatching { ServiceList.YouTube.getTimeAgoParser(NewPipe.getPreferredLocalization()) }.getOrNull()
            walk(root) { key, value ->
                when {
                    AdBlock.isAdRenderer(key) -> false
                    key in VideoRenderers -> {
                        runCatching { collector.commit(YoutubeStreamInfoItemExtractor(value, parser)) }
                        false
                    }
                    key == "lockupViewModel" && value.getString("contentType") == "LOCKUP_CONTENT_TYPE_VIDEO" -> {
                        runCatching { collector.commit(LockupViews(YoutubeStreamInfoItemLockupExtractor(value, parser), lockupViews(value))) }
                        false
                    }
                    else -> true
                }
            }
            return collector.items.mapNotNull { it.toFeedItem() }.distinctBy { it.url }
        }

        /**
         * Карточка с просмотрами, посчитанными по тексту; остальное — как у NewPipe. Методы интерфейса с реализацией
         * по умолчанию (`default` в Java) Kotlin в `by` не передаёт — без явных переопределений карточка теряла аватар
         * канала (чёрный круг) и признак Shorts.
         */
        private class LockupViews(private val base: StreamInfoItemExtractor, private val views: Long?) : StreamInfoItemExtractor by base {
            override fun getViewCount(): Long = views ?: base.viewCount
            override fun getUploaderAvatars(): List<org.schabi.newpipe.extractor.Image> = base.uploaderAvatars
            override fun getShortDescription(): String? = base.shortDescription
            override fun isShortFormContent(): Boolean = base.isShortFormContent
            override fun getContentAvailability(): org.schabi.newpipe.extractor.stream.ContentAvailability = base.contentAvailability
        }

        /** Текст просмотров новой карточки: «13 тыс. просмотров», «1,2 млн просмотров», «1.2M views», «Нет просмотров». */
        internal fun lockupViews(lockup: JsonObject): Long? {
            // Сейчас в карточке «77 млн» со значком, а «77 миллионов просмотров» — в подписи для незрячих; раньше — всё в тексте.
            val rows = lockup.getObject("metadata").getObject("lockupMetadataViewModel").getObject("metadata")
                .getObject("contentMetadataViewModel").getArray("metadataRows")
            for (row in rows.filterIsInstance<JsonObject>()) {
                for (part in row.getArray("metadataParts").filterIsInstance<JsonObject>()) {
                    val text = listOf(part.getString("accessibilityLabel"), part.getObject("text").getString("content"))
                        .firstOrNull { it != null && ViewWords.containsMatchIn(it) } ?: continue
                    parseViews(text)?.let { return it }
                }
            }
            return null
        }

        private val ViewWords = Regex("""просмотр|view|зрител|смотрят|watching""", RegexOption.IGNORE_CASE)

        /**
         * Число просмотров из текста YouTube на русском или английском. С сокращением (тыс/млн/млрд, K/M/B) запятая —
         * десятичная («1,2 млн»); без сокращения разделители — тысячи («1 234 567», «1,234,567»). Не число — null.
         */
        fun parseViews(text: String): Long? {
            val t = text.lowercase().replace('\u00a0', ' ').replace('\u202f', ' ')
            if (Regex("""^\s*(нет|no)\s""").containsMatchIn(t)) return 0
            // Сокращение — отдельным словом (не начало «views»/«более»): за ним не буква.
            val m = Regex("""(\d[\d\s.,]*)\s*(?:(тыс(?:яч[а-я]*)?|млн|млрд|миллион[а-я]*|миллиард[а-я]*|thousand|million|billion|k|m|b)(?![a-zа-яё]))?""").find(t) ?: return null
            val number = m.groupValues[1].trim()
            val word = m.groupValues[2]
            // YouTube присылает и сокращения («82 млн»), и слова целиком («82 миллиона»).
            val mult = when {
                word.startsWith("тыс") || word == "k" || word == "thousand" -> 1_000.0
                word.startsWith("миллиард") || word == "млрд" || word == "b" || word == "billion" -> 1_000_000_000.0
                word.startsWith("миллион") || word == "млн" || word == "m" || word == "million" -> 1_000_000.0
                else -> return number.filter { it.isDigit() }.toLongOrNull()
            }
            val decimal = number.replace(" ", "").replace(',', '.').toDoubleOrNull() ?: return null
            return (decimal * mult).toLong()
        }

        /** Обход JSON в глубину; [visit] возвращает false — внутрь этого объекта не заходить. */
        fun walk(node: Any?, visit: (String, JsonObject) -> Boolean) {
            when (node) {
                is JsonObject -> node.forEach { (key, value) ->
                    if (value is JsonObject) {
                        if (visit(key, value)) walk(value, visit)
                    } else {
                        walk(value, visit)
                    }
                }
                is JsonArray -> node.forEach { walk(it, visit) }
            }
        }
    }
}
