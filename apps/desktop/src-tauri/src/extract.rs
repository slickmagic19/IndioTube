//! One yt-dlp run per video, however many callers ask at the same moment.
//!
//! Hovering a card warms the stream ladder, the watch page warms it again, and
//! the player asks for it a third time as soon as it mounts. Each of those is a
//! 5-25 s `yt-dlp --dump-single-json`, so without coordination a single click
//! pays for two or three extractions of the same video — which is exactly what
//! "the video takes ages to start" feels like. The first caller runs the work;
//! the others wait on the same slot and share its outcome.
//!
//! `electron/streams.js` solved this with a `videoId -> Promise` map. This is
//! the same idea with a condvar, and it is generic enough to test without
//! yt-dlp or a network.

use std::collections::{HashMap, HashSet};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Condvar, Mutex, MutexGuard};

struct Slot<T: Clone> {
    settled: Condvar,
    outcome: Mutex<Option<Result<T, String>>>,
}

impl<T: Clone> Default for Slot<T> {
    fn default() -> Self {
        Self {
            settled: Condvar::new(),
            outcome: Mutex::new(None),
        }
    }
}

pub struct SingleFlight<T: Clone> {
    running: Mutex<HashMap<String, Arc<Slot<T>>>>,
}

impl<T: Clone> Default for SingleFlight<T> {
    fn default() -> Self {
        Self::new()
    }
}

impl<T: Clone> SingleFlight<T> {
    pub fn new() -> Self {
        Self {
            running: Mutex::new(HashMap::new()),
        }
    }

    fn lock(&self) -> MutexGuard<'_, HashMap<String, Arc<Slot<T>>>> {
        self.running
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    /// True while some thread is producing this key.
    pub fn is_running(&self, key: &str) -> bool {
        self.lock().contains_key(key)
    }

    /// How many runs are in flight right now. Background warm-up watches this:
    /// a sidecar that is already resolving the video the viewer picked must
    /// not be joined by eight more, or both end up slower than doing nothing.
    pub fn active(&self) -> usize {
        self.lock().len()
    }

    /// Drop our slot from the map, but never somebody else's: a caller that
    /// started after us owns the key by then.
    fn release(&self, key: &str, slot: &Arc<Slot<T>>) {
        let mut running = self.lock();
        if running
            .get(key)
            .map(|existing| Arc::ptr_eq(existing, slot))
            .unwrap_or(false)
        {
            running.remove(key);
        }
    }

    /// Run `produce` for `key`, sharing one run between concurrent callers.
    /// A follower that arrives after the leader finished with an error becomes
    /// the next leader, so a retry is always possible.
    pub fn run<F>(&self, key: &str, produce: F) -> Result<T, String>
    where
        F: FnOnce() -> Result<T, String>,
    {
        let (slot, leader) = {
            let mut running = self.lock();
            match running.get(key) {
                Some(existing) => (Arc::clone(existing), false),
                None => {
                    let fresh = Arc::<Slot<T>>::default();
                    running.insert(key.to_string(), Arc::clone(&fresh));
                    (fresh, true)
                }
            }
        };

        if !leader {
            let mut outcome = slot
                .outcome
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            while outcome.is_none() {
                outcome = slot
                    .settled
                    .wait(outcome)
                    .unwrap_or_else(|poisoned| poisoned.into_inner());
            }
            return outcome
                .clone()
                .unwrap_or_else(|| Err("the stream lookup ended without an answer".to_string()));
        }

        // Publishes an outcome and releases the slot even if `produce` unwinds,
        // so a follower can never be stranded by a leader that died.
        let mut guard = Leader {
            flights: self,
            key: key.to_string(),
            slot,
            settled: false,
        };
        let result = produce();
        guard.finish(result.clone());
        result
    }
}

struct Leader<'a, T: Clone> {
    flights: &'a SingleFlight<T>,
    key: String,
    slot: Arc<Slot<T>>,
    settled: bool,
}

impl<T: Clone> Leader<'_, T> {
    fn finish(&mut self, result: Result<T, String>) {
        self.settled = true;
        {
            let mut outcome = self
                .slot
                .outcome
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            *outcome = Some(result);
        }
        self.slot.settled.notify_all();
        self.flights.release(&self.key, &self.slot);
    }
}

