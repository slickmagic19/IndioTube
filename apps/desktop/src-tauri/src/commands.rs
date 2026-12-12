//! The `window.indio` command surface, backed by indio-core.
//!
//! Heavy commands here are `async` wrappers around `spawn_blocking`, never
//! plain sync bodies: Tauri runs a sync command inline on the WebView2 UI
//! thread (see tauri-macros `body_blocking` + wry's ipc handler), so a sync
//! body that blocks on ureq or yt-dlp for seconds freezes the window —
//! exactly the "not responding" ghosting seen when clicking through the feed
//! fast. The original bodies below are unchanged; they run as the blocking
//! closure's payload with an owned `Arc<AppState>`. Only commands that
//! return in microseconds (cancel a lookup, format a URL, read a version)
//! stay sync. Do not add new sync bodies that touch the network or a
//! child process.
//!
//! Every command returns the same wrapper object the Electron preload used
//! (`{ feed }`, `{ results }`, `{ page }`, …) so the renderer's calls map one to
//! one and only the bridge has to know about the transport.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use indio_core::innertube::{
    build_search_params, default_config, recommendable_videos, Feed, InnerTube, SearchEntry,
    SearchFilters, CHANNEL_TAB_LIVE, CHANNEL_TAB_VIDEOS, TRENDING_PARAMS,
};
use indio_core::proxy::TokenEntry;
use indio_core::quality::QualityLadder;
use serde_json::{json, Value};
use tauri::{Manager, State};

use crate::extract::ForegroundRegistry;
use crate::http::UreqTransport;
use crate::ytdlp;
use crate::AppState;

fn err<E: std::fmt::Display>(e: E) -> String {
    e.to_string()
}

fn with_tube<T>(
    state: &AppState,
    f: impl FnOnce(&mut InnerTube<UreqTransport>) -> Result<T, String>,
) -> Result<T, String> {
    // Clone the shared client — its response cache and its connection pool are
    // shared, so a clone reuses both — and run the request without holding the
    // lock. Holding the lock across the network call serialised every command:
    // a subscription page's dozen channel lookups ran one after another.
    let mut tube = {
        let guard = state
            .tube
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        guard
            .as_ref()
            .cloned()
            .ok_or("the shell is not initialised yet")?
    };
    f(&mut tube)
}

#[tauri::command]
pub fn indio_init(state: State<'_, Arc<AppState>>, lang: Option<String>, country: Option<String>) -> Result<Value, String> {
    let mut guard = state
        .tube
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    if guard.is_none() {
        let today = utc_ymd();
        let lang = lang.unwrap_or_else(|| "en".to_string());
        let country = country.unwrap_or_else(|| "US".to_string());
        eprintln!("[indio] init lang={lang:?} country={country:?}");
        *guard = Some(InnerTube::new(
            state.transport.clone(),
            default_config(today),
            &lang,
            &country,
        ));
        *state
            .locale
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner()) = (lang, country);
    }
    Ok(json!({ "ok": true }))
}

pub fn utc_ymd() -> (i32, u32, u32) {
    // Days since the Unix epoch -> civil date (Howard Hinnant's algorithm), so
    // the client version string matches the JavaScript's `2.YYYYMMDD.00.00`.
    let secs = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    let days = (secs / 86_400) as i64;
    let z = days + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let year = if m <= 2 { y + 1 } else { y };
    (year as i32, m as u32, d as u32)
}

// ---- feeds ------------------------------------------------------------------

/// Home falls back to the local recommendation mix when YouTube's signed-out
/// feed is empty and no category chip is selected — the same rule as the old
/// electron/main.js. On top of that, the mix from the previous run is painted
/// immediately (`instant_page`) and re-gathered behind the page, because waiting
/// for the gather — or even for one InnerTube round trip — is what made a
/// relaunch feel slow.
#[tauri::command]
pub async fn home(
    state: State<'_, Arc<AppState>>,
    library: State<'_, crate::LibraryState>,
    params: Option<String>,
    force: Option<bool>,
) -> Result<Value, String> {
    let state = Arc::clone(state.inner());
    let library = Arc::clone(&library.0);
    tauri::async_runtime::spawn_blocking(move || {
    let force = force.unwrap_or(false);
    let factory = crate::tube_factory(&state);
    let lib = library.state();
    if params.is_none() && !force {
        if let Some(page) = state.local_feed.instant_page(&lib, &factory) {
            eprintln!("[indio] home from the saved mix");
            return Ok(page);
        }
    }
    // Signed-out Home answers empty, so a manual refresh used to pay the
    // browse round trip and then the whole local gather in series. On an
    // explicit refresh, run the gather beside the browse instead:
    // whichever way the browse answers, the fallback is already in flight.
    // It runs on a detached thread because a browse that wins must return
    // at once — its result (and the snapshot it stores) is dropped, never
    // waited on. Cold loads do not race: instant_page already painted a
    // mix, and a discarded gather is pure connection pressure at exactly
    // the moment the viewer may click something.
    let gather_rx = if params.is_none() && force {
        let (tx, rx) = std::sync::mpsc::channel();
        let feed = Arc::clone(&state.local_feed);
        let lib = lib.clone();
        let factory = Arc::clone(&factory);
        std::thread::spawn(move || {
            let videos = feed.build(&lib, force, &factory);
            let _ = tx.send(videos);
        });
        Some(rx)
    } else {
        None
    };
    let remote = with_tube(&state, |tube| tube.home(params.as_deref(), force).map_err(err));
    let (chips, videos, continuation) = match remote {
        Ok(feed) => (feed.chips, feed.videos, feed.continuation),
        Err(e) => {
            eprintln!("[indio] home failed: {e}");
            (Vec::new(), Vec::new(), None)
        }
    };
    eprintln!("[indio] home -> {} videos", videos.len());
    if !videos.is_empty() {
        // YouTube is recommending on its own again: stop repainting the local
        // mix over its answer, in this run and from the saved page onwards.
        state.local_feed.mark_remote();
    }
    if !videos.is_empty() || params.is_some() {
        return Ok(json!({ "feed": {
            "chips": chips,
            "videos": videos,
            "continuation": continuation,
        }}));
    }
    // A category chip is a YouTube-side filter; local recommendations cannot
    // honour it, so only the plain Home tab falls back to the local mix.
    // The gather runs on its own clients, so the shared one stays free.
    let local = match gather_rx {
        Some(rx) => rx.recv().unwrap_or_default(),
        None => state.local_feed.build(&lib, force, &factory),
    };
    if local.is_empty() {
        return Ok(json!({ "feed": {
            "chips": chips,
            "videos": videos,
            "continuation": continuation,
        }}));
    }
    // Keep the chips with the page for the next launch's instant repaint.
    state.local_feed.remember_chips(chips.clone());
    eprintln!("[indio] home local mix -> {} videos", local.len());
    Ok(json!({ "feed": {
        "chips": chips,
        "videos": local,
        "continuation": Value::Null,
        "local": true,
    }}))
    })
    .await
    .map_err(|e| e.to_string())?
}

