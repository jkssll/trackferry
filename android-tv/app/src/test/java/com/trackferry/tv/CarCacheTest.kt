package com.trackferry.tv

import android.graphics.Bitmap
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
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
    private val extras = mutableListOf<String>()
    private val fake = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val path = request.url.encodedPath
        if (path.endsWith("/sync") || path.endsWith("/resolve")) {
            return@addInterceptor Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .message("test").code(if (path.endsWith("/sync")) 401 else 200).body("<html>".toResponseBody()).build()
        }
        if (!path.endsWith("/audio")) {
            extras += path
            val data = if (path.endsWith("/cover/album")) java.io.ByteArrayOutputStream().apply {
                Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, this)
            }.toByteArray() else """{"lyrics":"[00:01]小路","offset_ms":100}""".toByteArray()
            return@addInterceptor Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("OK").code(200)
                .body(data.toResponseBody()).build()
        }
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
        NasPlayback.revoked.value = false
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

    @Test fun reusedSourceForwardsHeadersAndNewTransferListeners() {
        val from = source()
        val spec = DataSpec(mediaUri("1", "", ""))
        try {
            from.open(spec)
            assertEquals(type, from.responseHeaders["Content-Type"]?.single())
        } finally { from.close() }

        var received = 0
        from.addTransferListener(object : TransferListener {
            override fun onTransferInitializing(source: DataSource, spec: DataSpec, network: Boolean) {}
            override fun onTransferStart(source: DataSource, spec: DataSpec, network: Boolean) {}
            override fun onBytesTransferred(source: DataSource, spec: DataSpec, network: Boolean, bytes: Int) {
                if (network) received += bytes
            }
            override fun onTransferEnd(source: DataSource, spec: DataSpec, network: Boolean) {}
        })
        try {
            from.open(spec)
            val read = from.read(ByteArray(10), 0, 10)
            assertTrue(read > 0)
            assertEquals(read, received)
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

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun preloadedTrackGetsArtworkAndLyricsBeforeItPlays() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val player = ExoPlayer.Builder(app).build()
        try {
            val songs = listOf(NasTrack(1, "当前", "", "", "", 0), NasTrack(2, "接下来", "", "", "", 0, "album"))
            player.setMediaItems(songs.map { it.mediaItem(true) })
            CarStore.writer(2, 320)!!.cache()
            coroutineScope { CarDriver(player, this).step() }
            assertEquals(2, extras.size)
            assertEquals(listOf(320), rates)
            assertTrue(CarStore.used.value > 100L)
            CarStore.release()
            CarStore.open(app)
            CarNet.lost()
            val offline = NasConnection(link, fake)
            assertNotNull(offline.artwork("album", true))
            assertEquals(100L, offline.lyrics(2).offset)
            assertTrue(offline.lyrics(2).lines.isNotEmpty())
            assertTrue(offline.lyrics(1).lines.isEmpty())
            assertEquals(2, extras.size)
        } finally {
            player.release()
            Dispatchers.resetMain()
        }
    }

    @Test fun offlineWaitStopsLoadingAndOnlyResumesIfStillWanted() = runTest {
        val player = ExoPlayer.Builder(app).setMediaSourceFactory(DefaultMediaSourceFactory {
            ByteArrayDataSource(ByteArray(100))
        }).build()
        val driver = CarDriver(player, this)
        try {
            player.setMediaItems((1L..3L).map { NasTrack(it, "歌", "", "", "", 0).mediaItem(true) }, 2, 0)
            CarNet.lost()
            player.play()
            player.prepare()
            driver.step()
            assertTrue(CarNet.stuck.value)
            assertEquals(Player.STATE_IDLE, player.playbackState)
            player.pause()
            CarNet.back()
            driver.online()
            assertFalse(player.playWhenReady)
            assertEquals(Player.STATE_IDLE, player.playbackState)
            player.play()
            player.prepare()
            CarNet.lost()
            driver.step()
            assertEquals(Player.STATE_IDLE, player.playbackState)
            CarNet.back()
            driver.online()
            assertEquals(Player.STATE_BUFFERING, player.playbackState)
            CarStore.writer(1, 320)!!.cache()
            CarNet.lost()
            driver.step()
            assertEquals(0, player.currentMediaItemIndex)
            assertFalse(CarNet.stuck.value)
        } finally { driver.stop(); player.release() }
    }

    @Test fun backgroundRejectionRemovesPairingAndStoredAudioWithoutAnActivity() = runTest {
        CarStore.writer(1, 320)!!.cache()
        val credentials = app.getSharedPreferences("tv_connection", 0)
        credentials.edit().putString("link", "test").apply()
        val player = ExoPlayer.Builder(app).build()
        try {
            player.setMediaItem(NasTrack(1, "歌", "", "", "", 0).mediaItem(true))
            player.play()
            coroutineScope {
                val remote = TvRemote(app, player, this) {}
                remote.begin()
                try { NasPlayback.revoked.first { it } } finally { remote.close() }
            }
            assertFalse(credentials.contains("link"))
            assertNull(NasPlayback.connection)
            assertEquals(0L, CarStore.used.value)
            assertEquals(0, player.mediaItemCount)
        } finally { player.release() }
    }

    @Test fun htmlOnRestoreKeepsLocalQueueAtRestWithoutFetchingAudio() = runTest {
        val song = NasTrack(1, "上次的歌", "", "", "", 0)
        CarStore.keepQueue(listOf(song), link)
        app.getSharedPreferences("tv_playback", 0).edit().putString("a", """{"position_ms":1234}""")
            .putString("a:queue", """[{"id":1}]""").apply()
        val player = ExoPlayer.Builder(app).setMediaSourceFactory(DefaultMediaSourceFactory {
            ByteArrayDataSource(ByteArray(100))
        }).build()
        try {
            coroutineScope {
                val remote = TvRemote(app, player, this) {}
                remote.begin()
                try {
                    suspendCancellableCoroutine { ready ->
                        player.addListener(object : Player.Listener {
                            override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
                                player.removeListener(this)
                                ready.resumeWith(Result.success(Unit))
                            }
                        })
                    }
                    assertTrue(CarNet.offline.value)
                    assertEquals(song.title, player.currentMediaItem?.mediaMetadata?.title)
                    assertEquals(1234L, player.currentPosition)
                    assertEquals(Player.STATE_IDLE, player.playbackState)
                    assertFalse(player.playWhenReady)
                } finally { remote.close() }
            }
        } finally { player.release() }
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
        assertEquals("128", CarStore.playingCopy(spec.uri)?.getQueryParameter("kbps"))
        CarStore.ended(spec.uri)
        assertNull(CarStore.playingCopy(spec.uri))
        assertEquals(320.toByte(), read(spec))
        assertEquals(listOf(128, 320), rates)
    }
}
