package com.trackferry.nativeapp.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trackferry.nativeapp.data.NetworkRepository
import com.trackferry.nativeapp.design.ThemePreset
import com.trackferry.nativeapp.design.TrackFerryTheme
import com.trackferry.nativeapp.model.OutputKind
import com.trackferry.nativeapp.model.OutputTarget
import com.trackferry.nativeapp.model.ServerConfig
import com.trackferry.nativeapp.model.Track
import com.trackferry.nativeapp.network.ClientApiService
import com.trackferry.nativeapp.network.RouteSelector
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
import okio.source
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.SequenceInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w360dp-h740dp-xhdpi", application = android.app.Application::class)
class FolderBrowseTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun tappingBeforeEofWaitsForTheWholeFolderInOriginalOrder() {
        val rest = CountDownLatch(1)
        val calls = AtomicInteger()
        val child = """{"id":"fld:files:d","parent_id":"fld:files:root","name":"星河","direct_tracks":4451,"total_tracks":4451,"child_count":0}"""
        val songs = (1..4451).map { """{"id":$it,"title":"山谷第${it}首","artist":"云朵","duration_ms":90000,"folder_rel":"星河/$it.flac"}""" }
        val prefix = """{"breadcrumbs":[{"id":"fld:files:root","name":"音乐文件夹"},{"id":"fld:files:d","name":"星河"}],"children":[],"folder":$child,"list_id":"libfolder:fld:files:d","tracks":[""" +
            songs.take(300).joinToString(",") + ","
        val suffix = object : ByteArrayInputStream((songs.drop(300).joinToString(",") + "]}").toByteArray()) {
            override fun read(bytes: ByteArray, off: Int, len: Int): Int {
                check(rest.await(15, TimeUnit.SECONDS))
                return super.read(bytes, off, len)
            }
        }
        val api = ClientApiService(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = when (request.url.pathSegments.last()) {
                "tree" -> """{"available":true,"enabled":true,"missing_sources":null}""".toResponseBody()
                "root" -> """{"children":[$child],"folder":{"id":"fld:files:root","name":"音乐文件夹","direct_tracks":0,"total_tracks":4451,"child_count":1},"tracks":[]}""".toResponseBody()
                else -> {
                    calls.incrementAndGet()
                    SequenceInputStream(prefix.byteInputStream(), suffix).source().buffer().asResponseBody()
                }
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body).build()
        }.build())
        val repo = NetworkRepository(rule.activity.filesDir, api, RouteSelector(api), {
            ServerConfig(lanUrl = "http://127.0.0.1", deviceToken = "demo")
        })
        var played: Pair<List<Track>, Int>? = null
        rule.setContent {
            TrackFerryTheme(ThemePreset.Mist) {
                FolderBrowseScreen(repo, null, "1", OutputTarget("local", "本机", "", OutputKind.Local), {}, {},
                    { queue, index, _, _, _ -> played = queue to index }, {})
            }
        }
        fun waitFor(text: String) = rule.waitUntil(5000) {
            rule.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        try {
            waitFor("星河")
            rule.onNodeWithText("星河").performClick()
            waitFor("本层歌曲")
            rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("山谷第2首"))
            rule.onNodeWithText("山谷第2首").performClick()
            rule.runOnIdle { assertNull(played) }
        } finally {
            rest.countDown()
        }
        rule.waitUntil(5000) { played != null }
        val (tracks, index) = checkNotNull(played)
        assertEquals(1, calls.get())
        assertEquals(1, index)
        assertEquals((1..4451).map(Int::toString), tracks.map { it.id })
        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(4452)
        rule.onNodeWithText("山谷第4451首").assertExists()
    }

    @Test fun failureAndRetryStayInTheChildAndDoNotFetchTheWholeTree() {
        val calls = AtomicInteger()
        val trees = java.util.concurrent.CopyOnWriteArrayList<String?>()
        val api = ClientApiService(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = when (request.url.pathSegments.last()) {
                "tree" -> {
                    trees.add(request.url.queryParameter("summary"))
                    """{"available":true,"enabled":true}"""
                }
                "child" -> {
                    if (calls.incrementAndGet() == 1) throw java.net.SocketTimeoutException()
                    """{"folder":{"id":"child","name":"春日","direct_tracks":1,"total_tracks":1},"tracks":[{"id":8,"title":"远行"}]}"""
                }
                else -> error("重试跳到了其他目录")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build())
        val repo = NetworkRepository(rule.activity.filesDir, api, RouteSelector(api), {
            ServerConfig(lanUrl = "http://127.0.0.1", deviceToken = "demo")
        })
        rule.setContent {
            TrackFerryTheme(ThemePreset.Mist) {
                FolderBrowseScreen(repo, "child", "1", OutputTarget("local", "本机", "", OutputKind.Local), {}, {},
                    { _, _, _, _, _ -> }, {})
            }
        }
        rule.waitUntil(5000) { rule.onAllNodesWithText("重试").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("重试").performClick()
        rule.waitUntil(5000) { rule.onAllNodesWithText("远行").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(2, calls.get())
        assertTrue(trees.isNotEmpty() && trees.all { it == "1" })
    }
}
