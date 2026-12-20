package org.yoshiz.app.prioritarr.backend.reconcile

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.slf4j.LoggerFactory
import org.yoshiz.app.prioritarr.backend.clients.SonarrClient
import org.yoshiz.app.prioritarr.backend.config.Settings
import org.yoshiz.app.prioritarr.backend.database.Database
import org.yoshiz.app.prioritarr.backend.database.Subtitle_quality
import java.nio.file.Files
import java.nio.file.Paths
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger

private val wiringLog = LoggerFactory.getLogger("org.yoshiz.app.prioritarr.backend.reconcile.SubtitleUpgradeWiring")

/** The configured target, falling back to EMBEDDED_ASS on a typo rather than failing the job. */
fun targetTierOf(s: Settings): SubtitleTier = SubtitleTier.parse(s.subUpgradeTargetTier) ?: SubtitleTier.EMBEDDED_ASS

/** Is this Sonarr series in scope? Original language Japanese, whatever its series type. */
fun isJapaneseSeries(series: JsonObject): Boolean =
    (series["originalLanguage"] as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull
        ?.equals("Japanese", ignoreCase = true) == true

/** Build a candidate from a Sonarr episode row joined with its `episodeFile`; null when there is no file. */
fun upgradeCandidateOf(seriesId: Long, episode: JsonObject, priority: Int): UpgradeCandidate? {
    if (episode["hasFile"]?.jsonPrimitive?.contentOrNull != "true") return null
    val epId = episode["id"]?.jsonPrimitive?.longOrNull ?: return null
    val file = episode["episodeFile"] as? JsonObject ?: return null
    val fileId = file["id"]?.jsonPrimitive?.longOrNull ?: return null
    val path = file["path"]?.jsonPrimitive?.contentOrNull ?: return null
    val resolution = ((file["quality"] as? JsonObject)?.get("quality") as? JsonObject)
        ?.get("resolution")?.jsonPrimitive?.intOrNull ?: 0
    return UpgradeCandidate(
        seriesId = seriesId,
        episodeId = epId,
        episodeFileId = fileId,
        videoPath = Paths.get(path),
        resolution = resolution,
        sceneName = file["sceneName"]?.jsonPrimitive?.contentOrNull,
        priority = priority,
    )
}

/** One Sonarr `/release` entry as a [ReleaseOption]; null when it cannot be grabbed at all. */
fun releaseOptionOf(o: JsonObject): ReleaseOption? {
    val guid = o["guid"]?.jsonPrimitive?.contentOrNull ?: return null
    val indexerId = o["indexerId"]?.jsonPrimitive?.longOrNull ?: return null
    if (o["downloadAllowed"]?.jsonPrimitive?.contentOrNull == "false") return null
    val quality = (o["quality"] as? JsonObject)?.get("quality") as? JsonObject
    return ReleaseOption(
        guid = guid,
        indexerId = indexerId,
        title = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        resolution = quality?.get("resolution")?.jsonPrimitive?.intOrNull ?: 0,
        qualityWeight = o["qualityWeight"]?.jsonPrimitive?.intOrNull ?: 0,
        customFormatScore = o["customFormatScore"]?.jsonPrimitive?.intOrNull ?: 0,
        seeders = if (o["protocol"]?.jsonPrimitive?.contentOrNull == "torrent") o["seeders"]?.jsonPrimitive?.intOrNull ?: 0 else null,
        languages = (o["languages"] as? JsonArray).orNone()
            .mapNotNull { (it as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull },
        rejections = (o["rejections"] as? JsonArray).orNone().mapNotNull {
            (it as? JsonPrimitive)?.contentOrNull ?: (it as? JsonObject)?.get("reason")?.jsonPrimitive?.contentOrNull
        },
    )
}

/** The queue record for a pending grab: by downloadId once known, else by episode + release title. */
fun pendingDownloadOf(queue: JsonArray, episodeId: Long, title: String, downloadId: String?): PendingDownload? {
    val wanted = normalizeReleaseTitle(title)
    val rec = queue.mapNotNull { it as? JsonObject }.firstOrNull { r ->
        val id = r["downloadId"]?.jsonPrimitive?.contentOrNull
        if (downloadId != null) id.equals(downloadId, ignoreCase = true)
        else r["episodeId"]?.jsonPrimitive?.longOrNull == episodeId &&
            normalizeReleaseTitle(r["title"]?.jsonPrimitive?.contentOrNull.orEmpty()) == wanted
    } ?: return null
    val messages = (rec["statusMessages"] as? JsonArray).orNone().flatMap { m ->
        val o = m as? JsonObject ?: return@flatMap emptyList()
        listOfNotNull(o["title"]?.jsonPrimitive?.contentOrNull) +
            (o["messages"] as? JsonArray).orNone().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    }
    return PendingDownload(
        downloadId = rec["downloadId"]?.jsonPrimitive?.contentOrNull,
        title = rec["title"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        state = rec["trackedDownloadState"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        messages = messages,
    )
}

fun Subtitle_quality.toState(): SubQualityState = SubQualityState(
    episodeId = episode_id,
    seriesId = series_id,
    episodeFileId = episode_file_id,
    tier = SubtitleTier.parse(tier) ?: SubtitleTier.NONE,
    checkedAt = checked_at,
    status = UpgradeStatus.entries.firstOrNull { it.name == status } ?: UpgradeStatus.WAITING,
    searchAttempts = search_attempts.toInt(),
    nextSearchAt = next_search_at,
    pendingTitle = pending_title,
    pendingDownloadId = pending_download_id,
    pendingSince = pending_since,
    pendingFromTier = SubtitleTier.parse(pending_from_tier),
    pendingFromFileId = pending_from_file_id,
    tried = tried_titles.split('\n').filter { it.isNotBlank() }.toSet(),
    lastDetail = last_detail,
    priority = priority.toInt(),
)

fun SubQualityState.toRow(): Subtitle_quality = Subtitle_quality(
    episode_id = episodeId,
    series_id = seriesId,
    episode_file_id = episodeFileId,
    tier = tier.name,
    checked_at = checkedAt,
    status = status.name,
    search_attempts = searchAttempts.toLong(),
    next_search_at = nextSearchAt,
    pending_title = pendingTitle,
    pending_download_id = pendingDownloadId,
    pending_since = pendingSince,
    pending_from_tier = pendingFromTier?.name,
    pending_from_file_id = pendingFromFileId,
    tried_titles = tried.joinToString("\n"),
    last_detail = lastDetail,
    priority = priority.toLong(),
    updated_at = checkedAt,
)

/**
 * Assemble the production [SubtitleUpgrader].
 *
 * [search] is a [SonarrClient] on a long-timeout HTTP client: an
 * interactive search waits on every indexer.
 */
fun buildSubtitleUpgrader(
    sonarr: SonarrClient,
    search: SonarrClient,
    db: Database,
    settings: () -> Settings,
    seriesCursor: AtomicInteger,
): SubtitleUpgrader = SubtitleUpgrader(
    candidates = { japaneseCandidates(sonarr, db, settings(), seriesCursor) },
    probeTier = { c ->
        if (!Files.exists(c.videoPath)) null else try {
            subtitleTier(
                FfmpegSubtitleIo.probe(c.videoPath),
                readSidecarEvidence(c.videoPath, db.getLadderState(c.episodeId)?.last_rung),
            )
        } catch (e: Exception) {
            wiringLog.warn("sub-upgrade: probe failed for {}: {}", c.videoPath, e.message)
            null
        }
    },
    currentFile = { id ->
        sonarr.getEpisodeById(id, includeEpisodeFile = true)?.let { ep ->
            val seriesId = ep["seriesId"]?.jsonPrimitive?.longOrNull ?: return@let null
            upgradeCandidateOf(seriesId, ep, db.getPriorityCache(seriesId)?.priority?.toInt() ?: 5)
        }
    },
    searchReleases = { id -> search.searchReleases(id).mapNotNull { (it as? JsonObject)?.let(::releaseOptionOf) } },
    grab = { r -> search.grabRelease(r.guid, r.indexerId) },
    findPending = { id, title, downloadId -> pendingDownloadOf(sonarr.getQueue(), id, title, downloadId) },
    importOverExisting = { downloadId ->
        val items = sonarr.manualImportProbeForDownload(downloadId).mapNotNull { it as? JsonObject }
            .filter { item ->
                (item["episodes"] as? JsonArray).orNone().isNotEmpty() &&
                    (item["rejections"] as? JsonArray).orNone().all { r ->
                        val text = (r as? JsonPrimitive)?.contentOrNull
                            ?: (r as? JsonObject)?.get("reason")?.jsonPrimitive?.contentOrNull.orEmpty()
                        isQualityOnlyRejection(text)
                    }
            }
        if (items.isEmpty()) false else {
            sonarr.triggerManualImportForDownload(downloadId, items)
            true
        }
    },
    loadState = { db.getSubtitleQuality(it)?.toState() },
    saveState = { db.upsertSubtitleQuality(it.toRow()) },
    pendingStates = { db.subtitleQualityByStatus(UpgradeStatus.PENDING.name).map { it.toState() } },
    searchableStates = {
        val target = targetTierOf(settings())
        db.subtitleQualityInTiers(SubtitleTier.entries.filter { it < target }.map { it.name }).map { it.toState() }
    },
    targetTier = { targetTierOf(settings()) },
    maxSearchesPerSweep = { settings().intervals.subUpgradeMaxSearchesPerSweep },
    maxProbesPerSweep = { settings().intervals.subUpgradeMaxProbesPerSweep },
    dryRun = { settings().dryRun },
    now = { OffsetDateTime.now(ZoneOffset.UTC) },
    format = { it.withOffsetSameInstant(ZoneOffset.UTC).format(Database.ISO_OFFSET) },
    audit = { action, episodeId, detail ->
        db.appendAudit(
            action = action,
            seriesId = db.getSubtitleQuality(episodeId)?.series_id,
            details = buildJsonObject {
                put("episodeId", JsonPrimitive(episodeId))
                put("detail", JsonPrimitive(detail))
            },
        )
    },
)

/**
 * In-scope episode files from a rotating window of Japanese-language
 * series, P1 first. Bounded by series count for the same reason as the
 * sub ladder: one `getEpisodes(includeEpisodeFile)` per series per sweep.
 */
private suspend fun japaneseCandidates(
    sonarr: SonarrClient,
    db: Database,
    s: Settings,
    cursor: AtomicInteger,
): List<UpgradeCandidate> {
    val series = sonarr.getAllSeries().mapNotNull { it as? JsonObject }
        .filter(::isJapaneseSeries)
        .mapNotNull { o -> o["id"]?.jsonPrimitive?.longOrNull?.let { id -> id to (db.getPriorityCache(id)?.priority?.toInt() ?: 5) } }
        .sortedBy { it.second }
    if (series.isEmpty()) return emptyList()
    val n = s.intervals.subUpgradeMaxSeriesPerSweep.coerceIn(0, series.size)
    val start = cursor.getAndAccumulate(n) { cur, add -> (cur + add) % series.size } % series.size
    return (0 until n).map { series[(start + it) % series.size] }.flatMap { (id, priority) ->
        sonarr.getEpisodes(id, includeEpisodeFile = true).mapNotNull { (it as? JsonObject)?.let { e -> upgradeCandidateOf(id, e, priority) } }
    }
}

private fun JsonArray?.orNone(): JsonArray = this ?: JsonArray(emptyList())
