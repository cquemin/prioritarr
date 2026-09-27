package org.yoshiz.app.prioritarr.backend.reconcile

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.time.Instant

/**
 * Sonarr `/api/v3/queue` records → one [BlockedDownload] per downloadId (Sonarr
 * repeats a download once per episode). Records without a downloadId or series
 * are dropped.
 */
fun parseQueueDownloads(records: JsonArray): List<BlockedDownload> =
    records.mapNotNull { it as? JsonObject }
        .filter { it.str("downloadId") != null && it.long("seriesId") != null }
        .groupBy { it.str("downloadId")!! }
        .map { (downloadId, recs) ->
            val first = recs.first()
            BlockedDownload(
                downloadId = downloadId,
                title = first.str("title").orEmpty(),
                seriesId = first.long("seriesId")!!,
                episodeIds = recs.mapNotNull { it.long("episodeId") }.toSet(),
                queueIds = recs.mapNotNull { it.long("id") },
                added = first.str("added")?.let { runCatching { Instant.parse(it) }.getOrNull() },
                trackedState = first.str("trackedDownloadState").orEmpty(),
                messages = (first["statusMessages"] as? JsonArray).orEmpty()
                    .mapNotNull { it as? JsonObject }
                    .flatMap { sm -> (sm["messages"] as? JsonArray).orEmpty().mapNotNull { m -> m.jsonPrimitive.contentOrNull } },
            )
        }

/** Sonarr `GET /manualimport` items → [ImportProbeItem]. */
fun parseImportProbe(items: JsonArray): List<ImportProbeItem> =
    items.mapNotNull { it as? JsonObject }.map { o ->
        ImportProbeItem(
            path = o.str("path").orEmpty(),
            seriesId = (o["series"] as? JsonObject)?.long("id"),
            episodeIds = (o["episodes"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.long("id") }.toSet(),
            rejections = (o["rejections"] as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonObject)?.str("reason") },
        )
    }

private fun JsonObject.str(key: String): String? = (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
private fun JsonObject.long(key: String): Long? = (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.longOrNull

/**
 * Sonarr's text for the one import block this resolver handles. The grab was
 * made by an ID search (tvdb/series id), so Sonarr knows exactly which series
 * and episodes the download is for — it only refuses to *auto*-import because
 * the release title doesn't parse to that series (e.g. "Rage of Bahamut
 * Genesis" vs the series "Rage of Bahamut").
 */
const val MATCHED_BY_ID_MESSAGE = "matched to series by ID"

/**
 * Sonarr's warning when a finished download contains an executable
 * ("Caution: Found executable file with extension: '.exe'"). Real episode
 * releases never do: this is the fake-release pattern where the payload is
 * e.g. "[SubsPlease] Show - 14 (1080p).mkv.exe".
 */
const val EXECUTABLE_FILE_MESSAGE = "Found executable file"

/** One download in Sonarr's queue (Sonarr emits one queue record per episode). */
data class BlockedDownload(
    val downloadId: String,
    val title: String,
    val seriesId: Long,
    val episodeIds: Set<Long>,
    val queueIds: List<Long>,
    val added: Instant?,
    val trackedState: String,
    val messages: List<String>,
) {
    val matchedById: Boolean
        get() = !malicious && trackedState.equals("importBlocked", ignoreCase = true) &&
            messages.any { it.contains(MATCHED_BY_ID_MESSAGE, ignoreCase = true) }

    /** Contains an executable: a fake/malware release, never imported. Any tracked state. */
    val malicious: Boolean
        get() = messages.any { it.contains(EXECUTABLE_FILE_MESSAGE, ignoreCase = true) }
}

/** One file from Sonarr's `GET /manualimport?downloadId=…` probe. */
data class ImportProbeItem(
    val path: String,
    val seriesId: Long?,
    val episodeIds: Set<Long>,
    val rejections: List<String>,
)

data class ImportBlockedPlan(
    /** Downloads to import now (one per distinct episode set). */
    val imports: List<BlockedDownload>,
    /** Downloads whose episodes already have a file: pure duplicates, remove without blocklisting. */
    val duplicates: List<BlockedDownload>,
)

/**
 * Pure planning step. Only [BlockedDownload.matchedById] downloads are
 * considered — anything else blocked stays for a human.
 *
 *  - Every episode already has a file → duplicate (a re-download of a release
 *    that's already imported). Removed from the client, not blocklisted: the
 *    release is fine, it just isn't needed again.
 *  - Otherwise downloads covering the same episode set are alternatives; the
 *    newest not currently waiting on an import ([pendingSince], within
 *    [importWaitMinutes]) and not failed is imported. The rest wait and become
 *    duplicates once the import lands.
 *  - [maxImports] bounds the imports issued per sweep.
 */
fun planImportBlocked(
    downloads: List<BlockedDownload>,
    episodesWithFile: Set<Long>,
    pendingSince: Map<String, Instant>,
    failed: Set<String>,
    now: Instant,
    importWaitMinutes: Int,
    maxImports: Int,
): ImportBlockedPlan {
    val eligible = downloads.filter { it.matchedById && it.episodeIds.isNotEmpty() }
    val (done, missing) = eligible.partition { episodesWithFile.containsAll(it.episodeIds) }

    val imports = missing
        .groupBy { it.episodeIds }
        .values
        .mapNotNull { group ->
            val waiting = group.any { d ->
                pendingSince[d.downloadId]?.let { now.isBefore(it.plusSeconds(importWaitMinutes * 60L)) } == true
            }
            if (waiting) null
            else group
                .filter { it.downloadId !in failed && it.downloadId !in pendingSince }
                .maxByOrNull { it.added ?: Instant.EPOCH }
        }
        .sortedBy { it.title }
        .take(maxImports)

    return ImportBlockedPlan(imports = imports, duplicates = done)
}

/**
 * Checks Sonarr's probe of a download before importing it. Returns null when
 * the import is safe, else the reason to skip. Every non-empty probe item must
 * be rejection-free and map to episodes of this download, and together they
 * must cover all of the download's episodes — so a pack that resolves only
 * partly is left alone rather than half-imported.
 */
fun validateImportProbe(download: BlockedDownload, items: List<ImportProbeItem>): String? {
    if (items.isEmpty()) return "Sonarr found no importable files"
    val rejected = items.filter { it.rejections.isNotEmpty() }
    if (rejected.isNotEmpty()) return "rejected: " + rejected.flatMap { it.rejections }.distinct().joinToString("; ")
    if (items.any { it.seriesId != download.seriesId }) return "probe resolved a different series"
    val covered = items.flatMap { it.episodeIds }.toSet()
    if (!download.episodeIds.containsAll(covered)) return "probe resolved episodes outside the grab"
    if (!covered.containsAll(download.episodeIds)) return "probe does not cover every grabbed episode"
    return null
}
