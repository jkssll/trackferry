package com.trackferry.nativeapp.player

import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import coil.imageLoader
import coil.memory.MemoryCache
import com.google.common.util.concurrent.MoreExecutors
import com.sun.net.httpserver.HttpServer
import com.trackferry.nativeapp.TrackFerryApp
import com.trackferry.nativeapp.model.ArtworkPalette
import com.trackferry.nativeapp.model.Track
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class SessionArtworkTest {
    private val app = ApplicationProvider.getApplicationContext<TrackFerryApp>()
    private val executor = MoreExecutors.listeningDecorator(Executors.newSingleThreadExecutor())
    private val loader = TrackFerryPlaybackService.TrackFerryArtworkBitmapLoader(app, executor)
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val url = app.apiService.coverUrl("http://127.0.0.1:${server.address.port}", "42")
    private val requests = CopyOnWriteArrayList<String>()
    @Volatile private var response: ByteArray? = null
    private val current = track("42", Color.RED)
    private val next = track("online/a%2Fb", Color.BLUE)

    private fun track(id: String, color: Int): Track {
        val c = ComposeColor(color)
        return Track(id, "歌", "歌手", "", "专辑", "", 5000, coverUrl = url, artwork = ArtworkPalette(c, c, c))
    }

    private fun image(color: Int, width: Int = 32) =
        Bitmap.createBitmap(width, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    private fun png(color: Int, width: Int = 32) = ByteArrayOutputStream().also {
        image(color, width).compress(Bitmap.CompressFormat.PNG, 100, it)
    }.toByteArray()

    private fun load(uri: Uri = next.sessionArtworkUri()) = loader.loadBitmap(uri).get(10, TimeUnit.SECONDS)

    @Before fun start() {
        app.playbackStore.setQueue(listOf(current, next), autoPlay = false)
        server.createContext("/") { ex ->
            requests.add(ex.requestURI.toString())
            val bytes = response
            if (bytes == null) ex.sendResponseHeaders(503, -1) else {
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            ex.close()
        }
        server.start()
    }

    @After fun stop() {
        server.stop(0)
        executor.shutdownNow()
    }

    @Test fun onlineUsesOriginalUrlOnceEvenWithACachedImage() {
        app.imageLoader.memoryCache!![MemoryCache.Key(url)] = MemoryCache.Value(image(Color.YELLOW))
        response = png(Color.GREEN)
        assertEquals(Color.GREEN, load().getPixel(0, 0))
        assertEquals(listOf("/api/client/v1/cover/42?size=600"), requests.toList())
    }

    @Test fun onFailureUsesMemoryWithoutAnotherRequest() {
        app.imageLoader.memoryCache!![MemoryCache.Key(url)] = MemoryCache.Value(image(Color.YELLOW, 4096))
        val result = load()
        assertEquals(Color.YELLOW, result.getPixel(0, 0))
        assertTrue(result.width <= 1024)
        assertEquals(result.width, result.height * 128)
        assertEquals(1, requests.size)
    }

    @Test fun offlineReadsAndSamplesTheDiskImage() {
        val offline = next.copy(coverUrl = app.apiService.coverUrl("http://127.0.0.1:1", "disk"))
        val editor = app.imageLoader.diskCache!!.openEditor(offline.coverUrl!!)!!
        editor.data.toFile().writeBytes(png(Color.CYAN, 4096))
        editor.commit()
        val result = load(offline.sessionArtworkUri())
        assertEquals(Color.CYAN, result.getPixel(0, 0))
        assertTrue(result.width <= 1024)
    }

    @Test fun preloadingSharedCoverUsesRequestedPaletteEvenWhenCoverIdIsCurrentTrackId() {
        assertEquals(Color.BLUE, load().getPixel(0, 0))
        assertEquals(Color.RED, load(current.sessionArtworkUri()).getPixel(0, 0))
    }

    @Test fun plainHttpUriMatchesFullCoverUrlAndNeverTheTrackWithTheSameNumber() {
        app.playbackStore.setQueue(listOf(current.copy(coverUrl = null), next), autoPlay = false)
        assertEquals(Color.BLUE, load(Uri.parse(url)).getPixel(0, 0))
    }

    @Test fun customUriUsesTheDecodedTrackIdOnceAndNeverGoesOnline() {
        val noCover = next.copy(coverUrl = null)
        app.playbackStore.setQueue(listOf(current, noCover), autoPlay = false)
        assertEquals(Color.BLUE, load(noCover.sessionArtworkUri()).getPixel(0, 0))
        assertTrue(requests.isEmpty())
    }

    @Test @Config(shadows = [PictureReader::class])
    fun usesEmbeddedPictureFromAnotherDownloadedQualityOfTheRequestedTrack() {
        app.audioCacheManager.putLocalFile(current.id, png(Color.RED), isPinned = true)
        app.audioCacheManager.putLocalFile(next.id, png(Color.YELLOW), "320", isPinned = true)
        assertEquals(Color.YELLOW, load().getPixel(0, 0))
        assertEquals(1, requests.size)
    }

    // Robolectric 自带的 MediaMetadataRetriever 没有实现内嵌图读取。用图片代替音频容器。
    @Implements(MediaMetadataRetriever::class)
    class PictureReader {
        private lateinit var source: File
        @Implementation fun setDataSource(path: String) { source = File(path) }
        @Implementation fun getEmbeddedPicture() = source.readBytes()
        @Implementation fun release() = Unit
    }
}
