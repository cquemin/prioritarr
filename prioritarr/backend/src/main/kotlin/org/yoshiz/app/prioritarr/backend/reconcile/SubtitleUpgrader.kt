package org.yoshiz.app.prioritarr.backend.reconcile

import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.OffsetDateTime

/** An episode file in scope (Japanese-language series), as Sonarr sees it now. */
data class UpgradeCandidate(
    val seriesId: Long,
    val episodeId: Long,
    val episodeFileId: Long,
    val videoPath: Path,
    /** Vertical resolution of the file's Sonarr quality, e.g. 1080. 0 = unknown. */
    val resolution: Int,
    /** Release name the file came from, so the same release is never re-grabbed. */
    val sceneName: String? = null,
    val priority: Int = 5,
)

/** Persisted per-episode subtitle quality and upgrade progress. */
data class SubQualityState(
    val episodeId: Long,
    val seriesId: Long,
    val episodeFileId: Long,
    val tier: SubtitleTier,
    val checkedAt: String,
    val status: UpgradeStatus,
    val searchAttempts: Int = 0,
    /** ISO offset timestamp; null = due now. */
    val nextSearchAt: String? = null,
    val pendingTitle: String? = null,
    val pendingDownloadId: String? = null,
    val pendingSince: String? = null,
    val pendingFromTier: SubtitleTier? = null,
    val pendingFromFileId: Long? = null,
    /** Normalized titles of releases already grabbed for this episode. */
    val tried: Set<String> = emptySet(),
    val lastDetail: String? = null,
    val priority: Int = 5,
)

/** A Sonarr queue record for a pending grab. */
data class PendingDownload(
    val downloadId: String?,
    val title: String,
    /** Sonarr `trackedDownloadState`, e.g. downloading, importBlocked, importPending. */
    val state: String,
    val messages: List<String>,
)

/** Per-sweep counters for the job summary. */
data class UpgradeReport(
    var probed: Int = 0,
    var searched: Int = 0,
    var grabbed: Int = 0,
    var noRelease: Int = 0,
    var forcedImports: Int = 0,
    var improved: Int = 0,
    var notImproved: Int = 0,
    var errors: Int = 0,
) {
    fun summary(): String =
        "$probed probed, $searched searched, $grabbed grabbed, $forcedImports imported over, " +
            "$improved improved, $notImproved not improved, $noRelease no release" +
            if (errors > 0) ", $errors errors" else ""
}

/**
 * Upgrades episodes whose English subtitle is below the target tier.
 *
 * Sonarr has no notion of subtitles: an Amazon WEB-DL with only Japanese
 * subs and the Crunchyroll multi-sub WEB-DL of the same episode are both
 * WEBDL-1080p, so it never replaces one with the other. This job:
 *
 * 1. probes each in-scope file and records its [SubtitleTier];
 * 2. for a file below target, runs Sonarr's interactive search and grabs
 *    a release whose title signals English subtitles ([pickUpgradeRelease]);
 * 3. when Sonarr then refuses the download as "not an upgrade", imports
 *    it over the existing file - the old file is replaced only once the
 *    new one is in place;
 * 4. probes the new file. No improvement means the release is remembered
 *    and the episode backs off ([upgradeBackoff]), so it never loops on
 *    the same release.
 *
 * Every Sonarr, ffprobe and DB touch is a seam, so the state machine is
 * tested without any of them.
 */
