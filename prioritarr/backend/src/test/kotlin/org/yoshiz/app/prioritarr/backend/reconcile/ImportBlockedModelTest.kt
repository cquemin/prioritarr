package org.yoshiz.app.prioritarr.backend.reconcile

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ImportBlockedModelTest {
    private val t0 = Instant.parse("2026-09-13T17:00:00Z")
    private val idMsg = "Found matching series via grab history, but release was matched to series by ID. Automatic import is not possible. See the FAQ for details."

    private fun dl(id: String, eps: Set<Long>, addedHoursAgo: Long = 1, state: String = "importBlocked", msg: String = idMsg) =
        BlockedDownload(
            downloadId = id, title = "Rage.of.Bahamut.Genesis.S01E07.v2 [$id]", seriesId = 647,
            episodeIds = eps, queueIds = eps.map { it * 10 }, added = t0.minusSeconds(addedHoursAgo * 3600),
            trackedState = state, messages = listOf(idMsg.takeIf { msg == idMsg } ?: msg),
        )

    private fun plan(
        downloads: List<BlockedDownload>,
        withFile: Set<Long> = emptySet(),
        pending: Map<String, Instant> = emptyMap(),
        failed: Set<String> = emptySet(),
        max: Int = 10,
    ) = planImportBlocked(downloads, withFile, pending, failed, t0, importWaitMinutes = 15, maxImports = max)

    @Test fun only_matched_by_id_blocks_are_considered() {
        val p = plan(listOf(
            dl("a", setOf(7)),
            dl("b", setOf(8), msg = "Not an upgrade for existing episode file(s)"),
            dl("c", setOf(9), state = "importPending"),
        ))
        assertEquals(listOf("a"), p.imports.map { it.downloadId })
        assertTrue(p.duplicates.isEmpty())
    }

    @Test fun alternatives_for_the_same_episode_import_only_the_newest() {
        val p = plan(listOf(dl("old", setOf(7), addedHoursAgo = 100), dl("new", setOf(7), addedHoursAgo = 2), dl("mid", setOf(7), addedHoursAgo = 50)))
        assertEquals(listOf("new"), p.imports.map { it.downloadId })
    }

    @Test fun once_the_episode_has_a_file_every_copy_is_a_duplicate() {
        val p = plan(listOf(dl("a", setOf(7)), dl("b", setOf(7))), withFile = setOf(7))
        assertTrue(p.imports.isEmpty())
        assertEquals(setOf("a", "b"), p.duplicates.map { it.downloadId }.toSet())
    }

    @Test fun a_pending_import_holds_its_whole_group_until_the_wait_expires() {
        val downloads = listOf(dl("a", setOf(7), addedHoursAgo = 1), dl("b", setOf(7), addedHoursAgo = 5))
        assertTrue(plan(downloads, pending = mapOf("a" to t0.minusSeconds(60))).imports.isEmpty())
        // wait expired and "a" still hasn't produced a file: try the next alternative
        val later = plan(downloads, pending = mapOf("a" to t0.minusSeconds(20 * 60)))
        assertEquals(listOf("b"), later.imports.map { it.downloadId })
    }

    @Test fun failed_downloads_are_skipped() {
        val p = plan(listOf(dl("a", setOf(7), addedHoursAgo = 1), dl("b", setOf(7), addedHoursAgo = 5)), failed = setOf("a"))
        assertEquals(listOf("b"), p.imports.map { it.downloadId })
    }

    @Test fun imports_are_capped_per_sweep() {
        val p = plan((1L..5L).map { dl("d$it", setOf(it)) }, max = 2)
        assertEquals(2, p.imports.size)
    }

    @Test fun queue_records_are_grouped_per_download_with_messages() {
        val queue = kotlinx.serialization.json.Json.parseToJsonElement("""
            [
              {"id":101,"seriesId":647,"episodeId":42989,"downloadId":"0d142db4","title":"Rage.of.Bahamut.Genesis.S01E07.v2",
               "added":"2026-09-12T10:00:00Z","trackedDownloadState":"importBlocked",
               "statusMessages":[{"title":"Rage.of.Bahamut.Genesis.S01E07.v2","messages":["$idMsg"]}]},
              {"id":102,"seriesId":647,"episodeId":42990,"downloadId":"0d142db4","title":"Rage.of.Bahamut.Genesis.S01E07.v2",
               "trackedDownloadState":"importBlocked","statusMessages":[]},
              {"id":103,"seriesId":667,"episodeId":5,"downloadId":"SABnzbd_nzo_x","title":"Cells.at.Work.S01E13",
               "trackedDownloadState":"importPending","statusMessages":[]},
              {"id":104,"title":"unknown release with no series"}
            ]
        """.trimIndent()) as kotlinx.serialization.json.JsonArray
        val parsed = parseQueueDownloads(queue).associateBy { it.downloadId }
        assertEquals(2, parsed.size)
        val bahamut = parsed.getValue("0d142db4")
        assertEquals(setOf(42989L, 42990L), bahamut.episodeIds)
        assertEquals(listOf(101L, 102L), bahamut.queueIds)
        assertEquals(Instant.parse("2026-09-12T10:00:00Z"), bahamut.added)
        assertTrue(bahamut.matchedById)
        assertEquals(false, parsed.getValue("SABnzbd_nzo_x").matchedById)
    }

    @Test fun probe_json_maps_series_episodes_and_rejection_reasons() {
        val items = kotlinx.serialization.json.Json.parseToJsonElement("""
            [{"path":"/storage/usenet/complete/series/x/x.mkv","series":{"id":647,"title":"Rage of Bahamut"},
              "episodes":[{"id":42989}],"rejections":[{"reason":"Sample","type":"permanent"}]}]
        """.trimIndent()) as kotlinx.serialization.json.JsonArray
        val p = parseImportProbe(items).single()
        assertEquals(647L, p.seriesId)
        assertEquals(setOf(42989L), p.episodeIds)
        assertEquals(listOf("Sample"), p.rejections)
    }

    @Test fun probe_validation_accepts_a_clean_exact_match() {
        val d = dl("a", setOf(7))
        assertNull(validateImportProbe(d, listOf(ImportProbeItem("/x.mkv", 647, setOf(7), emptyList()))))
    }

    @Test fun probe_validation_rejects_every_unsafe_shape() {
        val d = dl("a", setOf(7, 8))
        assertNotNull(validateImportProbe(d, emptyList()))
        assertTrue(validateImportProbe(d, listOf(ImportProbeItem("/x", 647, setOf(7, 8), listOf("Sample"))))!!.contains("Sample"))
        assertNotNull(validateImportProbe(d, listOf(ImportProbeItem("/x", 999, setOf(7, 8), emptyList()))))
        assertNotNull(validateImportProbe(d, listOf(ImportProbeItem("/x", 647, setOf(7, 8, 9), emptyList()))))
        assertTrue(validateImportProbe(d, listOf(ImportProbeItem("/x", 647, setOf(7), emptyList())))!!.contains("cover"))
    }
}
