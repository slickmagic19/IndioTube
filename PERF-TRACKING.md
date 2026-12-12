# Performance & reliability tracking

Every speed/reliability change lands here with its before/after measurement
and test results, so a regression is visible instead of vibes. Keep entries
append-only; newest first.

## 2026-12-11 — Follow-up: "Playback was blocked" error over playing video

**Report (user screenshot):** a slow load ends with a full-frame
"Playback was blocked — click to start." / Retry overlay, while the video
is audibly/visibly playing behind it (clock at 0:03, pause icon showing).

**Root cause:** `togglePlay` treated *every* `play()` rejection as
policy-blocked and set a sticky error string. Play requests race each
other (MSE session start, split-stream starter, seek/quality resumes,
pause/load interruptions): an `AbortError` from an interrupted request
can settle *after* another path has the element running, and neither
`onPlay` nor `onPlaying` ever cleared the error. The same race also left
a genuinely policy-refused MSE start spinning forever (`loading` only
cleared on a `playing` event that never came).

**Fix (`player/playStartLogic.ts`, wired through `Player.tsx` + `mse.ts`):**
- [x] Rejections are classified against the element's **live** state at
      settle time: already-playing ⇒ stale (ignore); `AbortError` ⇒
      interrupted (never shown as blocked); `NotAllowedError` ⇒ blocked.
- [x] One muted retry after a policy refusal, previous `muted` restored;
      only a second refusal surfaces the click-to-start state.
- [x] Blocked is its own state (not a stream error): its Retry re-issues
      the play directly — no pointless re-extraction. Genuine play
      failures go to the bounded `recoverStream` ladder.
- [x] Attempt tokens (video id + monotonic counter, bumped on pause,
      source swap and video change) make superseded attempts inert.
- [x] `onPlay`/`onPlaying` clear error + blocked; the overlay additionally
      cannot render while playing or in PiP (`shouldShowPlayerError`).
- [x] MSE autoplay refusal drops the loading overlay once a frame is
      ready, so the normal click-to-play control appears.
- [x] All direct `video.play()` call sites now go through the shared
      wrapper (toggle, seek resume, split start, quality switch, PiP).

**Verification (rebuilt release, in-page probes via CDP):**
- Normal cached click: playing in 1562 ms, no overlay.
- Simulated stale race (first `play()` held pending, playback started by
  another path, then the first rejects `AbortError`): video advancing,
  **no** blocked overlay.
- Simulated genuine block (`play()` always rejects `NotAllowedError`):
  accurate blocked overlay + Retry appears; Retry after unpatching starts
  playback in ~1 s with no re-extraction, overlay gone.
- Session log: 0 panics, 0×`10060`. Final screenshot: clean playback,
  populated Up next, no overlay.
- Suites: TS **238/238** (15 new `playStartLogic` tests), Rust core
  **94/94**, shell **118 + 1 ignored**, `tsc --noEmit` clean. Android
  unchanged (its player errors are transient toasts, never an overlay).

## 2026-11-12 — Incident: warming surge throttles YouTube, watch page errors

**Report (user screenshot):** watch page shows "Couldn't open this video /
Couldn't reach YouTube. Check your connection and try again." Videos feel
slower despite warming. App process was closed by the user afterwards (log
ends mid-retry; no panic lines).

**Log evidence (indiotube-warm-v6.log tail):**
- Repeated `os error 10060` (connect timeout: host did not respond) on
  InnerTube requests, retrying 1/3 → 2/3 — YouTube dropping/throttling
  connections from this IP under sustained parallel load.
- Extractions inflated: `ladder … ok in 8.6s`, `11.1s` (healthy floor ~4.6s).
- Dozens of `ladder … from the saved cache` + `warmed … in the background`
  (every cached-ladder warm re-runs `prefetch_starts`; windows evicted from
  the 64 MB proxy cache are re-downloaded).

**Root causes identified (code-verified):**
1. `prefetch_starts` (desktop commands.rs) runs after every background
   ladder — including cache hits — with **no foreground check**. Downloads
   (6 MB video + 2 MB audio, ≤4 concurrent across 2 drainers) compete with
   the click's first segments. The extraction watcher cancels running
   yt-dlp for a click but does not cover the prefetch phase.
2. `watch()` / `search()` InnerTube calls never register foreground demand,
   so both warm drainers keep extracting through the watch-page load —
   CPU + connection contention at the worst moment.
3. Warm volume after Goal 7: feed IO + search IO/hover/page + related
   IO/paint — queue (cap 12) is permanently full while browsing; sustained
   yt-dlp + gather load is what trips YouTube's throttling (10060s).
4. Gather: 24 channel workers (measured no better than 16, more pressure)
   and the detached race thread spawns on *every* no-params home(), even
   when the browse wins and the result is discarded.