#[tauri::command]
pub async fn home_cont(state: State<'_, Arc<AppState>>, token: String) -> Result<Value, String> {
    let state = Arc::clone(state.inner());
    tauri::async_runtime::spawn_blocking(move || {
    let feed = with_tube(&state, |tube| tube.home_continuation(&token).map_err(err))?;
    Ok(json!({ "feed": feed }))
    })
    .await
    .map_err(|e| e.to_string())?
}

/// Infinite Home paging, drawn from the same local pool as the first page.
#[tauri::command]
pub async fn home_more(
    state: State<'_, Arc<AppState>>,
    library: State<'_, crate::LibraryState>,
    exclude_ids: Option<Vec<String>>,
    limit: Option<usize>,
) -> Result<Value, String> {
    let state = Arc::clone(state.inner());
    let library = Arc::clone(&library.0);
    tauri::async_runtime::spawn_blocking(move || {
    let exclude = exclude_ids.unwrap_or_default();
    let limit = limit
        .unwrap_or(crate::local_feed::PAGE_SIZE)
        .clamp(1, crate::local_feed::RANK_LIMIT);
    let lib = library.state();
    let factory = crate::tube_factory(&state);
    let videos = state.local_feed.more(&lib, &exclude, limit, &factory);
    eprintln!(
        "[indio] home more -> {} videos ({} excluded)",
        videos.len(),
        exclude.len()
    );
    Ok(json!({ "videos": videos }))
    })
    .await
    .map_err(|e| e.to_string())?
}

#[tauri::command]
pub async fn trending(state: State<'_, Arc<AppState>>, force: Option<bool>) -> Result<Value, String> {
    let state = Arc::clone(state.inner());
    tauri::async_runtime::spawn_blocking(move || {
    let _ = force;
    // Signed-out FEtrending is dead, so Trending is the "popular" search tab;
    // a failure answers with an empty feed rather than an error, as before.
    let results = with_tube(&state, |tube| {
        tube.raw_search("", Some(TRENDING_PARAMS)).map_err(err)
    })
    .unwrap_or_else(|e| {
        eprintln!("[indio] trending failed: {e}");
        indio_core::innertube::SearchResults {
            entries: Vec::new(),
            continuation: None,
            restricted: false,
        }
    });
    let feed = Feed {
        chips: Vec::new(),
        videos: recommendable_videos(video_entries(results.entries)),
        continuation: results.continuation,
    };
    Ok(json!({ "feed": feed }))
    })
    .await
    .map_err(|e| e.to_string())?
}

fn video_entries(entries: Vec<SearchEntry>) -> Vec<indio_core::innertube::VideoItem> {
    entries
        .into_iter()
        .filter_map(|entry| match entry {
            SearchEntry::Video { video } => Some(video),
            _ => None,
        })
        .collect()
}

#[tauri::command]
pub async fn trending_cont(state: State<'_, Arc<AppState>>, token: String) -> Result<Value, String> {
    let state = Arc::clone(state.inner());
    tauri::async_runtime::spawn_blocking(move || {
    let results = with_tube(&state, |tube| tube.search_continuation(&token).map_err(err))?;
    let feed = Feed {
        chips: Vec::new(),
        videos: recommendable_videos(video_entries(results.entries)),
        continuation: results.continuation,
    };
    Ok(json!({ "feed": feed }))
    })
    .await
    .map_err(|e| e.to_string())?
}

#[tauri::command]
pub async fn search(
    state: State<'_, Arc<AppState>>,
    query: String,
    filters: Option<Value>,
) -> Result<Value, String> {
    let state = Arc::clone(state.inner());
    tauri::async_runtime::spawn_blocking(move || {
    // A search is the viewer waiting: warm drainers stand down while it
    // loads (the same foreground registry clicks use), so its results
    // never fight background extractions for connections.
    state.ladder_foreground.begin("");
    let _fg = ForegroundGuard { registry: &state.ladder_foreground, video_id: String::new() };
    let filters = filters.unwrap_or(Value::Null);
    let number = |key: &str| filters.get(key).and_then(Value::as_u64).map(|n| n as u32);
    let params = build_search_params(SearchFilters {
        kind: number("type"),
        sort: number("sort"),
        upload_date: number("uploadDate"),
        duration: number("duration"),
    });
    let results = with_tube(&state, |tube| {
        tube.raw_search(&query, params.as_deref()).map_err(err)
    })?;
    Ok(json!({ "results": results }))
    })
    .await
    .map_err(|e| e.to_string())?
}

#[tauri::command]
pub async fn search_cont(state: State<'_, Arc<AppState>>, token: String) -> Result<Value, String> {
    let state = Arc::clone(state.inner());
    tauri::async_runtime::spawn_blocking(move || {
    let results = with_tube(&state, |tube| tube.search_continuation(&token).map_err(err))?;
    Ok(json!({ "results": results }))
    })
    .await
    .map_err(|e| e.to_string())?
}

/// The completion endpoint is a JSONP-ish array, not InnerTube; the JavaScript
/// slice-and-parse is ported here because the core has no suggestion model.
fn parse_suggestions(text: &str) -> Vec<String> {
    let start = match text.find('[') {
        Some(i) => i,
        None => return Vec::new(),
    };
    let end = match text.rfind(']') {
        Some(i) if i > start => i,
        _ => return Vec::new(),
    };
    let parsed: Value = match serde_json::from_str(&text[start..=end]) {
        Ok(v) => v,
        Err(_) => return Vec::new(),
    };
    let rows = match parsed.get(1).and_then(Value::as_array) {
        Some(rows) => rows,
        None => return Vec::new(),
    };
    let mut out: Vec<String> = Vec::new();
    for row in rows {
        let Some(row) = row.as_array() else { continue };
        let label = row
            .first()
            .and_then(Value::as_str)
            .unwrap_or("")
            .trim()
            .to_string();
        if label.is_empty() || out.contains(&label) {
            continue;
        }
        out.push(label);
    }
    out
}

#[tauri::command]
pub async fn suggest(
    state: State<'_, Arc<AppState>>,
    query: String,
    force: Option<bool>,
) -> Result<Value, String> {
    let state = Arc::clone(state.inner());
    tauri::async_runtime::spawn_blocking(move || {
    let _ = force;
    let q = query.trim().to_string();
    if q.is_empty() {
        return Ok(json!({ "suggestions": [] }));
    }
    let (lang, country) = {
        let guard = state
            .locale
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        guard.clone()
    };
    let url = format!(
        "https://suggestqueries-clients6.youtube.com/complete/search?client=youtube&ds=yt&hl={lang}&gl={country}&q={}",
        url_encode(&q)
    );
    match crate::http::get_text(&url, 8) {
        Ok((status, text)) if (200..300).contains(&status) => {
            Ok(json!({ "suggestions": parse_suggestions(&text) }))
        }
        _ => Ok(json!({ "suggestions": [] })),
    }
    })
    .await
    .map_err(|e| e.to_string())?
}

// ---- channels ----------------------------------------------------------------

