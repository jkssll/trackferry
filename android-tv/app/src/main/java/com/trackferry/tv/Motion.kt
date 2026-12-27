package com.trackferry.tv

import android.animation.ValueAnimator
import android.app.ActivityManager
import android.os.Build
import android.hardware.display.DisplayManager
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner

internal enum class MotionMode(val label: String, val description: String) {
    Auto("自动", "根据流畅度调整，优先保留画面效果"),
    Full("始终完整", "保留全部动效，较慢的设备可能会卡顿"),
    Simple("简化", "关闭背景流动和通透动效，音波仍跟着音乐变化"),
}

internal enum class MotionTier { Full, Reduced, Simple }

/** 只看实际到达的 vsync，不拿有意跳过的绘制帧计时。每个窗口至少两秒。 */
internal class Motion(private val changed: (Motion) -> Unit = {}) {
    var tier by mutableStateOf(MotionTier.Full)
        private set
    var hz = 60f
        private set
    var averageNs = 0L
        private set
    var style = StageStyle()
    private var automatic = true
    private var period = 16_666_667L
    private var warmup = 4_500_000_000L
    private var frames = 0
    private var total = 0L
    private var slow = 0
    private var smooth = 0

    fun configure(mode: MotionMode, lowRam: Boolean, animations: Boolean, refresh: Float) {
        hz = refresh.takeIf { it.isFinite() && it > 0f } ?: 60f
        period = (1e9 / hz).toLong()
        val simple = !animations || mode == MotionMode.Simple || (mode == MotionMode.Auto && lowRam)
        automatic = mode == MotionMode.Auto && !simple
        change(if (simple) MotionTier.Simple else MotionTier.Full)
        interrupt()
    }

    /** 换曲或重进播放页给自动简化的设备一次重试。面板和暂停只隔离采样。 */
    fun interrupt(retry: Boolean = false) {
        if (retry && automatic && tier == MotionTier.Simple) change(MotionTier.Reduced)
        warmup = maxOf(warmup, 2_000_000_000L)
        frames = 0
        total = 0L
        slow = 0
        smooth = 0
    }

    private fun change(next: MotionTier) {
        if (tier == next) return
        tier = next
        changed(this)
        slow = 0
        smooth = 0
    }

    fun frame(ns: Long) {
        if (!automatic || tier == MotionTier.Simple) return
        if (ns !in 1..250_000_000L) { interrupt(); return }
        if (warmup > 0L) { warmup -= ns; return }
        frames++
        total += ns
        if (total < 2_000_000_000L) return
        averageNs = total / frames
        frames = 0
        total = 0L
        // 降频后，只有持续低于约 12 fps、且确实落后于屏幕很多，才停掉装饰动效。
        val limit = if (tier == MotionTier.Full) period * 17 / 10 else maxOf(83_000_000L, period * 5 / 2)
        slow = if (averageNs > limit) slow + 1 else 0
        smooth = if (averageNs < period * 12 / 10) smooth + 1 else 0
        if (slow >= 3) change(if (tier == MotionTier.Full) MotionTier.Reduced else MotionTier.Simple)
        if (smooth >= 5) change(MotionTier.Full)
    }

    fun interval(normal: Long): Long = when (tier) {
        MotionTier.Full -> normal
        MotionTier.Reduced -> maxOf(normal * 2, 63_000_000L, period * 19 / 10)
        MotionTier.Simple -> 120_000_000L
    }
}

/** 一个窗口仅申请一次帧回调。按需读取同一份频谱，绘制频率与采样频率分开。 */
internal class MotionFrames(val motion: Motion) {
    fun interface Draw { fun MotionFrames.render(dt: Float) }
    class Tick(val interval: Long, val sample: Boolean, val media: Boolean = false, val draw: Draw) {
        var last = 0L
    }

    private val listeners = ArrayList<Tick>()
    private var samplers = 0
    private var alternate = false
    var dialogs by mutableIntStateOf(0)
    var active by mutableStateOf(false)
        private set
    var now = 0L
        private set
    private var last = 0L
    private val raw = FloatArray(Spectrum.BANDS)
    private var sampled = false
    private var heard = false
    fun spectrum(): FloatArray? {
        if (!sampled) { heard = Spectrum.now(raw); sampled = true }
        return if (heard) raw else null
    }

