package org.yoshiz.app.prioritarr.backend.orchestration

import org.slf4j.LoggerFactory
import org.yoshiz.app.prioritarr.backend.scheduler.JobOutcome
import java.time.Instant

private val logger = LoggerFactory.getLogger("QbitWatchdog")

/**
 * Keeps qBittorrent alive and reachable behind the VPN: starts/restarts its
 * container when the Web API stays unreachable, and re-syncs its listen port
 * to the port gluetun forwards. Stateful across ticks; construct once and
 * call [reconcile] each tick. Dependencies are narrow suspend seams so the
 * loop is unit-testable without HTTP. See docs/specs/2026-09-13-qbit-watchdog-design.md.
 *
 * @param ping throws when qBittorrent's Web API is unreachable.
 * @param forwardedPort the VPN's forwarded port, or null when not configured.
 * @param inspect container state by name, or null when no docker proxy is
 *        configured — the watchdog then only reports.
 * @param containerNames (qbittorrent, vpn) container names, read live.
 */
class QbitWatchdog(
    private val ping: suspend () -> Unit,
    private val getListenPort: suspend () -> Int?,
    private val setListenPort: suspend (Int) -> Unit,
    private val forwardedPort: suspend () -> Int?,
    private val inspect: (suspend (name: String) -> ContainerStatus?)?,
    private val startContainer: suspend (name: String) -> Unit,
    private val restartContainer: suspend (name: String) -> Unit,
    private val containerNames: () -> Pair<String, String>,
    private val now: () -> Instant,
    private val cfg: () -> QbitWatchdogConfig,
    private val dryRun: () -> Boolean,
) {
    @Volatile private var state = QbitWatchdogState()

    /**
     * True while qBittorrent is confirmed down. Search jobs consult this so
     * they don't spend indexer quota finding releases nobody can download
     * (on 2026-09-13 that burned through Prowlarr's limits and locked every
     * indexer out for 15–30 min, one of them for a day).
     */
    fun isConfirmedDown(): Boolean = state.isConfirmedDown(cfg())

    suspend fun reconcile(): JobOutcome {
        val tick = now()
        val config = cfg()
        val (qbitName, vpnName) = containerNames()

        val reachable = try {
            ping(); true
        } catch (e: org.yoshiz.app.prioritarr.backend.clients.QbitAuthException) {
            // qBit answered — it's our credentials that are wrong (or the
            // login guard has paused). A restart can't fix that and would
            // only interrupt downloads, so report it and leave state alone.
            logger.warn("qbit-watchdog: qBittorrent is up but login failed: {}", e.message)
            return JobOutcome(summary = "qBittorrent up, login failing: ${e.message}", noop = true)
        } catch (e: Exception) {
            logger.debug("qbit-watchdog: ping failed: {}", e.message)
            false
        }

        val probe = if (reachable) {
            QbitProbe(
                reachable = true,
                listenPort = runCatching { getListenPort() }
                    .onFailure { logger.warn("qbit-watchdog: reading listen port failed: {}", it.message) }
                    .getOrNull(),
                forwardedPort = runCatching { forwardedPort() }
                    .onFailure { logger.warn("qbit-watchdog: reading VPN forwarded port failed: {}", it.message) }
                    .getOrNull(),
                container = null,
                vpn = null,
            )
        } else {
            QbitProbe(
                reachable = false,
                listenPort = null,
                forwardedPort = null,
                container = inspectOrNull(qbitName),
                vpn = inspectOrNull(vpnName),
            )
        }

        val decision = decideQbitWatchdog(probe, state, tick, config)
        state = decision.state
        val dry = dryRun()

        return when (decision.action) {
            QbitWatchdogAction.NONE -> {
                if (!reachable && state.isConfirmedDown(config)) logger.warn("qbit-watchdog: {}", decision.reason)
                JobOutcome(summary = decision.reason, noop = true)
            }

            QbitWatchdogAction.SYNC_PORT -> {
                if (dry) {
                    logger.info("qbit-watchdog: would {} [DRY RUN]", decision.reason)
                } else {
                    logger.warn("qbit-watchdog: {}", decision.reason)
                    setListenPort(decision.port!!)
                }
                JobOutcome(summary = decision.reason)
            }

            QbitWatchdogAction.START_CONTAINER, QbitWatchdogAction.RESTART_CONTAINER -> {
                val start = decision.action == QbitWatchdogAction.START_CONTAINER
                if (dry) {
                    logger.info("qbit-watchdog: would {} [DRY RUN]", decision.reason)
                } else {
                    logger.warn("qbit-watchdog: {}", decision.reason)
                    if (start) startContainer(qbitName) else restartContainer(qbitName)
                }
                JobOutcome(summary = decision.reason)
            }

            QbitWatchdogAction.EXHAUSTED -> {
                logger.error("qbit-watchdog: {}", decision.reason)
                JobOutcome(summary = decision.reason)
            }
        }
    }

    private suspend fun inspectOrNull(name: String): ContainerStatus? {
        val fn = inspect ?: return null
        return try {
            fn(name)
        } catch (e: Exception) {
            logger.warn("qbit-watchdog: inspect {} failed: {}", name, e.message)
            null
        }
    }
}
