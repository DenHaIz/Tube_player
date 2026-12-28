@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package com.tube.player.player

import android.content.ComponentName
import android.content.Context
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.tube.player.data.Library
import com.tube.player.data.PlayerSettings
import com.tube.player.sponsorblock.ReturnDislike
import com.tube.player.sponsorblock.Segment
import com.tube.player.sponsorblock.SegmentAction
import com.tube.player.sponsorblock.SponsorBlock
import com.tube.player.youtube.Repository
import com.tube.player.youtube.VideoDetails
import com.tube.player.youtube.VideoItem
import com.tube.player.youtube.videoId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Состояние плеера для экранов. */
data class PlaybackState(
    /** Что открыто: сразу из карточки (название, превью), потом — полные данные. */
    val item: VideoItem? = null,
    val details: VideoDetails? = null,
    val loading: Boolean = false,
    val error: String? = null,
    /** Доступные качества (высота кадра), по убыванию. */
    val qualities: List<Int> = emptyList(),
    /** Выбранное вручную; null — «Авто». */
    val selectedHeight: Int? = null,
    val currentHeight: Int = 0,
    val currentFps: Int = 0,
    val speed: Float = 1f,
    val segments: List<Segment> = emptyList(),
    /** Отрезок под кнопкой «Пропустить». */
    val skipButton: Segment? = null,
    /** Только что пропущенный отрезок — подсказка с «Отменить». */
    val skipped: Segment? = null,
    val dislikes: Long? = null,
    val kind: SourceKind? = null,
    val popup: Boolean = false,
)

/**
 * Один плеер на всё приложение (ExoPlayer живёт дольше экранов: фон, PiP, плавающее окно).
 * Видео ищется через NewPipe, играет через наш DASH-манифест, данные — через byedpi.
 * Все методы — с главного потока.
 */
