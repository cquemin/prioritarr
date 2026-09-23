package org.yoshiz.app.prioritarr.backend.orchestration

import kotlinx.coroutines.test.runTest
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class QbitWatchdogReconcilerTest {
    private val cfg = QbitWatchdogConfig(confirmTicks = 2, graceMinutes = 3, maxAttempts = 2, cooldownMinutes = 60)
    private val t0 = Instant.parse("2026-09-13T12:35:00Z")
    private val vpn = ContainerStatus("vpn111", true, "running", "t2_proxy")
    private val exited = ContainerStatus("qb222", false, "exited", "container:vpn111")

    private class Calls {
        val started = mutableListOf<String>()
        val restarted = mutableListOf<String>()
        val ports = mutableListOf<Int>()
    }

    private fun watchdog(
        reachable: () -> Boolean,
        listenPort: () -> Int? = { 38482 },
        forwarded: () -> Int? = { 38482 },
        container: () -> ContainerStatus? = { exited },
        vpnStatus: () -> ContainerStatus? = { vpn },
        clock: () -> Instant,
        calls: Calls,
        docker: Boolean = true,
        dryRun: Boolean = false,
    ) = QbitWatchdog(
        ping = { if (!reachable()) throw RuntimeException("Connection refused") },
        getListenPort = { listenPort() },
        setListenPort = { calls.ports += it },
        forwardedPort = { forwarded() },
        inspect = if (docker) ({ name -> if (name == "qbittorrent") container() else vpnStatus() }) else null,
        startContainer = { calls.started += it },
        restartContainer = { calls.restarted += it },
        containerNames = { "qbittorrent" to "vpn" },
        now = clock,
        cfg = { cfg },
        dryRun = { dryRun },
    )

    @Test fun exited_container_is_started_after_confirmation() = runTest {
        val calls = Calls()
        var clock = t0
        val w = watchdog(reachable = { false }, clock = { clock }, calls = calls)
        val first = w.reconcile()
        assertTrue(first.noop)
        assertTrue(calls.started.isEmpty())
        assertFalse(w.isConfirmedDown())
        clock = clock.plusSeconds(60)
        w.reconcile()
        assertEquals(listOf("qbittorrent"), calls.started)
        assertTrue(w.isConfirmedDown())
    }

    @Test fun login_failure_never_restarts_qbit() = runTest {
        // qBit answered — our credentials are wrong (or the login guard
        // paused). Restarting can't fix that and would interrupt downloads.
        val calls = Calls()
        var clock = t0
        val w = QbitWatchdog(
            ping = { throw org.yoshiz.app.prioritarr.backend.clients.QbitAuthException("Stopped logging in") },
            getListenPort = { 38482 }, setListenPort = { calls.ports += it }, forwardedPort = { 38482 },
            inspect = { exited }, startContainer = { calls.started += it }, restartContainer = { calls.restarted += it },
            containerNames = { "qbittorrent" to "vpn" }, now = { clock }, cfg = { cfg }, dryRun = { false },
        )
        repeat(4) {
            val out = w.reconcile()
            assertTrue(out.noop)
            assertTrue(out.summary!!.contains("login failing"))
            clock = clock.plusSeconds(120)
        }
        assertTrue(calls.started.isEmpty() && calls.restarted.isEmpty())
        assertFalse(w.isConfirmedDown())
    }

    @Test fun stale_listen_port_is_synced_when_reachable() = runTest {
        val calls = Calls()
        val w = watchdog(reachable = { true }, listenPort = { 48601 }, forwarded = { 38482 }, clock = { t0 }, calls = calls)
        val out = w.reconcile()
        assertEquals(listOf(38482), calls.ports)
        assertFalse(out.noop)
    }

    @Test fun healthy_is_noop_and_skips_docker_inspect() = runTest {
        val calls = Calls()
        var inspected = 0
        val w = watchdog(
            reachable = { true },
            container = { inspected++; exited },
            clock = { t0 },
            calls = calls,
        )
        val out = w.reconcile()
        assertTrue(out.noop)
        assertEquals("healthy", out.summary)
        assertEquals(0, inspected)
    }

    @Test fun failed_forwarded_port_probe_does_not_block_health() = runTest {
        val calls = Calls()
        val w = watchdog(reachable = { true }, listenPort = { 1 }, forwarded = { throw RuntimeException("401") }, clock = { t0 }, calls = calls)
        val out = w.reconcile()
        assertTrue(out.noop)
        assertTrue(calls.ports.isEmpty())
    }

    @Test fun dry_run_decides_but_calls_nothing() = runTest {
        val calls = Calls()
        var clock = t0
        val w = watchdog(reachable = { false }, clock = { clock }, calls = calls, dryRun = true)
        w.reconcile(); clock = clock.plusSeconds(60)
        val out = w.reconcile()
        assertTrue(out.summary!!.contains("start"))
        assertTrue(calls.started.isEmpty())
    }

    @Test fun without_docker_proxy_it_only_reports() = runTest {
        val calls = Calls()
        var clock = t0
        val w = watchdog(reachable = { false }, clock = { clock }, calls = calls, docker = false)
        w.reconcile(); clock = clock.plusSeconds(60)
        val out = w.reconcile()
        assertTrue(out.summary!!.contains("docker"))
        assertTrue(calls.started.isEmpty() && calls.restarted.isEmpty())
        assertTrue(w.isConfirmedDown())
    }

    @Test fun inspect_failure_is_treated_as_unknown_state() = runTest {
        val calls = Calls()
        var clock = t0
        val w = watchdog(reachable = { false }, container = { throw RuntimeException("proxy 403") }, clock = { clock }, calls = calls)
        w.reconcile(); clock = clock.plusSeconds(60)
        w.reconcile()
        assertTrue(calls.started.isEmpty())
    }

    @Test fun recovery_clears_confirmed_down() = runTest {
        val calls = Calls()
        var clock = t0
        var up = false
        val w = watchdog(reachable = { up }, clock = { clock }, calls = calls)
        w.reconcile(); clock = clock.plusSeconds(60)
        w.reconcile()
        assertTrue(w.isConfirmedDown())
        up = true
        w.reconcile()
        assertFalse(w.isConfirmedDown())
    }
}
