package org.yoshiz.app.prioritarr.backend.reconcile

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import kotlin.streams.toList

/**
 * Eliminates Plex subtitle-burn transcodes for anime by turning
 * embedded TEXT subtitle tracks into external `.srt` sidecars.
 *
 * For each configured path we walk for video files (.mkv/.mp4). For
 * each file and each target language we:
 *
 *   1. Skip when a sidecar already exists for that language (never
 *      clobber Bazarr's downloaded subs) — see [hasSidecar].
 *   2. Probe the file's subtitle streams, keep only TEXT codecs whose
 *      `tags.language` matches the target, and pick the best dialogue
 *      track (see [selectSubStream]).
 *   3. Extract it to a temp file, strip ASS-derived `<font>` styling
 *      (see [stripFontTags]), then atomically rename to
 *      `<base>.<lang2>.srt`.
 *
 * The ffprobe/ffmpeg subprocesses are injected as [probe]/[extract]
 * seams so the decision/selection/skip/cap logic is unit-testable
 * without a real ffmpeg on the box. [FfmpegSubtitleIo] holds the real
 * `ProcessBuilder`-based implementations that Main.kt wires in.
 *
 * Nothing here is destructive to existing files: it only ever writes a
 * new sidecar next to a video, and only when none already exists.
 */
