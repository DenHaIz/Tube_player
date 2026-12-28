@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package com.tube.player.ui

import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.animation.togetherWith
import kotlin.math.abs
import kotlinx.coroutines.launch
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.focusable
import androidx.compose.foundation.focusGroup
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import androidx.compose.ui.draw.clipToBounds
import com.tube.player.data.PlayerSettings
import com.tube.player.player.PlaybackState
import com.tube.player.player.qualityLabel
import com.tube.player.sponsorblock.SegmentAction
import com.tube.ui.components.PillButton
import com.tube.ui.components.bouncyClickable
import com.tube.ui.i18n.LocalLanguage
import com.tube.ui.i18n.tr
import com.tube.ui.theme.TubeIcons
import com.tube.ui.theme.TubeTheme
import kotlinx.coroutines.delay

/** Позиция, длительность и состояние плеера — обновляются 4 раза в секунду, пока виден экран. */
class PlayerProgress {
    var position by mutableLongStateOf(0L)
    var duration by mutableLongStateOf(0L)
    var buffered by mutableLongStateOf(0L)
    var playing by mutableStateOf(false)
    var buffering by mutableStateOf(false)
    var ended by mutableStateOf(false)
    /** Пропорции кадра (ширина / высота) — для расчёта «растянуть во весь экран». */
    var aspect by mutableFloatStateOf(16f / 9f)
}

@Composable
fun rememberProgress(player: Player?): PlayerProgress {
    val progress = remember { PlayerProgress() }
    if (player == null) return progress
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onEvents(p: Player, events: Player.Events) {
                progress.playing = p.isPlaying
                progress.buffering = p.playbackState == Player.STATE_BUFFERING
                progress.ended = p.playbackState == Player.STATE_ENDED
                // Перемотка на паузе — позиция сразу, не ждать следующего опроса.
                progress.position = p.currentPosition
                progress.duration = p.duration.coerceAtLeast(0)
                progress.buffered = p.bufferedPosition
                val v = p.videoSize
                if (v.width > 0 && v.height > 0) progress.aspect = v.width * v.pixelWidthHeightRatio / v.height
            }
        }
        player.addListener(listener)
        listener.onEvents(player, Player.Events(androidx.media3.common.FlagSet.Builder().build()))
        onDispose { player.removeListener(listener) }
    }
    // Опрос позиции — только пока окно видно (в фоне главный поток не будится) и реже на паузе.
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(player, lifecycle) {
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (true) {
                progress.position = player.currentPosition
                progress.duration = player.duration.coerceAtLeast(0)
                progress.buffered = player.bufferedPosition
                delay(if (progress.playing || progress.buffering) 250 else 1_000)
            }
        }
    }
    return progress
}

/**
 * Видео со своими контролами и жестами как в YouTube:
 * - тап — показать/спрятать контролы; двойной тап слева/справа — ±10 с (ещё тапы на той же стороне — ещё ±10 с);
 * - смахнуть вниз — свернуть в мини-плеер (в полноэкранном — выйти из него), вверх — во весь экран;
 * - щипок во весь экран — растянуть видео без рамок или вернуть как было.
 * Яркость и громкость жестами не меняются: видео идёт с яркостью и громкостью устройства.
 * [player] = null — превью/скриншот: вместо видео обложка.
 */
