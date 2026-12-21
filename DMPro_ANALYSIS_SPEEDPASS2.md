# DMPro SpeedPass 2 — line-by-line audit, agent debate, and applied fixes

App: `com.dmpro.app` 3.9.7-phase4 (49) → **3.9.8-speedpass2 (50)**.
Method: five roles (Speed / Browser / UI-UX / Stability / Build) propose,
a challenger tries to kill each finding, only survivors were implemented.
The reusable standing order is `DMPro_MASTER_PROMPT.md`.

## Findings that were acted on

| ID | Evidence (file:line) | Finding | Debate → winner | Fix |
|---|---|---|---|---|
| S1 | `AdaptiveScheduler.kt:42` `initialN()=4`; `EngineRepo.kt:578,659`; `ConnectionPolicy.kt:14 initial()` **never called anywhere** | Every download starts at 4 connections regardless of size, then may only rise via the adaptive controller | Speed: "start at 32 like ADM". Stability: "32 TLS handshakes + server per-conn throttling can be slower". **Winner: size-based start, 16 max** — engine already falls back to 1 part when the server lacks Range support (`HttpDownloadJob.createPartsIfNotCreated`), so a high *preferred* count is safe | `ConnectionPolicy.initial()`: <4MB→2, <16MB→4, <64MB→8, <256MB→12, else 16. `AdaptiveScheduler.tick()` fast-path jumps straight to that count on first verified tick. `initialN()` 4→8 (unknown-size fallback), engine `defaultThreadCount` 4→8 |
| S2 | `AdaptiveSpeedController.kt` WINDOW 6000ms, COOLDOWN 12000ms, gain 1.10, remaining-time gate 12s | Each rung 4→8→12→16 costs ≥18s of measurement+cooldown → ~54s to reach full speed on big files | Speed: 1s windows. Stability: 1s windows oscillate on mobile jitter. **Winner: middle** | WINDOW 3000ms, COOLDOWN 4000ms, gain 1.05, remaining gate 5s. S1's fast-path makes this mostly a safety net now |
| S3 | `DownloadQueue.kt` `pump()`: `roomAvailable` computed **once before** the `while(true)` loop | Pump starts its first queued job, loops, and — `roomAvailable` still true — starts **every** queued download, ignoring `maxActive` (default 3). N parallel downloads split the pipe and each runs far below its potential | No challenger survived: code inspection is conclusive | Slots now re-counted per start (`slotsUsed` incremented per launch; loop stops at `maxActive`) |
| S4 | `EngineRepo.kt:166-174` connect 30s / read 60s / write 60s, pool 64 | A stalled connection wastes a part slot for a full minute; pool smaller than 3 downloads × 16 conns + browser | Stability: "30s read may abort cold origins". Speed: "engine retries parts; a dead slot is worse". **Winner: 15/30/30** | connect 15s, read 30s, write 30s; pool 64→128. No callTimeout (legit transfers are long) |
| S5 | `DownloadListFileStorage.getAll()` re-reads+re-parses **every** download JSON from disk; called by `MainActivity.render()` every 2s, `DownloadService` every 1s, `DownloadQueue.activeCount()` per pump | Constant flash IO + JSON CPU competing with download writes; worse the longer the history list | Build: "add a cache in the storage class, invalidated on every write through the same instance" — all writers go through that instance. **Winner: in-instance cache** | `DownloadListFileStorage` caches `getAll()`; `add/update/removeById` invalidate. Polls become memory reads |
| S6 | `DownloadService.kt` `onStartCommand` launches a new `while(true)` loop per call; scope never cancelled; notify every 1s | Every `startService()` (each download start) spawns another permanent 1Hz loop + DB poll | Stability challenger found no defence. **Winner: single-loop guard** | `@Volatile running` guard, scope cancelled in `onDestroy`, 2s interval, notify only when the count text changes |
| S7 | `MediaProbe.kt:28-29` 160 probes/tab, 768KB body reads, own OkHttp client | Sniffer GETs (up to ~120MB worst case/tab) compete with real downloads for the same radio | UX: "fewer probes = fewer detected media". Speed: manifests are KBs; 768KB is for junk bodies. **Winner: cap harder** | 64 probes/tab, 256KB max body |
| S8 | `SegmentedDownloadDestination.kt:132` assemble buffer = `DEFAULT_BUFFER_SIZE` (8KB) | Multi-GB HLS/DASH assembly copies at 8KB/read | No challenger | 256KB buffer |
| B1 | `TabManager.switchTab/detachActive` — no `webView.onPause()` anywhere in repo (grep: zero hits) | Background/detached tabs keep timers, animations and media alive: CPU, battery, and bandwidth stolen from downloads | Browser: "background audio would pause". Owner ruling: **speed wins**; Chrome-like tab discard behaviour is the model. **Winner: pause** | `switchTab` pauses previous/resumes new; `detachActive` pauses, `attachActive` resumes; `MainActivity.onPause/onResume` pause/resume the active tab |
| B2 | `MainActivity.refreshTabStrip()` removes+recreates every chip and re-scales every favicon on **every** `onStateChanged` (incl. progress) | Visible flicker/jank in the strip during loads | UI: full RecyclerView tabs is the Chrome answer but a bigger refactor. **Winner now: signature guard; RecyclerView strip deferred** | Rebuild only when (ids, titles, active, favicon presence) changed |
| B3 | `DownloadAdapter.submit()` → `notifyDataSetChanged()` every 2s poll; `render()` runs full list work even when the downloads panel is GONE | Whole-list rebind + parts-bar view recreation twice a second, also while browsing | Speed/UX agreed. Full DiffUtil/ListAdapter debated and **deferred** (drag-reorder + compile-risk without local SDK); **winner now: diff-lite** | `submit()`: same ids/order → `notifyItemChanged` only for rows whose data-class value changed; structure change → full notify. `render()`: skip adapter/chips/path work when panel hidden (speed strip still updates) |
| B4 | `activity_main.xml` all top-bar controls 42dp (mode toggle 38dp); `applyAdaptiveLayout` forces 40/46dp | Below the 48dp platform/Chrome minimum; mis-taps, "student app" feel | UX winner, Speed neutral | Top bar 48dp (compact-height 44dp in code); layout heights raised accordingly |
| B5 | `BrowserPrefs.adBlockOnFor/jsOnFor/protectionMode` hit SharedPreferences (+StringSet copy, lowercase, endsWith scan) **per WebView request** on IO threads | Hundreds of redundant prefs reads per page load delay resources | Stability: cache must invalidate on writes — setters are the only writers. **Winner: volatile in-memory cache** | Cached `adBlockOffHosts`, `jsOffHosts`, `protectionMode`; invalidated in their setters |
| B6 | `MainActivity` shield `tickShield()` local handler loop never cancelled; `suggestHandler` never cleared; `refreshBrowserChrome()` does `findViewById` per call | Handler retains Activity after destroy (one extra ≤2.5s cycle); repeated view lookups on every progress tick | **Winner: field-owned runnable + cache the view** | Runnable stored in a field, callbacks removed in `onDestroy`; refresh button view cached |
| M1 | `AndroidManifest.xml` no `android:icon` (system robot icon); `allowBackup=true` exports cookies/session/download DB to cloud backup | Unfinished-app look; stale DB restored onto a new device can resurrect dead downloads | Build: adaptive icon is safe at minSdk 26. **Winner: ship icon, backup off** | Adaptive launcher icon (amber/download glyph, round variant); `allowBackup=false` |
| M2 | `app/build.gradle.kts` version 49/3.9.7-phase4; `signing/debug.keystore` absent from repo (gitignored) | CI cannot sign; no reproducible APK | **Winner: GitHub Actions builds it** (generates the debug keystore in-runner; same passwords/alias the gradle file expects) | New `.github/workflows/build-dmpro-apk.yml`; version → 50 / 3.9.8-speedpass2 |

