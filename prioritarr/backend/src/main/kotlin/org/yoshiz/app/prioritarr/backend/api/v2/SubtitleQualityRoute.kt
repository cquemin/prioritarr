package org.yoshiz.app.prioritarr.backend.api.v2

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.yoshiz.app.prioritarr.backend.app.AppState
import org.yoshiz.app.prioritarr.backend.reconcile.targetTierOf

@Serializable
data class SubtitleTierCount(val tier: String, val status: String, val count: Int)

@Serializable
data class SubtitleQualitySummary(
    val enabled: Boolean,
    val targetTier: String,
    /** Worst to best, so the UI can order chips without knowing the enum. */
    val tiers: List<String>,
    val counts: List<SubtitleTierCount>,
)

@Serializable
data class EpisodeSubtitleQuality(
    val episodeId: Long,
    val seasonNumber: Int?,
    val episodeNumber: Int?,
    val title: String?,
    val tier: String,
    val status: String,
    val checkedAt: String,
    val searchAttempts: Int,
    val nextSearchAt: String?,
    val pendingTitle: String?,
    val lastDetail: String?,
)

/**
 * GET /subtitles/quality — library-wide tier counts for the job card.
 * GET /subtitles/quality/series/{id} — per-episode tier and upgrade
 * progress for the series drawer.
 */
fun Route.subtitleQualityRoutes(state: AppState, live: () -> org.yoshiz.app.prioritarr.backend.config.Settings) {
    get("/subtitles/quality") {
        val s = live()
        call.respond(
            SubtitleQualitySummary(
                enabled = s.subUpgradeEnabled,
                targetTier = targetTierOf(s).name,
                tiers = org.yoshiz.app.prioritarr.backend.reconcile.SubtitleTier.entries.map { it.name },
                counts = state.db.subtitleQualityCounts().map { SubtitleTierCount(it.tier, it.status, it.n.toInt()) },
            ),
        )
    }
    get("/subtitles/quality/series/{id}") {
        val id = call.parameters["id"]?.toLongOrNull()
            ?: return@get call.respond(HttpStatusCode.BadRequest, mapOf("error" to "bad series id"))
        val rows = state.db.subtitleQualityForSeries(id)
        // One Sonarr call to label the rows; degrade to bare ids if it fails.
        val episodes: Map<Long, JsonObject> = if (rows.isEmpty()) emptyMap() else runCatching {
            state.sonarr.getEpisodes(id).mapNotNull { it as? JsonObject }
                .mapNotNull { e -> e["id"]?.jsonPrimitive?.longOrNull?.let { it to e } }.toMap()
        }.getOrDefault(emptyMap())
        call.respond(
            rows.map { r ->
                val e = episodes[r.episode_id]
                EpisodeSubtitleQuality(
                    episodeId = r.episode_id,
                    seasonNumber = e?.get("seasonNumber")?.jsonPrimitive?.intOrNull,
                    episodeNumber = e?.get("episodeNumber")?.jsonPrimitive?.intOrNull,
                    title = e?.get("title")?.jsonPrimitive?.contentOrNull,
                    tier = r.tier,
                    status = r.status,
                    checkedAt = r.checked_at,
                    searchAttempts = r.search_attempts.toInt(),
                    nextSearchAt = r.next_search_at,
                    pendingTitle = r.pending_title,
                    lastDetail = r.last_detail,
                )
            }.sortedWith(compareBy({ it.seasonNumber ?: 0 }, { it.episodeNumber ?: 0 })),
        )
    }
}