    fun add(tick: Tick) {
        listeners.add(tick)
        if (tick.sample) samplers++
        active = true
    }

    fun remove(tick: Tick) {
        listeners.remove(tick)
        active = listeners.isNotEmpty()
        if (tick.sample) {
            samplers--
            if (samplers == 0) motion.interrupt()
        }
    }

    fun pause() {
        motion.interrupt()
        last = 0L
        listeners.forEach { it.last = 0L }
    }

    fun frame(time: Long) {
        if (last != 0L && time - last !in 1..250_000_000L) pause()
        if (last != 0L && samplers > 0) motion.frame(time - last)
        alternate = last != 0L && motion.tier == MotionTier.Reduced && !alternate
        last = time
        sampled = false
        now = time
        for (i in listeners.indices) {
            val tick = listeners[i]
            if (tick.last == 0L) { tick.last = time; continue }
            val dt = time - tick.last
            // 媒体位置和歌词始终沿用约 33ms 的精度。
            if (alternate && !tick.media) continue
            val interval = if (tick.media) tick.interval else motion.interval(tick.interval)
            if (dt < interval) continue
            tick.last = time
            with(tick.draw) { render(dt / 1e9f) }
        }
    }
}

internal val LocalFrames = staticCompositionLocalOf<MotionFrames?> { null }

@Composable
internal fun MotionHost(content: @Composable () -> Unit) {
    val view = LocalView.current
    val context = view.context
    val frames = remember(view) {
        MotionFrames(Motion { m ->
            val s = m.style
            Log.i("TrackFerry", "motion hz=${m.hz} avgMs=${m.averageNs / 1e6f} tier=${m.tier} " +
                "stage=${s.scene.id}/${s.cover.id}/${s.lyrics.id}/${s.wave.id}")
        }.apply { style = StagePreferences(context).load() })
    }
    val mode by ScreenSettings.motion.collectAsState()
    val lowRam = remember(view) { context.getSystemService(ActivityManager::class.java).isLowRamDevice }
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val resumed = lifecycle.isAtLeast(Lifecycle.State.RESUMED)
    var refresh by remember(view) { mutableFloatStateOf(view.display?.refreshRate ?: 60f) }
    DisposableEffect(view, resumed) {
        val displays = context.getSystemService(DisplayManager::class.java)
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(id: Int) {}
            override fun onDisplayRemoved(id: Int) {}
            override fun onDisplayChanged(id: Int) {
                val display = view.display ?: return
                if (display.displayId == id) refresh = display.refreshRate
            }
        }
        displays.registerDisplayListener(listener, null)
        view.display?.let { refresh = it.refreshRate }
        onDispose { displays.unregisterDisplayListener(listener) }
    }
    LaunchedEffect(frames, mode, refresh) {
        val scale = coroutineContext[MotionDurationScale]
        snapshotFlow { scale == null || scale.scaleFactor > 0f }.collect { enabled ->
            val system = Build.VERSION.SDK_INT < 26 || ValueAnimator.areAnimatorsEnabled()
            frames.motion.configure(mode, lowRam, enabled && system, refresh)
        }
    }
    val running = resumed && frames.active && frames.dialogs == 0
    LaunchedEffect(frames, running) {
        frames.pause()
        val advance = frames::frame
        if (running) while (true) withFrameNanos(advance)
    }
    val effects by remember(frames) { derivedStateOf { frames.motion.tier != MotionTier.Simple } }
    CompositionLocalProvider(LocalFrames provides frames, LocalGlassEffects provides effects, content = content)
}

@Composable
internal fun MotionTick(
    running: Boolean, interval: Long = 0L, sample: Boolean = false, video: Boolean = false,
    media: Boolean = false, draw: MotionFrames.Draw,
) {
    val frames = LocalFrames.current ?: return
    if (!running || (!video && LocalMvHost.current?.show != null)) return
    val latest by rememberUpdatedState(draw)
    DisposableEffect(frames, interval, sample, media) {
        val tick = MotionFrames.Tick(interval, sample, media) { dt -> with(latest) { render(dt) } }
        frames.add(tick)
        onDispose { frames.remove(tick) }
    }
}
