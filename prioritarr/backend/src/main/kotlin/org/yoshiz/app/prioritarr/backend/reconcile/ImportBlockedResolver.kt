package org.yoshiz.app.prioritarr.backend.reconcile

import org.slf4j.LoggerFactory
import org.yoshiz.app.prioritarr.backend.scheduler.JobOutcome
import java.time.Instant

private val logger = LoggerFactory.getLogger("ImportBlockedResolver")

/**
 * Imports downloads Sonarr blocks with "release was matched to series by ID.
 * Automatic import is not possible", and clears the duplicate copies such a
 * block breeds.
 *
 * Observed 2026-09-13: "Rage.of.Bahamut.Genesis.S01E0x" releases, grabbed by
 * tvdb-id search for the series "Rage of Bahamut", never auto-imported because
 * the title doesn't parse to that series. The episodes stayed missing, so
 * backfill searched again every few days and grabbed the same releases again:
 * 460 grabs since May, one import, 58 blocked queue items and 623 GB of
 * identical re-downloads. Sonarr's own queue already carries the grab's series
 * and episode ids, and `GET /manualimport?downloadId=` resolves the files to
 * them with no rejections — the same thing the "Manual Import" button in
 * Sonarr's queue does.
 *
 * Per sweep: import the newest copy of each blocked episode set (after
 * [validateImportProbe]), wait [importWaitMinutes] for Sonarr to report the
 * file, then remove the remaining copies from Sonarr's queue and the download
 * client *without* blocklisting. An import that doesn't land is marked failed
 * for [failedRetryHours] and the next copy is tried.
 *
 * Also rejects [BlockedDownload.malicious] downloads. Observed 2026-09-27: a
 * LimeTorrents release titled "Mushoku Tensei S3 - 14 (1080p) [EC778232]",
 * grabbed two days before the episode aired, was "[SubsPlease] … .mkv.exe".
 * Sonarr refused the import but kept it in its queue, so the episode counted
 * as downloading and the real release was never searched for — a P1 sat
 * missing. [rejectMalicious] removes it from the client, blocklists it and
 * lets Sonarr search for a replacement.
 */
