package org.yoshiz.app.prioritarr.backend.priority

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * True when every monitored episode of the earliest monitored
 * non-special season has a file on disk.
 *
 * This is the new-arrival boost's *release* condition: once season 1
 * (or whatever the lowest monitored season is) is fully downloaded,
 * the series stops being a new arrival and re-derives through the
 * normal cascade.
 *
 * Season 0 is excluded — specials are frequently incomplete forever
 * and must not pin a series in the top band. Unmonitored seasons and
 * unmonitored episodes are excluded for the same reason
 * `buildSnapshot` excludes them: the user opted out of them.
 *
 * Returns false when there is no monitored non-special season at all,
 * so "nothing to be complete about" never reads as released.
 */
fun earliestMonitoredSeasonComplete(
    episodes: JsonArray,
    monitoredSeasons: Set<Int>,
): Boolean {
    val eligibleSeasons = monitoredSeasons.filter { it > 0 }
    val earliest = eligibleSeasons.minOrNull() ?: return false

    val seasonEpisodes = episodes
        .map { it.jsonObject }
        .filter { (it["seasonNumber"]?.jsonPrimitive?.intOrNull ?: -1) == earliest }
        .filter { it["monitored"]?.jsonPrimitive?.booleanOrNull == true }

    if (seasonEpisodes.isEmpty()) return false
    return seasonEpisodes.all { it["hasFile"]?.jsonPrimitive?.booleanOrNull == true }
}

/**
 * Map Sonarr tag ids on a series to their labels. Ids with no entry in
 * [tagMap] are dropped — a tag that vanished between the series fetch
 * and the tag fetch simply doesn't match any rule.
 *
 * Labels are lowercased here so every downstream comparison (force/
 * suppress tag matching in [isNewArrival]) is case-insensitive by
 * construction — matching [SonarrClient.getOrCreateTag]'s existing
 * `equals(label, ignoreCase = true)` behaviour. Sonarr's own tag case
 * is unreliable (autocreated tags, hand-typed ones, etc.), so an
 * operator who types the configured tag with different casing must
 * still match.
 */
fun resolveTagLabels(
    seriesTagIds: List<Long>,
    tagMap: Map<Long, String>,
): Set<String> = seriesTagIds.mapNotNull { tagMap[it] }.map { it.lowercase() }.toSet()
