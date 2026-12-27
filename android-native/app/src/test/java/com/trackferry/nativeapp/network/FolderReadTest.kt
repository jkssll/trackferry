package com.trackferry.nativeapp.network

import com.trackferry.nativeapp.data.NetworkRepository
import com.trackferry.nativeapp.model.ServerConfig
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.SocketTimeoutException

class FolderReadTest {
    @get:Rule val files = TemporaryFolder()
    private val base = "http://127.0.0.1"

    private fun api(body: () -> String) = ClientApiService(OkHttpClient.Builder().addInterceptor { chain ->
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200)
            .message("OK").body(body().toResponseBody()).build()
    }.build())

    @Test fun timeoutWithoutMirrorDoesNotBecomeMissingFolder() = runBlocking {
        var fail = true
        val service = api {
            if (fail) throw SocketTimeoutException()
            """{"folder":{"id":"fld:files:root","direct_tracks":0},"children":[],"tracks":[]}"""
        }
        val repo = NetworkRepository(files.root, service, RouteSelector(service), { ServerConfig(lanUrl = base, deviceToken = "demo") })
        assertTrue(repo.loadFolderDetail("root").exceptionOrNull() is SocketTimeoutException)
        assertTrue(repo.loadFoldersTree().exceptionOrNull() is SocketTimeoutException)
        fail = false
        assertEquals("fld:files:root", repo.loadFolderDetail("root").getOrThrow().folder.id)
    }

    @Test fun incompleteFolderMustNotLookEmpty() = runBlocking {
        for (body in listOf("{}", """{"folder":{"id":"d","direct_tracks":2},"tracks":[{"id":1}]}""")) {
            assertTrue(api { body }.getFolderDetail(base, "demo", "d").isFailure)
        }
    }

    @Test fun mirrorAndNetworkKeepOrderDuplicateIdsAndLargeNumbers() {
        val id = 9007199254740993L
        val folder = """{"tracks":[{"id":$id,"title":"甲","favorite":true,"duration_ms":1000},
            {"id":3,"title":"乙","duration_ms":3000},{"id":$id,"title":"甲","duration_ms":1000}],
            "children":[{"id":"c","name":"子目录","preview_covers":["cover"]}],
            "folder":{"id":"d","direct_tracks":3},"resume":{"track_id":3,"position_ms":123}}"""
        val service = api { folder }
        val network = runBlocking { service.getFolderDetail(base, "demo", "d").getOrThrow() }
        val offline = """{"ok":true,"data":$folder}""".reader().libraryJson(mirror = true) {
            service.readFolder(it, base, "", "original", null, null)
        }
        assertEquals(network, offline)
        assertEquals(listOf(id.toString(), "3", id.toString()), offline.tracks.map { it.id })
        assertTrue(offline.tracks.first().isFavorite)
        assertEquals(5000L, offline.durationMs)
        assertEquals(1, offline.indexFor(offline.resume))
        assertEquals(123L, offline.resume?.positionMs)
        assertEquals(1, offline.children.single().previewCoverUrls.size)
    }

    @Test fun brokenTailCannotBePlayedAsAPartialFolder() = runBlocking {
        val songs = (1..80).joinToString(",") { """{"id":$it,"title":"第 $it 首"}""" }
        val service = api { """{"folder":{"id":"d","direct_tracks":2000},"tracks":[$songs,""" }
        var first: FolderDetailPayload? = null
        val result = service.getFolderDetail(base, "demo", "d", onPreview = { first = it })
        assertTrue(result.isFailure)
        assertEquals("1", first?.tracks?.first()?.id)
    }
}
