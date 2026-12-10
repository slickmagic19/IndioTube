package com.indiotube.app

import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.indiotube.app.data.ResolvedStream
import com.indiotube.app.player.IndioTubeDataSource
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PlaybackDataSourceTest {

    @Test
    fun playerRangeReadsUseTheExpectedHeaders() {
        val body = ByteArray(64) { it.toByte() }
        val server = MockWebServer()
        server.enqueue(rangedResponse(body, start = 16, end = 47, total = body.size))
        server.start()

        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
        val dataSource = OkHttpDataSource.Factory(client)
            .setUserAgent(IndioTubeDataSource.USER_AGENT)
            .setDefaultRequestProperties(mapOf("Accept-Encoding" to "identity"))
            .createDataSource()

        try {
            val spec = DataSpec.Builder()
                .setUri(server.url("/media").toString())
                .setPosition(16)
                .setLength(32)
                .build()

            assertEquals(32L, dataSource.open(spec))
            val actual = ByteArray(32)
            var offset = 0
            while (offset < actual.size) {
                val read = dataSource.read(actual, offset, actual.size - offset)
                if (read == -1) break
                offset += read
            }

            assertArrayEquals(body.copyOfRange(16, 48), actual)
            server.takeRequest().let { request ->
                assertEquals("bytes=16-47", request.getHeader("Range"))
                assertEquals("identity", request.getHeader("Accept-Encoding"))
                assertEquals(IndioTubeDataSource.USER_AGENT, request.getHeader("User-Agent"))
            }
        } finally {
            dataSource.close()
            server.shutdown()
        }
    }

    // A signed URL the CDN rejects (403: expired, or invalidated by an
    // address change) is refreshed in place — the same load resolves again
    // ignoring the cache and opens the fresh URL, so the viewer never sees
    // the refusal. The bytes land in the playback cache as they play.
    @Test
    fun rejectedStreamUrlIsRefreshedAndOpenedOnTheSameLoad() {
        val body = ByteArray(64) { it.toByte() }
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(403))
        server.enqueue(rangedResponse(body, start = 0, end = body.size - 1, total = body.size))
        server.start()

        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
        val cacheDir = Files.createTempDirectory("indio-cache").toFile()
        // The two-argument constructor keeps the content index in the cache
        // directory only (no shared SQLite database), which keeps this test
        // independent of any other cache the process may have opened.
        val cache = SimpleCache(
            cacheDir,
            LeastRecentlyUsedCacheEvictor(1024L * 1024),
        )
        val forceCalls = mutableListOf<Boolean>()
        val dataSource = IndioTubeDataSource(
            resolveStream = { _, _, _, forceRefresh ->
                forceCalls += forceRefresh
                ResolvedStream(
                    url = server.url(if (forceRefresh) "/fresh" else "/stale").toString(),
                    ext = "mp4",
                    mime = "video/mp4",
                    height = 720,
                )
            },
            playbackCache = cache,
            newHttpSource = httpSourceFactory(client),
            downloadedFile = { null },
        )

        try {
            val spec = DataSpec.Builder()
                .setUri("indio://stream/abc123?type=video&h=720")
                .build()
            assertEquals(body.size.toLong(), dataSource.open(spec))
            val actual = ByteArray(body.size)
            var offset = 0
            while (offset < actual.size) {
                val read = dataSource.read(actual, offset, actual.size - offset)
                if (read == -1) break
                offset += read
            }

            assertArrayEquals(body, actual)
            assertEquals(listOf(false, true), forceCalls)
            assertEquals("/stale", server.takeRequest().path)
            assertEquals("/fresh", server.takeRequest().path)
            assertTrue(
                "played bytes are cached under the fresh URL",
                cache.keys.contains(server.url("/fresh").toString()),
            )
        } finally {
            dataSource.close()
            cache.release()
            server.shutdown()
            cacheDir.deleteRecursively()
        }
    }

    // A refresh that hands back the very URL the CDN just rejected changes
    // nothing: the stream must fail with the original refusal (the player's
    // retry and quality step-down remain the backstop) instead of looping.
    @Test
    fun refreshReturningTheRejectedUrlDoesNotRetry() {
        val body = ByteArray(64) { it.toByte() }
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(403))
        server.enqueue(rangedResponse(body, start = 0, end = body.size - 1, total = body.size))
        server.start()

        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
        val forceCalls = mutableListOf<Boolean>()
        val dataSource = IndioTubeDataSource(
            resolveStream = { _, _, _, forceRefresh ->
                forceCalls += forceRefresh
                ResolvedStream(server.url("/stale").toString(), "mp4", "video/mp4", 720)
            },
            playbackCache = null,
            newHttpSource = httpSourceFactory(client),
            downloadedFile = { null },
        )

        try {
            val spec = DataSpec.Builder()
                .setUri("indio://stream/abc123?type=video&h=720")
                .build()
            val thrown = assertThrows(InvalidResponseCodeException::class.java) {
                dataSource.open(spec)
            }
            assertEquals(403, thrown.responseCode)
            assertEquals(listOf(false, true), forceCalls)
            assertEquals("the fresh response was never requested", 1, server.requestCount)
        } finally {
            dataSource.close()
            server.shutdown()
        }
    }

    // The ordinary path: a URL the CDN accepts is opened once, with no
    // refresh resolution spent on it.
    @Test
    fun acceptedStreamUrlOpensWithoutRefreshing() {
        val body = ByteArray(64) { it.toByte() }
        val server = MockWebServer()
        server.enqueue(rangedResponse(body, start = 0, end = body.size - 1, total = body.size))
        server.start()

        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
        val forceCalls = mutableListOf<Boolean>()
        val dataSource = IndioTubeDataSource(
            resolveStream = { _, _, _, forceRefresh ->
                forceCalls += forceRefresh
                ResolvedStream(server.url("/fresh").toString(), "mp4", "video/mp4", 720)
            },
            playbackCache = null,
            newHttpSource = httpSourceFactory(client),
            downloadedFile = { null },
        )

        try {
            val spec = DataSpec.Builder()
                .setUri("indio://stream/abc123?type=audio")
                .build()
            assertEquals(body.size.toLong(), dataSource.open(spec))
            assertEquals(listOf(false), forceCalls)
            assertEquals(1, server.requestCount)
        } finally {
            dataSource.close()
            server.shutdown()
        }
    }

    private fun httpSourceFactory(client: OkHttpClient): () -> DataSource =
        {
            OkHttpDataSource.Factory(client)
                .setUserAgent(IndioTubeDataSource.USER_AGENT)
                .setDefaultRequestProperties(mapOf("Accept-Encoding" to "identity"))
                .createDataSource()
        }

    private fun rangedResponse(
        body: ByteArray,
        start: Int,
        end: Int,
        total: Int,
    ): MockResponse {
        val chunk = body.copyOfRange(start, end + 1)
        return MockResponse()
            .setResponseCode(206)
            .setHeader("Content-Type", "video/mp4")
            .setHeader("Content-Range", "bytes $start-$end/$total")
            .setHeader("Content-Length", chunk.size.toString())
            .setBody(Buffer().write(chunk))
    }
}