5. Watch page is all-or-nothing: `watch()` failing after retries replaces
   the whole page with an error, even though the video itself is playable
   from the clicked card's data. This is the user-visible "crash".

**Fixes landed:**
- [x] Foreground-aware `prefetch_starts`: `ForegroundRegistry::any_demand`
      (any in-flight foreground demand, or last one within 2.5 s) gates the
      drainers (`downloads_ok` also requires the warm queue ≤ 6); tracks
      download sequentially with a demand check between. New registry unit
      test covers demand + cooldown + expiry.
- [x] `watch`/`search` register `ForegroundGuard` for their InnerTube
      calls, so warming stands down during the watch-page load.
- [x] Gather workers 24 → 16 (no gain measured at 24; less connection
      pressure); detached race gather only when `params.is_none() && force`.
- [x] WatchScreen degrade-don't-fail: metadata load is retried
      (`withSearchRetry`, 3 attempts), then the page plays on from the
      clicked card's data with a slim banner + Retry details; silent
      background retries (3 s × n, max 4) recover title/related when the
      network returns. Player is never closed over a metadata failure.
- [x] Android parity: audit confirmed `WatchScreen.kt` already catches
      metadata failure without blocking playback (`catch` → comment chip
      only); no Android change needed.
- [x] Found during verification — stale-ladder clicks extracted TWICE:
      `refresh_entry_url` force-extracted per rejected track. Now the
      sibling track's just-refreshed cache entry is reused
      (`refreshed_url`); one extraction per stale click. Two new unit
      tests (reuse + live-ladder refusal).

**Baselines measured on v0.1.49 + Goal-7 build (v6 binary):**
- home({force:true}): 6020 ms → ~4500 ms (channels leg dominates; deadline 2.5 s + in-flight tail)
- Search-row click→playing: 16660 ms → 1066–1189 ms (warmed)
- Related row #5 click→playing: cold → 316–317 ms (warmed)
- Goal-7 test suites: TS 223/223, Rust 94+115, Android 341/343
  (2 LiveNetworkTest failures proven pre-existing on clean HEAD via stash)

**Re-measurement after fixes (fixed build, same machine/network):**
- Forced metadata failure (patched `window.indio.watch` to reject):
  video kept playing, slim banner shown, no error page; after restoring
  the real command the background retry recovered title + 20 related.
- Stale-ladder click (8 expired URLs, both tracks): **7494 ms** to first
  frame with exactly ONE 6.0 s refresh extraction (pre-fix pattern:
  23680 ms, two extractions). Both 403s served by the shared run.
- Rapid-click barrage (fresh cards each time): 262 ms / 1187 ms /
  6772 ms / 9332 ms — all reached playing, 0 panics, **0×10060** in the
  whole session log (incident session had repeated 10060 + 8.6–11.1 s
  extractions).
- Home refresh ({force:true}): 4794 ms at 16 workers (vs 4500 ms at 24;
  inside network variance, with far less connection pressure).
- Test suites after fixes: TS 223/223 · Rust core 94/94 · shell
  118 passed + 1 ignored (includes 3 new tests: `any_demand_*`,
  `refreshed_url_*` ×2). Android unchanged this round (audit only).
- Known remaining variance: cold (unwarmed, uncached) clicks are bounded
  by YouTube's extraction response (healthy floor ~4.6 s; throttled
  periods 7–11 s). Everything the app controls — queueing, contention,
  duplicate work, failure handling — is now off that path.

## Goal 10 — bounded watch-page metadata (no more endless skeletons)

The watch page's metadata payload (title row, description, Up-next rail)
comes from a different host path than the video, so under throttling the
video started instantly while the page skeleton stood by for minutes:
the renderer's 3 attempts × the transport's 3 attempts × quiet retries,
each on an 8 s connect budget, multiplied one dead host into a multi-
minute wait — and the error banner sat below the skeleton/fold.

Fixes:
- `watchMetaLogic.runWatchMetaLoop`: strictly sequential attempts (never
  two in flight), capped exponential backoff (1 s → 15 s), and a 9 s
  display deadline. Failure or deadline flips the page to a degraded real
  layout built from the clicked card (title, channel, counts, working
  Like/Save/Download, player untouched) with `.meta-pending` panels and a
  Retry that restarts the loop — while retries continue in the background
  and swap in the full layout on success. Manual Retry refuses to start
  a second attempt while one is in flight.
- Rust API agent split from the proxy agent: InnerTube JSON now gets a
  4 s connect / 12 s read budget (was 8 s / 30 s), so one dead attempt
  resolves in ≤ ~12 s worst case instead of ~24 s, and the full transport
  retry set in ≤ ~24 s instead of ~72 s. Media proxy budgets unchanged.