impl<T: Clone> Drop for Leader<'_, T> {
    fn drop(&mut self) {
        if !self.settled {
            let mut guard = self
                .slot
                .outcome
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            if guard.is_none() {
                *guard = Some(Err("the stream lookup stopped unexpectedly".to_string()));
            }
            drop(guard);
            self.slot.settled.notify_all();
            self.flights.release(&self.key, &self.slot);
        }
    }
}

/// A short-lived "we already tried that" note: a video YouTube will not serve is
/// answered immediately instead of waiting on another doomed extraction.
#[derive(Default)]
pub struct MissCache {
    misses: Mutex<HashMap<String, u64>>,
}

impl MissCache {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn remember(&self, key: &str, at: u64) {
        let mut misses = self.misses.lock().unwrap_or_else(|p| p.into_inner());
        misses.insert(key.to_string(), at);
        // A bounded note; the oldest is the least likely to be asked for again.
        if misses.len() > 200 {
            let oldest = misses
                .iter()
                .min_by_key(|(_, at)| **at)
                .map(|(k, _)| k.clone());
            if let Some(key) = oldest {
                misses.remove(&key);
            }
        }
    }

    pub fn forget(&self, key: &str) {
        self.misses
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .remove(key);
    }

    pub fn held(&self, key: &str, now: u64, ttl_ms: u64) -> bool {
        let misses = self.misses.lock().unwrap_or_else(|p| p.into_inner());
        match misses.get(key) {
            Some(at) => now.saturating_sub(*at) < ttl_ms,
            None => false,
        }
    }
}

/// The videos the UI has just shown, waiting to have their streams resolved in
/// the background so the next click is a cache hit.
///
/// It lives next to the single-flight rather than in the page because the shell
/// is the only thing that can tell whether asking now would get in the viewer's
/// way, and because three screens each keeping their own queue would end up
/// asking for the same videos three times.
/// How many background drainers may resolve warmed videos at once. Two
/// matches the extraction governor's ceiling: when nothing is in the
/// foreground, both slots can be warming (the first screenful is ready in
/// roughly half the time); the moment the viewer clicks, the drainers are
/// preempted (see `ForegroundRegistry`) and the slot is theirs.
pub const MAX_WARM_DRAINERS: usize = 2;

#[derive(Default)]
pub struct Prefetch {
    waiting: Mutex<std::collections::VecDeque<String>>,
    /// Drainers currently working the queue, out of `MAX_WARM_DRAINERS`.
    drainers: std::sync::atomic::AtomicUsize,
}

/// How many videos may wait. Past this the oldest are dropped: they belong to a
/// page that has already scrolled away.
pub const PREFETCH_CAP: usize = 12;

impl Prefetch {
    fn queue(&self) -> MutexGuard<'_, std::collections::VecDeque<String>> {
        self.waiting
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    /// Take a draining slot, if one is free. Up to `MAX_WARM_DRAINERS`
    /// drainers may run side by side; foreground demand preempts them.
    pub fn claim(&self) -> bool {
        let mut current = self.drainers.load(Ordering::SeqCst);
        loop {
            if current >= MAX_WARM_DRAINERS {
                return false;
            }
            match self.drainers.compare_exchange_weak(
                current,
                current + 1,
                Ordering::SeqCst,
                Ordering::SeqCst,
            ) {
                Ok(_) => return true,
                Err(next) => current = next,
            }
        }
    }

    pub fn release(&self) {
        self.drainers.fetch_sub(1, Ordering::SeqCst);
    }

    /// Add these ids to the back, ignoring the ones already waiting.
    pub fn push(&self, ids: &[String]) {
        let mut waiting = self.queue();
        for id in ids {
            if id.is_empty() || waiting.iter().any(|waiting| waiting == id) {
                continue;
            }
            waiting.push_back(id.clone());
        }
        while waiting.len() > PREFETCH_CAP {
            waiting.pop_front();
        }
    }

    /// Put one back at the front, for when now is the wrong moment to ask.
    pub fn requeue(&self, id: &str) {
        let mut waiting = self.queue();
        if !waiting.iter().any(|waiting| waiting == id) {
            waiting.push_front(id.to_string());
        }
    }

    pub fn next(&self) -> Option<String> {
        self.queue().pop_front()
    }

