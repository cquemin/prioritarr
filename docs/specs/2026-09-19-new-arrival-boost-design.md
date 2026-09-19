# New-Arrival Boost — Design

**Date:** 2026-09-19
**Status:** Designed

## Problem

Seerr went live at `requests.yoshiz.org` on 2026-09-19, so a show can now be
added to Sonarr from three human routes: the Seerr UI, the **+ Watchlist**
button in any Plex client (via Seerr's watchlist auto-request), and Sonarr's
own Add Series dialog.

A series added by any of those routes has `watched = 0` and every episode
missing. `computePriority` walks its cascade and the series matches nothing:

- **P1 / P2 / P3** all require `watchPct` above a threshold or
  `unwatched in 1..p3UnwatchedMax`. A brand-new show has `watched = 0` and an
  `unwatched` count equal to its entire run, so every engagement gate fails.
- **P3 returning-from-dormancy** requires `watchPct >= p2WatchPctMin`.
- **P4** requires `watched >= p4MinWatched`.

It therefore falls to the catch-all: **P5 "Full backfill / dormant"** — the
lowest band. P5 is swept last (Pass B), behind a bandwidth gate, and P5
torrents are *paused* whenever a P1 is in flight. The thing the user just
asked for is the last thing that downloads.

The ordering machinery is already correct and needs no changes:
`buildPriorityEpisodeCandidates` sorts each series' missing episodes by
`airDateUtc` ascending, and `Sweep.kt` caps the P1/P2 pass at
`P1P2_PER_SERIES_CAP = 5`. For a new show the five oldest missing episodes
*are* S01E01–E05, in order. The gap is purely which band the series lands in.

## Goal

A series a human just added downloads its first season first, in order,
ahead of the rest of the library — without the operator having to remember
to do anything at add time, and without a bulk import script dragging
hundreds of series into the top band.

### Non-goals

- **No new ordering code.** The P1/P2 episode pass already does oldest-first
  with a per-sweep cap. This design only changes which band a series is in.
- **No new priority band.** Introducing P0 would touch the sweep band filters
  (`1..2`, `3..4`, `== 5`), the enforcement tables, the DB, the UI badges,
  stats and the contract tests, for no behaviour A doesn't already deliver.
- **Not distinguishing Plex-watchlist from Seerr-UI requests.** Seerr records
  `isAutoRequest` on `MediaRequest` and prioritarr could read it later, but
  both are human intent and get identical treatment today.

## Why attribution cannot be read from Sonarr

Sonarr's `/api/v3/series` record carries `added` and `tags` but has **no
"added by" field** — it does not record what created a series. Verified
against the live instance (525 series). Attribution must therefore be
*stamped at add time*, and only some actors can stamp:

| Source | Can it tag automatically? |
|--------|---------------------------|
| Seerr UI request | Yes — `dist/api/servarr/sonarr.js:123` merges a per-server `tags` setting into every add |
| Plex watchlist | Yes — same code path |
| Sonarr UI manual add | **No** — Sonarr has no default-tag-on-add setting |
| Script / bulk import | Yes — the script owns the POST body |

The Sonarr UI is exactly the route that cannot self-identify, so a positive
"tagged by a human ⇒ boost" rule would silently miss manual adds. The
polarity is therefore **inverted**: boost is the default, and the bulk
script — the one actor under our control — opts out.

## Decision rules

### Eligibility (all must hold)

1. `series.added` is **after the feature's activation timestamp**.
2. `series.added` is within `newArrivalMaxAgeDays` of now.
3. The series does **not** carry the `prioritarr:bulk` tag.
4. There is at least one missing monitored episode.

Rule 1 is the critical safeguard. 525 series already exist, most with an
incomplete season 1; without an activation timestamp, enabling this feature
would promote the entire library to P1 at once and pause every P4/P5
download in the stack. The timestamp is written the first time the feature
is switched on and never moves after that.

Rule 4 preserves the existing "P5 Nothing to download" semantics — a series
with nothing to grab must not sit in the top band.

The `prioritarr:boost` tag forces eligibility, overriding rules 2 and 3 (but
never rule 1). It is the escape hatch for a series added through a route that
ends up suppressed.

### Release

The boost releases when **every monitored episode of the earliest monitored
non-special season is on disk**. Season 0 (specials) is excluded.

`newArrivalMaxAgeDays` is the backstop: a season with a permanently
unobtainable episode would otherwise hold P1 forever. The operator accepted
this trade-off explicitly; the max-age cap bounds the damage.

### Result

An eligible, unreleased series classifies as `P1 "New arrival"`. Everything
downstream then applies unchanged: the episode-level pass grabs the five
oldest missing episodes in order, enforcement boosts those torrents to the
top of the qBittorrent queue and pauses P4/P5, the queue janitor applies its
tighter 30-minute stall threshold, and the P1 fast sweep chases them.

## Placement in the cascade

The new branch goes **after** the existing `missing == 0 → P5 "Nothing to
download"` guard and **before** the P1 engagement gate:

```
P5 "Nothing to download"   (missing == 0)          — unchanged, stays first
P1 "New arrival"           (eligible && !released) — NEW
P1 "Live-following"        (engagement gates)      — unchanged
... rest of cascade unchanged
```

Placing it after the `missing == 0` guard means rule 4 above is satisfied
structurally rather than by an extra condition.

## Data flow

`PriorityService.buildSnapshot` already fetches the full Sonarr series object
and computes the per-episode `missing` set, so **no additional Sonarr call is
needed** for `added` or `tags`. Tag *labels* do require `GET /api/v3/tag`
(ids only appear on the series); `SonarrClient.listTags` already exists
(`Sonarr.kt:205`). That map is small and changes rarely — cache it with the
same TTL discipline as the other read-models.

`SeriesSnapshot` gains three fields:

- `addedAt: Instant?` — from `series.added`
- `tagLabels: Set<String>` — resolved from `series.tags` via the tag map
- `earliestSeasonComplete: Boolean` — computed from the `missing` set already
  built in `buildSnapshot`, over the lowest monitored season number > 0

Computing the release condition in the snapshot rather than in
`computePriority` keeps `computePriority` a pure function of the snapshot,
which is what makes it unit-testable today. That property must not be lost.

## Configuration

A `NewArrivalConfig`, following the `P5RatchetConfig` pattern exactly
(baseline from config, DB-persisted override overlaid on each read, live
edits without a restart via a `DbNewArrivalSource`):

| Knob | Default | Meaning |
|------|---------|---------|
| `enabled` | `false` | Ships off, like every other prioritarr feature |
| `maxAgeDays` | `60` | Eligibility window and the hold-forever backstop |
| `suppressTag` | `prioritarr:bulk` | Tag that opts a series out |
| `forceTag` | `prioritarr:boost` | Tag that forces a series in |
| `activatedAt` | *(set on first enable)* | Series added before this are never boosted |

`activatedAt` is written by the source the first time `enabled` flips
false → true and is never rewritten by subsequent toggles. Exactly one other
mutation is permitted: an explicit "reset activation window" action in the UI
sets it to now. No other code path may move it.

Per house convention the toggle is also exposed as
`PRIORITARR_NEW_ARRIVAL_BOOST_ENABLED`; the cadence-style knobs are not env
vars.

## UI

A Background-jobs–style card under Settings showing the toggle, the knobs,
`activatedAt`, and the list of series currently boosted with their release
progress (`n/m` episodes of season 1 on disk). The priority detail drawer
shows `P1 New arrival` with a reason string carrying `added=`, the matched
tag if any, and the season-1 progress, matching the existing pure-`k=v`
reason format the humaniser parses.

## Seerr-side configuration

Seerr's per-Sonarr-server **Tags** setting stamps `seerr` on everything it
adds. This is not consumed by the boost decision — it exists so the origin is
visible in Sonarr and the prioritarr UI, and so a future rule can treat
Seerr-originated adds differently without a migration.

Unchanged but load-bearing: **"Search for missing episodes" stays OFF on both
Sonarr entries in Seerr.** With it on, Sonarr fires a full series search the
moment Seerr adds the show and grabs every season at once, and prioritarr
never gets to order anything — the boost would be decorative.

## Error handling

- **Tag fetch fails.** Treat `tagLabels` as empty. Since boost is the
  default, a tag outage means a bulk import could be boosted — so when the
  tag map is unavailable, the boost is **skipped entirely** for that
  evaluation rather than applied blind. Fail closed, log at WARN.
- **`added` missing or unparseable.** Series is not eligible. A series
  prioritarr cannot place in time must not enter the top band.
- **Clock skew / future `added`.** Treated as eligible; the max-age window is
  a lower bound on `added`, not an upper one.
- **Feature disabled mid-boost.** Series immediately re-derive through the
  normal cascade on the next refresh. No cleanup needed — nothing is
  persisted per-series.

## Testing

`computePriority` is pure, so the cascade cases are ordinary unit tests:

- new arrival inside window, no tags → P1 New arrival
- same series, `prioritarr:bulk` tag → falls through to P5
- same series, `prioritarr:bulk` + `prioritarr:boost` → P1 (force wins)
- `added` before `activatedAt` → never boosted, even inside max-age
- `added` older than `maxAgeDays` → falls through
- earliest monitored season complete → releases, falls through to the
  normal cascade
- season 0 present and incomplete, season 1 complete → releases anyway
- `missing == 0` → P5 "Nothing to download" still wins (branch ordering)
- every existing cascade test still passes unchanged — the regression guard
  that the new branch is genuinely additive

Snapshot-level tests cover `earliestSeasonComplete` (specials excluded,
unmonitored seasons excluded) and tag-label resolution.

A contract test asserts that with the feature disabled, the classification of
the existing library is bit-identical to today's.

## Rollout

1. Ship disabled. Verify the contract test above on the live library.
2. Enable, confirming `activatedAt` is stamped and that none of the 525
   existing series move band.
3. Add one show through Seerr and watch it land `P1 New arrival`, grab
   S01E01–E05 in order, and release when season 1 completes.

## Open question deferred

Whether a Plex-watchlist add should differ from a Seerr-UI add
(`isAutoRequest` makes this readable). Both are human intent; revisit only if
watchlist adds prove noisier in practice.
