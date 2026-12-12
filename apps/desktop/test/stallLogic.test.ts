// The stall watchdog: a fetch or append that never answers fires no player
// event, so recovery has to be driven by the absence of progress instead.
// These tests pin when the watchdog fires, what it asks for first, and when
// it must stay quiet (pauses, blocked starts, slow-but-alive starts).
import { describe, expect, it } from 'vitest';
import {
  createStallWatchdogState,
  stallActionForSample,
  STALL_INITIAL_WINDOW_MS,
  STALL_PROGRESS_WINDOW_MS,
  type PlaybackProgressSample,
} from '../src/player/stallLogic';

function sample(overrides: Partial<PlaybackProgressSample> = {}): PlaybackProgressSample {
  return {
    nowMs: 0,
    currentTime: 0,
    bufferedEnd: 0,
    fetchedBytes: 0,
    readyState: 0,
    ...overrides,
  };
}

function feed(
  state: ReturnType<typeof createStallWatchdogState>,
  s: PlaybackProgressSample,
  overrides: Partial<{ signature: string; armed: boolean; mseAvailable: boolean }> = {},
) {
  return stallActionForSample(state, s, {
    signature: 'src/a',
    armed: true,
    mseAvailable: true,
    ...overrides,
  });
}

describe('the stall watchdog', () => {
  it('waits out the generous initial window before anything has progressed', () => {
    const state = createStallWatchdogState();
    expect(feed(state, sample({ nowMs: 0 }))).toBeNull();
    expect(feed(state, sample({ nowMs: STALL_INITIAL_WINDOW_MS - 1 }))).toBeNull();
    expect(feed(state, sample({ nowMs: STALL_INITIAL_WINDOW_MS }))).toBe('mse-fallback');
  });

  it('escalates from the MSE fallback to stream recovery on continued silence', () => {
    const state = createStallWatchdogState();
    // Progress happened (bytes landed), so the tight window applies.
    feed(state, sample({ nowMs: 0 }));
    feed(state, sample({ nowMs: 1000, fetchedBytes: 100, bufferedEnd: 4 }));
    expect(feed(state, sample({ nowMs: 1000 + STALL_PROGRESS_WINDOW_MS - 1, fetchedBytes: 100, bufferedEnd: 4 }))).toBeNull();
    expect(feed(state, sample({ nowMs: 1000 + STALL_PROGRESS_WINDOW_MS, fetchedBytes: 100, bufferedEnd: 4 }))).toBe('mse-fallback');
    // Another silent window: no longer the first escalation.
    expect(feed(state, sample({ nowMs: 1000 + STALL_PROGRESS_WINDOW_MS * 2, fetchedBytes: 100, bufferedEnd: 4 }))).toBe('recover');
  });

  it('treats fresh bytes and a growing buffer as progress', () => {
    const state = createStallWatchdogState();
    feed(state, sample({ nowMs: 0 }));
    feed(state, sample({ nowMs: 1000, fetchedBytes: 100, bufferedEnd: 4 }));
    // Bytes keep landing: the clock keeps resetting even though the
    // playhead has not moved.
    expect(feed(state, sample({ nowMs: 9000, fetchedBytes: 200, bufferedEnd: 4 }))).toBeNull();
    expect(feed(state, sample({ nowMs: 17000, fetchedBytes: 300, bufferedEnd: 9 }))).toBeNull();
    expect(feed(state, sample({ nowMs: 27000, fetchedBytes: 300, bufferedEnd: 9 }))).toBe('mse-fallback');
  });

  it('forgives earlier escalations once the playhead really advances', () => {
    const state = createStallWatchdogState();
    feed(state, sample({ nowMs: 0 }));
    feed(state, sample({ nowMs: 1000, fetchedBytes: 100, bufferedEnd: 4, currentTime: 4 }));
    expect(feed(state, sample({ nowMs: 11000, fetchedBytes: 100, bufferedEnd: 4, currentTime: 4 }))).toBe('mse-fallback');
    // Playback resumed: the next stall is a new first offence.
    expect(feed(state, sample({ nowMs: 12000, fetchedBytes: 100, bufferedEnd: 6, currentTime: 5 }))).toBeNull();
    expect(feed(state, sample({ nowMs: 22000, fetchedBytes: 100, bufferedEnd: 6, currentTime: 5 }))).toBe('mse-fallback');
  });

  it('recovers directly when there is no MSE session to fall back from', () => {
    const state = createStallWatchdogState();
    feed(state, sample({ nowMs: 0 }), { mseAvailable: false });
    feed(state, sample({ nowMs: 1000, bufferedEnd: 4, currentTime: 1 }), { mseAvailable: false });
    expect(
      feed(state, sample({ nowMs: 11000, bufferedEnd: 4, currentTime: 1 }), { mseAvailable: false }),
    ).toBe('recover');
  });

  it('stays quiet while disarmed and re-baselines the clock', () => {
    const state = createStallWatchdogState();
    feed(state, sample({ nowMs: 0 }));
    feed(state, sample({ nowMs: 1000, fetchedBytes: 100, bufferedEnd: 4 }));
    // Paused on a ready frame for a long stretch: no escalation, and the
    // resume gets a full window.
    expect(feed(state, sample({ nowMs: 60_000, fetchedBytes: 100, bufferedEnd: 4 }), { armed: false })).toBeNull();
    expect(feed(state, sample({ nowMs: 60_000 + STALL_PROGRESS_WINDOW_MS - 1, fetchedBytes: 100, bufferedEnd: 4 }))).toBeNull();
    expect(feed(state, sample({ nowMs: 60_000 + STALL_PROGRESS_WINDOW_MS, fetchedBytes: 100, bufferedEnd: 4 }))).toBe('mse-fallback');
  });

  it('starts a fresh ladder for a new source signature', () => {
    const state = createStallWatchdogState();
    feed(state, sample({ nowMs: 0 }));
    feed(state, sample({ nowMs: 1000, fetchedBytes: 100, bufferedEnd: 4 }));
    expect(feed(state, sample({ nowMs: 11000, fetchedBytes: 100, bufferedEnd: 4 }))).toBe('mse-fallback');
    // The fallback source is applied: fresh grace, fresh first escalation.
    expect(feed(state, sample({ nowMs: 11000, fetchedBytes: 0, bufferedEnd: 0 }), { signature: 'src/b', mseAvailable: false })).toBeNull();
    feed(state, sample({ nowMs: 12000, bufferedEnd: 4, currentTime: 4 }), { signature: 'src/b', mseAvailable: false });
    expect(feed(state, sample({ nowMs: 22000, bufferedEnd: 4, currentTime: 4 }), { signature: 'src/b', mseAvailable: false })).toBe('recover');
  });
});
