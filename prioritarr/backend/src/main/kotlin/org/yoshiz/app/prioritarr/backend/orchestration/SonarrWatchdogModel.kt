package org.yoshiz.app.prioritarr.backend.orchestration

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.time.Instant

/** A Sonarr command as reported by GET /api/v3/command. */
data class SonarrCommand(
    val id: Long,
    val name: String,
    val status: String,
    val started: Instant?,
    /** Progress text ("Searching indexers for Haikyu!! S01E18"); advances while the command works. */
    val message: String? = null,
    val queued: Instant? = null,
)

private fun instantOrNull(s: String?): Instant? =
    s?.takeIf { it.isNotBlank() }?.let { runCatching { Instant.parse(it) }.getOrNull() }

/** Parse the raw /api/v3/command array. Missing/blank/unparseable timestamps -> null. */
fun parseCommands(arr: JsonArray): List<SonarrCommand> = arr.mapNotNull { el ->
    val o = el.jsonObject
    val id = o["id"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
    val name = o["name"]?.jsonPrimitive?.contentOrNull ?: ""
    val status = o["status"]?.jsonPrimitive?.contentOrNull ?: ""
    SonarrCommand(
        id = id,
        name = name,
        status = status,
        started = instantOrNull(o["started"]?.jsonPrimitive?.contentOrNull),
        message = o["message"]?.jsonPrimitive?.contentOrNull,
        queued = instantOrNull(o["queued"]?.jsonPrimitive?.contentOrNull),
    )
}

/**
 * Remembers, per running command, when its `message` last changed.
 *
 * Runtime alone can't tell a wedge from real work: a whole-series search
 * over a long anime (Doraemon: 808 missing episodes, ~13 h) is healthy
 * the entire time, and restarting Sonarr over it just restarts the search
 * from scratch — an infinite loop that also resurrects cancelled backfill
 * and drops queued P1 searches. A wedged command's message freezes; a
 * working one's advances episode by episode.
 */
class CommandProgressTracker {
    private data class Seen(val message: String?, val since: Instant)
    private val seen = mutableMapOf<Long, Seen>()

    /** Record [commands] observed at [now]; returns, per running command id, when its message last changed. */
    @Synchronized
    fun observe(commands: List<SonarrCommand>, now: Instant): Map<Long, Instant> {
        val running = commands.filter { it.status == "started" }
        seen.keys.retainAll(running.map { it.id }.toSet())
        for (c in running) {
            val prev = seen[c.id]
            // First sighting: the clock starts now, not at c.started — we
            // have no evidence about progress before we began watching.
            if (prev == null || prev.message != c.message) seen[c.id] = Seen(c.message, now)
        }
        return seen.mapValues { it.value.since }
    }
}

/**
 * Running commands whose progress message hasn't changed for longer than
 * [stallMinutes]. [lastProgress] comes from [CommandProgressTracker.observe].
 */
fun stuckCommands(
    commands: List<SonarrCommand>,
    now: Instant,
    stallMinutes: Int,
    lastProgress: Map<Long, Instant>,
): List<SonarrCommand> =
    commands.filter { c ->
        val since = lastProgress[c.id] ?: return@filter false
        c.status == "started" && now.isAfter(since.plusSeconds(stallMinutes * 60L))
    }
