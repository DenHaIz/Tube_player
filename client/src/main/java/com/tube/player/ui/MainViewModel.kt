package com.tube.player.ui

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.tube.player.PlayerApp
import com.tube.player.account.Account
import com.tube.player.youtube.ChannelItem
import com.tube.player.youtube.ChannelListing
import com.tube.player.youtube.ChannelSort
import com.tube.player.youtube.DateRange
import com.tube.player.youtube.FeedItem
import com.tube.player.youtube.Kiosk
import com.tube.player.youtube.Paged
import com.tube.player.youtube.PlaylistItem
import com.tube.player.youtube.SearchFilter
import com.tube.player.youtube.VideoItem
import com.tube.player.youtube.YoutubeLink
import com.tube.player.youtube.watchUrl
import com.tube.player.youtube.youtubeLink
import kotlinx.coroutines.Job
import com.tube.player.youtube.linkSeconds
import com.tube.player.youtube.unwrapLink
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.schabi.newpipe.extractor.Page

enum class Tab { Home, Subscriptions, Library }

/** Разделы главной: «Для вас» (аккаунт или история) и тренды по темам. */
enum class HomeSection(val kiosk: Kiosk?) { ForYou(null), Music(Kiosk.Music), Gaming(Kiosk.Gaming), Movies(Kiosk.Movies), Podcasts(Kiosk.Podcasts), Live(Kiosk.Live) }

/** Экраны поверх вкладок. */
sealed interface Route {
    data object Search : Route
    data class Channel(val url: String, val name: String) : Route
    data class Playlist(val url: String, val name: String) : Route
    data object Login : Route
}

/** Шапка канала, его видео и их порядок (сортировка, период). */
class ChannelModel(val url: String) {
    var header by mutableStateOf<ChannelItem?>(null)
    var banner by mutableStateOf<String?>(null)
    /** id канала (UC…) — известен после первой загрузки. */
    var id: String? = null
    var sort by mutableStateOf(ChannelSort.Newest)
        internal set
    var range by mutableStateOf(DateRange())
        internal set
    private val current = mutableStateOf<Feed?>(null)
    /** Лента видео; новая при смене сортировки или периода. */
    var feed: Feed
        get() = current.value!!
        internal set(value) {
            current.value = value
        }
}

class MainViewModel(app: Application) : AndroidViewModel(app) {
    val container = (app as PlayerApp).container
    private val repo get() = container.repository

    var tab by mutableStateOf(Tab.Home)
    val stack = mutableStateListOf<Route>()
    /** Страница видео развёрнута; иначе — мини-плеер над вкладками. */
    var playerExpanded by mutableStateOf(false)

    /** Телевизор: вернуть потерянный фокус (экран сменился) — первое нажатие стрелки не пропадает. true — вернули. */
    var recoverFocus: (() -> Boolean)? = null

    val account: StateFlow<Account?> get() = container.accounts.account

    // Главная
    var section by mutableStateOf(HomeSection.ForYou)
    private val homeFeeds = mutableMapOf<HomeSection, Feed>()

    fun homeFeed(section: HomeSection): Feed = homeFeeds.getOrPut(section) {
        val kiosk = section.kiosk
        if (kiosk != null) {
            Feed(viewModelScope, { repo.kiosk(kiosk) }, { page -> repo.kiosk(kiosk, page) })
        } else {
            Feed(viewModelScope, { forYouFirst() }, { page -> forYouMore(page) })
        }
    }

    /** Что уже стояло в начале «Для вас» последние дни — уходит в конец ленты. */
    private val shown by lazy { ShownStore(app) }

    /** Одна лента «Для вас» (до «обновить»): взятые зёрна, число страниц, свой случайный порядок. */
    private class ForYouSession {
        val used = HashSet<String>()
        var pages = 0
        val random = kotlin.random.Random(System.nanoTime())
        /** Лучшие из похожих прошлых страниц — зёрна «второго шага», когда история кончилась (короткая история). */
        val discovered = LinkedHashSet<String>()
        /** Видео подписок, уже попавшие в эту ленту, — на следующих страницах другие. */
        val shownSubs = HashSet<String>()
    }
    private var forYouSession = ForYouSession()

