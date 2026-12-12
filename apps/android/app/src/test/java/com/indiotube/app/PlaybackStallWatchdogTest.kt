package com.indiotube.app

import com.indiotube.app.player.PlaybackStallWatchdog
import com.indiotube.app.player.StallAction
import com.indiotube.app.player.StallSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

// The stall watchdog: a loader that hangs silently reports no error, so
// recovery is driven by the absence of playhead/buffered movement. These
// tests pin the escalation ladder and the cases that must stay quiet
// (pauses, the ended state, slow-but-alive downloads still creeping).
class PlaybackStallWatchdogTest {

    private fun sample(
        nowMs: Long,
        positionMs: Long = 0,
        bufferedMs: Long = 0,
        signature: String = "video|indio://stream/video",
        shouldBePlaying: Boolean = true,
        isPlaying: Boolean = false,
        isEnded: Boolean = false,
    ) = StallSample(nowMs, positionMs, bufferedMs, signature, shouldBePlaying, isPlaying, isEnded)

    @Test
    fun escalatesReseekReplaceStepDownOnSilence() {
        val w = PlaybackStallWatchdog(thresholdMs = 8_000)
        assertNull(w.onSample(sample(0)))
        assertNull(w.onSample(sample(7_999)))
        assertEquals(StallAction.RESEEK, w.onSample(sample(8_000)))
        assertNull(w.onSample(sample(15_999)))
        assertEquals(StallAction.REPLACE_ITEM, w.onSample(sample(16_000)))
        assertEquals(StallAction.STEP_DOWN, w.onSample(sample(24_000)))
        assertEquals(StallAction.STEP_DOWN, w.onSample(sample(32_000)))
    }

    @Test
    fun bufferedProgressResetsTheClockButNotTheLadder() {
        val w = PlaybackStallWatchdog(thresholdMs = 8_000)
        w.onSample(sample(0))
        assertEquals(StallAction.RESEEK, w.onSample(sample(8_000)))
        // The download is alive again (buffered edge creeping): no action,
        // and the next silence continues the ladder instead of restarting.
        assertNull(w.onSample(sample(15_000, bufferedMs = 5_000)))
        assertNull(w.onSample(sample(22_999, bufferedMs = 5_000)))
        assertEquals(StallAction.REPLACE_ITEM, w.onSample(sample(23_000, bufferedMs = 5_000)))
    }

    @Test
    fun realPlaybackForgivesTheLadder() {
        val w = PlaybackStallWatchdog(thresholdMs = 8_000)
        w.onSample(sample(0))
        assertEquals(StallAction.RESEEK, w.onSample(sample(8_000)))
        assertNull(w.onSample(sample(9_000, positionMs = 9_000, bufferedMs = 20_000, isPlaying = true)))
        assertNull(w.onSample(sample(16_999, positionMs = 9_000, bufferedMs = 20_000)))
        assertEquals(StallAction.RESEEK, w.onSample(sample(17_000, positionMs = 9_000, bufferedMs = 20_000)))
    }

    @Test
    fun pausedAndEndedNeverEscalate() {
        val w = PlaybackStallWatchdog(thresholdMs = 8_000)
        w.onSample(sample(0))
        // User-paused: arbitrarily long silences are fine, and resuming
        // gets a full fresh window.
        assertNull(w.onSample(sample(60_000, shouldBePlaying = false)))
        assertNull(w.onSample(sample(67_999)))
        assertEquals(StallAction.RESEEK, w.onSample(sample(68_000)))

        val ended = PlaybackStallWatchdog(thresholdMs = 8_000)
        ended.onSample(sample(0))
        assertNull(ended.onSample(sample(60_000, isEnded = true)))
        assertNull(ended.onSample(sample(120_000, isEnded = true)))
    }

    @Test
    fun giveUpSticksUntilResetOrNewSignature() {
        val w = PlaybackStallWatchdog(thresholdMs = 8_000)
        w.onSample(sample(0))
        w.onSample(sample(8_000))
        w.markGaveUp()
        assertNull(w.onSample(sample(60_000)))
        // A new stream (quality switch, next video) revives the watchdog.
        assertNull(w.onSample(sample(61_000, signature = "video|indio://stream/video?type=muxed&h=720")))
        assertEquals(
            StallAction.RESEEK,
            w.onSample(sample(69_000, signature = "video|indio://stream/video?type=muxed&h=720")),
        )
        // And an explicit reset (the viewer pressed play again) does too.
        w.markGaveUp()
        w.reset()
        assertNull(w.onSample(sample(100_000)))
        assertEquals(StallAction.RESEEK, w.onSample(sample(108_000)))
    }

    @Test
    fun postponePushesTheDeadlineOut() {
        val w = PlaybackStallWatchdog(thresholdMs = 8_000)
        w.onSample(sample(0))
        w.postpone(5_000)
        assertNull(w.onSample(sample(12_999)))
        assertEquals(StallAction.RESEEK, w.onSample(sample(13_000)))
    }
}
