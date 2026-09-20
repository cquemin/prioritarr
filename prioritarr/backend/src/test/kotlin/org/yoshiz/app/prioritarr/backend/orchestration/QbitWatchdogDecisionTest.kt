package org.yoshiz.app.prioritarr.backend.orchestration

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QbitWatchdogDecisionTest {
    private val cfg = QbitWatchdogConfig(confirmTicks = 2, graceMinutes = 3, maxAttempts = 2, cooldownMinutes = 60)
    private val t0 = Instant.parse("2026-09-13T12:35:00Z")
    private val vpn = ContainerStatus(id = "vpn111", running = true, status = "running", networkMode = "t2_proxy")
    private val qbitRunning = ContainerStatus(id = "qb222", running = true, status = "running", networkMode = "container:vpn111")
    private val qbitExited = qbitRunning.copy(running = false, status = "exited")

    private fun down(container: ContainerStatus? = qbitExited, vpnStatus: ContainerStatus? = vpn) =
        QbitProbe(reachable = false, listenPort = null, forwardedPort = null, container = container, vpn = vpnStatus)

    private fun up(listen: Int? = 38482, forwarded: Int? = 38482) =
        QbitProbe(reachable = true, listenPort = listen, forwardedPort = forwarded, container = null, vpn = null)

    @Test fun healthy_and_ports_match_is_none_and_resets_state() {
        val d = decideQbitWatchdog(up(), QbitWatchdogState(downStreak = 5, attempts = 2, lastActionAt = t0), t0, cfg)
        assertEquals(QbitWatchdogAction.NONE, d.action)
        assertEquals(QbitWatchdogState(), d.state)
    }

    @Test fun reachable_with_stale_listen_port_syncs_to_forwarded_port() {
        val d = decideQbitWatchdog(up(listen = 48601, forwarded = 38482), QbitWatchdogState(), t0, cfg)
        assertEquals(QbitWatchdogAction.SYNC_PORT, d.action)
        assertEquals(38482, d.port)
    }

    @Test fun unknown_or_zero_forwarded_port_never_syncs() {
        assertEquals(QbitWatchdogAction.NONE, decideQbitWatchdog(up(listen = 48601, forwarded = null), QbitWatchdogState(), t0, cfg).action)
        // gluetun reports 0 while port forwarding is still negotiating
        assertEquals(QbitWatchdogAction.NONE, decideQbitWatchdog(up(listen = 48601, forwarded = 0), QbitWatchdogState(), t0, cfg).action)
    }

    @Test fun single_failed_probe_is_not_enough_to_act() {
        val d = decideQbitWatchdog(down(), QbitWatchdogState(), t0, cfg)
        assertEquals(QbitWatchdogAction.NONE, d.action)
        assertEquals(1, d.state.downStreak)
        assertTrue(d.reason.contains("1/2"))
    }

    @Test fun confirmed_down_with_exited_container_starts_it() {
        val d = decideQbitWatchdog(down(), QbitWatchdogState(downStreak = 1), t0, cfg)
        assertEquals(QbitWatchdogAction.START_CONTAINER, d.action)
        assertEquals(1, d.state.attempts)
        assertEquals(t0, d.state.lastActionAt)
    }

    @Test fun confirmed_down_with_running_container_restarts_it() {
        // vpn restarted underneath qbit: container "running" but its netns is dead
        val d = decideQbitWatchdog(down(container = qbitRunning), QbitWatchdogState(downStreak = 1), t0, cfg)
        assertEquals(QbitWatchdogAction.RESTART_CONTAINER, d.action)
    }

    @Test fun waits_out_the_grace_period_after_an_action() {
        val s = QbitWatchdogState(downStreak = 3, attempts = 1, lastActionAt = t0)
        val d = decideQbitWatchdog(down(), s, t0.plusSeconds(60), cfg)
        assertEquals(QbitWatchdogAction.NONE, d.action)
        assertTrue(d.reason.contains("grace"))
    }

    @Test fun escalates_to_restart_after_grace_then_exhausts_into_cooldown() {
        var s = QbitWatchdogState(downStreak = 1)
        var now = t0
        val actions = mutableListOf<QbitWatchdogAction>()
        repeat(4) {
            val d = decideQbitWatchdog(down(container = if (it == 0) qbitExited else qbitRunning), s, now, cfg)
            actions += d.action
            s = d.state
            now = now.plusSeconds(4 * 60)
        }
        assertEquals(
            listOf(
                QbitWatchdogAction.START_CONTAINER,
                QbitWatchdogAction.RESTART_CONTAINER,
                QbitWatchdogAction.EXHAUSTED,
                QbitWatchdogAction.NONE, // cooldown
            ),
            actions,
        )
        assertNotNull(s.cooldownUntil)
    }

    @Test fun vpn_not_running_is_left_to_dockers_restart_policy() {
        val d = decideQbitWatchdog(down(vpnStatus = vpn.copy(running = false, status = "restarting")), QbitWatchdogState(downStreak = 1), t0, cfg)
        assertEquals(QbitWatchdogAction.NONE, d.action)
        assertTrue(d.reason.contains("vpn"))
        assertEquals(0, d.state.attempts)
    }

    @Test fun netns_pointing_at_a_removed_vpn_container_is_reported_not_restarted() {
        val stale = qbitExited.copy(networkMode = "container:deadbeef")
        val d = decideQbitWatchdog(down(container = stale), QbitWatchdogState(downStreak = 1), t0, cfg)
        assertEquals(QbitWatchdogAction.EXHAUSTED, d.action)
        assertTrue(d.reason.contains("compose up"))
        assertNotNull(d.state.cooldownUntil)
    }

    @Test fun no_docker_proxy_means_report_only() {
        val d = decideQbitWatchdog(down(container = null, vpnStatus = null), QbitWatchdogState(downStreak = 1), t0, cfg)
        assertEquals(QbitWatchdogAction.NONE, d.action)
        assertTrue(d.reason.contains("docker"))
    }

    @Test fun recovery_clears_cooldown() {
        val d = decideQbitWatchdog(up(), QbitWatchdogState(cooldownUntil = t0.plusSeconds(3600)), t0, cfg)
        assertNull(d.state.cooldownUntil)
    }

    @Test fun is_down_only_once_confirmed() {
        assertEquals(false, QbitWatchdogState(downStreak = 1).isConfirmedDown(cfg))
        assertEquals(true, QbitWatchdogState(downStreak = 2).isConfirmedDown(cfg))
    }
}