## Ideas debated and REJECTED (wrong, with reasons)

- **Auto-start at 32 connections.** Rejected: 32 TLS sessions + server-side
  per-connection throttling and mobile radio contention often net *slower*;
  16 auto + 32 manual (already offered) is the evidence-based ceiling.
- **Discard inactive WebViews (save URL, recreate on switch).** Deferred,
  not rejected forever: Chrome does this, but it loses scroll/form/page
  state — a behaviour change this size needs its own tested pass. B1's
  pause gets most of the CPU win with zero state loss.
- **Full DiffUtil/ListAdapter rewrite now.** Deferred: correct end-state,
  but drag-reorder interacts with list identity; diff-lite (B3) removes
  the churn with a fraction of the risk. No local Android SDK exists in
  the sandbox, so large refactors that can't be compile-checked locally
  are irresponsible; CI is the compiler of record.
- **readTimeout 10s.** Rejected: cold origins/CDNs legitimately take
  >10s to first byte; 30s frees dead slots without retry storms.
- **Mixed-content `NEVER` / cleartext off.** Rejected: half the sites
  users download from are http/mixed; breaking them costs more than the
  theoretical gain. Documented trade-off, unchanged.
- **Disabling MediaProbe while a download runs.** Deferred: needs
  cross-module state plumbing; S7's caps bound the cost meanwhile.

