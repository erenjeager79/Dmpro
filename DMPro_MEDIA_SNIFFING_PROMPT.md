# DMPro Media Sniffing — Master Prompt

**How to use:** copy everything between the `===== BEGIN PROMPT =====` and
`===== END PROMPT =====` lines and paste it to any AI agent (or a fresh
session of this one). This file itself is the deliverable of the
prompt-creation step — nothing was built or changed to produce it.

===== BEGIN PROMPT =====

# DMPro Media Sniffing Rework — Deep Analysis, Debated Fixes, Ship It

You are working on **DMPro** (Android, Kotlin, repo `erenjeager79/Dmpro`):
a browser + download manager (`com.dmpro.app`, modules `:app` and the
vendored `:engine` downloader) plus a separate GPL YT-plugin APK.

**This task is about the MEDIA SNIFFING system only** — capturing videos
(audio/streams) from web pages and presenting them for one-tap download.
The download engine itself is *not* the problem and must not be
"fixed" casually. The owner explicitly authorises changing minor
behaviour, defaults, labels and internal plumbing whenever that serves
the goals below. **Download speed outranks everything else**: sniffing
may never be fixed in a way that slows page loads or active downloads.

## The three goals

### Goal 1 — Deep, line-by-line analysis of the entire sniffing system

Audit, file by file (`MediaCapture.kt`, `MediaProbe.kt`,
`MediaSiteExtractor.kt`, `TurboScripts.kt` especially `MEDIA_JS`,
`TabManager.kt` network + JS-interface capture paths, the media dialog
and `refreshMediaBar()` in `MainActivity.kt`, `EngineRepo.kt` handoff
functions `resolveHlsForEngine`/`addHlsAndStart`/`webHeaders`/
`sanitizeName`, `YtPluginClient.kt`, `NreRunner.kt`, `DashMerge.kt`):

- How is a candidate discovered? (every source: DOM `<video>/<audio>`,
  fetch/XHR hooks, `shouldInterceptRequest`, `MediaProbe` HTTP probes,
  site extractors, download-listener hook)
- How is it classified (`Kind`, `MediaType`, master/variant, muxed vs
  video-only vs audio-only), grouped, deduplicated (`candidateIdentity`,
  `streamGroup`, `hlsFamily`), filtered (`isLikelySegment`, junk rules),
  labelled (`mediaLabel`), ranked (`candidatePriority`, `best()`)?
- How does the tap-to-download handoff work (headers/cookies/referer/UA,
  expiry refresh, HLS/DASH external runner, DASH pair-merge, final
  filename and folder)?
- What does the sheet UI promise vs what the data actually contains?

**Run this as a team of agents that must argue.** Assign at least:

1. **JS-capture agent** — `MEDIA_JS`, DOM/fetch/XHR/MSE capture, what it
   misses (blob URLs, MSE streams, late-injected players).
2. **Network-observer agent** — `shouldInterceptRequest` + `MediaProbe`:
   redundancy, false positives, bandwidth/CPU cost per page.
3. **Classifier/deduper agent** — identity, grouping, segment rejection,
   master/variant handling, audio/video pairing.
4. **Naming agent** — every name the user ever sees or gets on disk:
   row labels, `best()` choice label, saved filenames, folder sorting.
5. **Handoff/speed agent** — headers, expiry refresh, runner/merge
   paths, and the sniffing overhead budget (probes, JS, main-thread work).
6. **Sheet-UI agent** — filters, sort modes, row content (size,
   duration, quality, type badges), SAVE BEST behaviour.
7. **Challenger** — tries to *disprove* every finding with code evidence.
8. **Judge** — keeps only findings that survive challenge, records
   rejected ideas and why, and owns the final fix list.

Every finding gets an ID (`F-01`, `F-02`, …) with `file:line` evidence
any reader can re-check, expected-vs-actual behaviour, and the
challenger's verdict. "Feels broken" is not a finding.

### Evidence pack — defects already observed on-device (verify each in code, then extend)

