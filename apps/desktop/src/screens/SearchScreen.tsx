// Search results with the YouTube filter menu (type / sort / upload date /
// duration). The filter integers match the Android app's protobuf params.
import React, { useCallback, useEffect, useRef, useState } from 'react';
import type { SearchEntry, SearchResults, VideoItem } from '../types';
import { navigate, useRoute } from '../router';
import { VideoCard, openVideo } from '../components/VideoCard';
import { warmHovered, warmPage } from '../player/warmStreams';
import { Avatar, Menu, MenuHead, Thumb } from '../components/ui';
import { ListSkeleton } from '../components/Skeletons';
import { SettingsIcon } from '../components/icons';
import { useApp } from '../store';
import { formatDuration } from '../types';
import { withSearchRetry } from '../searchLogic';

interface Filters { type?: number | null; sort?: number | null; uploadDate?: number | null; duration?: number | null }

const TYPE_OPTS: [number | null, string][] = [[null, 'All'], [1, 'Videos'], [2, 'Channels'], [3, 'Playlists']];
const SORT_OPTS: [number | null, string][] = [[null, 'Relevance'], [1, 'Rating'], [2, 'Upload date'], [3, 'View count']];
const DATE_OPTS: [number | null, string][] = [[null, 'Any'], [1, 'Last hour'], [2, 'Today'], [3, 'This week'], [4, 'This month'], [5, 'This year']];
const DUR_OPTS: [number | null, string][] = [[null, 'Any'], [1, 'Under 4 min'], [3, '4–20 min'], [2, 'Over 20 min']];