    pub fn len(&self) -> usize {
        self.queue().len()
    }

    pub fn is_empty(&self) -> bool {
        self.len() == 0
    }
}

/// Bounds how many yt-dlp extractions run at the same moment, whoever asked.
///
/// Clicking through the feed fast used to spawn a fresh yt-dlp per click —
/// each one running to completion for a video the viewer had already left —
/// until several CPU-hungry processes fought over the machine and the window
/// stopped answering. Two at a time is plenty: an extraction is mostly
/// network-bound, and the third in line waits a few seconds at worst.
pub struct ExtractGovernor {
    running: Mutex<usize>,
    free: Condvar,
    max: usize,
}

pub struct ExtractPermit<'a> {
    governor: &'a ExtractGovernor,
}

impl ExtractGovernor {
    pub fn new(max: usize) -> Self {
        Self {
            running: Mutex::new(0),
            free: Condvar::new(),
            max: max.max(1),
        }
    }

    /// Block until a slot is free, then take it. The permit releases the slot
    /// on drop — including when the holder unwinds.
    pub fn acquire(&self) -> ExtractPermit<'_> {
        let mut running = self.running.lock().unwrap_or_else(|p| p.into_inner());
        while *running >= self.max {
            running = self.free.wait(running).unwrap_or_else(|p| p.into_inner());
        }
        *running += 1;
        ExtractPermit { governor: self }
    }

    fn release(&self) {
        let mut running = self.running.lock().unwrap_or_else(|p| p.into_inner());
        *running = running.saturating_sub(1);
        self.free.notify_one();
    }
}

impl Drop for ExtractPermit<'_> {
    fn drop(&mut self) {
        self.governor.release();
    }
}

/// Per-video "stop looking, they left" flags shared between the cleanup
/// command and the running extraction.
///
/// The player asks to cancel the moment the viewer picks another video;
/// the extraction's poll loop sees the flag and kills yt-dlp within a tick
/// instead of letting it run (and burn) to the 45 s deadline. Flags are
/// created by the run that needs one and removed when it finishes, so a
/// later click on the same video always starts with a clean false.
#[derive(Default)]
pub struct CancelRegistry {
    flags: Mutex<HashMap<String, Arc<AtomicBool>>>,
}

impl CancelRegistry {
    pub fn new() -> Self {
        Self::default()
    }

    /// The flag for `id`, created unset on first use. The caller keeps the
    /// `Arc` for the whole run; `clear` later removes only that same flag.
    pub fn flag_for(&self, id: &str) -> Arc<AtomicBool> {
        let mut flags = self.flags.lock().unwrap_or_else(|p| p.into_inner());
        Arc::clone(flags.entry(id.to_string()).or_default())
    }

    /// Ask a running extraction to stop. Unknown or finished videos are a
    /// no-op: cancelling nothing must never poison the next visit.
    pub fn cancel(&self, id: &str) {
        let flags = self.flags.lock().unwrap_or_else(|p| p.into_inner());
        if let Some(flag) = flags.get(id) {
            flag.store(true, Ordering::SeqCst);
        }
    }

    /// Remove `id`'s flag after its run — but only if it is still the flag
    /// that run created. A newer run for the same video owns its own flag by
    /// then and must not lose it to a slow predecessor's cleanup.
    pub fn clear(&self, id: &str, flag: &Arc<AtomicBool>) {
        let mut flags = self.flags.lock().unwrap_or_else(|p| p.into_inner());
        let ours = flags.get(id).map(|current| Arc::ptr_eq(current, flag)).unwrap_or(false);
        if ours {
            flags.remove(id);
        }
    }
}

/// Which videos the viewer is *personally* waiting on right now, and which of
/// those are merely queued behind the governor.
///
/// Background warm-ups run two at a time so a fresh page is ready quickly,
/// but a click must never wait behind them: a foreground leader that reaches
/// the governor marks itself blocked, and the warm-up watcher for any other
/// video then cancels its own run so the slot frees within a tick
/// (`preempts`). A click on the very video being warmed is the exception —
/// it shares the warm-up's run as a follower and must not cancel it.
#[derive(Default)]
pub struct ForegroundRegistry {
    /// Foreground callers per video (qualities + playUrl + subtitles ask
    /// together, so this counts, not flags).
    waiting: Mutex<HashMap<String, usize>>,
    /// Foreground leaders queued on the extraction governor.
    blocked: Mutex<HashSet<String>>,
    /// The most recent foreground video and when it asked. A cache-hit click
    /// registers and unregisters within a blink — invisible to a watcher
    /// polling for live demand — but its first frames still have to start
    /// up, uncontended, for a moment afterwards.
    last_foreground: Mutex<(String, u64)>,
}