class SubtitleExtractor(
    /** Live-read list of container-absolute roots to walk. */
    private val paths: () -> List<String>,
    /** Live-read list of lang2 codes (e.g. ["en","fr"]). */
    private val langs: () -> List<String>,
    /** Live-read cap on sidecars written per run. */
    private val maxPerRun: () -> Int,
    /** ffprobe seam — returns the file's subtitle streams. */
    private val probe: suspend (Path) -> List<SubStream>,
    /**
     * ffmpeg seam — extracts the subtitle stream at the given
     * subtitle-relative index (the N in `-map 0:s:N`) to [target],
     * returning true on success.
     */
    private val extract: suspend (file: Path, streamIndex: Int, target: Path) -> Boolean,
    /**
     * ffmpeg seam converting a standalone subtitle FILE (not an embedded
     * stream) to SRT. Used when a `.ass` sidecar exists but no `.srt` —
     * free, and Plex can only soft-serve the SRT.
     */
    private val convertSidecar: suspend (src: Path, target: Path) -> Boolean = { _, _ -> false },
    /**
     * Optional seam that yields the series directories to sweep, ordered by
     * prioritarr priority (P1 first). When it returns a NON-EMPTY list the
     * sweep walks those directories IN THE GIVEN ORDER so actively-watched
     * shows get sidecars first. When null (default) or when it returns an
     * empty list, the sweep falls back to the flat filesystem-order walk of
     * [paths]. Kept impure (Sonarr + PriorityService fetch) in Main.kt so the
     * ordering core stays a pure, unit-tested function ([orderSeriesDirsByPriority]).
     */
    private val orderedDirs: (suspend () -> List<String>)? = null,
    /** True when [file] is already known to have an unreadable container — skip without probing. */
    private val knownCorrupt: (Path) -> Boolean = { false },
    /** Called when the probe reports [file]'s container as unreadable ([FfmpegProbeException.corrupt]). */
    private val onCorrupt: suspend (Path) -> Unit = {},
) {
    private val logger = LoggerFactory.getLogger(SubtitleExtractor::class.java)

    suspend fun sweep(): SubExtractReport {
        val report = SubExtractReport()
        val cap = maxPerRun().coerceAtLeast(0)
        val targetLangs = langs().map { it.lowercase() }

        // Priority-ordered pass: if the seam yields dirs, walk them in order so
        // the highest-priority series get served first. The shared [report] and
        // [cap] make the per-run cap bound TOTAL extractions across all dirs.
        val ordered = orderedDirs?.let {
            try {
                it()
            } catch (e: Exception) {
                logger.warn("sub-extract: ordered-dirs seam failed, falling back to flat walk: {}", e.message)
                emptyList()
            }
        }.orEmpty()

        if (ordered.isNotEmpty()) {
            for (dir in ordered) {
                if (report.capHit) break
                val dirPath = Paths.get(dir)
                if (!Files.isDirectory(dirPath)) {
                    logger.debug("sub-extract: skipping missing ordered dir {}", dirPath)
                    continue
                }
                val videos = try {
                    walkVideos(dirPath)
                } catch (e: Exception) {
                    logger.warn("sub-extract: walk failed for {}: {}", dirPath, e.message)
                    continue
                }
                for (file in videos) {
                    if (report.capHit) break
                    report.filesScanned++
                    extractInto(file, targetLangs, cap, report)
                }
            }
        } else {
            for (root in paths()) {
                if (report.capHit) break
                val rootPath = Paths.get(root)
                if (!Files.isDirectory(rootPath)) {
                    logger.debug("sub-extract: skipping missing path {}", rootPath)
                    continue
                }
                val videos = try {
                    walkVideos(rootPath)
                } catch (e: Exception) {
                    logger.warn("sub-extract: walk failed for {}: {}", rootPath, e.message)
                    continue
                }
                for (file in videos) {
                    if (report.capHit) break
                    report.filesScanned++
                    // Accumulate into the shared [report] so the cap counts total
                    // extractions across every file in the sweep, not per-file.
                    extractInto(file, targetLangs, cap, report)
                }
            }
        }
        logger.info(
            "sub-extract: scanned={} extracted={} skippedHasSidecar={} skippedNoTextTrack={} errors={} corrupt={} capHit={}",
            report.filesScanned, report.extracted, report.skippedHasSidecar,
            report.skippedNoTextTrack, report.errors, report.corrupt, report.capHit,
        )
        return report
    }

    /**
     * Event-driven single-file entry point used by the Sonarr on-import
     * webhook. Runs the exact per-file logic [sweep] runs, but for just
     * [file], and returns a [SubExtractReport] scoped to that one file
     * (`filesScanned = 1`). Non-video files (extension not in [VIDEO_EXTS])
     * are a no-op. The per-run [maxPerRun] cap still applies — for a single
     * file that only matters in the pathological case of a file needing more
     * sidecars than the cap allows.
     */
    suspend fun extractForFile(file: Path): SubExtractReport {
        val report = SubExtractReport()
        val ext = file.fileName?.toString()?.substringAfterLast('.', "")?.lowercase()
        if (ext !in VIDEO_EXTS) return report
        report.filesScanned = 1
        val cap = maxPerRun().coerceAtLeast(0)
        val targetLangs = langs().map { it.lowercase() }
        extractInto(file, targetLangs, cap, report)
        return report
    }

    /**
     * Shared per-file logic: for each target lang lacking a sidecar, probe
     * → keep TEXT-codec streams matching the lang → [selectSubStream] →
     * [extractOne]. Accumulates into [report]; the [cap] is checked against
     * the running `report.extracted` so callers can share a report across
     * many files (sweep) or use a fresh one (extractForFile).
     */
    private suspend fun extractInto(
        file: Path,
        targetLangs: List<String>,
        cap: Int,
        report: SubExtractReport,
    ) {
        val base = baseName(file)
        // Languages still lacking a sidecar for this file.
        val pending = targetLangs.filter { !hasSidecar(file, it) }
        report.skippedHasSidecar += (targetLangs.size - pending.size)
        if (pending.isEmpty()) return

        for (lang2 in pending) {
            if (report.extracted >= cap) {
                report.capHit = true
                return
            }
            // Free upgrade: a standalone, language-tagged .ass sidecar converts
            // to .srt with no decode of the video at all. Try it before
            // touching ffprobe.
            //
            // Deliberately NOT falling back to a bare "$base.ass" (untagged)
            // candidate here: with no language marker there is no way to
            // know what language that .ass actually is, and mislabeling it
            // as [lang2] would relabel e.g. a Japanese .ass as an English
            // .srt — the exact class of bug (wrong-language subtitles
            // silently served as English) this whole ladder feature exists
            // to eliminate.
            for (cand in listOf("$base.$lang2.ass")) {
                val src = file.parent?.resolve(cand) ?: continue
                if (!Files.exists(src)) continue
                val target = sidecarTarget(file, lang2)
                val tmp = file.parent.resolve("${baseName(file)}.$lang2.srt.${java.util.UUID.randomUUID()}.tmp")
                if (convertSidecar(src, tmp)) {
                    if (!Files.exists(target)) {
                        atomicMove(tmp, target)
                        report.extracted++
                        return
                    }
                }
                deleteQuiet(tmp)
            }
        }

        if (knownCorrupt(file)) {
            report.corrupt++
            return
        }
        val streams = try {
            probe(file)
        } catch (e: Exception) {
            if ((e as? FfmpegProbeException)?.corrupt == true) {
                // Not an error to retry every sweep: the file itself is broken.
                report.corrupt++
                runCatching { onCorrupt(file) }
                    .onFailure { logger.warn("sub-extract: corrupt-file handler failed for {}: {}", file, it.message) }
            } else {
                logger.warn("sub-extract: probe failed for {}: {}", file, e.message)
                report.errors++
            }
            return
        }
        for (lang2 in pending) {
            if (report.extracted >= cap) {
                report.capHit = true
                break
            }
            val matched = streams.filter {
                matchesLang(it, lang2) && it.codecName.lowercase() in TEXT_CODECS
            }
            val chosen = selectSubStream(matched)
            if (chosen == null) {
                report.skippedNoTextTrack++
                continue
            }
            extractOne(file, lang2, chosen, report)
        }
    }

    private suspend fun extractOne(file: Path, lang2: String, stream: SubStream, report: SubExtractReport) {
        val target = sidecarTarget(file, lang2)
        // Unique name, not the deterministic "<base>.<lang2>.srt.tmp": two
        // concurrent runs (or a leftover from a crashed prior run) touching
        // the same file/lang would otherwise race on the same tmp path.
        val tmp = file.parent.resolve("${baseName(file)}.$lang2.srt.${java.util.UUID.randomUUID()}.tmp")
        val ok = try {
            extract(file, stream.index, tmp)
        } catch (e: Exception) {
            logger.warn("sub-extract: ffmpeg threw for {} (s:{}): {}", file, stream.index, e.message)
            false
        }
        if (!ok || !Files.exists(tmp)) {
            deleteQuiet(tmp)
            report.errors++
            return
        }
        try {
            // Heap guard only: a mask-layer dump reached 142 MB on
            // disk and decoding that to a String costs ~2x in heap.
            // Deliberately generous — a mixed dialogue+typesetting
            // track can be megabytes raw yet clean up to a few hundred
            // KB, and sanitizeSrt below is what rescues it.
            if (Files.size(tmp) > RAW_READ_LIMIT_BYTES) {
                logger.warn(
                    "sub-extract: discarding {} — {} bytes raw from s:{} ({}), too large to decode",
                    target, Files.size(tmp), stream.index, stream.title,
                )
                deleteQuiet(tmp)
                report.skippedNoTextTrack++
                return
            }
            // Sanitise first: a mixed dialogue+typesetting track only
            // trips the dump guard because of drawing cues, and those
            // are exactly what sanitizeSrt removes. Guarding the raw
            // text would discard tracks that clean up fine.
            val cleaned = sanitizeSrt(Files.readString(tmp))
            if (cleaned.isBlank() ||
                cleaned.length > MAX_SIDECAR_BYTES ||
                looksLikeTypesettingDump(cleaned)
            ) {
                logger.warn(
                    "sub-extract: discarding {} — s:{} ({}) looks like typesetting/karaoke, not dialogue",
                    target, stream.index, stream.title,
                )
                deleteQuiet(tmp)
                report.skippedNoTextTrack++
                return
            }
            Files.writeString(tmp, cleaned)
            // Reach the disk before the rename does. The rename alone made
            // a crash leave a correctly named, correctly sized sidecar full
            // of NULs, which then blocked its own re-extraction.
            FileChannel.open(tmp, StandardOpenOption.WRITE).use { it.force(true) }
            val written = inspectSubtitle(Files.readAllBytes(tmp))
            if (written.damaged) {
                logger.warn("sub-extract: discarding {}, it reads back as {}", target, written)
                deleteQuiet(tmp)
                report.errors++
                return
            }
            try {
                Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-r--r--"))
            } catch (_: Exception) { /* non-POSIX FS (e.g. dev on Windows) — best-effort */ }
            atomicMove(tmp, target)
            report.extracted++
            logger.info("sub-extract: wrote {} (from s:{} {})", target, stream.index, stream.codecName)
        } catch (e: Exception) {
            logger.warn("sub-extract: post-process/rename failed for {}: {}", target, e.message)
            deleteQuiet(tmp)
            report.errors++
        }
    }

    /**
     * Make `<base>.<lang2>.srt` the embedded [lang2] dialogue track, even when
     * a sidecar is already there.
     *
     * An existing sidecar normally wins ([hasSidecar]), which was the bug:
     * Bazarr downloads within seconds of import, so for 62% of the anime
     * library the OpenSubtitles file (then shifted by SubSync against a
     * signs track, 10-60 s off) blocked the frame-exact official track the
     * release itself carries. When the video has a full (non-forced,
     * non-signs) text track, its conversion is the only correct sidecar.
     *
     * Nothing is lost: the old sidecar moves to `.bak` (or `.bakN` if a
     * backup exists), a `.<lang2>.hi.srt` alongside is moved aside the same
     * way, and any failure puts the original back.
     */
    /**
     * The release's Japanese dialogue as SRT text, for translation: a
     * plausible `<base>.ja.srt` / `<base>.jpn.srt` sidecar if one exists,
     * else the full (not forced, not signs/songs) embedded Japanese text
     * track, extracted and cleaned the same way English is. Null when
     * there is none. Writes nothing next to the video.
     */
    suspend fun japaneseDialogueSrt(file: Path): String? {
        val dir = file.parent ?: return null
        val base = baseName(file)
        for (suffix in listOf(".ja.srt", ".jpn.srt")) {
            val p = dir.resolve("$base$suffix")
            if (Files.exists(p)) {
                val text = runCatching { Files.readString(p) }.getOrNull()
                if (text != null && isPlausibleSubtitle(text)) return text
            }
        }
        if (knownCorrupt(file)) return null
        val full = probe(file).filter {
            matchesLang(it, "ja") && it.codecName.lowercase() in TEXT_CODECS &&
                !isSignsSongs(it.title) && !isForcedTrack(it)
        }
        val stream = selectSubStream(full) ?: return null
        val tmp = Files.createTempFile("ja-sub-", ".srt")
        return try {
            if (!extract(file, stream.index, tmp) || Files.size(tmp) > RAW_READ_LIMIT_BYTES) null
            else sanitizeSrt(Files.readString(tmp)).takeIf { isPlausibleSubtitle(it) }
        } finally {
            deleteQuiet(tmp)
        }
    }

    suspend fun replaceWithEmbedded(
        file: Path,
        lang2: String = "en",
        /** Suffix the old sidecar is kept under. */
        backupSuffix: String = ".bak",
        moveHiAside: Boolean = true,
    ): EmbeddedReplace {
        val dir = file.parent ?: return EmbeddedReplace.FAILED
        if (knownCorrupt(file)) return EmbeddedReplace.FAILED
        val streams = try {
            probe(file)
        } catch (e: Exception) {
            logger.warn("sub-extract: replace probe failed for {}: {}", file, e.message)
            return EmbeddedReplace.FAILED
        }
        val full = fullTextTracks(streams, lang2)
        if (full.isEmpty()) return EmbeddedReplace.NO_TRACK

        val target = sidecarTarget(file, lang2)
        val backup = if (Files.exists(target)) freeSibling(target, backupSuffix).also { atomicMove(target, it) } else null
        val report = SubExtractReport()
        extractOne(file, lang2, selectSubStream(full)!!, report)

        val written = if (Files.exists(target)) runCatching { Files.readString(target) }.getOrNull() else null
        if (written == null || !isPlausibleSubtitle(written)) {
            deleteQuiet(target)
            backup?.let { atomicMove(it, target) }
            logger.warn("sub-extract: replace failed for {}; original sidecar kept", target)
            return EmbeddedReplace.FAILED
        }
        if (backup != null && runCatching { Files.readString(backup) }.getOrNull() == written) {
            deleteQuiet(backup)
            return EmbeddedReplace.UNCHANGED
        }
        val hi = dir.resolve("${baseName(file)}.$lang2.hi.srt")
        if (moveHiAside && Files.exists(hi)) runCatching { atomicMove(hi, freeSibling(hi, backupSuffix)) }
        logger.info("sub-extract: replaced {} with the embedded {} track (old copy: {})", target, lang2, backup?.fileName)
        return EmbeddedReplace.REPLACED
    }

    private fun walkVideos(root: Path): List<Path> =
        Files.walk(root).use { stream ->
            stream.filter { Files.isRegularFile(it) }
                .filter { it.fileName.toString().substringAfterLast('.', "").lowercase() in VIDEO_EXTS }
                .toList()
        }

    /**
     * Is the strict bar already met for [lang2]?
     *
     * Only an exact `<base>.<lang2>.srt` counts. `.hi` / `.forced` /
     * bare `.srt` deliberately do NOT: a hearing-impaired or
     * signs-only sidecar is not the clean dialogue track we want Plex
     * to soft-serve, and treating one as coverage would permanently
     * block the free extraction that could produce the real thing.
     *
     * Narrower than it used to be — that is the point. We still never
     * overwrite the file named here, so Bazarr's downloads remain safe.
     */
    private fun hasSidecar(file: Path, lang2: String): Boolean {
        val dir = file.parent ?: return false
        return Files.exists(dir.resolve("${baseName(file)}.$lang2.srt"))
    }

    private fun sidecarTarget(file: Path, lang2: String): Path =
        file.parent.resolve("${baseName(file)}.$lang2.srt")

    /**
     * Does this stream carry [lang2]?
     *
     * The language tag wins whenever it is present — a tagged `pol`
     * track titled "English fansub" is Polish, and treating it as
     * English is exactly the bug that produced Polish subtitles on
     * Super Dragon Ball Heroes S06E03.
     *
     * Only when the tag is absent do we fall back to the track title.
     * Some muxes set no language at all and label the track "English";
     * without this fallback those files are invisible to the extractor
     * and fall through every rung of the ladder.
     */
    private fun matchesLang(s: SubStream, lang2: String): Boolean = streamMatchesLang(s, lang2)

    private fun atomicMove(from: Path, to: Path) {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun deleteQuiet(p: Path) {
        try { Files.deleteIfExists(p) } catch (_: Exception) { /* best-effort */ }
    }

    private fun baseName(file: Path): String {
        val n = file.fileName.toString()
        val dot = n.lastIndexOf('.')
        return if (dot > 0) n.substring(0, dot) else n
    }

    companion object {
        val VIDEO_EXTS = setOf("mkv", "mp4")

        /**
         * Ceiling on the SANITISED sidecar. A 24-min episode lands near
         * 30 KB and a long film under ~300 KB; 4 MB clears any real
         * subtitle while still catching a dump that survived filtering.
         */
        const val MAX_SIDECAR_BYTES = 4 * 1024 * 1024

        /**
         * Ceiling on the RAW ffmpeg output we are willing to decode.
         * Purely a heap guard, applied before [sanitizeSrt] gets a
         * chance to clean the file up.
         */
        const val RAW_READ_LIMIT_BYTES = 32L * 1024 * 1024

        /** SRT-convertible text codecs. */
        val TEXT_CODECS = setOf("ass", "ssa", "subrip", "srt", "mov_text", "webvtt", "text")

        /** Bitmap codecs that can NOT convert to SRT — excluded from selection. */
        val IMAGE_CODECS = setOf("hdmv_pgs_subtitle", "dvd_subtitle", "dvb_subtitle", "xsub")

        /** lang2 -> accepted `tags.language` spellings (2/3-letter + full word). */
        val LANG_ALIASES: Map<String, Set<String>> = mapOf(
            "en" to setOf("en", "eng", "english"),
            "fr" to setOf("fr", "fre", "fra", "french"),
            "ja" to setOf("ja", "jpn", "japanese"),
        )
    }
}

/**
 * ffprobe could not read the file at all (non-zero exit, or the process
 * failed to launch).
 *
 * Deliberately NOT the same as "no subtitle streams": the ladder maps a
 * probe failure to [LadderOutcome.UNREADABLE] and its long backoff,
 * while an empty stream list is a legitimate answer that sends the
 * episode on to Bazarr/Whisper.
 */
/**
 * @param corrupt true when ffprobe said the container itself is unreadable
 *        ([isCorruptProbeOutput]) rather than failing for a transient reason.
 */
class FfmpegProbeException(
    message: String,
    cause: Throwable? = null,
    val corrupt: Boolean = false,
) : RuntimeException(message, cause)

/** A series directory paired with its computed prioritarr priority (1..5, 99 = unknown). */
data class SeriesDir(val path: String, val priority: Int)

/**
 * Pure ordering core for the priority-first sweep. Given the full set of
 * Sonarr series dirs (each with its computed priority) and the configured
 * sub-extract roots, returns the series paths ordered for extraction:
 *
 *   1. Keep only series whose [SeriesDir.path] lives under one of
 *      [subExtractPaths] (prefix match: exact root, or `root + "/"` prefix).
 *   2. Sort by [SeriesDir.priority] ascending (P1 first), then by path
 *      ascending as a deterministic tie-break.
 *
 * Impure Sonarr/PriorityService fetching stays in Main.kt; this is the
 * unit-tested decision core.
 */
internal fun orderSeriesDirsByPriority(
    series: List<SeriesDir>,
    subExtractPaths: List<String>,
): List<String> {
    val roots = subExtractPaths.map { it.trimEnd('/') }
    fun underRoot(path: String): Boolean =
        roots.any { root -> path == root || path.startsWith("$root/") }
    return series
        .filter { underRoot(it.path) }
        .sortedWith(compareBy({ it.priority }, { it.path }))
        .map { it.path }
}

/** One subtitle stream, reduced to the fields selection needs. */
@Serializable
data class SubStream(
    /** Subtitle-relative index — the N in ffmpeg `-map 0:s:N`. */
    val index: Int,
    val codecName: String,
    val language: String? = null,
    val title: String? = null,
    val default: Boolean = false,
    val forced: Boolean = false,
)

/** Per-run aggregate returned to the scheduler + surfaced in job summaries. */
@Serializable
data class SubExtractReport(
    var filesScanned: Int = 0,
    var extracted: Int = 0,
    var skippedHasSidecar: Int = 0,
    var skippedNoTextTrack: Int = 0,
    var errors: Int = 0,
    /** Files skipped because their container is unreadable (see [CorruptMediaRemediator]). */
    var corrupt: Int = 0,
    /** True when [SubtitleExtractor.maxPerRun] stopped the run early. */
    var capHit: Boolean = false,
)

/**
 * Pick the best dialogue track out of already-filtered [candidates].
 *
 * Signs/songs tracks are discarded FIRST, before any disposition is
 * consulted, and are never used as a last resort:
 *
 *  - They hold typesetting and karaoke, not dialogue. Converted to SRT
 *    they yield tens of thousands of junk cues -- ASS vector drawing
 *    commands (`m 50 0 b 22 0 ...`) and per-syllable karaoke -- one
 *    library file reached 726,939 lines / 142 MB.
 *  - Releases DO flag them `default`. Checking `default` first (as this
 *    did originally) picked `[FFF] Signs` over `[FFF] Full Subtitles`
 *    in 52 of 302 bad sidecars found in the library on 2026-08-20.
 *  - Falling back to `candidates.first()` picked a signs track for files
 *    that ship nothing else. That junk sidecar then satisfied the
 *    ladder's "has .en.srt" check, so the episode never climbed to
 *    Bazarr or Whisper. Returning null lets the ladder do its job.
 *
 * Among the surviving dialogue tracks: prefer `default`, then non-forced,
 * else the first. An untitled track is assumed to be dialogue.
 */
internal fun selectSubStream(candidates: List<SubStream>): SubStream? {
    val dialogue = candidates.filterNot { isSignsSongs(it.title) }
    if (dialogue.isEmpty()) return null
    // A forced track (flag or title, as Crunchyroll's "Forced" track
    // is) holds only on-screen text; a full track beats it even when
    // the forced one is flagged default.
    val full = dialogue.filterNot { isForcedTrack(it) }
    full.firstOrNull { it.default }?.let { return it }
    full.firstOrNull()?.let { return it }
    dialogue.firstOrNull { it.default }?.let { return it }
    return dialogue.first()
}

/** Forced = signs-only on-screen text, by disposition or by title. */
internal fun isForcedTrack(s: SubStream): Boolean =
    s.forced || s.title?.lowercase()?.contains("forced") == true

/** Full dialogue text tracks in [lang2]: not forced, not signs/songs. */
internal fun fullTextTracks(streams: List<SubStream>, lang2: String): List<SubStream> = streams.filter {
    streamMatchesLang(it, lang2) && it.codecName.lowercase() in SubtitleExtractor.TEXT_CODECS &&
        !isSignsSongs(it.title) && !isForcedTrack(it)
}

/** `<p><suffix>`, or `<p><suffix>1`, `2`...: never an existing file. */
internal fun freeSibling(p: Path, suffix: String): Path {
    val first = p.resolveSibling("${p.fileName}$suffix")
    if (!Files.exists(first)) return first
    return generateSequence(1) { it + 1 }
        .map { p.resolveSibling("${p.fileName}$suffix$it") }
        .first { !Files.exists(it) }
}

/** Result of [SubtitleExtractor.replaceWithEmbedded]. */
enum class EmbeddedReplace {
    /** No full embedded dialogue track in that language: nothing to do. */
    NO_TRACK,
    /** The sidecar is now the embedded track; the old one is in `.bak`. */
    REPLACED,
    /** The sidecar already was the embedded track. */
    UNCHANGED,
    /** A track exists but extraction failed; the original sidecar was kept. */
    FAILED,
}

/**
 * Drop non-dialogue events from an ASS track, using the style names.
 *
 * This is the layer where signs and karaoke can be identified exactly.
 * ASS carries a style per event -- Ajin S01E01 hides 171 `Main Dialog`
 * events under 20,925 `OP-AJIN-Romaji` karaoke events -- and conversion
 * to SRT destroys that, leaving only text heuristics that cannot tell a
 * karaoke syllable ("wa", "yo") from short dialogue ("No", "Ah").
 *
 * Two rules, both conservative:
 *
 *  - Style names that are unambiguously not dialogue: signs, songs,
 *    karaoke, romaji, drawings, masks. `OP`/`ED` prefixes count only
 *    when followed by a separator or digit, so `Editor` and `Operator`
 *    survive.
 *  - Any event carrying an ASS drawing block (`\p1`), whatever its style.
 *
 * If the rules would strip every event the track is not what we assumed,
 * so the input is returned untouched rather than an empty file.
 */
internal fun filterAssDialogue(ass: String): String {
    val lines = ass.split("\n")
    var dialogue = 0
    var kept = 0
    val out = ArrayList<String>(lines.size)
    for (line in lines) {
        if (!line.startsWith(ASS_EVENT_PREFIX)) {
            out += line
            continue
        }
        dialogue++
        val fields = line.removePrefix(ASS_EVENT_PREFIX).split(",", limit = ASS_TEXT_FIELD + 1)
        val style = fields.getOrNull(ASS_STYLE_FIELD)?.trim().orEmpty()
        val text = fields.getOrNull(ASS_TEXT_FIELD).orEmpty()
        if (isNonDialogueStyle(style) || ASS_DRAW_BLOCK_REGEX.containsMatchIn(text)) continue
        out += line
        kept++
    }
    if (dialogue > 0 && kept == 0) return ass
    return out.joinToString("\n")
}

private fun isNonDialogueStyle(style: String): Boolean {
    val s = style.lowercase().trim()
    if (NON_DIALOGUE_WORDS.any { it in s }) return true
    return isSongStyleCode(s)
}

/**
 * An `OP`/`ED` song style, by either of the two shapes seen in the
 * library: a bare short code (`OPR`, `OPE`, `ED2` — Alya S01E02) or a
 * longer name whose third character is a separator or digit
 * (`OP-AJIN-English`, `ED1-English`, `OP-R`).
 *
 * Both are needed. Requiring the separator alone let 1,756 karaoke
 * events through as `OPR`/`OPE`; the length bound alone let 1,468
 * through as `OP-AJIN-English`. A third character that is a letter
 * means an ordinary word, so `editor` and `operator` are safe.
 */
private fun isSongStyleCode(s: String): Boolean {
    if (!s.startsWith("op") && !s.startsWith("ed")) return false
    if (s.length <= MAX_SONG_CODE_LEN) return true
    return !s[2].isLetter()
}

/** `OPR`, `OPE`, `ED2`, `OP-R` are song codes; `Editor` is not. */
private const val MAX_SONG_CODE_LEN = 4

private const val ASS_EVENT_PREFIX = "Dialogue:"

/** `Layer,Start,End,Style,Name,MarginL,MarginR,MarginV,Effect,Text` */
private const val ASS_STYLE_FIELD = 3
private const val ASS_TEXT_FIELD = 9

private val NON_DIALOGUE_WORDS = listOf(
    "sign", "song", "karaoke", "romaji", "romanji", "drawing", "mask", "typeset",
    "opening", "ending", "lyric",
)


/** An ASS drawing block: `{\p1}` through `{\p9}`. */
private val ASS_DRAW_BLOCK_REGEX = Regex("""\\p[1-9]""")

/**
 * Clean an ffmpeg-converted SRT: strip styling, drop cues that aren't
 * dialogue, renumber what survives.
 *
 * Track selection alone can't fix this. Many fansub "Full Subtitles"
 * tracks carry dialogue AND typesetting in one stream -- Assassination
 * Classroom S02E05 has 354 dialogue events against 12,886 `\p1` vector
 * drawing events. ffmpeg has no notion of an ASS drawing block, so it
 * emits the raw drawing commands as cue text:
 *
 *     m 50 0 b 22 0 0 22 0 50 0 78 22 100 50 100
 *
 * Dropping those took that episode from 15,943 cues / 2.7 MB to 3,098,
 * with every line of dialogue intact.
 *
 * A cue is dropped when, after tag stripping, it is blank or is a pure
 * drawing command. The drawing test deliberately requires a leading
 * `m <x> <y>` move AND a body of nothing but drawing tokens, so ordinary
 * numeric dialogue survives: `555-0199 555-0123` and `1997, 1998, 1999`
 * are kept.
 */
internal fun sanitizeSrt(raw: String): String {
    val blocks = raw.replace("\r\n", "\n").trim().split(BLANK_LINE_REGEX)
    val cues = ArrayList<Cue>(blocks.size)
    for (block in blocks) {
        val lines = block.split("\n").filter { it.isNotBlank() }
        val timingAt = lines.indexOfFirst { it.contains(CUE_ARROW) }
        if (timingAt < 0) continue
        val span = parseTiming(lines[timingAt]) ?: continue
        val text = stripFontTags(lines.drop(timingAt + 1).joinToString("\n")).trim()
        if (text.isEmpty() || isDrawingCue(text)) continue
        cues += Cue(span.first, span.second, text)
    }
    val merged = mergeRepeats(cues).sortedWith(compareBy({ it.startMs }, { it.endMs }))
    if (merged.isEmpty()) return ""
    return merged.mapIndexed { i, c ->
        "${i + 1}\n${fmtTime(c.startMs)} --> ${fmtTime(c.endMs)}\n${c.text}"
    }.joinToString("\n\n") + "\n"
}

private data class Cue(val startMs: Int, val endMs: Int, val text: String)

/**
 * Collapse cues repeating the same text over a contiguous stretch.
 *
 * An animated ASS sign emits one cue per frame: Akame ga Kill S01E06
 * carried "Congratulations" 226 times in 40 ms slices across 4.7 s,
 * interleaved with two other phrases -- 678 cues for three lines of
 * on-screen text, which Plex renders as a flicker.
 *
 * Grouping by text rather than walking adjacent cues is deliberate: the
 * phrases interleave, so consecutive cues are rarely equal. Only spans
 * separated by at most [MERGE_GAP_MS] merge, so a line genuinely said
 * again later stays its own cue.
 */
private fun mergeRepeats(cues: List<Cue>): List<Cue> {
    val out = ArrayList<Cue>()
    for ((text, group) in cues.groupBy { it.text }) {
        val sorted = group.sortedBy { it.startMs }
        var start = sorted[0].startMs
        var end = sorted[0].endMs
        for (c in sorted.drop(1)) {
            if (c.startMs <= end + MERGE_GAP_MS) {
                if (c.endMs > end) end = c.endMs
            } else {
                out += Cue(start, end, text)
                start = c.startMs
                end = c.endMs
            }
        }
        out += Cue(start, end, text)
    }
    return out
}

/** `00:16:45,770 --> 00:16:50,480` to a millisecond pair. */
private fun parseTiming(line: String): Pair<Int, Int>? {
    val m = TIMING_REGEX.find(line) ?: return null
    val g = m.groupValues
    return toMs(g[1], g[2], g[3], g[4]) to toMs(g[5], g[6], g[7], g[8])
}

private fun toMs(h: String, m: String, sec: String, milli: String): Int =
    h.toInt() * 3_600_000 + m.toInt() * 60_000 + sec.toInt() * 1_000 + milli.toInt()

private fun fmtTime(total: Int): String = "%02d:%02d:%02d,%03d".format(
    total / 3_600_000, (total / 60_000) % 60, (total / 1_000) % 60, total % 1_000,
)

/** Longest silent gap still treated as one continuous on-screen line. */
private const val MERGE_GAP_MS = 500

private val TIMING_REGEX = Regex(
    """(\d{2}):(\d{2}):(\d{2}),(\d{3})\s*-->\s*(\d{2}):(\d{2}):(\d{2}),(\d{3})""",
)

/**
 * Is this cue an ASS vector drawing rather than dialogue?
 *
 * Matches a LEADING drawing run, not the whole cue. A karaoke highlight
 * shape is emitted glued to its syllable -- `<b>m 0 1 l 1 2 l 2 1 l 1
 * 0Fu</b>` -- and whole-cue matching walked past 844 of those across 22
 * of 25 files in a single sweep. Real dialogue never begins with an ASS
 * drawing path, so a long leading run of drawing tokens is decisive.
 *
 * Requiring the leading `m <x> <y>` move is what keeps numeric dialogue
 * safe: "555-0199 555-0123" and "1997, 1998, 1999, 2000" never match.
 */
internal fun isDrawingCue(text: String): Boolean {
    val body = text.replace(INLINE_TAG_REGEX, "").trimStart()
    if (!DRAW_START_REGEX.containsMatchIn(body)) return false
    var i = 0
    while (i < body.length && body[i] in DRAW_TOKEN_CHARS) i++
    return i >= MIN_DRAWING_LEN
}

/** Bold/italic/underline markup, stripped only to test the text beneath. */
private val INLINE_TAG_REGEX = Regex("</?[biu]>", RegexOption.IGNORE_CASE)

/** Drawing verbs, coordinates and separators. */
private const val DRAW_TOKEN_CHARS = "mlbspcn0123456789 .,-"

private const val MIN_DRAWING_LEN = 12
private val BLANK_LINE_REGEX = Regex("""\n\s*\n""")

/** A leading ASS move command: `m 50 0 ` or `m -12.5 8,`. */
private val DRAW_START_REGEX = Regex("""^m -?\d+(\.\d+)? -?\d+(\.\d+)?[ ,]""")


/**
 * Defence in depth behind [selectSubStream]: does this SRT look like a
 * typesetting/karaoke dump rather than dialogue?
 *
 * Selection is title-based, and titles lie. This catches the output
 * itself on two signals no real subtitle track produces:
 *
 *  - ASS vector drawing commands surviving as cue text (`m 12 34 l ...`,
 *    `m 12 34 b ...`). Five or more means we extracted a mask layer.
 *  - An absurd cue count. A 2-hour film sits near 2,000; the junk files
 *    ranged from 88,000 to 181,000. 5,000 clears any real subtitle by a
 *    wide margin.
 */
internal fun looksLikeTypesettingDump(srt: String): Boolean {
    if (DRAW_CMD_REGEX.findAll(srt).take(DRAW_CMD_LIMIT).count() >= DRAW_CMD_LIMIT) return true
    if (countCues(srt) > MAX_PLAUSIBLE_CUES) return true
    return isPerCharacterKaraoke(srt)
}

/**
 * Per-character karaoke emits one cue per syllable-letter, filling the
 * file with one- and two-character cues. Real dialogue has occasional
 * short lines ("No", "Yeah!") but never in this proportion. This is what
 * finally caught 86 - Eighty Six S01E14, which had no drawing commands
 * and sat under the cue ceiling at 4,463.
 */
private fun isPerCharacterKaraoke(srt: String): Boolean {
    val texts = cueTexts(srt)
    if (texts.size < MIN_CUES_FOR_KARAOKE_CHECK) return false
    val tiny = texts.count { it.length <= TINY_CUE_LEN }
    return tiny.toDouble() / texts.size >= TINY_CUE_RATIO
}

/** Cue text bodies, tags stripped, blanks dropped. */
private fun cueTexts(srt: String): List<String> {
    val out = ArrayList<String>()
    for (block in srt.trim().split(BLANK_LINE_REGEX)) {
        val lines = block.split("\n").filter { it.isNotBlank() }
        val at = lines.indexOfFirst { it.contains(CUE_ARROW) }
        if (at < 0) continue
        val text = stripFontTags(lines.drop(at + 1).joinToString(" ")).trim()
        if (text.isNotEmpty()) out += text
    }
    return out
}

private const val MIN_CUES_FOR_KARAOKE_CHECK = 200
private const val TINY_CUE_LEN = 2
private const val TINY_CUE_RATIO = 0.30

private fun countCues(srt: String): Int {
    var n = 0
    var i = srt.indexOf(CUE_ARROW)
    while (i >= 0) {
        n++
        i = srt.indexOf(CUE_ARROW, i + CUE_ARROW.length)
    }
    return n
}

private const val CUE_ARROW = "-->"
private const val DRAW_CMD_LIMIT = 5
private const val MAX_PLAUSIBLE_CUES = 5_000

/** An ASS drawing command at the start of a cue line: `m 50 0 b 22 0 ...`. */
private val DRAW_CMD_REGEX = Regex("""^m -?\d+ -?\d+ [lbm] """, RegexOption.MULTILINE)

internal fun isSignsSongs(title: String?): Boolean {
    val t = title?.lowercase() ?: return false
    return t.contains("sign") || t.contains("song")
}

/**
 * Strip ASS-derived `<font ...>` / `</font>` styling from SRT text
 * while keeping the bold/italic/underline tags Plex renders. Pure so
 * it can be unit-tested in isolation.
 */
internal fun stripFontTags(input: String): String =
    input.replace(FONT_TAG_REGEX, "")
        .replace(ASS_OVERRIDE_REGEX, "")
        .replace(ASS_LINEBREAK_REGEX, "\n")
        .replace(ASS_HARDSPACE_REGEX, " ")
        .replace(MULTI_SPACE_REGEX, " ")
        .trim()

/**
 * ASS escapes carry no meaning in SRT and reached the viewer as literal
 * text -- 58 across 12 of 25 files in one sweep, including
 * "I might have \\h\\h...\\h\\hdifferent interests." `\\N` and `\\n` are line
 * breaks, `\\h` is a hard space. Both are anchored to the escape character
 * so an ordinary backslash in text (a Windows path) is untouched.
 */
private val ASS_LINEBREAK_REGEX = Regex("""\\[Nn]""")
private val ASS_HARDSPACE_REGEX = Regex("""\\h""")

/** Hard spaces collapse into runs; SRT has no use for them. */
private val MULTI_SPACE_REGEX = Regex(" {2,}")

private val FONT_TAG_REGEX = Regex("</?font[^>]*>", RegexOption.IGNORE_CASE)

/**
 * Every `{...}` block in ASS is markup or a typesetter comment, and no
 * ASS renderer ever displays one -- so all of them are stripped.
 *
 * Matching only `{\` and `{=` was not enough: one sweep left 28,845
 * tags across 24 of 25 files. Per-letter karaoke colour runs are written
 * `{*\c&H424649&}` (note the `*`), and fansubs leave editorial notes
 * like `{Preview}`, `{eyecatch}` and `{volume: extend sub a bit}` inline.
 * Bold/italic/underline markup is HTML, not braces, so it survives.
 */
private val ASS_OVERRIDE_REGEX = Regex("""\{[^}]*}""")

/**
 * Real ffprobe/ffmpeg seams. Kept out of [SubtitleExtractor] so the
 * reconciler stays subprocess-free (and thus unit-testable). Wired into
 * the reconciler from Main.kt. There is no existing ProcessBuilder
 * precedent in this codebase — this is the one place we shell out.
 */
object FfmpegSubtitleIo {
    private val logger = LoggerFactory.getLogger(FfmpegSubtitleIo::class.java)

    /**
     * List the subtitle streams of [file] via ffprobe (JSON).
     *
     * THROWS [FfmpegProbeException] when ffprobe itself fails, rather
     * than returning an empty list. An empty list is a real, meaningful
     * answer ("this file has no subtitle streams"), and conflating the
     * two made [LadderOutcome.UNREADABLE] unreachable in production: a
     * corrupt file probed as "no embedded track", climbed to Whisper,
     * failed there, and was filed as UPSTREAM_DOWN with a 1-hour retry
     * instead of UNREADABLE with its long backoff.
     */
    suspend fun probe(file: Path): List<SubStream> = withContext(Dispatchers.IO) {
        val cmd = listOf(
            "ffprobe", "-v", "error",
            "-select_streams", "s",
            "-show_entries", "stream=index,codec_name:stream_tags=language,title:stream_disposition=default,forced",
            "-of", "json",
            file.toString(),
        )
        try {
            val proc = ProcessBuilder(cmd).redirectErrorStream(false).start()
            val out = proc.inputStream.bufferedReader().readText()
            val err = proc.errorStream.bufferedReader().readText() // drain stderr
            val code = proc.waitFor()
            if (code != 0) {
                val corrupt = isCorruptProbeOutput(err)
                // A corrupt container is reported once by CorruptMediaRemediator;
                // keep the raw ffprobe noise for transient failures only.
                if (!corrupt) logger.warn("sub-extract: ffprobe exit {} for {}: {}", code, file, err.take(300))
                throw FfmpegProbeException("ffprobe exit $code for $file", corrupt = corrupt)
            }
            parseFfprobe(out)
        } catch (e: FfmpegProbeException) {
            throw e
        } catch (e: Exception) {
            logger.warn("sub-extract: ffprobe launch failed for {}: {}", file, e.message)
            throw FfmpegProbeException("ffprobe launch failed for $file: ${e.message}", e)
        }
    }

    /** Extract subtitle stream `0:s:[streamIndex]` from [file] into [target] as SRT. */
    /**
     * Extract subtitle stream `0:s:[streamIndex]` from [file] to SRT at
     * [target], by way of ASS so the style names can be used.
     *
     * Going through ASS is the point. Style names are the only exact
     * signal for what is dialogue and what is a sign or karaoke line --
     * Ajin S01E01 hides 171 `Main Dialog` events under 20,925
     * `OP-AJIN-Romaji` ones -- and converting straight to SRT throws
     * that away, leaving downstream text heuristics unable to tell a
     * karaoke syllable ("wa") from short dialogue ("No"). Seven
     * successive SRT-level filters failed to close that gap.
     *
     * `-c:s ass` rather than `-c copy`, so a subrip source converts too
     * and takes the same path (it simply lands in one Default style).
     */
    suspend fun extract(file: Path, streamIndex: Int, target: Path): Boolean = withContext(Dispatchers.IO) {
        val rawAss = Files.createTempFile("sub-extract-raw-", ".ass")
        val cleanAss = Files.createTempFile("sub-extract-clean-", ".ass")
        try {
            if (!run(
                    listOf(
                        "ffmpeg", "-v", "error", "-y",
                        "-i", file.toString(),
                        "-map", "0:s:$streamIndex",
                        "-c:s", "ass",
                        "-f", "ass",
                        rawAss.toString(),
                    ),
                    file, streamIndex,
                )
            ) {
                return@withContext false
            }
            Files.writeString(cleanAss, filterAssDialogue(Files.readString(rawAss)))
            // Force the SRT muxer explicitly: the temp target ends in
            // ".srt.tmp", and ffmpeg would otherwise try to infer the
            // format from the ".tmp" extension and fail ("Unable to
            // choose an output format").
            if (!run(
                    listOf("ffmpeg", "-v", "error", "-y", "-i", cleanAss.toString(), "-f", "srt", target.toString()),
                    file, streamIndex,
                )
            ) {
                return@withContext false
            }
            Files.exists(target)
        } catch (e: Exception) {
            logger.warn("sub-extract: extraction failed for {} (s:{}): {}", file, streamIndex, e.message)
            false
        } finally {
            runCatching { Files.deleteIfExists(rawAss) }
            runCatching { Files.deleteIfExists(cleanAss) }
        }
    }

    private fun run(cmd: List<String>, file: Path, streamIndex: Int): Boolean = try {
        val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val log = proc.inputStream.bufferedReader().readText()
        val code = proc.waitFor()
        if (code != 0) {
            logger.warn("sub-extract: ffmpeg exit {} for {} (s:{}): {}", code, file, streamIndex, log.take(300))
            false
        } else {
            true
        }
    } catch (e: Exception) {
        logger.warn("sub-extract: ffmpeg launch failed for {}: {}", file, e.message)
        false
    }

    /**
     * Convert a standalone subtitle file to SRT. `-f srt` is mandatory:
     * the temp target ends `.tmp`, so ffmpeg cannot infer the format and
     * fails with "Unable to choose an output format".
     */
    suspend fun convertSubtitleFile(src: Path, target: Path): Boolean = withContext(Dispatchers.IO) {
        val cmd = listOf("ffmpeg", "-v", "error", "-y", "-i", src.toString(), "-f", "srt", target.toString())
        try {
            // DISCARD rather than merge-and-never-read: nothing consumes
            // the merged stream here, so a chatty failure would fill the
            // pipe buffer and hang until the 5-minute timeout. Same shape
            // of bug as FfmpegAudioIo.extractWav had.
            val p = ProcessBuilder(cmd)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
            if (!p.waitFor(5, TimeUnit.MINUTES)) { p.destroyForcibly(); return@withContext false }
            p.exitValue() == 0
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Parse ffprobe's `-select_streams s -of json` output into
     * [SubStream]s. The subtitle-relative index is the position in the
     * returned list (ffprobe enumerates subtitle streams in file order,
     * matching ffmpeg's `0:s:N` numbering). Internal for unit testing.
     */
    internal fun parseFfprobe(json: String): List<SubStream> {
        val root = try {
            Json.parseToJsonElement(json) as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return emptyList()
        val streams = (root["streams"] as? JsonArray) ?: return emptyList()
        return streams.mapIndexedNotNull { i, el ->
            val o = el as? JsonObject ?: return@mapIndexedNotNull null
            val codec = o["codec_name"]?.jsonPrimitive?.contentOrNull ?: return@mapIndexedNotNull null
            val tags = o["tags"] as? JsonObject
            val disp = o["disposition"] as? JsonObject
            SubStream(
                index = i,
                codecName = codec,
                language = tags?.get("language")?.jsonPrimitive?.contentOrNull,
                title = tags?.get("title")?.jsonPrimitive?.contentOrNull,
                default = (disp?.get("default")?.jsonPrimitive?.intOrNull ?: 0) == 1,
                forced = (disp?.get("forced")?.jsonPrimitive?.intOrNull ?: 0) == 1,
            )
        }
    }
}

/** Does this stream carry [lang2] (by tag, or by title when untagged)? */
internal fun streamMatchesLang(s: SubStream, lang2: String): Boolean {
    val aliases = SubtitleExtractor.LANG_ALIASES[lang2] ?: setOf(lang2)
    val lang = s.language?.lowercase()?.trim()
    if (!lang.isNullOrEmpty() && lang != "und") return lang in aliases
    val title = s.title?.lowercase()?.trim() ?: return false
    // Exact title match against any alias is always safe.
    if (title in aliases) return true
    // Substring matching is allowed ONLY for the long, unambiguous
    // spellings ("eng"/"english", "fre"/"fra"/"french") so that
    // "English (Full)" still matches. The 2-letter alias must never
    // substring-match: "en" is inside "Legendas" (Portuguese) and
    // "Slovenian", and a false positive there writes a foreign track
    // as <base>.en.srt, which the ladder then treats as SATISFIED
    // forever while Plex serves it as English - precisely the
    // wrong-language-subtitle bug this whole feature exists to
    // eliminate.
    return aliases.any { alias -> alias.length > 2 && title.contains(alias) }
}