**Re-measurement (fixed build, same machine/network):**
- Hanging metadata (synthetic 12 s stall): degraded layout at 9046 ms,
  video playing throughout (t=8.7 s at flip), full recovery (description
  + 20 related) at 14610 ms after the attempt settled and backoff fired.
- Fast-reject metadata (10060): degraded panel in ~20 ms with the real
  error text; "Retry details" recovered full layout in ~2.1 s, 0 page
  exceptions.
- Live fire: the first cold click hit genuine throttling ("Couldn't
  reach YouTube") — video playing in 1881 ms, degraded layout with real
  card data inside the deadline, silent retries running, 0 panics.
- Test suites: TS 246/246 (8 new `watchMetaLogic` tests) · Rust core
  94/94 · shell 119 passed + 1 ignored (1 new timeout-budget test) ·
  `tsc` clean. Android unchanged (its metadata failure was already
  non-blocking).

## Goal 11 — Goal-10 parity on Android, then v0.1.50 / 0.1.39 release

Android's watch metadata was fetched exactly once and failures silently
swallowed: a throttled `watch` call left the Up-next rail permanently
empty and the description absent until the page was reopened, on a shared
client with a 15 s connect budget. Parity with the desktop fix:

- `WatchMetaLogic.runMetaLoop` (same policy as desktop): sequential
  attempts, capped backoff (1 s → 15 s), 9 s display deadline; failure or
  deadline shows `MetaPendingPanel`s (details + recommendations) with a
  Retry that refuses to double an in-flight attempt, while the loop keeps
  retrying and swaps in the full rail/description on success. Comments
  header no longer claims "turned off" while metadata is merely pending.
- Dedicated `apiHttp` for InnerTube with `ApiTimeouts` budgets (4 s
  connect / 12 s read, pinned by test); downloads, SponsorBlock, sync,
  stream resolving and media playback keep the patient shared client.

**Verification:**
- New tests: `WatchMetaLogicTest` (8: backoff/cap, deadline-then-success,
  no duplicate attempts, cancel stops, cancel-is-not-failure) +
  `ApiTimeoutsTest` (1) — all pass.
- Full Android suite: 352 tests, 351 passed. The one failure
  (`LiveNetworkTest.qualityLaddersArePerVideo`) is pre-existing and
  unrelated: it failed identically in the pre-change baseline (2 live
  failures then; the other passed on re-run — live-network variance),
  and the test builds its own OkHttpClient (20 s/30 s), untouched by
  this change.
- Desktop suites re-run for the release: TS 246/246 · Rust core 94/94 ·
  shell 119 + 1 ignored · `tsc` clean.
- No emulator/device on this machine (`adb` absent): Android verified by
  unit tests + release build, not on-device UI. The Compose changes are
  additive (two panels + loop wiring) and compile against the same
  patterns the file already uses.

## Goal 12 — Android videos stuck "reconnecting" at Auto (v0.1.51 / 0.1.40)

Reported against 0.1.39 on a real device: most videos sat on a black
player looping through "Reconnecting…" while metadata/UI were fine.
Logcat root cause: `IOException: This video has no downloadable stream
without ads` from `StreamResolver.resolveBlocking` — YouTube now serves
no single-file (muxed) stream, only separate video+audio files, so the
plain-Auto URI (`qualities.auto == null`) could never resolve and the
error handler's reconnect loop ran forever. Manual quality picks worked
because they use the merged (video+audio) path. Corroborated by the
long-standing `LiveNetworkTest.qualityLaddersArePerVideo` premise
failure: live ladders now extract fine but `auto == null`.

Fix (URI-selection level, since one DataSource cannot merge):

- `VideoQualities.autoOption` — highest video-only rung; the rung Auto
  plays when no muxed file exists.
- `QualityUris.target(id, null, ladder)` falls back to the merged
  fallback URI when `auto == null` (was: always the muxed Auto URI).
- `playbackWarmStreams(null)` warms the merged pair in that case.
- `playsAutoStream` no longer answers "already Auto" unconditionally
  when `auto == null` — only the exact fallback rung counts (that
  unconditional true also silently skipped every default-quality swap).
- `PlaybackController.applyDefaultQuality` now runs for plain Auto too
  and swaps the item to the merged fallback when needed; `buildItems`
  opens a freshly tapped/start video on the ladder-aware URI.

**Verification (on device, TECNO KI5k, `adb install -r`):**
- Cold start, data cleared (plain Auto), search → tap → plays at Auto
  (quality button reads "Auto"), frames + captions rendering, 0
  playback errors in logcat; manual 720p merged playback also clean.
- New unit tests (4, muxedless ladder in `QualitySelectionTest`) pass;
  full Android suite 356 tests — sole failure was the pre-existing
  live premise test, updated to the muxedless reality (best stream =
  muxed file or fallback rung) and passing on re-run.
- Desktop unchanged apart from the version bump (0.1.51); Android
  0.1.40 (code 140).