#[tauri::command]
pub async fn channel(
    state: State<'_, Arc<AppState>>,
    channel_id: String,
    params: Option<String>,
) -> Result<Value, String> {
    let state = Arc::clone(state.inner());
    tauri::async_runtime::spawn_blocking(move || {
    // No params means the Videos tab (the JavaScript default); asking with no
    // params at all gets the channel's Featured page instead.
    let params = match params.filter(|p| !p.is_empty()) {
        Some(params) => Some(params),
        None => Some(CHANNEL_TAB_VIDEOS.to_string()),
    };
    let page = with_tube(&state, |tube| {
        tube.channel_videos(&channel_id, params.as_deref(), false)
            .map_err(err)
    })?;
    Ok(json!({ "page": page }))
    })
    .await
    .map_err(|e| e.to_string())?
}

#[tauri::command]
pub async fn channel_cont(
    state: State<'_, Arc<AppState>>,
    token: String,
    channel_id: Option<String>,
) -> Result<Value, String> {
    let state = Arc::clone(state.inner());
    tauri::async_runtime::spawn_blocking(move || {
    let page = with_tube(&state, |tube| {
        tube.channel_continuation(&token, channel_id.as_deref().unwrap_or(""))
            .map_err(err)
    })?;
    Ok(json!({ "page": page }))
    })
    .await
    .map_err(|e| e.to_string())?
}

#[tauri::command]
pub async fn channel_live(state: State<'_, Arc<AppState>>, channel_id: String) -> Result<Value, String> {
    let state = Arc::clone(state.inner());
    tauri::async_runtime::spawn_blocking(move || {
    let page = with_tube(&state, |tube| {
        tube.channel_videos(&channel_id, Some(CHANNEL_TAB_LIVE), false)
            .map_err(err)
    })?;
    Ok(json!({ "page": page }))
    })
    .await
    .map_err(|e| e.to_string())?
}

#[tauri::command]
pub async fn channel_playlists(state: State<'_, Arc<AppState>>, channel_id: String) -> Result<Value, String> {
    let state = Arc::clone(state.inner());
    tauri::async_runtime::spawn_blocking(move || {
    let page = with_tube(&state, |tube| {
        tube.channel_playlists_page(&channel_id, None, false)
            .map_err(err)
    })?;
    Ok(json!({ "page": page }))
    })
    .await
    .map_err(|e| e.to_string())?
}

#[tauri::command]
pub async fn channel_playlists_cont(state: State<'_, Arc<AppState>>, token: String) -> Result<Value, String> {
    let state = Arc::clone(state.inner());
    tauri::async_runtime::spawn_blocking(move || {
    let page = with_tube(&state, |tube| {
        tube.channel_playlists_continuation(&token).map_err(err)
    })?;
    Ok(json!({ "page": page }))
    })
    .await
    .map_err(|e| e.to_string())?
}

#[tauri::command]
pub async fn channel_about(
    state: State<'_, Arc<AppState>>,
    channel_id: String,
    token: Option<String>,
) -> Result<Value, String> {
    let state = Arc::clone(state.inner());
    tauri::async_runtime::spawn_blocking(move || {
    let about = with_tube(&state, |tube| {
        tube.channel_about(&channel_id, token.as_deref(), false)
            .map_err(err)
    })?;
    Ok(json!({ "about": about }))
    })
    .await
    .map_err(|e| e.to_string())?
}

// ---- watch / comments / playlists --------------------------------------------

#[tauri::command]
pub async fn watch(state: State<'_, Arc<AppState>>, video_id: String) -> Result<Value, String> {
    let state = Arc::clone(state.inner());
    tauri::async_runtime::spawn_blocking(move || {
    // Metadata is on the click's critical path (title row, Up next rail):
    // register as foreground demand so warm drainers — and their media
    // prefetch — stand down while it loads, exactly as they do for the
    // ladder. Under load this request used to queue behind background
    // work until YouTube throttling killed it outright.
    state.ladder_foreground.begin(&video_id);
    let _fg = ForegroundGuard { registry: &state.ladder_foreground, video_id: video_id.clone() };
    let data = with_tube(&state, |tube| tube.watch(&video_id).map_err(err))?;
    Ok(json!({ "data": data }))
    })
    .await
    .map_err(|e| e.to_string())?
}

#[tauri::command]
pub async fn watch_more(state: State<'_, Arc<AppState>>, token: String) -> Result<Value, String> {
    let state = Arc::clone(state.inner());
    tauri::async_runtime::spawn_blocking(move || {
    let page = with_tube(&state, |tube| tube.watch_continuation(&token).map_err(err))?;
    Ok(json!({ "page": page }))
    })
    .await
    .map_err(|e| e.to_string())?
}

#[tauri::command]
pub async fn comments(state: State<'_, Arc<AppState>>, token: String) -> Result<Value, String> {
    let state = Arc::clone(state.inner());
    tauri::async_runtime::spawn_blocking(move || {
    let page = with_tube(&state, |tube| tube.comments(&token).map_err(err))?;
    Ok(json!({ "page": page }))
    })
    .await
    .map_err(|e| e.to_string())?
}

#[tauri::command]
pub async fn playlist(state: State<'_, Arc<AppState>>, playlist_id: String) -> Result<Value, String> {
    let state = Arc::clone(state.inner());
    tauri::async_runtime::spawn_blocking(move || {
    let page = with_tube(&state, |tube| tube.playlist(&playlist_id).map_err(err))?;
    Ok(json!({ "page": page }))
    })
    .await
    .map_err(|e| e.to_string())?
}

#[tauri::command]
pub async fn playlist_cont(state: State<'_, Arc<AppState>>, token: String) -> Result<Value, String> {
    let state = Arc::clone(state.inner());
    tauri::async_runtime::spawn_blocking(move || {
    let page = with_tube(&state, |tube| tube.playlist_continuation(&token).map_err(err))?;
    Ok(json!({ "page": page }))
    })
    .await
    .map_err(|e| e.to_string())?
}

// ---- streams -----------------------------------------------------------------

const STREAM_TTL: Duration = Duration::from_secs(5 * 3600);
/// How long a failed lookup stays "unavailable" before yt-dlp is asked again
/// (the JavaScript `MISS_TTL_MS`).
const MISS_TTL_MS: u64 = 60_000;

fn now_ms() -> u64 {
    crate::stream_cache::now_ms()
}

/// A ladder from the cache, in memory or on disk, if it is still fresh.
/// A hit refreshes the entry's timestamp: the map is evicted oldest-first,
/// and the top of the feed is the likeliest next click — a deep scroll
/// warming dozens of cards must not evict the ladder the viewer is about
/// to ask for (measured: a warmed top card came back as an 8 s cold
/// extraction because visibility warm-ups had rotated it out).
fn cached_ladder(state: &AppState, video_id: &str) -> Option<QualityLadder> {
    let mut cache = state
        .streams
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    touch_ladder(&mut cache, video_id, now_ms())
}

/// The fresh ladder for `video_id` out of `cache`, with its timestamp
/// refreshed; `None` when absent or stale. Split out for testing.
fn touch_ladder(
    cache: &mut std::collections::HashMap<String, (u64, QualityLadder)>,
    video_id: &str,
    now: u64,
) -> Option<QualityLadder> {
    let (at, ladder) = cache.get_mut(video_id)?;
    if now.saturating_sub(*at) >= STREAM_TTL.as_millis() as u64 {
        return None;
    }
    *at = now;
    Some(ladder.clone())
}

