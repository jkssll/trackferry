package com.trackferry.tv

import android.content.Intent
import android.content.pm.PackageManager
import android.view.KeyEvent
import androidx.media3.common.Player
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
    private fun start(touch: Boolean, on: Boolean, check: PlaybackService.(MediaSession) -> Unit = {}) {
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
            service.get().check(session)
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

    @Test fun switchAfterEndStopsWithoutStartingAgain() = start(touch = true, on = true) { session ->
        val player = session.player
        player.setMediaItems(listOf(MediaItem.fromUri("asset:///one"), MediaItem.fromUri("asset:///two")), 1, 0)
        player.play()
        player.prepare()
        player.removeMediaItem(1) // 移除最后一首正在加载的歌，真实播放器进入 ENDED，队列仍有歌
        assertEquals(Player.STATE_ENDED, player.playbackState)
        assertTrue(player.playWhenReady)
        CarMode.choose(RuntimeEnvironment.getApplication(), false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(Player.STATE_IDLE, player.playbackState)
        assertFalse(player.playWhenReady)
        assertEquals(1, player.mediaItemCount)
        player.prepare()
        assertEquals(Player.STATE_BUFFERING, player.playbackState)
        assertFalse(player.playWhenReady)
    }

    @Test fun legacyMediaTogglePausesAnOfflineWait() = start(touch = true, on = true) { session ->
        val player = session.player
        player.setMediaItem(MediaItem.fromUri("asset:///song"))
        player.play()
        CarNet.lost()
        CarNet.stuck(true)
        // Robolectric 不分发平台按键。直接把旧控制器的事件交给服务回调和 Media3 的默认处理。
        val remote = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
            packageName, 1, applicationInfo.uid, 0, 0, true, Bundle.EMPTY, false)
        val event = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        if (!Controls().onMediaButtonEvent(session, remote, event)) androidx.media3.common.util.Util.handlePlayPauseButtonAction(player)
        assertFalse(player.playWhenReady)
        assertEquals(Player.STATE_IDLE, player.playbackState)
    }

    @Test fun notificationTogglePausesAnOfflineWait() = start(touch = true, on = true) { session ->
        val player = session.player
        player.setMediaItem(MediaItem.fromUri("asset:///song"))
        for (code in listOf(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK)) {
            player.play()
            CarNet.lost()
            CarNet.stuck(true)
            onStartCommand(Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT,
                KeyEvent(KeyEvent.ACTION_DOWN, code)), 0, 1)
            shadowOf(Looper.getMainLooper()).idleFor(500, java.util.concurrent.TimeUnit.MILLISECONDS)
            assertFalse(player.playWhenReady)
            assertEquals(Player.STATE_IDLE, player.playbackState)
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
