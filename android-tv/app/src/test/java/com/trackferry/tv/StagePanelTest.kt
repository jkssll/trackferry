package com.trackferry.tv

import android.content.Context
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StagePanelTest {
    @Test fun localSelectionsSurviveReopenAndUnknownIdsFallBackSeparately() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val settings = StagePreferences(context)
        assertEquals(StageStyle(), settings.load())
        val chosen = StageStyle(StageScene.Lake, StageCover.Vinyl, StageLyrics.Air, StageWave.Off)
        settings.save(chosen)
        assertEquals(chosen, StagePreferences(context).load())
        context.getSharedPreferences("tv_stage", Context.MODE_PRIVATE).edit().putString("Cover", "unknown").apply()
        assertEquals(chosen.copy(cover = StageCover.Original), StagePreferences(context).load())
    }

    @Test fun remoteCanReachAllChoicesOnTvNarrowAndShortWideScreens() {
        navigate(null)
        navigate(CarFrame(286.dp, 580.dp, Density(1f, 1.15f)))
        navigate(CarFrame(940.dp, 95.dp, Density(1f, 1.15f)))
    }

    @Test fun touchSelectsAndClosesWithFontScaling() {
        val host = StageHost()
        lateinit var view: View
        val style = mutableStateOf(StageStyle())
        var closed = false
        val car = CarFrame(320.dp, 520.dp, Density(1.5f, 1.15f))
        host.show {
            view = LocalView.current
            CompositionLocalProvider(LocalCarFrame provides car, LocalGlassEffects provides false) {
                CarScaled {
                    Box(Modifier.size(car.width, car.height).carLayer { closed = true }) {
                        StagePanel(style.value, { style.value = it }, { closed = true })
                    }
                }
            }
        }
        fun tap(label: String) {
            fun find(node: SemanticsNode): SemanticsNode? {
                val text = node.config.getOrNull(SemanticsProperties.Text)
                if (text?.any { it.text == label } == true ||
                    node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true) return node
                return node.children.firstNotNullOfOrNull(::find)
            }
            val root = view as ViewRootForTest
            root.measureAndLayoutForTest()
            val tree = root.semanticsOwner.unmergedRootSemanticsNode
            val node = checkNotNull(find(tree)) { label }
            val bounds = node.boundsInRoot
            assertTrue(label, !bounds.isEmpty)
            val now = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(now, SystemClock.uptimeMillis(), action, bounds.center.x, bounds.center.y, 0)
                view.dispatchTouchEvent(event)
                event.recycle()
                host.advance(2)
            }
            host.advance()
        }
        try {
            host.advance()
            tap(StageGroup.Cover.title)
            tap(StageCover.Vinyl.label)
            assertEquals(StageCover.Vinyl, style.value.cover)
            assertTrue(!closed)
            tap("关闭舞台")
            assertTrue(closed)
        } finally {
            host.close()
        }
    }

    private fun navigate(car: CarFrame?) {
        val host = StageHost()
        val style = mutableStateOf(StageStyle())
        lateinit var focus: FocusManager
        lateinit var input: androidx.compose.ui.input.InputModeManager
        host.show {
            focus = LocalFocusManager.current
            input = LocalInputModeManager.current
            CompositionLocalProvider(LocalCarFrame provides car, LocalGlassEffects provides false) {
                CarScaled {
                    Box(Modifier.size(car?.width ?: 960.dp, car?.height ?: 540.dp)) {
                        StagePanel(style.value, { style.value = it }, {})
                    }
                }
            }
        }
        fun settle() = host.advance()
        fun move(direction: FocusDirection) {
            assertTrue("focus stalled at " + style.value + " going " + direction, focus.moveFocus(direction))
            settle()
        }
        try {
            settle()
            input.requestInputMode(InputMode.Keyboard)
            settle()
            assertEquals(StageStyle(), style.value)
            move(FocusDirection.Left)
            assertEquals(StageScene.Lake, style.value.scene)
            for (group in StageGroup.entries) {
                if (group != StageGroup.Scene) {
                    val before = style.value
                    move(FocusDirection.Up)
                    move(FocusDirection.Right)
                    move(FocusDirection.Down)
                    assertEquals(before, style.value)
                    if (group == StageGroup.Lyrics) move(FocusDirection.Left)
                }
                for ((i, choice) in group.choices.withIndex()) {
                    if (i != 0) move(FocusDirection.Right)
                    assertEquals(choice, group.current(style.value))
                }
            }
        } finally {
            host.close()
        }
    }
}
