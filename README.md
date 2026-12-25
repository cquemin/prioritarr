# Prioritarr

Priority-aware download orchestrator for the Sonarr / qBittorrent / SABnzbd / Plex / Trakt stack.

Sonarr downloads *everything*. Prioritarr asks the question Sonarr doesn't — **which downloads should I focus on first?** — and enforces the answer by pausing, boosting, demoting, and cleaning up downloads, searching for missing episodes in priority order, syncing watch state across your sources, and reaping orphan files.

---

## What prioritarr does

- **Classifies every series into P1–P5** based on your actual watch behaviour across Plex + Tautulli + Trakt.
- **Enforces those priorities in qBittorrent and SABnzbd** — P1 downloads first, P4/P5 paused while P1 is in flight. Optionally bandwidth-aware (only pauses when the line is actually saturated) and season-ordered for P5 backfill.
- **Runs priority-ordered missing-episode searches** so Sonarr fetches what you'll watch next, not what it sees first.
- **Detects stale / failed downloads and cleans them up**, re-queuing a fresh search in priority order.
- **Mirrors watch state between Plex and Trakt** so both sides always agree.
- **Reaps orphan files in the download folder** — deletes safe ones (already hardlinked into the library), triggers Sonarr to import the ones that were missed, surfaces the rest for manual review with rename / re-probe / delete / import buttons.
- **Guarantees a plain English `.srt` for every anime episode** so Plex soft-serves subtitles instead of burning them into a transcode — the release's own English track first, then Bazarr, then a DeepL translation of the release's Japanese text track (timings kept), then Whisper.
- **Treats subtitles as part of an episode's quality** for Japanese-language series: an episode whose best English subtitle is only a Whisper transcript, a signs-only track or a translation is searched again until a release with real English subs replaces it.
- **Self-heals the stack** — watchdogs restart a wedged Sonarr, recover Plex's scanner when new items land with zero streams, and bring qBittorrent back after its VPN restarts; a resolver breaks Sonarr re-grab loops and rejects fake `.exe` releases.
- **Tdarr coordination** — pauses Tdarr's CPU transcoding while Plex is streaming (for no-GPU hosts) and resumes automatically when idle.
- **Exposes a live UI** at `/prioritarr` with series list, priority detail drawer, Settings with a what-if preview for threshold tweaks, and the orphan-review table.

---

## Priority decision graph

Series priority is recomputed on demand (when a Sonarr grab fires, when an episode is imported, when a Plex watched event fires, when thresholds change) and every 30 minutes in the background. The rule is a first-match-wins cascade:

```mermaid
flowchart TD
    START([Series recompute]) --> Snap[Build snapshot:<br/>aired, watched, missing,<br/>lastWatchedAt, release dates]

    Snap --> G0{p5 when nothing<br/>to download?<br/>AND missing == 0?}
    G0 -->|yes| P5A([**P5** Nothing to download])

    G0 -->|no| GNA{new arrival?<br/>enabled AND added >= activatedAt<br/>AND within maxAgeDays<br/>AND missing > 0<br/>AND season 1 incomplete<br/>AND not suppressed}
    GNA -->|yes| PNA([**P1** New arrival])

    GNA -->|no| G1{watchPct ≥ p1 OR<br/>unwatched ≤ p3 max<br/>AND watched > 0<br/>AND lastWatch ≤ p1 days<br/>AND release ≤ p1 days<br/>or in hiatus window}
    G1 -->|yes| P1([**P1** Live-following])

    G1 -->|no| G2{watchPct ≥ p2 OR<br/>unwatched ≤ p3 max<br/>AND p1 days < lastWatch<br/>≤ p2 days}
    G2 -->|yes| P2([**P2** Caught-up but lapsed])

    G2 -->|no| G3{watchPct ≥ p3 OR<br/>unwatched ≤ p3 max<br/>AND lastWatch ≤ p3 days}
    G3 -->|yes| P3A([**P3** A few unwatched])

    G3 -->|no| G3b{missing > 0<br/>AND watchPct ≥ p2<br/>AND release ≤ p3 dormant<br/>window days<br/>AND lastWatch > p3 days}
    G3b -->|yes| P3B([**P3** Returning from dormancy])

    G3b -->|no| G4{watched ≥ p4 min<br/>AND NOT everEngaged}
    G4 -->|yes| P4([**P4** Partial backfill])

    G4 -->|no| P5B([**P5** Full backfill / dormant])

    classDef p1 fill:#ef4444,color:white
    classDef p2 fill:#f59e0b,color:white
    classDef p3 fill:#10b981,color:white
    classDef p4 fill:#3b82f6,color:white
    classDef p5 fill:#6b7280,color:white
    class P1,PNA p1
    class P2 p2
    class P3A,P3B p3
    class P4 p4
    class P5A,P5B p5
```

**Engagement gates are OR-combined** on `watchPct` and absolute `unwatched` count so neither short shows (a few unwatched = low pct) nor long shows (a few unwatched = high pct) get stuck in the wrong band.

**Operational gates** wrap the engagement rules so the priority reflects what prioritarr can *do*, not just how engaged the user is: if every aired episode has a file on disk, there's nothing to grab regardless of engagement (→ P5). If the user was dormant but a new episode just landed, the show gets rescued from P5 to P3. A series a human just added has `watched=0` and everything missing, so it would otherwise match no engagement gate and fall to the P5 catch-all — the **new-arrival boost** (off by default) intercepts it before engagement is even evaluated and lifts it to P1 until its first season is on disk; see [New-arrival boost](#new-arrival-boost).

