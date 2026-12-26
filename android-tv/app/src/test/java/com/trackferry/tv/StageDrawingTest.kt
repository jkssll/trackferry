package com.trackferry.tv

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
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

    @androidx.annotation.OptIn(UnstableApi::class)
    private fun playerSpectrumDiff(style: StageStyle = StageStyle(), calm: Boolean = false, scale: Float = 1f): Pair<Int, Int> {
        Motion.reset()
        Spectrum.clear()
        val brandField = TvBrand::class.java.getDeclaredField("_state").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val brandFlow = brandField.get(TvBrand) as kotlinx.coroutines.flow.MutableStateFlow<TvBrandState>
        val savedBrand = brandFlow.value
        val host = StageHost(scale = scale)
        StagePreferences(host.activity).save(style)
        val fake = object : SimpleBasePlayer(Looper.getMainLooper()) {
            private val item = MediaItemData.Builder("song-1")
                .setMediaItem(MediaItem.Builder().setMediaId("song-1").build())
                .setDurationUs(180_000_000L)
                .build()
            override fun getState(): State = State.Builder()
                .setAvailableCommands(Player.Commands.Builder().addAllCommands().build())
                .setPlayWhenReady(true, PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                .setPlaybackState(Player.STATE_READY)
                .setPlaylist(listOf(item))
                .setCurrentMediaItemIndex(0)
                .setContentPositionMs(PositionSupplier.getConstant(10_000L))
                .build()
        }
        val session = MediaSession.Builder(host.activity, fake).setId("stage-test-${System.nanoTime()}").build()
        val future = MediaController.Builder(host.activity, session.token).buildAsync()
        while (!future.isDone) shadowOf(Looper.getMainLooper()).idle()
        val controller = future.get()
        try {
            brandFlow.value = TvBrandState(preset = "custom", custom = true, customMark = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888))
            if (calm) {
                repeat(120) { Motion.frame(40_000_000L) }
                assertTrue(Motion.calm.value)
            }
            lateinit var composeView: android.view.View
            host.show {
                composeView = LocalView.current
                PlayerScreen(controller, back = {}, libraryChanged = {})
            }
            host.advance(16)
            val root = composeView as ViewRootForTest
            root.measureAndLayoutForTest()
            fun find(node: SemanticsNode): SemanticsNode? {
                if (node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("播放进度") == true) return node
                return node.children.firstNotNullOfOrNull(::find)
            }
            val seek = checkNotNull(find(root.semanticsOwner.unmergedRootSemanticsNode)).boundsInRoot
            val top = (seek.top.toInt() - 72).coerceAtLeast(0)
            val bottom = seek.bottom.toInt().coerceAtMost(composeView.height)
            val left = (seek.left.toInt() + 100).coerceAtLeast(0)
            val right = (seek.right.toInt() - 100).coerceAtMost(composeView.width)

            val quiet = Bitmap.createBitmap(composeView.width, composeView.height, Bitmap.Config.ARGB_8888)
            composeView.draw(Canvas(quiet))

            Spectrum.add(1_000_000L, signal)
            Spectrum.playoutUs = 1_000_000L
            host.advance(16)
            val active = Bitmap.createBitmap(composeView.width, composeView.height, Bitmap.Config.ARGB_8888)
            composeView.draw(Canvas(active))

            var lit = 0
            var minY = Int.MAX_VALUE
            var maxY = -1
            for (y in top until bottom) for (x in left until right) {
                if (active.getPixel(x, y) != quiet.getPixel(x, y)) {
                    lit++
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
            return lit to if (maxY >= minY) maxY - minY else 0
        } finally {
            brandFlow.value = savedBrand
            controller.release()
            session.release()
            host.close()
            Spectrum.clear()
            Spectrum.playoutUs = Long.MIN_VALUE
            Motion.reset()
        }
    }

    @Test fun defaultRidgeWaveStillRisesWhenCalm() {
        val (lit, span) = playerSpectrumDiff(calm = true)
        assertTrue("calm 为 true 且有频谱时，默认山影应当有起伏（lit=$lit,span=$span）", lit > 500 && span >= 12)
    }

    @Test fun defaultStageMatchesOriginalWhenSystemAnimationsOffAndStopsCustomWavesWhenCalm() {
        val (lit, span) = playerSpectrumDiff(calm = true, scale = 0f)
        assertTrue("系统动画关闭时，默认山影仍应有起伏（lit=$lit,span=$span）", lit > 500 && span >= 12)
        val (customLit, _) = playerSpectrumDiff(style = StageStyle(wave = StageWave.Bars), calm = true)
        assertEquals("自选新音波在 calm 为 true 时应保持静止", 0, customLit)
    }
}
