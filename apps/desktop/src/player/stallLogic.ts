// The progress watchdog's decision table.
//
// The player's own events cannot be trusted to report a stall: a fetch that
// never answers fires no `waiting`/`error`, and a SourceBuffer update that
// never ends fires nothing at all — both left the spinner turning forever.
// So the player samples what *progress* looks like (the playhead moving,
// the buffered edge growing, fresh bytes landing in the MSE session, the
// element becoming ready) and this state machine decides when the absence
// of all of it means "recover, now".
//
// Two windows, on purpose: before anything has ever progressed, a cold
// start on a slow link may legitimately take a while to land its first
// bytes (the proxy answers a range only once it is whole), so the initial
// window is generous. Once progress has happened, silence means a hang,
// and the tighter window escalates quickly. The first escalation leaves
// MSE for the two-element fallback; later ones re-extract the stream
// through the player's bounded recovery ladder.

export interface PlaybackProgressSample {
  nowMs: number;
  currentTime: number;
  bufferedEnd: number;
  fetchedBytes: number;
  readyState: number;
}

export interface StallWatchdogState {
  signature: string | null;
  lastProgressAt: number;
  lastSample: PlaybackProgressSample | null;
  everProgressed: boolean;
  attempts: number;
}

export const STALL_PROGRESS_WINDOW_MS = 10_000;
export const STALL_INITIAL_WINDOW_MS = 25_000;

export type StallAction = 'mse-fallback' | 'recover';

const EPSILON_SECONDS = 0.08;

export function createStallWatchdogState(): StallWatchdogState {
  return {
    signature: null,
    lastProgressAt: 0,
    lastSample: null,
    everProgressed: false,
    attempts: 0,
  };
}

function hasAnyProgress(sample: PlaybackProgressSample): boolean {
  return sample.currentTime > 0.05
    || sample.bufferedEnd > 0.05
    || sample.fetchedBytes > 0;
}

function progressedSince(prev: PlaybackProgressSample, sample: PlaybackProgressSample): boolean {
  return Math.abs(sample.currentTime - prev.currentTime) > EPSILON_SECONDS
    || Math.abs(sample.bufferedEnd - prev.bufferedEnd) > EPSILON_SECONDS
    || sample.fetchedBytes !== prev.fetchedBytes
    || sample.readyState > prev.readyState;
}

/**
 * Feeds one sample into the watchdog. `signature` identifies the current
 * source pair: a new source (quality switch, fallback, fresh extraction)
 * starts a fresh grace window and a fresh escalation ladder, while the
 * same source keeps its attempt count across pauses. `armed` is false
 * whenever playback is not supposed to be making progress (user paused on
 * a ready frame, an error or blocked start on screen, the ended state):
 * disarmed samples only re-baseline the clock.
 */
export function stallActionForSample(
  state: StallWatchdogState,
  sample: PlaybackProgressSample,
  options: { signature: string; armed: boolean; mseAvailable: boolean },
): StallAction | null {
  if (state.signature !== options.signature) {
    state.signature = options.signature;
    state.lastProgressAt = sample.nowMs;
    state.lastSample = sample;
    state.everProgressed = hasAnyProgress(sample);
    state.attempts = 0;
    return null;
  }

  if (!options.armed) {
    state.lastProgressAt = sample.nowMs;
    state.lastSample = sample;
    return null;
  }

  const prev = state.lastSample;
  if (prev) {
    if (progressedSince(prev, sample)) {
      // The playhead itself moving means playback really resumed, so the
      // escalation ladder starts over. Bytes merely landing (the pump
      // fetching ahead of a frozen playhead) are progress, but they do
      // not forgive earlier failed escalations.
      if (Math.abs(sample.currentTime - prev.currentTime) > EPSILON_SECONDS) {
        state.attempts = 0;
      }
      if (hasAnyProgress(sample)) state.everProgressed = true;
      state.lastProgressAt = sample.nowMs;
    }
  } else {
    state.everProgressed = hasAnyProgress(sample);
    state.lastProgressAt = sample.nowMs;
  }
  state.lastSample = sample;

  if (sample.nowMs < state.lastProgressAt) {
    // Clock moved backwards (sleep, suspend): restart the window rather
    // than firing on a negative elapsed time.
    state.lastProgressAt = sample.nowMs;
    return null;
  }

  const windowMs = state.everProgressed ? STALL_PROGRESS_WINDOW_MS : STALL_INITIAL_WINDOW_MS;
  if (sample.nowMs - state.lastProgressAt < windowMs) return null;

  const action: StallAction = options.mseAvailable && state.attempts === 0 ? 'mse-fallback' : 'recover';
  state.attempts += 1;
  state.lastProgressAt = sample.nowMs;
  return action;
}
