package org.yoshiz.app.prioritarr.backend.reconcile

import kotlinx.coroutines.test.runTest
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ImportBlockedResolverTest {
    private val t0 = Instant.parse("2026-09-13T17:00:00Z")
    private val idMsg = "Found matching series via grab history, but release was matched to series by ID. Automatic import is not possible."

    private fun dl(id: String, ep: Long, hoursAgo: Long) = BlockedDownload(
        downloadId = id, title = "Rage.of.Bahamut.Genesis.S01E%02d [%s]".format(ep, id), seriesId = 647,
        episodeIds = setOf(ep), queueIds = listOf("$id-$ep".hashCode().toLong()),
        added = t0.minusSeconds(hoursAgo * 3600), trackedState = "importBlocked", messages = listOf(idMsg),
    )

    private class Fake(var queue: MutableList<BlockedDownload>) {
        val filed = mutableSetOf<Long>()
        val imported = mutableListOf<String>()
        val removedQueueIds = mutableListOf<Long>()
        val rejectedQueueIds = mutableListOf<Long>()
        val audits = mutableListOf<String>()
        var probeResult: (BlockedDownload) -> List<ImportProbeItem> = { d -> listOf(ImportProbeItem("/dl/${d.downloadId}.mkv", d.seriesId, d.episodeIds, emptyList())) }
        var importLands = true
    }

    private fun resolver(fake: Fake, clock: () -> Instant, dryRun: Boolean = false) = ImportBlockedResolver(
        listQueue = { fake.queue.toList() },
        episodesWithFile = { ids -> ids.filter { it in fake.filed }.toSet() },
        probe = { id -> fake.probeResult(fake.queue.first { it.downloadId == id }) },
        manualImport = { id ->
            fake.imported += id
            if (fake.importLands) {
                val d = fake.queue.first { it.downloadId == id }
                fake.filed += d.episodeIds
                fake.queue.remove(d) // Sonarr drops the imported item from its queue
            }
        },
        removeFromQueue = { qid ->
            fake.removedQueueIds += qid
            fake.queue.removeIf { qid in it.queueIds }
        },
        rejectMalicious = { qid ->
            fake.rejectedQueueIds += qid
            fake.queue.removeIf { qid in it.queueIds }
        },
        audit = { action, _, _ -> fake.audits += action },
        now = clock,
        importWaitMinutes = { 15 },
        maxImportsPerSweep = { 10 },
        dryRun = { dryRun },
    )

    @Test fun imports_newest_copy_then_removes_the_other_copies_next_sweep() = runTest {
        val fake = Fake(mutableListOf(dl("old", 7, 100), dl("new", 7, 1), dl("mid", 7, 50)))
        var clock = t0
        val r = resolver(fake, { clock })

        val first = r.sweep()
        assertEquals(listOf("new"), fake.imported)
        assertTrue(first.summary!!.contains("imported=1"))

        clock = clock.plusSeconds(20 * 60)
        val second = r.sweep()
        assertEquals(2, fake.removedQueueIds.size)
        assertTrue(fake.queue.isEmpty())
        assertTrue(second.summary!!.contains("duplicatesRemoved=2"))
        assertEquals(listOf("new"), fake.imported) // never re-imported
    }

    @Test fun rejected_probe_is_not_imported_and_not_retried_immediately() = runTest {
        val fake = Fake(mutableListOf(dl("a", 7, 1)))
        fake.probeResult = { d -> listOf(ImportProbeItem("/x", d.seriesId, d.episodeIds, listOf("Sample"))) }
        val r = resolver(fake, { t0 })
        r.sweep()
        r.sweep()
        assertTrue(fake.imported.isEmpty())
        assertEquals(listOf("import_blocked_skip"), fake.audits)
    }

    @Test fun import_that_never_lands_falls_back_to_the_next_copy() = runTest {
        val fake = Fake(mutableListOf(dl("new", 7, 1), dl("old", 7, 10)))
        fake.importLands = false
        var clock = t0
        val r = resolver(fake, { clock })
        r.sweep()
        clock = clock.plusSeconds(5 * 60)
        r.sweep() // still within the wait
        assertEquals(listOf("new"), fake.imported)
        clock = clock.plusSeconds(15 * 60)
        r.sweep()
        assertEquals(listOf("new", "old"), fake.imported)
        assertTrue("import_blocked_import_failed" in fake.audits)
    }

    @Test fun dry_run_touches_nothing() = runTest {
        val fake = Fake(mutableListOf(dl("a", 7, 1), dl("b", 8, 1)))
        fake.filed += 8L
        val out = resolver(fake, { t0 }, dryRun = true).sweep()
        assertTrue(fake.imported.isEmpty())
        assertTrue(fake.removedQueueIds.isEmpty())
        assertTrue(out.summary!!.contains("imported=1") && out.summary!!.contains("duplicatesRemoved=1"))
    }

    @Test fun other_blocks_are_ignored_entirely() = runTest {
        val fake = Fake(mutableListOf(dl("a", 7, 1).copy(messages = listOf("Not an upgrade for existing episode file(s)"))))
        val out = resolver(fake, { t0 }).sweep()
        assertTrue(out.noop)
        assertTrue(fake.imported.isEmpty())
    }

    private val exeMsg = "Caution: Found executable file with extension: '.exe'"
    private fun fakeRelease(id: String, eps: List<Long>) = BlockedDownload(
        downloadId = id, title = "Mushoku Tensei S3 - 14 (1080p) [EC778232]", seriesId = 223,
        episodeIds = eps.toSet(), queueIds = eps.map { "$id-$it".hashCode().toLong() },
        added = t0, trackedState = "importPending", messages = listOf(exeMsg),
    )

    @Test fun executable_release_is_blocklisted_and_removed() = runTest {
        val fake = Fake(mutableListOf(fakeRelease("evil", listOf(44782))))
        val out = resolver(fake, { t0 }).sweep()
        assertEquals(1, fake.rejectedQueueIds.size)
        assertTrue(fake.queue.isEmpty())
        assertTrue(fake.imported.isEmpty())
        assertEquals(listOf("import_blocked_reject_malicious"), fake.audits)
        assertTrue(out.summary!!.contains("maliciousRejected=1"))
        assertTrue(!out.noop)
    }

    @Test fun executable_multi_episode_release_is_rejected_once() = runTest {
        val fake = Fake(mutableListOf(fakeRelease("evil", listOf(1, 2, 3))))
        resolver(fake, { t0 }).sweep()
        // Sonarr blocklists the whole download from any one of its queue records.
        assertEquals(1, fake.rejectedQueueIds.size)
    }

    @Test fun executable_release_is_left_alone_in_dry_run() = runTest {
        val fake = Fake(mutableListOf(fakeRelease("evil", listOf(44782))))
        val out = resolver(fake, { t0 }, dryRun = true).sweep()
        assertTrue(fake.rejectedQueueIds.isEmpty())
        assertTrue(out.summary!!.contains("maliciousRejected=1"))
    }

    @Test fun executable_release_matched_by_id_is_rejected_not_imported() = runTest {
        val evil = dl("evil", 7, 1).copy(messages = listOf(idMsg, exeMsg))
        val fake = Fake(mutableListOf(evil))
        resolver(fake, { t0 }).sweep()
        assertTrue(fake.imported.isEmpty())
        assertEquals(1, fake.rejectedQueueIds.size)
    }
}