From the owner's screenshot of the media sheet (YouTube-class page):

- **E1 — Duplicate rows:** two rows with the *identical* label
  `526x298.78.t.webm file` appear in the same list.
- **E2 — Cryptic machine names:** labels are raw URL fragments —
  `526x298.94.3.3.t.webm`, `526x298.94.3.1.t.webm`,
  `526x298.94.3.5.t.webm` — resolution plus itag-like path segments
  leaked into the display name.
- **E3 — No video/page title anywhere:** nothing tells the user *which*
  video these streams belong to.
- **E4 — No size, duration, or bitrate** on any row.
- **E5 — Meaningless type word:** every row just says `file` — no
  Video / Audio-only / Muxed / HLS / DASH distinction at row level,
  despite All/Video/Audio filters existing.
- **E6 — Sibling-track spam:** the `.94.3.1 / .3.3 / .3.5` rows are
  almost certainly sibling audio (or signed-URL) variants presented as
  separate "files" to download.
- **E7 — Likely silent-video trap:** YouTube-class DASH tracks are
  video-only; presenting them as standalone files risks a silent
  download with no pairing/mux explanation.
- **E8 — No quality readability:** `526x298` pixels instead of a
  human quality label (360p), and no codec (VP9/AVC/Opus/AAC).
- **E9 — SAVE BEST is opaque:** nothing shows *which* entry is best or
  why; the recommended row is not highlighted.
- **E10 — Fake abundance:** the header counts 12 candidates, but the
  visible ones are near-identical 360p variants — the real best
  (highest muxed stream or HLS/DASH master) is not obvious.

