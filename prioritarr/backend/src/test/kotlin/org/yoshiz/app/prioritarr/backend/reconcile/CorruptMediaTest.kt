package org.yoshiz.app.prioritarr.backend.reconcile

import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.writeBytes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CorruptMediaTest {
    private val dir: Path = Files.createTempDirectory("corrupt-media")
    private val t0 = Instant.parse("2026-09-13T17:00:00Z")

    @AfterTest fun cleanup() { dir.toFile().deleteRecursively() }

    private val mkvMagic = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 1, 0, 0, 0, 0, 0, 0, 0)
    private val garbage = "Tue Nov 30 18:08:12 2021".toByteArray()

    private fun file(name: String, bytes: ByteArray): Path = dir.resolve(name).also { it.writeBytes(bytes) }

    @Test fun ffprobe_corruption_markers_are_recognised() {
        assertTrue(isCorruptProbeOutput("[matroska,webm @ 0x7f] EBML header parsing failed\n/x.mkv: Invalid data found when processing input"))
        assertTrue(isCorruptProbeOutput("[mov,mp4 @ 0x1] moov atom not found"))
        assertFalse(isCorruptProbeOutput("/x.mkv: Input/output error"))
    }

    @Test fun container_header_check() {
        assertEquals(true, hasValidContainerHeader(mkvMagic, "mkv"))
        assertEquals(false, hasValidContainerHeader(garbage, "mkv"))
        assertEquals(true, hasValidContainerHeader(byteArrayOf(0, 0, 0, 0x20) + "ftypisom".toByteArray(), "mp4"))
        assertEquals(false, hasValidContainerHeader(garbage, "MP4"))
        assertNull(hasValidContainerHeader(garbage, "avi"))
        assertNull(hasValidContainerHeader(byteArrayOf(0x1A), "mkv"))
    }

    private class Calls {
        val deleted = mutableListOf<Long>()
        val searched = mutableListOf<List<Long>>()
        val audits = mutableListOf<String>()
    }

    private fun remediator(
        calls: Calls,
        replace: Boolean = true,
        ref: EpisodeFileRef? = EpisodeFileRef(900, 42, listOf(7, 8), anyMonitored = true),
        dryRun: Boolean = false,
        maxPerHour: Int = 5,
    ) = CorruptMediaRemediator(
        readHead = { p -> Files.newInputStream(p).use { it.readNBytes(16) } },
        findEpisodeFile = { ref },
        deleteEpisodeFile = { calls.deleted += it },
        searchEpisodes = { calls.searched += it },
        audit = { action, _, _, _ -> calls.audits += action },
        replaceEnabled = { replace },
        dryRun = { dryRun },
        now = { t0 },
        maxReplacementsPerHour = maxPerHour,
    )

    @Test fun known_corrupt_until_the_file_changes() = runTest {
        val f = file("a.mkv", garbage)
        val r = remediator(Calls(), replace = false)
        assertFalse(r.isKnownCorrupt(f))
        r.onCorrupt(f)
        assertTrue(r.isKnownCorrupt(f))
        f.writeBytes(mkvMagic + ByteArray(100)) // replaced by a new download
        assertFalse(r.isKnownCorrupt(f))
    }

    @Test fun detection_only_is_audited_once() = runTest {
        val calls = Calls()
        val f = file("a.mkv", garbage)
        val r = remediator(calls, replace = false)
        r.onCorrupt(f); r.onCorrupt(f)
        assertEquals(listOf("corrupt_media_detected"), calls.audits)
        assertTrue(calls.deleted.isEmpty())
    }

    @Test fun replaces_when_header_agrees_and_episodes_are_monitored() = runTest {
        val calls = Calls()
        remediator(calls).onCorrupt(file("a.mkv", garbage))
        assertEquals(listOf(900L), calls.deleted)
        assertEquals(listOf(listOf(7L, 8L)), calls.searched)
        assertEquals(listOf("corrupt_media_replaced"), calls.audits)
    }

    @Test fun valid_header_is_never_deleted_even_if_ffprobe_failed() = runTest {
        val calls = Calls()
        remediator(calls).onCorrupt(file("a.mkv", mkvMagic + ByteArray(100)))
        assertTrue(calls.deleted.isEmpty())
    }

    @Test fun unmonitored_or_unknown_files_are_report_only() = runTest {
        val calls = Calls()
        remediator(calls, ref = EpisodeFileRef(900, 42, listOf(7), anyMonitored = false)).onCorrupt(file("a.mkv", garbage))
        remediator(calls, ref = null).onCorrupt(file("b.mkv", garbage))
        assertTrue(calls.deleted.isEmpty())
        assertEquals(2, calls.audits.size)
    }

    @Test fun dry_run_deletes_nothing() = runTest {
        val calls = Calls()
        remediator(calls, dryRun = true).onCorrupt(file("a.mkv", garbage))
        assertTrue(calls.deleted.isEmpty() && calls.searched.isEmpty())
    }

    @Test fun replacements_are_rate_limited_and_the_rest_retried_later() = runTest {
        val calls = Calls()
        val r = remediator(calls, maxPerHour = 2)
        val files = (1..3).map { file("e$it.mkv", garbage) }
        files.forEach { r.onCorrupt(it) }
        assertEquals(2, calls.deleted.size)
        assertFalse(r.isKnownCorrupt(files[2])) // not handled: re-probed and retried next sweep
    }
}
