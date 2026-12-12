package com.indiotube.app

import android.app.Application
import android.content.Context
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.indiotube.app.data.AccountsStore
import com.indiotube.app.data.CaptionPrefs
import com.indiotube.app.data.DownloadPrefs
import com.indiotube.app.data.Downloads
import com.indiotube.app.data.HomeSnapshot
import com.indiotube.app.data.ApiTimeouts
import com.indiotube.app.data.InnerTube
import com.indiotube.app.data.LibraryStore
import com.indiotube.app.data.Net
import com.indiotube.app.data.PlaybackPrefs
import com.indiotube.app.data.SponsorBlock
import com.indiotube.app.data.SponsorBlockPrefs
import com.indiotube.app.data.StreamResolver
import com.indiotube.app.data.SyncClient
import com.indiotube.app.data.VideoItem
import com.indiotube.app.data.VideoQualities
import com.indiotube.app.data.WatchStatsStore
import com.indiotube.app.data.playbackWarmStreams
import com.indiotube.app.player.IndioTubeDataSource
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient

// How many cards of a fresh feed get their ladders (and, on unmetered
// networks, their first media bytes) warmed ahead of a tap.
private const val WARM_COUNT = 6

// How much of each track's start a feed warm-up downloads ahead of the
// tap: enough that the player's first reads (the moov atom and the first
// seconds of media) come from disk. The audio window only needs its first
// seconds.
private const val VIDEO_PREFETCH_BYTES = 6L * 1024 * 1024
private const val AUDIO_PREFETCH_BYTES = 2L * 1024 * 1024
private const val PREFETCH_BUFFER_BYTES = 64 * 1024

class IndioTubeApplication : Application() {
    lateinit var container: Container
        private set

    override fun onCreate() {
        super.onCreate()
        container = Container(this)
    }
}

