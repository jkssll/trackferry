package com.trackferry.tv

import android.net.ConnectivityManager
import android.os.SystemClock
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], manifest = Config.NONE)
class CarKeeperTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val pool = Executors.newFixedThreadPool(6)
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val counts = ConcurrentHashMap<Long, Int>()
    private val playing = AtomicInteger()
    private val peak = AtomicInteger()
    private val list = Collection("路上", "playlist", "p")
    @Volatile private var stopAfter = 60
    @Volatile private var status = 200
    @Volatile private var count = 300
    private lateinit var nas: NasConnection

    @Before fun start() {
        server.executor = pool
        server.createContext("/") { exchange ->
            exchange.use {
                val uri = it.requestURI
                val audio = uri.path.endsWith("/audio")
                val id = if (audio) uri.query.substringAfter("track=").substringBefore('&').toLong() else 0L
                if (audio) {
                    peak.accumulateAndGet(playing.incrementAndGet(), ::maxOf)
                    counts.merge(id, 1, Int::plus)
                    Thread.sleep(5)
                    playing.decrementAndGet()
                    if (counts.size >= stopAfter) { CarNet.lost(); return@use }
                }
                val bytes = when {
                    uri.path.endsWith("/queue") -> {
                        val songs = (1..count).joinToString(",") { n -> """{"id":$n,"title":"歌$n","duration_ms":180000}""" }
                        """{"tracks":[$songs,{"id":0,"title":"在线","online":"x"}]}""".toByteArray()
                    }
                    audio -> ByteArray(512) { id.toByte() }
                    else -> "{}".toByteArray()
                }
                it.responseHeaders.add("Content-Type", if (audio) "audio/mpeg" else "application/json")
                it.sendResponseHeaders(if (audio) status else 200, bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        server.start()
        nas = NasConnection(TvLink(Server("http://127.0.0.1:${server.address.port}/".toHttpUrl(), "家", "a", true), "test"))
        NasPlayback.connection = nas
        CarMode.choose(app, CarKeep.Off)
        CarMode.choose(app, true)
    }

    @After fun stop() {
        CarKeeper.grant(false)
        CarStore.release()
        CarMode.choose(app, false)
        NasPlayback.connection = null
        CarNet.reset()
        server.stop(0)
        pool.shutdownNow()
    }

    private suspend fun await(ready: (KeepProgress) -> Boolean) = withTimeout(30000) {
        while (!ready(CarKeeper.state.value)) {
            ShadowSystemClock.advanceBy(Duration.ofMillis(200))
            CarKeeper.wake()
            delay(25)
        }
        CarKeeper.state.value
    }

    @Test fun localServerResumesThreeHundredAfterLossAndReopenWithoutRestartingFinishedSongs() = runBlocking {
        CarKeeper.allowMetered(app, true)
        assertEquals(1, CarKeeper.select(app, list))
        fun begin() = launch(Dispatchers.IO) {
            CarKeeper.grant(true)
            CarKeeper.monitor(app) { _, _ -> }
        }
        val first = begin()
        try { await { it.status == KeepStatus.Offline } } finally { first.cancelAndJoin() }
        val done = CarStore.tracks()
        assertTrue(done.size in 1..60)
        assertEquals(3, peak.get())
        CarStore.release()
        stopAfter = Int.MAX_VALUE
        CarNet.back()
        val second = begin()
        try {
            val result = await { it.status == KeepStatus.Complete }
            assertEquals(300, result.stored)
            assertEquals(512L * 300, result.bytes)
            assertEquals(result.bytes, result.estimatedBytes)
            assertEquals(300, result.queue(KeepKey.of(list))!!.tracks.size)
            assertTrue(done.all { counts[it] == 1 })
        } finally { second.cancelAndJoin() }
    }

    @Test fun waitsForHotspotConsentThenReportsMissingAndRetries() = runBlocking {
        assertTrue(app.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered)
        count = 1
        status = 404
        CarKeeper.select(app, list)
        CarKeeper.grant(true)
        val monitor = launch(Dispatchers.IO) { CarKeeper.monitor(app) { _, _ -> } }
        try {
            await { it.status == KeepStatus.Metered }
            assertTrue(counts.isEmpty())
            CarKeeper.confirmHotspot(app)
            val bad = await { it.status == KeepStatus.Failed }
            assertEquals(KeepPhase.Missing, bad.songs.getValue(1).phase)
            status = 200
            CarKeeper.retry()
            await { it.status == KeepStatus.Metered }
            assertEquals(1, counts[1])
            CarKeeper.allowMetered(app, true)
            await { it.status == KeepStatus.Complete }
            assertEquals(2, counts[1])
        } finally { monitor.cancelAndJoin() }
    }
}