class SubtitleUpgrader(
    private val candidates: suspend () -> List<UpgradeCandidate>,
    private val probeTier: suspend (UpgradeCandidate) -> SubtitleTier?,
    private val currentFile: suspend (episodeId: Long) -> UpgradeCandidate?,
    private val searchReleases: suspend (episodeId: Long) -> List<ReleaseOption>,
    private val grab: suspend (ReleaseOption) -> Unit,
    private val findPending: suspend (episodeId: Long, title: String, downloadId: String?) -> PendingDownload?,
    private val importOverExisting: suspend (downloadId: String) -> Boolean,
    private val loadState: (Long) -> SubQualityState?,
    private val saveState: (SubQualityState) -> Unit,
    private val pendingStates: () -> List<SubQualityState>,
    private val searchableStates: () -> List<SubQualityState>,
    private val targetTier: () -> SubtitleTier,
    private val maxSearchesPerSweep: () -> Int,
    private val maxProbesPerSweep: () -> Int,
    private val dryRun: () -> Boolean,
    private val now: () -> OffsetDateTime,
    private val format: (OffsetDateTime) -> String,
    private val audit: (action: String, episodeId: Long, detail: String) -> Unit = { _, _, _ -> },
) {
    private val logger = LoggerFactory.getLogger(SubtitleUpgrader::class.java)

    suspend fun sweep(): UpgradeReport {
        val report = UpgradeReport()
        for (row in pendingStates()) guarded(report, row.episodeId) { resolvePending(row, report) }

        var probes = maxProbesPerSweep().coerceAtLeast(0)
        for (c in candidates()) {
            if (probes <= 0) break
            guarded(report, c.episodeId) { if (refresh(c, report)) probes-- }
        }

        var budget = maxSearchesPerSweep().coerceAtLeast(0)
        val target = targetTier()
        val nowIso = format(now())
        val due = searchableStates()
            // Not just WAITING: raising the target makes AT_TARGET rows
            // eligible again without waiting for their weekly re-probe.
            .filter { (it.status == UpgradeStatus.WAITING || it.status == UpgradeStatus.AT_TARGET) && it.tier < target }
            .filter { it.nextSearchAt == null || it.nextSearchAt <= nowIso }
            .sortedWith(compareBy<SubQualityState> { it.tier.ordinal }.thenBy { it.priority }.thenBy { it.nextSearchAt ?: "" })
        for (row in due) {
            if (budget <= 0) break
            budget--
            guarded(report, row.episodeId) { searchAndGrab(row, report) }
        }
        logger.info("sub-upgrade: {}", report.summary())
        return report
    }

    /**
     * Re-tier one episode right after Sonarr imported a file for it, so a
     * fresh Amazon WEB-DL starts searching for its subtitled twin on the
     * next sweep instead of waiting for the rotating scan to reach it.
     */
    suspend fun onImport(episodeId: Long) {
        val report = UpgradeReport()
        val row = loadState(episodeId)
        if (row?.status == UpgradeStatus.PENDING) {
            resolvePending(row, report)
            return
        }
        val c = currentFile(episodeId) ?: return
        refresh(c, report, force = true)
    }

    /** Probe [c] when it is new, its file changed, or its tier is a week old. Returns true when it probed. */
    private suspend fun refresh(c: UpgradeCandidate, report: UpgradeReport, force: Boolean = false): Boolean {
        val prior = loadState(c.episodeId)
        if (prior?.status == UpgradeStatus.PENDING) return false
        val fileChanged = prior == null || prior.episodeFileId != c.episodeFileId
        val stale = prior != null && prior.checkedAt < format(now().minusDays(7))
        if (!force && !fileChanged && !stale) return false

        val tier = probeTier(c) ?: return true
        report.probed++
        val target = targetTier()
        saveState(
            SubQualityState(
                episodeId = c.episodeId,
                seriesId = c.seriesId,
                episodeFileId = c.episodeFileId,
                tier = tier,
                checkedAt = format(now()),
                status = if (tier >= target) UpgradeStatus.AT_TARGET else UpgradeStatus.WAITING,
                // A new file is a new start; a re-check keeps the backoff.
                searchAttempts = if (fileChanged) 0 else prior!!.searchAttempts,
                nextSearchAt = if (fileChanged) null else prior!!.nextSearchAt,
                tried = prior?.tried.orEmpty(),
                lastDetail = if (fileChanged) "tier ${tier.name}" else prior!!.lastDetail,
                priority = c.priority,
            ),
        )
        return true
    }

    private suspend fun searchAndGrab(row: SubQualityState, report: UpgradeReport) {
        val file = currentFile(row.episodeId)
        if (file == null) {
            saveState(row.copy(status = UpgradeStatus.NOT_APPLICABLE, lastDetail = "no file"))
            return
        }
        if (file.episodeFileId != row.episodeFileId) {
            refresh(file, report, force = true)
            return
        }
        val releases = try {
            searchReleases(row.episodeId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Sonarr or the indexers hiccuped: not the episode's fault, so
            // no attempt is spent.
            logger.warn("sub-upgrade: search failed for episode {}: {}", row.episodeId, e.message)
            saveState(row.copy(nextSearchAt = format(now().plusHours(1)), lastDetail = "search failed: ${e.message}"))
            report.errors++
            return
        }
        report.searched++
        val tried = row.tried + listOfNotNull(file.sceneName?.let(::normalizeReleaseTitle))
        val pick = pickUpgradeRelease(releases, file.resolution, tried)
        val attempts = row.searchAttempts + 1
        if (pick == null) {
            report.noRelease++
            saveState(
                row.copy(
                    searchAttempts = attempts,
                    nextSearchAt = format(now().plus(upgradeBackoff(attempts))),
                    lastDetail = "no subtitled release among ${releases.size} result(s)",
                ),
            )
            return
        }
        if (dryRun()) {
            saveState(
                row.copy(
                    searchAttempts = attempts,
                    nextSearchAt = format(now().plus(upgradeBackoff(attempts))),
                    lastDetail = "dry run: would grab ${pick.title}",
                ),
            )
            return
        }
        grab(pick)
        report.grabbed++
        audit("sub_upgrade_grab", row.episodeId, "${row.tier.name} -> grabbing ${pick.title}")
        logger.info("sub-upgrade: episode {} ({}) grabbing {}", row.episodeId, row.tier, pick.title)
        saveState(
            row.copy(
                status = UpgradeStatus.PENDING,
                searchAttempts = attempts,
                pendingTitle = pick.title,
                pendingDownloadId = null,
                pendingSince = format(now()),
                pendingFromTier = row.tier,
                pendingFromFileId = row.episodeFileId,
                tried = row.tried + normalizeReleaseTitle(pick.title),
                lastDetail = "grabbed ${pick.title}",
            ),
        )
    }

    private suspend fun resolvePending(row: SubQualityState, report: UpgradeReport) {
        val title = row.pendingTitle ?: return giveUp(row, "pending without a title")
        val file = currentFile(row.episodeId)
        if (file != null && file.episodeFileId != row.pendingFromFileId) {
            // Imported (by us or by Sonarr itself). Judge the result.
            val tier = probeTier(file) ?: SubtitleTier.NONE
            val from = row.pendingFromTier ?: row.tier
            val target = targetTier()
            val improved = tier > from
            if (improved) report.improved++ else report.notImproved++
            val attempts = if (improved) 0 else row.searchAttempts
            val detail = if (improved) "upgraded ${from.name} -> ${tier.name} via $title"
            else "no improvement from $title (${tier.name})"
            audit(if (improved) "sub_upgrade_improved" else "sub_upgrade_no_improvement", row.episodeId, detail)
            saveState(
                row.copy(
                    episodeFileId = file.episodeFileId,
                    tier = tier,
                    checkedAt = format(now()),
                    status = if (tier >= target) UpgradeStatus.AT_TARGET else UpgradeStatus.WAITING,
                    searchAttempts = attempts,
                    nextSearchAt = if (improved) null else format(now().plus(upgradeBackoff(attempts))),
                    pendingTitle = null, pendingDownloadId = null, pendingSince = null,
                    pendingFromTier = null, pendingFromFileId = null,
                    lastDetail = detail,
                ),
            )
            return
        }

        val since = row.pendingSince?.let { runCatching { OffsetDateTime.parse(it) }.getOrNull() }
        val age = since?.let { Duration.between(it, now()) } ?: Duration.ZERO
        val q = findPending(row.episodeId, title, row.pendingDownloadId)
        if (q == null) {
            // Sonarr needs a moment to list a fresh grab; after that, a
            // missing queue entry means the download failed or was removed.
            if (age >= Duration.ofMinutes(30)) giveUp(row, "download of $title disappeared from the queue")
            return
        }
        val withId = if (q.downloadId != null && q.downloadId != row.pendingDownloadId) {
            row.copy(pendingDownloadId = q.downloadId).also(saveState)
        } else row

        val blockedAsSameQuality = q.state.equals("importBlocked", true) || q.state.equals("importPending", true)
        if (blockedAsSameQuality && q.messages.any(::isQualityOnlyRejection) && q.downloadId != null) {
            if (dryRun()) return
            val ok = importOverExisting(q.downloadId)
            if (ok) {
                report.forcedImports++
                audit("sub_upgrade_import", row.episodeId, "importing $title over the existing file")
                saveState(withId.copy(lastDetail = "importing $title over the existing file"))
            }
            return
        }
        if (age >= Duration.ofHours(48)) giveUp(withId, "$title not imported after 48 h (${q.state})")
    }

    private fun giveUp(row: SubQualityState, why: String) {
        val attempts = row.searchAttempts
        logger.info("sub-upgrade: episode {}: {}", row.episodeId, why)
        audit("sub_upgrade_abandoned", row.episodeId, why)
        saveState(
            row.copy(
                status = UpgradeStatus.WAITING,
                nextSearchAt = format(now().plus(upgradeBackoff(attempts))),
                pendingTitle = null, pendingDownloadId = null, pendingSince = null,
                pendingFromTier = null, pendingFromFileId = null,
                lastDetail = why,
            ),
        )
    }

    private suspend fun guarded(report: UpgradeReport, episodeId: Long, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            report.errors++
            logger.warn("sub-upgrade: episode {} failed: {}", episodeId, e.message)
        }
    }
}

/**
 * What sits next to [video], for [subtitleTier]. [ladderRung] is the sub
 * ladder's last rung for the episode: R3_WHISPER means the `.en.srt` is
 * machine-generated.
 */
fun readSidecarEvidence(video: Path, ladderRung: String?): SidecarEvidence {
    val dir = video.parent ?: return SidecarEvidence(false)
    val name = video.fileName.toString()
    val base = name.substringBeforeLast('.', name)
    fun plausible(suffix: String): Boolean {
        val p = dir.resolve("$base$suffix")
        return Files.exists(p) && isPlausibleSubtitle(runCatching { Files.readString(p) }.getOrDefault(""))
    }
    return SidecarEvidence(
        plausibleEnglishSidecar = plausible(".en.srt") || plausible(".en.hi.srt"),
        sidecarFromWhisper = ladderRung == Rung.R3_WHISPER.name,
        sidecarTranslated = ladderRung == Rung.R2T_TRANSLATE.name,
        forcedSidecar = Files.exists(dir.resolve("$base.en.forced.srt")),
    )
}
