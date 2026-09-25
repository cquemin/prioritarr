package org.yoshiz.app.prioritarr.backend.reconcile

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Re-writing every kept orphan on every sweep put ~3.6M identical
 * orphan_reaper_keep rows into audit_log. A keep is persisted only when
 * it tells the operator something new, or once a day so the Orphans
 * panel (latest 500 reaper rows) still lists it.
 */
class OrphanKeepThrottleTest {
    private val t0 = Instant.parse("2026-09-25T12:00:00Z")

    @Test fun first_sighting_is_persisted() =
        assertTrue(shouldPersistKeep(null, "Sonarr can't parse this file", t0))

    @Test fun same_reason_within_a_day_is_not() =
        assertFalse(shouldPersistKeep("Sonarr can't parse this file" to t0, "Sonarr can't parse this file", t0.plusSeconds(23 * 3600)))

    @Test fun a_changed_reason_is_persisted_immediately() =
        assertTrue(shouldPersistKeep("Sonarr can't parse this file" to t0, "sonarr probe failed: timeout", t0.plusSeconds(60)))

    @Test fun an_unchanged_keep_is_re_logged_daily() =
        assertTrue(shouldPersistKeep("Sonarr can't parse this file" to t0, "Sonarr can't parse this file", t0.plusSeconds(24 * 3600)))
}
