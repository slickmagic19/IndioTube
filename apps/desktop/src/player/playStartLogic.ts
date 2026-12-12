// Starting playback is racy in ways a single `play()` rejection cannot
// describe. A play request can be interrupted by a pause, a seek or a source
// swap at the same moment another path (the MSE session, the split-stream
// starter, a quality-switch resume) gets the element running. Treating every
// rejection as "playback was blocked" therefore put a full-screen error over
// a video that was already playing.
//
// The rules here are deliberately literal:
// - the element's live state at settle time is authoritative;
// - `AbortError` means the request was interrupted, not policy-blocked;
// - `NotAllowedError` gets one muted retry before the viewer is asked to
//   click, and the element's previous muted state is restored afterwards;
// - a superseded attempt (newer video, newer play request, or a pause) can
//   never surface state for the attempt that replaced it.
export interface PlayableMediaElement {
  paused: boolean;
  ended: boolean;
  readyState: number;
  muted: boolean;
  play(): Promise<void>;
}

export interface PlayRejectionSnapshot {
  paused: boolean;
  ended: boolean;
  readyState: number;
}

export type PlayAttemptOutcome =
  | 'playing'
  | 'blocked'
  | 'interrupted'
  | 'failed'
  | 'stale';

export interface AttemptPlayOptions {
  /** Retry once muted after a policy rejection, then restore `muted`. */
  allowMutedFallback?: boolean;
  /** False once this attempt has been superseded by a pause, source swap or newer video. */
  isCurrent?: () => boolean;
}

export function playSnapshot(element: PlayableMediaElement): PlayRejectionSnapshot {
  return {
    paused: element.paused,
    ended: element.ended,
    readyState: element.readyState,
  };
}

export function rejectionName(reason: unknown): string {
  if (typeof reason === 'string') return reason;
  if (reason && typeof reason === 'object') {
    const named = reason as { name?: unknown; message?: unknown };
    const parts = [named.name, named.message]
      .filter((part): part is string => typeof part === 'string' && part.length > 0);
    return parts.join(' ');
  }
  return '';
}

/**
 * Classify a rejected `play()` from the element as it is *when the rejection
 * settles*, not as it was when the request started. That distinction is the
 * whole fix for an error overlay appearing over playing video.
 */
export function playRejectionOutcome(
  reason: unknown,
  snapshot: PlayRejectionSnapshot,
): Exclude<PlayAttemptOutcome, 'stale'> {
  if (!snapshot.paused && !snapshot.ended) return 'playing';
  const name = rejectionName(reason).toLowerCase();

  // Chromium rejects the pending promise with AbortError when pause(), load()
  // or a new source interrupts it. That is a normal part of switching and
  // seeking; the replacement path owns starting playback again.
  if (name.includes('abort') || name.includes('interrupt')) return 'interrupted';

  if (
    name.includes('notallowed')
    || name.includes('not allowed')
    || name.includes('user gesture')
    || name.includes('autoplay')
    || name.includes('permission')
  ) {
    return 'blocked';
  }
  return 'failed';
}

function isPlaying(element: PlayableMediaElement): boolean {
  return !element.paused && !element.ended;
}

/**
 * Ask an element to play and report what actually happened. A resolved
 * promise is not trusted on its own: if the element was paused again before
 * the continuation ran, the attempt was interrupted. Likewise, a rejected
 * promise is ignored when playback is meanwhile running.
 */
export async function attemptPlay(
  element: PlayableMediaElement,
  options: AttemptPlayOptions = {},
): Promise<PlayAttemptOutcome> {
  const isCurrent = options.isCurrent ?? (() => true);
  if (!isCurrent()) return 'stale';
  if (isPlaying(element)) return 'playing';

  try {
    await element.play();
  } catch (reason) {
    if (!isCurrent()) return 'stale';
    const outcome = playRejectionOutcome(reason, playSnapshot(element));
    if (outcome !== 'blocked' || !options.allowMutedFallback || element.muted) {
      return outcome;
    }

    // A muted element may start without a fresh gesture. Restore the prior
    // muted state as soon as it is running so the fallback never leaves the
    // viewer with a silently muted video.
    const wasMuted = element.muted;
    element.muted = true;
    try {
      await element.play();
    } catch (fallbackReason) {
      const fallbackOutcome = playRejectionOutcome(fallbackReason, playSnapshot(element));
      element.muted = wasMuted;
      if (!isCurrent()) return 'stale';
      return fallbackOutcome;
    }
    const playingNow = isPlaying(element);
    element.muted = wasMuted;
    if (!isCurrent()) return 'stale';
    return playingNow ? 'playing' : 'interrupted';
  }

  if (!isCurrent()) return 'stale';
  return isPlaying(element) ? 'playing' : 'interrupted';
}

/**
 * The error/blocked overlay is for a player that is not running. Authoritative
 * playback (or PiP, where the frame lives elsewhere) always wins over a
 * possibly stale error string.
 */
export function shouldShowPlayerError(input: {
  playing: boolean;
  pipActive?: boolean;
  error?: string | null;
  playBlocked?: boolean;
}): boolean {
  if (input.playing || input.pipActive) return false;
  return Boolean(input.error || input.playBlocked);
}