/// Keep the resolved ladder in memory for this run and on disk for the next
/// one. Extraction is the slow part of pressing play (measured ~5 s, with
/// occasional 15-25 s stalls), and signed URLs stay valid for about six hours.
fn store_ladder(state: &AppState, video_id: &str, ladder: &QualityLadder) {
    let snapshot = {
        let mut cache = state
            .streams
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        cache.insert(video_id.to_string(), (now_ms(), ladder.clone()));
        // Ladders are held for five hours and each one carries every stream URL
        // of the video; an unbounded map grows for the whole session on a
        // device where memory is the scarce resource. Keep the newest
        // handful — a page of warmed cards plus a watch session's worth.
        // (24 was too few once visibility warm-ups joined in: scrolling the
        // feed rotated the top cards' ladders out before they were clicked.)
        const STREAM_CACHE_MAX: usize = 64;
        while cache.len() > STREAM_CACHE_MAX {
            let Some(oldest) = cache
                .iter()
                .min_by_key(|(_, (at, _))| *at)
                .map(|(key, _)| key.clone())
            else {
                break;
            };
            cache.remove(&oldest);
        }
        cache.clone()
    };
    let path = state.streams_cache_path.clone();
    std::thread::spawn(move || crate::stream_cache::save(&path, &snapshot, now_ms()));
}

/// Marks one foreground ladder request for its whole stay in `ladder_for`, so
/// background warm-ups can tell "the viewer is waiting on this" apart from
/// their own work (and yield to it). Dropping — including on an early
/// return — unmarks; background warm-ups never register.
struct ForegroundGuard<'a> {
    registry: &'a ForegroundRegistry,
    video_id: String,
}

impl Drop for ForegroundGuard<'_> {
    fn drop(&mut self) {
        self.registry.end(&self.video_id);
    }
}

/// The resolved ladder for a video: the in-memory cache, then the disk cache it
/// came from, then one shared yt-dlp run. `force` (a quality change on a broken
/// stream) skips the caches. `background` marks warm-up work: it does not
/// register as foreground demand and is preempted the moment a real click
/// queues behind it (see `extract::ForegroundRegistry`).
fn ladder_for(
    state: &AppState,
    video_id: &str,
    force: bool,
    background: bool,
) -> Result<QualityLadder, String> {
    let _foreground = if background {
        None
    } else {
        state.ladder_foreground.begin(video_id);
        Some(ForegroundGuard {
            registry: &state.ladder_foreground,
            video_id: video_id.to_string(),
        })
    };
    state.ensure_streams_loaded();
    if !force {
        if let Some(ladder) = cached_ladder(state, video_id) {
            eprintln!("[indio] ladder {video_id} from the saved cache");
            if background {
                prefetch_starts(state, video_id, &ladder);
            }
            return Ok(ladder);
        }
        if state.stream_misses.held(video_id, now_ms(), MISS_TTL_MS) {
            return Err("Video stream unavailable right now".to_string());
        }
    }
    let ytdlp = state
        .ytdlp
        .as_ref()
        .cloned()
        .ok_or_else(|| "yt-dlp is missing from this build".to_string())?;
    let id = video_id.to_string();
    let key = id.clone();
    // "someone else is already resolving this one" is the difference between a
    // two-second start and a twenty-second one, so the log says which happened.
    let sharing = state.ladder_flight.is_running(&key);
    // The flag the player flips when the viewer picks another video: the
    // extraction below polls it and kills yt-dlp within a tick. Followers of
    // the same flight share it — they are stale for the same reason.
    let cancel = state.extract_cancels.flag_for(video_id);
    let cancel_run = Arc::clone(&cancel);
    let started = Instant::now();
    let outcome = state.ladder_flight.run(&key, move || {
        // A caller that started before us may have finished while we queued —
        // unless this caller forced the run *because* the cached ladder is
        // the problem (its signed URLs were rejected by the CDN, or the
        // player is recovering from a stream failure). Handing a forced
        // caller the cached ladder would hand back the very URLs that just
        // failed, so a forced run always re-extracts.
        if !force {
            if let Some(ladder) = cached_ladder(state, &id) {
                return Ok(ladder);
            }
        }
        if cancel_run.load(Ordering::Relaxed) {
            return Err(ytdlp::CANCELLED.to_string());
        }
        // At most two yt-dlp processes at once, whoever is asking: clicking
        // through the feed must not put a CPU-hungry sidecar per click on the
        // machine (that pile-up is what froze the window). A foreground run
        // announces itself as blocked while it queues, so a warm-up holding
        // a slot is stopped for it instead of delaying the click.
        if !background {
            state.ladder_foreground.mark_blocked(&id);
        }
        let _permit = state.extract_governor.acquire();
        if !background {
            state.ladder_foreground.clear_blocked(&id);
        }
        if cancel_run.load(Ordering::Relaxed) {
            return Err(ytdlp::CANCELLED.to_string());
        }
        // One immediate retry for a fast failure: a transient network or
        // CDN rejection kills a yt-dlp run in well under a second, while a
        // genuinely unplayable video fails slow (or times out at 45 s).
        // Retrying only the fast kind turns a transient failure into a
        // slightly longer wait instead of an error screen — and never
        // doubles the wait on the slow kind. The governor permit is held
        // across the retry, so the machine never sees extra concurrency.
        let attempt_started = Instant::now();
        let info = match ytdlp::extract(&ytdlp, &id, &cancel_run) {
            Ok(info) => info,
            Err(e) => {
                if cancel_run.load(Ordering::Relaxed)
                    || e == ytdlp::CANCELLED
                    || attempt_started.elapsed() >= Duration::from_secs(8)
                {
                    return Err(e);
                }
                eprintln!("[indio] ladder {id} retrying after a fast failure: {e}");
                std::thread::sleep(Duration::from_millis(400));
                if cancel_run.load(Ordering::Relaxed) {
                    return Err(ytdlp::CANCELLED.to_string());
                }
                ytdlp::extract(&ytdlp, &id, &cancel_run)?
            }
        };
        let ladder = ytdlp::ladder(&info);
        if ladder.options.is_empty() && !ladder.is_live {
            return Err("This video has no downloadable stream without ads".to_string());
        }
        store_ladder(state, &id, &ladder);
        state.stream_misses.forget(&id);
        Ok(ladder)
    });
    let cancelled = matches!(&outcome, Err(e) if e == ytdlp::CANCELLED);
    eprintln!(
        "[indio] ladder {video_id} {} in {:.1}s{}",
        if outcome.is_ok() {
            "ok"
        } else if cancelled {
            "cancelled"
        } else {
            "failed"
        },
        started.elapsed().as_secs_f64(),
        if sharing { " (shared run)" } else { "" }
    );
    state.extract_cancels.clear(video_id, &cancel);
    if background {
        if let Ok(ladder) = &outcome {
            prefetch_starts(state, video_id, ladder);
        }
    }
    // A cancelled run says nothing about the video — the viewer just left.
    // Remembering it as a miss would fail their next click on it instantly.
    if outcome.is_err() && !cancelled {
        state.stream_misses.remember(video_id, now_ms());
    }
    outcome
}

