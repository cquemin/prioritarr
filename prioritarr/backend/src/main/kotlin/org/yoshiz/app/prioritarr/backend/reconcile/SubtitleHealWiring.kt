package org.yoshiz.app.prioritarr.backend.reconcile

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.yoshiz.app.prioritarr.backend.clients.SonarrClient
import java.nio.file.Path

/**
 * Video path -> Sonarr (seriesId, episodeId). Looks up one series at a time,
 * and only for files that really need a Bazarr search, so a sweep never fans
 * out over the whole library.
 */
internal suspend fun resolveSonarrEpisode(sonarr: SonarrClient, video: Path): Pair<Long, Long>? {
    val path = video.toString()
    val seriesId = sonarr.getAllSeries().firstNotNullOfOrNull { el ->
        val o = el as? JsonObject ?: return@firstNotNullOfOrNull null
        val root = o["path"]?.jsonPrimitive?.contentOrNull?.trimEnd('/')?.ifEmpty { null }
            ?: return@firstNotNullOfOrNull null
        if (path.startsWith("$root/")) o["id"]?.jsonPrimitive?.longOrNull else null
    } ?: return null
    return sonarr.getEpisodes(seriesId, includeEpisodeFile = true).firstNotNullOfOrNull { el ->
        val o = el as? JsonObject ?: return@firstNotNullOfOrNull null
        val file = (o["episodeFile"] as? JsonObject)?.get("path")?.jsonPrimitive?.contentOrNull
        if (file == path) o["id"]?.jsonPrimitive?.longOrNull?.let { seriesId to it } else null
    }
}