@Composable
fun PlayerView(
    player: Player?,
    state: PlaybackState,
    settings: PlayerSettings,
    fullscreen: Boolean,
    onFullscreen: (Boolean) -> Unit,
    onMinimize: () -> Unit,
    onQuality: () -> Unit,
    onPopup: () -> Unit,
    onPip: () -> Unit,
    onSkip: () -> Unit,
    onUndoSkip: () -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    pipMode: Boolean = false,
    initiallyVisible: Boolean = false,
    /** Палец тянет плеер по вертикали: смещение от начала жеста (px). */
    onSwipe: (Float) -> Unit = {},
    /** Палец отпущен: итоговое смещение и скорость (px, px/с); решение — свернуть, во весь экран или вернуть — за страницей. */
    onSwipeEnd: (Float, Float) -> Unit = { _, _ -> },
) {
    val progress = rememberProgress(player)
    var controls by remember { mutableStateOf(initiallyVisible) }
    var touchedAt by remember { mutableLongStateOf(0L) }
    val lang = LocalLanguage.current
    val scope = rememberCoroutineScope()

    // Перемотка двойным тапом: сторона запоминается отдельно — исчезающая подсказка не «перепрыгивает» на другую сторону.
    var seekSide by remember { mutableIntStateOf(1) }
    var seekTotal by remember { mutableIntStateOf(0) }
    var seekVisible by remember { mutableStateOf(false) }
    var seekAt by remember { mutableLongStateOf(0L) }
    // Растянуть во весь экран без рамок (обрезая края) — только в полноэкранном режиме.
    var fill by remember { mutableStateOf(false) }
    var hint by remember { mutableStateOf<String?>(null) }
    // Удержание пальца справа — ×2, пока палец на экране (как в YouTube).
    var boosting by remember { mutableStateOf(false) }
    // Экран заблокирован (только во весь экран): касания ничего не меняют, тап показывает кнопку «Разблокировать».
    var locked by rememberSaveable { mutableStateOf(false) }
    var unlockAt by remember { mutableLongStateOf(0L) }
    // Перетаскивание полосы: время под пальцем (мс), −1 — не тянут.
    val scrub = remember { mutableLongStateOf(-1L) }
    // Кнопки, всплывшие после тапа, первые 250 мс не нажимаются: второе касание двойного тапа попадало в «паузу» или полосу.
    var armed by remember { mutableStateOf(initiallyVisible) }
    // Полный экран: видео чуть опускается за пальцем — видно, что свайп вниз сейчас выведет из режима.
    var pull by remember { mutableFloatStateOf(0f) }
    val touch = remember { TouchState() }
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current

    // Пульт телевизора: видео — сам элемент фокуса. Во весь экран без контролов: «ОК» — пауза/играть,
    // ←/→ — ∓10 с, ↑/↓ — показать контролы (фокус на «пауза»); «назад» прячет контролы. На странице видео
    // «ОК» по плееру — во весь экран.
    val tv = LocalTv.current && !pipMode
    val surfaceFocus = remember { FocusRequester() }
    val playFocus = remember { FocusRequester() }
    val controlsFocus = remember { FocusRequester() }
    var focusInside by remember { mutableStateOf(false) }
    var surfaceFocused by remember { mutableStateOf(false) }
    var focusControls by remember { mutableStateOf(false) }
    if (tv) {
        LaunchedEffect(fullscreen) {
            withFrameNanos { }
            surfaceFocus.tryFocus()
        }
        LaunchedEffect(controls, focusControls) {
            if (controls && focusControls) {
                withFrameNanos { }
                playFocus.tryFocus() || controlsFocus.tryFocus()
                focusControls = false
            }
            // Контролы спрятались, пока на них был фокус, — он возвращается к видео (а не теряется).
            if (!controls && focusInside) surfaceFocus.tryFocus()
        }
        androidx.activity.compose.BackHandler(enabled = fullscreen && controls) { controls = false }
    }

    LaunchedEffect(controls) {
        if (controls && !armed) {
            delay(ArmMs)
            armed = true
        } else if (!controls) {
            armed = false
        }
    }
    LaunchedEffect(unlockAt) {
        if (unlockAt != 0L) {
            delay(2500)
            unlockAt = 0L
        }
    }
    val scrubbing by remember { derivedStateOf { scrub.longValue >= 0 } }
    androidx.activity.compose.BackHandler(enabled = locked && fullscreen) { unlockAt = System.currentTimeMillis() }
    LaunchedEffect(controls, touchedAt, progress.playing, scrubbing) {
        if (controls && progress.playing && !scrubbing) {
            // С пульта до кнопок идти дольше, чем дотянуться пальцем, — на телевизоре контролы видны 5 с.
            delay(if (tv) 5000 else 3000)
            controls = false
        }
    }
    LaunchedEffect(seekAt) {
        if (seekAt != 0L) {
            delay(800)
            seekVisible = false
            seekTotal = 0
        }
    }
    LaunchedEffect(hint) {
        if (hint != null) {
            delay(1200)
            hint = null
        }
    }
    LaunchedEffect(fullscreen) {
        if (!fullscreen) {
            fill = false
            locked = false
        }
    }
    // Масштаб видео: 1 — вписано целиком, [fillScale] — заполняет экран (края обрезаются).
    val zoom = remember { androidx.compose.animation.core.Animatable(1f) }
    var gestureCoords by remember { mutableStateOf<androidx.compose.ui.layout.LayoutCoordinates?>(null) }
    var pinching by remember { mutableStateOf(false) }

    // Пульт: удержание ←/→ — перемотка всё быстрее, но сам переход — один, когда кнопку отпустили
    // (иначе 20 переходов в секунду — 20 новых загрузок потока, на слабой приставке видео «застревает»).
    var holdTarget by remember { mutableLongStateOf(-1L) }

    fun holdSeek(side: Int, repeat: Int) {
        val p = player ?: return
        val duration = p.duration.takeIf { it > 0 } ?: return
        if (holdTarget < 0) holdTarget = p.currentPosition
        if (seekVisible && side != seekSide) seekTotal = 0
        val step = TvKeys.seekStep(repeat, duration)
        holdTarget = (holdTarget + side * step).coerceIn(0L, duration)
        seekSide = side
        seekTotal += (step / 1000).toInt()
        seekVisible = true
        seekAt = System.currentTimeMillis()
    }

    fun togglePlay() {
        player?.let { if (it.isPlaying) it.pause() else it.play() }
    }

    fun seek(side: Int) {
        if (seekVisible && side != seekSide) seekTotal = 0
        seekSide = side
        seekTotal += 10
        seekVisible = true
        seekAt = System.currentTimeMillis()
        controls = false
        player?.let { if (side > 0) it.seekForward() else it.seekBack() }
    }

    BoxWithConstraints(
        modifier
            .background(Color.Black)
            .then(
                if (tv) {
                    Modifier
                        .onFocusChanged { focusInside = it.hasFocus }
                        // Любая кнопка пульта — «пользователь здесь»: контролы не прячутся, пока по ним ходят.
                        .onPreviewKeyEvent {
                            if (it.type == KeyEventType.KeyDown) touchedAt = System.currentTimeMillis()
                            false
                        }
                        // Кнопки плеера на пульте: пауза/играть, перемотка.
                        .onKeyEvent { e ->
                            if (e.type != KeyEventType.KeyDown) return@onKeyEvent false
                            when (e.key) {
                                Key.MediaPlayPause -> togglePlay()
                                Key.MediaPlay -> player?.play()
                                Key.MediaPause -> player?.pause()
                                Key.MediaFastForward -> seek(1)
                                Key.MediaRewind -> seek(-1)
                                else -> return@onKeyEvent false
                            }
                            true
                        }
                } else {
                    Modifier
                },
            ),
    ) {
        val boxAspect = constraints.maxWidth.toFloat() / constraints.maxHeight.coerceAtLeast(1)
        val fillScale = if (fullscreen) maxOf(boxAspect / progress.aspect, progress.aspect / boxAspect).coerceIn(1f, 3f) else 1f
        // Обработчики касаний живут дольше одной перекомпоновки (поворот, другое видео) — значения читают свежие.
        val currentFillScale by rememberUpdatedState(fillScale)
        val currentSwipe by rememberUpdatedState(onSwipe)
        val currentSwipeEnd by rememberUpdatedState(onSwipeEnd)
        val currentFullscreen by rememberUpdatedState(fullscreen)
        LaunchedEffect(fill, fillScale, pinching) {
            if (!pinching) zoom.animateTo(if (fill && fullscreen) fillScale else 1f, androidx.compose.animation.core.spring(dampingRatio = 0.9f, stiffness = 420f))
        }
        // Видео или обложка. TextureView, а не SurfaceView: поверхность SurfaceView — «дыра» под окном, она не обрезается
        // и отстаёт от анимаций (при свайпе видео «проваливалось» под текст); TextureView движется вместе с экраном.
        Box(
            Modifier.fillMaxSize().clipToBounds().graphicsLayer {
                val f = (pull / size.height).coerceIn(0f, 1f)
                translationY = pull * 0.35f
                scaleX = 1f - 0.2f * f
                scaleY = 1f - 0.2f * f
            },
        ) {
            when {
                player != null && !state.popup -> VideoSurface(
                    player,
                    progress.aspect,
                    Modifier.fillMaxSize().graphicsLayer { scaleX = zoom.value; scaleY = zoom.value },
                    placeholder = state.item?.let { com.tube.player.youtube.thumbnailCandidates(it) }.orEmpty(),
                    keepScreenOn = progress.playing,
                )
                else -> NetImage(state.item?.let { com.tube.player.youtube.thumbnailCandidates(it) }.orEmpty(), Modifier.fillMaxSize(), ContentScale.Fit)
            }
        }
        if (pipMode) return@BoxWithConstraints

        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(player) {
                    // Двойной тап распознаётся сами, без onDoubleTap: тот задерживает одиночный тап на ~0,3 с,
                    // и контролы появлялись с запозданием. Теперь первый тап показывает их сразу, а второй
                    // в той же половине в пределах 300 мс — перемотка (контролы при этом прячутся).
                    // Края экрана (ладонь, жесты системы) не участвуют; размеры — нынешние (`size`), а не те, что были до поворота.
                    // Перемотка — только в крайних третях: двойной тап посередине ничего не проматывает. По краям одиночный
                    // тап ждёт 0,2 с — вдруг это начало двойного (контролы не мелькают), посередине — срабатывает сразу.
                    var lastTapAt = 0L
                    var lastTapSide = 0
                    var pendingTap: kotlinx.coroutines.Job? = null
                    fun atEdge(o: Offset) = currentFullscreen && nearEdge(o, size, EdgeGuard.toPx())
                    detectTapGestures(
                        onPress = { offset ->
                            val p = player
                            if (p != null && !locked && !atEdge(offset) && tapZone(offset.x, size.width) > 0) {
                                var base = 1f
                                val boost = scope.launch {
                                    delay(BoostMs)
                                    // Палец уже едет (свайп, щипок) или видео на паузе — это не «ускорить».
                                    if (touch.moved || !p.isPlaying) return@launch
                                    base = p.playbackParameters.speed
                                    p.setPlaybackSpeed(2f)
                                    boosting = true
                                    controls = false
                                    haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                                }
                                try {
                                    tryAwaitRelease()
                                } finally {
                                    // И при отмене (ушли в PiP, повернули телефон): иначе видео оставалось на ×2.
                                    boost.cancel()
                                    if (boosting) {
                                        p.setPlaybackSpeed(base)
                                        boosting = false
                                    }
                                }
                            }
                        },
                        // Задан, чтобы отпускание после удержания не считалось тапом.
                        onLongPress = {},
                        onTap = { offset ->
                            val side = tapZone(offset.x, size.width)
                            val now = System.currentTimeMillis()
                            when {
                                locked -> unlockAt = now
                                atEdge(offset) -> Unit
                                // Сразу после двойного тапа одиночные тапы продолжают перемотку, как в YouTube.
                                side != 0 && (seekVisible && now - seekAt < 800 || now - lastTapAt < DoubleTapMs && side == lastTapSide) -> {
                                    pendingTap?.cancel()
                                    seek(side)
                                }
                                side == 0 -> {
                                    controls = !controls
                                    touchedAt = now
                                }
                                else -> {
                                    pendingTap?.cancel()
                                    pendingTap = scope.launch {
                                        delay(SingleTapMs)
                                        controls = !controls
                                        touchedAt = System.currentTimeMillis()
                                    }
                                }
                            }
                            lastTapAt = now
                            lastTapSide = side
                        },
                    )
                }
                .onGloballyPositioned { gestureCoords = it }
                .then(
                    if (tv) {
                        Modifier
                            .focusRequester(surfaceFocus)
                            .testTag("player")
                            .onFocusChanged { surfaceFocused = it.isFocused }
                            .onKeyEvent { e ->
                                val side = when (e.key) {
                                    Key.DirectionLeft -> -1
                                    Key.DirectionRight -> 1
                                    else -> 0
                                }
                                // Отпустили ←/→ после удержания — один переход в накопленное место.
                                if (e.type == KeyEventType.KeyUp && side != 0 && holdTarget >= 0) {
                                    player?.seekTo(holdTarget)
                                    holdTarget = -1L
                                    return@onKeyEvent true
                                }
                                if (e.type != KeyEventType.KeyDown) return@onKeyEvent false
                                val repeat = e.nativeKeyEvent.repeatCount
                                when {
                                    !fullscreen -> if (TvKeys.isSelect(e)) {
                                        onFullscreen(true)
                                        true
                                    } else {
                                        false
                                    }
                                    state.error != null -> if (TvKeys.isSelect(e)) {
                                        onRetry()
                                        true
                                    } else {
                                        false
                                    }
                                    // Контролы видны, а фокус у видео (например, пока грузится) — стрелка переводит его на кнопки.
                                    controls && (TvKeys.isDirection(e) || TvKeys.isSelect(e)) -> {
                                        focusControls = true
                                        true
                                    }
                                    TvKeys.isSelect(e) -> {
                                        if (state.skipButton != null) {
                                            onSkip()
                                        } else {
                                            togglePlay()
                                            controls = true
                                            focusControls = true
                                        }
                                        true
                                    }
                                    side != 0 -> {
                                        if (repeat == 0) seek(side) else holdSeek(side, repeat)
                                        true
                                    }
                                    e.key == Key.DirectionUp || e.key == Key.DirectionDown -> {
                                        controls = true
                                        focusControls = true
                                        true
                                    }
                                    else -> false
                                }
                            }
                            .focusable()
                    } else {
                        Modifier
                    },
                )
                .pointerInput(fullscreen) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        touch.moved = false
                        // Заблокировано или палец у края (шторка, «назад», ладонь) — не жест плеера.
                        if (locked || fullscreen && nearEdge(down.position, size, EdgeGuard.toPx())) {
                            touch.moved = true
                            return@awaitEachGesture
                        }
                        // Положение пальца — в координатах окна: плеер сам едет вместе со страницей, и в его
                        // собственных координатах палец «стоял бы на месте» — отсюда были рывки.
                        fun windowY(change: androidx.compose.ui.input.pointer.PointerInputChange): Float =
                            gestureCoords?.takeIf { it.isAttached }?.localToWindow(change.position)?.y ?: change.position.y
                        val startY = windowY(down)
                        val tracker = androidx.compose.ui.input.pointer.util.VelocityTracker()
                        var swipeY = 0f
                        var pan = Offset.Zero
                        var pinchZoom = 1f
                        var vertical = false
                        var pinch = false
                        do {
                            val event = awaitPointerEvent()
                            if (event.changes.count { it.pressed } >= 2) {
                                pinch = true
                                touch.moved = true
                                pinchZoom *= event.calculateZoom()
                                event.changes.forEach { it.consume() }
                                if (fullscreen) {
                                    // Видео следует за пальцами (с лёгким «резиновым» запасом за пределами).
                                    pinching = true
                                    val base = if (fill) currentFillScale else 1f
                                    scope.launch { zoom.snapTo((base * pinchZoom).coerceIn(0.9f, currentFillScale * 1.1f)) }
                                }
                            } else if (!pinch) {
                                pan += event.calculatePan()
                                val change = event.changes.first()
                                val y = windowY(change)
                                tracker.addPosition(change.uptimeMillis, Offset(0f, y))
                                if (pan.getDistance() > viewConfiguration.touchSlop) touch.moved = true
                                // Во весь экран палец должен вести почти отвесно и подальше — случайный мазок не свайп.
                                val slop = viewConfiguration.touchSlop * if (fullscreen) 2f else 1f
                                if (!vertical && !boosting && abs(pan.y) > slop && abs(pan.y) > abs(pan.x) * if (fullscreen) 2f else 1.5f) vertical = true
                                if (vertical) {
                                    event.changes.forEach { it.consume() }
                                    swipeY = y - startY
                                    if (fullscreen) pull = swipeY.coerceAtLeast(0f) else currentSwipe(swipeY)
                                }
                            }
                        } while (event.changes.any { it.pressed })
                        when {
                            pinch && fullscreen && pinchZoom > 1.05f && !fill -> {
                                fill = true
                                hint = lang.pick("Во весь экран", "Zoomed to fill")
                            }
                            pinch && fullscreen && pinchZoom < 0.95f && fill -> {
                                fill = false
                                hint = lang.pick("Исходный размер", "Original size")
                            }
                            vertical -> currentSwipeEnd(swipeY, tracker.calculateVelocity().y)
                        }
                        if (pull != 0f) scope.launch { androidx.compose.animation.core.animate(pull, 0f, animationSpec = Anim.move()) { v, _ -> pull = v } }
                        // После щипка масштаб плавно доезжает до выбранного состояния.
                        pinching = false
                    }
                },
        )

        if (tv && !fullscreen) {
            val frame by androidx.compose.animation.core.animateFloatAsState(if (surfaceFocused) 1f else 0f, Anim.fade(), label = "playerFocus")
            val accent = TubeTheme.colors.accent
            Canvas(Modifier.fillMaxSize()) {
                if (frame > 0.01f) {
                    val w = 4.dp.toPx()
                    drawRoundRect(accent.copy(alpha = frame), Offset(w / 2, w / 2), Size(size.width - w, size.height - w), CornerRadius(12.dp.toPx()), style = androidx.compose.ui.graphics.drawscope.Stroke(w))
                }
            }
        }

        AnimatedVisibility(
            progress.buffering || (state.loading && state.error == null),
            Modifier.align(Alignment.Center),
            enter = fadeIn(Anim.fade()),
            exit = fadeOut(Anim.out()),
        ) {
            CircularProgressIndicator(color = Color.White, strokeWidth = 3.dp, modifier = Modifier.size(44.dp))
        }

        // Перемотка: полукруглая подсветка на стороне тапа, стрелки и сумма секунд.
        AnimatedVisibility(
            seekVisible,
            Modifier.align(if (seekSide > 0) Alignment.CenterEnd else Alignment.CenterStart).fillMaxHeight().fillMaxWidth(0.38f),
            enter = fadeIn(Anim.fade()),
            exit = fadeOut(Anim.out()),
        ) {
            val shape = if (seekSide > 0) {
                RoundedCornerShape(topStartPercent = 50, bottomStartPercent = 50)
            } else {
                RoundedCornerShape(topEndPercent = 50, bottomEndPercent = 50)
            }
            Column(
                Modifier.fillMaxSize().background(Color.White.copy(alpha = 0.14f), shape),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(if (seekSide > 0) TubeIcons.Forward else TubeIcons.Rewind, null, tint = Color.White, modifier = Modifier.size(28.dp))
                Spacer(Modifier.height(4.dp))
                Text(
                    if (seekTotal < 60) "$seekTotal " + lang.plural(seekTotal, "секунда", "секунды", "секунд", "second", "seconds") else Format.millis(seekTotal * 1000L),
                    style = MaterialTheme.typography.labelLarge,
                    color = Color.White,
                )
                // Удержание на пульте: куда попадём, когда кнопку отпустят.
                if (holdTarget >= 0) {
                    Text(
                        Format.millis(holdTarget) + " / " + Format.millis(progress.duration),
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        }
        hint?.let { Pill(it, Modifier.align(Alignment.TopCenter).padding(top = if (fullscreen && controls) 92.dp else 24.dp)) }
        AnimatedVisibility(
            boosting,
            Modifier.align(Alignment.TopCenter).padding(top = 16.dp),
            enter = fadeIn(Anim.fade()) + androidx.compose.animation.scaleIn(Anim.move(), initialScale = 0.8f),
            exit = fadeOut(Anim.out()),
        ) {
            Row(
                Modifier.background(Color.Black.copy(alpha = 0.6f), RoundedPill).padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("2×", style = MaterialTheme.typography.labelLarge, color = Color.White)
                Spacer(Modifier.width(8.dp))
                Icon(TubeIcons.Forward, null, tint = Color.White, modifier = Modifier.size(18.dp))
            }
        }

        // Тонкая полоса просмотренного с отметками SponsorBlock, когда контролы спрятаны (как в YouTube).
        AnimatedVisibility(
            !controls && !fullscreen && state.item?.live != true,
            Modifier.align(Alignment.BottomCenter),
            enter = fadeIn(Anim.fade()),
            exit = fadeOut(Anim.out()),
        ) {
            ThinProgress(progress, visibleSegments(state, settings))
        }

        AnimatedVisibility(controls && !locked && state.error == null, Modifier.fillMaxSize(), enter = fadeIn(androidx.compose.animation.core.tween(90)), exit = fadeOut(Anim.out())) {
            Controls(
                player, state, progress, fullscreen,
                tv = tv, playFocus = playFocus,
                scrub = scrub,
                armed = { armed || tv },
                onLock = {
                    locked = true
                    controls = false
                    unlockAt = System.currentTimeMillis()
                },
                modifier = if (tv) Modifier.focusRequester(controlsFocus).focusGroup() else Modifier,
                onToggle = { touchedAt = System.currentTimeMillis() },
                onFullscreen = onFullscreen, onMinimize = onMinimize, onQuality = onQuality, onPopup = onPopup, onPip = onPip,
                settings = settings,
                fill = fill,
                onFill = {
                    fill = !fill
                    hint = if (fill) lang.pick("Во весь экран", "Zoomed to fill") else lang.pick("Исходный размер", "Original size")
                },
            )
        }

        AnimatedVisibility(
            locked && unlockAt != 0L,
            Modifier.align(Alignment.BottomCenter).padding(bottom = 48.dp),
            enter = fadeIn(Anim.fade()) + slideInVertically(Anim.move()) { it / 2 },
            exit = fadeOut(Anim.out()),
        ) {
            Row(
                Modifier
                    .bouncyClickable(pressedScale = 0.94f) {
                        locked = false
                        unlockAt = 0L
                        controls = true
                        touchedAt = System.currentTimeMillis()
                    }
                    .background(Color.Black.copy(alpha = 0.7f), RoundedPill)
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(TubeIcons.Lock, null, tint = Color.White, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(12.dp))
                Text(tr("Разблокировать экран", "Unlock screen"), style = MaterialTheme.typography.labelLarge, color = Color.White)
            }
        }

        // SponsorBlock: кнопка «Пропустить» и подсказка «Пропущено» с отменой. Во весь экран нижний блок контролов выше —
        // прежние 72dp клали кнопку прямо на полосу и время.
        val lift by androidx.compose.animation.core.animateDpAsState(if (!controls || locked) 20.dp else if (fullscreen) 128.dp else 72.dp, Anim.move(), label = "skipLift")
        val button = state.skipButton.takeIf { !locked }
        AnimatedVisibility(
            button != null,
            Modifier.align(Alignment.BottomEnd).padding(end = if (fullscreen) 28.dp else 16.dp, bottom = lift),
            enter = slideInVertically { it } + fadeIn(),
            exit = slideOutVertically { it } + fadeOut(),
        ) {
            // Последняя метка: кнопка уезжает со своим текстом, а не пропадает сразу.
            var shown by remember { mutableStateOf(button) }
            if (button != null) shown = button
            shown?.let { PillButton(tr("Пропустить: ", "Skip: ") + lang.pick(it.category.ru, it.category.en), onClick = onSkip, icon = TubeIcons.Skip, filled = true, compact = true) }
        }
        val skipped = state.skipped
        AnimatedVisibility(
            skipped != null,
            Modifier.align(Alignment.BottomCenter).padding(bottom = lift),
            enter = slideInVertically { it } + fadeIn(),
            exit = slideOutVertically { it } + fadeOut(),
        ) {
            var shown by remember { mutableStateOf(skipped) }
            if (skipped != null) shown = skipped
            shown?.let {
                Row(
                    Modifier.background(Color.Black.copy(alpha = 0.7f), RoundedPill).padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(tr("Пропущено: ", "Skipped: ") + lang.pick(it.category.ru, it.category.en), style = MaterialTheme.typography.labelLarge, color = Color.White)
                    Spacer(Modifier.width(8.dp))
                    PillButton(tr("Отменить", "Undo"), onClick = onUndoSkip, compact = true, color = Color.White)
                }
            }
        }

        AnimatedVisibility(state.error != null, Modifier.align(Alignment.Center), enter = fadeIn(Anim.fade()), exit = fadeOut(Anim.out())) {
            val error = Format.error(state.error, lang).orEmpty()
            Column(
                Modifier.padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(tr("Видео не загрузилось", "Video failed to load"), style = MaterialTheme.typography.titleMedium, color = Color.White, textAlign = TextAlign.Center)
                Text(error, style = MaterialTheme.typography.bodyMedium, color = Color.White.copy(alpha = 0.75f), textAlign = TextAlign.Center, maxLines = 3, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                PillButton(tr("Повторить", "Retry"), onClick = onRetry, filled = true, compact = true)
            }
        }
    }
}

/** Отступ от выреза камеры — одинаковый с обеих сторон: иначе «пауза» стояла не по центру видео. */
@Composable
private fun cutoutSide(): androidx.compose.ui.unit.Dp {
    val insets = WindowInsets.displayCutout.asPaddingValues()
    val direction = androidx.compose.ui.platform.LocalLayoutDirection.current
    return maxOf(insets.calculateLeftPadding(direction), insets.calculateRightPadding(direction))
}

/** Время «1:23 / 4:56» — единственное, что перерисовывается каждую четверть секунды в контролах. */
@Composable
private fun TimeLabel(progress: PlayerProgress, live: Boolean, scrub: androidx.compose.runtime.LongState) {
    Text(
        if (live) tr("Эфир", "Live") else Format.millis(scrub.longValue.takeIf { it >= 0 } ?: progress.position) + " / " + Format.millis(progress.duration),
        style = MaterialTheme.typography.labelLarge,
        color = Color.White,
    )
}

/** Полоса 3dp внизу плеера; позиция читается только при рисовании — без перекомпоновки. */
@Composable
private fun ThinProgress(progress: PlayerProgress, segments: List<com.tube.player.sponsorblock.Segment>) {
    val accent = TubeTheme.colors.accent
    Canvas(Modifier.fillMaxWidth().height(3.dp)) {
        val duration = progress.duration
        drawRect(Color.White.copy(alpha = 0.25f))
        if (duration <= 0) return@Canvas
        drawRect(accent, size = Size(size.width * (progress.position.toFloat() / duration).coerceIn(0f, 1f), size.height))
        segments.forEach { seg ->
            val x0 = size.width * seg.startMs / duration
            val x1 = size.width * seg.endMs / duration
            drawRect(Color(seg.category.color), Offset(x0, 0f), Size((x1 - x0).coerceAtLeast(2f), size.height))
        }
    }
}

/** Отрезки SponsorBlock, которые видны на полосе (категория не выключена). */
private fun visibleSegments(state: PlaybackState, settings: PlayerSettings) =
    if (settings.sponsorBlock) state.segments.filter { settings.sponsor[it.category] != SegmentAction.Off } else emptyList()

private const val DoubleTapMs = 300L
/** Сколько одиночный тап у края ждёт второго. */
private const val SingleTapMs = 200L
/** Сколько всплывшие кнопки не нажимаются. */
private const val ArmMs = 250L
/** Удержание до ×2 — чуть дольше системного долгого нажатия (0,4 с). */
private const val BoostMs = 500L
/** Полоса у краёв полного экрана, где касания — не жесты плеера. */
private val EdgeGuard = 28.dp

/** Палец сдвинулся или их несколько — общее для двух обработчиков касаний. */
private class TouchState {
    @Volatile var moved = false
}

/** Зона тапа: −1 — левые 35% (назад), 1 — правые 35% (вперёд), 0 — середина. */
internal fun tapZone(x: Float, width: Int): Int = when {
    x < width * 0.35f -> -1
    x > width * 0.65f -> 1
    else -> 0
}

internal fun nearEdge(o: Offset, size: androidx.compose.ui.unit.IntSize, edge: Float): Boolean =
    o.x < edge || o.y < edge || o.x > size.width - edge || o.y > size.height - edge

private val RoundedPill = androidx.compose.foundation.shape.RoundedCornerShape(50)

@Composable
private fun Controls(
    player: Player?,
    state: PlaybackState,
    progress: PlayerProgress,
    fullscreen: Boolean,
    onToggle: () -> Unit,
    onFullscreen: (Boolean) -> Unit,
    onMinimize: () -> Unit,
    onQuality: () -> Unit,
    onPopup: () -> Unit,
    onPip: () -> Unit,
    settings: PlayerSettings,
    fill: Boolean,
    onFill: () -> Unit,
    tv: Boolean = false,
    playFocus: FocusRequester? = null,
    scrub: androidx.compose.runtime.MutableLongState,
    armed: () -> Boolean,
    onLock: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scrubbing by remember { derivedStateOf { scrub.longValue >= 0 } }
    val big = fullscreen && !tv
    Box(modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)).padding(horizontal = if (big) cutoutSide() else 0.dp)) {
        // Сверху: свернуть (во весь экран — растянуть), PiP, качество. Плавающее окно — кнопкой «Окно» под видео.
        Row(
            Modifier.fillMaxWidth().align(Alignment.TopCenter).padding(horizontal = if (tv) 28.dp else if (big) 20.dp else 8.dp, vertical = if (tv) 20.dp else if (big) 16.dp else 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val iconSize = if (big) 52 else 44
            if (fullscreen) {
                // Во весь экран — название видео: страницы под ним не видно.
                Column(Modifier.weight(1f).padding(start = if (tv) 0.dp else 8.dp, end = 16.dp)) {
                    Text(
                        state.item?.title.orEmpty(),
                        style = if (tv) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleMedium,
                        color = Color.White,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                    if (big) state.item?.channel?.takeIf { it.isNotEmpty() }?.let {
                        Text(it, style = MaterialTheme.typography.bodyMedium, color = Color.White.copy(alpha = 0.75f), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    }
                }
                // Телевизор: видео на SurfaceView не масштабируется слоем — «растянуть» там нет, блокировать касания незачем.
                if (big) {
                    ControlIcon(TubeIcons.Lock, tr("Заблокировать экран", "Lock screen"), size = iconSize) { if (armed()) onLock() }
                    ControlIcon(if (fill) TubeIcons.Shrink else TubeIcons.Expand, if (fill) tr("Исходный размер", "Original size") else tr("Растянуть", "Zoom to fill"), size = iconSize) {
                        if (armed()) {
                            onToggle()
                            onFill()
                        }
                    }
                }
            } else {
                ControlIcon(TubeIcons.ChevronDown, tr("Свернуть", "Minimize")) { if (armed()) onMinimize() }
                Spacer(Modifier.weight(1f))
            }
            // Телевизор: «картинка в картинке» пультом не нужна.
            if (!tv) ControlIcon(TubeIcons.Pip, tr("Картинка в картинке", "Picture-in-picture"), size = iconSize) { if (armed()) onPip() }
            ControlIcon(TubeIcons.Gear, tr("Качество", "Quality"), size = iconSize) {
                if (armed()) {
                    onToggle()
                    onQuality()
                }
            }
        }
        // Тянут полосу — вместо кнопок крупно время, на которое попадём.
        if (scrubbing) {
            val from = remember { progress.position }
            Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                val target = scrub.longValue.coerceAtLeast(0)
                val delta = target - from
                Text(Format.millis(target), style = MaterialTheme.typography.headlineMedium, color = Color.White)
                Text((if (delta < 0) "−" else "+") + Format.millis(abs(delta)), style = MaterialTheme.typography.labelLarge, color = Color.White.copy(alpha = 0.8f))
            }
        }
        // В центре: назад 10 с, пауза, вперёд 10 с.
        if (!scrubbing) Row(
            Modifier.align(Alignment.Center),
            horizontalArrangement = Arrangement.spacedBy(if (big) 52.dp else 28.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val sideSize = if (big) 64 else 56
            val playSize = if (big) 76 else 68
            ControlIcon(TubeIcons.Rewind, tr("Назад 10 с", "Back 10 s"), size = sideSize) { onToggle(); player?.seekBack() }
            // Телевизор: кнопка не пропадает на время загрузки — иначе пропадал бы и фокус пульта на ней.
            if (!progress.buffering || tv) {
                ControlIcon(
                    when {
                        progress.ended -> TubeIcons.History
                        progress.playing -> TubeIcons.Pause
                        else -> TubeIcons.Play
                    },
                    if (progress.playing) tr("Пауза", "Pause") else tr("Играть", "Play"),
                    size = playSize,
                    animate = true,
                    modifier = if (playFocus != null) Modifier.focusRequester(playFocus) else Modifier,
                ) {
                    onToggle()
                    if (armed()) player?.let {
                        when {
                            progress.ended -> { it.seekTo(0); it.play() }
                            it.isPlaying -> it.pause()
                            else -> it.play()
                        }
                    }
                }
            } else {
                Spacer(Modifier.size(playSize.dp))
            }
            ControlIcon(TubeIcons.Forward, tr("Вперёд 10 с", "Forward 10 s"), size = sideSize) { onToggle(); player?.seekForward() }
        }
        // Снизу: время, полоса с отрезками SponsorBlock, полный экран.
        // Во весь экран полоса выше: снизу жестовая панель системы, и палец не должен цеплять её.
        Column(
            Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .padding(horizontal = if (fullscreen) 28.dp else 14.dp)
                .padding(top = 6.dp, bottom = if (fullscreen) 36.dp else 6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val live = state.item?.live == true
                TimeLabel(progress, live, scrub)
                Spacer(Modifier.weight(1f))
                // Телевизор: из полного экрана выходят кнопкой «назад»; лишняя кнопка мешала бы пройти ↑ с полосы к «пауза».
                if (!tv) ControlIcon(
                    if (fullscreen) TubeIcons.FullscreenExit else TubeIcons.Fullscreen,
                    if (fullscreen) tr("Выйти из полного экрана", "Exit fullscreen") else tr("Во весь экран", "Fullscreen"),
                    size = if (big) 52 else 44,
                ) { if (armed()) onFullscreen(!fullscreen) }
            }
            if (state.item?.live != true) {
                SeekBar(
                    position = { progress.position },
                    buffered = { progress.buffered },
                    duration = progress.duration,
                    segments = visibleSegments(state, settings),
                    onSeek = { if (armed()) { onToggle(); player?.seekTo(it) } },
                    onScrub = onToggle,
                    scrub = scrub,
                    tv = tv,
                )
            }
        }
    }
}

@Composable
private fun ControlIcon(icon: ImageVector, description: String, size: Int = 44, animate: Boolean = false, modifier: Modifier = Modifier, onClick: () -> Unit) {
    // Крупные кнопки по центру — на полупрозрачном круге, как в плеере YouTube.
    val round = size >= 56
    Box(
        modifier
            .size(size.dp)
            .bouncyClickable(pressedScale = 0.88f, onClick = onClick)
            .then(if (round) Modifier.background(Color.Black.copy(alpha = 0.35f), RoundedPill) else Modifier)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        if (animate) {
            // Пауза ↔ play: быстрое перетекание значков с лёгким масштабом.
            androidx.compose.animation.AnimatedContent(
                icon,
                transitionSpec = {
                    (fadeIn(Anim.fade()) + androidx.compose.animation.scaleIn(Anim.move(), initialScale = 0.7f)) togetherWith
                        (fadeOut(Anim.out()) + androidx.compose.animation.scaleOut(Anim.move(), targetScale = 0.7f))
                },
                label = "playPause",
            ) { target -> Icon(target, null, tint = Color.White, modifier = Modifier.size((size * 0.52f).dp)) }
        } else {
            Icon(icon, null, tint = Color.White, modifier = Modifier.size((size * 0.52f).dp))
        }
    }
}

/** Полоса прокрутки: загружено, просмотрено, цветные отрезки SponsorBlock; тап или перетаскивание — перемотка. */
@Composable
fun SeekBar(
    position: () -> Long,
    buffered: () -> Long,
    duration: Long,
    segments: List<com.tube.player.sponsorblock.Segment>,
    onSeek: (Long) -> Unit,
    onScrub: () -> Unit = {},
    /** Сюда пишется время под пальцем, пока полосу тянут (−1 — не тянут). */
    scrub: androidx.compose.runtime.MutableLongState = remember { mutableLongStateOf(-1L) },
    modifier: Modifier = Modifier,
    /** Пульт: полоса берёт фокус, ←/→ перематывают (удержание — всё быстрее). */
    tv: Boolean = false,
) {
    val accent = TubeTheme.colors.accent
    var dragFraction by remember { mutableFloatStateOf(-1f) }
    var focused by remember { mutableStateOf(false) }
    // Цель перемотки с пульта: позиция плеера обновляется 4 раза в секунду, а нажатия идут чаще — шаги копятся здесь.
    var keyTarget by remember { mutableLongStateOf(-1L) }
    var keyAt by remember { mutableLongStateOf(0L) }
    var holding by remember { mutableStateOf(false) }
    LaunchedEffect(keyAt, holding) {
        if (keyAt != 0L && !holding) {
            delay(1200)
            keyTarget = -1L
        }
    }
    // Полоса ушла с экрана посреди перетаскивания (PiP, поворот) — время под пальцем не должно остаться.
    DisposableEffect(Unit) { onDispose { scrub.longValue = -1L } }
    // Позиция читается внутри рисования — полоса обновляется без перекомпоновки контролов.
    Box(
        modifier
            .fillMaxWidth()
            .height(32.dp)
            .then(
                if (tv) {
                    Modifier
                        .onFocusChanged { focused = it.isFocused }
                        .onKeyEvent { e ->
                            val dir = when (e.key) {
                                Key.DirectionLeft -> -1
                                Key.DirectionRight -> 1
                                else -> 0
                            }
                            if (dir == 0 || duration <= 0) return@onKeyEvent false
                            // Удержание: двигается только отметка; переход — один, когда кнопку отпустили.
                            if (e.type == KeyEventType.KeyUp) {
                                if (holding && keyTarget >= 0) onSeek(keyTarget)
                                holding = false
                                return@onKeyEvent true
                            }
                            if (e.type != KeyEventType.KeyDown) return@onKeyEvent false
                            val repeat = e.nativeKeyEvent.repeatCount
                            val base = if (keyTarget >= 0) keyTarget else position()
                            keyTarget = (base + dir * TvKeys.seekStep(repeat, duration)).coerceIn(0L, duration)
                            keyAt = System.currentTimeMillis()
                            onScrub()
                            if (repeat == 0) onSeek(keyTarget) else holding = true
                            true
                        }
                        .focusable()
                } else {
                    Modifier
                },
            )
            .pointerInput(duration) {
                detectTapGestures { offset -> if (duration > 0) onSeek((offset.x / size.width * duration).toLong()) }
            }
            .pointerInput(duration) {
                detectHorizontalDragGestures(
                    onDragStart = {
                        dragFraction = (it.x / size.width).coerceIn(0f, 1f)
                        if (duration > 0) scrub.longValue = (dragFraction * duration).toLong()
                    },
                    onDragEnd = {
                        if (duration > 0 && dragFraction >= 0) onSeek((dragFraction * duration).toLong())
                        dragFraction = -1f
                        scrub.longValue = -1L
                    },
                    onDragCancel = {
                        dragFraction = -1f
                        scrub.longValue = -1L
                    },
                ) { change, _ ->
                    change.consume()
                    onScrub()
                    dragFraction = (change.position.x / size.width).coerceIn(0f, 1f)
                    if (duration > 0) scrub.longValue = (dragFraction * duration).toLong()
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxWidth().height(14.dp)) {
            val fraction = when {
                dragFraction >= 0 -> dragFraction
                duration <= 0 -> 0f
                keyTarget >= 0 -> keyTarget.toFloat() / duration
                else -> position().toFloat() / duration
            }
            val h = if (focused) 6.dp.toPx() else 4.dp.toPx()
            val y = (size.height - h) / 2
            val r = CornerRadius(h / 2)
            drawRoundRect(Color.White.copy(alpha = 0.25f), Offset(0f, y), Size(size.width, h), r)
            if (duration > 0) {
                drawRoundRect(Color.White.copy(alpha = 0.45f), Offset(0f, y), Size(size.width * (buffered().toFloat() / duration).coerceIn(0f, 1f), h), r)
            }
            drawRoundRect(accent, Offset(0f, y), Size(size.width * fraction.coerceIn(0f, 1f), h), r)
            // Отрезки SponsorBlock — поверх просмотренного, чтобы метка рекламы (зелёная) была видна всегда.
            if (duration > 0) {
                segments.forEach { s ->
                    val x0 = size.width * s.startMs / duration
                    val x1 = size.width * s.endMs / duration
                    drawRect(Color(s.category.color), Offset(x0, y), Size((x1 - x0).coerceAtLeast(2f), h))
                }
            }
            val knob = if (dragFraction >= 0 || focused) 8.dp.toPx() else 6.dp.toPx()
            val center = Offset(size.width * fraction.coerceIn(0f, 1f), size.height / 2)
            // В фокусе пульта — светлый ободок вокруг ползунка: видно, что полоса выбрана.
            if (focused) drawCircle(Color.White, knob + 3.dp.toPx(), center)
            drawCircle(accent, knob, center)
        }
    }
}

/** Цвет категории SponsorBlock — для легенды в настройках. */
fun com.tube.player.sponsorblock.SponsorCategory.composeColor() = Color(color)
