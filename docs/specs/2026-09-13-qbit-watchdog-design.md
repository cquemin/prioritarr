# qBittorrent Watchdog — Design

**Date:** 2026-09-13
**Status:** Implemented

## Problem

On 2026-09-13 none of the day's three new episodes downloaded. Windows rebooted
at 05:41 but Docker Desktop only started at ~08:34 (user login). qBittorrent
runs with `network_mode: service:vpn`; Docker started it before the gluetun
container was up, it ended `Exited (255)`, and nothing retried:

- the `unless-stopped` restart policy does not re-run a container that failed
  to *start* on daemon boot;
- autoheal only restarts running containers that report unhealthy;
- the UpdateStack at-startup task had run at 05:57, found the daemon
  unreachable and aborted.

For ~4 h every grab failed with `Connection refused (vpn:6880)`. prioritarr's
queue-janitor and orphan-reaper logged the same error every few minutes as a
WARN and nothing acted. Meanwhile searches kept firing: P1 searches for an
episode not yet released looked "stuck" to the Sonarr watchdog, which restarted
Sonarr, and the backfill burst after the restart hit Prowlarr's query limits —
Nyaa/SubsPlease/LimeTorrents/DrunkenSlug backed off 15–30 min, EZTV 24 h.

After a manual `docker start qbittorrent` a second fault appeared: gluetun's
`VPN_PORT_FORWARDING_UP_COMMAND` (which sets qBittorrent's `listen_port`) had
fired while qBittorrent was down, so it listened on 48601 while the VPN
forwarded 38482. Every torrent showed "stalled with no connections".

## Goal

Detect both faults from outside and apply the manual fixes automatically,
with the same confirm → act → grace → cooldown discipline as the Sonarr and
Plex watchdogs, and stop spending indexer quota while nothing can download.

### Non-goals

- Recreating containers. The docker-socket-proxy grants start/restart only;
  when the VPN was *recreated* (new container id) qBittorrent's namespace
  points at a dead id and only `docker compose up -d qbittorrent` fixes it.
  The watchdog reports that case.
- Managing the VPN container. Its own restart policy owns it.

## Detection

`QbitWatchdog`, `LIGHT`, every `qbitWatchdogIntervalMinutes` (default **2**):

1. `GET /api/v2/app/version`. Success → *reachable*.
2. Reachable: read `listen_port` from `/api/v2/app/preferences` and the
   forwarded port from gluetun `GET /v1/portforward` (when
   `GLUETUN_CONTROL_URL` is set). Either read failing only disables port sync.
3. Unreachable: `GET /containers/{qbittorrent,vpn}/json` through the docker
   proxy (skipped when no proxy is configured; a failed inspect = unknown).

## Decision (`decideQbitWatchdog`, pure)

| Condition | Action |
|---|---|
| reachable, forwarded port > 0 and ≠ listen port | `SYNC_PORT` → `setPreferences {"listen_port":N}`; state reset |
| reachable otherwise | `NONE` ("healthy"); state reset |
| unreachable, streak < 2 | `NONE` (debounce) |
| in cooldown | `NONE` |
| container state unknown | `NONE` — report only |
| vpn container not running | `NONE` — wait for its restart policy |
| qbit `NetworkMode` is `container:<id>` and `<id>` ≠ current vpn id | `EXHAUSTED` + cooldown, reason names `compose up` |
| last attempt younger than `qbitWatchdogGraceMinutes` (default **3**) | `NONE` |
| attempts ≥ 2 | `EXHAUSTED` → cooldown `qbitWatchdogCooldownMinutes` (default **60**) |
| container exited | `START_CONTAINER` |
| container running (netns died with a vpn restart) | `RESTART_CONTAINER` |

`POST /containers/{name}/start` treats 304 (already running) as success.

## Search pause

`QbitWatchdog.isConfirmedDown()` is true while the streak ≥ 2. When
`qbitWatchdogEnabled && qbitWatchdogPauseSearches` (default true) the
backfill, P1-fast (incl. its janitor pass) and cutoff jobs return
`skipped: qbittorrent is down (qbit-watchdog)` instead of searching.

## Related fix

`QBitClient.request` only re-logged in on 401/403 if it had never logged in.
A qBittorrent restart drops every session, so with auth enabled prioritarr
would have been locked out after the watchdog's first restart. It now
re-logs in on any 401/403 (one retry per call).

## Settings

Env: `QBIT_WATCHDOG_ENABLED` (false), `QBIT_WATCHDOG_PAUSE_SEARCHES` (true),
`QBIT_CONTAINER_NAME` (`qbittorrent`), `VPN_CONTAINER_NAME` (`vpn`),
`GLUETUN_CONTROL_URL` (unset = no port sync); shares `DOCKER_PROXY_URL`.
YAML/DB: `qbit_watchdog_interval_minutes`, `qbit_watchdog_grace_minutes`,
`qbit_watchdog_cooldown_minutes`. Enabled / pause / intervals are
live-editable.

gluetun must allow the route for unauthenticated callers in
`/gluetun/auth/config.toml`: `"GET /v1/portforward"`.

## Testing

- `QbitWatchdogDecisionTest` — every row above, full start → restart →
  exhausted → cooldown sequence, recovery clears cooldown.
- `QbitWatchdogReconcilerTest` — confirm-then-start, port sync, healthy tick
  skips docker, forwarded-port failure, dry-run, no proxy, inspect failure.
- `DockerRestartClientTest`, `GluetunClientTest`, `QBitClientTest`
  (re-login after restart, listen-port read/write).
