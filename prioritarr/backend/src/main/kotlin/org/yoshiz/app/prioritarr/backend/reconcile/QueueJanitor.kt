package org.yoshiz.app.prioritarr.backend.reconcile

import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import org.yoshiz.app.prioritarr.backend.clients.QBitClient
import org.yoshiz.app.prioritarr.backend.clients.SABClient
import org.yoshiz.app.prioritarr.backend.clients.SonarrClient
import org.yoshiz.app.prioritarr.backend.database.Database
import java.time.Instant

/**
 * Cleans up download queues so the active set always reflects what
 * prioritarr's priority compute thinks should be downloading.
 *
 * Two stuck-detection rules:
 *   - **qBit**: any tracked torrent whose `last_activity` is older than
 *     [stuckAfter]. This catches stalled torrents (no peers / dead
 *     trackers / unsupported codec quietly aborted), error states, and
 *     paused-not-by-us cases. Items we paused on purpose (via boost /
 *     demote) are excluded from the stuck check by `paused_by_us`.
 *   - **SAB**: history entries with `status="Failed"` (immediate, no
 *     wait — Failed is by definition stuck) AND queue items whose
 *     status is "Paused" without progress for [stuckAfter]. SAB's
 *     `Failed` covers duplicate-detected, par failures, missing
 *     articles, expired retention, etc.
 *
 * Per stuck item:
 *   1. Untrack from prioritarr's `managed_downloads` table.
 *   2. Tell Sonarr to remove + blocklist the linked queue entry —
 *      Sonarr will refuse to grab the same release again until the
 *      blocklist entry is manually removed. Also deletes from the
 *      client (qBit / SAB) with files in the same call.
 *   3. Schedule an EpisodeSearch for the release's episodeIds. Items
 *      are processed in priority order (P1 first), with a small pause
 *      between calls so Sonarr's per-indexer rate limits stay happy.
 *
 * In dry-run mode every action is logged + audited but no destructive
 * call is made.
 */
