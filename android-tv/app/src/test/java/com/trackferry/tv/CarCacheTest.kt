package com.trackferry.tv

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSpec
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], manifest = Config.NONE)
@androidx.annotation.OptIn(UnstableApi::class)
class CarCacheTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val link = TvLink(Server("https://music.example.com/".toHttpUrl(), "家", "a", web = true), "test")
    private var type = "audio/mpeg"
    private var wrongRange = false
    private val rates = mutableListOf<Int>()
    private val fake = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val rate = request.url.queryParameter("kbps")?.toInt() ?: 0
        rates.add(rate)
        val start = request.header("Range")?.substringAfter('=')?.substringBefore('-')?.toInt() ?: 0
        val bytes = ByteArray(100 - start) { rate.toByte() }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("OK").code(206)
            .header("Content-Type", type).header("Content-Length", bytes.size.toString())
            .header("Content-Range", "bytes " + (if (wrongRange) 0 else start) + "-99/100")
            .body(bytes.toResponseBody(type.toMediaType())).build()
    }.build()

    @Before fun prepare() {
        NasPlayback.connection = NasConnection(link, fake)
        CarMode.choose(app, CarKeep.Half)
        CarMode.choose(app, true)
        CarStore.open(app)
    }
    @After fun clean() {
        CarStore.wipe()
        CarStore.release()
        CarMode.choose(app, false)
        CarNet.reset()
        NasPlayback.connection = null
    }

    private fun source() = CarStore.Source(ByteArrayDataSource(byteArrayOf(1)))
    private fun read(spec: DataSpec): Byte {
        val from = source()
        val buffer = ByteArray(100)
        try {
            from.open(spec)
            while (from.read(buffer, 0, buffer.size) != C.RESULT_END_OF_INPUT) { }
            return buffer[0]
        } finally { from.close() }
    }

    @Test fun wrongRangeNeverFillsAHoleAndClearStopsAnOpenSink() {
        val spec = DataSpec(mediaUri("1", "", ""))
        wrongRange = true
        assertThrows(IOException::class.java) { read(spec.subrange(25)) }
        assertEquals(0L, CarStore.used.value)
        wrongRange = false
        val from = source()
        from.open(spec)
        assertEquals(10, from.read(ByteArray(10), 0, 10))
        CarStore.clear(null)
        assertEquals(90, from.read(ByteArray(90), 0, 90))
        from.close()
        assertTrue(CarStore.stored(1).isEmpty())
        assertEquals(0L, CarStore.used.value)
    }

    @Test fun lateNameSurvivesReopenAndPendingDeletionSurvivesPowerLoss() {
        CarStore.writer(1, 320)!!.cache()
        CarStore.describe(NasTrack(1, "短歌", "", "", "", 0))
        CarStore.release()
        CarStore.open(app)
        assertEquals("短歌", CarStore.songs.value.single().song.title)
        CarStore.clear(1)
        assertTrue(CarStore.songs.value.isEmpty())
        CarStore.release()
        CarStore.open(app)
        assertTrue(CarStore.stored(1).isEmpty())
        assertEquals(0L, CarStore.used.value)
    }

    @Test fun aLoginPageCannotInvalidateGoodAudio() {
        CarStore.writer(1, 320)!!.cache()
        type = "text/html"
        assertThrows(IOException::class.java) { CarStore.check(1, Long.MAX_VALUE) }
        assertEquals(setOf(320), CarStore.stored(1))
    }

    @Test fun rangeReopensKeepTheCopyUntilThisPlayEnds() {
        CarStore.writer(1, 128)!!.cache()
        val spec = DataSpec(mediaUri("1", "", ""))
        CarNet.lost()
        assertEquals(128.toByte(), read(spec))
        CarNet.back()
        assertEquals(128.toByte(), read(spec.subrange(25)))
        CarStore.ended(spec.uri)
        assertEquals(320.toByte(), read(spec))
        assertEquals(listOf(128, 320), rates)
    }
}