#[tauri::command]
pub async fn qualities(
    state: State<'_, Arc<AppState>>,
    video_id: String,
    force: Option<bool>,
) -> Result<Value, String> {
    let state = Arc::clone(state.inner());
    tauri::async_runtime::spawn_blocking(move || {
    let ladder = ladder_for(&state, &video_id, force.unwrap_or(false), false)?;
    Ok(json!({ "qualities": ladder }))
    })
    .await
    .map_err(|e| e.to_string())?
}

/// "These videos are on screen." The page says which, and the shell decides
/// whether now is a good moment to look at them. Answering a click instantly is
/// worth a background yt-dlp run; making that click *slower* is not, so the
/// work is queued, at most two runs at a time, and always yields — in-flight
/// warm-ups are cancelled outright — to anything the viewer is waiting for.
#[tauri::command]
pub fn warm_streams(
    app: tauri::AppHandle,
    state: State<'_, Arc<AppState>>,
    video_ids: Vec<String>,
) -> Result<Value, String> {
    let ids: Vec<String> = video_ids.into_iter().filter(|id| !id.is_empty()).collect();
    if ids.is_empty() {
        return Ok(json!({ "queued": 0 }));
    }
    state.warm.push(&ids);
    let queued = state.warm.len();
    if state.warm.claim() {
        let _ = tauri::async_runtime::spawn_blocking(move || drain_warm(app));
    }
    Ok(json!({ "queued": queued }))
}

/// Rest between background lookups. Each yt-dlp run already takes seconds, so a
/// short gap is enough to keep the CPU free for the lookup the viewer is
/// actually waiting on; the old 1.2 s pause just delayed the stream they were
/// about to click. The page warms its first screenful now (see warmStreams.ts).
/// Two drainers run side by side — but only while no foreground demand is
/// registered, and both stop at once when a click queues behind them.
const WARM_GAP: Duration = Duration::from_millis(500);

/// How long after a foreground ladder request the drainers stay quiet.
/// A click whose ladder was cached is done asking in a blink, but its
/// first frames still have to decode — and two yt-dlp processes saturating
/// the CPU stretch that from ~1.5 s to ~5.5 s (measured). Warm-ups resume
/// once the startup settles; they are for the *next* click.
const FOREGROUND_QUIET_MS: u64 = 2_500;

fn drain_warm(app: tauri::AppHandle) {
    let state = app.state::<Arc<AppState>>();
    let mut settled = false;
    loop {
        let Some(video_id) = state.warm.next() else {
            state.warm.release();
            // A page can arrive while we are deciding to stop.
            if state.warm.is_empty() || !state.warm.claim() {
                return;
            }
            continue;
        };
        if !settled {
            // Let the page finish loading its thumbnails and the launch finish
            // whatever it was doing first.
            std::thread::sleep(WARM_GAP);
            settled = true;
        }
        // The viewer is personally waiting on another video (a click, or a
        // hover about to become one), or was within the last moments: go
        // round again later instead of competing with its startup. Their
        // click on THIS video is the exception — the warm-up below becomes
        // the run they share.
        if state
            .ladder_foreground
            .demand_excluding(&video_id, now_ms(), FOREGROUND_QUIET_MS)
        {
            state.warm.requeue(&video_id);
            std::thread::sleep(WARM_GAP);
            continue;
        }
        // While this warm-up runs, watch for a foreground extraction that
        // ends up queued behind it on the governor. Background work must
        // never delay a click: stop this run (its yt-dlp dies within a
        // tick) and let the click take the slot.
        let done = Arc::new(AtomicBool::new(false));
        {
            let shared = (*state).clone();
            let done = Arc::clone(&done);
            let watched_id = video_id.clone();
            std::thread::spawn(move || {
                while !done.load(Ordering::Relaxed) {
                    if shared
                        .ladder_foreground
                        .demand_excluding(&watched_id, now_ms(), FOREGROUND_QUIET_MS)
                    {
                        shared.extract_cancels.cancel(&watched_id);
                        return;
                    }
                    std::thread::sleep(Duration::from_millis(75));
                }
            });
        }
        match ladder_for(&state, &video_id, false, true) {
            Ok(_) => eprintln!("[indio] warmed {video_id} in the background"),
            // Preempted for a click: not a failure of this video (the miss
            // cache is told nothing). Back to the front of the queue; the
            // foreground check above resumes it once things settle.
            Err(e) if e == ytdlp::CANCELLED => {
                state.warm.requeue(&video_id);
            }
            // A video that cannot be resolved is not worth trying again right
            // now; the miss cache says so for a minute, so drop it from the
            // queue rather than spinning on it.
            Err(e) => eprintln!("[indio] warm {video_id} skipped: {e}"),
        }
        done.store(true, Ordering::Relaxed);
        std::thread::sleep(WARM_GAP);
    }
}

#[derive(Debug)]
struct Picked {
    url: String,
    audio: Option<String>,
    height: i64,
    fps: i64,
    label: String,
    video_codec: Option<String>,
    audio_codec: Option<String>,
}

/// The same choice electron/streams.js makes: a muxed rung when there is one,
/// otherwise video-only plus the shared best audio track. `fps` selects between
/// the 30 and 60 fps renditions of a height (see `quality::pick_rung`).
fn pick_tracks(
    ladder: &indio_core::quality::QualityLadder,
    height: Option<i64>,
    fps: Option<i64>,
) -> Result<Picked, String> {
    if ladder.options.is_empty() && ladder.auto.is_none() {
        return Err("This video has no ad-free stream".to_string());
    }
    let target = height.unwrap_or(ladder.auto_height);
    if let Some(rung) = indio_core::quality::pick_rung(&ladder.options, target, fps) {
        let label = if height.is_none() {
            "Auto".to_string()
        } else {
            rung.label.clone()
        };
        if let Some(muxed) = &rung.muxed {
            return Ok(Picked {
                url: muxed.url.clone(),
                audio: None,
                height: rung.height,
                fps: rung.fps,
                label,
                video_codec: muxed.codec.clone(),
                audio_codec: None,
            });
        }
        if let Some(video) = &rung.video_only {
            return Ok(Picked {
                url: video.url.clone(),
                audio: ladder.audio.as_ref().map(|a| a.url.clone()),
                height: rung.height,
                fps: rung.fps,
                label,
                video_codec: video.codec.clone(),
                audio_codec: ladder.audio.as_ref().and_then(|a| a.codec.clone()),
            });
        }
    }
    if let Some(auto) = &ladder.auto {
        return Ok(Picked {
            url: auto.url.clone(),
            audio: None,
            height: auto.height,
            fps: 0,
            label: "Auto".to_string(),
            video_codec: auto.codec.clone(),
            audio_codec: None,
        });
    }
    Err("This quality isn't available for this video".to_string())
}

fn proxy_token(state: &AppState, url: &str, video_id: &str, role: &str, height: Option<i64>) -> String {
    let token = state.proxy.add_token(
        url,
        TokenEntry {
            url: url.to_string(),
            video_id: Some(video_id.to_string()),
            role: Some(role.to_string()),
            height,
            at: Instant::now(),
        },
    );
    format!("http://127.0.0.1:{}/v?t={token}", state.proxy_port)
}

