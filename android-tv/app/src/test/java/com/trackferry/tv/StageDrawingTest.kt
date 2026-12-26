package com.trackferry.tv

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.mutableLongStateOf
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StageDrawingTest {
    private val stage = StageMotion()
    private val signal = FloatArray(Spectrum.BANDS) { if (it < 6) .95f else .38f }

    private fun <T> drawEach(styles: List<T>, draw: @Composable (T, Modifier) -> Unit) {
        val host = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val style = mutableStateOf(styles.first())
        val size = mutableStateOf(1 to 1)
        host.get().setContent {
            val (w, h) = size.value
            Box(Modifier.requiredSize(w.dp, h.dp)) { draw(style.value, Modifier.fillMaxSize()) }
        }
        val bitmap = Bitmap.createBitmap(960, 540, Bitmap.Config.ARGB_8888)
        val view = host.get().window.decorView
        fun render() {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
            bitmap.eraseColor(0)
            view.draw(Canvas(bitmap))
        }
        try {
            for (option in styles) {
                style.value = option
                for (bounds in listOf(1 to 1, 940 to 24, 300 to 300)) {
                    size.value = bounds
                    repeat(90) { stage.advance(null, false, .033f) }
                    render()
                    stage.advance(null, true, .033f)
                    render()
                    repeat(12) { stage.advance(signal, true, .033f) }
                    render()
                    stage.advance(null, false, .033f)
                    render()
                }
            }
            assertTrue(view.isLaidOut)
        } finally {
            host.pause().stop().destroy()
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
        PlayerScene(style, null, Teal, playing = false, modifier)
    }

    @Test fun waves() = drawEach(StageWave.entries) { style, modifier ->
        PlayerWave(modifier, style, playing = true, animate = true, Teal, stage, Accent)
    }

    @Test fun covers() = drawEach(StageCover.entries) { style, modifier ->
        PlayerCover("Lake", null, Teal, modifier, 20, 40.dp, style, stage)
    }
}
