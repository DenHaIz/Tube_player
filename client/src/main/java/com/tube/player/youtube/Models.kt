package com.tube.player.youtube

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.schabi.newpipe.extractor.Image
import org.schabi.newpipe.extractor.InfoItem
import org.schabi.newpipe.extractor.Page
import org.schabi.newpipe.extractor.channel.ChannelInfoItem
import org.schabi.newpipe.extractor.playlist.PlaylistInfoItem
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType

/** Элемент выдачи: видео, канал или плейлист. Свои модели — экраны и скриншоты не зависят от NewPipe. */
sealed interface FeedItem {
    val url: String
}

data class VideoItem(
    override val url: String,
    val title: String,
    val channel: String? = null,
    val channelUrl: String? = null,
    val thumbnail: String? = null,
    val channelAvatar: String? = null,
    /** Длительность в секундах; 0 — неизвестна или прямой эфир. */
    val duration: Long = 0,
    val views: Long = -1,
    /** «3 дня назад» — как отдаёт YouTube. */
    val uploaded: String? = null,
    /** Время публикации (мс), если известно, — для сортировки ленты подписок. */
    val uploadedAt: Long = 0,
    val live: Boolean = false,
    val short: Boolean = false,
) : FeedItem {
    val id: String get() = videoId(url) ?: url
}

data class ChannelItem(
    override val url: String,
    val name: String,
    val avatar: String? = null,
    val subscribers: Long = -1,
    val description: String? = null,
) : FeedItem

data class PlaylistItem(
    override val url: String,
    val name: String,
    val thumbnail: String? = null,
    val count: Long = -1,
    val uploader: String? = null,
) : FeedItem

/** Комментарий; [text] — HTML от YouTube, если [html]. */
data class Comment(
    val id: String,
    val author: String,
    val authorUrl: String? = null,
    val avatar: String? = null,
    val text: String,
    val html: Boolean = false,
    val likes: Int = 0,
    val likesText: String? = null,
    val date: String? = null,
    val dateAt: Long = 0,
    val replies: Int = 0,
    val repliesPage: Page? = null,
    val pinned: Boolean = false,
    val hearted: Boolean = false,
    val byOwner: Boolean = false,
) {
    /** Текст без разметки — для превью в одну-две строки. */
    val plain: String get() = if (html) text.replace(Regex("<br\\s*/?>"), " ").replace(Regex("<[^>]+>"), "").replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'").replace("&lt;", "<").replace("&gt;", ">") else text
}

/** Страница комментариев: число всех комментариев и отключены ли они. */
data class CommentsPage(val items: List<Comment>, val next: Page?, val count: Int, val disabled: Boolean)

/** Страница выдачи и ключ следующей. */
data class Paged<T>(val items: List<T>, val next: Page?)

/** id видео из ссылки youtube.com/watch?v=, youtu.be/, /shorts/, /live/. */
fun videoId(url: String): String? {
    val patterns = listOf(
        Regex("""[?&]v=([A-Za-z0-9_-]{11})"""),
        Regex("""youtu\.be/([A-Za-z0-9_-]{11})"""),
        Regex("""/(?:shorts|live|embed)/([A-Za-z0-9_-]{11})"""),
    )
    return patterns.firstNotNullOfOrNull { it.find(url)?.groupValues?.get(1) }
}

/** Что открывает ссылка YouTube. */
sealed interface YoutubeLink {
    data class Video(val id: String) : YoutubeLink
    data class Channel(val url: String) : YoutubeLink
    data class Playlist(val url: String) : YoutubeLink
    data class Search(val query: String) : YoutubeLink
    /** youtube.com без адреса внутри или раздел, которого в плеере нет (/feed/…) — просто открыть приложение. */
    data object Home : YoutubeLink
}

/** Разбор ссылки из другого приложения; null — не YouTube. Видео важнее плейлиста: `youtu.be/ID?list=…` — это видео. */
fun youtubeLink(text: String): YoutubeLink? {
    val url = text.trim().toHttpUrlOrNull() ?: return null
    val host = url.host.removePrefix("www.").removePrefix("m.").removePrefix("music.")
    if (host != "youtube.com" && host != "youtu.be") return null
    // Свой адрес с https: дальше в сеть уходит только он, а не то, что прислало чужое приложение.
    videoId(url.toString())?.let { return YoutubeLink.Video(it) }
    val first = url.pathSegments.firstOrNull().orEmpty()
    val second = url.pathSegments.getOrNull(1).orEmpty()
    return when {
        host == "youtube.com" && first.startsWith("@") && first.length > 1 -> YoutubeLink.Channel("https://www.youtube.com/$first")
        host == "youtube.com" && first in setOf("channel", "c", "user") && second.isNotEmpty() -> YoutubeLink.Channel("https://www.youtube.com/$first/$second")
        !url.queryParameter("list").isNullOrEmpty() -> YoutubeLink.Playlist("https://www.youtube.com/playlist?list=" + url.queryParameter("list")!!.filter { it.isLetterOrDigit() || it == '-' || it == '_' })
        first == "results" -> url.queryParameter("search_query")?.trim()?.takeIf { it.isNotEmpty() }?.let { YoutubeLink.Search(it) } ?: YoutubeLink.Home
        else -> YoutubeLink.Home
    }
}

