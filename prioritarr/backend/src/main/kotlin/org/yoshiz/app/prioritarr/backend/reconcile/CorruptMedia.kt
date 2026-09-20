package org.yoshiz.app.prioritarr.backend.reconcile

import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

private val logger = LoggerFactory.getLogger("CorruptMedia")

/**
 * ffprobe stderr fragments that mean the container itself is unreadable, as
 * opposed to a transient failure (I/O error, ffprobe missing, timeout).
 * Seen 2026-09-13 on 18 anime files: `[matroska,webm @ …] EBML header parsing
 * failed … Invalid data found when processing input`.
 */
private val CORRUPT_PROBE_MARKERS = listOf(
    "Invalid data found when processing input",
    "EBML header parsing failed",
    "moov atom not found",
)

fun isCorruptProbeOutput(stderr: String): Boolean = CORRUPT_PROBE_MARKERS.any { stderr.contains(it) }

/**
 * Independent second signal: does the file start with its container's magic?
 * Matroska/WebM begin with the EBML id `1A 45 DF A3`; MP4/MOV carry a box type
 * (`ftyp`, `moov`, `mdat`, `free`, `skip`, `wide`) at offset 4. Null when the
 * extension isn't one we can judge or [head] is too short.
 */
fun hasValidContainerHeader(head: ByteArray, extension: String): Boolean? {
    if (head.size < 8) return null
    return when (extension.lowercase()) {
        "mkv", "webm" -> head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() && head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte()
        "mp4", "m4v", "mov" -> String(head, 4, 4, Charsets.ISO_8859_1) in setOf("ftyp", "moov", "mdat", "free", "skip", "wide")
        else -> null
    }
}

/** The Sonarr episode file behind a path on disk. */
data class EpisodeFileRef(
    val episodeFileId: Long,
    val seriesId: Long,
    val episodeIds: List<Long>,
    val anyMonitored: Boolean,
)

/**
 * Remembers video files whose container is unreadable and, when enabled, has
 * Sonarr replace them.
 *
 * On 2026-09-13 sub-extract re-probed the same 18 corrupt anime files every
 * sweep, logging two WARNs each and counting them as generic errors. They
 * were never going to succeed: every one had random bytes where the Matroska
 * header belongs (one began with the text "Tue Nov 30 18:08"), all with an
 * mtime of 2021-12-06/07 — damage from an old disk incident, unplayable in
 * Plex, and invisible to Sonarr, which only knows the file exists. A header
 * scan of the whole library found 62 such files (44.5 GB).
 *
 * [isKnownCorrupt] lets the extractor skip a file it already classified until
 * the file changes (size or mtime). [onCorrupt] records a newly-found one and,
 * when [replaceEnabled], deletes it through Sonarr (recycle bin applies) and
 * searches its episodes — but only if the header check independently agrees
 * it's corrupt, Sonarr owns the file, and at least one of its episodes is
 * monitored. Replacements are capped per hour so a burst doesn't flood the
 * indexers.
 */
class CorruptMediaRemediator(
    private val readHead: (Path) -> ByteArray?,
    private val findEpisodeFile: suspend (Path) -> EpisodeFileRef?,
    private val deleteEpisodeFile: suspend (Long) -> Unit,
    private val searchEpisodes: suspend (List<Long>) -> Unit,
    private val audit: (action: String, path: Path, seriesId: Long?, detail: String) -> Unit,
    private val replaceEnabled: () -> Boolean,
    private val dryRun: () -> Boolean,
    private val now: () -> Instant,
    private val maxReplacementsPerHour: Int = 5,
) {
    private data class FileKey(val size: Long, val mtimeMillis: Long)

    private val known = ConcurrentHashMap<String, FileKey>()
    private val replacedAt = ArrayDeque<Instant>()

    fun isKnownCorrupt(path: Path): Boolean {
        val k = known[path.toString()] ?: return false
        return k == keyOf(path)
    }

    /** Called when ffprobe reports [path]'s container as unreadable. */
    suspend fun onCorrupt(path: Path) {
        val key = keyOf(path) ?: return
        val firstTime = known.put(path.toString(), key) != key
        if (firstTime) logger.warn("corrupt-media: unreadable container, skipping until it changes: {}", path)

        if (!replaceEnabled()) {
            if (firstTime) audit("corrupt_media_detected", path, null, "replacement disabled")
            return
        }
        val ext = path.fileName.toString().substringAfterLast('.', "")
        val header = readHead(path)?.let { hasValidContainerHeader(it, ext) }
        if (header != false) {
            if (firstTime) audit("corrupt_media_detected", path, null, "header check inconclusive or valid; not replacing")
            return
        }
        val ref = try {
            findEpisodeFile(path)
        } catch (e: Exception) {
            logger.warn("corrupt-media: Sonarr lookup failed for {}: {}", path, e.message)
            known.remove(path.toString()) // retry next sweep
            return
        }
        if (ref == null) {
            if (firstTime) audit("corrupt_media_detected", path, null, "not a Sonarr episode file; not replacing")
            return
        }
        if (!ref.anyMonitored) {
            if (firstTime) audit("corrupt_media_detected", path, ref.seriesId, "episodes unmonitored; not replacing")
            return
        }
        val tick = now()
        while (replacedAt.isNotEmpty() && replacedAt.first().isBefore(tick.minusSeconds(3600))) replacedAt.removeFirst()
        if (replacedAt.size >= maxReplacementsPerHour) {
            known.remove(path.toString()) // not handled yet; pick it up again next sweep
            return
        }
        if (dryRun()) {
            logger.info("corrupt-media: would delete episode file {} and search episodes {} [DRY RUN]", ref.episodeFileId, ref.episodeIds)
            return
        }
        try {
            deleteEpisodeFile(ref.episodeFileId)
            searchEpisodes(ref.episodeIds)
            replacedAt.addLast(tick)
            logger.warn("corrupt-media: deleted corrupt episode file {} ({}) and searched episodes {}", ref.episodeFileId, path, ref.episodeIds)
            audit("corrupt_media_replaced", path, ref.seriesId, "episodeFile ${ref.episodeFileId} deleted; searched ${ref.episodeIds}")
        } catch (e: Exception) {
            logger.warn("corrupt-media: replacing {} failed: {}", path, e.message)
            known.remove(path.toString())
        }
    }

    private fun keyOf(path: Path): FileKey? = try {
        FileKey(Files.size(path), Files.getLastModifiedTime(path).toMillis())
    } catch (_: Exception) {
        null
    }
}