**Every threshold is editable live** in Settings → Priority thresholds, with a sandbox that recomputes priority for up to 3 series against your draft values before you save.

### Queue enforcement

**qBittorrent** — uses pause/resume since qBit allows 40+ concurrent downloads:

| Highest active priority | Action |
|------------------------|--------|
| P1 in flight | Pause P4 + P5 torrents; boost P1 to top |
| P2 in flight (no P1) | Pause P5 torrents |
| Only P3/P4/P5 | Nothing paused |

Torrents paused by prioritarr are tracked (`paused_by_us` flag); user-paused torrents are never touched. Automatic resume when higher-priority work finishes.

**Bandwidth-aware pausing** (off while `bandwidth.max_mbps` is 0) — lower bands are only paused when the link is really saturated: utilisation must exceed `utilisation_threshold_pct` of the effective cap, a lower-band torrent that would finish within `eta_buffer_minutes` is left alone, and nothing is paused when P1 is peer-limited (below `p1_min_speed_kbps`), since freeing bandwidth wouldn't help it. The effective cap is the quiet-mode cap when quiet mode is on, the peak-hours cap inside the peak window, else `min(max_mbps, observed peak × 1.1)`. Editable live under Settings.

**P5 season ratchet** (off by default, `p5_ratchet.enabled`) — when bandwidth is contended, P5 backfill works one season at a time: searches target the earliest incomplete season (with a per-season cooldown; after `escalation_threshold` consecutive empty searches a season backs off for `long_cooldown_hours`), and P5 downloads of later seasons wait behind earlier ones. With headroom on the line it steps aside and the broad search/download behaviour applies. Spec: `docs/specs/2026-05-05-p5-backfill-season-ratchet-design.md`.

**SABnzbd** — direct mapping to SAB's native priority bucket:

| Prioritarr | SAB bucket |
|------------|------------|
| P1 | Force (bypasses pauses) |
| P2 | High |
| P3 | Normal |
| P4 | Low |
| P5 | Low (pushed to bottom) |

---

## Background jobs

Every job below has its own card under **Settings → Background jobs**: what it does and why, its cadence, the parameters specific to that job (toggle, budgets, thresholds), its recent runs, and a "run now" button where a manual trigger makes sense. Edits on a card apply on the next scheduler tick — no restart.

Configuration is layered, lowest precedence first:

