package org.yoshiz.app.prioritarr.backend.reconcile

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.slf4j.LoggerFactory
import org.yoshiz.app.prioritarr.backend.clients.QBitClient
import org.yoshiz.app.prioritarr.backend.clients.SABClient
import org.yoshiz.app.prioritarr.backend.clients.SonarrClient
import org.yoshiz.app.prioritarr.backend.database.Database
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.fileSize
import kotlin.io.path.name
import kotlin.streams.toList

/** How often an unchanged "keep" decision is re-written to audit_log (see OrphanReaper.keepLogged). */
internal val KEEP_RELOG_INTERVAL: java.time.Duration = java.time.Duration.ofHours(24)

/**
 * Whether a "keep" decision should be written to audit_log: a file seen
 * for the first time, a changed reason, or [KEEP_RELOG_INTERVAL] since
 * the last write. [last] is (reason, writtenAt) or null.
 */
internal fun shouldPersistKeep(last: Pair<String, java.time.Instant>?, reason: String, now: java.time.Instant): Boolean =
    last == null || last.first != reason || !now.isBefore(last.second.plus(KEEP_RELOG_INTERVAL))

/**
 * Sweeps download folders for files that don't belong. Per orphan,
 * picks one of three actions:
 *
 *   - **DELETE** — hardlink count > 1 (twin in library survives) OR
 *     Sonarr's manualimport says "Not an upgrade" (a better copy is
 *     already imported). Both cases are zero-risk: the playable file
 *     in the library remains.
 *   - **IMPORT** — Sonarr's manualimport returns the orphan with no
 *     rejection (parsed cleanly as a known series + episode). Triggers
 *     `ManualImport` command; Sonarr hardlinks/moves the file into the
 *     library and the next sweep can DELETE it.
 *   - **KEEP**  — anything else (unparseable filename, unknown series,
 *     sample-detection failure). Audit-logged for operator review;
 *     never touched.
 *
 * Source-of-truth for "is this file tracked": qBit torrent names +
 * SAB queue/history names. An entry whose name appears in any of
 * those is left alone (it's an active download, not orphan).
 *
 * Empty directories at the top level of each cleanup path get
 * reaped at the end of the sweep.
 *
 * `dryRun=true` enumerates every classification but never acts —
 * no Sonarr commands fired, no files deleted.
 */