    /**
     * «Для вас»: с аккаунтом — рекомендации YouTube (со следующими страницами); без него или если YouTube их не дал
     * (у аккаунта выключена история) — своя подборка ([ForYouMix]): похожие на разные просмотренные и свежие видео
     * подписок, каждый раз по-новому. Если истории нет — музыка и игры в тренде.
     */
    private suspend fun forYouFirst(): Paged<FeedItem> {
        val session = ForYouSession().also { forYouSession = it }
        if (account.value != null) {
            runCatching { accountFirst(session) }.getOrNull()?.let { return it }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
        }
        val local = if (historyUrls().isEmpty()) emptyList() else localPage(session)
        // Истории ещё нет — свежие видео подписок (если есть) вперемешку с трендами, а не только чужой тренд.
        val items = local.ifEmpty { starter(session) }
        shown.remember(items.take(ShownStore.TOP).mapNotNull { (it as? VideoItem)?.id })
        return Paged(items, if (local.isNotEmpty() && hasMoreLocal(session)) Page(LOCAL_PAGE) else null)
    }

    private suspend fun forYouMore(page: Page): Paged<FeedItem> {
        if (page.url == ACCOUNT_PAGE) {
            val (items, token) = container.innerTube.homePage(page.id)
            return Paged(accountFilter(items), token?.let { Page(ACCOUNT_PAGE, it) })
        }
        val session = forYouSession
        val items = localPage(session)
        return Paged(items, if (hasMoreLocal(session)) Page(LOCAL_PAGE) else null)
    }

    /**
     * Рекомендации аккаунта. Начало главной YouTube меняется медленно (особенно если просмотры в приложении не попадают
     * в историю аккаунта) — одни и те же 5–6 видео неделями. Поэтому берём две страницы, убираем просмотренное,
     * показанное недавно в начале ленты ([ShownStore]) — в конец, остальное перемешиваем небольшими блоками.
     */
    private suspend fun accountFirst(session: ForYouSession): Paged<FeedItem>? {
        val (first, token) = container.innerTube.homePage()
        if (first.isEmpty()) return null
        val second = token?.let { runCatching { container.innerTube.homePage(it) }.getOrNull() }
        val next = if (second != null) second.second else token
        val items = ForYouMix.mix(listOf(accountFilter(first + second?.first.orEmpty())), emptySet(), shown.recent(), session.random, block = 6)
        if (items.isEmpty()) return null
        shown.remember(items.take(ShownStore.TOP).mapNotNull { (it as? VideoItem)?.id })
        return Paged(items, next?.let { Page(ACCOUNT_PAGE, it) })
    }

    /** Без просмотренного в приложении и без Shorts, если они скрыты. */
    private fun accountFilter(items: List<FeedItem>): List<FeedItem> {
        val watched = container.library.history.items.value.mapTo(HashSet()) { it.video.id }
        val hide = hideShorts.value
        return items.filter { item -> item !is VideoItem || (item.id !in watched && !(hide && item.short)) }
    }

    /** Просмотренное для зёрен — без Shorts, если они скрыты (их «похожие» почти целиком тоже Shorts). */
    private fun historyUrls() = container.library.history.items.value
        .filter { !(hideShorts.value && it.video.short) }
        .map { it.video.url }

    private fun hasMoreLocal(session: ForYouSession) =
        session.pages < ForYouMix.MAX_PAGES &&
            (historyUrls().distinct().take(ForYouMix.HISTORY_WINDOW).any { it !in session.used } || session.discovered.any { it !in session.used })

    /**
     * Страница своей подборки: похожие на новые зёрна (только запрос `next`, без извлечения видео — 3 полных
     * извлечения подряд без просмотра похожи на бота), на первой — и свежие видео подписок.
     */
    private suspend fun localPage(session: ForYouSession): List<FeedItem> {
        val first = session.pages == 0
        var seeds = ForYouMix.seeds(historyUrls(), session.used, ForYouMix.SEEDS_PER_PAGE, session.random)
        // История кончилась — похожие на лучшие найденные раньше (второй шаг): лента не обрывается на 20 карточках.
        if (seeds.size < ForYouMix.SEEDS_PER_PAGE) {
            seeds = seeds + session.discovered.filter { it !in session.used && it !in seeds }.take(ForYouMix.SEEDS_PER_PAGE - seeds.size)
        }
        session.used += seeds
        session.pages++
        val watched = container.library.history.items.value.map { it.video.id }.toSet()
        val hide = hideShorts.value
        val related = viewModelScopeAsync(seeds) { url -> repo.related(url).filterIsInstance<VideoItem>().filter { !(hide && it.short) } }
        // Первые два похожих каждого зерна — кандидаты в зёрна следующих страниц.
        related.forEach { list -> list.take(2).forEach { session.discovered += it.url } }
        // Свежие видео подписок — понемногу на каждой странице, а не все на первой.
        val subs = listOf(subscriptionFresh(session, watched, limit = if (first) 8 else 4))
        return ForYouMix.mix(related + subs, watched, shown.recent(), session.random)
    }