// Single composition root — no DI framework, everything constructed once and
// shared. Lives for the whole process; nothing here holds an Activity.
class Container(context: Context) {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        // The default dispatcher allows only 5 concurrent requests per host,
        // which throttles the local-feed gather (32 channel pages against
        // one API host) far below what its own parallelism intends. The
        // playback/download clients already carry their own dispatchers;
        // the API client gets the same treatment.
        .dispatcher(Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 16
        })
        .build()

    val downloadHttp: OkHttpClient = http.newBuilder()
        .dispatcher(Dispatcher().apply {
            maxRequests = 32
            maxRequestsPerHost = 8
        })
        .build()

    // ExoPlayer uses this client for the video and audio tracks. Keeping a
    // dedicated pool means the connection warmed for an incoming quality is
    // still idle (not evicted by feed/thumbnail traffic) when the real load
    // starts, and both tracks can share a kept-alive CDN connection.
    val playbackHttp: OkHttpClient = http.newBuilder()
        .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
        .dispatcher(Dispatcher().apply {
            maxRequests = 16
            maxRequestsPerHost = 8
        })
        .build()

    // Bytes already played (and feed prefetch) live here, keyed by stream
    // URL, so revisiting a video — or tapping one the feed warmed — starts
    // from disk instead of the network. 128 MB holds a few full videos; the
    // OS may reclaim the directory under storage pressure without harm,
    // since everything in it is re-fetchable.
    val playbackCache: SimpleCache = SimpleCache(
        File(context.cacheDir, "playback"),
        LeastRecentlyUsedCacheEvictor(128L * 1024 * 1024),
        StandaloneDatabaseProvider(context),
    )

    val net = Net(context)

    val library = LibraryStore(context.filesDir, appScope)

    // Watch-time ledger for the statistics page, one file per local account.
    val stats = WatchStatsStore(context.filesDir, appScope)

    val accounts = AccountsStore(File(context.filesDir, "accounts.json"), appScope) { accountId ->
        library.switchAccount(accountId)
        stats.switchAccount(accountId)
    }.also { store ->
        val id = store.activeId.value.ifEmpty { "default" }
        library.switchAccount(id)
        stats.switchAccount(id)
    }

    // InnerTube JSON answers are small and sit on click paths (search,
    // watch metadata), so they get the fail-fast API budgets (4 s connect /
    // 12 s read): a throttling host that drops SYNs is then reported in
    // seconds and the watch page can show its degraded layout, instead of
    // burning most of a minute on the shared client's 15 s connect budget.
    // Downloads, SponsorBlock, sync and stream resolving keep `http`.
    val apiHttp: OkHttpClient = http.newBuilder()
        .connectTimeout(ApiTimeouts.CONNECT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
        .readTimeout(ApiTimeouts.READ_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
        .writeTimeout(ApiTimeouts.READ_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
        .build()

    val innerTube = InnerTube(apiHttp)
    val sponsorBlock = SponsorBlock(http)
    val syncClient = SyncClient(http)
    val sponsorBlockPrefs = SponsorBlockPrefs(context)
    val resolver = StreamResolver(http).also { StreamResolver.init(http) }
    val captions = CaptionPrefs(context)
    val playbackPrefs = PlaybackPrefs(context)
    val downloadPrefs = DownloadPrefs(context)
    val downloads = Downloads(
        context,
        resolver,
        downloadHttp,
        online = { net.online.value },
        unmetered = { net.unmetered.value },
        wifiOnly = { downloadPrefs.settings.value.wifiOnly },
    )

    // Home "For you" feed bookkeeping: when it was last built (so a return to
    // Home can auto-refresh stale data) and a rotation counter that lets each
    // refresh reshuffle the local ranking a little, like YouTube's feed.
    // Resolve the ladders of a fresh Home feed in the background, one at a
    // time, so a tap on a visible card opens straight on the CDN instead of
    // waiting out the extractor. Extraction is a handful of small API calls
    // (no media bytes), the resolver de-duplicates and caches them, and
    // anything unplayable is skipped before it costs a request. On
    // unmetered networks the first bytes of the rendition a tap would play
    // are cached too, so the first frames come from disk. Mirrors the
    // desktop shell's page warming; the queue prefetch in PlaybackController
    // covers the next-up video the same way.
    fun warmLadders(videos: List<VideoItem>) {
        if (!net.online.value) return
        val targets = videos
            .filter { !it.isLive && !it.membersOnly }
            .take(WARM_COUNT)
        if (targets.isEmpty()) return
        appScope.launch(Dispatchers.IO) {
            for (video in targets) {
                val qualities = resolver.cachedQualities(video.videoId)
                    ?: runCatching { resolver.qualities(video.videoId) }.getOrNull()
                    ?: continue
                // The ladder is small API traffic, fine on any connection.
                // Downloading media bytes ahead of a tap is not: those only
                // happen on unmetered networks.
                if (!net.unmetered.value) continue
                prefetchStarts(qualities)
            }
        }
    }

    // Cache the start of the rendition a tap on this card would play (the
    // saved default quality, else plain Auto), so the player's first reads
    // come from disk instead of costing cold network round trips. Already
    // cached windows are a no-op in the writer; a failed prefetch is simply
    // skipped — playback fetches the same bytes itself.
    internal fun prefetchStarts(qualities: VideoQualities) {
        val streams = playbackWarmStreams(
            qualities,
            playbackPrefs.defaultQualityHeight.value,
        )
        if (streams.isEmpty()) return
        val upstreamFactory = OkHttpDataSource.Factory(playbackHttp)
            .setUserAgent(IndioTubeDataSource.USER_AGENT)
            .setDefaultRequestProperties(mapOf("Accept-Encoding" to "identity"))
        for (stream in streams) {
            val window = if (stream.isAudio) AUDIO_PREFETCH_BYTES else VIDEO_PREFETCH_BYTES
            val spec = DataSpec.Builder()
                .setUri(stream.url)
                .setLength(window)
                .build()
            runCatching {
                // Reading through a CacheDataSource is what writes the bytes
                // into the cache; discarding them here is the whole job.
                // Already-cached windows complete without any network use.
                val source = CacheDataSource.Factory()
                    .setCache(playbackCache)
                    .setUpstreamDataSourceFactory(upstreamFactory)
                    .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                    .createDataSource()
                try {
                    source.open(spec)
                    val buffer = ByteArray(PREFETCH_BUFFER_BYTES)
                    while (source.read(buffer, 0, buffer.size) != -1) {
                        // Discard: the cache kept what passed through.
                    }
                } finally {
                    source.close()
                }
            }
        }
    }

    @Volatile var lastHomeRefreshAt: Long = 0L
    @Volatile var homeRotation: Int = 0
    @Volatile var homeSnapshot: HomeSnapshot? = null
}
