package org.yoshiz.app.prioritarr.backend.orchestration

import java.time.Instant

/** Tunables for the qBittorrent watchdog decision. */
data class QbitWatchdogConfig(
    /** Consecutive failed probes before qBittorrent counts as down (debounces a blip). */
    val confirmTicks: Int,
    /** After a start/restart, how long to wait before judging it failed. */
    val graceMinutes: Int,
    /** Container start/restart attempts per incident before giving up. */
    val maxAttempts: Int,
    /** Hold-off after the ladder is exhausted before trying again. */
    val cooldownMinutes: Int,
)

/** Docker's view of one container, reduced to what the watchdog needs. */
data class ContainerStatus(
    val id: String,
    val running: Boolean,
    /** Docker `State.Status`: running / exited / restarting / created / … */
    val status: String,
    /** Docker `HostConfig.NetworkMode`, e.g. `container:<vpn id>`. */
    val networkMode: String?,
)

/** Everything observed in one tick. */
data class QbitProbe(
    /** qBittorrent's Web API answered. */
    val reachable: Boolean,
    /** qBittorrent's configured listen port; null when unreachable or unknown. */
    val listenPort: Int?,
    /** Port the VPN forwards to us; null when gluetun isn't configured or the probe failed. */
    val forwardedPort: Int?,
    /** qBittorrent container state; null when there is no docker proxy or inspect failed. */
    val container: ContainerStatus?,
    /** VPN container state; null when unknown. */
    val vpn: ContainerStatus?,
)

/** State carried between ticks by the reconciler. */
data class QbitWatchdogState(
    val downStreak: Int = 0,
    val attempts: Int = 0,
    val lastActionAt: Instant? = null,
    val cooldownUntil: Instant? = null,
) {
    /** True once enough consecutive probes failed that qBittorrent is really down. */
    fun isConfirmedDown(cfg: QbitWatchdogConfig): Boolean = downStreak >= cfg.confirmTicks
}

enum class QbitWatchdogAction { NONE, SYNC_PORT, START_CONTAINER, RESTART_CONTAINER, EXHAUSTED }

data class QbitWatchdogDecision(
    val action: QbitWatchdogAction,
    val state: QbitWatchdogState,
    val reason: String,
    /** Listen port to set when [action] is [QbitWatchdogAction.SYNC_PORT]. */
    val port: Int? = null,
)

/**
 * Pure decision for keeping qBittorrent usable behind the gluetun VPN.
 *
 * qBittorrent runs with `network_mode: service:vpn`. Observed 2026-09-13:
 * Docker Desktop came up at login, tried to start qbittorrent before its
 * VPN container was ready, left it `Exited (255)` and never retried —
 * neither the restart policy nor autoheal covers a container that failed
 * to start. For ~4h every grab failed with "Connection refused (vpn:6880)".
 * Gluetun's port-forward hook had also fired while qBittorrent was down,
 * so after a manual start it listened on a stale port and every torrent
 * stalled with no incoming peers.
 *
 * Reachable:
 *  - listen port != the port the VPN forwards → SYNC_PORT; else NONE.
 *    Any reachable tick ends the incident and clears the state.
 * Unreachable, after [QbitWatchdogConfig.confirmTicks] consecutive probes:
 *  - no container info (no docker proxy) → NONE, report only.
 *  - VPN container not running → NONE; Docker's restart policy owns it,
 *    and restarting qbittorrent can't join a stopped namespace anyway.
 *  - network namespace points at a VPN container id that no longer exists
 *    (VPN was recreated) → EXHAUSTED: only `compose up` can re-point it.
 *  - otherwise START_CONTAINER when exited, RESTART_CONTAINER when running
 *    (its netns died with a VPN restart), one per grace window, up to
 *    [QbitWatchdogConfig.maxAttempts]; then EXHAUSTED + cooldown.
 */
fun decideQbitWatchdog(
    probe: QbitProbe,
    state: QbitWatchdogState,
    now: Instant,
    cfg: QbitWatchdogConfig,
): QbitWatchdogDecision {
    if (probe.reachable) {
        val fwd = probe.forwardedPort
        val listen = probe.listenPort
        if (fwd != null && fwd > 0 && listen != null && listen != fwd) {
            return QbitWatchdogDecision(
                QbitWatchdogAction.SYNC_PORT, QbitWatchdogState(),
                "listen port $listen != VPN forwarded port $fwd; syncing", port = fwd,
            )
        }
        return QbitWatchdogDecision(QbitWatchdogAction.NONE, QbitWatchdogState(), "healthy")
    }

    val s = state.copy(downStreak = state.downStreak + 1)
    if (!s.isConfirmedDown(cfg)) {
        return QbitWatchdogDecision(QbitWatchdogAction.NONE, s, "qbittorrent unreachable (${s.downStreak}/${cfg.confirmTicks})")
    }
    if (s.cooldownUntil != null && now.isBefore(s.cooldownUntil)) {
        return QbitWatchdogDecision(QbitWatchdogAction.NONE, s, "qbittorrent down; ladder exhausted, cooldown until ${s.cooldownUntil}")
    }
    val container = probe.container
        ?: return QbitWatchdogDecision(QbitWatchdogAction.NONE, s, "qbittorrent down; container state unknown (no docker proxy?), not acting")

    val vpn = probe.vpn
    if (vpn != null && !vpn.running) {
        return QbitWatchdogDecision(QbitWatchdogAction.NONE, s, "qbittorrent down; vpn container is ${vpn.status}, waiting for it")
    }
    val netnsTarget = container.networkMode?.takeIf { it.startsWith("container:") }?.removePrefix("container:")
    if (vpn != null && netnsTarget != null && netnsTarget != vpn.id) {
        val until = now.plusSeconds(cfg.cooldownMinutes * 60L)
        return QbitWatchdogDecision(
            QbitWatchdogAction.EXHAUSTED,
            s.copy(attempts = 0, lastActionAt = null, cooldownUntil = until),
            "qbittorrent's network namespace points at a removed vpn container (${netnsTarget.take(12)}); " +
                "a restart cannot fix it — run `docker compose up -d qbittorrent`; cooldown until $until",
        )
    }

    val last = s.lastActionAt
    if (last != null && now.isBefore(last.plusSeconds(cfg.graceMinutes * 60L))) {
        return QbitWatchdogDecision(QbitWatchdogAction.NONE, s, "qbittorrent down; waiting out grace after attempt ${s.attempts}")
    }
    if (s.attempts >= cfg.maxAttempts) {
        val until = now.plusSeconds(cfg.cooldownMinutes * 60L)
        return QbitWatchdogDecision(
            QbitWatchdogAction.EXHAUSTED,
            s.copy(attempts = 0, lastActionAt = null, cooldownUntil = until),
            "qbittorrent still down after ${s.attempts} container attempt(s); cooldown until $until",
        )
    }
    val next = s.copy(attempts = s.attempts + 1, lastActionAt = now, cooldownUntil = null)
    return if (container.running) {
        QbitWatchdogDecision(QbitWatchdogAction.RESTART_CONTAINER, next, "qbittorrent unreachable but container running; restart (attempt ${next.attempts})")
    } else {
        QbitWatchdogDecision(QbitWatchdogAction.START_CONTAINER, next, "qbittorrent container ${container.status}; start (attempt ${next.attempts})")
    }
}