    /** Свежие видео подписок: из уже загруженной ленты подписок, иначе — RSS трёх случайных каналов. */
    private suspend fun subscriptionFresh(session: ForYouSession, watched: Set<String>, limit: Int = 12): List<VideoItem> {
        val loaded = subscriptionsFeed.state.items.filterIsInstance<VideoItem>()
        val videos = loaded.ifEmpty {
            val channels = container.library.subscriptions.items.value.shuffled(session.random).take(3).map { it.channel.url }
            viewModelScopeAsync(channels) { url -> repo.feed(url) }.flatten()
        }
        val hide = hideShorts.value
        return ForYouMix.freshFromSubscriptions(videos.filter { !(hide && it.short) }, watched + session.shownSubs, System.currentTimeMillis(), session.random, limit = limit)
            .also { picked -> session.shownSubs += picked.map { it.id } }
    }

    /** Без истории: свежие видео подписок (если есть) вместе с трендами музыки и игр. */
    private suspend fun starter(session: ForYouSession): List<FeedItem> {
        val watched = emptySet<String>()
        val subs = if (container.library.subscriptions.items.value.isEmpty()) emptyList() else subscriptionFresh(session, watched, limit = 24)
        val trend = if (subs.size >= 24) emptyList() else runCatching { trending(session) }.getOrElse { e -> if (subs.isEmpty()) throw e else emptyList() }
        return ForYouMix.mix(listOf(subs, trend), watched, shown.recent(), session.random)
    }

    /** Без истории: музыка и игры в тренде вперемешку (каждый раз в другом порядке). */
    private suspend fun trending(session: ForYouSession): List<FeedItem> {
        val music = runCatching { repo.kiosk(Kiosk.Music).items }
        val gaming = runCatching { repo.kiosk(Kiosk.Gaming).items }
        val mixed = ForYouMix.mix(listOf(music.getOrDefault(emptyList()), gaming.getOrDefault(emptyList())), emptySet(), shown.recent(), session.random)
        // Оба раздела не загрузились — показываем настоящую причину, а не «пусто».
        if (mixed.isEmpty()) (music.exceptionOrNull() ?: gaming.exceptionOrNull())?.let { throw it }
        return mixed
    }

    private suspend fun <T> viewModelScopeAsync(inputs: List<String>, block: suspend (String) -> List<T>): List<List<T>> {
        val gate = Semaphore(3)
        return kotlinx.coroutines.coroutineScope {
            inputs.map { input -> async { gate.withPermit { runCatching { block(input) }.getOrDefault(emptyList()) } } }.awaitAll()
        }
    }

    // Поиск
    var query by mutableStateOf("")
    var searchFilter by mutableStateOf(SearchFilter.All)
    var searchFeed by mutableStateOf<Feed?>(null)
        private set
    var suggestions by mutableStateOf<List<String>>(emptyList())
        private set
    private var suggestJob: Job? = null

    /** Поиск открыли кнопкой — поле ждёт ввода; при возврате из канала к результатам клавиатура их не закрывает. */
    var searchFieldWanted = false

    fun openSearch() {
        searchFieldWanted = true
        push(Route.Search)
    }

    fun onQueryChange(text: String) {
        query = text
        suggestJob?.cancel()
        suggestJob = viewModelScope.launch {
            delay(250)
            val found = runCatching { repo.suggestions(text) }.getOrDefault(emptyList()).distinct().take(8)
            // Отменённый запрос (уже набрали дальше или нажали «Найти») подсказки не трогает.
            ensureActive()
            suggestions = found
        }
    }

    fun submitSearch(text: String = query) {
        val q = text.trim()
        if (q.isEmpty()) return
        query = q
        // Подсказки, пришедшие после «Найти», закрыли бы собой результаты.
        suggestJob?.cancel()
        suggestions = emptyList()
        container.library.searched(q)
        val filter = searchFilter
        searchFeed = Feed(viewModelScope, { repo.search(q, filter) }, { page -> repo.search(q, filter, page) }).also { it.refresh() }
    }