export function SearchScreen() {
  const route = useRoute();
  const query = route.query;
  const { op } = useApp();
  const [results, setResults] = useState<SearchResults | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [filters, setFilters] = useState<Filters>({});
  const [filterAnchor, setFilterAnchor] = useState<DOMRect | null>(null);
  const [loadingMore, setLoadingMore] = useState(false);
  const [moreError, setMoreError] = useState<string | null>(null);
  const [attempt, setAttempt] = useState(0);
  const sentinel = useRef<HTMLDivElement>(null);
  const moreBusy = useRef(false);
  const activeFilters = Object.values(filters).filter((v) => v != null).length;

  useEffect(() => {
    if (!query) {
      setResults(null);
      setError(null);
      setLoading(false);
      return;
    }
    let cancelled = false;
    setLoading(true);
    setError(null);
    setMoreError(null);
    // A failed query must never leave the previous query's rows on screen:
    // that is what made a flaky request look like "search returned nothing"
    // or, worse, the wrong results.
    setResults(null);
    op('noteSearch', query).catch(() => undefined);
    withSearchRetry(() => window.indio.search(query, filters as any))
      .then((r) => {
        if (cancelled) return;
        setResults(r);
        // Warm the first results while the viewer reads them: a click then
        // starts from a resolved ladder instead of a fresh extraction.
        warmPage(r.entries.flatMap((e) => (e.kind === 'video' ? [e.video] : [])), 6);
      })
      .catch((e) => { if (!cancelled) setError(String(e?.message || e)); })
      .finally(() => { if (!cancelled) setLoading(false); });
    return () => { cancelled = true; };
  }, [query, filters, attempt]);

  const fetchMore = useCallback(() => {
    const token = results?.continuation;
    if (!token || moreBusy.current) return;
    moreBusy.current = true;
    setMoreError(null);
    setLoadingMore(true);
    withSearchRetry(() => window.indio.searchCont(token))
      .then((r) => {
        // The appended page is tomorrow's clicking: warm its first videos
        // while the viewer is still reading the first page.
        warmPage(r.entries.flatMap((e) => (e.kind === 'video' ? [e.video] : [])), 6);
        setResults((cur) => cur && ({
          entries: [...cur.entries, ...r.entries],
          continuation: r.continuation === cur.continuation ? null : r.continuation,
          restricted: cur.restricted,
        }));
      })
      .catch((e) => setMoreError(String(e?.message || e)))
      .finally(() => {
        moreBusy.current = false;
        setLoadingMore(false);
      });
  }, [results?.continuation]);

  useEffect(() => {
    const el = sentinel.current;
    if (!el || !results?.continuation || loading || moreError) return;
    const io = new IntersectionObserver((entries) => {
      if (entries[0].isIntersecting) fetchMore();
    }, { rootMargin: '500px' });
    io.observe(el);
    return () => io.disconnect();
  }, [results?.continuation, loading, moreError, fetchMore]);

  const apply = (patch: Filters) => {
    setFilters((f) => ({ ...f, ...patch }));
    setFilterAnchor(null);
  };

  if (!query) {
    return <div className="state"><div>Search YouTube — try a channel, a song, or a topic.</div></div>;
  }
  if (loading) return <ListSkeleton count={6} />;
  if (error && !results) {
    return (
      <div className="state">
        <div>Search failed: {error}</div>
        <div>Check your connection, then try again.</div>
        <button onClick={() => setAttempt((n) => n + 1)}>Retry</button>
      </div>
    );
  }

  const entries = results?.entries || [];
  return (
    <div>
      <div style={{ display: 'flex', alignItems: 'center', gap: 10, marginBottom: 10 }}>
        <h2 style={{ margin: 0, fontSize: 17 }}>Results for “{query}”</h2>
        <button className="btn ghost" style={{ marginLeft: 'auto' }} onClick={(e) => setFilterAnchor(e.currentTarget.getBoundingClientRect())}>
          <SettingsIcon size={16} /> Filters{activeFilters ? ` (${activeFilters})` : ''}
        </button>
      </div>
      {filterAnchor && (
        <Menu anchor={filterAnchor} onClose={() => setFilterAnchor(null)} width={250}>
          <MenuHead>Type</MenuHead>
          {TYPE_OPTS.map(([v, label]) => (
            <button key={label} onClick={() => apply({ type: v })} className={filters.type === v ? 'q-item sel' : ''}>
              {filters.type === v ? '✓ ' : ''}{label}
            </button>
          ))}
          <MenuHead>Sort by</MenuHead>
          {SORT_OPTS.map(([v, label]) => (
            <button key={label} onClick={() => apply({ sort: v })}>{filters.sort === v ? '✓ ' : ''}{label}</button>
          ))}
          <MenuHead>Upload date</MenuHead>
          {DATE_OPTS.map(([v, label]) => (
            <button key={label} onClick={() => apply({ uploadDate: v })}>{filters.uploadDate === v ? '✓ ' : ''}{label}</button>
          ))}
          <MenuHead>Duration</MenuHead>
          {DUR_OPTS.map(([v, label]) => (
            <button key={label} onClick={() => apply({ duration: v })}>{filters.duration === v ? '✓ ' : ''}{label}</button>
          ))}
        </Menu>
      )}
      {!entries.length ? (
        <div className="state">
          <div>{results?.restricted ? 'YouTube age-gated this search anonymously.' : 'No results.'}</div>
        </div>
      ) : (
        entries.map((entry, i) => <ResultRow key={i} entry={entry} />)
      )}
      <div ref={sentinel} style={{ height: 4 }} />
      {loadingMore && <ListSkeleton count={2} />}
      {moreError && !loadingMore && (
        <div className="state" style={{ paddingTop: 12 }}>
          <div>{moreError}</div>
          <button onClick={fetchMore}>Try again</button>
        </div>
      )}
    </div>
  );
}