class ImportBlockedResolver(
    private val listQueue: suspend () -> List<BlockedDownload>,
    private val episodesWithFile: suspend (episodeIds: Set<Long>) -> Set<Long>,
    private val probe: suspend (downloadId: String) -> List<ImportProbeItem>,
    private val manualImport: suspend (downloadId: String) -> Unit,
    private val removeFromQueue: suspend (queueId: Long) -> Unit,
    /** Remove from queue + client, blocklist, and let Sonarr re-search. */
    private val rejectMalicious: suspend (queueId: Long) -> Unit,
    private val audit: (action: String, download: BlockedDownload, detail: String) -> Unit,
    private val now: () -> Instant,
    private val importWaitMinutes: () -> Int,
    private val maxImportsPerSweep: () -> Int,
    private val dryRun: () -> Boolean,
    private val failedRetryHours: Long = 24,
) {
    private val pendingSince = mutableMapOf<String, Instant>()
    private val failedAt = mutableMapOf<String, Instant>()

    suspend fun sweep(): JobOutcome {
        val tick = now()
        val downloads = try {
            listQueue()
        } catch (e: Exception) {
            logger.warn("import-blocked: queue fetch failed: {}", e.message)
            return JobOutcome(summary = "sonarr queue unavailable: ${e.message}", noop = true)
        }
        val dry = dryRun()
        val rejected = rejectMaliciousDownloads(downloads.filter { it.malicious }, dry)

        val eligible = downloads.filter { it.matchedById }
        failedAt.entries.removeIf { tick.isAfter(it.value.plusSeconds(failedRetryHours * 3600)) }
        // Forget pending imports that left the queue (imported, or removed by someone else).
        pendingSince.keys.retainAll(eligible.map { it.downloadId }.toSet())
        if (eligible.isEmpty()) {
            if (rejected == 0) return JobOutcome(summary = "no matched-by-id import blocks", noop = true)
            return JobOutcome(summary = "blocked=0 maliciousRejected=$rejected" + if (dry) " (dry run)" else "", noop = false)
        }

        val withFile = episodesWithFile(eligible.flatMap { it.episodeIds }.toSet())

        // An import that has had its wait and still shows no file failed.
        val wait = importWaitMinutes()
        for (d in eligible) {
            val since = pendingSince[d.downloadId] ?: continue
            if (!withFile.containsAll(d.episodeIds) && !tick.isBefore(since.plusSeconds(wait * 60L))) {
                logger.warn("import-blocked: import of {} did not produce a file within {} min; trying another copy", d.title, wait)
                audit("import_blocked_import_failed", d, "no file after $wait min")
                pendingSince.remove(d.downloadId)
                failedAt[d.downloadId] = tick
            }
        }

        val plan = planImportBlocked(eligible, withFile, pendingSince, failedAt.keys, tick, wait, maxImportsPerSweep())
        var imported = 0
        var skipped = 0
        var removed = 0

        for (d in plan.imports) {
            val items = try {
                probe(d.downloadId)
            } catch (e: Exception) {
                logger.warn("import-blocked: probe failed for {}: {}", d.title, e.message)
                continue
            }
            val problem = validateImportProbe(d, items)
            if (problem != null) {
                logger.info("import-blocked: not importing {}: {}", d.title, problem)
                audit("import_blocked_skip", d, problem)
                failedAt[d.downloadId] = tick
                skipped++
                continue
            }
            if (dry) {
                logger.info("import-blocked: would import {} ({} file(s)) [DRY RUN]", d.title, items.size)
                imported++
                continue
            }
            try {
                manualImport(d.downloadId)
                pendingSince[d.downloadId] = tick
                imported++
                logger.info("import-blocked: importing {} -> series {} episodes {}", d.title, d.seriesId, d.episodeIds)
                audit("import_blocked_import", d, "ManualImport queued for ${items.size} file(s)")
            } catch (e: Exception) {
                logger.warn("import-blocked: ManualImport failed for {}: {}", d.title, e.message)
                failedAt[d.downloadId] = tick
            }
        }

        for (d in plan.duplicates) {
            if (dry) {
                logger.info("import-blocked: would remove duplicate {} [DRY RUN]", d.title)
                removed++
                continue
            }
            var ok = true
            for (qid in d.queueIds) {
                try {
                    removeFromQueue(qid)
                } catch (e: Exception) {
                    ok = false
                    logger.warn("import-blocked: removing queue item {} ({}) failed: {}", qid, d.title, e.message)
                }
            }
            if (ok) {
                removed++
                audit("import_blocked_remove_duplicate", d, "episodes already have files; removed from client, not blocklisted")
            }
        }

        val summary = "blocked=${eligible.size} imported=$imported skipped=$skipped duplicatesRemoved=$removed" +
            (if (rejected > 0) " maliciousRejected=$rejected" else "") +
            if (dry) " (dry run)" else ""
        val acted = imported + removed + skipped + rejected
        if (acted > 0) logger.info("import-blocked: {}", summary)
        return JobOutcome(summary = summary, noop = acted == 0)
    }

    /**
     * One call per download: Sonarr removes and blocklists the whole tracked
     * download from any one of its per-episode queue records. Falls through
     * to the next record only if a call fails.
     */
    private suspend fun rejectMaliciousDownloads(malicious: List<BlockedDownload>, dry: Boolean): Int {
        var rejected = 0
        for (d in malicious) {
            if (dry) {
                logger.warn("import-blocked: would reject executable release {} [DRY RUN]", d.title)
                rejected++
                continue
            }
            val ok = d.queueIds.any { qid ->
                try {
                    rejectMalicious(qid)
                    true
                } catch (e: Exception) {
                    logger.warn("import-blocked: rejecting queue item {} ({}) failed: {}", qid, d.title, e.message)
                    false
                }
            }
            if (ok) {
                rejected++
                logger.warn("import-blocked: rejected executable release {} (series {}); blocklisted, Sonarr will re-search", d.title, d.seriesId)
                audit("import_blocked_reject_malicious", d, d.messages.firstOrNull { it.contains(EXECUTABLE_FILE_MESSAGE, ignoreCase = true) }.orEmpty())
            }
        }
        return rejected
    }
}