    fun setFilter(filter: SearchFilter) {
        searchFilter = filter
        if (searchFeed != null) submitSearch()
    }

    // Подписки
    val subscriptionsFeed = Feed(viewModelScope, { Paged(subscriptionVideos(), null) })
    private var subscriptionsKey: Pair<Int, Boolean>? = null

    /** Вкладка «Подписки» открыта: обновить, если изменились подписки или вход, иначе — если лента старше 15 мин. */
    fun openSubscriptions(count: Int, signedIn: Boolean) {
        val key = count to signedIn
        if (key != subscriptionsKey) {
            subscriptionsKey = key
            subscriptionsFeed.refresh()
        } else {
            subscriptionsFeed.ensure(15 * 60_000L)
        }
    }

    /** Лента подписок: с аккаунтом — от YouTube; без — RSS каждого канала (до 6 параллельно), по дате. */
    private suspend fun subscriptionVideos(): List<FeedItem> {
        if (account.value != null) {
            runCatching { container.innerTube.subscriptionsFeed() }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { return it }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
        }
        val channels = container.library.subscriptions.items.value
        if (channels.isEmpty()) return emptyList()
        val gate = Semaphore(4)
        val all = kotlinx.coroutines.coroutineScope {
            channels.map { sub -> async { gate.withPermit { runCatching { repo.feed(sub.channel.url) }.getOrDefault(emptyList()) } } }.awaitAll()
        }.flatten()
        return all.sortedByDescending { it.uploadedAt }.distinctBy { it.url }.take(200)
    }

    // Комментарии видео (по ссылке; модель живёт, пока жив экран).
    private val commentModels = mutableMapOf<String, CommentsModel>()

    fun comments(url: String): CommentsModel = commentModels.getOrPut(url) {
        if (commentModels.size > 10) commentModels.remove(commentModels.keys.first())
        CommentsModel(viewModelScope) { page -> repo.comments(url, page) }
    }

    // Каналы и плейлисты
    // Открытые каналы и плейлисты — последние 12 (с загруженными страницами): за долгий вечер на ТВ не копятся.
    private val channels = lru<String, ChannelModel>(12)

    fun channel(url: String): ChannelModel = channels.getOrPut(url) { ChannelModel(url).also { it.feed = channelFeed(it) } }

    /**
     * Видео канала: «Новые» без периода — вкладка «Видео» через NewPipe (как раньше); остальное — [ChannelListing]
     * (чипы сортировки YouTube и поиск по каналу с датами). Шапка канала грузится вместе с первой страницей.
     */
    private fun channelFeed(model: ChannelModel): Feed {
        // Шапка — через NewPipe, видео — всегда через ChannelListing: наш разбор карточек считает просмотры
        // «13 тыс.» верно (NewPipe понимает только K/M/B) и даёт сортировку и период.
        suspend fun page() = repo.channel(model.url, withVideos = false).also {
            model.header = it.channel
            model.banner = it.banner
            model.id = it.id
        }
        val sort = model.sort
        val range = model.range
        var listing: ChannelListing? = null
        return Feed(
            viewModelScope,
            first = {
                val id = model.id ?: page().id
                ChannelListing(com.tube.player.youtube.NewPipeBrowse, id, sort, range).also { listing = it }.first()
            },
            more = { listing?.more() ?: Paged(emptyList(), null) },
        )
    }

    /** Сменить сортировку или период видео канала — лента грузится заново. */
    fun orderChannel(model: ChannelModel, sort: ChannelSort = model.sort, range: DateRange = model.range) {
        if (sort == model.sort && range == model.range) return
        model.sort = sort
        model.range = range
        model.feed = channelFeed(model).also { it.refresh() }
    }

    private val playlists = lru<String, Feed>(12)
    var playlistHeaders = mutableStateOf<Map<String, PlaylistItem>>(emptyMap())

    fun playlist(url: String): Feed = playlists.getOrPut(url) {
        Feed(
            viewModelScope,
            first = {
                val (header, page) = repo.playlist(url)
                playlistHeaders.value = playlistHeaders.value + (url to header)
                page
            },
            more = { page -> repo.playlist(url, page).second },
        )
    }

