package org.yoshiz.app.prioritarr.backend.reconcile

import kotlinx.coroutines.runBlocking
import java.nio.file.Paths
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SubtitleUpgraderTest {
    private var clock = OffsetDateTime.of(2026, 12, 20, 12, 0, 0, 0, ZoneOffset.UTC)

    private inner class Fixture(
        var files: MutableMap<Long, UpgradeCandidate> = mutableMapOf(1L to cand(fileId = 10)),
        var tiers: MutableMap<Long, SubtitleTier> = mutableMapOf(10L to SubtitleTier.NONE),
        var releases: List<ReleaseOption> = emptyList(),
        var queue: PendingDownload? = null,
        var dry: Boolean = false,
        var target: SubtitleTier = SubtitleTier.EMBEDDED_ASS,
    ) {
        val db = mutableMapOf<Long, SubQualityState>()
        val grabbed = mutableListOf<String>()
        val imported = mutableListOf<String>()
        var searches = 0
        val u = SubtitleUpgrader(
            candidates = { files.values.toList() },
            probeTier = { c -> tiers[c.episodeFileId] },
            currentFile = { id -> files[id] },
            searchReleases = { searches++; releases },
            grab = { grabbed += it.title },
            findPending = { _, _, _ -> queue },
            importOverExisting = { id -> imported += id; true },
            loadState = { db[it] },
            saveState = { db[it.episodeId] = it },
            pendingStates = { db.values.filter { it.status == UpgradeStatus.PENDING } },
            searchableStates = { db.values.toList() },
            targetTier = { target },
            maxSearchesPerSweep = { 5 },
            maxProbesPerSweep = { 100 },
            dryRun = { dry },
            now = { clock },
            format = { it.toString() },
        )
        fun run() = runBlocking { u.sweep() }
    }

    private fun cand(ep: Long = 1, fileId: Long, scene: String? = "[ToonsHub] Show S01E09 1080p AMZN WEB-DL (Japanese Sub)") =
        UpgradeCandidate(seriesId = 7, episodeId = ep, episodeFileId = fileId, videoPath = Paths.get("/x/ep$ep.mkv"),
            resolution = 1080, sceneName = scene)

    private val cr = ReleaseOption(guid = "g1", indexerId = 1, title = "Show S01E09 1080p CR WEB-DL (Multi-Subs)",
        resolution = 1080, seeders = 50, languages = listOf("Japanese"), rejections = listOf("Existing file meets cutoff: SDTV"))

    @Test fun below_target_searches_and_grabs() {
        val f = Fixture(releases = listOf(cr))
        f.run()
        assertEquals(listOf(cr.title), f.grabbed)
        val s = f.db[1]!!
        assertEquals(UpgradeStatus.PENDING, s.status)
        assertEquals(SubtitleTier.NONE, s.pendingFromTier)
        assertTrue(normalizeReleaseTitle(cr.title) in s.tried)
    }

    @Test fun at_target_never_searches() {
        val f = Fixture(tiers = mutableMapOf(10L to SubtitleTier.EMBEDDED_ASS), releases = listOf(cr))
        f.run()
        assertEquals(0, f.searches)
        assertEquals(UpgradeStatus.AT_TARGET, f.db[1]!!.status)
    }

    @Test fun no_release_backs_off_and_is_not_searched_again_immediately() {
        val f = Fixture()
        f.run()
        assertEquals(1, f.searches)
        assertEquals(1, f.db[1]!!.searchAttempts)
        f.run()
        assertEquals(1, f.searches)
        clock = clock.plusHours(3)
        f.run()
        assertEquals(2, f.searches)
    }

    @Test fun dry_run_never_grabs() {
        val f = Fixture(releases = listOf(cr), dry = true)
        f.run()
        assertTrue(f.grabbed.isEmpty())
        assertTrue(f.db[1]!!.lastDetail!!.startsWith("dry run"))
    }

    @Test fun blocked_as_not_an_upgrade_is_imported_over_the_old_file() {
        val f = Fixture(releases = listOf(cr))
        f.run()
        f.queue = PendingDownload("HASH1", cr.title, "importBlocked", listOf("Not an upgrade for existing episode file(s)"))
        f.run()
        assertEquals(listOf("HASH1"), f.imported)
        assertEquals("HASH1", f.db[1]!!.pendingDownloadId)
    }

    @Test fun other_import_blocks_are_left_alone() {
        val f = Fixture(releases = listOf(cr))
        f.run()
        f.queue = PendingDownload("HASH1", cr.title, "importBlocked", listOf("Unable to parse file"))
        f.run()
        assertTrue(f.imported.isEmpty())
    }

    @Test fun improvement_is_recorded_after_import() {
        val f = Fixture(releases = listOf(cr))
        f.run()
        f.files[1] = cand(fileId = 11, scene = cr.title)
        f.tiers[11] = SubtitleTier.EMBEDDED_ASS
        f.run()
        val s = f.db[1]!!
        assertEquals(SubtitleTier.EMBEDDED_ASS, s.tier)
        assertEquals(UpgradeStatus.AT_TARGET, s.status)
        assertNull(s.pendingTitle)
        assertEquals(11, s.episodeFileId)
    }

    @Test fun no_improvement_backs_off_and_never_regrabs_the_same_release() {
        val f = Fixture(releases = listOf(cr))
        f.run()
        f.files[1] = cand(fileId = 11, scene = cr.title)
        f.tiers[11] = SubtitleTier.NONE
        f.run()
        val s = f.db[1]!!
        assertEquals(UpgradeStatus.WAITING, s.status)
        assertTrue(s.lastDetail!!.startsWith("no improvement"))
        clock = clock.plusDays(30)
        f.run()
        assertEquals(1, f.grabbed.size)
    }

    @Test fun vanished_download_gives_up_after_grace() {
        val f = Fixture(releases = listOf(cr))
        f.run()
        f.queue = null
        clock = clock.plusMinutes(10)
        f.run()
        assertEquals(UpgradeStatus.PENDING, f.db[1]!!.status)
        clock = clock.plusMinutes(30)
        f.run()
        assertEquals(UpgradeStatus.WAITING, f.db[1]!!.status)
    }

    @Test fun search_failure_spends_no_attempt() {
        val f = Fixture()
        val u = SubtitleUpgrader(
            candidates = { f.files.values.toList() }, probeTier = { SubtitleTier.NONE }, currentFile = { f.files[it] },
            searchReleases = { error("indexers down") }, grab = {}, findPending = { _, _, _ -> null },
            importOverExisting = { true }, loadState = { f.db[it] }, saveState = { f.db[it.episodeId] = it },
            pendingStates = { emptyList() }, searchableStates = { f.db.values.toList() },
            targetTier = { SubtitleTier.EMBEDDED_ASS }, maxSearchesPerSweep = { 5 }, maxProbesPerSweep = { 10 },
            dryRun = { false }, now = { clock }, format = { it.toString() },
        )
        runBlocking { u.sweep() }
        assertEquals(0, f.db[1]!!.searchAttempts)
    }

    @Test fun worst_tier_searched_first_within_budget() {
        val f = Fixture(
            files = mutableMapOf(1L to cand(1, 10), 2L to cand(2, 20)),
            tiers = mutableMapOf(10L to SubtitleTier.FORCED, 20L to SubtitleTier.NONE),
        )
        val order = mutableListOf<Long>()
        val u = SubtitleUpgrader(
            candidates = { f.files.values.toList() }, probeTier = { f.tiers[it.episodeFileId] }, currentFile = { f.files[it] },
            searchReleases = { order += it; emptyList() }, grab = {}, findPending = { _, _, _ -> null },
            importOverExisting = { true }, loadState = { f.db[it] }, saveState = { f.db[it.episodeId] = it },
            pendingStates = { emptyList() }, searchableStates = { f.db.values.toList() },
            targetTier = { SubtitleTier.EMBEDDED_ASS }, maxSearchesPerSweep = { 1 }, maxProbesPerSweep = { 10 },
            dryRun = { false }, now = { clock }, format = { it.toString() },
        )
        runBlocking { u.sweep() }
        assertEquals(listOf(2L), order)
    }

    @Test fun raising_the_target_reopens_at_target_rows() {
        val f = Fixture(tiers = mutableMapOf(10L to SubtitleTier.EMBEDDED_ASS))
        f.run()
        assertEquals(0, f.searches)
        f.target = SubtitleTier.SRT
        f.run()
        assertEquals(1, f.searches)
    }

    @Test fun new_file_from_elsewhere_resets_the_backoff() {
        val f = Fixture()
        f.run()
        assertEquals(1, f.db[1]!!.searchAttempts)
        f.files[1] = cand(fileId = 12, scene = "something else")
        f.tiers[12] = SubtitleTier.FORCED
        f.run()
        assertEquals(SubtitleTier.FORCED, f.db[1]!!.tier)
        // A new file is due at once, despite the previous backoff.
        assertEquals(2, f.searches)
    }
}