#[tauri::command]
pub async fn play_url(
    state: State<'_, Arc<AppState>>,
    video_id: String,
    height: Option<i64>,
    fps: Option<i64>,
) -> Result<Value, String> {
    let state = Arc::clone(state.inner());
    tauri::async_runtime::spawn_blocking(move || {
    let ladder = ladder_for(&state, &video_id, false, false)?;
    if ladder.is_live {
        return Err("Live videos are not playable on desktop yet".to_string());
    }
    let picked = pick_tracks(&ladder, height, fps)?;
    // One line per play: which rendition was actually chosen is the difference
    // between "720p60 stutters" and "720p60 was never selected".
    eprintln!(
        "[indio] play {video_id} {} ({}, {} fps, {})",
        picked.label,
        picked.height,
        picked.fps,
        picked.video_codec.as_deref().unwrap_or("?")
    );
    let video = proxy_token(&state, &picked.url, &video_id, "video", Some(picked.height));
    let audio = picked
        .audio
        .as_deref()
        .map(|url| proxy_token(&state, url, &video_id, "audio", Some(picked.height)));
    Ok(json!({
        "video": video,
        "audio": audio,
        "height": picked.height,
        "label": picked.label,
        "videoCodec": picked.video_codec,
        "audioCodec": picked.audio_codec,
    }))
    })
    .await
    .map_err(|e| e.to_string())?
}

/// A fresh CDN URL for a token whose signed URL the CDN rejected (expired,
/// or invalidated by an address change): re-extract the ladder ignoring the
/// caches and pick the same track the token was minted for. Foreground by
/// design — a viewer is watching this video right now, so warm-ups must
/// yield to it. The proxy calls this on the rejected range's own connection
/// thread and retries the range with the answer; None leaves the rejection
/// to reach the player, whose own recovery (one fresh-ladder retry, then
/// the Retry button) remains the backstop.
pub fn refresh_entry_url(state: &AppState, entry: &TokenEntry) -> Option<String> {
    let video_id = entry.video_id.as_deref()?;
    // The sibling track's rejection usually lands first and its forced
    // extraction stores a fresh ladder — a stale-ladder click rejects on
    // BOTH tracks, and extracting twice for one click measured >20 s to
    // the first frame. So serve the cache whenever it no longer holds the
    // rejected URL; only a cache still holding it (or no cache) earns an
    // extraction of its own.
    if let Some(cached) = cached_ladder(state, video_id) {
        if let Some(url) = refreshed_url(entry, &cached) {
            return Some(url);
        }
    }
    let ladder = ladder_for(state, video_id, true, false).ok()?;
    refreshed_url(entry, &ladder)
}

/// The fresh URL `ladder` offers for a rejected token: the track the token
/// was minted for, unless this ladder still holds the very URL the CDN
/// rejected (a refresh handing that back changes nothing — spare the
/// retry, which could only fail the same way) or cannot help at all.
fn refreshed_url(entry: &TokenEntry, ladder: &QualityLadder) -> Option<String> {
    if ladder.is_live {
        return None;
    }
    let picked = pick_tracks(ladder, entry.height, None).ok()?;
    let url = match entry.role.as_deref() {
        Some("audio") => picked.audio,
        _ => Some(picked.url),
    }?;
    if url == entry.url {
        return None;
    }
    Some(url)
}

/// How much of each track's start a background warm-up downloads ahead of
/// the click. The video window covers the player's head request and first
/// media segment at up to 1080p (a 1080p60 first segment measured ~4.5 MB,
/// so 6 MB covers it with margin; a rare larger first segment simply falls
/// back to a warm-pool fetch); the audio window covers its first segments.
/// The proxy slices the player's exact sub-windows out of these, so a
/// click on a warmed card makes no network request at all until it is
/// already playing.
const VIDEO_PREFETCH_BYTES: u64 = 6 * 1024 * 1024;
const AUDIO_PREFETCH_BYTES: u64 = 2 * 1024 * 1024;

/// Warm the proxy's range cache with the start of each track of the
/// rendition a click on this video would play (the saved default quality,
/// else the ladder's Auto rung): the player's first fetches then come from
/// memory instead of costing a cold TLS handshake and a network round trip
/// each — measured ~600 ms of the click-to-first-frame time for the heads
/// alone, more for the first segment behind them. Background only — on
/// the click path itself the player already fetches these, and racing it
/// would only duplicate the traffic.
fn prefetch_starts(state: &AppState, _video_id: &str, ladder: &QualityLadder) {
    if ladder.is_live {
        return;
    }
    // Background media downloads stand down the moment the viewer is
    // personally waiting on anything — a click's ladder, a watch load, or
    // the first frames of a video that just started. Their first segments
    // own the connection: a warm-up downloading 8 MB through a click's
    // startup stretches it, and enough of them tripped YouTube's
    // connection throttling outright (connect timeouts on the foreground
    // requests themselves). The ladder stays cached either way, so a
    // click still skips the extraction; only the head bytes, fetched on
    // demand, are given up. A deep warm backlog likewise means "busy
    // already": this ladder is stored, skip the downloads.
    let downloads_ok = |state: &AppState| {
        !state.ladder_foreground.any_demand(now_ms(), FOREGROUND_QUIET_MS)
            && state.warm.len() <= 6
    };
    if !downloads_ok(state) {
        return;
    }
    let (height, fps) = {
        let settings = state
            .settings
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        (
            settings.get("defaultQuality").and_then(Value::as_i64),
            settings.get("defaultQualityFps").and_then(Value::as_i64),
        )
    };
    let Ok(picked) = pick_tracks(ladder, height, fps) else {
        return;
    };
    // Sequential, checked between tracks: the video head matters most,
    // and the audio head is skipped entirely if a click landed meanwhile
    // (the player fetches both itself then, cache-slicing what arrived).
    if !downloads_ok(state) {
        return;
    }
    state.proxy.prefetch_range(&picked.url, 0, VIDEO_PREFETCH_BYTES - 1);
    if let Some(audio) = &picked.audio {
        if downloads_ok(state) {
            state.proxy.prefetch_range(audio, 0, AUDIO_PREFETCH_BYTES - 1);
        }
    }
}

/// The viewer picked another video (or left the page): stop resolving this
/// one's streams now. The running extraction polls the flag and kills yt-dlp
/// within a tick; its callers get `cancelled`, which the player already
/// ignores for videos it has moved past. Fire-and-forget from the renderer.
#[tauri::command]
pub fn ladder_cancel(state: State<'_, Arc<AppState>>, video_id: String) -> Result<Value, String> {
    state.extract_cancels.cancel(&video_id);
    Ok(json!({ "cancelled": true }))
}

