package com.indiotube.app.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

// Watch-page metadata loading policy (parity with the desktop shell's
// watchMetaLogic).
//
// The `watch` request carries the title row, description, actions and the
// whole Up-next rail in one payload, on a different host path than the
// video itself — so the video can start instantly (warmed ladder) while
// the metadata host is throttling (connect timeouts). Two failure modes
// came from retrying that request naïvely:
//
// - retry multiplication: the transport already retries transient failures
//   itself, so more attempts in the UI turned one dead host into minutes
//   of placeholders;
// - unbounded waiting: nothing ever told the page to stop waiting, so a
//   slow or hanging request left the description/rail absent indefinitely
//   (previously the watch metadata was fetched exactly once and a failure
//   was swallowed, leaving the rail empty until the page was reopened).
//
// This loop fixes both without hiding real failures: attempts are strictly
// sequential (never two in flight from the loop), backoff is capped, and a
// display deadline flips the page to its degraded layout while the request
// is still trying. The rules are injectable so they are unit-tested rather
// than waited out against a throttling host.
object WatchMetaLogic {

    /** How long the page may wait before the degraded layout takes over. */
    const val DISPLAY_TIMEOUT_MS = 9_000L

    /** First retry delay after a failed attempt. */
    const val FIRST_RETRY_MS = 1_000L

    /** Retry delays never grow past this, so recovery stays prompt. */
    const val MAX_RETRY_MS = 15_000L

    fun retryDelay(retryIndex: Int, firstMs: Long = FIRST_RETRY_MS, maxMs: Long = MAX_RETRY_MS): Long {
        val index = retryIndex.coerceAtLeast(0)
        var delayMs = firstMs
        repeat(index) {
            delayMs = (delayMs * 2).coerceAtMost(maxMs)
            if (delayMs >= maxMs) return delayMs
        }
        return delayMs.coerceAtMost(maxMs)
    }

    /**
     * Run attempts until one succeeds or the caller cancels. Returns
     * normally on success or cancellation; it never throws for a failed
     * attempt — failures go to [onFailure] and are retried after a capped
     * backoff. A slow attempt reports [onLoadingTooLong] at the display
     * deadline but is never duplicated: the next attempt starts only after
     * the previous one settles. Cancellation of the calling coroutine ends
     * the loop promptly and is not reported as a failure.
     */
    suspend fun <T> runMetaLoop(
        task: suspend () -> T,
        displayTimeoutMs: Long = DISPLAY_TIMEOUT_MS,
        firstRetryMs: Long = FIRST_RETRY_MS,
        maxRetryMs: Long = MAX_RETRY_MS,
        sleeper: suspend (Long) -> Unit = { delay(it) },
        onAttemptStart: () -> Unit = {},
        onAttemptEnd: () -> Unit = {},
        onLoadingTooLong: () -> Unit,
        onFailure: (Throwable) -> Unit,
        onSuccess: (T) -> Unit,
    ) {
        var retryIndex = 0
        while (currentCoroutineContext().isActive) {
            onAttemptStart()
            var outcome: Result<T>? = null
            try {
                outcome = coroutineScope {
                    val deferred = async { runCatching { task() } }
                    val watcher = async {
                        delay(displayTimeoutMs)
                        if (!deferred.isCompleted) onLoadingTooLong()
                    }
                    val result = deferred.await()
                    watcher.cancel()
                    result
                }
            } finally {
                onAttemptEnd()
            }
            // A cancelled scope throws out of the try above, so reaching
            // here with no outcome means the attempt was abandoned.
            val result = outcome ?: return
            if (!currentCoroutineContext().isActive) return
            result.fold(
                onSuccess = { data ->
                    onSuccess(data)
                    return
                },
                onFailure = { error ->
                    if (error is CancellationException) return
                    onFailure(error)
                },
            )
            sleeper(retryDelay(retryIndex, firstRetryMs, maxRetryMs))
            retryIndex += 1
        }
    }
}
