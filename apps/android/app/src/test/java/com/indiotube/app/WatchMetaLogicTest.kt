package com.indiotube.app

import com.indiotube.app.ui.WatchMetaLogic
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// The watch page must never wait on metadata forever: when the metadata
// host throttles, the display deadline flips the page to its degraded
// layout while retries continue in the background — sequentially, with
// capped backoff, and never duplicated. These tests pin that loop with
// injected sleeps and millisecond deadlines instead of a real network
// (parity with the desktop shell's watchMetaLogic tests).
class WatchMetaLogicTest {

    @Test
    fun retryDelayDoublesFromTheFirstDelayAndCapsAtTheMaximum() {
        assertEquals(1_000L, WatchMetaLogic.retryDelay(0))
        assertEquals(2_000L, WatchMetaLogic.retryDelay(1))
        assertEquals(4_000L, WatchMetaLogic.retryDelay(2))
        assertEquals(WatchMetaLogic.MAX_RETRY_MS, WatchMetaLogic.retryDelay(10))
        assertEquals(1_000L, WatchMetaLogic.retryDelay(-3))
    }

    @Test
    fun defaultsBoundTheWaitingPhase() {
        assertTrue(WatchMetaLogic.DISPLAY_TIMEOUT_MS <= 10_000L)
        assertTrue(WatchMetaLogic.MAX_RETRY_MS <= 20_000L)
    }

    @Test
    fun firstTrySuccessBalancesAttemptCallbacks() = runBlocking {
        var inFlight = 0
        var starts = 0
        var failures = 0
        var succeeded: String? = null
        WatchMetaLogic.runMetaLoop(
            task = { "watch" },
            onAttemptStart = { inFlight++; starts++ },
            onAttemptEnd = { inFlight-- },
            onLoadingTooLong = {},
            onFailure = { failures++ },
            onSuccess = { succeeded = it },
        )
        assertEquals("watch", succeeded)
        assertEquals(0, failures)
        assertEquals(1, starts)
        assertEquals(0, inFlight)
    }

    @Test
    fun failuresRetryWithGrowingDelaysUntilOneSucceeds() = runBlocking {
        val delays = mutableListOf<Long>()
        var calls = 0
        var failures = 0
        var succeeded: String? = null
        WatchMetaLogic.runMetaLoop(
            task = {
                calls++
                if (calls < 3) throw IOException("10060")
                "watch"
            },
            firstRetryMs = 100,
            maxRetryMs = 1_000,
            sleeper = { delays.add(it) },
            onLoadingTooLong = {},
            onFailure = { failures++ },
            onSuccess = { succeeded = it },
        )
        assertEquals(3, calls)
        assertEquals(2, failures)
        assertEquals(listOf(100L, 200L), delays)
        assertEquals("watch", succeeded)
    }

    @Test
    fun tooLongAttemptReportsAtTheDeadlineButStillDeliversItsSuccess() = runBlocking {
        var tooLong = 0
        var succeeded: String? = null
        WatchMetaLogic.runMetaLoop(
            task = { delay(80); "slow-watch" },
            displayTimeoutMs = 5,
            onLoadingTooLong = { tooLong++ },
            onFailure = {},
            onSuccess = { succeeded = it },
        )
        assertEquals(1, tooLong)
        assertEquals("slow-watch", succeeded)
    }

    @Test
    fun neverStartsASecondAttemptWhileOneIsPending() = runBlocking {
        val gate = CompletableDeferred<String>()
        var calls = 0
        var inFlight = 0
        var tooLong = 0
        var succeeded: String? = null
        val job = async {
            WatchMetaLogic.runMetaLoop(
                task = { calls++; gate.await() },
                displayTimeoutMs = 5,
                onAttemptStart = { inFlight++ },
                onAttemptEnd = { inFlight-- },
                onLoadingTooLong = { tooLong++ },
                onFailure = {},
                onSuccess = { succeeded = it },
            )
        }
        delay(50)
        // Past the display deadline, still exactly one attempt running.
        assertEquals(1, calls)
        assertEquals(1, tooLong)
        assertEquals(1, inFlight)
        gate.complete("watch")
        job.await()
        assertEquals("watch", succeeded)
        assertEquals(0, inFlight)
    }

    @Test
    fun cancellationStopsRetrying() = runBlocking {
        var calls = 0
        var failures = 0
        lateinit var job: Job
        job = async {
            WatchMetaLogic.runMetaLoop(
                task = { calls++; throw IOException("down") },
                sleeper = {},
                onLoadingTooLong = {},
                onFailure = { failures++; if (failures == 2) job.cancel() },
                onSuccess = {},
            )
        }
        job.join()
        assertEquals(2, calls)
        assertEquals(2, failures)
    }

    @Test
    fun cancellationWhilePendingIsNotReportedAsFailure() = runBlocking {
        var calls = 0
        var inFlight = 0
        var failures = 0
        var succeeded: String? = null
        val job = async {
            WatchMetaLogic.runMetaLoop(
                task = { calls++; delay(10_000); "x" },
                displayTimeoutMs = 60_000,
                onAttemptStart = { inFlight++ },
                onAttemptEnd = { inFlight-- },
                onLoadingTooLong = {},
                onFailure = { failures++ },
                onSuccess = { succeeded = it },
            )
        }
        delay(30)
        job.cancel()
        withTimeout(3_000) { job.join() }
        assertEquals(1, calls)
        assertEquals(0, failures)
        assertNull(succeeded)
        assertEquals(0, inFlight)
    }
}
