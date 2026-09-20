package org.yoshiz.app.prioritarr.backend.config

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

private val requiredEnv = mapOf(
    "PRIORITARR_SONARR_URL" to "http://sonarr:8989",
    "PRIORITARR_SONARR_API_KEY" to "k",
    "PRIORITARR_TAUTULLI_URL" to "http://tautulli:8181",
    "PRIORITARR_TAUTULLI_API_KEY" to "k",
    "PRIORITARR_QBIT_URL" to "http://vpn:8080",
    "PRIORITARR_SAB_URL" to "http://sabnzbd:8080",
    "PRIORITARR_SAB_API_KEY" to "k",
)

/** Parse settings from a YAML string, layered on top of defaults. Mirrors SettingsParserTest's helper. */
private fun parseSettingsFromYamlString(yaml: String): Settings {
    val file = Files.createTempFile("prioritarr-new-arrival-parser-test-", ".yaml").toFile()
    try {
        file.writeText(yaml)
        return loadSettingsFrom(requiredEnv + ("PRIORITARR_CONFIG_PATH" to file.absolutePath))
    } finally {
        file.delete()
    }
}

/**
 * Pins the env -> YAML -> DB layering for the new-arrival boost config
 * (Task 5). The DB layer itself (DbNewArrivalSource) is covered by
 * NewArrivalSourceTest; this file only covers loadSettingsFrom's two
 * lower layers.
 *
 * The [yaml_new_arrival_block_never_sets_activated_at] case is the one
 * that matters: activatedAt is deliberately owned by DbNewArrivalSource
 * alone. Nothing in the type system stops a future edit to the YAML
 * `.copy()` block from wiring `activated_at` through -- if it did, a
 * config file could widen the activation window and mass-promote the
 * whole existing library (525 series) to P1 at once. This test is the
 * guard against that regression.
 */
class NewArrivalSettingsTest {

    @Test
    fun defaults_ship_disabled() {
        val s = loadSettingsFrom(requiredEnv)
        assertEquals(false, s.newArrival.enabled, "must ship disabled")
        assertEquals(60, s.newArrival.maxAgeDays)
        assertEquals("prioritarr:bulk", s.newArrival.suppressTag)
        assertEquals("prioritarr:boost", s.newArrival.forceTag)
        assertNull(s.newArrival.activatedAt)
    }

    @Test
    fun env_toggle_enables_the_feature() {
        val s = loadSettingsFrom(
            requiredEnv + ("PRIORITARR_NEW_ARRIVAL_BOOST_ENABLED" to "true"),
        )
        assertEquals(true, s.newArrival.enabled)
    }

    @Test
    fun yaml_block_overrides_env_seeded_defaults() {
        val yaml = """
            new_arrival:
              enabled: true
              max_age_days: 30
              suppress_tag: "custom:suppress"
              force_tag: "custom:force"
        """.trimIndent()

        val settings = parseSettingsFromYamlString(yaml)

        assertEquals(true, settings.newArrival.enabled)
        assertEquals(30, settings.newArrival.maxAgeDays)
        assertEquals("custom:suppress", settings.newArrival.suppressTag)
        assertEquals("custom:force", settings.newArrival.forceTag)
    }

    @Test
    fun yaml_new_arrival_block_never_sets_activated_at() {
        val yaml = """
            new_arrival:
              enabled: true
              activated_at: "2020-01-01T00:00:00Z"
        """.trimIndent()

        val settings = parseSettingsFromYamlString(yaml)

        assertNull(
            settings.newArrival.activatedAt,
            "activatedAt must stay DB-owned; YAML must never be able to set it",
        )
    }
}
