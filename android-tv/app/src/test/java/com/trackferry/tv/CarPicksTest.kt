package com.trackferry.tv

import android.os.Looper
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.Executors

/** 勾选走真的 CarKeeper，服务器是本机假的。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], manifest = Config.NONE)
class CarPicksTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val pool = Executors.newFixedThreadPool(4)
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val work = CoroutineScope(Dispatchers.Default + Job())
    private val list = checkNotNull(CarPick.of(Collection("路上听", "playlist", "p")))
    @Volatile private var tracks = """{"id":1,"title":"一","duration_ms":180000},{"id":2,"title":"二","duration_ms":180000},{"id":0,"title":"在线","online":"x"}"""
    @Volatile private var status = 200
    private val realSpace = CarStore.freeSpace

    @Before fun start() {
        server.executor = pool
        server.createContext("/") { exchange ->
            exchange.use {
                val path = it.requestURI.path
                val bytes = when {
                    path.endsWith("/queue") -> """{"tracks":[$tracks]}""".toByteArray()
                    path.endsWith("/audio") -> ByteArray(512)
                    else -> "{}".toByteArray()
                }
                it.responseHeaders.add("Content-Type", if (path.endsWith("/audio")) "audio/mpeg" else "application/json")
                it.sendResponseHeaders(if (path.endsWith("/queue")) status else 200, bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        server.start()
        NasPlayback.connection = NasConnection(TvLink(Server("http://127.0.0.1:${server.address.port}/".toHttpUrl(), "家", "a"), "test"))
        CarMode.choose(app, CarKeep.Off)
        CarMode.choose(app, true)
        CarKeeper.grant(true)
        work.launch { CarKeeper.monitor(app) { _, _ -> } }
    }

    @After fun stop() {
        idle() // 用例之间主线程会重置，没做完的协程会丢，勾选就一直算忙着
        work.cancel()
        CarKeeper.grant(false)
        CarStore.freeSpace = realSpace
        CarStore.release()
        CarPicks.dismiss()
        CarPicks.hush()
        CarMode.choose(app, false)
        NasPlayback.connection = null
        CarNet.reset()
        server.stop(0)
        pool.shutdownNow()
    }

    private fun await(what: String, ready: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000L
        while (!ready()) {
            assertTrue("$what；说了「${CarPicks.said.value}」，问了 ${CarPicks.ask.value}", System.nanoTime() < end)
            ShadowSystemClock.advanceBy(Duration.ofMillis(100))
            shadowOf(Looper.getMainLooper()).idle()
            CarKeeper.wake()
            Thread.sleep(10)
        }
    }

    private fun idle() = await("没忙完") { CarPicks.busy.value.isEmpty() }

    @Test fun tickingKeepsAndUntickingAsksFirst() {
        CarPicks.toggle(app, list)
        await("没勾上") { CarKeeper.state.value.byKey[list.key]?.stored == 2 }
        idle()
        assertTrue(CarPicks.said.value, CarPicks.said.value.contains("1 首在线歌不存"))
        CarPicks.toggle(app, list)
        await("没问") { CarPicks.ask.value != null }
        assertEquals(CarAsk.Drop(list.key, "路上听", 2, 0, true), CarPicks.ask.value)
        assertTrue("只是问，还没取消", CarKeeper.state.value.byKey.containsKey(list.key))
        CarPicks.drop(list.key, list.title)
        await("没取消") { CarKeeper.state.value.byKey.isEmpty() }
        assertNull(CarPicks.ask.value)
    }

    @Test fun tooBigIsSaidBeforeAnythingIsTicked() {
        CarStore.freeSpace = { spareSpace(it.totalSpace) + 1_000_000 }
        val song = checkNotNull(CarPick.of(NasTrack(9, "小", "", "", "", 1_000)))
        CarPicks.toggle(app, song) // 40 KB，放得下，顺带把目录建好
        await("小的没存上") { CarKeeper.state.value.byKey.containsKey(song.key) }
        idle()
        CarPicks.toggle(app, list)
        await("没问") { CarPicks.ask.value is CarAsk.NoRoom }
        idle()
        assertTrue((CarPicks.ask.value as CarAsk.NoRoom).need == 14_400_000L)
        assertTrue(!CarKeeper.state.value.byKey.containsKey(list.key))
        CarPicks.add(app, list, anyway = true)
        await("坚持要存也没勾上") { CarKeeper.state.value.byKey.containsKey(list.key) }
    }

    @Test fun nothingIsTickedWhenTheListCannotBeReadOrHasOnlyOnlineSongs() {
        status = 500
        CarPicks.toggle(app, list)
        await("没报错") { CarPicks.said.value.isNotEmpty() }
        idle()
        status = 200
        tracks = """{"id":0,"title":"在线","online":"x"}"""
        CarPicks.toggle(app, list)
        await("没说明") { CarPicks.said.value.contains("没有能存的歌") }
        idle()
        CarNet.lost()
        CarPicks.toggle(app, list)
        await("没说没网") { CarPicks.said.value.contains("现在没网") }
        assertTrue(CarKeeper.state.value.byKey.isEmpty())
    }

    @Test fun roomIsKnownBeforeTheFirstSong() {
        var room = 0L
        work.launch { room = carRoom(app) }
        await("还没存过歌时说成了没空间") { room > 0 }
    }
}