// A search video row. It carries the same two warm signals a feed card
// does — resting in view for a moment, and a hover — because a search
// result is clicked exactly like a card, and an unwarmed click pays the
// full extraction wait. (This used to be an inline branch of ResultRow
// with no warming at all; the row was the slowest door into a video.)
function SearchVideoRow({ v }: { v: VideoItem }) {
  const rowRef = useRef<HTMLDivElement>(null);
  const hoverTimer = useRef(0);
  useEffect(() => () => window.clearTimeout(hoverTimer.current), []);
  useEffect(() => {
    const el = rowRef.current;
    if (!el || v.isLive || v.membersOnly) return;
    let timer = 0;
    const io = new IntersectionObserver((entries) => {
      for (const entry of entries) {
        if (entry.isIntersecting) {
          window.clearTimeout(timer);
          timer = window.setTimeout(() => {
            io.disconnect();
            warmPage([v], 1);
          }, 700);
        } else {
          window.clearTimeout(timer);
        }
      }
    }, { threshold: 0.4, rootMargin: '100px' });
    io.observe(el);
    return () => { io.disconnect(); window.clearTimeout(timer); };
  }, [v]);
  const startHoverWarm = () => {
    if (v.isLive || v.membersOnly) return;
    window.clearTimeout(hoverTimer.current);
    hoverTimer.current = window.setTimeout(() => warmHovered(v.videoId), 150);
  };
  return (
      <div ref={rowRef} className="list-row" style={{ padding: '10px 6px' }} onClick={() => openVideo(v)}
        onMouseEnter={startHoverWarm}
        onMouseLeave={() => window.clearTimeout(hoverTimer.current)}>
        <div className="thumb" style={{ width: 220, minWidth: 220 }}>
          <Thumb src={v.thumbnail} alt={v.title} live={v.isLive} duration={v.isLive ? undefined : formatDuration(v.durationSec)} members={v.membersOnly} />
        </div>
        <div className="grow">
          <div className="t" style={{ whiteSpace: 'normal', fontSize: 15, fontWeight: 600 }}>{v.title}</div>
          <div className="s">{[v.viewsText, v.publishedText].filter(Boolean).join(' • ')}</div>
          <div className="s" style={{ display: 'flex', alignItems: 'center', marginTop: 6 }}>
            <span
              className="channel-link"
              role="link"
              tabIndex={0}
              title={v.channelName ? `Open ${v.channelName}` : undefined}
              onClick={(e) => { e.stopPropagation(); if (v.channelId) navigate(`/channel/${v.channelId}`); }}
              onKeyDown={(e) => {
                if (e.key !== 'Enter' && e.key !== ' ') return;
                e.stopPropagation();
                e.preventDefault();
                if (v.channelId) navigate(`/channel/${v.channelId}`);
              }}
            >
              <Avatar name={v.channelName} src={v.channelAvatar} size={24} /> {v.channelName}
            </span>
          </div>
          <div className="s" style={{ marginTop: 6 }}>{(v as any).descriptionSnippet || ''}</div>
        </div>
      </div>
  );
}

function ResultRow({ entry }: { entry: SearchEntry }) {
  if (entry.kind === 'video') {
    return <SearchVideoRow v={entry.video} />;
  }
  if (entry.kind === 'channel') {
    const c = entry.channel;
    return (
      <div className="list-row" onClick={() => navigate(`/channel/${c.channelId}`)}>
        <Avatar name={c.name} src={c.avatar} size={88} />
        <div className="grow">
          <div className="t" style={{ fontSize: 15 }}>{c.name}</div>
          <div className="s">{[c.subscribersText, c.videoCountText].filter(Boolean).join(' • ')}</div>
          {c.description && <div className="s" style={{ whiteSpace: 'normal', marginTop: 4 }}>{c.description}</div>}
        </div>
      </div>
    );
  }
  const p = entry.playlist;
  return (
    <div className="list-row" onClick={() => navigate(`/playlist/yt/${p.playlistId}`)}>
      <div className="thumb" style={{ width: 220, minWidth: 220 }}>
        <Thumb src={p.thumbnail} alt={p.title} />
      </div>
      <div className="grow">
        <div className="t" style={{ fontSize: 15, whiteSpace: 'normal' }}>{p.title}</div>
        <div className="s">{p.videoCountText || ''} • by {p.channelName || 'YouTube'}</div>
      </div>
    </div>
  );
}
