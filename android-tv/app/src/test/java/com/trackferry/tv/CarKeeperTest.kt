package com.trackferry.tv

import android.net.ConnectivityManager
import android.os.Looper
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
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
    private val fragmentWritten = java.util.concurrent.CountDownLatch(1)
    private val continueFile = java.util.concurrent.CountDownLatch(1)
    @Volatile private var large = false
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
                    audio -> ByteArray(if (large) 4 shl 20 else 512) { id.toByte() }
                    else -> "{}".toByteArray()
                }
                it.responseHeaders.add("Content-Type", if (audio) "audio/mpeg" else "application/json")
                it.sendResponseHeaders(if (audio) status else 200, bytes.size.toLong())
                if (audio && large) {
                    it.responseBody.write(bytes, 0, 3 shl 20)
                    it.responseBody.flush()
                    fragmentWritten.countDown()
                    continueFile.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    it.responseBody.write(bytes, 3 shl 20, 1 shl 20)
                } else it.responseBody.write(bytes)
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
            assertEquals(1, await { it.status == KeepStatus.Complete }.stored)
            assertEquals(2, counts[1])
        } finally { monitor.cancelAndJoin() }
    }

    @Test fun firstFragmentIsCommittedWhileServerIsStillSending() = runBlocking {
        count = 1
        large = true
        CarKeeper.allowMetered(app, true)
        CarKeeper.select(app, list)
        CarKeeper.grant(true)
        val monitor = launch(Dispatchers.IO) { CarKeeper.monitor(app) { _, _ -> } }
        try {
            assertTrue(fragmentWritten.await(10, java.util.concurrent.TimeUnit.SECONDS))
            await { it.bytes >= 3L shl 20 }
            val files = java.io.File(app.noBackupFilesDir, "car_songs").walkTopDown().filter { it.extension == "exo" }.toList()
            assertTrue(files.any { it.length() == 2L shl 20 })
            assertTrue(files.size >= 2)
            assertTrue(CarStore.stored(1).isEmpty())
            continueFile.countDown()
            assertEquals(4L shl 20, await { it.status == KeepStatus.Complete }.bytes)
        } finally { continueFile.countDown(); monitor.cancelAndJoin() }
    }

    @Test fun shortageStopsNewRequestsAndReportsBytesUntilRetry() = runBlocking {
        count = 1
        CarKeeper.allowMetered(app, true)
        CarKeeper.select(app, list)
        CarKeeper.grant(true)
        val free = CarStore.freeSpace
        CarStore.freeSpace = { spareSpace(it.totalSpace) + 100 }
        val monitor = launch(Dispatchers.IO) { CarKeeper.monitor(app) { _, _ -> } }
        try {
            val result = await { it.status == KeepStatus.NoSpace }
            assertEquals(1, result.shortSongs)
            assertEquals(412L, result.shortBytes)
            CarStore.freeSpace = free
            CarKeeper.retry()
            assertEquals(1, await { it.status == KeepStatus.Complete }.stored)
        } finally { CarStore.freeSpace = free; monitor.cancelAndJoin() }
    }

    @Test fun rejectedAudioBlocksOtherRequestsUntilTheConnectionIsVerified() = runBlocking {
        count = 20
        status = 401
        CarKeeper.allowMetered(app, true)
        CarKeeper.select(app, list)
        CarKeeper.grant(true)
        val monitor = launch(Dispatchers.IO) { CarKeeper.monitor(app) { _, _ -> } }
        try {
            await { it.status == KeepStatus.Offline }
            assertTrue(nas.link.server.verifyBeforeUse)
            assertSame(nas, CarKeeper.rejected)
            assertTrue(counts.size in 1..3)
            assertSame(nas, NasPlayback.connection)
        } finally { monitor.cancelAndJoin() }
    }

    @Test fun realPlaybackServiceStartsKeeperAndFinishesInBackground() {
        count = 8
        CarKeeper.allowMetered(app, true)
        CarKeeper.pause(app)
        runBlocking { CarKeeper.select(app, list) }
        NasPlayback.visible = true
        val playback = Robolectric.buildService(PlaybackService::class.java).create()
        val service = Robolectric.buildService(CarKeepService::class.java).create()
        fun pump(ready: () -> Boolean) {
            for (i in 1..1000) {
                shadowOf(Looper.getMainLooper()).idleFor(25, java.util.concurrent.TimeUnit.MILLISECONDS)
                if (ready()) return
                Thread.sleep(5)
            }
            fail("存歌没有到达预期状态，当前为 ${CarKeeper.state.value.status}")
        }
        try {
            pump { CarKeeper.state.value.status == KeepStatus.Paused }
            assertTrue(counts.isEmpty())
            assertNull(shadowOf(app).nextStartedService)
            CarKeeper.resume(app)
            pump { shadowOf(app).peekNextStartedService() != null }
            val intent = shadowOf(app).nextStartedService
            assertEquals(CarKeepService::class.java.name, intent.component?.className)
            service.get().onStartCommand(intent, 0, 1)
            NasPlayback.visible = false
            pump { CarKeeper.state.value.status == KeepStatus.Complete }
            assertEquals(count, CarStore.tracks().size)
            assertTrue(shadowOf(service.get()).isStoppedBySelf)
        } finally {
            NasPlayback.visible = false
            service.destroy()
            playback.destroy()
        }
    }
}
