package org.yoshiz.app.prioritarr.backend.reconcile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RedundantCopiesTest {
    private val gb = 1_000_000_000L
    private val rel = "Rage.of.Bahamut.Genesis.S01E07.v2.1080p-Hi10p.BluRay.FLAC5.1-CTR.[C855C9CF]"

    private fun c(name: String, modified: Long, active: Boolean = false, size: Long = 2 * gb) =
        CopyCandidate(name, size, modified, active)

    @Test fun strips_only_the_sab_copy_suffix() {
        assertEquals(rel, baseCopyName("$rel.28"))
        assertEquals(rel, baseCopyName(rel))
        assertEquals("Show.S01E01.DDP5.1", baseCopyName("Show.S01E01.DDP5.1.3"))
    }

    @Test fun keeps_the_newest_copy_when_none_is_active() {
        val out = planRedundantCopies(listOf(c(rel, 1), c("$rel.1", 5), c("$rel.2", 3)))
        assertEquals(setOf(rel, "$rel.2"), out.toSet())
    }

    @Test fun active_copies_are_kept_and_everything_else_goes() {
        val out = planRedundantCopies(listOf(c("$rel.26", 1, active = true), c("$rel.30", 9, active = true), c("$rel.27", 5), c("$rel.28", 9)))
        assertEquals(setOf("$rel.27", "$rel.28"), out.toSet())
    }

    @Test fun single_folders_are_never_touched() {
        assertTrue(planRedundantCopies(listOf(c(rel, 1), c("Other.Release", 2))).isEmpty())
    }

    @Test fun different_sizes_mean_different_releases() {
        // "Movie.DTS.5" vs "Movie.DTS.5.1" collide after stripping, but aren't copies
        val out = planRedundantCopies(listOf(c("Movie.DTS.5", 1, size = 8 * gb), c("Movie.DTS.5.1", 9, size = 30 * gb)))
        assertTrue(out.isEmpty())
    }

    @Test fun empty_or_unreadable_sizes_are_not_deleted() {
        assertTrue(planRedundantCopies(listOf(c(rel, 9), c("$rel.1", 1, size = 0))).isEmpty())
    }
}
