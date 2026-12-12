// Watch-page metadata loading policy.
//
// The `watch` request carries the title row, description, actions and the
// whole Up-next rail in one payload, on a different host path than the
// video itself — so the video can start instantly (cached ladder) while
// the metadata host is throttling (connect timeouts). Two failure modes
// came from retrying that request naïvely:
//
// - retry multiplication: the transport already retries transient failures
//   three times, so three more attempts in the renderer (times the quiet
//   retries) turned one dead host into minutes of skeleton placeholders;
// - unbounded skeleton: nothing ever told the page to stop waiting, so a
//   slow or hanging request left the placeholders up indefinitely.
//
// This loop fixes both without hiding real failures: attempts are strictly
// sequential (never two in flight from the loop), backoff is capped, and a
// display deadline flips the page to its degraded layout while the request
// is still trying. The rules are pure/injectable so they are unit-tested
// rather than waited out against a throttling host.

/** How long the skeleton may stand before the degraded layout takes over. */
export const META_DISPLAY_TIMEOUT_MS = 9_000;
/** First retry delay after a failed attempt. */
export const META_FIRST_RETRY_MS = 1_000;
/** Retry delays never grow past this, so recovery stays prompt. */
export const META_MAX_RETRY_MS = 15_000;

export function metaRetryDelay(
  retryIndex: number,
  firstMs: number = META_FIRST_RETRY_MS,
  maxMs: number = META_MAX_RETRY_MS,
): number {
  const index = Math.max(0, Math.floor(retryIndex) || 0);
  return Math.min(maxMs, firstMs * 2 ** index);
}

export interface WatchMetaLoopDeps<T> {
  /** One metadata attempt. The shell's transport retries transients itself. */
  task: () => Promise<T>;
  isCancelled: () => boolean;
  /** An attempt started (lets the caller refuse overlapping manual retries). */
  onAttemptStart?: () => void;
  /** The attempt settled, success or failure. Always paired with start. */
  onAttemptEnd?: () => void;
  /** The attempt is still running past the display deadline. */
  onLoadingTooLong: () => void;
  onSuccess: (data: T) => void;
  onFailure: (error: unknown) => void;
  sleep?: (ms: number) => Promise<void>;
  setTimer?: (fn: () => void, ms: number) => unknown;
  clearTimer?: (handle: unknown) => void;
  displayTimeoutMs?: number;
  firstRetryMs?: number;
  maxRetryMs?: number;
}

const defaultSleep = (ms: number) => new Promise<void>((resolve) => {
  setTimeout(resolve, ms);
});

/**
 * Run attempts until one succeeds or the caller cancels. Resolves when the
 * loop ends (success or cancellation); it never rejects for a failed
 * attempt — failures go to `onFailure` and are retried after a capped
 * backoff. A slow attempt reports `onLoadingTooLong` at the display
 * deadline but is never duplicated: the next attempt starts only after the
 * previous one settles.
 */
export async function runWatchMetaLoop<T>(deps: WatchMetaLoopDeps<T>): Promise<void> {
  const sleep = deps.sleep ?? defaultSleep;
  const setTimer = deps.setTimer ?? ((fn: () => void, ms: number) => globalThis.setTimeout(fn, ms));
  const clearTimer = deps.clearTimer ?? ((handle: unknown) => {
    globalThis.clearTimeout(handle as never);
  });
  const displayTimeoutMs = deps.displayTimeoutMs ?? META_DISPLAY_TIMEOUT_MS;

  let retryIndex = 0;
  while (!deps.isCancelled()) {
    let settled = false;
    deps.onAttemptStart?.();
    const timer = setTimer(() => {
      if (!settled && !deps.isCancelled()) deps.onLoadingTooLong();
    }, displayTimeoutMs);
    try {
      const data = await deps.task();
      settled = true;
      clearTimer(timer);
      deps.onAttemptEnd?.();
      if (deps.isCancelled()) return;
      deps.onSuccess(data);
      return;
    } catch (error) {
      settled = true;
      clearTimer(timer);
      deps.onAttemptEnd?.();
      if (deps.isCancelled()) return;
      deps.onFailure(error);
      await sleep(metaRetryDelay(retryIndex, deps.firstRetryMs, deps.maxRetryMs));
      retryIndex += 1;
    }
  }
}
