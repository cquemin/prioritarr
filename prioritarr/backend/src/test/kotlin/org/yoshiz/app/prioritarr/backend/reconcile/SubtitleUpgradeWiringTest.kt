package org.yoshiz.app.prioritarr.backend.reconcile

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SubtitleUpgradeWiringTest {
    private fun obj(s: String): JsonObject = Json.parseToJsonElement(s).jsonObject
    private fun arr(s: String): JsonArray = Json.parseToJsonElement(s) as JsonArray

    @Test fun release_is_parsed_from_sonarr_shape() {
        val r = releaseOptionOf(obj("""{"guid":"g","indexerId":4,"title":"Show S01E09 1080p CR WEB-DL (Multi-Subs)",
            "quality":{"quality":{"name":"WEBDL-1080p","resolution":1080}},"qualityWeight":1500,"customFormatScore":150,
            "protocol":"torrent","seeders":101,"languages":[{"id":8,"name":"Japanese"}],
            "rejections":["Existing file meets cutoff: SDTV"],"downloadAllowed":true}"""))!!
        assertEquals(1080, r.resolution)
        assertEquals(101, r.seeders)
        assertEquals(listOf("Japanese"), r.languages)
        assertEquals(listOf("Existing file meets cutoff: SDTV"), r.rejections)
    }

    @Test fun usenet_release_has_no_seeders_and_disallowed_is_dropped() {
        assertNull(releaseOptionOf(obj("""{"guid":"g","indexerId":1,"title":"x","protocol":"usenet"}"""))!!.seeders)
        assertNull(releaseOptionOf(obj("""{"guid":"g","indexerId":1,"title":"x","downloadAllowed":false}""")))
    }

    @Test fun queue_record_matched_by_episode_and_title_then_by_download_id() {
        val q = arr("""[{"episodeId":5,"title":"Other","downloadId":"A","trackedDownloadState":"downloading"},
            {"episodeId":5,"title":"Show.S01E09.1080p.CR.WEB-DL.(Multi-Subs)","downloadId":"B","trackedDownloadState":"importBlocked",
             "statusMessages":[{"title":"Show.S01E09.mkv","messages":["Not an upgrade for existing episode file(s)"]}]}]""")
        val p = pendingDownloadOf(q, 5, "Show S01E09 1080p CR WEB-DL (Multi-Subs)", null)!!
        assertEquals("B", p.downloadId)
        assertEquals("importBlocked", p.state)
        assertTrue(p.messages.any(::isQualityOnlyRejection))
        assertEquals("A", pendingDownloadOf(q, 5, "whatever", "a")!!.downloadId)
        assertNull(pendingDownloadOf(q, 6, "Other", null))
    }

    @Test fun candidate_needs_a_file_and_reads_resolution() {
        val c = upgradeCandidateOf(9, obj("""{"id":45340,"hasFile":true,"episodeFile":{"id":49352,"path":"/s/a.mkv",
            "sceneName":"[ToonsHub] x","quality":{"quality":{"resolution":1080}}}}"""), 2)!!
        assertEquals(49352, c.episodeFileId)
        assertEquals(1080, c.resolution)
        assertNull(upgradeCandidateOf(9, obj("""{"id":1,"hasFile":false}"""), 2))
    }

    @Test fun scope_is_original_language_japanese() {
        assertTrue(isJapaneseSeries(obj("""{"seriesType":"standard","originalLanguage":{"id":8,"name":"Japanese"}}""")))
        assertFalse(isJapaneseSeries(obj("""{"seriesType":"anime","originalLanguage":{"id":1,"name":"English"}}""")))
    }

    @Test fun state_round_trips_through_the_row() {
        val s = SubQualityState(1, 2, 3, SubtitleTier.FORCED, "t", UpgradeStatus.PENDING, 2, "n", "title", "D", "since",
            SubtitleTier.NONE, 3, setOf("a", "b"), "detail", 1)
        assertEquals(s, s.toRow().toState())
    }
}
