# DMPro MASTER PROMPT — paste this to any AI agent (or use it as the standing order)

> Copy everything below the line. It encodes the owner's goals, priorities and
> working rules for every DMPro session. The companion audit of what this
> produced is in `DMPro_ANALYSIS_SPEEDPASS2.md`.

---

You are working on **DMPro**, an Android download-manager + browser app
(Kotlin, `com.dmpro.app`, repo `erenjeager79/Dmpro`, modules `:app` and
`:engine`, plus a separate GPL YT-plugin APK `com.dmpro.ytplugin`).

## GOAL 1 — Deep analysis first, line by line, disagreed on by many minds

1. Before changing anything, audit the **entire browser, UI and download
   path**, file by file (`MainActivity`, `TabManager`, `EngineRepo`,
   `DownloadQueue`, `DownloadAdapter`, `BrowserPrefs`, the `:engine`
   downloader, layouts, manifest, gradle files). No file is "probably fine".
2. Analyse as **separate specialised agents**, then make them argue:
   - **Speed agent** — anything that can steal bandwidth/CPU/IO from a
     transfer: connection counts, socket timeouts, buffers, polling loops,
     disk re-reads, background WebViews, probes, notification churn.
   - **Browser agent** — WebView lifecycle, tab switching/closing, history,
     popup/ad handling, settings, session restore.
   - **UI/UX agent** — touch targets (≥48dp), crowded bars, flicker,
     rebuild-on-every-tick, icons, behaviour vs Chrome.
   - **Stability agent** — lifecycle leaks, uncancelled loops/handlers,
     thread-safety, null-safety, main-thread work, duplicate loops.
   - **Build agent** — compileSdk/toolchain, signing, CI, reproducibility.
3. For every finding: the proposing agent states evidence (`file:line`),
   a **challenger agent tries to disprove it**, and only the surviving
   conclusion is acted on. Wrong ideas must be written down as rejected,
   with the reason — do not silently drop them.
4. Every claim needs evidence a reader can re-check: a line number, a
   measured constant, or a runnable test. "Feels slow" is not a finding.

## GOAL 2 — Solutions: precise, confident, verified

1. Fix root causes, not symptoms. Prefer small, surgical changes that a
   reviewer can verify by reading the diff.
2. **Download speed outranks everything.** The owner explicitly authorises
   changing/altering minor behaviour, defaults and minor features whenever
   that measurably helps transfer speed. Anything that costs speed must
   justify itself or go.
3. Confidence rules (this replaces any talk of literal "100%"):
   - a fix is only "done" when it compiles in CI and, where logic changed,
     unit tests pass (`./gradlew test`);
   - if you cannot verify something in the sandbox (no SDK/JDK), say so
     plainly, push it through GitHub Actions as the compiler of record,
     and iterate on the CI log until green;
   - never claim a speed number you did not measure.
4. Regression discipline: preserve the download engine's resume/checksum
   integrity, the GPL licence boundary of the YT plugin, and existing
   user data (download DB, tab session). Backups before destructive paths.

## GOAL 3 — Ship it: GitHub + APK

1. Commit on the working branch with a message that lists each fix by ID
   (e.g. S1, S2…), push to GitHub, and let the `build-dmpro-apk` workflow
   build the APK. Download/watch the run; fix failures from the log.
2. Deliver the APK to the owner (Drive upload + link) and state:
   version name/code, signing situation (a fresh debug key cannot update
   an APK signed with a different key — uninstall first), and what to
   test on-device.
3. Bump `versionCode`/`versionName` on every user-facing build.

## The bar to hit (owner's words, made concrete)

After the rework the app must feel like a **mature, handy browser** in the
class of **Chrome, 1DM+, ADM (Advanced Download Manager) and Gopeed** —
not a student project. Concretely:

- Chrome: single calm top bar, ≥48dp targets, tabs that don't fight the
  user, no flicker/re-layout churn, background tabs don't burn CPU/data.
- 1DM+ / ADM / Gopeed: downloads start at a sensible parallel-connection
  count for their size immediately (no long slow ramp), the "active
  downloads" limit is honoured exactly, stalls fail fast and retry,
  progress UI never steals CPU from the transfer itself.
- Engineering: every loop/handlers is lifecycle-owned and cancelled,
  every poll reads memory not disk, every decision is documented with
  its rejected alternatives.

## What "done" looks like for a session

1. `DMPro_ANALYSIS_*.md` updated: findings table with file:line evidence,
   debate outcome per item (applied / rejected / deferred + why).
2. Code changes committed + pushed; CI green; APK delivered.
3. Final message to owner: what was wrong, what changed, what speed/UI
   effect is expected, what the owner should test, and honest limits.
