// The watch page must never sit on skeleton placeholders forever: when the
// metadata host throttles, the display deadline flips the page to its
// degraded layout while retries continue in the background — sequentially,
// with capped backoff, and never duplicated. These tests pin that loop
// with injected sleeps and millisecond deadlines instead of a real network.
import { describe, expect, it, vi } from 'vitest';
import {
  META_MAX_RETRY_MS,
  META_DISPLAY_TIMEOUT_MS,
  metaRetryDelay,
  runWatchMetaLoop,
} from '../src/watchMetaLogic';

const instantSleep = async () => undefined;
const realSleep = (ms: number) => new Promise<void>((resolve) => setTimeout(resolve, ms));

describe('metaRetryDelay', () => {
  it('doubles from the first delay and caps at the maximum', () => {
    expect(metaRetryDelay(0)).toBe(1_000);
    expect(metaRetryDelay(1)).toBe(2_000);
    expect(metaRetryDelay(2)).toBe(4_000);
    expect(metaRetryDelay(10)).toBe(META_MAX_RETRY_MS);
    expect(metaRetryDelay(-3)).toBe(1_000);
  });

  it('bounds the skeleton phase well below a transport retry storm', () => {
    expect(META_DISPLAY_TIMEOUT_MS).toBeLessThanOrEqual(10_000);
    expect(META_MAX_RETRY_MS).toBeLessThanOrEqual(20_000);
  });
});

describe('runWatchMetaLoop', () => {
  it('delivers a first-try success and balances attempt callbacks', async () => {
    const onSuccess = vi.fn();
    const onFailure = vi.fn();
    const starts: number[] = [];
    let inFlight = 0;
    await runWatchMetaLoop({
      task: async () => 'watch',
      isCancelled: () => false,
      onAttemptStart: () => { inFlight += 1; starts.push(inFlight); },
      onAttemptEnd: () => { inFlight -= 1; },
      onLoadingTooLong: vi.fn(),
      onSuccess,
      onFailure,
      sleep: instantSleep,
    });
    expect(onSuccess).toHaveBeenCalledWith('watch');
    expect(onFailure).not.toHaveBeenCalled();
    expect(starts).toEqual([1]);
    expect(inFlight).toBe(0);
  });

  it('retries failures with growing delays until one succeeds', async () => {
    const delays: number[] = [];
    const onFailure = vi.fn();
    const onSuccess = vi.fn();
    const task = vi.fn()
      .mockRejectedValueOnce(new Error('10060'))
      .mockRejectedValueOnce(new Error('10060 again'))
      .mockResolvedValueOnce('watch');
    await runWatchMetaLoop({
      task,
      isCancelled: () => false,
      onLoadingTooLong: vi.fn(),
      onSuccess,
      onFailure,
      firstRetryMs: 100,
      maxRetryMs: 1_000,
      sleep: async (ms) => { delays.push(ms); },
    });
    expect(task).toHaveBeenCalledTimes(3);
    expect(onFailure).toHaveBeenCalledTimes(2);
    expect(delays).toEqual([100, 200]);
    expect(onSuccess).toHaveBeenCalledWith('watch');
  });

  it('reports a too-long attempt at the deadline but still delivers its success', async () => {
    const onLoadingTooLong = vi.fn();
    const onSuccess = vi.fn();
    await runWatchMetaLoop({
      task: async () => { await realSleep(30); return 'slow-watch'; },
      isCancelled: () => false,
      onLoadingTooLong,
      onSuccess,
      onFailure: vi.fn(),
      displayTimeoutMs: 5,
      sleep: instantSleep,
    });
    expect(onLoadingTooLong).toHaveBeenCalledTimes(1);
    expect(onSuccess).toHaveBeenCalledWith('slow-watch');
  });

  it('never starts a second attempt while one is still pending', async () => {
    let resolveTask: (value: string) => void = () => undefined;
    const task = vi.fn(() => new Promise<string>((resolve) => { resolveTask = resolve; }));
    const onLoadingTooLong = vi.fn();
    const onSuccess = vi.fn();
    let inFlight = 0;
    const loop = runWatchMetaLoop({
      task,
      isCancelled: () => false,
      onAttemptStart: () => { inFlight += 1; },
      onAttemptEnd: () => { inFlight -= 1; },
      onLoadingTooLong,
      onSuccess,
      onFailure: vi.fn(),
      displayTimeoutMs: 5,
      sleep: instantSleep,
    });
    await realSleep(30);
    // Past the display deadline, still exactly one attempt running.
    expect(task).toHaveBeenCalledTimes(1);
    expect(onLoadingTooLong).toHaveBeenCalledTimes(1);
    expect(inFlight).toBe(1);
    resolveTask('watch');
    await loop;
    expect(onSuccess).toHaveBeenCalledWith('watch');
    expect(inFlight).toBe(0);
  });

  it('stops retrying as soon as the caller cancels', async () => {
    let cancelled = false;
    let failures = 0;
    const task = vi.fn(async () => { throw new Error('down'); });
    await runWatchMetaLoop({
      task,
      isCancelled: () => cancelled,
      onLoadingTooLong: vi.fn(),
      onSuccess: vi.fn(),
      onFailure: () => { failures += 1; if (failures === 2) cancelled = true; },
      sleep: instantSleep,
    });
    expect(task).toHaveBeenCalledTimes(2);
    expect(failures).toBe(2);
  });

  it('does not retry after cancellation during the backoff sleep', async () => {
    let cancelled = false;
    const task = vi.fn(async () => { throw new Error('down'); });
    await runWatchMetaLoop({
      task,
      isCancelled: () => cancelled,
      onLoadingTooLong: vi.fn(),
      onSuccess: vi.fn(),
      onFailure: () => { cancelled = true; },
      sleep: instantSleep,
    });
    expect(task).toHaveBeenCalledTimes(1);
  });
});
