# Import-Blocked Loops, Redundant Download Copies, Corrupt Media — Design

**Date:** 2026-09-13
**Status:** Implemented

Three problems found while debugging why the day's episodes didn't download
(see also `2026-09-13-qbit-watchdog-design.md`).

## 1. Import blocked "matched to series by ID" → endless re-grab loop

### Problem

Sonarr's queue held 58 `importBlocked` items, all
`Rage.of.Bahamut.Genesis.S01E02…E12.v2.1080p-Hi10p.BluRay.FLAC5.1-CTR`,
each with:

> Found matching series via grab history, but release was matched to series
> by ID. Automatic import is not possible.

The releases were grabbed by tvdb-id search for the series "Rage of Bahamut"
(tvdb 284133). The title "Rage of Bahamut Genesis" isn't one of the series'
alternate titles, so `GET /parse` resolves no series and Sonarr refuses to
auto-import. The episodes stay missing → backfill searches again → the same
releases are grabbed again. Since 2026-05-06: **460 grabs, 1 import** (a manual
one on 07-31), every ~2–5 days, 33 in the last 14 days. SABnzbd never
overwrites, so each grab left `<name>.N` on disk: 383 folders, 623 GB.

`GET /api/v3/manualimport?downloadId=<id>` (grab-history based) resolves each
file to series 647 and the right episode with **no rejections** — what the
queue's "Manual Import" button does. (Adding `seriesId` makes Sonarr list the
series' library files instead; don't.)

prioritarr's queue janitor didn't help: its Sonarr-status rule only covers P1,
and its remedy (remove + blocklist + re-search) is wrong here — the release is
fine, only its title is unparseable.

### Design — `ImportBlockedResolver` (`import-blocked-resolver`, 30 min, LIGHT)

- Parse the queue per downloadId (`parseQueueDownloads`); consider only
  `trackedDownloadState=importBlocked` with the matched-by-ID message.
- Episodes already have files → **duplicate**: `DELETE /queue/{id}?removeFromClient=true&blocklist=false`.
- Otherwise group by episode set, pick the newest copy not pending/failed
  (`planImportBlocked`), probe by downloadId, and import only if
  `validateImportProbe` passes: non-empty, rejection-free, same series, files
  cover exactly the grabbed episodes (no half-imported packs).
- `ManualImport` command with `downloadId` on each file, importMode `auto`.
- After 15 min with no file the copy is marked failed for 24 h and the next
  copy is tried. At most 20 imports per sweep. Dry-run honoured. Audited as
  `import_blocked_import`, `import_blocked_skip`, `import_blocked_import_failed`,
  `import_blocked_remove_duplicate`.

Env `IMPORT_BLOCKED_RESOLVER_ENABLED` (default false); YAML/DB
`import_blocked_resolver_minutes`.

## 2. Redundant SAB copies from past loops

### Problem

`/storage/usenet/complete/series` held 20 releases with 7–34 copies each —
Rage of Bahamut Genesis, Cells at Work (CTR, "Invalid season or episode"),
`[TBC] Given S01`, `[GetItTwisted] Beastars S02`, `[iiPython] Eighty Six` —
about 800 GB. The other loops stopped in June–August but their copies stayed:
the orphan reaper keeps anything Sonarr can't parse, and SAB history keeps the
names "tracked".

### Design — orphan-reaper copy dedupe (`orphanReaperDedupeCopies`, default false)

Before classifying entries, group directories by name minus SAB's `.N` suffix
(`planRedundantCopies`). In each group of 2+: keep every *active* copy (qBit
torrent, SAB **queue** item, or a folder on a Sonarr queue item's
`outputPath`); if none is active keep the newest. Delete the rest, but only
copies within 1% of a kept copy's size — so distinct releases whose names
collide after stripping (`Movie.DTS.5` / `Movie.DTS.5.1`) are never touched.
One copy of every release always survives. If any active-download source
can't be read, dedupe is skipped for that sweep.

## 3. Corrupt video files re-probed every sweep

### Problem

sub-extract logged `EBML header parsing failed … Invalid data found when
processing input` for the same 18 anime files every sweep, counting them as
errors. None starts with the Matroska magic `1A 45 DF A3` — the first bytes
are random, one is the text `Tue Nov 30 18:08` — and all have an mtime of
2021-12-06/07: damage from an old disk incident. Plex can't play them; Sonarr
doesn't notice. A header scan of the whole library (anime, series, movies)
found 62 such files, 44.5 GB.

### Design

- `FfmpegSubtitleIo.probe` marks `FfmpegProbeException.corrupt` when stderr
  matches `isCorruptProbeOutput` (Invalid data / EBML header / moov atom).
- `SubtitleExtractor` counts those as `corrupt` (not `errors`), hands them to
  `onCorrupt`, and skips files `knownCorrupt` without probing.
- `CorruptMediaRemediator` remembers each file by (size, mtime) — a replaced
  file is re-probed automatically — and logs/audits it once
  (`corrupt_media_detected`). With `subExtractReplaceCorrupt` (default false)
  it additionally requires the header check to agree, Sonarr to own the file
  (series path prefix → `/episodefile`), and a monitored episode; then deletes
  the episode file through Sonarr (recycle bin applies) and runs
  `EpisodeSearch`. Max 5 replacements per hour; the rest retry next sweep.

Env `SUB_EXTRACT_REPLACE_CORRUPT` (default false).

## Testing

`ImportBlockedModelTest`, `ImportBlockedResolverTest`, `RedundantCopiesTest`,
`CorruptMediaTest`, `SubtitleExtractorCorruptTest`.