class PlayerController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val repo: Repository,
    private val library: Library,
    private val sponsorBlock: SponsorBlock,
    private val returnDislike: ReturnDislike,
    private val dataSource: DataSource.Factory,
    private val settings: () -> PlayerSettings,
    /** Предел качества для текущей сети (Wi-Fi / мобильная). */
    private val qualityCap: () -> Int,
    /** Сбой сети при загрузке видео или долгое «застревание» — сторож обхода проверит стратегию сразу. */
    private val onNetworkTrouble: () -> Unit = {},
    /** Видео смотрят всерьёз (полминуты или половину) — отметить в истории аккаунта: id и просмотренные секунды. */
    private val onWatched: (String, Long) -> Unit = { _, _ -> },
) {
    val player: ExoPlayer = ExoPlayer.Builder(context)
        // Аппаратный декодер не запустился (слабые приставки, занятый декодер) — следующий подходящий, а не ошибка.
        .setRenderersFactory(androidx.media3.exoplayer.DefaultRenderersFactory(context).setEnableDecoderFallback(true))
        // Старт после ~1 с буфера (по умолчанию 2,5 с), после остановки — 2 с; дальше копим до 50 с.
        .setLoadControl(
            androidx.media3.exoplayer.DefaultLoadControl.Builder()
                // Слабое устройство (мало памяти, в том числе ТВ-приставки с кучей 128–192 МБ, которые система
                // «малопамятными» не считает) — до 30 с и не больше 32 МБ: 50 с видео 4K — это 100+ МБ в куче Java.
                .apply {
                    if (lowMemory(context)) {
                        setBufferDurationsMs(15_000, 30_000, 1_000, 2_000)
                        setTargetBufferBytes(32 * 1024 * 1024)
                        setPrioritizeTimeOverSizeThresholds(false)
                    } else {
                        setBufferDurationsMs(15_000, 50_000, 1_000, 2_000)
                        setPrioritizeTimeOverSizeThresholds(true)
                    }
                }
                .build(),
        )
        .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
        .setHandleAudioBecomingNoisy(true)
        .setWakeMode(C.WAKE_MODE_NETWORK)
        .setSeekBackIncrementMs(10_000)
        .setSeekForwardIncrementMs(10_000)
        .build()
        .also {
            // «Авто» не выбирает качество выше разрешения экрана: 1440p/4K на экране 1080p только нагружают
            // декодер и сеть — на нестаром телефоне это рывки. Выбранное вручную качество не ограничивается.
            it.trackSelectionParameters = it.trackSelectionParameters.buildUpon()
                .setViewportSizeToPhysicalDisplaySize(context, true)
                .build()
        }

    private val _state = MutableStateFlow(PlaybackState())
    val state: StateFlow<PlaybackState> = _state.asStateFlow()

    private var loadJob: Job? = null
    /** SponsorBlock и дизлайки — отдельно от [loadJob]: их зависший запрос не должен мешать [recover]. */
    private var extrasJob: Job? = null
    /** Когда видео остановилось с ошибкой — старую ошибку [recover] в фоне не трогает. */
    private var failedAt = 0L
    /** После нового [prepare] вернуть качество, выбранное вручную (когда станут известны дорожки). */
    private var restoreQuality = false
    private var tickJob: Job? = null
    private var controller: com.google.common.util.concurrent.ListenableFuture<MediaController>? = null
    private val ignoredSegments = mutableSetOf<String>()
    private var retried = false
    private var stallJob: Job? = null
    /** Видео, уже отмеченное в истории аккаунта ([onWatched]). */
    private var reportedId: String? = null

    /** Плавающее окно; создаётся при первом показе. */
    var popup: PopupPlayer? = null
        private set
    /** Развернуть плавающее окно обратно в приложение. */
    var onExpandPopup: () -> Unit = {}

    init {
        player.addListener(object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                updateTracks(tracks)
                if (restoreQuality && _state.value.qualities.isNotEmpty()) {
                    restoreQuality = false
                    _state.value.selectedHeight?.let { h -> setQuality(h.takeIf { it in _state.value.qualities }) }
                }
            }

            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                _state.update { it.copy(currentHeight = player.videoFormat?.height ?: it.currentHeight, currentFps = player.videoFormat?.frameRate?.toInt() ?: 0) }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playingNow = isPlaying
                if (!isPlaying) savePosition()
            }

            override fun onPlayerError(error: PlaybackException) = onError(error)

            // Буферизация дольше STALL_MS при включённом воспроизведении — похоже, обход перестал пропускать видео.
            override fun onPlaybackStateChanged(playbackState: Int) {
                stallJob?.cancel()
                if (playbackState == Player.STATE_BUFFERING && player.playWhenReady) {
                    stallJob = scope.launch {
                        kotlinx.coroutines.delay(STALL_MS)
                        if (player.playbackState == Player.STATE_BUFFERING && player.playWhenReady) onNetworkTrouble()
                    }
                }
            }
        })
    }

    /** Открыть видео по ссылке; [item] — данные карточки, чтобы сразу показать название и превью. */
    fun open(url: String, item: VideoItem? = null) {
        val id = videoId(url)
        if (id != null && _state.value.item?.id == id && _state.value.error == null && player.playbackState != Player.STATE_IDLE) {
            if (!player.isPlaying) player.play()
            return
        }
        savePosition()
        loadJob?.cancel()
        extrasJob?.cancel()
        ignoredSegments.clear()
        retried = false
        reportedId = null
        player.stop()
        player.clearMediaItems()
        _state.value = PlaybackState(item = item ?: id?.let { VideoItem(url, "") }, loading = true, speed = initialSpeed(), popup = _state.value.popup)
        connectSession()
        loadJob = scope.launch {
            val details = try {
                repo.video(url)
            } catch (e: CancellationException) {
                throw e // уже открывают другое видео — его состояние не трогать
            } catch (e: Exception) {
                failedAt = android.os.SystemClock.elapsedRealtime()
                _state.update { it.copy(loading = false, error = describe(e)) }
                return@launch
            }
            prepare(details, startMs = library.position(details.item.id).takeIf { it > 10_000 } ?: 0)
            library.watched(details.item, durationMs = details.item.duration * 1000)
            loadExtrasLater(details)
        }
    }

    private fun loadExtrasLater(details: VideoDetails) {
        extrasJob?.cancel()
        extrasJob = scope.launch { loadExtras(details) }
    }

    /** Мало памяти — «Авто» не выше 1080p: 4K-буфер и декодер не помещаются (вручную выбрать можно). */
    private val lowMem = lowMemory(context)
    private fun autoCap(): Int = if (lowMem) minOf(qualityCap(), 1080) else qualityCap()

    /** [play] = false — подготовить, не включая звук: видео стояло на паузе. */
    private fun prepare(details: VideoDetails, startMs: Long, play: Boolean = true) {
        val (source, kind) = runCatching { MediaSources.create(details, dataSource, autoCap()) }.getOrElse { e ->
            _state.update { it.copy(details = details, item = details.item, loading = false, error = describe(e)) }
            return
        }
        applyQualityCap()
        restoreQuality = _state.value.selectedHeight != null
        // Эфир — всегда с текущего момента: прошлая позиция могла уйти из окна трансляции.
        player.setMediaSource(source, if (details.item.live) C.TIME_UNSET else startMs)
        player.setPlaybackSpeed(_state.value.speed)
        player.prepare()
        player.playWhenReady = play
        _state.update { it.copy(details = details, item = details.item, loading = false, error = null, kind = kind) }
        startTicker()
    }

    /** SponsorBlock и дизлайки — необязательные, грузятся после старта видео. */
    private suspend fun loadExtras(details: VideoDetails) {
        val s = settings()
        if (s.sponsorBlock && !details.item.live) {
            runCatching { sponsorBlock.segments(details.item.id) }.onSuccess { segments ->
                if (_state.value.item?.id == details.item.id) _state.update { it.copy(segments = segments) }
            }
        }
        if (s.returnDislikes) {
            returnDislike.votes(details.item.id)?.let { votes ->
                if (_state.value.item?.id == details.item.id) _state.update { it.copy(dislikes = votes.dislikes.takeIf { d -> d >= 0 }) }
            }
        }
    }

    /**
     * Раз в 250 мс, пока видео идёт (на паузе — раз в 2 с): пропуск отрезков SponsorBlock, кнопка «Пропустить»,
     * сохранение позиции раз в 30 с (и при паузе/закрытии) — история целиком переписывается на диск, чаще незачем.
     */
    private fun startTicker() {
        tickJob?.cancel()
        tickJob = scope.launch {
            var ticks = 0
            while (isActive) {
                delay(if (player.isPlaying) 250 else 2_000)
                if (!player.isPlaying) continue
                val state = _state.value
                if (state.segments.isNotEmpty()) {
                    val actions = settings().sponsor
                    val position = player.currentPosition
                    SponsorBlock.toSkip(state.segments, position, actions, ignoredSegments)?.let { segment ->
                        ignoredSegments += segment.uuid
                        player.seekTo(segment.endMs)
                        _state.update { it.copy(skipped = segment) }
                        scope.launch {
                            delay(4000)
                            _state.update { if (it.skipped == segment) it.copy(skipped = null) else it }
                        }
                    }
                    val button = SponsorBlock.forButton(state.segments, position, actions)
                    if (button != state.skipButton) _state.update { it.copy(skipButton = button) }
                }
                state.details?.item?.id?.takeIf { it != reportedId }?.let { id ->
                    val position = player.currentPosition
                    val half = player.duration.takeIf { it > 0 }?.div(2) ?: Long.MAX_VALUE
                    if (position >= minOf(WATCHED_MS, half)) {
                        reportedId = id
                        onWatched(id, position / 1000)
                    }
                }
                if (++ticks % 120 == 0) savePosition()
            }
        }
    }

    fun skip(segment: Segment) {
        ignoredSegments += segment.uuid
        player.seekTo(segment.endMs)
        _state.update { it.copy(skipButton = null) }
    }

    /** «Отменить» после автоматического пропуска: вернуться к началу отрезка, больше его не пропускать. */
    fun undoSkip() {
        val segment = _state.value.skipped ?: return
        player.seekTo(segment.startMs)
        _state.update { it.copy(skipped = null) }
    }

    private fun updateTracks(tracks: Tracks) {
        val heights = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
            .flatMap { g -> (0 until g.length).filter { g.isTrackSupported(it) }.map { g.getTrackFormat(it).height } }
            .filter { it > 0 }.distinct().sortedDescending()
        _state.update { it.copy(qualities = heights, currentHeight = player.videoFormat?.height ?: it.currentHeight) }
    }

    /** Качество: null — «Авто» (с пределом из настроек), иначе — конкретная высота кадра. */
    fun setQuality(height: Int?) {
        val builder = player.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_VIDEO)
        if (height == null) {
            val cap = autoCap()
            builder.setMaxVideoSize(Int.MAX_VALUE, cap)
        } else {
            builder.setMaxVideoSize(Int.MAX_VALUE, Int.MAX_VALUE)
            val groups = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
            // Сначала группа (кодек), что играет сейчас, — без смены декодера.
            val ordered = groups.sortedByDescending { it.isSelected }
            for (group in ordered) {
                val index = (0 until group.length).firstOrNull { group.isTrackSupported(it) && group.getTrackFormat(it).height == height } ?: continue
                builder.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index))
                break
            }
        }
        player.trackSelectionParameters = builder.build()
        _state.update { it.copy(selectedHeight = height) }
    }

    /** Сменилась сеть: «Авто» — с пределом для неё (Wi-Fi или мобильная); выбранное вручную не трогаем. */
    fun networkChanged() {
        if (_state.value.item != null && _state.value.selectedHeight == null) applyQualityCap()
    }

    private fun applyQualityCap() {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
            .setMaxVideoSize(Int.MAX_VALUE, autoCap())
            .build()
    }

    fun setSpeed(speed: Float) {
        player.setPlaybackSpeed(speed)
        _state.update { it.copy(speed = speed) }
    }

    private fun initialSpeed(): Float = settings().let { if (it.rememberSpeed) it.speed else 1f }

    /** Ссылки googlevideo живут несколько часов: 403 — заново получить ссылки и продолжить с того же места. */
    private fun onError(error: PlaybackException) {
        val cause = error.cause
        failedAt = android.os.SystemClock.elapsedRealtime()
        // Эфир стоял на паузе дольше, чем хранит YouTube, — продолжить с текущего момента.
        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            player.seekToDefaultPosition()
            player.prepare()
            return
        }
        if (error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED
        ) {
            onNetworkTrouble()
        }
        val details = _state.value.details
        if (!retried && details != null && linksExpired(error)) {
            retried = true
            refreshLinks(details, player.currentPosition, player.playWhenReady, describe(error))
            return
        }
        _state.update { it.copy(error = describe(error)) }
    }

    private fun linksExpired(error: PlaybackException?): Boolean =
        (error?.cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode in setOf(403, 410)

    /** Новые ссылки того же видео и продолжение с [position]; не вышло — [message]. */
    private fun refreshLinks(details: VideoDetails, position: Long, play: Boolean, message: String?) {
        loadJob?.cancel()
        _state.update { it.copy(loading = true) }
        loadJob = scope.launch {
            val fresh = try {
                repo.video(details.item.url, fresh = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(loading = false, error = message ?: describe(e)) }
                return@launch
            }
            prepare(fresh, position, play)
        }
    }

    fun retry() {
        val item = _state.value.item ?: return
        _state.update { it.copy(error = null) }
        val position = player.currentPosition
        val details = _state.value.details
        if (details?.info != null && player.playerError != null) {
            // Ссылки протухли — со старыми «Повторить» получал бы тот же отказ каждый раз.
            if (linksExpired(player.playerError)) refreshLinks(details, position, play = true, message = null)
            else {
                retried = false
                prepare(details, position)
            }
        } else {
            _state.value = PlaybackState(item = item, popup = _state.value.popup)
            open(item.url, item)
        }
    }

    /**
     * Связь вернулась другой дорогой (сменилась сеть или стратегия обхода): видео с ошибкой сети или застрявшее
     * на загрузке запускается заново с того же места — без нажатия «Повторить». Идущее и на паузе не трогается.
     * [visible] — видео на экране: в фоне давняя ошибка не оживает, иначе звук включился бы сам через часы,
     * когда телефон подключится к домашнему Wi-Fi.
     */
    fun recover(visible: Boolean = true) {
        val s = _state.value
        // Идёт загрузка или обновление просроченных ссылок (403) — оно само подготовит плеер.
        if (s.item == null || s.loading || loadJob?.isActive == true) return
        val failed = player.playerError?.errorCode in NetworkErrors || (s.details == null && s.error != null)
        if (failed && !visible && !s.popup && android.os.SystemClock.elapsedRealtime() - failedAt > BACKGROUND_RECOVER_MS) return
        // «Застряло» — ждёт данных, а в буфере почти ничего: при мягкой смене стратегии буфер есть, видео идёт дальше.
        val stuck = player.playbackState == Player.STATE_BUFFERING && player.playWhenReady &&
            player.bufferedPosition - player.currentPosition < 1_000
        if (!failed && !stuck) return
        retried = false
        val details = s.details
        if (details?.info != null) {
            val play = player.playWhenReady
            _state.update { it.copy(error = null) }
            if (linksExpired(player.playerError)) refreshLinks(details, player.currentPosition, play, null)
            else prepare(details, player.currentPosition, play)
        } else {
            retry()
        }
    }

    private companion object {
        /** Ошибка в фоне старше этого сама не лечится. */
        const val BACKGROUND_RECOVER_MS = 3 * 60_000L
        /** Столько посмотреть (или половину ролика), чтобы просмотр ушёл в историю аккаунта. */
        const val WATCHED_MS = 30_000L
        /** Ошибки связи: после смены сети или стратегии их стоит повторить (а «видео недоступно» — нет). */
        val NetworkErrors = setOf(
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            PlaybackException.ERROR_CODE_TIMEOUT,
        )
    }

    fun savePosition() {
        val item = _state.value.item ?: return
        if (item.live || player.duration <= 0) return
        library.savePosition(item.id, player.currentPosition, player.duration)
    }

    /** Закрыть видео совсем: остановить, убрать уведомление и плавающее окно. */
    fun close() {
        savePosition()
        loadJob?.cancel()
        extrasJob?.cancel()
        tickJob?.cancel()
        hidePopup()
        player.stop()
        player.clearMediaItems()
        _state.value = PlaybackState()
    }

    /** Подключиться к сервису: он держит MediaSession, уведомление и фоновое воспроизведение. */
    private fun connectSession() {
        if (controller != null) return
        controller = MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync()
    }

    /**
     * Плавающее окно. Порядок важен: сначала экран отдаёт поверхность (popup = true → вместо видео обложка),
     * через кадр окно забирает плеер себе и проявляется по первому кадру; [onShown] — когда окно уже на экране
     * (тогда приложение можно убирать в фон без белой вспышки и застывшей картинки).
     */
    fun showPopup(onShown: () -> Unit = {}): Boolean {
        if (!PopupPlayer.canShow(context)) return false
        val window = popup ?: PopupPlayer(context, player, onExpand = { onExpandPopup() }, onClose = { close() }).also { popup = it }
        // Сначала — в фон (системная анимация, видео в приложении ещё играет), потом — окно.
        onShown()
        popupJob?.cancel()
        popupJob = scope.launch {
            delay(POPUP_HANDOVER_MS)
            // Окно закрыли, пока шла передача (нажатие на уведомление, «закрыть»), — не показывать его снова.
            if (_state.value.item == null) return@launch
            window.show()
            if (!player.isPlaying) player.play()
            delay(POPUP_HANDOVER_MS)
            // Окно уже забрало плеер — экран приложения (уже скрытый) показывает обложку.
            _state.update { it.copy(popup = true) }
        }
        return true
    }

    private var popupJob: Job? = null

    /** Видео играет — для других потоков (ExoPlayer читать можно только с главного). */
    @Volatile var playingNow = false
        private set

    fun hidePopup() {
        popupJob?.cancel()
        popup?.hide()
        _state.update { it.copy(popup = false) }
    }

    /** Для скриншотов: показать состояние без загрузки видео. */
    internal fun preview(state: PlaybackState) {
        _state.value = state
    }

    private fun describe(e: Throwable): String = e.message?.lineSequence()?.firstOrNull()?.take(200) ?: e.javaClass.simpleName
}

private const val POPUP_HANDOVER_MS = 220L

/** Буферизация дольше этого при включённом воспроизведении — сигнал сторожу обхода. */
private const val STALL_MS = 8_000L

/**
 * Мало памяти для приложения: так помеченное системой устройство или куча не больше 192 МБ (`memoryClass`) —
 * на 1–2 ГБ ТВ-приставках `isLowRamDevice` почти всегда false.
 */
fun lowMemory(context: android.content.Context): Boolean {
    val am = context.getSystemService(android.app.ActivityManager::class.java) ?: return false
    return am.isLowRamDevice || am.memoryClass <= 192
}

/** Подписи качества: «1080p», «720p60». */
fun qualityLabel(height: Int, fps: Int = 0) = if (fps > 30) "${height}p$fps" else "${height}p"

/** Действие SponsorBlock, при котором отрезок виден на полосе. */
val SegmentAction.visible: Boolean get() = this != SegmentAction.Off
