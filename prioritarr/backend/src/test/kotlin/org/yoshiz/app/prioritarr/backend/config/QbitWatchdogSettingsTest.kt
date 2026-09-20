package org.yoshiz.app.prioritarr.backend.config

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class QbitWatchdogSettingsTest {
    private fun base() = Settings(
        sonarrUrl = "x", sonarrApiKey = "x", tautulliUrl = "x", tautulliApiKey = "x",
        qbitUrl = "x", sabUrl = "x", sabApiKey = "x",
    )

    private val requiredEnv = mapOf(
        "PRIORITARR_SONARR_URL" to "x", "PRIORITARR_SONARR_API_KEY" to "x",
        "PRIORITARR_TAUTULLI_URL" to "x", "PRIORITARR_TAUTULLI_API_KEY" to "x",
        "PRIORITARR_QBIT_URL" to "x", "PRIORITARR_SAB_URL" to "x", "PRIORITARR_SAB_API_KEY" to "x",
    )

    @Test fun defaults_are_safe_and_disabled() {
        val s = base()
        assertEquals(false, s.qbitWatchdogEnabled)
        assertEquals(true, s.qbitWatchdogPauseSearches)
        assertEquals("qbittorrent", s.qbitContainerName)
        assertEquals("vpn", s.vpnContainerName)
        assertNull(s.gluetunControlUrl)
        assertEquals(2, s.intervals.qbitWatchdogIntervalMinutes)
        assertEquals(3, s.intervals.qbitWatchdogGraceMinutes)
        assertEquals(60, s.intervals.qbitWatchdogCooldownMinutes)
    }

    @Test fun env_enables_and_names_containers() {
        val s = loadSettingsFrom(requiredEnv + mapOf(
            "PRIORITARR_QBIT_WATCHDOG_ENABLED" to "true",
            "PRIORITARR_QBIT_WATCHDOG_PAUSE_SEARCHES" to "false",
            "PRIORITARR_VPN_CONTAINER_NAME" to "gluetun",
            "PRIORITARR_GLUETUN_CONTROL_URL" to "http://vpn:8000",
        ))
        assertEquals(true, s.qbitWatchdogEnabled)
        assertEquals(false, s.qbitWatchdogPauseSearches)
        assertEquals("gluetun", s.vpnContainerName)
        assertEquals("http://vpn:8000", s.gluetunControlUrl)
    }

    @Test fun override_applies_enable_and_timers() {
        val merged = applySettingsOverride(
            base(),
            EditableSettings(qbitWatchdogEnabled = true, qbitWatchdogGraceMinutes = 5, qbitWatchdogPauseSearches = false),
        )
        assertEquals(true, merged.qbitWatchdogEnabled)
        assertEquals(false, merged.qbitWatchdogPauseSearches)
        assertEquals(5, merged.intervals.qbitWatchdogGraceMinutes)
        assertEquals(60, merged.intervals.qbitWatchdogCooldownMinutes)
    }
}
