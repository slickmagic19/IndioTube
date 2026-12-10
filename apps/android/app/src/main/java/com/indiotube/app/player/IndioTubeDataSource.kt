package com.indiotube.app.player

import android.net.Uri
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.indiotube.app.Container
import com.indiotube.app.data.ResolvedStream
import java.io.File
import java.io.IOException

// URI scheme for the player:
//   indio://stream/{videoId}                    -> auto: best muxed stream
//   indio://stream/{videoId}?type=muxed&h=720   -> a specific muxed file
//   indio://stream/{videoId}?type=video&h=720   -> video-only track
//   indio://stream/{videoId}?type=audio         -> best audio-only track
//   indio://merge/{videoId}?h=720               -> video + audio merged by
//                                                  IndioMediaSourceFactory
//   indio://offline/{videoId}                   -> saved file, else fallback
// Everything else falls through to plain HTTP(S).
//
// Resolved streams are served through the shared playback cache: the first
// bytes of a warmed video are already on disk when the tap lands, and every
// byte played is kept for the next visit. A signed URL the CDN rejects
// (HTTP 403/410 — expired, or invalidated by a network address change) is
// refreshed once, on this same load, instead of failing the stream.
class IndioTubeDataSource(
    private val resolveStream: (
        videoId: String,
        type: String?,
        height: Int,
        forceRefresh: Boolean,
    ) -> ResolvedStream,
    private val playbackCache: Cache?,
    private val newHttpSource: () -> DataSource,
    private val downloadedFile: (videoId: String) -> File?,
) : BaseDataSource(true) {

    constructor(container: Container) : this(
        resolveStream = { videoId, type, height, forceRefresh ->
            when (type) {
                "video", "audio", "muxed" ->
                    container.resolver.resolveTrackBlocking(videoId, type, height, forceRefresh)
                else -> container.resolver.resolveBlocking(videoId, null, forceRefresh)
            }
        },
        playbackCache = container.playbackCache,
        newHttpSource = {
            OkHttpDataSource.Factory(container.playbackHttp)
                .setUserAgent(USER_AGENT)
                .setDefaultRequestProperties(mapOf("Accept-Encoding" to "identity"))
                .createDataSource()
        },
        downloadedFile = { container.downloads.file(it) },
    )

    private var upstream: DataSource? = null
    private var uri: Uri? = null
    private var started = false

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        val scheme = dataSpec.uri.scheme ?: ""
        val last = dataSpec.uri.lastPathSegment

        transferInitializing(dataSpec)

        val opened: Pair<DataSource, Long> = if (scheme == "indio") {
            if (last.isNullOrBlank()) throw IOException("Malformed media URI")
            val offline = downloadedFile(last)
            if (offline != null) {
                val source = FileDataSource()
                source to source.open(dataSpec.withUri(Uri.fromFile(offline)))
            } else {
                val type = dataSpec.uri.getQueryParameter("type")
                val height = dataSpec.uri.getQueryParameter("h")?.toIntOrNull() ?: 0
                openResolved(dataSpec, last, type, height)
            }
        } else {
            val source = newHttpSource()
            source to source.open(dataSpec)
        }

        upstream = opened.first
        started = true
        transferStarted(dataSpec)
        return opened.second
    }

    // Opens a resolved stream, refreshing its signed URL once when the CDN
    // rejects it. The retry runs on this load's own thread (loader threads
    // already give stream resolution a blocking call), so the player and
    // its error handling only ever see the refusal when even a freshly
    // resolved URL will not open.
    private fun openResolved(
        dataSpec: DataSpec,
        videoId: String,
        type: String?,
        height: Int,
    ): Pair<DataSource, Long> {
        val first = resolveStream(videoId, type, height, false)
        val firstSource = upstreamSource()
        try {
            val spec = dataSpec.withUri(Uri.parse(first.url))
            return firstSource to firstSource.open(spec)
        } catch (e: InvalidResponseCodeException) {
            if (e.responseCode != 403 && e.responseCode != 410) throw e
            runCatching { firstSource.close() }
            val fresh = try {
                resolveStream(videoId, type, height, true)
            } catch (ignored: Exception) {
                throw e
            }
            // A refresh that hands back the rejected URL changes nothing.
            if (fresh.url == first.url) throw e
            val retrySource = upstreamSource()
            val spec = dataSpec.withUri(Uri.parse(fresh.url))
            return retrySource to retrySource.open(spec)
        }
    }

    // The network source behind the playback cache. Cache read errors fall
    // back to the network (FLAG_IGNORE_CACHE_ON_ERROR) so a damaged cache
    // entry can never fail a stream the network would have served.
    private fun upstreamSource(): DataSource {
        val cache = playbackCache ?: return newHttpSource()
        return CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory { newHttpSource() }
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            .createDataSource()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val n = upstream?.read(buffer, offset, length) ?: -1
        if (n > 0) bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        try {
            upstream?.close()
        } finally {
            upstream = null
            uri = null
            if (started) {
                started = false
                transferEnded()
            }
        }
    }

    class Factory(private val container: Container) : DataSource.Factory {
        override fun createDataSource(): DataSource = IndioTubeDataSource(container)
    }

    companion object {
        const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0 Mobile Safari/537.36"
    }
}
