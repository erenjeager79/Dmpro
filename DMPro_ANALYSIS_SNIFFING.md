# DMPro Media Sniffing — Analysis (SniffPass1)

Method: seven role-agents audited the sniffing subsystem line-by-line
(`MediaCapture.kt` 583 lines, `MediaProbe.kt` 441, `MediaSiteExtractor.kt`,
`TurboScripts.MEDIA_JS`, `TabManager` bridge/intercept paths, sheet UI in
`MainActivity.kt`, `EngineRepo` handoff, `DashMerge.kt`), a challenger tried
to disprove every finding, and a judge kept only survivors. Evidence anchors
are the owner's on-device screenshot (E1–E10 in `DMPro_MEDIA_SNIFFING_PROMPT.md`)
and Appendix A gaps A1–A14. SpeedPass1–3 behaviour (connection tiers, queue
slot fix, guarded/lazy startup) is untouched by design.

## Role verdicts (one line each)

- **JS-capture agent:** `MEDIA_JS` already runs inside the page with free
  `<video>` metadata (`duration`, `document.title`, `ytInitialPlayerResponse`)
  — none of it crosses the bridge today. `blob:` is dropped by design in
  every layer.
- **Network-observer agent:** budgets are already sane (64 probes/tab,
  256 KB body cap — SpeedPass2 S7). `MediaProbe` *already parses* HLS master
  variants with resolution/bandwidth (`playlistLocations`) and offers them —
  `forTab` then hides them. The data exists; the picker doesn't.
- **Classifier/deduper agent:** `candidateIdentity` strips only 11 volatile
  query keys, so signed-URL churn (`hdnea`, `st`, `e`, …) keeps duplicates
  distinct. `mediaType()` trusts mime/label words only → `.webm` files with
  empty mime become OTHER → sheet word "file".
- **Naming agent:** no title field exists; labels fall back to
  `labelFromUrl()` path fragments. Saved names have no extension guarantee
  (`ytCandidate` even discards the mime it parsed), and both the HLS branch
  (`substringBeforeLast('.')`) and `EngineRepo.addHlsEngine` chop titles at
  their last dot.
- **Handoff/speed agent:** video+audio pairing exists only on the YT-plugin
  path (`MainActivity` pair branch → `DashMerge.watch`). Expiry refresh
  updates the *same* download id (`EngineRepo.refreshExpired`), so a sniffer
  pair cannot orphan — challenger-verified.
- **Sheet-UI agent:** the `◆/◇/•` glyph encodes kind only; the best row is
  not marked. Details line lacks duration and derived quality.
- **Challenger:** killed R-1…R-9 below; verified variants are already in the
  registry (picker needs no new probing — zero speed cost).

## Findings (survived challenge)

| ID | Finding (evidence) | Root cause (file:line) | Fix |
|---|---|---|---|
| F-01 | No page/video title anywhere (E3, A1) | `Candidate` has no title field (`MediaCapture.kt:37-51`); `Tab.title` tracked (`TabManager.kt:28,1176`) but never passed to sniffing | `title`+`durationSec` fields; tab-title enrichment + JS `document.title`; compose display label at read time |
| F-02 | Gibberish labels `526x298.94.3.x.t.webm` (E2) | `labelFromUrl()` (`MediaCapture.kt:563-570`) used verbatim as label | Descriptor rules: titled candidates drop WxH-junk filename descriptors; quality descriptors kept (`Title - 720p (with sound)`) |
| F-03 | Identical duplicate rows (E1, A5) | Identity strips 11 keys only (`MediaCapture.kt:147-155`); churn params keep dupes distinct | Pure `MediaIdentity.identity` with expanded volatile set + specific-label collision collapse in `offer()` (generic labels excluded) |
| F-04 | Sibling track rows shown as files (E6, A6) | Path-rendition siblings pass `classify()` trusted path (`MediaCapture.kt:177-193`) | Collapse (F-03) + honest type/quality words (F-05/F-06); aggressive filtering rejected (R-2) |
| F-05 | Every row just says "file" (E5, A3) | `mediaType()` mime/label-only (`MediaCapture.kt:300-309`) → OTHER | Extension-aware classification + `typeWord()` (HLS/DASH/video-only/audio-only/…) |
| F-06 | `526x298` instead of 360p (E8) | No WxH→p derivation anywhere | `qualityFromWxH` bucketing, shown in details when quality blank; HLS `RESOLUTION=1280x720` normalised too |
| F-07 | No duration (E4, A2) | `<video duration>` never crosses bridge (`TurboScripts.MEDIA_JS` send; `TabManager.kt:668-680`) | JS sends duration (DOM + yt player response); new `onMediaRich` bridge; details line |
| F-08 | Size usually absent (E4, A11) | Only `clen`/Content-Length ever stored; `ytCandidate` discards parsed mime (`MediaCapture.kt:162-176`) | Store mime; keep honest-unknown otherwise (R-1 rejected) |
| F-09 | Silent-video trap (E7, A7) | Video-only itags download as plain files; pairing exists only plugin-side | `video-only (no sound)` type word; tap auto-pairs with best audio candidate via `DashMerge.watch` (plugin pattern), warns when no audio exists |
| F-10 | SAVE BEST opaque (E9/E10, A4) | Row glyph encodes kind only (`MainActivity` sheet) | `★ BEST` prefix on the `best()` row |
| F-11 | No HLS quality choice (A10) | Variants parsed+offered (`MediaProbe.kt:199-213,304-357`) then hidden (`MediaCapture.kt:272-280`); download resolves master only | `hlsVariants()` + long-press picker dialog + variant download |
| F-12 | Extensionless/chopped saved names (A1) | No ext guarantee; `substringBeforeLast('.')` in MediaCapture HLS branch + `EngineRepo.addHlsEngine:646` | `fileNameFor()` (mime→ext→url ext) + `stripMediaExt()` both places |
| F-13 | itag table gaps (A12) | 19 entries (`MediaCapture.kt:112-124`), no AV1/VP9-high | Expanded table in pure logic (VP9/AVC/AV1/audio), labels keep "video only"/"audio only" semantics |
| F-14 | Sniffing logic untestable | `android.net.Uri` + `Handler` init lock `MediaCapture` to Android runtime; zero tests in repo | Extract pure `MediaIdentity` (java.* only) + JUnit4 fixture tests + CI test step with annotation reporting |
| F-15 | Stale blob toast "(v0.22)" (A8) | `TabManager` download listener copy | Honest copy; full MSE reassembly deferred (R-5) |
| F-16 | Passive detection copy (A14) | Empty state tells user to press play + Rescan | Clearer copy (button/count already live); in-page button rejected (R-4) |
| F-17 | Transcription bug caught by tests (SniffPass1 self-inflicted) | Moving `segmentRe` into `MediaIdentity` doubled the backslash (`\\$` in file → Java-regex literal `$`), silently killing the end-anchor branches; original `MediaCapture` regexes were correct (`\$` Kotlin escape) | Restored plain `$` anchors; `segmentDetection` fixture now pins `/123.ts`-style bare segments. Lesson: pure-logic extraction must be test-pinned — it was, and it worked |