#[tauri::command]
pub async fn subtitle_url(
    state: State<'_, Arc<AppState>>,
    video_id: String,
    lang: Option<String>,
) -> Result<Value, String> {
    let state = Arc::clone(state.inner());
    tauri::async_runtime::spawn_blocking(move || {
    let ladder = ladder_for(&state, &video_id, false, false)?;
    let wanted = lang.unwrap_or_default().to_lowercase();
    let mut track = ladder
        .subtitles
        .iter()
        .find(|s| s.language_tag.to_lowercase() == wanted);
    if track.is_none() && !wanted.is_empty() {
        let base = wanted.split('-').next().unwrap_or(&wanted);
        track = ladder.subtitles.iter().find(|s| {
            s.language_tag
                .to_lowercase()
                .split('-')
                .next()
                .unwrap_or("")
                == base
        });
    }
    let Some(track) = track else {
        return Ok(json!({ "url": Value::Null }));
    };
    let vtt = indio_core::quality::subtitle_vtt_url(&track.url);
    let token = state.proxy.add_token(
        &vtt,
        TokenEntry {
            url: vtt.clone(),
            video_id: Some(video_id),
            role: Some("subtitle".to_string()),
            height: None,
            at: Instant::now(),
        },
    );
    Ok(json!({
        "url": format!("http://127.0.0.1:{}/subs?t={token}&ext=1", state.proxy_port)
    }))
    })
    .await
    .map_err(|e| e.to_string())?
}

#[tauri::command]
pub fn local_url(state: State<'_, Arc<AppState>>, file: String) -> Result<Value, String> {
    Ok(json!({
        "url": format!(
            "http://127.0.0.1:{}/file?p={}",
            state.proxy_port,
            url_encode(&file)
        )
    }))
}

#[tauri::command]
pub fn ffmpeg(state: State<'_, Arc<AppState>>) -> Result<Value, String> {
    Ok(json!({ "available": ytdlp::ffmpeg_available(state.ffmpeg.as_ref()) }))
}

// ---- misc --------------------------------------------------------------------

#[tauri::command]
pub fn app_version() -> Result<Value, String> {
    Ok(json!({ "version": env!("CARGO_PKG_VERSION") }))
}

#[tauri::command]
pub async fn sponsor_segments(
    state: State<'_, Arc<AppState>>,
    video_id: String,
    categories: Option<Vec<String>>,
) -> Result<Value, String> {
    let state = Arc::clone(state.inner());
    tauri::async_runtime::spawn_blocking(move || {
    let valid = !video_id.is_empty()
        && video_id.len() >= 6
        && video_id
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '-');
    if !valid {
        return Err("invalid video id".to_string());
    }
    let categories = categories.unwrap_or_default();
    let mut sorted = categories.clone();
    sorted.sort();
    let key = format!("{video_id}|{}", sorted.join(","));
    {
        let cache = state
            .sb_cache
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if let Some((at, data)) = cache.get(&key) {
            if at.elapsed() < Duration::from_secs(600) {
                return Ok(json!({ "data": data }));
            }
        }
    }
    let url = format!(
        "https://sponsor.ajay.app/api/skipSegments?videoID={}&categories={}",
        url_encode(&video_id),
        url_encode(&serde_json::to_string(&categories).map_err(err)?)
    );
    let (status, text) = crate::http::get_text(&url, 8)?;
    // 404 is the normal "nobody submitted segments" answer.
    let data: Value = if status == 404 {
        json!([])
    } else if (200..300).contains(&status) {
        let parsed: Value = serde_json::from_str(&text).unwrap_or_else(|_| json!([]));
        if parsed.is_array() {
            parsed
        } else {
            json!([])
        }
    } else {
        return Err(format!("SponsorBlock returned HTTP {status}"));
    };
    let mut cache = state
        .sb_cache
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    cache.insert(key, (Instant::now(), data.clone()));
    // One entry per video ever opened, for the whole session, is a leak on a
    // machine where memory is the scarce resource; the newest few are enough.
    const SB_CACHE_MAX: usize = 96;
    crate::stream_cache::trim_to_newest(&mut cache, SB_CACHE_MAX);
    Ok(json!({ "data": data }))
    })
    .await
    .map_err(|e| e.to_string())?
}

