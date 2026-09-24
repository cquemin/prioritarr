package org.yoshiz.app.prioritarr.backend.orchestration

import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

class SonarrStuckFilterTest {
    private val now = Instant.parse("2026-06-14T10:00:00Z")

    private fun cmds() = buildJsonArray {
        addJsonObject { put("id", 1); put("name", "SeriesSearch"); put("status", "started"); put("started", "2026-06-14T09:00:00Z") } // 60m old
        addJsonObject { put("id", 2); put("name", "RssSync"); put("status", "started"); put("started", "2026-06-14T09:55:00Z") }     // 5m old
        addJsonObject { put("id", 3); put("name", "Backup"); put("status", "queued") }                                                 // no started
        addJsonObject { put("id", 4); put("name", "RefreshSeries"); put("status", "completed"); put("started", "2026-06-14T08:00:00Z") } // not started
    }

    @Test fun parses_started_timestamps() {
        val parsed = parseCommands(cmds())
        assertEquals(4, parsed.size)
        assertEquals(Instant.parse("2026-06-14T09:00:00Z"), parsed[0].started)
        assertEquals(null, parsed[2].started)
    }

    @Test fun parses_message_and_queued() {
        val parsed = parseCommands(buildJsonArray {
            addJsonObject {
                put("id", 9); put("name", "RssSync"); put("status", "queued")
                put("queued", "2026-06-14T03:04:00Z"); put("message", "Starting RSS Sync")
            }
        }).single()
        assertEquals(Instant.parse("2026-06-14T03:04:00Z"), parsed.queued)
        assertEquals("Starting RSS Sync", parsed.message)
    }

    private fun running(id: Long, message: String) =
        SonarrCommand(id, "SeriesSearch", "started", now.minusSeconds(13 * 3600), message)

    /** 2026-09-23: a 13 h Doraemon SeriesSearch was restarted as "stuck" while it advanced every minute. */
    @Test fun a_long_search_whose_message_advances_is_never_stuck() {
        val tracker = CommandProgressTracker()
        var t = now
        repeat(20) { i ->
            val cmds = listOf(running(1, "Searching indexers for Doraemon S01E${i + 1}"))
            val stuck = stuckCommands(cmds, t, stallMinutes = 30, lastProgress = tracker.observe(cmds, t))
            assertEquals(emptyList(), stuck.map { it.id }, "tick $i")
            t = t.plusSeconds(5 * 60)
        }
    }

    @Test fun a_frozen_message_is_stuck_once_the_stall_elapses_from_first_sighting() {
        val tracker = CommandProgressTracker()
        val cmds = listOf(running(1, "Searching indexers for Doraemon S01E12"))
        // Started 13 h ago, but we only start the clock when we first see it.
        assertEquals(emptyList(), stuckCommands(cmds, now, 30, tracker.observe(cmds, now)).map { it.id })
        val later = now.plusSeconds(25 * 60)
        assertEquals(emptyList(), stuckCommands(cmds, later, 30, tracker.observe(cmds, later)).map { it.id })
        val muchLater = now.plusSeconds(31 * 60)
        assertEquals(listOf(1L), stuckCommands(cmds, muchLater, 30, tracker.observe(cmds, muchLater)).map { it.id })
    }

    @Test fun only_running_commands_can_be_stuck() {
        val tracker = CommandProgressTracker()
        val parsed = parseCommands(cmds())
        tracker.observe(parsed, now)
        val later = now.plusSeconds(3600)
        val stuck = stuckCommands(parsed, later, stallMinutes = 30, lastProgress = tracker.observe(parsed, later))
        assertEquals(listOf(1L, 2L), stuck.map { it.id }) // both started with no message change; queued/completed never
    }
}