## Verification (honest limits)

- No JDK/Android SDK exists in this sandbox, so nothing here was compiled
  locally. Every edit was kept mechanically simple for that reason, and
  bracket-balance of every edited Kotlin file was checked against HEAD.
  (That check caught one real self-inflicted bug before push: a trailing
  comment in `AdaptiveSpeedController` had swallowed a `{`.)
- The `build-dmpro-apk` GitHub Actions workflow is the compiler of
  record. Results: run **50891431255** — BUILD SUCCESS (2m31s, first
  green compile of all changes above); run **50892666168** — BUILD
  SUCCESS + delivery step green. Earlier runs failed only on runner
  tooling (setup-android@v3 under Node 24; `sdkmanager` not on PATH),
  diagnosed via annotations and fixed by installing cmdline-tools with
  python3 only. The probe proved curl/unzip/java/keytool were present
  all along — `sdkmanager` was the only missing piece.
- APK: `DMPro-v3.9.8-speedpass2.apk`, 24,478,329 bytes, SHA256
  `c81178d5e7a4773e4d6f9f325e3e01b66910bf9571b4f8f1ab4ff4627870176f`
  (zip integrity verified, dex + manifest + new launcher icon present).
  Delivered to Google Drive:
  https://drive.google.com/file/d/1fkv4n6E-JZ7V3HcsPTb40SYnUWTr8ol-/view?usp=drivesdk
  CI commits the APK to `releases/` on the branch purely as a delivery
  channel (the sandbox cannot download Actions artifacts); it is removed
  from the branch tip in the cleanup commit that follows, per the repo's
  `*.apk` gitignore convention. The Actions artifact also remains on the
  run page for 90 days.
- On-device test script for the owner: (1) 500MB+ file on a Range-capable
  host — watch the row show 16 conns within seconds, not a minute;
  (2) queue 5 downloads with limit 3 — only 3 run;
  (3) download while browsing a heavy page in a second tab — tab pauses
  when you switch away/back (no reload);
  (4) rotate + background/foreground — no tab reload, no flicker storm;
  (5) pinch-zoom top-bar buttons are easy 48dp targets.
- Signing warning: CI generates a fresh debug keystore because the
  original `signing/debug.keystore` is gitignored/absent. This APK will
  **not** install over a previously-signed DMPro build — uninstall first
  (your download history in-app survives uninstall only if backed up;
  the files in Download/ are untouched by uninstall).
