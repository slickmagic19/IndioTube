package com.indiotube.app.player

// The no-progress watchdog behind PlaybackController's stall recovery.
//
// A loader that hangs (a CDN socket that stays open but silent, a resolve
// that never returns) produces no player error and no state change: the
// player just sits in BUFFERING with the spinner up forever, which is
// exactly the failure this exists to end. So the controller feeds the
// watchdog a sample every poll tick — playhead, buffered position, and
// whether playback is supposed to be moving — and the watchdog decides
// when silence has lasted long enough to act, and what to try next:
//
//   1. RESEEK       — seek to the current position, forcing the loader to
//                     reopen there on a fresh connection;
//   2. REPLACE_ITEM — rebuild the current media item in place, resetting
//                     its period and loaders outright;
//   3. STEP_DOWN    — hand back to the controller to switch streams
//                     (lower quality / freshly resolved URLs), bounded by
//                     the controller's own attempt budget.
//
// Progress is movement of either the playhead or the buffered edge: a
// slow-but-alive download keeps the buffered position creeping and is
// never punished, while a truly silent loader is. Reaching actual
// playback (isPlaying) forgives the ladder; buffered-only progress does
// not, so repeated stalls keep escalating instead of looping on rung one.

data class StallSample(
    val nowMs: Long,
    val positionMs: Long,
    val bufferedMs: Long,
    val signature: String,
    val shouldBePlaying: Boolean,
    val isPlaying: Boolean,
    val isEnded: Boolean,
)

enum class StallAction {
    RESEEK,
    REPLACE_ITEM,
    STEP_DOWN,
}

class PlaybackStallWatchdog(
    private val thresholdMs: Long = DEFAULT_THRESHOLD_MS,
) {
    companion object {
        const val DEFAULT_THRESHOLD_MS = 8_000L
        private const val EPSILON_MS = 150L
    }

    private var initialized = false
    private var lastProgressAt = 0L
    private var lastPositionMs = 0L
    private var lastBufferedMs = 0L
    private var lastSignature: String? = null
    private var attempts = 0
    private var gaveUp = false

    fun reset() {
        initialized = false
        lastProgressAt = 0L
        lastPositionMs = 0L
        lastBufferedMs = 0L
        lastSignature = null
        attempts = 0
        gaveUp = false
    }

    fun markGaveUp() {
        gaveUp = true
    }

    // An async escalation (a fresh ladder resolution) is still working:
    // push the deadline out instead of firing the next rung on top of it.
    fun postpone(nowMs: Long) {
        if (initialized) lastProgressAt = nowMs
    }

    fun onSample(sample: StallSample): StallAction? {
        // A different video or stream starts a fresh ladder with a full
        // grace window; the poll that notices the change only baselines.
        if (sample.signature != lastSignature) {
            lastSignature = sample.signature
            attempts = 0
            gaveUp = false
            initialized = true
            lastProgressAt = sample.nowMs
            lastPositionMs = sample.positionMs
            lastBufferedMs = sample.bufferedMs
            return null
        }
        if (gaveUp) return null

        if (sample.isPlaying) {
            attempts = 0
            initialized = true
            lastProgressAt = sample.nowMs
            lastPositionMs = sample.positionMs
            lastBufferedMs = sample.bufferedMs
            return null
        }

        if (!sample.shouldBePlaying || sample.isEnded || !initialized) {
            initialized = true
            lastProgressAt = sample.nowMs
            lastPositionMs = sample.positionMs
            lastBufferedMs = sample.bufferedMs
            return null
        }

        if (sample.nowMs < lastProgressAt) {
            // Clock moved backwards (sleep, suspend): restart the window
            // rather than firing on a negative elapsed time.
            lastProgressAt = sample.nowMs
            lastPositionMs = sample.positionMs
            lastBufferedMs = sample.bufferedMs
            return null
        }

        val progressed = kotlin.math.abs(sample.positionMs - lastPositionMs) > EPSILON_MS ||
            kotlin.math.abs(sample.bufferedMs - lastBufferedMs) > EPSILON_MS
        if (progressed) lastProgressAt = sample.nowMs
        lastPositionMs = sample.positionMs
        lastBufferedMs = sample.bufferedMs

        if (sample.nowMs - lastProgressAt < thresholdMs) return null

        val action = when (attempts) {
            0 -> StallAction.RESEEK
            1 -> StallAction.REPLACE_ITEM
            else -> StallAction.STEP_DOWN
        }
        attempts += 1
        lastProgressAt = sample.nowMs
        return action
    }
}