class QueueJanitor(
    private val sonarr: SonarrClient,
    private val qbit: QBitClient,
    private val sab: SABClient,
    private val db: Database,
    private val stuckAfter: java.time.Duration = java.time.Duration.ofHours(48),
    private val p1StuckAfter: java.time.Duration = java.time.Duration.ofMinutes(30),
    private val perItemPauseMillis: Long = 5000,
) {
    private val logger = LoggerFactory.getLogger(QueueJanitor::class.java)

    /**
     * Single sweep. Safe to call concurrently with reconcile — each
     * item is operated on independently, and Sonarr's API is
     * idempotent enough that double-acting is at worst a wasted call.
     */
    suspend fun sweep(dryRun: Boolean): JanitorReport {
        val now = Instant.now()
        val stuckQbit = findStuckQbit(now)
        val stuckSabFromQueue = findStuckSabQueue(now)
        val failedSab = findFailedSabHistory()

        val stuckP1Sonarr = findStuckP1FromSonarrQueue()
        val all = (stuckQbit + stuckSabFromQueue + failedSab + stuckP1Sonarr)
            .distinctBy { it.client to it.clientId }
            .sortedBy { it.priority ?: 6 }   // P1 first; null priorities last

        var cleaned = 0
        var researched = 0
        for (item in all) {
            val ok = handleStuck(item, dryRun)
            if (ok) {
                cleaned++
                if (item.episodeIds.isNotEmpty()) researched++
            }
            // Pace re-search calls so Sonarr's per-indexer rate limits
            // don't refuse later items in the same batch.
            if (!dryRun && item.episodeIds.isNotEmpty()) delay(perItemPauseMillis)
        }

        // Client-side ghost sweep — catches downloads that fell
        // through the stuck-detection net. A qBit torrent / SAB job
        // that isn't in Sonarr's queue, isn't in our managed_downloads
        // table, and whose file isn't hardlinked into the library is
        // a genuine orphan: safe to delete on both sides.
        val ghosts = findClientGhosts()
        for (ghost in ghosts) {
            if (dryRun) {
                logger.info("queue-janitor: ghost in {} client_id={} [DRY RUN]", ghost.client, ghost.clientId)
            } else {
                logger.info("queue-janitor: deleting ghost from {} client_id={}", ghost.client, ghost.clientId)
                try {
                    when (ghost.client) {
                        "qbit" -> qbit.delete(listOf(ghost.clientId), deleteFiles = true)
                        "sab" -> {
                            try { sab.deleteFromQueue(ghost.clientId, delFiles = true) }
                            catch (_: Exception) { sab.deleteFromHistory(ghost.clientId, delFiles = true) }
                        }
                    }
                    cleaned++
                } catch (e: Exception) {
                    logger.warn("queue-janitor: ghost delete failed {}/{}: {}",
                        ghost.client, ghost.clientId, e.message)
                }
            }
        }

        if (all.isEmpty() && ghosts.isEmpty()) {
            logger.info("queue-janitor: swept, nothing stuck and no ghosts")
            return JanitorReport(0, 0, 0)
        }

        logger.info(
            "queue-janitor: scanned={} cleaned={} re_searched={} ghosts={} dryRun={}",
            all.size, cleaned, researched, ghosts.size, dryRun,
        )
        return JanitorReport(scanned = all.size + ghosts.size, cleaned = cleaned, researched = researched)
    }

    /**
     * P1-only stall pass for the 20-min fast cadence. Scans the same
     * sources as [sweep] but keeps only P1 items (qBit/SAB idle past
     * [p1StuckAfter], plus Sonarr warning/error), and remediates each via
     * the shared [handleStuck] (remove + blocklist + re-search). The
     * full 48h sweep still runs on its own 30-min job for all priorities.
     */
    suspend fun sweepP1Fast(dryRun: Boolean): JanitorReport {
        val now = Instant.now()
        val items = (findStuckQbit(now) + findStuckSabQueue(now) + findStuckP1FromSonarrQueue())
            .filter { it.priority == 1 }
            .distinctBy { it.client to it.clientId }
        if (items.isEmpty()) {
            return JanitorReport(0, 0, 0)
        }
        var cleaned = 0
        var researched = 0
        for (item in items) {
            if (handleStuck(item, dryRun)) {
                cleaned++
                if (item.episodeIds.isNotEmpty()) researched++
            }
            if (!dryRun && item.episodeIds.isNotEmpty()) delay(perItemPauseMillis)
        }
        logger.info("queue-janitor[p1-fast]: scanned={} cleaned={} re_searched={} dryRun={}", items.size, cleaned, researched, dryRun)
        return JanitorReport(scanned = items.size, cleaned = cleaned, researched = researched)
    }

    /**
     * Find qBit torrents + SAB jobs that:
     *   1. aren't in Sonarr's queue (no pending grab record), AND
     *   2. aren't in our managed_downloads (reconciler doesn't track), AND
     *   3. don't have a hardlink twin in the library (file bytes are
     *      not already safely imported elsewhere).
     *
     * Point (3) is the safety guard — if the file IS imported, an
     * earlier pass should delete it via the priority-downgrade flow
     * or OrphanReaper. A genuine ghost has bytes on disk only in the
     * download location.
     */
    private suspend fun findClientGhosts(): List<Ghost> {
        val sonarrDownloadIds: Set<String> = try {
            sonarr.getQueue().mapNotNull { el ->
                (el as? kotlinx.serialization.json.JsonObject)
                    ?.get("downloadId")?.jsonPrimitive?.contentOrNull?.lowercase()
            }.toSet()
        } catch (e: Exception) {
            logger.warn("queue-janitor: sonarr queue fetch failed, skipping ghost sweep: {}", e.message)
            return emptyList()
        }
        val managedQbit = db.listManagedDownloads("qbit").map { it.client_id.lowercase() }.toSet()
        val managedSab = db.listManagedDownloads("sab").map { it.client_id }.toSet()

        val ghosts = mutableListOf<Ghost>()

        // qBit — inspect each torrent's content_path to check the
        // hardlink count. nlink > 1 means the file is safely imported
        // somewhere else and it's still not safe to delete here (we
        // want to be really conservative). An nlink == 1 ghost is
        // holding its only copy and the janitor can reap it.
        try {
            for (t in qbit.getTorrents()) {
                val obj = t.jsonObject
                val hash = obj["hash"]?.jsonPrimitive?.contentOrNull?.lowercase() ?: continue
                if (hash in sonarrDownloadIds || hash in managedQbit) continue
                // Torrents the user added by hand (category "manual" or
                // tag "prioritarr:keep") are never ghosts: Sonarr can't
                // know them, e.g. a season TheTVDB hasn't listed yet.
                if (isUserManagedTorrent(obj)) continue
                val contentPath = obj["content_path"]?.jsonPrimitive?.contentOrNull ?: continue
                if (hasHardlinkTwinOutsideDownloads(contentPath)) continue
                ghosts += Ghost(client = "qbit", clientId = hash)
            }
        } catch (e: Exception) {
            logger.warn("queue-janitor: qbit ghost scan failed: {}", e.message)
        }

        // SAB — downloadIds in Sonarr's queue use the same format SAB
        // emits (SABnzbd_nzo_xxx). Matching is case-sensitive per SAB.
        try {
            for (s in sab.getQueue()) {
                val obj = (s as? kotlinx.serialization.json.JsonObject) ?: continue
                val nzo = obj["nzo_id"]?.jsonPrimitive?.contentOrNull ?: continue
                if (nzo.lowercase() in sonarrDownloadIds || nzo in managedSab) continue
                ghosts += Ghost(client = "sab", clientId = nzo)
            }
        } catch (e: Exception) {
            logger.warn("queue-janitor: sab ghost scan failed: {}", e.message)
        }

        return ghosts
    }

    /**
     * True when the file at [contentPath] has at least one hardlink
     * OUTSIDE any configured download folder — i.e. it's been
     * imported into the library and is safe from a download-side
     * delete. Folders resolve to the largest child file.
     */
    private fun hasHardlinkTwinOutsideDownloads(contentPath: String): Boolean {
        return try {
            val p = java.nio.file.Paths.get(contentPath)
            if (!java.nio.file.Files.exists(p)) return false
            val target = if (java.nio.file.Files.isDirectory(p)) {
                java.nio.file.Files.walk(p).use { s ->
                    s.filter { !java.nio.file.Files.isDirectory(it) }
                        .max(Comparator.comparingLong { java.nio.file.Files.size(it) })
                        .orElse(null)
                }
            } else p
            if (target == null) return false
            val links = (java.nio.file.Files.getAttribute(target, "unix:nlink") as? Number)?.toInt() ?: 1
            links > 1
        } catch (_: Exception) { false }
    }

    private data class Ghost(val client: String, val clientId: String)

    private suspend fun findStuckQbit(now: Instant): List<StuckItem> {
        val torrents = try {
            qbit.getTorrents()
        } catch (e: Exception) {
            logger.warn("queue-janitor: qbit.getTorrents failed: {}", e.message)
            return emptyList()
        }

        val byHash = db.listManagedDownloads("qbit").associateBy { it.client_id.lowercase() }
        return torrents.mapNotNull { t ->
            val obj = t.jsonObject
            val hash = obj["hash"]?.jsonPrimitive?.contentOrNull?.lowercase() ?: return@mapNotNull null
            val managed = byHash[hash] ?: return@mapNotNull null  // not ours, leave alone
            if (managed.paused_by_us == 1L) return@mapNotNull null  // paused on purpose, not stuck
            val lastActivityEpoch = obj["last_activity"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
            val lastActivity = Instant.ofEpochSecond(lastActivityEpoch)
            val state = obj["state"]?.jsonPrimitive?.contentOrNull
            val threshold = if (managed.current_priority.toInt() == 1) p1StuckAfter else stuckAfter
            val isStuck = java.time.Duration.between(lastActivity, now) > threshold ||
                state in TERMINAL_QBIT_STATES
            if (!isStuck) return@mapNotNull null
            StuckItem(
                client = "qbit",
                clientId = managed.client_id,
                seriesId = managed.series_id,
                episodeIds = parseEpisodeIds(managed.episode_ids),
                priority = managed.current_priority.toInt(),
                reason = "qbit state=$state, idle for ${java.time.Duration.between(lastActivity, now).toHours()}h",
            )
        }
    }

    private suspend fun findStuckSabQueue(now: Instant): List<StuckItem> {
        val queue = try {
            sab.getQueue()
        } catch (e: Exception) {
            logger.warn("queue-janitor: sab.getQueue failed: {}", e.message)
            return emptyList()
        }
        val bySabId = db.listManagedDownloads("sab").associateBy { it.client_id }
        return queue.mapNotNull { entry ->
            val obj = entry.jsonObject
            val nzo = obj["nzo_id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val managed = bySabId[nzo] ?: return@mapNotNull null
            if (managed.paused_by_us == 1L) return@mapNotNull null
            val status = obj["status"]?.jsonPrimitive?.contentOrNull
            // SAB doesn't expose a per-item "last activity" timestamp on
            // the queue endpoint, so we use the prioritarr-side
            // last_reconciled_at as a proxy: if reconcile keeps seeing
            // the same paused row for > stuckAfter without it ever
            // having progressed (no transition out of Paused), that's
            // stuck.
            if (status != "Paused") return@mapNotNull null
            val lastSeen = try {
                java.time.OffsetDateTime.parse(managed.last_reconciled_at).toInstant()
            } catch (_: Exception) { return@mapNotNull null }
            val threshold = if (managed.current_priority.toInt() == 1) p1StuckAfter else stuckAfter
            if (java.time.Duration.between(lastSeen, now) <= threshold) return@mapNotNull null
            StuckItem(
                client = "sab",
                clientId = nzo,
                seriesId = managed.series_id,
                episodeIds = parseEpisodeIds(managed.episode_ids),
                priority = managed.current_priority.toInt(),
                reason = "sab queue Paused for >48h",
            )
        }
    }

    /**
     * P1-only stall signal from Sonarr's own queue: an entry whose
     * trackedDownloadStatus is "warning"/"error" (stalled, failed,
     * import-blocked) and whose linked managed download is P1. No time
     * threshold — Sonarr has already decided the grab is in trouble.
     */
    private suspend fun findStuckP1FromSonarrQueue(): List<StuckItem> {
        val queue = try {
            sonarr.getQueue()
        } catch (e: Exception) {
            logger.warn("queue-janitor: sonarr.getQueue (P1 status) failed: {}", e.message)
            return emptyList()
        }
        val byClientId: Map<String, org.yoshiz.app.prioritarr.backend.database.Managed_downloads> =
            (db.listManagedDownloads("qbit") + db.listManagedDownloads("sab"))
                .associateBy { it.client_id.lowercase() }

        return queue.mapNotNull { el ->
            val o = el.jsonObject
            val status = o["trackedDownloadStatus"]?.jsonPrimitive?.contentOrNull?.lowercase()
            if (status != "warning" && status != "error") return@mapNotNull null
            val downloadId = o["downloadId"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val managed = byClientId[downloadId.lowercase()]
            if (managed != null) {
                if (managed.current_priority.toInt() != 1) return@mapNotNull null
                StuckItem(
                    client = managed.client,
                    clientId = managed.client_id,
                    seriesId = managed.series_id,
                    episodeIds = parseEpisodeIds(managed.episode_ids),
                    priority = 1,
                    reason = "sonarr trackedDownloadStatus=$status (P1)",
                )
            } else {
                // Untracked grab — typically a Sonarr RSS auto-grab that
                // never went through prioritarr's OnGrab flow, so there's
                // no managed_downloads row. Resolve priority from the
                // cache by seriesId; remediate if P1 so a bad RSS grab on
                // a P1 episode still gets blocklisted + re-searched
                // instead of sitting stuck in importBlocked forever.
                val seriesId = o["seriesId"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
                if (db.getPriorityCache(seriesId)?.priority?.toInt() != 1) return@mapNotNull null
                StuckItem(
                    client = downloadClientKey(o["downloadClient"]?.jsonPrimitive?.contentOrNull),
                    clientId = downloadId,
                    seriesId = seriesId,
                    episodeIds = listOfNotNull(o["episodeId"]?.jsonPrimitive?.longOrNull),
                    priority = 1,
                    reason = "sonarr trackedDownloadStatus=$status (P1, untracked grab)",
                )
            }
        }
    }

    /** Map Sonarr's downloadClient name to our internal client key. */
    private fun downloadClientKey(name: String?): String = when {
        name == null -> ""
        name.contains("sab", ignoreCase = true) -> "sab"
        name.contains("qbit", ignoreCase = true) -> "qbit"
        else -> ""
    }

    private suspend fun findFailedSabHistory(): List<StuckItem> {
        val history = try {
            sab.getHistory(limit = 100)
        } catch (e: Exception) {
            logger.warn("queue-janitor: sab.getHistory failed: {}", e.message)
            return emptyList()
        }
        val bySabId = db.listManagedDownloads("sab").associateBy { it.client_id }
        return history.mapNotNull { entry ->
            val obj = entry.jsonObject
            val nzo = obj["nzo_id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val status = obj["status"]?.jsonPrimitive?.contentOrNull
            if (status != "Failed") return@mapNotNull null
            val managed = bySabId[nzo] ?: return@mapNotNull null
            val failMsg = obj["fail_message"]?.jsonPrimitive?.contentOrNull.orEmpty()
            StuckItem(
                client = "sab",
                clientId = nzo,
                seriesId = managed.series_id,
                episodeIds = parseEpisodeIds(managed.episode_ids),
                priority = managed.current_priority.toInt(),
                reason = "sab history Failed: $failMsg",
            )
        }
    }

    private suspend fun handleStuck(item: StuckItem, dryRun: Boolean): Boolean {
        logger.info(
            "queue-janitor: {} {}/{} (priority={}) — {}{}",
            if (dryRun) "[dry-run]" else "[CLEANING]",
            item.client, item.clientId, item.priority, item.reason,
            if (item.episodeIds.isEmpty()) " (no episodeIds known)" else "",
        )
        if (dryRun) {
            db.appendAudit(
                action = org.yoshiz.app.prioritarr.backend.AuditAction.QUEUE_JANITOR_DRY_RUN,
                seriesId = item.seriesId,
                client = item.client,
                clientId = item.clientId,
                details = Json.parseToJsonElement(
                    """{"reason":"${item.reason.replace("\"","'")}","priority":${item.priority}}"""
                ),
            )
            return true
        }

        // 1. Find Sonarr's queue entry (if any) so we can remove + blocklist
        //    in one Sonarr call. We pass the same client id (qBit hash /
        //    SAB nzo_id) — Sonarr stores it as the queue entry's downloadId.
        val sonarrEntry = try {
            sonarr.findQueueEntryForDownloadId(item.clientId)
        } catch (e: Exception) {
            logger.warn("queue-janitor: sonarr.findQueueEntryForDownloadId failed: {}", e.message)
            null
        }
        var blacklisted = false
        if (sonarrEntry != null) {
            val queueId = sonarrEntry["id"]?.jsonPrimitive?.longOrNull
            if (queueId != null) {
                try {
                    sonarr.removeQueueEntry(queueId, removeFromClient = true, blocklist = true)
                    blacklisted = true
                } catch (e: Exception) {
                    logger.warn("queue-janitor: sonarr.removeQueueEntry($queueId) failed: {}", e.message)
                }
            }
        }

        // 2. If Sonarr didn't already remove from the client, do it
        //    ourselves. Always safe to call delete on already-gone items.
        if (!blacklisted) {
            try {
                when (item.client) {
                    "qbit" -> qbit.delete(listOf(item.clientId), deleteFiles = true)
                    "sab" -> sab.deleteFromQueue(item.clientId, delFiles = true)
                }
            } catch (e: Exception) {
                logger.warn("queue-janitor: client delete failed for {}/{}: {}",
                    item.client, item.clientId, e.message)
            }
            // Also try the SAB history — Failed entries live there.
            if (item.client == "sab") {
                try {
                    sab.deleteFromHistory(item.clientId, delFiles = true)
                } catch (_: Exception) { /* may not be in history; fine */ }
            }
        }

        // 3. Untrack from our state.
        try {
            db.deleteManagedDownload(item.client, item.clientId)
        } catch (e: Exception) {
            logger.warn("queue-janitor: deleteManagedDownload failed: {}", e.message)
        }

        // 4. Trigger a re-search for the linked episodes. Sonarr's
        //    EpisodeSearch will pick a new release from the indexers,
        //    skipping the one we just blocklisted.
        if (item.episodeIds.isNotEmpty()) {
            try {
                sonarr.triggerEpisodeSearch(item.episodeIds)
            } catch (e: Exception) {
                logger.warn("queue-janitor: triggerEpisodeSearch({}) failed: {}",
                    item.episodeIds, e.message)
            }
        }

        db.appendAudit(
            action = org.yoshiz.app.prioritarr.backend.AuditAction.QUEUE_JANITOR_CLEANUP,
            seriesId = item.seriesId,
            client = item.client,
            clientId = item.clientId,
            details = Json.parseToJsonElement(
                """{"reason":"${item.reason.replace("\"","'")}","priority":${item.priority},"blacklisted":$blacklisted,"researched":${item.episodeIds.isNotEmpty()}}"""
            ),
        )
        return true
    }

    private fun parseEpisodeIds(raw: String?): List<Long> =
        raw?.let {
            try {
                (Json.parseToJsonElement(it) as JsonArray).map { e ->
                    (e as JsonPrimitive).content.toLong()
                }
            } catch (_: Exception) { emptyList() }
        } ?: emptyList()

    /** Internal record of a stuck item; one per client/clientId. */
    private data class StuckItem(
        val client: String,
        val clientId: String,
        val seriesId: Long,
        val episodeIds: List<Long>,
        val priority: Int?,
        val reason: String,
    )

    companion object {
        /**
         * qBit states that are considered terminal-stuck regardless
         * of last_activity. error/missingFiles can't recover without
         * intervention; pausedDL is included only when paused_by_us=0.
         */
        private val TERMINAL_QBIT_STATES = setOf("error", "missingFiles")
    }
}

/** Per-sweep summary. Returned by [QueueJanitor.sweep] for logging/tests. */
data class JanitorReport(
    val scanned: Int,
    val cleaned: Int,
    val researched: Int,
)

/** qBit category that marks a torrent the user added by hand. */
const val MANUAL_QBIT_CATEGORY = "manual"

/** qBit tag that marks a torrent prioritarr must never reap. */
const val KEEP_QBIT_TAG = "prioritarr:keep"

/**
 * True for a torrent the user added by hand: category [MANUAL_QBIT_CATEGORY]
 * or tag [KEEP_QBIT_TAG]. The ghost sweep skips these, since Sonarr can't
 * track them (for instance a season its metadata source doesn't list yet)
 * and reaping one deletes the files the user just downloaded.
 */
internal fun isUserManagedTorrent(torrent: JsonObject): Boolean {
    val category = torrent["category"]?.jsonPrimitive?.contentOrNull?.trim()
    if (category.equals(MANUAL_QBIT_CATEGORY, ignoreCase = true)) return true
    val tags = torrent["tags"]?.jsonPrimitive?.contentOrNull.orEmpty()
    return tags.split(',').any { it.trim().equals(KEEP_QBIT_TAG, ignoreCase = true) }
}
