// Which videos a page hands to the shell for background stream resolution.
// The queue and its pacing live in Rust; what belongs here is the policy about
// the list itself: the top of the page, and nothing that cannot play here.
import { beforeEach, describe, expect, it } from 'vitest';
import { rememberPrefetched, warmCount, warmHovered, warmPage } from '../src/player/warmStreams';

function setWindow(indio: unknown) {
  (globalThis as unknown as { window: unknown }).window = indio === undefined
    ? {}
    : { indio };
}

describe('warming the videos a page shows', () => {
  let seen: string[][] = [];
  let qualitiesSeen: string[] = [];
  beforeEach(() => {
    seen = [];
    qualitiesSeen = [];
    setWindow({
      streams: {
        warm: (ids: string[]) => { seen.push(ids); return ids.length; },
        qualities: (id: string) => { qualitiesSeen.push(id); return Promise.resolve(undefined); },
      },
    });
  });

  it('asks for the top of the page in order', () => {
    const count = warmPage([{ videoId: 'a' }, { videoId: 'b' }, { videoId: 'c' }], 2);
    expect(count).toBe(2);
    expect(seen).toEqual([['a', 'b']]);
  });

  it('warms the first screenful by default', () => {
    // A fresh page's first rows are what gets clicked while the viewer is
    // still reading titles. Six queued warm-ups (the shell resolves at most
    // two at a time and yields to clicks) makes the likely click a cache
    // hit instead of a several-second extraction.
    const count = warmPage([{ videoId: 'a' }, { videoId: 'b' }, { videoId: 'c' }, { videoId: 'd' }]);
    expect(count).toBe(4);
    expect(seen).toEqual([['a', 'b', 'c', 'd']]);
  });

  it('skips what the player cannot open', () => {
    const count = warmPage([
      { videoId: 'live', isLive: true },
      { videoId: 'members', membersOnly: true },
      { videoId: 'no-id', isLive: false },
      { videoId: 'a' },
    ]);
    expect(count).toBe(2);
    expect(seen).toEqual([['no-id', 'a']]);
  });

  it('says nothing when there is nothing to say', () => {
    expect(warmPage([])).toBe(0);
    expect(warmPage([{ videoId: 'live', isLive: true }])).toBe(0);
    expect(seen).toEqual([]);
  });

  it('is quiet without the Tauri bridge', () => {
    setWindow(undefined);
    expect(warmPage([{ videoId: 'a' }])).toBe(0);
    setWindow({});
    expect(warmPage([{ videoId: 'a' }])).toBe(0);
  });

  it('keeps hover-warming alive past the budget instead of switching off', () => {
    const seen = new Set<string>();
    expect(rememberPrefetched(seen, 'a', 2)).toBe(true);
    expect(rememberPrefetched(seen, 'a', 2)).toBe(false); // already warmed
    expect(rememberPrefetched(seen, 'b', 2)).toBe(true);
    // A third distinct hover must still warm: the oldest entry gives way
    // instead of the whole feature going quiet for the session.
    expect(rememberPrefetched(seen, 'c', 2)).toBe(true);
    expect([...seen]).toEqual(['b', 'c']);
    // Re-hovering the evicted 'a' warms again and evicts the now-oldest 'b'.
    expect(rememberPrefetched(seen, 'a', 2)).toBe(true);
    expect([...seen]).toEqual(['c', 'a']);
    // A hit refreshes recency, so 'c' survives the next eviction round.
    expect(rememberPrefetched(seen, 'c', 2)).toBe(false);
    expect(rememberPrefetched(seen, 'd', 2)).toBe(true);
    expect([...seen]).toEqual(['c', 'd']);
    expect(rememberPrefetched(seen, 'e', 0)).toBe(false);
  });

  it('warms a hovered video once, through the qualities path', () => {
    warmHovered('hv-first');
    expect(qualitiesSeen).toEqual(['hv-first']);
    // A second hover on the same row is already budgeted: no second call.
    warmHovered('hv-first');
    expect(qualitiesSeen).toEqual(['hv-first']);
    warmHovered('hv-second');
    expect(qualitiesSeen).toEqual(['hv-first', 'hv-second']);
  });

  it('hover-warming is quiet without the bridge or an id', () => {
    setWindow(undefined);
    expect(() => warmHovered('hv-nobridge')).not.toThrow();
    warmHovered('');
    expect(qualitiesSeen).toEqual([]);
  });

  it('queues nothing speculative on a lite machine', () => {
    expect(warmCount(2, true)).toBe(0);
    expect(warmCount(2, false)).toBe(2);
    expect(warmCount(0, false)).toBe(0);
  });
});