    // Навигация
    fun open(item: FeedItem) {
        when (item) {
            is VideoItem -> openVideo(item)
            is ChannelItem -> push(Route.Channel(item.url, item.name))
            is PlaylistItem -> push(Route.Playlist(item.url, item.name))
        }
    }

    fun openVideo(item: VideoItem) {
        container.playback.open(item.url, item)
        playerExpanded = true
    }

    /**
     * Ссылка из описания или комментария: таймкод этого видео — перемотка, YouTube — внутри плеера.
     * Возвращает внешний адрес, который надо открыть в браузере, или null — уже обработано.
     */
    fun openTextLink(url: String): String? {
        val target = unwrapLink(url)
        val current = container.playback.state.value.item?.id
        val link = youtubeLink(target)
        val seconds = linkSeconds(target)
        if (link is YoutubeLink.Video && link.id == current) {
            seconds?.let { container.playback.player.seekTo(it * 1000L) }
            return null
        }
        return if (openUrl(target)) null else target
    }

    /** Ссылка из другого приложения. false — это не видео, канал или плейлист YouTube: ничего не меняется. */
    fun openUrl(url: String): Boolean {
        when (val link = youtubeLink(url)) {
            is YoutubeLink.Video -> openVideo(VideoItem(watchUrl(link.id), ""))
            is YoutubeLink.Channel -> push(Route.Channel(link.url, ""))
            is YoutubeLink.Playlist -> push(Route.Playlist(link.url, ""))
            is YoutubeLink.Search -> {
                push(Route.Search)
                submitSearch(link.query)
            }
            YoutubeLink.Home -> playerExpanded = false
            null -> return false
        }
        return true
    }

    fun push(route: Route) {
        if (stack.lastOrNull() != route) stack.add(route)
        playerExpanded = false
    }

    /** Повторное нажатие на открытую вкладку: её лента прокручивается наверх и обновляется. */
    var reselect by androidx.compose.runtime.mutableIntStateOf(0)
        private set

    fun selectTab(t: Tab) {
        if (tab == t && stack.isEmpty()) {
            reselect++
            return
        }
        tab = t
        stack.clear()
    }

    /** «Назад»: свернуть плеер, закрыть экран, вернуться на главную. false — выходить из приложения. */
    fun back(): Boolean {
        when {
            playerExpanded -> playerExpanded = false
            stack.isNotEmpty() -> stack.removeAt(stack.lastIndex)
            tab != Tab.Home -> tab = Tab.Home
            else -> return false
        }
        return true
    }

    val canGoBack: Boolean get() = playerExpanded || stack.isNotEmpty() || tab != Tab.Home

    // Подписки и аккаунт
    val subscriptions = container.library.subscriptions.items
    val history = container.library.history.items
    val searches = container.library.searches.items
    val liked = container.library.liked.items
    val disliked = container.library.disliked.items

    /** Лайк/дизлайк: сразу в библиотеке, а при входе в аккаунт — ещё и на YouTube (в фоне). */
    fun like(video: VideoItem) {
        // Открыто по ссылке и ещё не загрузилось — в «Понравившиеся» попала бы карточка без названия.
        if (video.title.isBlank()) return
        container.library.toggleLike(video)
        syncRating(video.id)
    }

    fun dislike(video: VideoItem) {
        container.library.toggleDislike(video)
        syncRating(video.id)
    }

    private val ratingJobs = HashMap<String, Job>()

    /**
     * Оценка на YouTube: один запрос с итогом после быстрых нажатий. Раньше каждое нажатие слало свой запрос
     * параллельно, и последним мог дойти не последний.
     */
    private fun syncRating(id: String) {
        if (account.value == null) return
        val previous = ratingJobs[id]
        ratingJobs[id] = viewModelScope.launch {
            previous?.cancelAndJoin()
            delay(400)
            runCatching {
                val api = container.innerTube
                when {
                    container.library.isLiked(id) -> api.like(id)
                    container.library.isDisliked(id) -> api.dislike(id)
                    else -> api.removeLike(id)
                }
            }
        }
    }

    fun isSubscribed(url: String?) = container.library.isSubscribed(url)

    fun toggleSubscription(channel: ChannelItem) {
        val lib = container.library
        if (lib.isSubscribed(channel.url)) lib.unsubscribe(channel.url) else lib.subscribe(channel)
    }