class OrphanReaper(
    private val qbit: QBitClient,
    private val sab: SABClient,
    private val sonarr: SonarrClient,
    private val db: Database,
    /**
     * Lambda so the schedule + manual run + per-path predicates all
     * read live settings (live-editable). Each call dereferences the
     * lambda once — the list is small (≤ ~10 paths) so the cost is
     * negligible.
     */
    private val cleanupPaths: () -> List<String>,
    /**
     * When true, the reaper triggers Sonarr ManualImport for orphans
     * that Sonarr is willing to import. When false, it just reports
     * them ("import_pending") for the operator to action manually.
     */
    private val autoImport: Boolean = true,
    /**
     * When true, each sweep first deletes redundant SAB copies of the same
     * release (`<name>`, `<name>.1`, … — see [planRedundantCopies]), always
     * keeping the active copies or else the newest one. Live-read.
     */
    private val dedupeCopies: () -> Boolean = { false },
    private val now: () -> java.time.Instant = { java.time.Instant.now() },
) {
    private val logger = LoggerFactory.getLogger(OrphanReaper::class.java)

    /**
     * path -> (reason, when it was last written to audit_log) for "keep"
     * decisions. A kept file is re-decided on every sweep, and writing
     * each one every time put ~3.6M identical orphan_reaper_keep rows
     * into audit_log (80% of the table). Now a keep is persisted when
     * the file is new, its reason changed, or [KEEP_RELOG_INTERVAL] has
     * passed — often enough that the Orphans panel (latest 500
     * orphan_reaper_* rows) still lists everything currently kept.
     * In-memory: a restart just re-logs each kept file once.
     */
    private val keepLogged = java.util.concurrent.ConcurrentHashMap<String, Pair<String, java.time.Instant>>()

    /**
     * True iff [path] is under one of the configured cleanup roots.
     * Used by the per-file action endpoints (delete / rename) so the
     * UI can't be tricked into modifying paths outside the reaper's
     * jurisdiction.
     */
    fun isWithinCleanupPath(path: Path): Boolean {
        val abs = try { path.toAbsolutePath().normalize() } catch (_: Exception) { return false }
        return cleanupPaths().any { root ->
            try {
                val rootAbs = Paths.get(root).toAbsolutePath().normalize()
                abs.startsWith(rootAbs)
            } catch (_: Exception) { false }
        }
    }

    /** Single-file delete used by the bulk-delete endpoint. */
    fun deleteOne(path: Path): Boolean {
        if (!isWithinCleanupPath(path)) return false
        return try {
            deleteRecursive(path)
            true
        } catch (_: Exception) { false }
    }

    /**
     * Rename [from] in place to a new sibling named [newName]. Returns
     * the resolved new path on success. Used for the "fix the
     * filename so Sonarr can match it" flow.
     */
    fun renameOne(from: Path, newName: String): Path? {
        if (!isWithinCleanupPath(from)) return null
        if (newName.contains('/') || newName.contains('\\') || newName.isBlank()) return null
        val target = from.parent.resolve(newName)
        return try {
            Files.move(from, target)
            target
        } catch (_: Exception) { null }
    }

    /**
     * Run a fresh Sonarr probe on a single path. Used after rename to
     * see if Sonarr now accepts the file, and to re-evaluate
     * previously-kept orphans without waiting for the next sweep.
     */
    suspend fun probeOne(path: Path): JsonArray? {
        if (!isWithinCleanupPath(path)) return null
        return try { sonarr.manualImportProbe(path.toString()) } catch (_: Exception) { null }
    }

    /**
     * Trigger a Sonarr ManualImport for one path. Caller has already
     * confirmed Sonarr can match it (e.g. via [probeOne] returning a
     * candidate with no rejections).
     */
    suspend fun importOne(path: Path): Boolean {
        if (!isWithinCleanupPath(path)) return false
        val probe = probeOne(path) ?: return false
        if (probe.size == 0) return false
        val item = (probe[0] as? JsonObject) ?: return false
        val rej = (item["rejections"] as? JsonArray).orEmpty()
        if (rej.isNotEmpty()) return false
        return try {
            sonarr.triggerManualImport(item)
            true
        } catch (_: Exception) { false }
    }

    suspend fun sweep(dryRun: Boolean): OrphanReport {
        val paths = cleanupPaths()
        val tracked = collectTrackedNames()
        val active = if (dedupeCopies()) collectActiveNames() else null
        val report = OrphanReport()
        for (path in paths) {
            sweepPath(Paths.get(path), tracked, active, dryRun, report)
        }
        logger.info(
            "orphan-reaper: paths={} matched={} deleted={} imported={} importPending={} kept={} emptyDirs={} dryRun={}",
            paths.size, report.matched, report.deleted, report.imported,
            report.importPending, report.kept, report.emptyDirsRemoved, dryRun,
        )
        return report
    }

    private suspend fun sweepPath(
        root: Path,
        tracked: Set<String>,
        active: Set<String>?,
        dryRun: Boolean,
        report: OrphanReport,
    ) {
        if (!Files.isDirectory(root)) {
            logger.debug("orphan-reaper: skipping missing path {}", root)
            return
        }
        var entries = try {
            Files.list(root).use { it.toList() }
        } catch (e: Exception) {
            logger.warn("orphan-reaper: list failed for {}: {}", root, e.message)
            return
        }
        if (active != null) {
            val removed = deleteRedundantCopies(entries, active, dryRun, report)
            entries = entries.filter { it.name !in removed }
        }
        for (entry in entries) {
            if (entry.name in tracked) {
                report.matched++
                continue
            }
            classifyAndAct(entry, dryRun, report)
        }
        if (!dryRun) cleanEmptyDirs(root, report)
    }

    /**
     * Decide one of {DELETE, IMPORT, KEEP} for [entry] and fire the
     * corresponding side-effect (or just log when [dryRun]).
     */
    private suspend fun classifyAndAct(entry: Path, dryRun: Boolean, report: OrphanReport) {
        val (size, maxLinks) = aggregateStats(entry)

        // Cheap path 1 — hardlinked twin in library, definitely safe to drop.
        if (maxLinks > 1) {
            deleteAction(entry, size, "hardlink twin in library", dryRun, report)
            return
        }

        // Ask Sonarr. The probe yields: zero items (no parse), a single
        // item with no rejections (importable), or rejection reasons.
        val probe = try {
            probeSonarr(entry)
        } catch (e: Exception) {
            logger.debug("orphan-reaper: sonarr probe failed for {}: {}", entry, e.message)
            keepAction(entry, size, "sonarr probe failed: ${e.message}", report)
            return
        }
        if (probe == null || probe.size == 0) {
            keepAction(entry, size, "Sonarr can't parse this file", report)
            return
        }
        val item = probe[0].jsonObject
        val rejections = (item["rejections"] as? JsonArray).orEmpty()
        if (rejections.isEmpty()) {
            // Importable — fire ManualImport (or report it pending).
            importAction(item, entry, size, dryRun, report)
            return
        }
        val reasons = rejections.map { (it as JsonObject)["reason"]?.jsonPrimitive?.contentOrNull.orEmpty() }
        // Cheap path 2 — Sonarr says "Not an upgrade" → a better copy
        // already lives in the library. Safe to delete.
        if (reasons.any { it.contains("Not an upgrade") || it.contains("Not a quality revision upgrade") }) {
            deleteAction(entry, size, "not an upgrade: ${reasons.first().take(80)}", dryRun, report)
            return
        }
        keepAction(entry, size, reasons.joinToString("; ").take(160), report)
    }

    private suspend fun importAction(
        item: JsonObject,
        entry: Path,
        size: Long,
        dryRun: Boolean,
        report: OrphanReport,
    ) {
        if (!autoImport) {
            report.importPending++
            audit(report, "orphan_reaper_import_pending", entry, size, "Sonarr-importable; auto-import disabled")
            return
        }
        if (dryRun) {
            report.imported++  // would have imported
            audit(report, "orphan_reaper_dry_import", entry, size, "would import via Sonarr")
            return
        }
        try {
            sonarr.triggerManualImport(item)
            report.imported++
            audit(report, "orphan_reaper_import", entry, size, "queued ManualImport")
        } catch (e: Exception) {
            logger.warn("orphan-reaper: ManualImport failed for {}: {}", entry, e.message)
            report.errors++
            audit(report, "orphan_reaper_import_error", entry, size, e.message.orEmpty())
        }
    }

    private fun deleteAction(
        entry: Path, size: Long, reason: String, dryRun: Boolean, report: OrphanReport,
    ) {
        report.deleted++
        report.deletedBytes += size
        if (!dryRun) {
            try {
                deleteRecursive(entry)
            } catch (e: Exception) {
                logger.warn("orphan-reaper: delete failed for {}: {}", entry, e.message)
                report.errors++
            }
        }
        audit(report, if (dryRun) "orphan_reaper_dry_delete" else "orphan_reaper_delete", entry, size, reason)
    }

    private fun keepAction(entry: Path, size: Long, reason: String, report: OrphanReport) {
        report.kept++
        report.keptBytes += size
        val key = entry.toString()
        val t = now()
        val last = keepLogged[key]
        val persist = shouldPersistKeep(last, reason, t)
        if (persist) keepLogged[key] = reason to t
        audit(report, "orphan_reaper_keep", entry, size, reason, persist = persist)
    }

    /**
     * Per-file probe of Sonarr's manualimport endpoint. The whole-folder
     * variant hangs on large folders (mediainfo all at once); per-file
     * stays in the ~1s range.
     */
    private suspend fun probeSonarr(entry: Path): JsonArray? {
        // Sonarr sees the same path because we mount the same /storage.
        // Path is sent as a query param, URL-encoded by the client.
        return sonarr.manualImportProbe(entry.toString())
    }

    private fun aggregateStats(entry: Path): Pair<Long, Int> {
        if (!Files.isDirectory(entry)) {
            return try {
                val size = entry.fileSize()
                val links = (Files.getAttribute(entry, "unix:nlink") as? Number)?.toInt() ?: 1
                size to links
            } catch (_: Exception) { 0L to 1 }
        }
        var totalSize = 0L
        var maxLinks = 1
        Files.walk(entry).use { stream ->
            for (p in stream) {
                if (Files.isDirectory(p)) continue
                try {
                    totalSize += p.fileSize()
                    val links = (Files.getAttribute(p, "unix:nlink") as? Number)?.toInt() ?: 1
                    if (links > maxLinks) maxLinks = links
                } catch (_: Exception) { /* skip unreadable */ }
            }
        }
        return totalSize to maxLinks
    }

    private fun deleteRecursive(p: Path) {
        if (Files.isDirectory(p)) {
            Files.walk(p).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        } else {
            Files.deleteIfExists(p)
        }
    }

    private fun cleanEmptyDirs(root: Path, report: OrphanReport) {
        try {
            Files.walk(root).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { p ->
                    if (p == root) return@forEach
                    if (Files.isDirectory(p) && Files.list(p).use { it.toList().isEmpty() }) {
                        try {
                            Files.deleteIfExists(p)
                            report.emptyDirsRemoved++
                        } catch (_: Exception) { /* skip */ }
                    }
                }
            }
        } catch (_: Exception) { /* skip */ }
    }

    /**
     * Delete redundant copies among [entries] (directories only, grouped by
     * [baseCopyName]); returns the names removed (or that would be, in dry run).
     */
    private fun deleteRedundantCopies(
        entries: List<Path>,
        active: Set<String>,
        dryRun: Boolean,
        report: OrphanReport,
    ): Set<String> {
        val dirs = entries.filter { Files.isDirectory(it) }
        val groups = dirs.groupBy { baseCopyName(it.name) }.filterValues { it.size > 1 }
        if (groups.isEmpty()) return emptySet()
        val byName = mutableMapOf<String, Pair<Path, Long>>()
        val candidates = groups.values.flatten().map { p ->
            val (size, _) = aggregateStats(p)
            byName[p.name] = p to size
            CopyCandidate(
                name = p.name,
                sizeBytes = size,
                modifiedMillis = runCatching { Files.getLastModifiedTime(p).toMillis() }.getOrDefault(0L),
                active = p.name in active,
            )
        }
        val doomed = planRedundantCopies(candidates)
        for (name in doomed) {
            val (path, size) = byName.getValue(name)
            val copies = groups.getValue(baseCopyName(name)).size
            deleteAction(path, size, "redundant copy of ${baseCopyName(name)} ($copies copies on disk)", dryRun, report)
        }
        if (doomed.isNotEmpty()) {
            logger.info("orphan-reaper: {} redundant download copies {}", doomed.size, if (dryRun) "would be deleted [DRY RUN]" else "deleted")
        }
        return doomed.toSet()
    }

    /**
     * Folder names still in use and never to be deduplicated away: qBittorrent
     * torrents, SAB's *queue* (not history — completed SAB jobs are exactly
     * the copies being cleaned), and the folders of Sonarr queue items.
     * Returns null (dedupe skipped) if any source can't be read.
     */
    private suspend fun collectActiveNames(): Set<String>? {
        val out = HashSet<String>()
        return try {
            for (t in qbit.getTorrents()) {
                val obj = (t as? JsonObject) ?: continue
                obj["name"]?.jsonPrimitive?.contentOrNull?.let(out::add)
                obj["content_path"]?.jsonPrimitive?.contentOrNull?.let { out += it.substringAfterLast('/') }
            }
            for (s in sab.getQueue()) {
                val obj = (s as? JsonObject) ?: continue
                obj["filename"]?.jsonPrimitive?.contentOrNull?.let(out::add)
            }
            for (q in sonarr.getQueue()) {
                val path = (q as? JsonObject)?.get("outputPath")?.jsonPrimitive?.contentOrNull ?: continue
                out += path.split('/', '\\').filter { it.isNotEmpty() }
            }
            out
        } catch (e: Exception) {
            logger.warn("orphan-reaper: couldn't read active downloads, skipping copy dedupe: {}", e.message)
            null
        }
    }

    private suspend fun collectTrackedNames(): Set<String> {
        val out = HashSet<String>()
        try {
            for (t in qbit.getTorrents()) {
                val obj = (t as? JsonObject) ?: continue
                obj["name"]?.jsonPrimitive?.contentOrNull?.let(out::add)
                obj["content_path"]?.jsonPrimitive?.contentOrNull?.let { cp ->
                    out += cp.substringAfterLast('/').substringAfterLast('\\')
                }
            }
        } catch (e: Exception) {
            logger.warn("orphan-reaper: qbit torrent fetch failed: {}", e.message)
        }
        try {
            for (s in sab.getQueue()) {
                val obj = (s as? JsonObject) ?: continue
                obj["filename"]?.jsonPrimitive?.contentOrNull?.let(out::add)
                obj["nzo_id"]?.jsonPrimitive?.contentOrNull?.let(out::add)
            }
        } catch (e: Exception) {
            logger.warn("orphan-reaper: sab queue fetch failed: {}", e.message)
        }
        try {
            for (s in sab.getHistory(limit = 5000)) {
                val obj = (s as? JsonObject) ?: continue
                obj["name"]?.jsonPrimitive?.contentOrNull?.let(out::add)
                obj["storage"]?.jsonPrimitive?.contentOrNull?.let { storage ->
                    out += storage.substringAfterLast('/').substringAfterLast('\\')
                }
            }
        } catch (e: Exception) {
            logger.warn("orphan-reaper: sab history fetch failed: {}", e.message)
        }
        return out
    }

    private fun audit(
        report: OrphanReport,
        action: String,
        entry: Path,
        size: Long,
        reason: String,
        /** false = report only (the sweep's response), no audit_log row. */
        persist: Boolean = true,
    ) {
        // mtime = "when did this file's bytes last change" — close
        // enough to "download date" for the operator's review use case.
        // For folders we use the most-recently-modified child to
        // capture when the download finished, not when the folder was
        // first created.
        val mtimeIso = readMtimeIso(entry)
        val folder = entry.parent?.fileName?.toString().orEmpty()
        report.entries += OrphanReport.Entry(
            action = action,
            path = entry.toString(),
            sizeBytes = size,
            reason = reason,
            mtimeIso = mtimeIso,
            folder = folder,
        )
        if (!persist) return
        try {
            val safePath = jsonString(entry.toString())
            val safeReason = jsonString(reason)
            val safeFolder = jsonString(folder)
            val safeMtime = mtimeIso?.let { "\"${jsonString(it)}\"" } ?: "null"
            db.appendAudit(
                action = action,
                seriesId = null,
                client = null,
                clientId = null,
                details = Json.parseToJsonElement(
                    """{"path":"$safePath","size_bytes":$size,"reason":"$safeReason","folder":"$safeFolder","mtime":$safeMtime}""",
                ),
            )
        } catch (_: Exception) { /* audit best-effort */ }
    }

    private fun jsonString(s: String): String =
        s.replace("\\", "\\\\").replace("\"", "\\\"")

    private fun readMtimeIso(entry: Path): String? {
        return try {
            val mtime = if (Files.isDirectory(entry)) {
                // Walk and take the latest mtime among children — better
                // proxy for "completed download" than the folder-create
                // time when the parent was made earlier.
                var latest = Files.getLastModifiedTime(entry).toMillis()
                Files.walk(entry).use { stream ->
                    for (p in stream) {
                        if (Files.isDirectory(p)) continue
                        try {
                            val t = Files.getLastModifiedTime(p).toMillis()
                            if (t > latest) latest = t
                        } catch (_: Exception) { /* skip */ }
                    }
                }
                latest
            } else {
                Files.getLastModifiedTime(entry).toMillis()
            }
            java.time.Instant.ofEpochMilli(mtime).toString()
        } catch (_: Exception) { null }
    }
}

/** Per-sweep aggregate. Returned to callers (logs, API endpoints, tests). */
@Serializable
data class OrphanReport(
    var matched: Int = 0,
    var deleted: Int = 0,
    var imported: Int = 0,
    var importPending: Int = 0,
    var kept: Int = 0,
    var emptyDirsRemoved: Int = 0,
    var errors: Int = 0,
    var deletedBytes: Long = 0L,
    var keptBytes: Long = 0L,
    val entries: MutableList<Entry> = mutableListOf(),
) {
    @Serializable
    data class Entry(
        val action: String,
        val path: String,
        val sizeBytes: Long,
        val reason: String = "",
        /** ISO-8601 of the file's most-recent mtime (parent or any child). */
        val mtimeIso: String? = null,
        /** Immediate parent folder name — the path's basename minus the file. */
        val folder: String = "",
    )
}

internal fun JsonArray?.orEmpty(): JsonArray = this ?: JsonArray(emptyList())
