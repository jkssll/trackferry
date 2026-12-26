package com.trackferry.tv

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.mutableLongStateOf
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
class StageDrawingTest {
    private val stage = StageMotion()
    private val playing = mutableStateOf(false)
    private val signal = FloatArray(Spectrum.BANDS) { if (it < 6) .95f else .38f }

    private fun <T> drawEach(styles: List<T>, draw: @Composable (T, Modifier) -> Unit) {
        val host = StageHost()
        val style = mutableStateOf(styles.first())
        val boundsState = mutableStateOf(1 to 1)
        var rendered: Pair<T, Pair<Int, Int>>? = null
        host.show {
            val (w, h) = boundsState.value
            val current = style.value
            Box(Modifier.requiredSize(w.dp, h.dp).drawBehind {
                rendered = current to (size.width.toInt() to size.height.toInt())
            }) { draw(current, Modifier.fillMaxSize()) }
        }
        val bitmap = Bitmap.createBitmap(960, 540, Bitmap.Config.ARGB_8888)
        val view = host.activity.window.decorView
        fun render() {
            host.advance(3)
            bitmap.eraseColor(0)
            view.draw(Canvas(bitmap))
            assertEquals(style.value to boundsState.value, rendered)
        }
        try {
            for (option in styles) {
                style.value = option
                for (bounds in listOf(1 to 1, 940 to 24, 300 to 300)) {
                    boundsState.value = bounds
                    playing.value = false
                    repeat(90) { stage.advance(null, false, .033f) }
                    render()
                    playing.value = true
                    stage.advance(null, true, .033f)
                    render()
                    repeat(12) { stage.advance(signal, true, .033f) }
                    render()
                    playing.value = false
                    stage.advance(null, false, .033f)
                    render()
                }
            }
            assertTrue(view.isLaidOut)
        } finally {
            host.close()
            Motion.reset()
        }
    }

    @Test fun movingFramesDoNotRecomposeAndStopWhenHiddenOrCalm() {
        Motion.reset()
        val host = StageHost()
        val covered = mutableStateOf(false)
        lateinit var motion: StageMotion
        var compositions = 0
        host.show {
            motion = rememberStageMotion(stageMotionEnabled(covered.value), playing = true, vinyl = true)
            androidx.compose.runtime.SideEffect { compositions++ }
            PlayerCover("Lake", null, Teal, Modifier.requiredSize(240.dp), 20, 40.dp, StageCover.Vinyl, motion)
        }
        try {
            host.advance()
            val before = compositions
            val angle = motion.angle
            host.advance()
            assertTrue(motion.angle > angle)
            assertEquals(before, compositions)
            covered.value = true
            host.advance()
            assertEquals(0f, motion.time)
            covered.value = false
            host.advance()
            assertTrue(motion.time > 0f)
            repeat(120) { Motion.frame(40_000_000L) }
            host.advance()
            assertEquals(0f, motion.time)
        } finally {
            host.close()
            Motion.reset()
        }
    }

    @Test fun wrappedLyricsAndTranslations() {
        val lines = listOf(LyricLine(0, "Prelude"), LyricLine(2000, "One long line that wraps onto the next row\nTranslation"))
        val position = mutableLongStateOf(3100L)
        drawEach(StageLyrics.entries) { style, modifier ->
            LyricFlow(lines, 1, position, 0, false, Teal, modifier, 33.sp, 16.dp, .42f, style)
        }
    }

    @Test fun scenes() = drawEach(StageScene.entries) { style, modifier ->
        PlayerScene(style, null, Teal, playing.value, modifier)
    }

    @Test fun waves() = drawEach(StageWave.entries) { style, modifier ->
        PlayerWave(modifier, style, playing.value, true, Teal, stage, Accent)
    }

    @Test fun covers() = drawEach(StageCover.entries) { style, modifier ->
        PlayerCover("Lake", null, Teal, modifier, 20, 40.dp, style, stage, playing.value)
    }
}
