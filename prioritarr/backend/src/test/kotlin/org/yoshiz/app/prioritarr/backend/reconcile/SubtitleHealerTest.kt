package org.yoshiz.app.prioritarr.backend.reconcile

import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SubtitleHealerTest {
    private val dir: Path = Files.createTempDirectory("sub-heal")
    private val nuls = ByteArray(5000)
    private val fr = SubStream(0, "ass", "fre")
    private val searched = mutableListOf<Triple<Long, Long, String>>()
    private val changes = mutableListOf<HealAction>()

    private fun put(name: String, bytes: ByteArray = nuls): Path = dir.resolve(name).also {
        Files.write(it, bytes)
        Files.setLastModifiedTime(it, FileTime.from(Instant.now().minusSeconds(86_400)))
    }

    private fun names(): Set<String> = Files.list(dir).use { s -> s.map { it.fileName.toString() }.toList().toSet() }

    private fun healer(
        streams: List<SubStream> = emptyList(),
        extracted: String = srt(50),
        reportOnly: Boolean = false,
        bazarrAccepts: Boolean = true,
        episode: Pair<Long, Long>? = 5L to 77L,
        maxRepairs: Int = 25,
        maxSearches: Int = 10,
        probe: suspend (Path) -> List<SubStream> = { streams },
    ): SubtitleHealer {
        val extractor = SubtitleExtractor(
            paths = { emptyList() }, langs = { emptyList() }, maxPerRun = { 1 }, probe = probe,
            extract = { _, _, target -> Files.writeString(target, extracted); true },
        )
        return SubtitleHealer(
            paths = { listOf(dir.toString(), "/does/not/exist") }, langs = { listOf("en", "fr") },
            maxRepairs = { maxRepairs }, maxSearches = { maxSearches }, reportOnly = { reportOnly },
            probe = probe,
            rebuild = { v, l -> extractor.replaceWithEmbedded(v, l, backupSuffix = ".broken", moveHiAside = false) },
            resolveEpisode = { episode },
            searchBazarr = { s, e, l -> searched += Triple(s, e, l); bazarrAccepts },
            onChange = { changes += it.action },
        )
    }

    private suspend fun SubtitleHealer.actions() = sweep().findings.map { it.action }

    @Test fun damaged_file_is_rebuilt_from_the_video_and_the_original_kept() = runTest {
        put("A.mkv"); val sub = put("A.fr.srt"); put("A.fr.hi.srt", "hi".toByteArray())
        assertEquals(listOf(HealAction.REBUILT), healer(listOf(fr)).actions())
        assertEquals(SubtitleHealth.OK, inspectSubtitle(Files.readAllBytes(sub)))
        assertContentEquals(nuls, Files.readAllBytes(dir.resolve("A.fr.srt.broken")))
        assertTrue("A.fr.hi.srt" in names(), "a hearing-impaired sidecar is not ours to move")
        assertEquals(emptyList(), searched)
        assertEquals(listOf(HealAction.REBUILT), changes)
    }

    @Test fun without_a_track_the_file_is_set_aside_and_bazarr_asked_for_that_language() = runTest {
        put("A.mkv"); put("A.fr.srt")
        assertEquals(listOf(HealAction.SEARCH_REQUESTED), healer().actions())
        assertEquals(setOf("A.mkv", "A.fr.srt.broken"), names())
        assertEquals(listOf(Triple(5L, 77L, "fr")), searched)
    }

    @Test fun a_forced_track_or_another_language_does_not_count_as_a_source() = runTest {
        put("A.mkv"); put("A.fr.srt")
        val streams = listOf(fr.copy(forced = true), SubStream(1, "ass", "eng"), SubStream(2, "hdmv_pgs_subtitle", "fre"))
        assertEquals(listOf(HealAction.SEARCH_REQUESTED), healer(streams).actions())
    }

    @Test fun a_track_that_extracts_to_signs_falls_back_to_bazarr() = runTest {
        put("A.mkv"); put("A.fr.srt")
        assertEquals(listOf(HealAction.SEARCH_REQUESTED), healer(listOf(fr), extracted = srt(2)).actions())
    }

    @Test fun the_original_returns_when_bazarr_refuses() = runTest {
        put("A.mkv"); val sub = put("A.fr.srt")
        assertEquals(listOf(HealAction.FAILED), healer(bazarrAccepts = false).actions())
        assertContentEquals(nuls, Files.readAllBytes(sub))
        assertEquals(setOf("A.mkv", "A.fr.srt"), names())
    }

    @Test fun a_file_sonarr_does_not_know_is_only_set_aside() = runTest {
        put("Film.mkv"); put("Film.en.srt")
        assertEquals(listOf(HealAction.SET_ASIDE), healer(episode = null).actions())
        assertEquals(emptyList(), searched)
    }

    @Test fun report_only_changes_nothing() = runTest {
        put("A.mkv"); put("A.fr.srt"); put("A.en.srt")
        val before = names()
        assertEquals(setOf(HealAction.WOULD_REBUILD, HealAction.WOULD_SEARCH), healer(listOf(fr), reportOnly = true).actions().toSet())
        assertEquals(before, names())
        assertEquals(emptyList(), searched)
        assertEquals(emptyList(), changes)
    }

    @Test fun short_files_are_replaced_only_when_the_video_has_better() = runTest {
        put("A.mkv"); put("A.fr.srt", srt(1).toByteArray())
        val kept = healer().sweep()
        assertEquals(1, kept.shortKept); assertEquals(emptyList(), kept.findings)
        // The track is just as short: keep what is there, leave no backup.
        assertEquals(1, healer(listOf(fr), extracted = srt(2)).sweep().shortKept)
        assertEquals(setOf("A.mkv", "A.fr.srt"), names())
        assertEquals(listOf(HealAction.REBUILT), healer(listOf(fr)).actions())
    }

    @Test fun leftovers_unreadable_videos_and_wrong_types_are_only_reported() = runTest {
        put("Orphan.fr.srt"); put("Bad.mkv"); put("Bad.fr.srt")
        put("Ass.fr.srt", "[Script Info]\nDialogue: 0,x".toByteArray())
        val before = names()
        val r = healer(probe = { throw FfmpegProbeException("broken", corrupt = true) }).sweep()
        assertEquals(
            mapOf("Ass" to HealAction.WRONG_TYPE, "Bad" to HealAction.VIDEO_UNREADABLE, "Orphan" to HealAction.NO_VIDEO),
            r.findings.associate { Path.of(it.path).fileName.toString().substringBefore('.') to it.action },
        )
        assertEquals(before, names())
    }

    @Test fun caps_defer_the_rest_to_the_next_run() = runTest {
        for (n in listOf("A", "B", "C")) { put("$n.mkv"); put("$n.fr.srt") }
        assertEquals(listOf(HealAction.REBUILT, HealAction.DEFERRED, HealAction.DEFERRED), healer(listOf(fr), maxRepairs = 1).actions())
        assertEquals(listOf(HealAction.SEARCH_REQUESTED, HealAction.DEFERRED), healer(maxSearches = 1).actions())
    }

    @Test fun recently_written_sound_and_other_language_files_are_ignored() = runTest {
        put("A.mkv"); Files.write(dir.resolve("A.fr.srt"), nuls)
        put("B.mkv"); put("B.fr.srt", srt(50).toByteArray()); put("B.ro.srt")
        val r = healer().sweep()
        assertEquals(1, r.scanned); assertEquals(emptyList(), r.findings)
    }

    @Test fun an_existing_broken_copy_is_never_overwritten() = runTest {
        put("A.mkv"); put("A.fr.srt"); put("A.fr.srt.broken", "older".toByteArray())
        healer(listOf(fr)).sweep()
        assertEquals("older", Files.readString(dir.resolve("A.fr.srt.broken")))
        assertTrue("A.fr.srt.broken1" in names())
    }

    @Test fun the_extractor_refuses_to_save_a_blanked_result() = runTest {
        put("A.mkv")
        val x = SubtitleExtractor(
            paths = { listOf(dir.toString()) }, langs = { listOf("fr") }, maxPerRun = { 5 }, probe = { listOf(fr) },
            extract = { _, _, t -> Files.writeString(t, srt(30) + "\u0000".repeat(500)); true },
        )
        assertEquals(0, x.sweep().extracted)
        assertFalse("A.fr.srt" in names())
    }
}