impl ForegroundRegistry {
    pub fn new() -> Self {
        Self::default()
    }

    fn lock_waiting(&self) -> MutexGuard<'_, HashMap<String, usize>> {
        self.waiting
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    /// A foreground caller started waiting on `id`.
    pub fn begin(&self, id: &str) {
        *self.lock_waiting().entry(id.to_string()).or_default() += 1;
        let mut last = self
            .last_foreground
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        *last = (id.to_string(), crate::stream_cache::now_ms());
    }

    /// A foreground caller stopped waiting on `id`. Extra ends are harmless.
    pub fn end(&self, id: &str) {
        let mut waiting = self.lock_waiting();
        match waiting.get_mut(id) {
            Some(count) if *count > 1 => *count -= 1,
            Some(_) => {
                waiting.remove(id);
            }
            None => {}
        }
    }

    /// The foreground leader for `id` is queued on the governor.
    pub fn mark_blocked(&self, id: &str) {
        self.blocked
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .insert(id.to_string());
    }

    pub fn clear_blocked(&self, id: &str) {
        self.blocked
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .remove(id);
    }

    /// True while anyone in the foreground waits on a video other than `id`.
    pub fn has_foreground_excluding(&self, id: &str) -> bool {
        self.lock_waiting().keys().any(|waiting| waiting != id)
    }

    /// Should a background warm of `warm_id` stop for a foreground
    /// extraction queued on the governor? Only demand for a *different*
    /// video counts: demand for the warmed video itself shares this run.
    pub fn preempts(&self, warm_id: &str) -> bool {
        self.blocked
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .iter()
            .any(|blocked| blocked != warm_id)
    }

    /// Foreground demand for a video other than `id`: someone waiting right
    /// now, or someone who asked within `window_ms` — a cache-hit click is
    /// gone from `waiting` in a blink, but its playback startup still needs
    /// the machine to itself for a moment. Background warm-ups (and their
    /// preemption watchers) ask this before starting and while running, so
    /// a click starts on an idle machine whether the ladder was cached,
    /// shared, or had to be queued for.
    pub fn demand_excluding(&self, id: &str, now_ms: u64, window_ms: u64) -> bool {
        if self.preempts(id) || self.has_foreground_excluding(id) {
            return true;
        }
        let last = self
            .last_foreground
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        !last.0.is_empty()
            && last.0 != id
            && now_ms.saturating_sub(last.1) < window_ms
    }