Treat E1–E10 as *hypotheses with a photo attached*: confirm or refute
each from the code, find the underlying line(s) responsible, and hunt
for more defects of the same families (segments presented as files,
expired signed URLs presented as fresh, audio-only presented as video,
thumbnails/previews sniffed, `.webm` video-only handed to a raw file
download, HLS variant playlists shown instead of the master, names
derived from URLs instead of the page, sheet rows changing/re-sorting
under the user's finger while the page still loads).

### Goal 2 — Solutions: precise, confident, verified

For every surviving finding, implement the root-cause fix and prove it.
Bar to hit — **1DM+-class sniffing**, concretely:

- **Capture everything real, nothing junk:** muxed files, video-only +
  audio-only tracks (paired and *labelled* as such), HLS masters,
  DASH presentations, direct media files. Never segments, init
  fragments, thumbnails, sprites, previews, or signed-URL duplicates
  of a stream already listed.
- **One row per real stream.** Deduplication by stream *identity*
  (kind + resolution/height + bitrate + codec + mime + track id),
  ignoring per-request signature/query noise (expiry, IP, range,
  random tokens). If two rows look identical to the user, that is a bug.
- **Proper naming everywhere, like 1DM+:** row labels *and* saved
  filenames use the **page/video title** (sanitised), never raw URL
  fragments. Target shape:
  - Muxed: `Video Title - 720p (1280x720) [24.1 MB].mp4`
  - Video-only (+audio pair, labelled): `Video Title - 1080p video-only + audio [31 MB].webm`
  - Audio: `Track Title - 320kbps [11.2 MB].mp3` (real extension from mime)
  - HLS/DASH master: title + container the engine will produce.
  Filenames must pass the engine's validator, respect length limits,
  and never collide silently.
- **Informative rows:** title, human quality (360p/720p/1080p/4K),
  type badge (Muxed / Video-only / Audio-only / HLS / DASH / File),
  size and duration when knowable (honest "size unknown" otherwise),
  codec/bitrate where known. SAVE BEST must visibly correspond to the
  row it would pick, with the reason obvious (highest muxed, else
  master, else highest paired tracks).
- **Speed guardrails are part of correctness:** sniffing budgets
  (probe count/body caps, JS injection cost) must be re-audited with
  numbers; no unbounded re-download of candidates to learn metadata;
  no main-thread or per-request work that grows with page requests;
  sniffing must get *cheaper* or stay equal while getting smarter.
- **Do not regress SpeedPass1–3:** the size-based connection counts,
  the queue slot-counting fix, and the iQOO-Z9 guarded/lazy startup
  (deferred tab loads, guarded inits) all stay intact.

Confidence protocol (this replaces any literal "100%"):

- Pure logic (classification, dedupe identity, naming, ranking) must be
  extracted/kept testable and covered by **unit tests with fixture
  URLs** — including reconstructed googlevideo-style URLs that produce
  E1–E10 today, HLS master+variant sets, DASH MPD variants, direct
  files, and duplicate signed URLs of one stream.
- The build must compile in CI; iterate on the CI log until green.
  If you cannot compile locally, say so — CI is the compiler of record.
- Never claim a defect is fixed without naming the test (or on-device
  step) that proves it. Record every rejected idea in the analysis.

### Goal 3 — Ship it: push to GitHub, send the APK

1. Commit on the working branch, message listing fix IDs (`F-01`…),
   push to GitHub, let the `build-dmpro-apk` workflow build.
2. Deliver the APK (Drive upload + link + SHA256 + version), warning
   that CI signing keys differ per build (uninstall previous first).
3. Final report to the owner: findings table (including rejected
   ideas), fix per finding, expected sheet behaviour before/after on
   the E1–E10 page, and an on-device test script (specific pages/URLs
   to open and exactly what the sheet must show).

## Test matrix you must cover (extend it, don't shrink it)

| # | Page type | Sheet must show |
|---|---|---|
| T1 | YouTube watch page (the E1–E10 screenshot case) | ≤1 row per itag/quality identity; titled rows; muxed-or-paired best highlighted; no `.94.3.x` gibberish names |
| T2 | HLS page with master + variants | Master row only (variants hidden/grouped), titled, labelled HLS |
| T3 | DASH manifest page | Paired video+audio presentation, mux note, no orphan silent-video trap |
| T4 | Direct `<video src=file.mp4>` page | One titled file row with size if known |
| T5 | Audio-only page/podcast | Audio rows labelled audio, correct extension |
| T6 | MSE/blob player page | Captured media (not `blob:` URLs as rows) or honest nothing — never a dead row |
| T7 | Ad-heavy page | No ad/tracker/preview/thumbnail rows |
| T8 | Signed-URL stream re-requested many times | Still one row (identity ignores signature churn) |
| T9 | Slow/large page with active download running | Sniffing stays within budget; page and download unaffected |
| T10 | Page title missing/emoji/very long | Safe fallback name, valid filename, no crash |

## Constraints

- Speed first (owner's standing order). Minor behaviour changes are
  authorised; breaking the download engine's resume/checksum integrity
  or the YT-plugin GPL licence boundary is not.
- Preserve user data paths (download DB, tab session, cookies).
- Keep edits surgical and reviewable; every change traces to an F-ID.
- Honest UI: never fabricate size/duration/quality you did not obtain.

## Deliverables

1. `DMPro_ANALYSIS_SNIFFING.md` — findings table F-01… with file:line,
   challenge verdicts, rejected ideas, fixes, test evidence.
2. Code + unit tests implementing the surviving fixes.
3. GitHub push + green CI + APK on Drive with SHA256.
4. Owner report mapping E1–E10 → root cause → fix → how to verify on
   their phone in under two minutes.

===== END PROMPT =====

---

# Appendix A — DMPro vs 1DM+ media-sniffing gap list (2026-12-22 audit)

> Added after the prompt was written, from a code audit of
> `MediaCapture.kt`, `MediaProbe.kt`, `TurboScripts.MEDIA_JS`,
> `MediaSiteExtractor.kt` and the sheet UI in `MainActivity.kt`, plus the
> owner's on-device screenshot. **Media sniffing only** — download-engine
> features are out of scope. The execution pass must treat every item
> below as a *hypothesis to verify in code* (confirm → F-ID → fix →
> test), not as settled fact. Items in "Already at par" must not be
> re-implemented.

## A. What the sheet shows — missing

1. **No page/video title anywhere.** `Candidate` has no title field, so
   labels fall back to `labelFromUrl()` (raw URL filename) — the
   `526x298.94.3.3.t.webm` gibberish in the screenshot.
2. **No duration, thumbnail, codec, or bitrate.** No such fields exist
   in `Candidate`; rows show only type-word + quality (if known) +
   size (if known). Videos are unidentifiable — 1DM+ lets the user
   choose by resolution/size.
3. **Useless type labels.** Unrecognised candidates render as just
   `file` (every row in the screenshot). No Muxed / Video-only /
   Audio-only / HLS / DASH badges; muxed-vs-video-only is deducible
   only from YouTube itag label text.
4. **Best pick is invisible.** SAVE BEST + long-press exist, but the
   recommended row is not highlighted (the row glyph `◆/◇/•` encodes
   only HLS/DASH/FILE kind). 1DM+ offers one-click HD.

## B. Capture quality — missing/weak

5. **Deduplication fails on-device.** `candidateIdentity`/`ytKey`
   exist, yet the screenshot shows the identical row twice plus three
   sibling variants (`.94.3.1/.3.3/.3.5`) as separate files. Identity
   does not survive signed-URL/path churn.
6. **Junk still reaches the sheet.** `isLikelySegment` exists, but
   `.t.webm` fragments passed through as FILE candidates — segment
   siblings presented as downloadable files.
7. **Silent-video trap.** Video-only DASH/YouTube tracks are presented
   as standalone files with no pairing/warning in the sheet
   (`DashMerge` merges downstream, but the sheet never groups
   video+audio or says "no sound").
8. **No blob:/MSE capture path.** Every layer explicitly drops `blob:`
   URLs; no MediaSource/`srcObject` capture — MSE-only players can
   yield dead or missing rows.
9. **No per-site extractors.** Capture is generic (DOM + fetch/XHR
   hooks + JSON key scan). Site names (`vimeo`, `twitch`, …) appear
   only in ad-sweep exclusion lists, not extractors — 1DM+ detects
   images/audio/video via supported social-media sites.

## C. Choice at sniff time — missing

10. **No HLS quality picker.** With a master playlist present, variants
    are hidden and download auto-picks highest bandwidth. 1DM+ parses
    the M3U8 and lists resolutions (1080p/720p/480p…) to choose from,
    likewise for MP-DASH streams. DMPro's quality picker exists only
    on the YT-plugin path.
11. **Metadata is opportunistic, not probed.** Size shows only when the
    URL carries it (`clen`); no review of size/extension before
    starting as 1DM+ allows. (On YouTube the restraint is deliberate —
    extra probes kill signed tokens — but it is absent for ordinary
    files too.)
12. **Tiny YouTube itag table.** 19 entries, no AV1 (394–397) or newer
    itags — unknown itags fall through to the gibberish URL label.

## D. Coverage — missing

13. **No Website-Grabber equivalent.** 1DM+'s grabber pulls all static
    media from a page; DMPro sniffs only video/audio candidates —
    images are never offered.
14. **Passive detection UX (partial).** Empty state tells the user to
    press play and tap Rescan manually. 1DM+ surfaces its download
    icon when a supported video is detected; DMPro's always-visible
    `Media 0` button is the weaker version (the button/count exists).

## Already at par or ahead — do NOT re-implement

- Floating Media button with live candidate count (1DM-style).
- HLS master detection + highest-bandwidth variant resolution;
  TS-vs-fMP4 extension detection (`#EXT-X-MAP`).
- DASH download + ffmpeg pair-merge (`DashMerge`) — comparable to
  1DM+'s TS→MP4 auto-conversion claim.
- Expired-link browser refresh (`installBrowserRefresh`) — a touted
  1DM+ feature, already present.
- All/Video/Audio filters + sort modes in the sheet.
- **YouTube support via plugin — ahead of 1DM+**, which explicitly
  refuses YouTube downloads. The gaps above are in the *fallback
  sniffer*, which is what the owner's screenshot captured.

