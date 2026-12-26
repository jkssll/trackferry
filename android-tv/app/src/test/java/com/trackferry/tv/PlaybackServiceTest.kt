package com.trackferry.tv

import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.session.MediaSession
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], manifest = Config.NONE, qualifiers = "finger")
@androidx.annotation.OptIn(UnstableApi::class)
class PlaybackServiceTest {
    private fun start(touch: Boolean, on: Boolean, check: (MediaSession) -> Unit = {}) {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_TOUCHSCREEN, touch)
        // 同一个进程里入口一旦显示就不会再隐藏。每次模拟冷启动。
        (CarMode.offered as MutableStateFlow).value = false
        app.getSharedPreferences("car", 0).edit().putBoolean("on", on).putString("keep", CarKeep.Off.key).apply()
        val service = Robolectric.buildService(PlaybackService::class.java).create()
        try {
            val controller = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                app.packageName, 1, 1, 1, 1, true, Bundle.EMPTY, false)
            val session = requireNotNull(service.get().onGetSession(controller))
            assertTrue(session.player is ExoPlayer)
            assertEquals(touch, CarMode.offered.value)
            assertEquals(on, CarMode.on.value)
            check(session)
        } finally {
            service.destroy()
            CarMode.choose(app, false)
            CarStore.release()
        }
    }

    @Test fun hiddenEntryCanBeUnlockedWhileRunning() = start(touch = false, on = false) { session ->
        val original = session.player
        original.setMediaItem(MediaItem.fromUri("asset:///song"), 1234)
        CarMode.offer()
        CarMode.choose(RuntimeEnvironment.getApplication(), true)
        shadowOf(Looper.getMainLooper()).idle()
        assertNotSame(original, session.player)
        assertEquals(1234L, session.player.currentPosition)
    }

    @Test fun touchWithCarModeOffKeepsPlayerAcrossSwitches() = start(touch = true, on = false) { session ->
        val original = session.player
        original.setMediaItem(MediaItem.fromUri("asset:///song"), 1234)
        for (on in listOf(true, false)) {
            CarMode.choose(RuntimeEnvironment.getApplication(), on)
            shadowOf(Looper.getMainLooper()).idle()
            assertSame(original, session.player)
            assertEquals(1234L, session.player.currentPosition)
        }
    }

    @Test fun touchWithCarModeOn() = start(touch = true, on = true)

    @Test fun forwardsEveryCurrentLoadControlMethod() {
        for (method in LoadControl::class.java.methods) {
            if (method.isAnnotationPresent(java.lang.Deprecated::class.java)) continue
            ModeLoadControl::class.java.getDeclaredMethod(method.name, *method.parameterTypes)
        }
    }
}
