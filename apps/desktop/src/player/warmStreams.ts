// Telling the shell what is on screen, so it can have those streams ready.
//
// Starting a video costs one `yt-dlp` run (measured ~5 s, with occasional
// 15-25 s stalls), which is what "it takes ages after I click" is. Hovering a
// card already warms that one video; this hands the whole visible page to the
// shell, which queues the work, resolves up to two at a time and gets out of
// the way of anything the viewer is actually waiting for — in-flight warm-ups
// are cancelled the moment a click queues behind them. The policy lives in
// `src-tauri/src/commands.rs::warm_streams` because the shell is the only place
// that can see how busy it is.

/**
 * Warm the first `count` videos of a freshly painted page. Live and
 * members-only videos are skipped: they cannot play here, so resolving their
 * streams would only cost time. Best effort — without the Tauri bridge there
 * is nothing to warm and nothing to say about it.
 */
import { perfLite } from '../perf';

/**
 * How many speculative extractions a page may queue. Zero on a lite machine:
 * each one is a yt-dlp process holding a resolved ladder, and on a 2 GiB
 * tablet it competes directly with the video the viewer is waiting for.
 */
export function warmCount(requested: number, lite: boolean): number {
  if (lite) return 0;
  return Math.max(0, requested);
}

/**
 * Remember that a hover-warm was spent on `videoId`, keeping the set an
 * LRU of the most recent `max` attempts. Returns true when the caller
 * should actually warm (the video was not already in the budget).
 *
 * The budget this replaces was a plain cap: once four different cards had
 * been hovered in a session, `size >= 4` stayed true forever and hover
 * warming silently stopped working for the rest of the run — including
 * for the videos the viewer eventually clicked.
 */
export function rememberPrefetched(seen: Set<string>, videoId: string, max: number): boolean {
  if (max <= 0) return false;
  if (seen.has(videoId)) {
    // Refresh recency so a re-hovered favourite is not evicted first.
    seen.delete(videoId);
    seen.add(videoId);
    return false;
  }
  seen.add(videoId);
  while (seen.size > max) {
    const oldest = seen.values().next().value;
    if (oldest === undefined) break;
    seen.delete(oldest);
  }
  return true;
}

export function warmPage(
  videos: { videoId: string; isLive?: boolean; membersOnly?: boolean }[],
  count = 6,
): number {
  const budget = warmCount(count, perfLite());
  if (budget <= 0) return 0;
  const ids = videos
    .filter((video) => video && video.videoId && !video.isLive && !video.membersOnly)
    .slice(0, budget)
    .map((video) => video.videoId);
  if (!ids.length) return 0;
  const indio = typeof window === 'undefined'
    ? undefined
    : (window as unknown as { indio?: { streams?: { warm?(ids: string[]): number } } }).indio;
  return indio?.streams?.warm?.(ids) ?? 0;
}

const hoverSeen = new Set<string>();

/**
 * Warm one video because the pointer rested on it (the hover signal feed
 * cards have always used, now shared with rows that are not feed cards —
 * search results). Goes through `qualities` rather than the warm queue so
 * the ladder resolves at foreground priority: a hover is a click that has
 * not happened yet. Budgeted by the same LRU rule as the cards.
 */
export function warmHovered(videoId: string): void {
  if (!videoId || perfLite()) return;
  if (!rememberPrefetched(hoverSeen, videoId, 32)) return;
  const indio = typeof window === 'undefined'
    ? undefined
    : (window as unknown as { indio?: { streams?: { qualities?(id: string): Promise<unknown> } } }).indio;
  indio?.streams?.qualities?.(videoId).catch(() => undefined);
}