    var importing by mutableStateOf(false)
        private set
    /** Сколько каналов перенесено; [IMPORT_FAILED] — не вышло. */
    var importedCount by mutableStateOf<Int?>(null)
        private set

    /** Перенести подписки аккаунта в локальный список (они работают и после выхода). */
    fun importSubscriptions() {
        if (importing) return
        importing = true
        viewModelScope.launch {
            val channels = runCatching { container.innerTube.subscribedChannels() }.getOrNull()
            channels?.let(container.library::subscribeAll)
            importedCount = channels?.size ?: IMPORT_FAILED
            importing = false
            subscriptionsFeed.refresh()
        }
    }

    /** Адрес аккаунта, выбранного на телефоне, — подставляется на страницу входа Google. */
    var loginEmail by mutableStateOf<String?>(null)

    fun signedIn(account: Account) {
        container.accounts.save(account)
        viewModelScope.launch {
            val (name, handle, avatar) = runCatching { container.innerTube.accountInfo() }.getOrDefault(Triple(null, null, null))
            container.accounts.account.value?.let { container.accounts.save(it.copy(name = name ?: it.name, handle = handle ?: it.handle, avatar = avatar ?: it.avatar)) }
            homeFeeds.remove(HomeSection.ForYou)
            subscriptionsFeed.refresh()
        }
    }

    fun signOut() {
        container.accounts.clear()
        // Без системного WebView (удалён, обновляется) эти вызовы бросают исключение — чистить там нечего.
        runCatching {
            android.webkit.CookieManager.getInstance().removeAllCookies(null)
            android.webkit.CookieManager.getInstance().flush()
            android.webkit.WebStorage.getInstance().deleteAllData()
        }
        homeFeeds.remove(HomeSection.ForYou)
        importedCount = null
    }

    val settings = container.settings

    // Обновления из релизов GitHub (и зеркал): тихая проверка при запуске — не чаще раза в 6 часов.
    val update = container.updates.state

    init {
        viewModelScope.launch { container.updates.checkIfDue() }
        viewModelScope.launch {
            container.revived.collect {
                (homeFeeds.values + channels.values.map { it.feed } + playlists.values + listOfNotNull(searchFeed, subscriptionsFeed)).forEach { it.revive() }
                commentModels.values.forEach { it.revive() }
            }
        }
    }

    fun checkUpdate() = viewModelScope.launch { container.updates.check() }
    fun downloadUpdate(release: com.tube.update.Release) = viewModelScope.launch { container.updates.download(release) }
    fun dismissUpdate() = container.updates.dismiss()

    val bypassStatus = container.bypass.status
    val pickProgress = container.autoPick.progress
    val networkResults = container.results.all
    val network = container.network.current
    val hideShorts: StateFlow<Boolean> = container.settings.map { it?.hideShorts == true }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun settingsAction(block: suspend com.tube.player.data.SettingsRepository.() -> Unit) {
        viewModelScope.launch { runCatching { container.settingsRepository.block() } }
    }

    // Для скриншотов и превью: готовые данные без сети.
    internal fun preloadHome(section: HomeSection, items: List<FeedItem>) {
        homeFeeds[section] = Feed.of(viewModelScope, items)
    }

    internal fun preloadSearch(text: String, items: List<FeedItem>) {
        query = text
        searchFeed = Feed.of(viewModelScope, items)
    }

    internal fun preloadChannel(url: String, header: ChannelItem, items: List<FeedItem>) {
        channels[url] = ChannelModel(url).apply {
            feed = Feed.of(viewModelScope, items)
            this.header = header
        }
    }

    companion object {
        private const val ACCOUNT_PAGE = "foryou:account"
        private const val LOCAL_PAGE = "foryou:local"

        /** Словарь, который забывает давно не использованное сверх [max] записей. */
        fun <K, V> lru(max: Int): MutableMap<K, V> = object : LinkedHashMap<K, V>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?) = size > max
        }

        /** По одному элементу из каждого списка по очереди — разнообразие вместо одного источника подряд. */
        fun <T : FeedItem> interleave(lists: List<List<T>>): List<T> {
            val out = ArrayList<T>()
            val max = lists.maxOfOrNull { it.size } ?: 0
            for (i in 0 until max) lists.forEach { list -> list.getOrNull(i)?.let(out::add) }
            return out.distinctBy { it.url }
        }
    }
}
