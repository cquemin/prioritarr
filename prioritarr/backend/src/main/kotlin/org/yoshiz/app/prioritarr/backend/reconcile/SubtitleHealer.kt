package org.yoshiz.app.prioritarr.backend.reconcile

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.time.Duration
import java.time.Instant

enum class HealAction {
    /** Now the video's own track; the original is `.broken`. */
    REBUILT,
    /** Set aside, and Bazarr was asked for that episode. */
    SEARCH_REQUESTED,
    /** Set aside; not a Sonarr episode, so left to Bazarr's daily disk scan. */
    SET_ASIDE,
    /** Report-only equivalents. */
    WOULD_REBUILD,
    WOULD_SEARCH,
    /** Nothing done, for the reason named. */
    NO_VIDEO,
    VIDEO_UNREADABLE,
    WRONG_TYPE,
    FAILED,
    /** Over this run's cap; picked up next run. */
    DEFERRED,
}

@Serializable
data class HealFinding(val path: String, val lang: String, val health: SubtitleHealth, val action: HealAction)

@Serializable
data class HealReport(
    val reportOnly: Boolean,
    var scanned: Int = 0,
    /** Short files left alone: the video has no full track to replace them with. */
    var shortKept: Int = 0,
    var unreadable: Int = 0,
    val findings: MutableList<HealFinding> = mutableListOf(),
) {
    fun summary(): String {
        val byAction = findings.groupingBy { it.action }.eachCount().toSortedMap()
            .entries.joinToString(" ") { "${it.key.name.lowercase()}=${it.value}" }
        return (if (reportOnly) "report only: " else "") +
            "scanned=$scanned damaged=${findings.count { it.health.damaged }} shortKept=$shortKept" +
            (if (unreadable > 0) " unreadable=$unreadable" else "") +
            (if (byAction.isEmpty()) "" else " $byAction")
    }
}

/**
 * Finds damaged `.en.srt` / `.fr.srt` sidecars and replaces them: from the
 * video's own text track when it has one, through Bazarr otherwise.
 *
 * sub-extract only asks whether a sidecar exists, so an empty or blanked one
 * blocked its own replacement for months. See docs/specs/2026-12-25-sub-heal-design.md.
 *
 * Originals are renamed to `.broken`, never deleted.
 */
