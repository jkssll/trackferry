package com.trackferry.tv

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import javax.net.ssl.SSLHandshakeException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], manifest = Config.NONE)
@androidx.annotation.OptIn(UnstableApi::class)
class CarServiceTest {
    @Test fun identityFailureBlocksDerivedClientsUntilVerified() {
        assertFalse(needsVerification(java.net.ConnectException()))
        assertTrue(needsVerification(SSLHandshakeException("tls")))
        assertTrue(needsVerification(IdentityMismatch()))
        val server = Server("https://music.example.com/".toHttpUrl(), "家", "a", web = true)
        server.verifyBeforeUse = true
        var sent = 0
        val http = server.guarded(OkHttpClient()).newBuilder().addInterceptor { chain ->
            sent++
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("OK").code(200).body("".toResponseBody()).build()
        }.build()
        val request = Request.Builder().url(server.address).header("Authorization", "test").build()
        assertThrows(IOException::class.java) { http.newCall(request).execute().close() }
        assertEquals(0, sent)
        server.verifyBeforeUse = false
        http.newCall(request).execute().close()
        assertEquals(1, sent)
    }

    @Test fun samePlayerSwitchesBufferAndRetryOnEachPrepare() {
        val context = RuntimeEnvironment.getApplication()
        val control = ModeLoadControl(carLoadControl(context))
        val retry = CarRetry()
        val id = PlayerId.UNSET
        val timeline = SinglePeriodTimeline(200_000_000, true, false, false, null, MediaItem.fromUri(MEDIA_ORIGIN))
        val params = LoadControl.Parameters(id, timeline, MediaSource.MediaPeriodId(timeline.getUidOfPeriod(0)),
            0, 55_000_000L, 1f, true, false, C.TIME_UNSET, C.TIME_UNSET)
        for (car in listOf(false, true, false)) {
            CarMode.choose(context, car)
            control.onPrepared(id)
            assertEquals(car, control.shouldContinueLoading(params))
            assertEquals(car, retry.getMinimumLoadableRetryCount(C.DATA_TYPE_MEDIA) > 3)
            control.onStopped(id)
        }
        control.onReleased(id)
    }
}