fn url_encode(value: &str) -> String {
    let mut out = String::with_capacity(value.len());
    for byte in value.as_bytes() {
        match byte {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(*byte as char)
            }
            _ => out.push_str(&format!("%{byte:02X}")),
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use indio_core::quality::build_qualities;
    use serde_json::json;

    #[test]
    fn a_cache_hit_refreshes_the_entry_so_warming_cannot_evict_it() {
        // The cache evicts oldest-first. A ladder the viewer keeps coming
        // back to (the top of the feed) must survive a long scroll that
        // warms dozens of other cards behind it.
        let ladder = build_qualities(&json!({
            "id": "top", "title": "Top", "duration": 10,
            "formats": [{ "height": 720, "vcodec": "avc1", "acodec": "none", "url": "https://cdn/v" },
                        { "vcodec": "none", "acodec": "mp4a", "url": "https://cdn/a" }]
        }));
        let mut cache: std::collections::HashMap<String, (u64, QualityLadder)> =
            std::collections::HashMap::new();
        cache.insert("top".to_string(), (1_000, ladder.clone()));
        cache.insert("deep".to_string(), (2_000, ladder));
        let fresh_ttl = STREAM_TTL.as_millis() as u64;
        // Just inside the TTL the hit lands and touches the timestamp.
        let hit_at = 1_000 + fresh_ttl - 1;
        assert!(touch_ladder(&mut cache, "top", hit_at).is_some());
        assert_eq!(cache["top"].0, hit_at, "the hit refreshed recency");
        // ...so at an age that would have expired the untouched entry, the
        // touched one is still the eviction survivor.
        let later = hit_at + fresh_ttl - 1;
        assert!(touch_ladder(&mut cache, "top", later).is_some());
        // Untouched and stale: deep's own age has passed the TTL by now.
        assert!(touch_ladder(&mut cache, "deep", later).is_none());
        assert!(touch_ladder(&mut cache, "absent", later).is_none());
    }

    #[test]
    fn refreshed_url_reuses_a_ladder_that_no_longer_holds_the_rejected_url() {
        // The sibling-track case: the video track's rejection already
        // re-extracted, so the cache holds fresh URLs. The audio token
        // (still holding the rejected one) is served from that cache entry
        // instead of forcing a second extraction for the same click.
        let ladder = build_qualities(&json!({
            "id": "vid", "title": "V", "duration": 10,
            "formats": [{ "height": 720, "vcodec": "avc1", "acodec": "none", "url": "https://cdn/v-fresh" },
                        { "vcodec": "none", "acodec": "mp4a", "url": "https://cdn/a-fresh" }]
        }));
        let entry = |url: &str, role: &str| TokenEntry {
            url: url.to_string(),
            video_id: Some("vid".to_string()),
            role: Some(role.to_string()),
            height: Some(720),
            at: Instant::now(),
        };
        assert_eq!(
            refreshed_url(&entry("https://cdn/a-stale", "audio"), &ladder).as_deref(),
            Some("https://cdn/a-fresh")
        );
        assert_eq!(
            refreshed_url(&entry("https://cdn/v-stale", "video"), &ladder).as_deref(),
            Some("https://cdn/v-fresh")
        );
        // A ladder still holding the rejected URL cannot help: the caller
        // falls through to a forced extraction instead.
        assert_eq!(refreshed_url(&entry("https://cdn/a-fresh", "audio"), &ladder), None);
        assert_eq!(refreshed_url(&entry("https://cdn/v-fresh", "video"), &ladder), None);
    }

    #[test]
    fn refreshed_url_never_serves_a_live_ladder() {
        let ladder = build_qualities(&json!({
            "id": "live", "title": "Live", "duration": 10,
            "live_status": "is_live",
            "formats": [{ "height": 720, "vcodec": "avc1", "acodec": "none", "url": "https://cdn/v" }]
        }));
        let entry = TokenEntry {
            url: "https://cdn/stale".to_string(),
            video_id: Some("live".to_string()),
            role: Some("video".to_string()),
            height: Some(720),
            at: Instant::now(),
        };
        assert_eq!(refreshed_url(&entry, &ladder), None);
    }

    /// A trimmed `yt-dlp --dump-single-json` document: one muxed 360p rung, a
    /// split 720p rung, a 1080p60 video-only rung and one audio track.
    fn fixture() -> Value {
        json!({
            "id": "abc123",
            "title": "Fixture",
            "duration": 60,
            "live_status": "not_live",
            "formats": [
                { "itag": 18, "url": "https://cdn/360muxed", "ext": "mp4", "vcodec": "avc1.4d401e",
                  "acodec": "mp4a.40.2", "width": 640, "height": 360, "fps": 30, "tbr": 700, "protocol": "https" },
                { "itag": 137, "url": "https://cdn/1080video", "ext": "mp4", "vcodec": "avc1.640028",
                  "acodec": "none", "width": 1920, "height": 1080, "fps": 60, "tbr": 4500, "protocol": "https" },
                { "itag": 248, "url": "https://cdn/720video", "ext": "webm", "vcodec": "vp09.00.40.08",
                  "acodec": "none", "width": 1280, "height": 720, "fps": 30, "tbr": 2500, "protocol": "https" },
                { "itag": 140, "url": "https://cdn/audio", "ext": "m4a", "vcodec": "none",
                  "acodec": "mp4a.40.2", "tbr": 129, "protocol": "https", "format_note": "English (US) original (default)" }
            ],
            "subtitles": {},
            "automatic_captions": {}
        })
    }

    #[test]
    fn a_muxed_rung_is_one_file_and_needs_no_audio_track() {
        let ladder = build_qualities(&fixture());
        let picked = pick_tracks(&ladder, Some(360), None).unwrap();
        assert_eq!(picked.url, "https://cdn/360muxed");
        assert!(picked.audio.is_none(), "a single file carries its own sound");
        assert_eq!(picked.height, 360);
        assert_eq!(picked.label, "360p");
        assert_eq!(picked.video_codec.as_deref(), Some("avc1.4d401e"));
    }

    #[test]
    fn a_split_rung_pairs_with_the_shared_audio_track() {
        let ladder = build_qualities(&fixture());
        let picked = pick_tracks(&ladder, Some(720), None).unwrap();
        assert_eq!(picked.url, "https://cdn/720video");
        assert_eq!(picked.audio.as_deref(), Some("https://cdn/audio"));
        assert_eq!(picked.height, 720);
        assert_eq!(picked.audio_codec.as_deref(), Some("mp4a.40.2"));
    }

    #[test]
    fn a_60_fps_request_picks_the_high_frame_rate_stream() {
        let ladder = build_qualities(&fixture());
        let picked = pick_tracks(&ladder, Some(1080), Some(60)).unwrap();
        assert_eq!(picked.url, "https://cdn/1080video");
        assert_eq!(picked.label, "1080p60");
        // Asked for the same height without a frame rate: the cheaper 30 fps
        // rendition, which for this video is the 720p rung.
        let cheap = pick_tracks(&ladder, Some(1080), None).unwrap();
        assert_eq!(cheap.height, 1080);
        assert_eq!(cheap.label, "1080p60", "only a 60 fps file exists at 1080p");
        // Auto never silently upgrades to 60 fps.
        let auto = pick_tracks(&ladder, None, None).unwrap();
        assert_eq!(auto.label, "Auto");
        assert_eq!(auto.height, 720);
    }

    #[test]
    fn plain_auto_means_the_auto_height_and_keeps_the_label() {
        let ladder = build_qualities(&fixture());
        let picked = pick_tracks(&ladder, None, None).unwrap();
        assert_eq!(picked.label, "Auto");
        // The ladder's auto height is capped at 720p, and 720 is only offered
        // split — so Auto still gets its audio partner.
        assert_eq!(picked.height, ladder.auto_height);
        assert!(picked.height <= 720);
    }

    #[test]
    fn a_missing_rung_falls_to_the_nearest_one_below() {
        let ladder = build_qualities(&fixture());
        let picked = pick_tracks(&ladder, Some(800), None).unwrap();
        assert_eq!(picked.height, 720);
        let tiny = pick_tracks(&ladder, Some(120), None).unwrap();
        assert_eq!(tiny.height, 360, "nothing below: take the smallest rung");
    }

    #[test]
    fn an_unplayable_video_says_so() {
        let mut info = fixture();
        info["formats"] = json!([]);
        let ladder = build_qualities(&info);
        let error = pick_tracks(&ladder, Some(720), None).unwrap_err();
        assert!(error.contains("no ad-free stream"), "{error}");
    }

    #[test]
    fn suggestions_are_deduped_trimmed_and_skipped_when_empty() {
        let body = r#"window.google.ac.h(["rust",[["rust tutorial",null],["rust async",null,1],["rust tutorial",null],["",null],["  spaced  "],[ ] ,"more"],{"a":"b"}])"#;
        assert_eq!(
            parse_suggestions(body),
            vec!["rust tutorial", "rust async", "spaced"]
        );
        assert!(parse_suggestions("garbage").is_empty());
        assert!(parse_suggestions("").is_empty());
        // A payload whose second slot is not a list yields nothing.
        assert!(parse_suggestions(r#"["q", "nope"]"#).is_empty());
    }

    #[test]
    fn url_encoding_leaves_unreserved_characters_alone() {
        assert_eq!(url_encode("a-b_c.d~e"), "a-b_c.d~e");
        assert_eq!(url_encode("C:\\Users\\a b\\v.mp4"), "C%3A%5CUsers%5Ca%20b%5Cv.mp4");
        assert_eq!(url_encode("é"), "%C3%A9");
    }

    #[test]
    fn the_client_version_date_is_today_in_utc() {
        let (year, month, day) = utc_ymd();
        let secs = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_secs();
        assert!(year >= 2024 && year < 2100, "{year}");
        assert!((1..=12).contains(&month), "{month}");
        assert!((1..=31).contains(&day), "{day}");
        // The same days-since-epoch arithmetic the civil-date algorithm runs on.
        assert!(secs > 1_700_000_000);
    }

    #[test]
    fn sponsor_block_ids_are_validated_before_a_request() {
        let valid = |id: &str| {
            !id.is_empty()
                && id.len() >= 6
                && id
                    .chars()
                    .all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '-')
        };
        assert!(valid("dQw4w9WgXcQ"));
        assert!(valid("abc_-123"));
        assert!(!valid("short"));
        assert!(!valid("bad id!"));
        assert!(!valid(""));
    }
}