    /// Foreground demand of any kind, for any video — including the one a
    /// background download would serve. Media prefetch asks this (unlike
    /// warm-ups, which may legitimately run for the very video being
    /// clicked): while the viewer waits on anything at all, background
    /// downloads only compete with their first segments.
    pub fn any_demand(&self, now_ms: u64, window_ms: u64) -> bool {
        if !self.lock_waiting().is_empty()
            || !self
                .blocked
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner())
                .is_empty()
        {
            return true;
        }
        let last = self
            .last_foreground
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        !last.0.is_empty() && now_ms.saturating_sub(last.1) < window_ms
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicUsize, Ordering};
    use std::time::Duration;

    #[test]
    fn any_demand_sees_waiting_blocked_and_recent_foreground() {
        let registry = ForegroundRegistry::new();
        let now = crate::stream_cache::now_ms();
        assert!(!registry.any_demand(now, 2_500));
        // Someone waiting — even briefly — counts, then stops counting.
        registry.begin("abc");
        assert!(registry.any_demand(now, 2_500));
        registry.end("abc");
        // Just ended: the recent-foreground window still counts...
        assert!(registry.any_demand(now + 1_000, 2_500));
        // ...and stops counting once the window passes.
        assert!(!registry.any_demand(now + 10_000, 2_500));
        // A blocked leader counts even with nobody actively waiting.
        registry.mark_blocked("xyz");
        assert!(registry.any_demand(now + 10_000, 2_500));
        registry.clear_blocked("xyz");
        assert!(!registry.any_demand(now + 10_000, 2_500));
    }

    #[test]
    fn concurrent_callers_share_one_run() {
        let flights: SingleFlight<u32> = SingleFlight::new();
        let runs = Arc::new(AtomicUsize::new(0));
        let answers = std::thread::scope(|scope| {
            let handles: Vec<_> = (0..6)
                .map(|_| {
                    let flights = &flights;
                    let runs = Arc::clone(&runs);
                    scope.spawn(move || {
                        flights.run("abc123", || {
                            runs.fetch_add(1, Ordering::SeqCst);
                            // Long enough that every other thread is definitely
                            // waiting on this one.
                            std::thread::sleep(Duration::from_millis(150));
                            Ok(7)
                        })
                    })
                })
                .collect();
            handles
                .into_iter()
                .map(|h| h.join().unwrap().unwrap())
                .collect::<Vec<u32>>()
        });
        assert_eq!(answers, vec![7; 6]);
        assert_eq!(
            runs.load(Ordering::SeqCst),
            1,
            "yt-dlp would have run six times"
        );
        assert!(!flights.is_running("abc123"), "the slot is released");
    }

    #[test]
    fn different_videos_do_not_queue_behind_each_other() {
        let flights: SingleFlight<String> = SingleFlight::new();
        let runs = Arc::new(AtomicUsize::new(0));
        let mut got = std::thread::scope(|scope| {
            let handles: Vec<_> = ["one", "two", "three"]
                .into_iter()
                .map(|id| {
                    let flights = &flights;
                    let runs = Arc::clone(&runs);
                    scope.spawn(move || {
                        flights.run(id, || {
                            runs.fetch_add(1, Ordering::SeqCst);
                            Ok(id.to_string())
                        })
                    })
                })
                .collect();
            handles
                .into_iter()
                .map(|h| h.join().unwrap().unwrap())
                .collect::<Vec<String>>()
        });
        got.sort();
        assert_eq!(got, vec!["one".to_string(), "three".to_string(), "two".to_string()]);
        assert_eq!(runs.load(Ordering::SeqCst), 3);
    }

    #[test]
    fn a_failed_run_is_shared_and_a_later_call_can_retry() {
        let flights: SingleFlight<u32> = SingleFlight::new();
        let runs = Arc::new(AtomicUsize::new(0));
        let errors = std::thread::scope(|scope| {
            let handles: Vec<_> = (0..3)
                .map(|_| {
                    let flights = &flights;
                    let runs = Arc::clone(&runs);
                    scope.spawn(move || {
                        flights.run("broken", || {
                            runs.fetch_add(1, Ordering::SeqCst);
                            std::thread::sleep(Duration::from_millis(80));
                            Err("Video unavailable".to_string())
                        })
                    })
                })
                .collect();
            handles
                .into_iter()
                .map(|h| h.join().unwrap().unwrap_err())
                .collect::<Vec<String>>()
        });
        assert!(errors.iter().all(|e| e == "Video unavailable"));
        assert_eq!(runs.load(Ordering::SeqCst), 1);

        // The slot is gone, so the next attempt actually runs again.
        let again = flights.run("broken", || Ok(1));
        assert_eq!(again, Ok(1));
        assert_eq!(runs.load(Ordering::SeqCst), 1);
    }

    #[test]
    fn a_panicking_producer_releases_the_waiters_and_the_key() {
        // Nobody may be left waiting on a leader that died mid-extraction.
        let flights: SingleFlight<u32> = SingleFlight::new();
        let crashed = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            flights.run("boom", || -> Result<u32, String> { panic!("yt-dlp died") })
        }));
        assert!(crashed.is_err());
        assert!(!flights.is_running("boom"));
        assert_eq!(flights.run("boom", || Ok(3)), Ok(3));
    }

    #[test]
    fn misses_expire_and_clear() {
        let misses = MissCache::new();
        misses.remember("v1", 1_000);
        assert!(misses.held("v1", 1_500, 60_000));
        assert!(!misses.held("v1", 62_000, 60_000));
        assert!(!misses.held("never-tried", 1_500, 60_000));
        misses.remember("v1", 1_000);
        misses.forget("v1");
        assert!(!misses.held("v1", 1_500, 60_000));
    }

    fn ids(list: &[&str]) -> Vec<String> {
        list.iter().map(|id| id.to_string()).collect()
    }

    #[test]
    fn the_warm_up_queue_asks_for_each_video_once() {
        let warm = Prefetch::default();
        warm.push(&ids(&["a", "b", "a", ""]));
        assert_eq!(warm.len(), 2, "an empty id is not a video");
        warm.push(&ids(&["b", "c"]));
        assert_eq!(warm.len(), 3);
        assert_eq!(warm.next().as_deref(), Some("a"));
        assert_eq!(warm.next().as_deref(), Some("b"));
        assert_eq!(warm.next().as_deref(), Some("c"));
        assert_eq!(warm.next(), None);
        assert!(warm.is_empty());
    }

    #[test]
    fn a_queue_that_overflows_drops_the_page_that_scrolled_away() {
        let warm = Prefetch::default();
        let many: Vec<String> = (0..PREFETCH_CAP + 5)
            .map(|i| format!("v{i}"))
            .collect();
        warm.push(&many);
        assert_eq!(warm.len(), PREFETCH_CAP);
        // The newest push is the screen the viewer is actually looking at.
        assert_eq!(warm.next().as_deref(), Some("v5"));
        warm.requeue("v5");
        assert_eq!(warm.next().as_deref(), Some("v5"));
        // A video that is still waiting is not put in the queue twice.
        warm.requeue("v6");
        assert_eq!(warm.len(), PREFETCH_CAP - 1, "requeue does not duplicate");
    }

    #[test]
    fn at_most_two_drainers_at_a_time() {
        // Two drainers match the governor's ceiling, so an idle page warms at
        // twice the pace; a third would only queue on the governor anyway.
        let warm = Prefetch::default();
        assert!(warm.claim(), "the first caller starts a worker");
        assert!(warm.claim(), "a second slot runs beside it");
        assert!(!warm.claim(), "but never more than the ceiling");
        warm.release();
        assert!(warm.claim(), "a released slot can be claimed again");
        warm.release();
        warm.release();
        assert!(warm.claim());
    }

    #[test]
    fn foreground_demand_counts_callers_and_ignores_extra_ends() {
        let registry = ForegroundRegistry::new();
        assert!(!registry.has_foreground_excluding("a"));
        // qualities + playUrl + subtitles ask for the same video together.
        registry.begin("a");
        registry.begin("a");
        registry.begin("b");
        assert!(registry.has_foreground_excluding("a"), "b waits too");
        assert!(registry.has_foreground_excluding("b"), "a waits too");
        registry.end("a");
        assert!(registry.has_foreground_excluding("b"), "one caller remains on a");
        registry.end("a");
        assert!(!registry.has_foreground_excluding("b"));
        // Ending a video nobody began on must not panic or corrupt the count.
        registry.end("a");
        registry.begin("a");
        assert!(registry.has_foreground_excluding("b"));
    }

    #[test]
    fn a_queued_foreground_extraction_preempts_other_warm_ups_only() {
        let registry = ForegroundRegistry::new();
        assert!(!registry.preempts("warm-a"), "nobody is waiting");
        // A click on the warmed video itself shares the run: never cancel it.
        registry.mark_blocked("warm-a");
        assert!(!registry.preempts("warm-a"));
        assert!(registry.preempts("warm-b"), "warm-b yields to the click");
        registry.clear_blocked("warm-a");
        assert!(!registry.preempts("warm-b"), "the slot was freed");
        // A foreground video merely being resolved (not queued) preempts
        // nothing *specifically* — it already has a slot.
        registry.begin("click");
        assert!(!registry.preempts("warm-b"));
    }

    #[test]
    fn recent_foreground_demand_still_counts_after_the_caller_left() {
        // A cache-hit click registers and unregisters almost instantly; the
        // warm-up watcher must still see it, or its yt-dlp runs straight
        // through the new video's first frames (measured: a cached click
        // took 5.5 s to first frame with warm-ups running, 1.5 s without).
        let registry = ForegroundRegistry::new();
        {
            let mut last = registry
                .last_foreground
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            *last = ("clicked".to_string(), 1_000);
        }
        assert!(
            registry.demand_excluding("warm-a", 2_000, 2_500),
            "the click is still starting up"
        );
        assert!(
            !registry.demand_excluding("clicked", 2_000, 2_500),
            "its own warm-up (shared run) is not competition"
        );
        assert!(
            !registry.demand_excluding("warm-a", 4_000, 2_500),
            "the quiet window has passed"
        );
        // Live demand counts regardless of the clock.
        registry.begin("live-click");
        assert!(registry.demand_excluding("warm-a", 10_000_000, 2_500));
    }

    #[test]
    fn a_run_in_flight_is_visible_to_the_warm_up_queue() {
        // The background warm-up asks this before starting anything: joining a
        // run the viewer is already waiting for is fine, starting a second one
        // beside it is what made a click slower than not warming at all.
        use std::sync::mpsc::channel;
        let flights: SingleFlight<u32> = SingleFlight::new();
        let (started_tx, started_rx) = channel::<()>();
        let (finish_tx, finish_rx) = channel::<()>();
        std::thread::scope(|scope| {
            let flights = &flights;
            let handle = scope.spawn(move || {
                flights.run("watching", || {
                    started_tx.send(()).unwrap();
                    finish_rx.recv().unwrap();
                    Ok(1)
                })
            });
            started_rx.recv().unwrap();
            assert_eq!(flights.active(), 1, "the viewer is waiting on this one");
            finish_tx.send(()).unwrap();
            assert_eq!(handle.join().unwrap().unwrap(), 1);
            assert_eq!(flights.active(), 0, "released as soon as it is over");
        });
    }

    #[test]
    fn the_governor_never_runs_more_than_its_maximum() {
        // Panic-clicking used to put one yt-dlp per click on the machine. The
        // governor is the ceiling: six askers, never more than two inside.
        let governor = ExtractGovernor::new(2);
        let inside = Arc::new(AtomicUsize::new(0));
        let peak = Arc::new(AtomicUsize::new(0));
        std::thread::scope(|scope| {
            let handles: Vec<_> = (0..6)
                .map(|_| {
                    let governor = &governor;
                    let inside = Arc::clone(&inside);
                    let peak = Arc::clone(&peak);
                    scope.spawn(move || {
                        let _permit = governor.acquire();
                        let now = inside.fetch_add(1, Ordering::SeqCst) + 1;
                        peak.fetch_max(now, Ordering::SeqCst);
                        std::thread::sleep(Duration::from_millis(90));
                        inside.fetch_sub(1, Ordering::SeqCst);
                    })
                })
                .collect();
            for handle in handles {
                handle.join().unwrap();
            }
        });
        assert_eq!(inside.load(Ordering::SeqCst), 0, "every permit came back");
        assert!(peak.load(Ordering::SeqCst) <= 2, "never above the ceiling");
        assert_eq!(peak.load(Ordering::SeqCst), 2, "and the ceiling is actually reached");
    }

    #[test]
    fn a_dropped_permit_frees_its_slot_even_on_unwind() {
        let governor = ExtractGovernor::new(1);
        let crashed = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            let _permit = governor.acquire();
            panic!("extraction died");
        }));
        assert!(crashed.is_err());
        // Unwind dropped the permit: the next acquire must not block forever.
        let permit = governor.acquire();
        drop(permit);
        let permit = governor.acquire();
        drop(permit);
    }

    #[test]
    fn cancel_flags_are_per_video_and_clear_only_their_own() {
        let registry = CancelRegistry::new();
        // Cancelling a video nobody is resolving changes nothing.
        registry.cancel("never-started");
        let red = registry.flag_for("red");
        let blue = registry.flag_for("blue");
        assert!(!red.load(Ordering::SeqCst));
        registry.cancel("red");
        assert!(red.load(Ordering::SeqCst), "the asked-about video stops");
        assert!(!blue.load(Ordering::SeqCst), "other videos keep going");
        // The run that owns the flag clears it; the next click starts fresh.
        registry.clear("red", &red);
        let red_again = registry.flag_for("red");
        assert!(!red_again.load(Ordering::SeqCst));
        // A slow predecessor clearing late must not steal the new run's flag.
        registry.clear("red", &red);
        assert!(Arc::ptr_eq(&registry.flag_for("red"), &red_again));
    }
}