## Rejected / deferred ideas (challenger kills)

- **R-1 HEAD/range-probe every FILE candidate for size/duration** — rejected:
  extra requests invalidate signed tokens (documented in the FILE branch of
  `download()`) and break the SpeedPass2 probe budget.
- **R-2 Aggressive numeric-path segment filtering** — rejected: rendition
  paths legitimately contain numbers; false positives would hide real files.
  Identity + collision collapse is the surgical fix.
- **R-3 Collapse all same-label rows** — rejected: generic labels ("Video
  stream") legitimately repeat on multi-video pages.
- **R-4 In-page download button injected on `<video>`** — rejected: player
  breakage risk + JS weight on every page (speed first).
- **R-5 Full MSE/blob segment reassembly** — deferred: engine-scale project;
  manifest-based capture (HLS/DASH/YT) covers mainstream cases; blob stays
  honestly absent, never a dead row.
- **R-6 Website Grabber / image sniffing** — rejected this pass: sheet noise
  and probe budget; separate feature.
- **R-7 Per-site social extractors** — deferred: maintenance treadmill;
  generic JSON/probe coverage already works. Revisit after SniffPass1 ships.
- **R-8 `MediaMetadataRetriever` remote duration** — rejected: network fetch
  per candidate; DOM duration is free.
- **R-9 Auto-pair with no audio candidate** — rejected: warn instead; never
  fabricate a pair.

## Speed budget statement

Sniffing fixes add **zero** network requests: title/duration ride the
existing JS bridge, HLS variants were already parsed by `MediaProbe`, and
auto-pair reuses existing engine paths. Probe caps (64/tab, 256 KB) and
SpeedPass2 S7 limits unchanged.

## Verification

- CI runs: `50904307838` failed (local-fun scope, F-11 picker declared after
  `render()`), `50904712669` failed (`segmentDetection`, F-17), **`50905341674`
  SUCCESS** — unit tests + compile + APK build + delivery, all green.
- Tests: `MediaIdentityTest` (19 tests: screenshot reconstructions, identity
  churn, segments, itag/type/quality/duration/naming) green in CI.
- APK: `DMPro-v3.9.9-sniff1.apk`, 24,495,817 bytes, sha256
  `afe3365fc809734936a28275652b919a83f387b0b06bf9561132c4030f795f4f`
  (Drive checksum matches local). Zip integrity OK; `MediaIdentity`,
  `onMediaRich`, picker strings confirmed inside dex.
- Drive: https://drive.google.com/file/d/1MuEHXfwFp597z33Nw5sSDlLFyx6DKl5X/view?usp=drivesdk
- On-device confirmation still pending (owner test script in the delivery
  message): same-page sheet before/after, HLS long-press picker, video-only
  pair-merge toast.