1. **Docker environment** (`PRIORITARR_*`) — connections/credentials and the feature toggles (`TDARR_PAUSE_ENABLED`, `SONARR_WATCHDOG_ENABLED`, `PLEX_WATCHDOG_ENABLED`, `SUB_EXTRACT_ENABLED`, `SUB_LADDER_ENABLED`, …). Cadences and per-job knobs are deliberately *not* env vars.
2. **YAML seed file** mounted into the container and pointed at by `PRIORITARR_CONFIG_PATH` — cadences and per-job knobs (see [Job intervals](#job-intervals)).
3. **UI card** — the same knobs plus the toggles, stored as a DB override that wins over both of the above.

Cadences in the table are the code defaults.

| Job | Cadence | What it does |
|-----|---------|--------------|
| **Priority refresh** | 30 min | Walks every monitored series, recomputes priority, updates cache. |
| **Queue reconcile** | 15 min | Syncs `managed_downloads` with qBit + SAB state, applies pause-band rules. |
| **Backfill sweep** | 2 h | Queries Sonarr for missing episodes, triggers up to N searches in P1-first order. Before each search it checks that backfill holds fewer than 2 of Sonarr's 3 command slots, so P1 searches and RSS sync always have one; queued backfill is cancelled when a priority search needs room. |
| **P1 fast sweep** | 20 min | Aggressively chases freshly-aired P1 (live-following) episodes from 1 h to 48 h after air, and runs a P1-only fast stall pass. Off when `p1_fast_enabled: false`. |
| **Cutoff sweep** | 24 h | Same but for cutoff-unmet episodes (upgrade candidates). |
| **Queue janitor** | 30 min | Detects stalled/failed downloads, removes + blocklists, re-queues search. P1 downloads use a tighter 30-min stuck threshold (vs 48 h) and trip on Sonarr warning/error status. Also deletes, with their files, qBit torrents and SAB jobs that neither Sonarr nor prioritarr track ("ghosts"), except torrents you added by hand (see [Manual downloads](#manual-downloads)). |
| **Orphan reaper** | 60 min | Sweeps download folders, classifies orphans as delete/import/keep. A kept file is re-logged only when new, when its reason changes, or once a day. |
| **Audit prune** | 24 h | Deletes audit-log rows older than `audit.retention_days` (90) and webhook-dedupe keys older than `audit.webhook_dedupe_hours` (24). |
| **Mapping refresh** | 60 min | Refreshes Sonarr ↔ Plex series mapping (TVDB id / folder path / title fallback). |
| **Series cache** | 5 min | Local read-model of Sonarr /series for fast UI queries. |
| **Episode cache** | 60 min | Pulls every monitored episode title into a local table; feeds the global search box. |
| **Unmonitored-queue reaper** | 30 min | Cancels and blocklists Sonarr queue entries whose series/season/episode is no longer monitored, so unmonitoring an episode stops its download. |
| **Watched archiver** | 168 h | Unmonitors, then deletes, *watched* episodes outside the keep window (latest season, or its last `latest_season_max_episodes` when it is long). Unwatched episodes are never touched; a dry-run button lists what it would delete. Off by default. |
| **Trakt unmonitor** | 6 h | Unmonitors episodes Trakt reports as watched but that Sonarr is still hunting (`hasFile=false`), so backfill stops chasing what you watched elsewhere. Series tagged `prioritarr-no-unmonitor` are skipped. Off by default. |
| **Trakt token refresh** | 24 h | Proactively refreshes the OAuth token and hot-swaps it into the live client. |
| **Health monitor** | 5 min | Probes every upstream; feeds the dashboard status banner. Re-probes every minute while anything is failing so a boot-time outage clears fast. Sonarr counts as unhealthy when an RssSync has been queued over 30 min (it answers its API but isn't grabbing). Cadence is fixed. |
| **Tdarr pause (Plex-aware)** | 1 min | Pauses Tdarr's global transcoding while any Plex session is active; resumes when idle. Off by default; needs a Tdarr connection. |
| **Sonarr watchdog** | 5 min | Detects a wedged Sonarr command queue and escalates app-restart ×3 → container restart via a scoped docker-socket-proxy. A command counts as wedged when its progress message hasn't changed for `sonarr_watchdog_stall_minutes` — a long but advancing SeriesSearch is left alone. Off by default. |
| **Plex watchdog** | 5 min | Probes the newest items in every Plex video library for entries with **zero media streams** (the signature of a dead Plex Media Scanner — new episodes then won't play and show no subtitles). Ladder: analyze+refresh → container restart via the docker-socket-proxy once Plex is idle → cooldown. Off by default; needs a Plex connection. |
| **qBittorrent watchdog** | 2 min | Pings qBittorrent; after two failed probes starts (exited) or restarts (running, dead VPN namespace) its container via the docker-socket-proxy → cooldown. Re-syncs qBittorrent's listen port to gluetun's forwarded port, and pauses backfill / P1-fast / cutoff searches while qBittorrent is down. A login failure never triggers a restart (credentials can't be fixed that way), and automatic logins stop after 3 rejections so qBittorrent's 5-strike IP ban is never hit. Off by default. |
| **Import-blocked resolver** | 30 min | Imports Sonarr queue items blocked with "release was matched to series by ID" (grab history already names the episodes) after a rejection-free downloadId probe, then removes the leftover copies without blocklisting. Breaks the re-grab loop an unparseable release title causes. Items Sonarr flags "Found executable file" (fake `.mkv.exe` releases) are removed, blocklisted and re-searched instead, so a fake never sits in the queue blocking the real episode. Off by default. |
| **Sub-extract** | 30 min | Turns embedded ASS/SSA tracks into external `.srt` sidecars so Plex soft-serves anime instead of burning subs into a transcode. Walks P1-first, skips files that already have a sidecar. Also fires per-file on Sonarr import. Off by default. |
| **Sub-upgrade** | 60 min | Rates each episode of a Japanese-language series by its English subtitle tier and, below the target tier, searches Sonarr for a release whose title promises English subs (Erai-raws, SubsPlease, *Multi-Subs*, Crunchyroll…), grabs it and imports it over the existing file. At most 3 searches a sweep, back-off 2 h → 28 d per episode, never the same release twice. Off by default (see [Subtitles as quality](#subtitles-as-quality)). |
| **Sub-heal** | daily | Reads every `.en.srt` / `.fr.srt` and replaces the damaged ones (empty, NUL-filled, scrambled): rebuilt from the video's own text track, or set aside and re-requested from Bazarr. Files under 20 cues are replaced only when the video has a full track. Originals become `.broken`; the full list goes to `/config/sub-heal-report.json`. Off by default, and report-only until told otherwise. |
| **Sub-ladder** | 30 min | Guarantees every anime episode a plain `.en.srt`. Climbs: embedded extract → Bazarr provider search → DeepL translation of the Japanese text track → Whisper JP→EN, and replaces a downloaded or Whisper sidecar with the release's own English track when it has one (see [English subtitle coverage](#english-subtitle-coverage)). Priority-ordered; pauses while Plex is streaming or Sonarr's search queue is congested. Off by default; needs Bazarr, the sub-extract paths and a Plex connection — missing any of them shows as "prerequisites not met" on the card rather than a green no-op. |

Every job is wrapped in a supervisor coroutine — a crash in one doesn't kill the others — and is a **singleton**: the scheduler never starts a second run of a job while the first is still in flight, and a job's cadence is measured from when it *finishes*. Long jobs therefore stretch their own interval instead of piling up.

---

## Watch sources

Three pluggable providers, merged by union (a rewatch in any source counts as watched):

- **Tautulli** — play-by-play history via Tautulli's API. Matches via Plex rating key first, then title.
- **Plex direct** — live `viewCount` / `lastViewedAt` straight from Plex Media Server. Use case: Tautulli was offline or installed after the fact, but Plex still remembers.
- **Trakt** — user-wide watch history via OAuth device-code flow. Falls back to account-wide `/sync/history` when Trakt's per-show endpoint 5xx's.

All three are **optional**. Prioritarr runs fine with any one of them.

**Rate-limit resilience (Trakt).** tvdb→trakt id mappings are persisted in `trakt_id_cache`, so a restart costs zero lookups — a cold cache used to issue one search per series and trip Trakt's limit on a few-hundred-series library. On a 429 a breaker parks *all* Trakt calls until `Retry-After` (60 s if absent), failed id lookups back off for 15 min, and the health banner reports the breaker rather than showing "ok" because one cheap probe slipped through. If some — but not all — providers fail, the priority is still computed from partial history and flagged degraded, which caps its cache TTL at 5 min so the series is re-scored on recovery.

### Cross-source sync (Plex ⇆ Trakt)

Per-series or library-wide button in Settings. Symmetric diff — pushes any episodes Plex has but Trakt doesn't (and vice versa) so both sides converge. Idempotent. Dry-run mode samples the first 20 series so the preview completes in seconds. After running, a detail view per series shows exactly which SxxExx pairs moved in each direction.

The drawer for each series surfaces a **"Watched on" table** with per-provider episode counts and last-watched timestamps. The "Sync Plex ⇆ Trakt" button only appears when the counts disagree; when they match it reads "✓ All sources synchronised".

### English subtitle coverage

Plex cannot soft-serve ASS, so an episode whose only English subtitle is
an embedded ASS track forces a full transcode. The sub-extract and
sub-ladder jobs guarantee an external `.en.srt` instead. The rule, per
episode:

1. **The release has a full English text track** (not flagged or titled
   *Forced*, not signs/songs) → the `.en.srt` is exactly that track,
   converted to SRT. Nothing is downloaded, translated or re-timed. If a
   different `.en.srt` is already there (a Bazarr download that landed
   first, or a Whisper transcript), it is replaced and kept as `.bak`
   (`.bak1`, `.bak2`… — never overwritten); an `.en.hi.srt` is moved aside
   the same way. If the extraction fails or yields fewer than 20 cues the
   original is restored. When a release carries both a *Forced* signs
   track and a full dialogue track, the full track wins even if *Forced*
   is the default.
2. **No usable embedded track** → ask Bazarr's providers.
3. **Still nothing, and the release has a Japanese text track** (full
   dialogue, not forced/signs, or a `.ja.srt` sidecar) → send only the
   cue texts to DeepL and write `.en.srt` with every timing line copied
   byte-for-byte. The Japanese track is already timed to the video, so
   the translation is too, which Whisper can't promise. Needs
   `PRIORITARR_DEEPL_API_KEY`. A Japanese dialogue track runs about
   2,500–5,000 characters, so the free plan's 500,000 a month covers
   roughly 100–200 episodes; prioritarr checks the remaining allowance
   before each file and never starts one it can't finish.
   A DeepL outage or exhausted quota is retried; after 5 in a row the
   episode falls through to Whisper.
4. **Still nothing** → Whisper the Japanese audio straight to English
   (`task=translate`, one pass). Whisper is CPU-bound and therefore
   priority-gated (`SUB_LADDER_WHISPER_MAX_PRIORITY`), globally
   serialised, and paused while anything is streaming.

An episode already settled from its embedded track is not re-probed on
later sweeps; other satisfied episodes are rechecked every 7 days. Per
episode state lives in `subtitle_ladder_state`.

prioritarr leaves Bazarr's own configuration alone — `adaptive_searching`
keeps governing Bazarr's scheduled sweep, and prioritarr paces only the
searches it triggers. Two Bazarr settings matter for timing, though:
**Ignore embedded ASS subtitles** should be **off**, so Bazarr counts the
release's English track and doesn't download over it, and SubSync should
use **audio as reference** with **the original language** (`force_audio`
+ `use_original_language`). Otherwise ffsubsync aligns a download to the
first embedded track, often an 8-line *Forced* signs track, and shifts it
10–60 s.

### Subtitles as quality

Sonarr only knows resolution and source, so a 1080p raw with no English
subtitle is as "good" as a 1080p Crunchyroll release. For series whose
original language is Japanese (whatever their Sonarr series type), the
**sub-upgrade** job adds the English subtitle to the quality, worst to
best:

| Tier | Meaning |
|---|---|
| `NONE` | No English subtitle at all |
| `GENERATED` | Only a Whisper transcript of the audio |
| `FORCED` | Only a forced / signs & songs English track |
| `TRANSLATED` | DeepL translation of the release's Japanese text track |
| `EMBEDDED_ASS` | A full embedded English ASS track |
| `SRT` | A full embedded English SRT track, or a provider `.srt` from Bazarr |

An episode below the target tier (`SUB_UPGRADE_TARGET_TIER`, default
`EMBEDDED_ASS`) is searched in Sonarr. A candidate release must be at
least the current resolution, rejected by Sonarr only for quality
reasons ("cutoff met", "not an upgrade"), seeded, and named like a
subtitled release; dubs, French/Portuguese subs, hardsubs and raws are
excluded. Sonarr refuses to import a release of the same quality, so
once it downloads prioritarr imports it over the existing file itself.
The old file is only replaced once the new one is on disk. The episode
is then re-rated; if it didn't improve, its next search backs off
(2 h, 6 h, 1 d, 3 d, 7 d, then every 28 d). Each episode's tier shows on
the series page; `GET /api/v2/subtitles/quality` returns the library
counts per tier.

**One-off repair of an existing library.** The image ships a CLI that
applies rule 1 to every video that already has an `.en.srt`:

```sh
docker exec prioritarr java -cp /app/prioritarr.jar \
  org.yoshiz.app.prioritarr.backend.reconcile.EmbeddedRepairCliKt \
  [--dry-run] /storage/media/video/anime
```

It prints one line per replaced or failed file, then a summary
(`REPLACED` / `UNCHANGED` / `NO_TRACK` / `FAILED`). `--dry-run` only
reports which files would be replaced.

---

## Manual downloads

Sonarr only knows the episodes its metadata source (TheTVDB) lists. When a
new season is out but TheTVDB hasn't added it yet, Sonarr can't search for
it, so the episodes have to be grabbed by hand. The queue janitor's ghost
sweep deletes any qBit torrent that isn't in Sonarr's queue or prioritarr's
`managed_downloads` and whose file has no hardlink in the library, files
included, so a hand-added torrent would be wiped within 30 minutes.

To keep one, add it in qBittorrent with **category `manual`** or the
**tag `prioritarr:keep`** (case-insensitive; other tags may sit alongside).
The janitor skips those torrents entirely.

Save the files straight into the series folder (e.g.
`/storage/media/video/anime/<Series>/Season 05`) with `SxxEyy` in the name:
Plex picks them up on its next scan, and once TheTVDB lists the season,
Sonarr matches the existing files on its next refresh and prioritarr starts
ranking the series from your watch history as usual.
## Orphan reaper

Classifies every file in the download folders (configurable paths for qBit and SAB) against tracked torrents/jobs + Sonarr's view:

- **DELETE** — hardlink count > 1 (twin in library survives) *or* Sonarr says `"Not an upgrade"` (better copy already imported). Zero-risk on the playable file.
- **IMPORT** — Sonarr's manualimport returns the orphan with no rejection. Fires `ManualImport` command; Sonarr moves/hardlinks into the library and the next sweep DELETEs the stale copy.
- **KEEP** — anything else (unparseable filename, unknown series, sample detection failure). Audit-logged; visible in Settings → Orphan reaper as a multi-select table with **Rename** (server moves in place + auto re-probes Sonarr), **Re-probe**, **Import** (only enabled when probe says it's importable), and single / bulk **Delete**.

---

## UI highlights

- **Series list** — Priority chip + title (with "N dl" / "N paused" chips). Click a row to open the detail drawer.
- **Global search** — searches series titles *and* monitored episode titles (SQL-side on the local episode cache). Matched episode shown under the title in the results.
- **Detail drawer** — priority chip, humanised "Why this priority" table, per-source Watched on table, downloads with inline pause/resume/boost/demote/untrack, external deep links (Sonarr / Trakt / Tautulli / Plex / qBit / SAB), recent audit, identifiers. Skeleton while detail endpoint loads.
- **URLs** — hash-based routing. Every page + drawer has a shareable URL (`…/prioritarr/#/series/123`).
- **Settings** — editable service URLs + credentials with per-connection Test buttons (restart required to take effect on clients), priority thresholds with a live sandbox, bandwidth caps (peak hours, quiet mode), new-arrival boost, a card per background job, cross-source sync, orphan reaper, library-wide search/mapping refresh.
- **Times** — every timestamp is shown in the viewer's local time zone.

---

## Setup (short version)

Add to your docker-compose:

```yaml
prioritarr:
  image: ghcr.io/cquemin/prioritarr:latest
  volumes:
    - /path/to/config:/config
    - ${DATADIR}:/storage              # needed for the orphan reaper
    - ${MOVIEDIR}:/movie_storage       # optional, for movie-folder cleanup
  environment:
    PRIORITARR_SONARR_URL: http://sonarr:8989
    PRIORITARR_SONARR_API_KEY: ${SONARR_API_KEY}
    PRIORITARR_TAUTULLI_URL: http://tautulli:8181
    PRIORITARR_TAUTULLI_API_KEY: ${TAUTULLI_API_KEY}
    PRIORITARR_QBIT_URL: http://vpn:8080
    PRIORITARR_QBIT_USERNAME: ${QBIT_USERNAME}
    PRIORITARR_QBIT_PASSWORD: ${QBIT_PASSWORD}
    PRIORITARR_SAB_URL: http://sabnzbd:8080
    PRIORITARR_SAB_API_KEY: ${SAB_API_KEY}
    PRIORITARR_PLEX_URL: http://plex:32400            # optional
    PRIORITARR_PLEX_TOKEN: ${PLEX_TOKEN}              # optional
    PRIORITARR_TRAKT_CLIENT_ID: ${TRAKT_CLIENT_ID}    # optional
    PRIORITARR_TRAKT_ACCESS_TOKEN: ${TRAKT_ACCESS}    # optional
    PRIORITARR_TDARR_URL: http://tdarr:8265            # optional (enables the Tdarr pause job)
    PRIORITARR_TDARR_API_KEY: ${TDARR_API_KEY}        # optional (only if Tdarr auth is enabled)
    PRIORITARR_TDARR_PAUSE_ENABLED: "true"            # optional, default false
    PRIORITARR_API_KEY: ${PRIORITARR_API_KEY}
    PRIORITARR_DRY_RUN: "true"                        # start here!
  ports:
    - "8000:8000"
```

Webhooks: Sonarr's webhook (On Grab, On Import, file/series delete, manual interaction) to `/api/sonarr/on-grab`, Tautulli's **Watched** to `/api/plex-event`, and optionally SABnzbd's post-processing notification to `/api/sab/webhook` (`nzo_id`, `status`, `fail_message`) for instant UI updates. Run in `DRY_RUN=true` first; flip to false when the logs look right.

Trakt OAuth: POST `/oauth/device/code` with your client id, visit the returned `verification_url` with the `user_code`, poll `/oauth/device/token` until approved. Paste the `access_token` into env.

---

## Building & versioning

**Build from source** (uses buildx `--load` so the local `:latest` always
updates — a plain `docker build` can leave a stale `:latest` via attestation
manifests):

```sh
./scripts/build-image.ps1      # Windows
./scripts/build-image.sh       # macOS/Linux
```

Both tag the image `:latest` **and** `:<git-describe version>` and inject the
version/sha as build-args. Then redeploy:

```sh
docker compose -f media-stack-v3.yml up -d --no-deps --force-recreate prioritarr
```

**Check what's running:**

```sh
curl -s http://localhost:8000/version      # {"version","gitSha","buildTime"}
docker inspect prioritarr --format '{{index .Config.Labels "org.opencontainers.image.revision"}}'
```

The version is `git describe --tags --always --dirty`, derived once and used
everywhere: stamped into the jar (`/version` + startup log + UI footer), set as
OCI image labels (`org.opencontainers.image.version`/`.revision`), and used as
the image tag. CI (`.github/workflows/release.yml`) pushes `:edge` + `:sha-…`
on `main` and `:<semver>` + `:latest` on a `v*` tag.

---

## Extending prioritarr

### New watch source (e.g. BetaSeries)

Already pluggable. Implement `WatchHistoryProvider` and register it in `Main.kt`:

```kotlin
interface WatchHistoryProvider {
    val name: String
    suspend fun historyFor(ref: SeriesRef): Result<List<WatchEvent>>
}

// SeriesRef carries the ids you might need to look the series up with:
// seriesId (Sonarr), title, tvdbId. Pick whichever identifier your
// source speaks. WatchEvent is (season, episode, watchedAt, source,
// absoluteEpisode?) — you emit one per watched episode.
```

The merge step unions across providers and dedupes by (season, episode) with latest-wins on `watchedAt`. A provider that returns `Result.failure(...)` is silently ignored; priority only degrades to `dependency_unreachable` when *every* configured provider fails.

### New downloader (e.g. Transmission, NZBGet)

Today the code calls `QBitClient` and `SABClient` concretely. Adding a third downloader means:

1. Create a client with the same surface (`getTorrents/getQueue`, `pause/resume`, `setPriority`, `delete`).
2. Add a `managed_downloads.client` discriminator value and wire it through the reconciler's client switch + enforcement `PAUSED_STATES` union.
3. If it has a distinct priority model, extend `computeSabPriority` / `PRIORITY_MAP`.

A future refactor would extract a `DownloadClient` interface — the surface is small, the existing two implementations already share naming. Open PR if you start this.

### New media tracker (e.g. Radarr for movies)

Currently tightly coupled to Sonarr's series/episode model. Adding Radarr needs a broader refactor:

1. Abstract a `MediaCatalog` interface with `getAll()`, `getItem(id)`, `getChildren(id)` (episodes for series, releases for movies) — or separate `SeriesCatalog` / `MovieCatalog` interfaces.
2. Generalise `SeriesSnapshot` → `MediaSnapshot<T>` so priority compute works on both.
3. Add movie-aware branches to the pause-band rules (single-file downloads vs multi-episode).

This is meaningful work; happy to scope a design if interest.

---

## Configuration reference

### Env vars

All prefixed `PRIORITARR_`. Required: `SONARR_URL`, `SONARR_API_KEY`, `TAUTULLI_URL`, `TAUTULLI_API_KEY`, `QBIT_URL`, `SAB_URL`, `SAB_API_KEY`.

Optional: `API_KEY` (locks `/api/v2/*`), `CONFIG_PATH` (YAML seed), `PLEX_URL` + `PLEX_TOKEN`, `QBIT_USERNAME` + `QBIT_PASSWORD`, `DRY_RUN`, `LOG_LEVEL`, `UI_ORIGIN`.

- **Trakt** — `TRAKT_CLIENT_ID`, `TRAKT_CLIENT_SECRET`, `TRAKT_ACCESS_TOKEN`, `TRAKT_REFRESH_TOKEN`, `TRAKT_TOKEN_ISSUED_AT`, `TRAKT_TOKEN_EXPIRES_AT`.
- **Tdarr pause** — `TDARR_URL`, `TDARR_API_KEY`, `TDARR_PAUSE_ENABLED`.
- **Sonarr watchdog** — `SONARR_WATCHDOG_ENABLED`, `DOCKER_PROXY_URL`, `SONARR_CONTAINER_NAME` (default `sonarr`).
- **Plex watchdog** — `PLEX_WATCHDOG_ENABLED`, `PLEX_CONTAINER_NAME` (default `plex`); shares `DOCKER_PROXY_URL`.
- **Import-blocked resolver** — `IMPORT_BLOCKED_RESOLVER_ENABLED`.
- **Orphan reaper copy dedupe** — `ORPHAN_REAPER_DEDUPE_COPIES` (deletes SAB `<name>.N` duplicates, keeping active copies or the newest).
- **Corrupt video replacement** — `SUB_EXTRACT_REPLACE_CORRUPT` (sub-extract always skips unreadable containers; this also deletes them via Sonarr and re-searches).
- **qBittorrent watchdog** — `QBIT_WATCHDOG_ENABLED`, `QBIT_WATCHDOG_PAUSE_SEARCHES` (default true), `QBIT_CONTAINER_NAME` (default `qbittorrent`), `VPN_CONTAINER_NAME` (default `vpn`), `GLUETUN_CONTROL_URL` (e.g. `http://vpn:8000`; gluetun must allow `GET /v1/portforward`); shares `DOCKER_PROXY_URL`.
- **Sub-extract** — `SUB_EXTRACT_ENABLED`, `SUB_EXTRACT_PATHS`, `SUB_EXTRACT_LANGS`, `SUB_EXTRACT_MAX_PER_RUN`.
- **Sub-upgrade** — `SUB_UPGRADE_ENABLED` (default off), `SUB_UPGRADE_TARGET_TIER` (default `EMBEDDED_ASS`; `SRT` keeps searching until a text track is found).
- **Sub-heal** — `SUB_HEAL_ENABLED` (default off), `SUB_HEAL_REPORT_ONLY` (default true). Languages follow `SUB_EXTRACT_LANGS`; needs `BAZARR_API_KEY` once report-only is off.
- **DeepL translation rung** — `DEEPL_API_KEY` (blank = rung skipped; free keys end in `:fx`).
- **Sub-ladder** — `SUB_LADDER_ENABLED`, `SUB_LADDER_WHISPER_ENABLED`, `SUB_LADDER_WHISPER_MAX_PRIORITY` (default 2 = P1/P2), `BAZARR_URL` (default `http://bazarr:6767/bazarr`), `BAZARR_API_KEY` (required for the ladder), `WHISPER_URL` (default `http://whisper:9000`).
- **Search control** — `CANCEL_BACKFILL_FOR_PRIORITY` (default true).
- **New-arrival boost** — `NEW_ARRIVAL_BOOST_ENABLED` (default false). The rest of its knobs are YAML/UI-only — see [New-arrival boost](#new-arrival-boost).

Cadences and per-job knobs are not env vars — set them in the YAML seed ([Job intervals](#job-intervals)) or on the job's card.

### Priority thresholds

Editable live via Settings → Priority thresholds, or pre-seeded via YAML at `$PRIORITARR_CONFIG_PATH`:

```yaml
priority_thresholds:
  p1_watch_pct_min: 0.90
  p1_days_since_watch_max: 14
  p1_days_since_release_max: 7
  p1_hiatus_gap_days: 14
  p1_hiatus_release_window_days: 28
  p2_watch_pct_min: 0.80
  p2_days_since_watch_max: 60
  p3_watch_pct_min: 0.75
  p3_unwatched_max: 3
  p3_days_since_watch_max: 60
  p3_dormant_release_window_days: 60   # P3 "returning from dormancy" window
  p4_min_watched: 1
  p5_when_nothing_to_download: true    # short-circuit to P5 when missing == 0
```

### Job intervals

Seeded from YAML at `$PRIORITARR_CONFIG_PATH`; every key here is also editable on the corresponding job card. Values shown are the defaults.

```yaml
intervals:
  reconcile_minutes: 15
  backfill_sweep_hours: 2
  cutoff_sweep_hours: 24
  backfill_max_searches_per_sweep: 10
  cutoff_max_searches_per_sweep: 5
  backfill_delay_between_searches_seconds: 30
  backfill_p1_p2_max_per_sweep: 20          # P1/P2 episode-search budget per sweep
  backfill_p1_p2_cooldown_minutes: 30       # min gap between P1/P2 episode searches
  backfill_p1_p2_followup_episodes: 2       # on-grab follow-up search size

  # P1 fast-grab — aggressively chase freshly-aired top-priority episodes
  # (docs/specs/2026-06-01-p1-fast-grab-design.md). Off = pre-feature behaviour.
  p1_fast_enabled: true                     # master switch for the fast sweep + fast P1 stall pass
  p1_fast_sweep_minutes: 20                 # cadence of the p1-fast-sweep job
  p1_fast_release_delay_minutes: 60         # don't search an episode until 1h after it airs
  p1_fast_window_hours: 48                  # stop the aggressive cadence 48h after air (then normal backfill)
  p1_fast_cooldown_minutes: 20              # per-episode cooldown for the fast band
  p1_fast_max_per_sweep: 10                 # EpisodeSearch budget per fast-sweep tick
  p1_stall_minutes: 30                      # P1 download stuck threshold in the queue janitor (vs 48h default)

  search_congestion_threshold: 3            # backfill defers while ≥ this many Sonarr searches are pending

  tdarr_pause_minutes: 1                    # tdarr-plex-pause cadence

  sonarr_watchdog_interval_minutes: 5       # sonarr-watchdog cadence
  sonarr_watchdog_stall_minutes: 30         # a command "started" longer than this counts as wedged
  sonarr_watchdog_grace_minutes: 10         # wait for a restart to take effect before escalating
  sonarr_watchdog_cooldown_minutes: 120     # hold-off after the ladder is exhausted

  plex_watchdog_interval_minutes: 5         # plex-watchdog cadence
  plex_watchdog_grace_minutes: 10           # ignore items younger than this (file may still be copying)
  plex_watchdog_analyze_wait_minutes: 5     # how long an analyze gets before it is judged failed
  plex_watchdog_cooldown_minutes: 120       # hold-off after the ladder is exhausted
  plex_watchdog_recent_items: 20            # newest N items probed per tick

  qbit_watchdog_interval_minutes: 2         # qbit-watchdog cadence
  qbit_watchdog_grace_minutes: 3            # wait after a container start/restart before the next attempt
  qbit_watchdog_cooldown_minutes: 60        # hold-off after the ladder is exhausted

  import_blocked_resolver_minutes: 30       # import-blocked-resolver cadence

  sub_extract_interval_minutes: 30          # sub-extract cadence
  sub_ladder_interval_minutes: 30           # sub-ladder cadence
  sub_ladder_max_per_sweep: 5               # episode budget per ladder sweep
  sub_ladder_max_series_per_sweep: 10       # series scanned per ladder sweep
  sub_upgrade_interval_minutes: 60          # sub-upgrade cadence
  sub_upgrade_max_searches_per_sweep: 3     # Sonarr interactive searches per sweep (~45 s each)
  sub_upgrade_max_series_per_sweep: 10      # Japanese series rated per sweep
  sub_upgrade_max_probes_per_sweep: 200     # ffprobe calls per sweep
  sub_heal_interval_minutes: 1440           # sub-heal cadence
```

### Other YAML sections

Same file, same precedence (UI override > YAML > code default). Defaults shown.

```yaml
cache:
  priority_ttl_minutes: 60

audit:
  retention_days: 90            # audit-prune job deletes older rows
  webhook_dedupe_hours: 24

bandwidth:                      # bandwidth-aware pausing; max_mbps 0 = off
  max_mbps: 0
  utilisation_threshold_pct: 0.90
  eta_buffer_minutes: 10        # don't pause a lower-band torrent this close to done
  p1_min_speed_kbps: 100        # P1 slower than this is peer-limited: pausing won't help
  peak_hours_start: null        # "HH:MM"
  peak_hours_end: null
  peak_hours_max_mbps: null
  quiet_mode_enabled: false     # manual "I'm streaming / on a call" cap
  quiet_mode_max_mbps: 100

p5_ratchet:
  enabled: false
  search_cooldown_hours: 24
  long_cooldown_hours: 168      # after escalation_threshold empty searches
  escalation_threshold: 5
  include_specials: false
  bandwidth_threshold_pct: null # falls back to bandwidth.utilisation_threshold_pct

archive:                        # watched archiver
  watched_enabled: false
  latest_season_max_episodes: 30
  interval_hours: 168

trakt_unmonitor:
  enabled: false
  interval_hours: 6
  skip_specials: false
  protect_tag: prioritarr-no-unmonitor
```

### New-arrival boost

Lifts a freshly-added series to **P1** until its first season is on disk. A
series added from Seerr, the Plex watchlist or the Sonarr UI has `watched=0`
and everything missing, so it matches no engagement gate and would otherwise
fall to the P5 catch-all — swept last, and paused whenever a P1 is in
flight. See the [decision graph](#priority-decision-graph) for exactly where
this sits in the cascade.

**Boost is the default.** Sonarr has no "added by" field and its own Add
Series dialog cannot stamp a tag, so the polarity is inverted: a newly added
series is boosted unless a bulk-import script opts it out with the
`prioritarr:bulk` Sonarr tag. The `prioritarr:boost` tag forces a series back
in, overriding the age window and the suppress tag — but never the
activation gate.

Eligible only when `added` (Sonarr's `series.added`) is on or after
`activatedAt` and within `maxAgeDays`, the series isn't suppressed, and
something is still missing. It's released back into the normal cascade once
every monitored episode of the earliest monitored non-special season is on
disk. If the Sonarr tag map can't be fetched, the boost is skipped entirely
for that pass — fail closed, since an unreadable tag map must not be read as
"no suppress tag present".

`activatedAt` is stamped automatically the first time the feature is
enabled, so a library full of pre-existing series is never promoted at
once. It's owned by the DB-backed override and is deliberately **not** a
YAML key.

`PUT /settings/new-arrival` validates that a caller-supplied `activatedAt` is
a well-formed ISO-8601 offset timestamp, but not its *value*. Posting an
old-enough timestamp (e.g. `2000-01-01T00:00:00Z`) re-opens the entire
existing library to the boost in one call — this is a known, deliberate
escape hatch (the UI's own "reset activation window" action only ever sends
`now`), not a bug, and not something the API restricts. Anyone with API
access to this endpoint can move the gate; treat that access accordingly.

Editable live on its own card under Settings, like the other feature
toggles; seedable via YAML at `$PRIORITARR_CONFIG_PATH`:

```yaml
new_arrival:
  enabled: false                 # also settable via PRIORITARR_NEW_ARRIVAL_BOOST_ENABLED
  max_age_days: 60               # eligibility window on `added`, and the hold-forever backstop
  suppress_tag: prioritarr:bulk  # Sonarr tag that opts a series out of the boost
  force_tag: prioritarr:boost    # Sonarr tag that forces a series in (never overrides the activation gate)
  # activatedAt is not a YAML key -- it is stamped by the DB-backed
  # override the first time `enabled` flips false -> true.
```

| Knob | Env / YAML key | Default | Meaning |
|------|-----------------|---------|---------|
| `enabled` | `PRIORITARR_NEW_ARRIVAL_BOOST_ENABLED` / `new_arrival.enabled` | `false` | Master toggle. Ships off, like every other prioritarr feature. |
| `maxAgeDays` | `new_arrival.max_age_days` | `60` | Eligibility window on `added`, and the hold-forever backstop. |
| `suppressTag` | `new_arrival.suppress_tag` | `prioritarr:bulk` | Sonarr tag that opts a series out of the boost. |
| `forceTag` | `new_arrival.force_tag` | `prioritarr:boost` | Sonarr tag that forces a series in, overriding the age window and suppression — never the activation gate. |
| `activatedAt` | *(DB-only, stamped on first enable)* | `null` | Series added before this timestamp are never boosted. Not settable via YAML. |

---

## License

MIT.
