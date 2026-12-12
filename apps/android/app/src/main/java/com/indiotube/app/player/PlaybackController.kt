package com.indiotube.app.player

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.HttpDataSource
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.indiotube.app.Container
import com.indiotube.app.data.BOOST_PLAYBACK_SPEED
import com.indiotube.app.data.COMPLETED_FRACTION
import com.indiotube.app.data.LibraryStore
import com.indiotube.app.data.PlaybackPrefs
import com.indiotube.app.data.QualityOption
import com.indiotube.app.data.QualityUris
import com.indiotube.app.data.ResolvedStream
import com.indiotube.app.data.SubtitleTrack
import com.indiotube.app.data.VideoItem
import com.indiotube.app.data.VideoQualities
import com.indiotube.app.data.playbackStreams
import com.indiotube.app.data.playbackWarmStreams
import com.indiotube.app.data.playsAutoStream
import com.indiotube.app.data.resumeStartPosition
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request

private const val WARM_TTL_MS = 120_000L
private const val WARM_BODY_LIMIT = 16L * 1024

// UI-facing playback facade. Talks to PlaybackService through a MediaController
// so the notification/lock-screen controls and the in-app UI stay in lockstep.
class PlaybackController(
    private val context: Context,
    private val store: LibraryStore,
    private val prefs: PlaybackPrefs,
    // Optional: when present, quality switches warm the CDN connection for
    // the incoming stream before the player starts loading it.
    private val container: Container? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var controller: MediaController? = null

    // Exposed so a PlayerView can render the video surface through the session.
    val mediaController: MediaController? get() = controller

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val _queue = MutableStateFlow<List<VideoItem>>(emptyList())
    val queue: StateFlow<List<VideoItem>> = _queue.asStateFlow()

    // IDs the user added via "Play next" / "Add to queue". The player playlist
    // also carries autoplay context from the feed, so the Queue sheet filters
    // to these instead of showing every recommendation as a queued item.
    private val _explicit = MutableStateFlow<Set<String>>(emptySet())
    val explicitIds: StateFlow<Set<String>> = _explicit.asStateFlow()

    private val _index = MutableStateFlow(-1)
    val index: StateFlow<Int> = _index.asStateFlow()

    private val _playing = MutableStateFlow(false)
    val playing: StateFlow<Boolean> = _playing.asStateFlow()

    private val _buffering = MutableStateFlow(false)
    val buffering: StateFlow<Boolean> = _buffering.asStateFlow()

    // The current item played to its end and nothing has moved away from it
    // yet (a seek, a replay, the next item). While this is set, the watch
    // page shows the end screen instead of a play button: play() on an
    // ended player restarts the video from zero, which is exactly the
    // silent replay the end screen exists to prevent. `sawPlaying` is the
    // latch isEndedPlayback consults: with pause-at-end the player stays
    // READY at the final position, so a pause there only counts as an end
    // when playback actually carried the position there.
    private val _ended = MutableStateFlow(false)
    val ended: StateFlow<Boolean> = _ended.asStateFlow()
    private var sawPlaying = false

    private val _position = MutableStateFlow(0L)
    val position: StateFlow<Long> = _position.asStateFlow()

    private val _duration = MutableStateFlow(0L)
    val duration: StateFlow<Long> = _duration.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    // The quality chosen for the video that is playing right now (null = Auto).
    // YouTube-style, this is per video: the next item starts on Auto again.
    private val _qualityHeight = MutableStateFlow<Int?>(null)
    val qualityHeight: StateFlow<Int?> = _qualityHeight.asStateFlow()

    // The caption track currently attached to the playing video (null = off).
    private val _subtitle = MutableStateFlow<SubtitleTrack?>(null)
    val subtitle: StateFlow<SubtitleTrack?> = _subtitle.asStateFlow()

    // YouTube's Autoplay switch: when off, the player pauses at the end of the
    // current video instead of continuing with the next item in the queue.
    val autoplayNext: StateFlow<Boolean> get() = prefs.autoplayNext

    // Playback speed. `speed` is the user's choice and survives restarts;
    // a press-and-hold on the video temporarily overrides it with `boosted`,
    // and releasing restores the chosen rate without touching the preference.
    val speed: StateFlow<Float> get() = prefs.speed

    private val _boosted = MutableStateFlow(false)
    val boosted: StateFlow<Boolean> = _boosted.asStateFlow()

    private val _effectiveSpeed = MutableStateFlow(prefs.speed.value)
    val effectiveSpeed: StateFlow<Float> = _effectiveSpeed.asStateFlow()

    // The pending "Up next" transition shown on the watch page. It is null
    // whenever autoplay is off, there is no next item, or the countdown has
    // been cancelled.
    private val _upNext = MutableStateFlow<UpNextState?>(null)
    val upNext: StateFlow<UpNextState?> = _upNext.asStateFlow()
    private var upNextJob: Job? = null

    // Only the watch page can show the card, so the countdown is armed while it
    // is on screen. Elsewhere (mini player, screen off) the player advances as
    // soon as the item ends.
    @Volatile private var countdownArmed = false

    // What a new video starts on instead of plain Auto: null keeps YouTube's
    // behaviour (the best single file, fastest start), a height pins the rung.
    // The player applies it as soon as the video's ladder is known, so the
    // preference never costs a second of waiting on screen.
    val defaultQualityHeight: StateFlow<Int?> get() = prefs.defaultQualityHeight

    fun setDefaultQualityHeight(height: Int?) = prefs.setDefaultQualityHeight(height)

    val current: StateFlow<VideoItem?> = combine(_queue, _index) { q, i -> q.getOrNull(i) }
        .stateIn(scope, SharingStarted.Eagerly, null)

    private var lastErrorShownAt = 0L
    private var pendingPlay = false
    private var pendingShuffle = false
    private var pendingStartPosition = 0L
    private var lastPositionSave = 0L
    private var lastMediaId: String? = null
    private var replacingItem = false

    // Watch-time bookkeeping for the statistics page. `lastWatchTickAt` is the
    // wall clock of the previous tick that found the player running, so paused
    // time is never counted; `sessionMs` accumulates one uninterrupted stretch
    // of playback for the "longest session" figure.
    private var lastWatchTickAt = 0L
    private var sessionMs = 0L

    // Quality state for the video that is playing: the ladder we last showed
    // the user, and how many times we stepped down after a failed switch.
    private var currentQualities: VideoQualities? = null
    private var qualityFallbackAttempts = 0

    // If a caption file fails to load it must not take the video down with
    // it: drop captions and retry the stream once before touching quality.
    private var captionRetryAttempted = false
    // Transient CDN failures are retried on the same item (with backoff)
    // before anything is shown to the viewer.
    private var streamRetryAttempts = 0

    // The silent-stall watchdog (see PlaybackStallWatchdog): a loader that
    // hangs without erroring never reaches onPlayerError, so the poll
    // watches for playhead/buffered silence and escalates — reseek, item
    // rebuild, stream step-down, then an honest paused error — instead of
    // leaving the spinner turning forever.
    private val stallWatchdog = PlaybackStallWatchdog()
    private var stallStepDownInFlight = false

    // What is actually attached to the playing item. Media items that cross
    // the MediaSession boundary arrive without their local configuration
    // (subtitle configs included), so the controller cannot use the item it
    // reads back to decide whether captions are on. That made turning them
    // off a no-op: the item looked like it had no captions already.
    private var attachedSubtitleVideoId: String? = null
    private var attachedSubtitleUrl: String? = null

    // URI of the stream the current item plays: the one applyQuality picked,
    // or the Auto URI it was built with. Media items lose their local
    // configuration crossing the session boundary, so re-picking the same
    // quality has to be a no-op from what the controller remembers here.
    private var currentStreamUrl: String? = null

    // The URI the item that starts playback was built with, kept until the
    // player reports the transition: a video that opens straight on the
    // preferred quality must report that quality, not pretend to be on Auto.
    private var builtItemUri: String? = null

    // CDN URLs whose connections were warmed recently. The sheet and the final
    // quality pick often ask for the same streams, so this avoids duplicate
    // preflight requests while still refreshing after the pool may have aged.
    private val warmedAt = HashMap<String, Long>()

    init {
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        future.addListener(
            {
                try {
                    val c = future.get()
                    controller = c
                    attach(c)
                    _connected.value = true
                } catch (_: Exception) {
                    _error.value = "The playback engine couldn't start. Try reopening the app."
                }
            },
            ContextCompat.getMainExecutor(context),
        )

        scope.launch {
            // A speed picked in Settings must reach a mini player that is
            // already running, not only the next video.
            prefs.speed.collect { applySpeed() }
        }

        scope.launch {
            while (true) {
                delay(500)
                val c = controller ?: continue
                _position.value = c.currentPosition.coerceAtLeast(0)
                val d = c.duration
                _duration.value = if (d > 0) d else 0
                updateEnded(c)
                maybeStartUpNext(c)
                trackWatchTime(c)
                checkPlaybackStall(c)
                // remember watch progress ~every 5s while playing
                if (c.isPlaying) {
                    val now = System.currentTimeMillis()
                    if (now - lastPositionSave > 5000) {
                        lastPositionSave = now
                        val v = _queue.value.getOrNull(c.currentMediaItemIndex)
                        if (v != null) {
                            store.notePosition(v, c.currentPosition.coerceAtLeast(0), if (d > 0) d else 0)
                        }
                    }
                }
            }
        }
    }

    // Re-derives the ended state on the 500ms tick (see isEndedPlayback).
    // Leaving the end zone clears both the state and the latch, so the next
    // arrival at the end has to be played into rather than seeked into
    // while paused.
    private fun updateEnded(c: MediaController) {
        if (c.isPlaying) sawPlaying = true
        val pos = c.currentPosition.coerceAtLeast(0)
        val dur = if (c.duration > 0) c.duration else 0L
        val nowEnded = isEndedPlayback(
            positionMs = pos,
            durationMs = dur,
            isPlaying = c.isPlaying,
            playerEnded = c.playbackState == Player.STATE_ENDED,
            wasPlaying = sawPlaying,
            isLive = _queue.value.getOrNull(c.currentMediaItemIndex)?.isLive == true,
        )
        if (nowEnded) {
            _ended.value = true
        } else {
            _ended.value = false
            if (!atEndOfItem(pos, dur)) sawPlaying = false
        }
    }

    private fun attach(c: MediaController) {
        // The service may have been created while the watch page was already
        // open; re-assert the countdown pause state on every connection.
        sendCountdownPause(c)
        applySpeed()
        c.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                _playing.value = isPlaying
                val v = _queue.value.getOrNull(c.currentMediaItemIndex) ?: return
                val d = c.duration
                store.notePosition(v, c.currentPosition.coerceAtLeast(0), if (d > 0) d else 0)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                _buffering.value = playbackState == Player.STATE_BUFFERING
                // Playback is healthy again: start the retry budget over.
                if (playbackState == Player.STATE_READY) streamRetryAttempts = 0
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                // A transition (manual next, queue edit, or the countdown's own
                // advance) always ends any pending card.
                cancelUpNext()
                val idx = c.currentMediaItemIndex
                _index.value = idx
                // A genuinely different video starts back on Auto; replacing
                // the current item to change quality keeps the same media id
                // and must not be treated as a new watch.
                val id = mediaItem?.mediaId
                val newVideo = id != null && id != lastMediaId
                if (newVideo) {
                    _ended.value = false
                    sawPlaying = false
                    // A session belongs to one video: close it before the next
                    // item's tick starts accumulating.
                    endWatchSession()
                    lastMediaId = id
                    if (!replacingItem) _qualityHeight.value = null
                    currentQualities = null
                    qualityFallbackAttempts = 0
                    _subtitle.value = null
                    captionRetryAttempted = false
                    attachedSubtitleVideoId = null
                    attachedSubtitleUrl = null
                    // A fresh item plays whatever it was built with; an item
                    // added to the queue by the player itself is always Auto.
                    currentStreamUrl = builtItemUri ?: id?.let { QualityUris.auto(it) }
                    builtItemUri = null
                }
                if (newVideo && reason != Player.MEDIA_ITEM_TRANSITION_REASON_SEEK) {
                    _queue.value.getOrNull(idx)?.let { store.noteOpen(it) }
                }
                if (newVideo) {
                    // The speed is a user preference, so it follows the play
                    // through every autoplay/Next transition.
                    applySpeed()
                    _queue.value.getOrNull(idx)?.let { video ->
                        applyDefaultQuality(c, idx, video)
                        // The row below this one is next; resolving it now
                        // keeps the autoplay jump off the extractor.
                        prefetchLadder(_queue.value.getOrNull(idx + 1)?.videoId)
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val idx = c.currentMediaItemIndex
                val video = _queue.value.getOrNull(idx)
                // A failure reported at the very end (the stream running dry
                // as the video finishes) must not rebuild and replay the
                // item: it is over, and the ended screen owns what is next.
                if (_ended.value || isEndedPlayback(
                        positionMs = c.currentPosition.coerceAtLeast(0),
                        durationMs = if (c.duration > 0) c.duration else 0L,
                        isPlaying = c.isPlaying,
                        playerEnded = c.playbackState == Player.STATE_ENDED,
                        wasPlaying = sawPlaying,
                        isLive = video?.isLive == true,
                    )
                ) return
                val qualities = currentQualities
                val active = _qualityHeight.value

                // A caption track that fails to load (stale URL, 403, offline)
                // must not stop a playable video, but a video/CDN failure must
                // not silently kill captions either. Only drop them when the
                // failing request is the caption URL itself, then retry the
                // same stream once without them.
                val subtitle = _subtitle.value
                val failedUri = errorFailingUri(error)
                if (video != null && subtitle != null && failedUri != null &&
                    failedUri.toString() == subtitle.url && !captionRetryAttempted
                ) {
                    captionRetryAttempted = true
                    val code = errorHttpStatusCode(error)
                    _error.value = if (code != null) {
                        "Captions unavailable ($code) — playing without them"
                    } else {
                        "Captions unavailable — playing without them"
                    }
                    setSubtitles(video.videoId, null)
                    return
                }

                // A quality that fails on this device must never knock the
                // user into another video: step down the same video's ladder
                // (ending on Auto) and keep playing. Only when nothing is
                // playable is an error surfaced, and even then the current
                // item stays put instead of auto-skipping elsewhere.
                if (video != null && qualities != null && active != null &&
                    qualityFallbackAttempts < qualities.options.size + 1
                ) {
                    qualityFallbackAttempts += 1
                    val lower = qualities.below(active)
                    _error.value = if (lower != null) {
                        "That quality wouldn't play — switching to ${lower.label}"
                    } else {
                        "That quality wouldn't play — back to Auto"
                    }
                    scope.launch { applyQuality(c, idx, video, qualities, lower?.height) }
                    return
                }

                // Everything above failed to rescue the item: retry it a few
                // times with backoff before surfacing an error. Most failures
                // here are a single CDN request timing out or a 5xx, and a
                // prepared retry recovers from those without the viewer
                // noticing anything.
                if (video != null && streamRetryAttempts < 4) {
                    streamRetryAttempts += 1
                    _error.value = "Reconnecting…"
                    scope.launch {
                        delay(400L * streamRetryAttempts)
                        c.prepare()
                        c.play()
                    }
                    return
                }

                val now = System.currentTimeMillis()
                if (now - lastErrorShownAt > 5000) {
                    lastErrorShownAt = now
                    _error.value = friendlyError(error)
                }
            }
        })

        // queue set before the controller finished connecting (cold start tap)
        if (_queue.value.isNotEmpty() && c.mediaItemCount == 0) {
            val items = buildItems(_queue.value, _index.value.coerceAtLeast(0))
            c.setMediaItems(items, _index.value.coerceAtLeast(0), pendingStartPosition)
            if (pendingShuffle) c.shuffleModeEnabled = true
            c.prepare()
            if (pendingPlay) c.play()
        }
        pendingPlay = false
        pendingShuffle = false
        pendingStartPosition = 0
    }

    fun clearError() {
        _error.value = null
    }

    // Runs on the 500ms poll. Feeds the stall watchdog and carries out its
    // verdict; see PlaybackStallWatchdog for the ladder. Every rung keeps
    // the viewer's position and quality intent, and the last rung pauses
    // with an explanation instead of buffering forever.
    private fun checkPlaybackStall(c: MediaController) {
        val idx = c.currentMediaItemIndex
        if (idx < 0) return
        val video = _queue.value.getOrNull(idx) ?: return
        val action = stallWatchdog.onSample(
            StallSample(
                nowMs = System.currentTimeMillis(),
                positionMs = c.currentPosition.coerceAtLeast(0),
                bufferedMs = c.bufferedPosition.coerceAtLeast(0),
                signature = "${video.videoId}|${currentStreamUrl.orEmpty()}",
                shouldBePlaying = c.playWhenReady,
                isPlaying = c.isPlaying,
                isEnded = _ended.value,
            ),
        ) ?: return
        val position = c.currentPosition.coerceAtLeast(0)
        when (action) {
            StallAction.RESEEK -> {
                // Seek to where we already are: ExoPlayer treats it as a
                // fresh seek, abandoning the stuck loader and reopening
                // the segment on a new connection.
                c.seekTo(idx, position)
                if (c.playbackState == Player.STATE_IDLE) c.prepare()
                c.play()
            }
            StallAction.REPLACE_ITEM -> replaceCurrentItemForStall(c, idx, video, position)
            StallAction.STEP_DOWN -> if (!stepDownAfterStall(c, idx, video)) {
                giveUpAfterStall(c, idx, video)
            }
        }
    }

    // Rebuilds the current item in place (same URI, same position): a new
    // period with fresh loaders, for when a same-position seek was not
    // enough to abandon whatever the old loader wedged on.
    private fun replaceCurrentItemForStall(
        c: MediaController,
        idx: Int,
        video: VideoItem,
        positionMs: Long,
    ) {
        if (idx !in 0 until c.mediaItemCount) return
        val current = c.getMediaItemAt(idx)
        if (current.mediaId != video.videoId) return
        replacingItem = true
        try {
            c.replaceMediaItem(idx, current.buildUpon().build())
            c.seekTo(idx, positionMs)
            if (c.playbackState == Player.STATE_IDLE) c.prepare()
        } finally {
            replacingItem = false
        }
        if (c.playWhenReady) c.play()
    }

    // The watchdog's last rung before giving up: walk down the quality
    // ladder exactly like the error handler does (each rung is a different
    // file/CDN edge), and when the ladder on hand is spent, resolve a
    // fresh one — freshly minted URLs are often the whole fix. Returns
    // false only when nothing at all can be tried.
    private fun stepDownAfterStall(c: MediaController, idx: Int, video: VideoItem): Boolean {
        if (stallStepDownInFlight) {
            stallWatchdog.postpone(System.currentTimeMillis())
            return true
        }
        val qualities = currentQualities
        val active = _qualityHeight.value
        if (qualities != null && active != null &&
            qualityFallbackAttempts < qualities.options.size + 1
        ) {
            qualityFallbackAttempts += 1
            val lower = qualities.below(active)
            _error.value = if (lower != null) {
                "Playback stalled — switching to ${lower.label}"
            } else {
                "Playback stalled — switching to Auto"
            }
            scope.launch { applyQuality(c, idx, video, qualities, lower?.height) }
            return true
        }
        val resolver = container?.resolver ?: return false
        stallStepDownInFlight = true
        scope.launch {
            try {
                val ladder = withContext(Dispatchers.IO) {
                    runCatching { resolver.qualities(video.videoId, true) }.getOrNull()
                }
                // The viewer moved on while resolving: leave the new
                // item (and its watchdog signature) alone.
                if (controller !== c ||
                    _queue.value.getOrNull(idx)?.videoId != video.videoId ||
                    c.getMediaItemAt(idx)?.mediaId != video.videoId
                ) return@launch
                if (ladder == null) {
                    giveUpAfterStall(c, idx, video)
                    return@launch
                }
                currentQualities = ladder
                val curActive = _qualityHeight.value
                val target = if (curActive != null) {
                    ladder.below(curActive)
                } else {
                    ladder.options.getOrNull(1) ?: ladder.options.firstOrNull()
                }
                when {
                    target != null && qualityFallbackAttempts < ladder.options.size + 1 -> {
                        qualityFallbackAttempts += 1
                        _error.value = "Playback stalled — switching to ${target.label}"
                        applyQuality(c, idx, video, ladder, target.height)
                    }
                    target == null && qualityFallbackAttempts < ladder.options.size + 1 -> {
                        // Auto-only ladder (or already on the lowest rung):
                        // the refresh above already cached freshly minted
                        // URLs, so a rebuilt item opens them on its first
                        // load. Bounded like every other rung: when the
                        // budget is spent the else below gives up instead
                        // of rebuilding the same item forever.
                        qualityFallbackAttempts += 1
                        _error.value = "Reconnecting…"
                        replaceCurrentItemForStall(c, idx, video, c.currentPosition.coerceAtLeast(0))
                    }
                    else -> giveUpAfterStall(c, idx, video)
                }
            } finally {
                stallStepDownInFlight = false
            }
        }
        return true
    }

    // The last rung: stop the spinner honestly. The item stays where it
    // was, paused on its last frame with the play affordance back;
    // pressing play resets the watchdog (see togglePlayPause) and tries
    // the whole ladder again.
    private fun giveUpAfterStall(c: MediaController, idx: Int, video: VideoItem) {
        if (_queue.value.getOrNull(idx)?.videoId != video.videoId) return
        stallWatchdog.markGaveUp()
        _error.value = "The stream stopped loading. Check your connection, then press play to try again."
        c.pause()
        _buffering.value = false
    }

    // The URI whose request failed, walking the cause chain of a playback
    // error down to the http data source exception that carries the data spec.
    private fun errorFailingUri(error: Throwable): Uri? {
        var cause: Throwable? = error
        while (cause != null) {
            if (cause is HttpDataSource.HttpDataSourceException) return cause.dataSpec.uri
            cause = cause.cause
        }
        return null
    }

    // HTTP status of the failed request when the cause chain has one, so the
    // user sees "Captions unavailable (403)" instead of a generic message.
    private fun errorHttpStatusCode(error: Throwable): Int? {
        var cause: Throwable? = error
        while (cause != null) {
            if (cause is HttpDataSource.InvalidResponseCodeException) return cause.responseCode
            cause = cause.cause
        }
        return null
    }

    fun setQueue(videos: List<VideoItem>, startIndex: Int, play: Boolean, shuffleOn: Boolean = false) {
        if (videos.isEmpty()) return
        val start = startIndex.coerceIn(0, videos.lastIndex)
        _queue.value = videos
        _index.value = start
        _ended.value = false
        sawPlaying = false
        _explicit.value = emptySet()
        _qualityHeight.value = null
        currentQualities = null
        qualityFallbackAttempts = 0
        stallWatchdog.reset()
        lastMediaId = null
        _subtitle.value = null
        captionRetryAttempted = false
        attachedSubtitleVideoId = null
        attachedSubtitleUrl = null
        currentStreamUrl = null
        val first = videos[start]
        val resume = if (play) {
            resumeStartPosition(
                resumeMs = store.resumePosition(first.videoId),
                watchedFraction = store.watchedFraction(first.videoId),
                durationMs = first.durationSec * 1000L,
            )
        } else {
            0L
        }
        // Built before the controller check: a cold-start tap (the session
        // still connecting) keeps the same URI choice for when it connects.
        val items = buildItems(videos, start)

        val c = controller ?: run {
            pendingPlay = play
            pendingShuffle = shuffleOn
            pendingStartPosition = resume
            return
        }
        c.setMediaItems(items, start, resume)
        c.shuffleModeEnabled = shuffleOn
        c.prepare()
        if (play) c.play()
    }

    fun playVideo(video: VideoItem) {
        setQueue(listOf(video), 0, true)
        controller?.play()
    }

    // ---- queue editing ------------------------------------------------------
    // The player playlist doubles as autoplay context, so _explicit tracks the
    // rows the user actually queued; the Queue sheet shows those plus the
    // current video. Every edit updates _queue and mirrors it onto the
    // controller. Returns false when nothing changed (duplicate, current
    // item, bad index).

    fun addToQueue(video: VideoItem, playNext: Boolean = false): Boolean {
        val q = _queue.value
        val c = controller
        val current = c?.currentMediaItemIndex?.takeIf { it >= 0 } ?: _index.value.coerceAtLeast(0)
        if (q.isEmpty()) {
            // Nothing is playing: adding the first item starts it, otherwise
            // the mini player would appear over a silent queue.
            setQueue(listOf(video), 0, play = true)
            return true
        }
        if (q.getOrNull(current)?.videoId == video.videoId) return false
        if (QueueOps.isQueued(q, current, _explicit.value, video.videoId)) return false
        val existing = q.indexOfFirst { it.videoId == video.videoId }
        if (existing >= 0) {
            // Already in the autoplay context: promote it instead of adding a
            // duplicate media item that would be indistinguishable in the
            // media session.
            val target = if (playNext) (current + 1).coerceAtMost(q.lastIndex) else q.lastIndex
            if (existing != target) {
                val moved = QueueOps.move(q, current, existing, target) ?: return false
                _queue.value = moved.queue
                if (c != null && existing < c.mediaItemCount && target < c.mediaItemCount) {
                    c.moveMediaItem(existing, target)
                }
                _index.value = moved.index
            }
        } else {
            val result = QueueOps.add(q, current, video, playNext) ?: return false
            _queue.value = result.queue
            _index.value = result.index
            if (c != null) {
                val at = result.queue.indexOfFirst { it.videoId == video.videoId }
                when {
                    c.mediaItemCount == q.size -> c.addMediaItem(at, toMediaItem(video))
                    c.mediaItemCount == 0 -> {
                        c.setMediaItems(result.queue.map { toMediaItem(it) }, current, 0)
                        c.prepare()
                    }
                }
            }
        }
        _explicit.value = _explicit.value + video.videoId
        return true
    }

    fun removeFromQueue(index: Int): Boolean {
        val q = _queue.value
        val c = controller
        val current = c?.currentMediaItemIndex?.takeIf { it >= 0 } ?: _index.value
        val removedId = q.getOrNull(index)?.videoId ?: return false
        // Keeping the row for the playing video avoids leaving the player on a
        // removed (and therefore stopped) item; skip to another row instead.
        val result = QueueOps.remove(q, current, index) ?: return false
        _queue.value = result.queue
        _explicit.value = _explicit.value - removedId
        if (c != null && index < c.mediaItemCount) c.removeMediaItem(index)
        _index.value = result.index
        return true
    }

    fun clearQueue(): Boolean {
        val q = _queue.value
        val c = controller
        val current = c?.currentMediaItemIndex?.takeIf { it >= 0 } ?: _index.value
        val removals = q.indices.filter { it != current && q[it].videoId in _explicit.value }
        val result = QueueOps.clearQueued(q, current, _explicit.value) ?: return false
        if (c != null) {
            removals.sortedDescending().forEach { i ->
                if (i < c.mediaItemCount) c.removeMediaItem(i)
            }
        }
        _queue.value = result.queue
        _index.value = result.index
        _explicit.value = emptySet()
        return true
    }

    fun moveInQueue(from: Int, to: Int): Boolean {
        val q = _queue.value
        val c = controller
        val current = c?.currentMediaItemIndex?.takeIf { it >= 0 } ?: _index.value
        val result = QueueOps.move(q, current, from, to) ?: return false
        _queue.value = result.queue
        if (c != null && from < c.mediaItemCount && to < c.mediaItemCount) {
            c.moveMediaItem(from, to)
        }
        _index.value = result.index
        return true
    }

    fun playQueueItem(index: Int) {
        val c = controller ?: return
        if (index !in _queue.value.indices) return
        c.seekTo(index, 0)
        if (!c.isPlaying) c.play()
    }

    fun togglePlayPause() {
        // At the end, play() restarts the video from zero. The ended
        // screen's Replay button is the deliberate way back.
        if (_ended.value) return
        val c = controller ?: return
        if (c.isPlaying) {
            c.pause()
        } else {
            // The viewer explicitly asked to play again (including after
            // the stall watchdog gave up and paused): fresh recovery
            // budget instead of inheriting the old escalation.
            stallWatchdog.reset()
            if (c.playbackState == Player.STATE_IDLE) c.prepare()
            c.play()
        }
    }

    fun pause() {
        controller?.pause()
    }

    fun setAutoplayNext(enabled: Boolean) {
        prefs.setAutoplayNext(enabled)
        if (!enabled) cancelUpNext()
    }

    // ---- playback speed -------------------------------------------------------

    // The user's chosen speed, remembered for every video.
    fun setSpeed(value: Float) {
        prefs.setSpeed(value)
        // Choosing a speed always ends any hold-boost.
        _boosted.value = false
        applySpeed()
    }

    // Press-and-hold on the video: boost while the finger is down, restore the
    // chosen speed on release. Idempotent so a cancelled gesture can't leave
    // the player stuck at 2x.
    fun setSpeedBoost(on: Boolean) {
        if (_boosted.value == on) return
        _boosted.value = on
        applySpeed()
    }

    private fun applySpeed() {
        val target = if (_boosted.value) BOOST_PLAYBACK_SPEED else prefs.speed.value
        _effectiveSpeed.value = target
        controller?.setPlaybackSpeed(target)
    }

    // ---- watch statistics ------------------------------------------------------

    // Runs on the 500ms tick. Only wall-clock time with the player actually
    // running is counted: a long buffer, a paused video or a tab left open on
    // the mini player contributes nothing, so the figures match what was
    // really watched. A gap between ticks (the app was frozen, the device
    // slept) is capped so it can't be credited as watch time.
    private fun trackWatchTime(c: MediaController) {
        val now = System.currentTimeMillis()
        val video = _queue.value.getOrNull(c.currentMediaItemIndex)
        if (!c.isPlaying || video == null) {
            endWatchSession()
            return
        }
        if (lastWatchTickAt > 0L) {
            val delta = (now - lastWatchTickAt).coerceIn(0L, 2_000L)
            sessionMs += delta
            container?.stats?.addWatchTime(delta, video, c.playbackParameters.speed)
        }
        lastWatchTickAt = now
    }

    // Closes the current uninterrupted stretch of playback. Called when the
    // video changes, playback stops, or the controller is released.
    private fun endWatchSession() {
        if (sessionMs > 0L) container?.stats?.endSession(sessionMs)
        sessionMs = 0L
        lastWatchTickAt = 0L
    }

    // The watch page arms the countdown while it is visible; leaving the page
    // (mini player) advances immediately, matching YouTube's behaviour when
    // the video is no longer the thing you are looking at.
    fun setAutoplayCountdownArmed(armed: Boolean) {
        if (countdownArmed == armed) return
        countdownArmed = armed
        // Advance explicitly while the player is still paused at the end; the
        // service's pause flag is only relaxed afterwards.
        if (!armed) playUpNextNow()
        controller?.let { sendCountdownPause(it) }
    }

    // Tells the service to keep the item paused at its end while the card is
    // visible. With autoplay off the service pauses anyway.
    private fun sendCountdownPause(c: MediaController) {
        c.sendCustomCommand(
            PlaybackCommands.SET_COUNTDOWN_PAUSE,
            Bundle().apply { putBoolean(PlaybackCommands.KEY_ENABLED, countdownArmed) },
        )
    }

    fun next() {
        cancelUpNext()
        controller?.seekToNextMediaItem()
    }

    fun previous() {
        cancelUpNext()
        controller?.seekToPrevious()
    }

    fun seekTo(ms: Long) {
        cancelUpNext()
        _ended.value = false
        controller?.seekTo(ms)
    }

    fun seekBy(deltaMs: Long) {
        val c = controller ?: return
        cancelUpNext()
        _ended.value = false
        c.seekTo((c.currentPosition + deltaMs).coerceAtLeast(0))
    }

    // The end screen's Replay: the one deliberate way back to the start
    // after a natural end. Everything automatic stands down while ended;
    // this is the user asking for the restart explicitly.
    fun replay() {
        val c = controller ?: return
        _ended.value = false
        sawPlaying = false
        c.seekTo(0)
        c.play()
    }

    // Press "Play now" on the Up next card: skip the rest of the countdown.
    fun playUpNextNow() {
        val c = controller
        if (_upNext.value == null) return
        upNextJob?.cancel()
        upNextJob = null
        _upNext.value = null
        if (c == null || !c.hasNextMediaItem()) return
        advanceToNext(c)
    }

    // Dismiss the card without moving on. The item stays paused at its end,
    // exactly like cancelling autoplay in YouTube.
    fun cancelUpNext() {
        upNextJob?.cancel()
        upNextJob = null
        _upNext.value = null
    }

    // Runs on the 500ms tick. With autoplay on the player is already paused at
    // the end of the item (the service always pauses at end now), so the card
    // is a UI decision rather than a player transition.
    private fun maybeStartUpNext(c: MediaController) {
        val autoplay = prefs.autoplayNext.value
        val shouldOffer = shouldStartAutoplayCountdown(
            autoplayEnabled = autoplay,
            hasNext = c.hasNextMediaItem(),
            playbackReady = c.playbackState == Player.STATE_READY,
            isPlaying = c.isPlaying,
            positionMs = c.currentPosition,
            durationMs = c.duration,
            alreadyPending = _upNext.value != null,
            isLive = _queue.value.getOrNull(c.currentMediaItemIndex)?.isLive == true,
        )
        if (!shouldOffer) return
        if (!countdownArmed) {
            advanceToNext(c)
            return
        }
        val next = _queue.value.getOrNull(c.currentMediaItemIndex + 1) ?: return
        startUpNextCountdown(next)
    }

    private fun startUpNextCountdown(video: VideoItem) {
        upNextJob?.cancel()
        _upNext.value = UpNextState(video, UP_NEXT_COUNTDOWN_SECONDS)
        upNextJob = scope.launch {
            repeat(UP_NEXT_COUNTDOWN_SECONDS) { elapsed ->
                delay(1_000)
                val remaining = UP_NEXT_COUNTDOWN_SECONDS - elapsed - 1
                if (remaining > 0) _upNext.value = UpNextState(video, remaining)
            }
            _upNext.value = null
            upNextJob = null
            val c = controller ?: return@launch
            if (c.hasNextMediaItem()) advanceToNext(c)
        }
    }

    private fun advanceToNext(c: MediaController) {
        val nextIndex = c.currentMediaItemIndex + 1
        if (nextIndex >= c.mediaItemCount) return
        _queue.value.getOrNull(nextIndex)?.let { store.noteOpen(it) }
        c.seekToNextMediaItem()
        if (!c.isPlaying) c.play()
    }

    // Switch the video that is playing to a specific height (null = Auto).
    // The replacement media item carries the quality in its URI, so the source
    // factory creates either a single muxed source or a video+audio merge on
    // the fly. The position is kept and playback always resumes, exactly like
    // YouTube: it should never strand the user on a paused frame.
    fun setQuality(videoId: String, height: Int?, qualities: VideoQualities) {
        val c = controller ?: return
        val idx = c.currentMediaItemIndex
        if (idx < 0) return
        val video = _queue.value.getOrNull(idx) ?: return
        if (video.videoId != videoId) return
        currentQualities = qualities
        qualityFallbackAttempts = 0
        applyQuality(c, idx, video, qualities, height)
    }

    private fun applyQuality(
        c: MediaController,
        idx: Int,
        video: VideoItem,
        qualities: VideoQualities,
        height: Int?,
        autoPlay: Boolean = true,
    ) {
        // Guard against a queue change between the decision and the action:
        // the item at this index must still be the video we mean to switch.
        if (_queue.value.getOrNull(idx)?.videoId != video.videoId) return
        val current = c.getMediaItemAt(idx)
        if (current.mediaId != video.videoId) return

        val rung = if (height == null) null else qualities.nearest(height) ?: return
        val target = QualityUris.target(video.videoId, rung?.height, qualities) ?: return
        val appliedHeight = rung?.height

        // Already on the right stream: just make sure it is playing. The URI
        // is tracked locally because the controller's media item has no local
        // configuration to read it back from.
        if (currentStreamUrl == target) {
            _qualityHeight.value = appliedHeight
            if (autoPlay) {
                if (c.playbackState == Player.STATE_IDLE) c.prepare()
                if (!c.isPlaying) c.play()
            }
            return
        }

        val position = c.currentPosition.coerceAtLeast(0)
        val duration = c.duration
        store.notePosition(video, position, if (duration > 0) duration else 0)

        // Warm the connection for the incoming stream while the player swaps
        // its source, so DNS + TLS setup for the new CDN host overlaps the
        // teardown and the target quality starts noticeably sooner.
        warmConnections(rung, qualities)

        // A quality swap rebuilds the whole item, so the captions have to ride
        // along explicitly or they would silently disappear on the new stream.
        val subtitles = if (attachedSubtitleVideoId == video.videoId) {
            _subtitle.value?.let { listOf(subtitleConfiguration(it)) }.orEmpty()
        } else {
            emptyList()
        }

        replacingItem = true
        try {
            c.replaceMediaItem(
                idx,
                current.buildUpon()
                    .setUri(target.toUri())
                    .setSubtitleConfigurations(subtitles)
                    .build(),
            )
            c.seekTo(idx, position)
            // A replaced item can come back idle (and after a decoder/network
            // error the player is idle too). play() alone would then only flip
            // playWhenReady and leave the video stuck on a paused frame.
            if (c.playbackState == Player.STATE_IDLE) c.prepare()
        } finally {
            replacingItem = false
        }
        currentStreamUrl = target
        _qualityHeight.value = appliedHeight
        if (autoPlay) c.play()
    }

    // The user's default quality, applied to a video as soon as its ladder is
    // known. The ladder is resolved ahead of the player whenever it can be, so
    // this usually lands within the first second: the video plays on the
    // chosen rung instead of opening the single-file Auto and swapping over.
    private fun applyDefaultQuality(c: MediaController, idx: Int, video: VideoItem) {
        val preferred = prefs.defaultQualityHeight.value
        val resolver = container?.resolver ?: return
        scope.launch {
            val ladder = withContext(Dispatchers.IO) {
                runCatching { resolver.qualities(video.videoId) }.getOrNull()
            } ?: return@launch
            // Already on the right stream: with a preferred rung, when that
            // rung is what Auto plays; with plain Auto, when a single-file
            // stream exists for Auto to open. When YouTube offers no muxed
            // file at all, an Auto item must swap to the merged fallback
            // rung (target() with a null height) or it can never start -
            // it would sit in the error handler's reconnect loop instead.
            if (preferred != null && ladder.playsAutoStream(preferred)) return@launch
            if (preferred == null && ladder.auto != null) return@launch
            // A rung the user picked by hand always wins, however late the
            // ladder lands, and so does a video that has moved on.
            if (_qualityHeight.value != null) return@launch
            if (_queue.value.getOrNull(idx)?.videoId != video.videoId) return@launch
            if (c.getMediaItemAt(idx)?.mediaId != video.videoId) return@launch
            currentQualities = ladder
            // Respect a pause the user managed to hit in the first second:
            // only the swap itself happens, playback is not forced back on.
            applyQuality(c, idx, video, ladder, preferred, autoPlay = c.playWhenReady)
        }
    }

    // Resolve a queue item's ladder before the player reaches it. An autoplay
    // jump (or a tap on a queued row) then opens straight away instead of
    // spending its first second waiting on the extractor.
    private fun prefetchLadder(videoId: String?) {
        val id = videoId ?: return
        val c = container ?: return
        scope.launch(Dispatchers.IO) {
            val ladder = c.resolver.cachedQualities(id)
                ?: runCatching { c.resolver.qualities(id) }.getOrNull()
                ?: return@launch
            // Next-up should start from disk, not just from a resolved
            // ladder: warm its first bytes into the playback cache too
            // (unmetered only, like every other media prefetch). A cached
            // ladder can still be missing those bytes, so this runs either
            // way; already-cached windows cost no network.
            if (c.net.unmetered.value) c.prefetchStarts(ladder)
        }
    }

    // Called when the quality sheet opens. The user usually needs a moment to
    // pick a rung, which is enough time to run the DNS/TCP/TLS handshake for
    // the likely targets. The real ExoPlayer load then reuses those idle
    // connections because both paths use container.playbackHttp.
    fun prewarmQualityOptions(qualities: VideoQualities?) {
        val ladder = qualities ?: return
        val streams = buildList {
            ladder.auto?.let(::add)
            ladder.options.take(4).forEach { addAll(it.playbackStreams(ladder.audio)) }
        }
        warmStreams(streams)
    }

    private fun warmConnections(rung: QualityOption?, qualities: VideoQualities) {
        warmStreams(playbackWarmStreams(qualities, rung?.height))
    }

    // Fire-and-forget small range requests that leave a reusable CDN
    // connection in the playback pool. The response body is consumed (for a
    // normal 206) because closing an unread body would discard the connection
    // instead of returning it to the pool.
    private fun warmStreams(streams: List<ResolvedStream>) {
        val http = container?.playbackHttp ?: return
        val now = System.currentTimeMillis()
        val targets = synchronized(warmedAt) {
            warmedAt.entries.removeAll { now - it.value > WARM_TTL_MS }
            streams.distinctBy { it.url }
                .filter { warmedAt[it.url] == null }
                .also { fresh -> fresh.forEach { warmedAt[it.url] = now } }
        }
        if (targets.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            for (stream in targets) {
                try {
                    val call = http.newCall(
                        Request.Builder()
                            .url(stream.url)
                            .header("Range", "bytes=0-1")
                            .header("Accept-Encoding", "identity")
                            .header("User-Agent", IndioTubeDataSource.USER_AGENT)
                            .build(),
                    )
                    call.timeout().timeout(5, TimeUnit.SECONDS)
                    call.execute().use { response ->
                        val body = response.body
                        if (response.code == 206 && body != null &&
                            body.contentLength() in 0..WARM_BODY_LIMIT
                        ) {
                            body.bytes()
                        }
                    }
                } catch (_: Exception) {
                    synchronized(warmedAt) { warmedAt.remove(stream.url) }
                }
            }
        }
    }

    // Attach (or remove) a caption track on the video that is playing. The
    // whole item is rebuilt from the current one, so the chosen quality URI is
    // preserved, and the position is kept. Replacing an item while playing can
    // leave the player idle, so it is prepared again when needed.
    fun setSubtitles(videoId: String, track: SubtitleTrack?) {
        val c = controller ?: return
        val idx = c.currentMediaItemIndex
        if (idx < 0) return
        val video = _queue.value.getOrNull(idx) ?: return
        if (video.videoId != videoId) return
        val current = c.getMediaItemAt(idx)
        if (current.mediaId != videoId) return

        val previous = _subtitle.value
        // Attaching the same track twice is a no-op; turning captions off must
        // always rebuild the item, because the session copy of it cannot be
        // trusted to carry the subtitle configuration.
        val alreadyAttached = track != null &&
            attachedSubtitleVideoId == videoId &&
            attachedSubtitleUrl == track.url
        if (track == null && previous == null && attachedSubtitleVideoId == null) return
        _subtitle.value = track
        if (track != null) captionRetryAttempted = false
        if (alreadyAttached) return

        val configs = if (track == null) emptyList() else listOf(subtitleConfiguration(track))
        // Keep a URI on the replacement even when the controller copy lost its
        // local configuration; without one the item cannot be played.
        val baseUri = currentStreamUrl?.toUri()
            ?: current.localConfiguration?.uri
            ?: "indio://stream/${video.videoId}".toUri()

        val wasPlaying = c.playWhenReady
        val position = c.currentPosition.coerceAtLeast(0)
        val duration = c.duration
        store.notePosition(video, position, if (duration > 0) duration else 0)
        replacingItem = true
        try {
            c.replaceMediaItem(
                idx,
                current.buildUpon()
                    .setUri(baseUri)
                    .setSubtitleConfigurations(configs)
                    .build(),
            )
            c.seekTo(idx, position)
            if (c.playbackState == Player.STATE_IDLE) c.prepare()
        } finally {
            replacingItem = false
        }
        attachedSubtitleVideoId = if (track == null) null else videoId
        attachedSubtitleUrl = track?.url
        if (wasPlaying) c.play()
    }

    private fun subtitleConfiguration(track: SubtitleTrack): MediaItem.SubtitleConfiguration =
        MediaItem.SubtitleConfiguration.Builder(track.url.toUri())
            .setMimeType(track.mime)
            .setLanguage(track.languageTag)
            .setLabel(track.label)
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
            .setRoleFlags(C.ROLE_FLAG_CAPTION)
            .build()

    fun stop() {
        val c = controller ?: return
        val v = _queue.value.getOrNull(c.currentMediaItemIndex)
        if (v != null) {
            val d = c.duration
            store.notePosition(v, c.currentPosition.coerceAtLeast(0), if (d > 0) d else 0)
        }
        c.stop()
    }

    // Dismiss the mini player entirely.
    // Called when the hosting activity is destroyed. Playback lives on in the
    // service; this only stops this controller's polling and countdown and
    // drops the MediaController connection so a recreated activity does not
    // leave a second controller racing the new one.
    fun release() {
        countdownArmed = false
        cancelUpNext()
        endWatchSession()
        container?.stats?.flush()
        controller?.release()
        controller = null
        _connected.value = false
        scope.cancel()
    }

    fun clear() {
        val c = controller ?: return
        val v = _queue.value.getOrNull(c.currentMediaItemIndex)
        if (v != null) {
            val d = c.duration
            store.notePosition(v, c.currentPosition.coerceAtLeast(0), if (d > 0) d else 0)
        }
        c.stop()
        c.clearMediaItems()
        _queue.value = emptyList()
        _index.value = -1
        _playing.value = false
        _position.value = 0
        _duration.value = 0
        _qualityHeight.value = null
        currentQualities = null
        qualityFallbackAttempts = 0
        lastMediaId = null
        _subtitle.value = null
        captionRetryAttempted = false
        attachedSubtitleVideoId = null
        attachedSubtitleUrl = null
        currentStreamUrl = null
        builtItemUri = null
        cancelUpNext()
        _upNext.value = null
    }

    // The media items a queue start plays. Every row keeps its own Auto URI
    // except the one starting now: with a default quality set, and its ladder
    // already known, that row opens the chosen rung straight away instead of
    // playing the single file and swapping a second later. A ladder that is
    // not known yet leaves the start on Auto - the default is then applied by
    // applyDefaultQuality the moment the ladder arrives.
    private fun buildItems(videos: List<VideoItem>, startIndex: Int): List<MediaItem> {
        val startVideo = videos.getOrNull(startIndex)
        val preferred = prefs.defaultQualityHeight.value
        val ladder = startVideo?.let { container?.resolver?.cachedQualities(it.videoId) }
        val startUri = if (startVideo != null && ladder != null &&
            (preferred == null || ladder.auto == null || !ladder.playsAutoStream(preferred))
        ) {
            // target() with a null height is the plain Auto URI when a muxed
            // file exists, and the merged fallback rung when none does.
            QualityUris.target(startVideo.videoId, preferred, ladder)
        } else {
            null
        }
        builtItemUri = startVideo?.let { startUri ?: QualityUris.auto(it.videoId) }
        // A start on the preferred rung opens streams the player is about to
        // fetch anyway, so their CDN connections are worth warming while it
        // prepares. A plain Auto start needs no warm: its own load is the
        // first request to that host either way.
        if (startUri != null && ladder != null) {
            warmStreams(playbackWarmStreams(ladder, preferred))
        }
        prefetchLadder(videos.getOrNull(startIndex + 1)?.videoId)
        return videos.mapIndexed { i, v ->
            toMediaItem(v, if (i == startIndex) startUri ?: QualityUris.auto(v.videoId) else QualityUris.auto(v.videoId))
        }
    }

    private fun toMediaItem(v: VideoItem, uri: String = QualityUris.auto(v.videoId)): MediaItem {
        val meta = MediaMetadata.Builder()
            .setTitle(v.title.ifBlank { "Video" })
            .setArtist(v.channelName)
            .apply { v.thumbnail?.let { setArtworkUri(it.toUri()) } }
            .build()
        return MediaItem.Builder()
            .setMediaId(v.videoId)
            .setUri(uri)
            .setMediaMetadata(meta)
            .build()
    }

    private fun friendlyError(e: PlaybackException): String {
        return when (e.errorCode) {
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            -> "Couldn't fetch this video. Tap play to retry."
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            -> "No connection to YouTube right now."
            else -> "This video wouldn't play. Tap play to retry."
        }
    }
}
