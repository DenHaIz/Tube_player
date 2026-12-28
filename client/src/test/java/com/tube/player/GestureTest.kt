package com.tube.player

import androidx.activity.ComponentActivity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tube.player.data.PlayerSettings
import com.tube.player.player.PlaybackState
import com.tube.player.ui.VideoActions
import com.tube.player.ui.VideoScreen
import com.tube.player.youtube.VideoItem
import com.tube.ui.theme.TubePalette
import com.tube.ui.theme.TubeTheme
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Жесты полного экрана: что срабатывает и что не должно срабатывать от случайного касания. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w860dp-h400dp-xxhdpi")
class GestureTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()
    private val exits = mutableListOf<Boolean>()
    private val lock = "Заблокировать экран"

    @Before
    fun open() {
        val app = ApplicationProvider.getApplicationContext<PlayerApp>()
        compose.setContent {
            TubeTheme(darkTheme = true, palette = TubePalette.Violet) {
                VideoScreen(
                    player = app.container.playback.player,
                    state = PlaybackState(item = VideoItem("https://www.youtube.com/watch?v=aaaaaaaaaaa", "Видео", channel = "Канал")),
                    settings = PlayerSettings(), subscribed = false, fullscreen = true,
                    actions = VideoActions({}, { exits += it }, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}),
                    hideShorts = false,
                )
            }
        }
        idle(1_500)
        // Начинаем со спрятанных кнопок.
        if (count(lock) > 0) tap(0.5f, 0.2f)
        idle(600)
        assertEquals(0, count(lock))
    }

    private fun idle(ms: Long) {
        compose.mainClock.advanceTimeBy(ms)
        compose.waitForIdle()
    }

    private fun count(description: String) = compose.onAllNodesWithContentDescription(description).fetchSemanticsNodes().size
    private fun tap(x: Float, y: Float) = compose.onRoot().performTouchInput { click(Offset(width * x, height * y)) }
    private fun drag(from: Offset, to: Offset, ms: Long) = compose.onRoot().performTouchInput {
        swipe(Offset(width * from.x, height * from.y), Offset(width * to.x, height * to.y), ms)
    }

    @Test
    fun tapsShowControlsButEdgesDoNot() {
        tap(0.005f, 0.5f)
        idle(600)
        assertEquals("край экрана", 0, count(lock))
        tap(0.5f, 0.3f)
        idle(600)
        assertEquals("середина", 1, count(lock))
    }

    @Test
    fun shortOrSlantedSwipeStaysFullscreen() {
        drag(Offset(0.5f, 0.4f), Offset(0.5f, 0.55f), 600)
        idle(600)
        drag(Offset(0.3f, 0.3f), Offset(0.7f, 0.8f), 400)
        idle(600)
        drag(Offset(0.5f, 0.01f), Offset(0.5f, 0.8f), 400)
        idle(600)
        assertEquals(emptyList<Boolean>(), exits)
    }

    @Test
    fun longSwipeDownLeavesFullscreen() {
        drag(Offset(0.5f, 0.25f), Offset(0.5f, 0.8f), 400)
        idle(600)
        assertEquals(listOf(false), exits)
    }

    @Test
    fun lockIgnoresGestures() {
        tap(0.5f, 0.3f)
        idle(600)
        compose.onAllNodesWithContentDescription(lock)[0].performClick()
        idle(4_000)
        drag(Offset(0.5f, 0.25f), Offset(0.5f, 0.8f), 400)
        idle(600)
        assertEquals(emptyList<Boolean>(), exits)
        tap(0.5f, 0.3f)
        idle(600)
        assertEquals("заблокировано — кнопок нет", 0, count(lock))
        compose.onAllNodesWithText("Разблокировать экран")[0].performClick()
        idle(600)
        assertEquals(1, count(lock))
    }
}