class SubtitleHealer(
    private val paths: () -> List<String>,
    private val langs: () -> List<String>,
    private val maxRepairs: () -> Int,
    private val maxSearches: () -> Int,
    private val reportOnly: () -> Boolean,
    private val probe: suspend (Path) -> List<SubStream>,
    /** [SubtitleExtractor.replaceWithEmbedded] with the `.broken` suffix. */
    private val rebuild: suspend (video: Path, lang2: String) -> EmbeddedReplace,
    /** Sonarr (seriesId, episodeId) of a video, or null when it is not an episode. */
    private val resolveEpisode: suspend (Path) -> Pair<Long, Long>?,
    private val searchBazarr: suspend (seriesId: Long, episodeId: Long, lang2: String) -> Boolean,
    private val onChange: (HealFinding) -> Unit = {},
    private val now: () -> Instant = Instant::now,
) {
    private val logger = LoggerFactory.getLogger(SubtitleHealer::class.java)

    suspend fun sweep(): HealReport {
        val report = HealReport(reportOnly = reportOnly())
        val targetLangs = langs().map { it.lowercase() }
        var repairs = 0
        var searches = 0
        for (root in paths().map { Paths.get(it) }.filter { Files.isDirectory(it) }) {
            for ((dir, names) in subtitleDirs(root, targetLangs)) {
                for (name in names.sorted()) {
                    val lang = targetLangs.firstOrNull { name.endsWith(".$it.srt") } ?: continue
                    val sub = dir.resolve(name)
                    val health = try {
                        if (Files.getLastModifiedTime(sub).toInstant() > now().minus(SETTLE)) continue
                        inspectSubtitle(Files.readAllBytes(sub))
                    } catch (e: Exception) {
                        logger.warn("sub-heal: cannot read {}: {}", sub, e.message)
                        report.unreadable++
                        continue
                    }
                    report.scanned++
                    if (health == SubtitleHealth.OK) continue
                    val action = try {
                        heal(sub, lang, health, report.reportOnly, repairs < maxRepairs(), searches < maxSearches())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.warn("sub-heal: {} failed: {}", sub, e.message)
                        HealAction.FAILED
                    }
                    if (action == null) { report.shortKept++; continue }
                    if (action == HealAction.REBUILT) repairs++
                    if (action == HealAction.SEARCH_REQUESTED) searches++
                    val finding = HealFinding(sub.toString(), lang, health, action)
                    report.findings += finding
                    if (action in CHANGES) onChange(finding)
                }
            }
        }
        logger.info("sub-heal: {}", report.summary())
        return report
    }

    /** Null = a short file with nothing better available. */
    private suspend fun heal(
        sub: Path,
        lang: String,
        health: SubtitleHealth,
        dry: Boolean,
        mayRebuild: Boolean,
        maySearch: Boolean,
    ): HealAction? {
        if (health == SubtitleHealth.WRONG_TYPE) return HealAction.WRONG_TYPE
        val base = sub.fileName.toString().removeSuffix(".$lang.srt")
        val video = VIDEO_EXTS.map { sub.resolveSibling("$base.$it") }.firstOrNull { Files.exists(it) }
            ?: return if (health.damaged) HealAction.NO_VIDEO else null
        val streams = try {
            probe(video)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return if (health.damaged) HealAction.VIDEO_UNREADABLE else null
        }

        if (fullTextTracks(streams, lang).isNotEmpty()) {
            if (dry) return HealAction.WOULD_REBUILD
            if (!mayRebuild) return HealAction.DEFERRED
            when (rebuild(video, lang)) {
                EmbeddedReplace.REPLACED -> return HealAction.REBUILT
                // Already identical to the track: it really is that short.
                EmbeddedReplace.UNCHANGED -> return null
                // An unlabelled signs track, or a failed extraction. The
                // original is back in place; fall through to Bazarr.
                EmbeddedReplace.FAILED, EmbeddedReplace.NO_TRACK -> Unit
            }
        }
        if (!health.damaged) return null
        if (dry) return HealAction.WOULD_SEARCH
        if (!maySearch) return HealAction.DEFERRED

        val episode = resolveEpisode(video)
        val aside = freeSibling(sub, ".broken")
        Files.move(sub, aside)
        if (episode == null) return HealAction.SET_ASIDE
        val asked = try {
            searchBazarr(episode.first, episode.second, lang)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("sub-heal: Bazarr request failed for {}: {}", sub, e.message)
            false
        }
        if (asked) return HealAction.SEARCH_REQUESTED
        // Put it back, or the next run would not see it and never ask again.
        if (!Files.exists(sub)) Files.move(aside, sub)
        return HealAction.FAILED
    }

    /** Directory -> matching sidecar names. Unreadable folders are skipped, not fatal. */
    private fun subtitleDirs(root: Path, langs: List<String>): Map<Path, List<String>> {
        val out = sortedMapOf<Path, MutableList<String>>()
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                val n = file.fileName.toString()
                if (attrs.isRegularFile && langs.any { n.endsWith(".$it.srt") }) {
                    out.getOrPut(file.parent) { mutableListOf() } += n
                }
                return FileVisitResult.CONTINUE
            }
            override fun visitFileFailed(file: Path, exc: java.io.IOException): FileVisitResult {
                logger.warn("sub-heal: skipping {}: {}", file, exc.message)
                return FileVisitResult.CONTINUE
            }
        })
        return out
    }

    private companion object {
        /** Bazarr or an extraction may still be writing anything newer. */
        val SETTLE: Duration = Duration.ofMinutes(10)
        val VIDEO_EXTS = listOf("mkv", "mp4", "avi", "m4v")
        val CHANGES = setOf(HealAction.REBUILT, HealAction.SEARCH_REQUESTED, HealAction.SET_ASIDE)
    }
}
