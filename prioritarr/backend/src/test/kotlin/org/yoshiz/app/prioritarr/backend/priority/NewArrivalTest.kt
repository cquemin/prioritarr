package org.yoshiz.app.prioritarr.backend.priority

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NewArrivalTest {

    /** Sonarr /api/v3/episode shape, trimmed to the fields we read. */
    private fun episodes(vararg rows: Triple<Int, Boolean, Boolean>): JsonArray {
        val items = rows.joinToString(",") { (season, monitored, hasFile) ->
            """{"seasonNumber":$season,"monitored":$monitored,"hasFile":$hasFile}"""
        }
        return Json.parseToJsonElement("[$items]") as JsonArray
    }

    @Test fun earliest_season_incomplete_when_an_episode_is_missing() {
        val eps = episodes(
            Triple(1, true, true),
            Triple(1, true, false),
            Triple(2, true, false),
        )
        assertFalse(earliestMonitoredSeasonComplete(eps, setOf(1, 2)))
    }

    @Test fun earliest_season_complete_when_all_its_episodes_have_files() {
        val eps = episodes(
            Triple(1, true, true),
            Triple(1, true, true),
            Triple(2, true, false),
        )
        assertTrue(earliestMonitoredSeasonComplete(eps, setOf(1, 2)))
    }

    @Test fun specials_are_excluded_from_earliest_season() {
        // Season 0 incomplete, season 1 complete -> released anyway.
        val eps = episodes(
            Triple(0, true, false),
            Triple(1, true, true),
        )
        assertTrue(earliestMonitoredSeasonComplete(eps, setOf(0, 1)))
    }

    @Test fun unmonitored_seasons_are_ignored() {
        // Season 1 is not monitored, so season 2 is the earliest one.
        val eps = episodes(
            Triple(1, true, false),
            Triple(2, true, true),
        )
        assertTrue(earliestMonitoredSeasonComplete(eps, setOf(2)))
    }

    @Test fun unmonitored_episodes_within_the_season_are_ignored() {
        val eps = episodes(
            Triple(1, true, true),
            Triple(1, false, false),
        )
        assertTrue(earliestMonitoredSeasonComplete(eps, setOf(1)))
    }

    @Test fun no_monitored_seasons_is_not_complete() {
        assertFalse(earliestMonitoredSeasonComplete(episodes(), emptySet()))
    }

    @Test fun tag_labels_resolve_and_drop_unknown_ids() {
        val map = mapOf(1L to "prioritarr:bulk", 2L to "seerr")
        assertEquals(setOf("prioritarr:bulk", "seerr"), resolveTagLabels(listOf(1L, 2L, 99L), map))
    }

    @Test fun tag_labels_empty_when_series_has_no_tags() {
        assertEquals(emptySet(), resolveTagLabels(emptyList(), mapOf(1L to "x")))
    }

    @Test fun tag_labels_are_lowercased_so_downstream_matching_is_case_insensitive() {
        // Sonarr preserves whatever case a tag was created with (hand-typed
        // via the Sonarr UI, or autocreated). isNewArrival's own
        // case-folding only covers the *configured* tag, so this side of
        // the match must be normalised here -- Important 2.
        val map = mapOf(1L to "Prioritarr:Bulk", 2L to "SEERR")
        assertEquals(setOf("prioritarr:bulk", "seerr"), resolveTagLabels(listOf(1L, 2L), map))
    }

    @Test fun snapshot_defaults_keep_existing_construction_sites_working() {
        val s = SeriesSnapshot(
            seriesId = 1,
            title = "T",
            tvdbId = 1,
            monitoredSeasons = 1,
            monitoredEpisodesAired = 1,
            monitoredEpisodesWatched = 0,
            lastWatchedAt = null,
            episodeReleaseDate = null,
            previousEpisodeReleaseDate = null,
        )
        assertNull(s.addedAt)
        assertEquals(emptySet(), s.tagLabels)
        assertFalse(s.earliestSeasonComplete)
        assertFalse(s.tagsDegraded)
    }
}