/** Настоящий адрес ссылки из описания: `youtube.com/redirect?q=…` — обёртка YouTube над внешними ссылками. */
fun unwrapLink(url: String): String {
    val parsed = url.toHttpUrlOrNull() ?: return url
    if (parsed.host.removePrefix("www.") != "youtube.com" || parsed.encodedPath != "/redirect") return url
    return parsed.queryParameter("q")?.takeIf { it.startsWith("https://") || it.startsWith("http://") } ?: url
}

/** Таймкод ссылки в секундах (`t=83`, `t=83s`, `t=1h2m3s`); нет — null. */
fun linkSeconds(url: String): Int? {
    val t = url.toHttpUrlOrNull()?.let { it.queryParameter("t") ?: it.queryParameter("start") }?.lowercase() ?: return null
    t.toIntOrNull()?.let { return it.coerceAtLeast(0) }
    val m = Regex("""(?:(\d{1,3})h)?(?:(\d{1,4})m)?(?:(\d{1,6})s)?""").matchEntire(t)?.groupValues ?: return null
    if (m.drop(1).all { it.isEmpty() }) return null
    return (m[1].toIntOrNull() ?: 0) * 3600 + (m[2].toIntOrNull() ?: 0) * 60 + (m[3].toIntOrNull() ?: 0)
}

fun watchUrl(id: String) = "https://www.youtube.com/watch?v=$id"

/**
 * Превью видео в HD: YouTube хранит `hq720` (1280×720) почти для всех видео, в WebP оно на треть легче JPEG
 * того же качества. Первым пробуем его, затем — то, что отдал YouTube (у Shorts и старых видео hq720 может не быть).
 */
fun thumbnailCandidates(video: VideoItem, small: Boolean = false): List<String> {
    val id = videoId(video.url)
    // hq720 (1280×720) — самое чёткое превью YouTube: maxresdefault на деле тоже 1280×720, а у многих видео его нет (404).
    // Маленькое место (строка похожих ~170dp) — hqdefault (480×360, поля по краям срезает обрезка 16:9): втрое легче
    // качать через обход и разжимать на слабом процессоре.
    val name = if (small) "hqdefault" else "hq720"
    val hd = if (id != null && !video.live) "https://i.ytimg.com/vi_webp/$id/$name.webp" else null
    return listOfNotNull(hd, video.thumbnail).distinct()
}

/** Аватар yt3.ggpht.com в нужном размере (`=s88-…` → `=s176-…`), чтобы не растягивать маленькую картинку. */
fun sharpAvatar(url: String, size: Int = 176): String =
    if ("ggpht.com" in url || "googleusercontent.com" in url) url.replace(Regex("""=s\d+"""), "=s$size") else url

/** Картинка подходящего размера: ближайшая не меньше [width], иначе самая большая. */
fun List<Image>.best(width: Int = 720): String? {
    if (isEmpty()) return null
    val sized = filter { it.width > 0 }
    val pick = sized.filter { it.width >= width }.minByOrNull { it.width }
        ?: sized.maxByOrNull { it.width }
        ?: last()
    return pick.url.let { if (it.startsWith("//")) "https:$it" else it }
}

internal fun InfoItem.toFeedItem(): FeedItem? = when (this) {
    is StreamInfoItem -> VideoItem(
        url = url,
        title = name,
        channel = uploaderName,
        channelUrl = uploaderUrl,
        thumbnail = thumbnails.best(),
        channelAvatar = uploaderAvatars.best(88)?.let { sharpAvatar(it) },
        duration = duration.coerceAtLeast(0),
        views = viewCount,
        uploaded = textualUploadDate,
        uploadedAt = runCatching { uploadDate?.instant?.toEpochMilli() }.getOrNull() ?: 0,
        live = streamType == StreamType.LIVE_STREAM || streamType == StreamType.AUDIO_LIVE_STREAM,
        short = isShortFormContent || "/shorts/" in url,
    )
    is ChannelInfoItem -> ChannelItem(url, name, thumbnails.best(176)?.let { sharpAvatar(it, 264) }, subscriberCount, description)
    is PlaylistInfoItem -> PlaylistItem(url, name, thumbnails.best(), streamCount, uploaderName)
    else -> null
}
