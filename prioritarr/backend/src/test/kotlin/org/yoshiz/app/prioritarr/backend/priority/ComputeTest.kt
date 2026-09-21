package org.yoshiz.app.prioritarr.backend.priority

import org.yoshiz.app.prioritarr.backend.config.NewArrivalConfig
import org.yoshiz.app.prioritarr.backend.config.PriorityThresholds
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Translation of prioritarr/tests/test_priority.py. Every original
 * test has a Kotlin counterpart; if either suite fails, the priority
 * logic has drifted between backends.
 */
class ComputeTest {

    private val t = PriorityThresholds()
    private val now: Instant = Instant.parse("2026-04-18T12:00:00Z")

    private fun snap(
        aired: Int = 20,
        watched: Int = 20,
        lastWatchDaysAgo: Int? = 2,
        releaseDaysAgo: Int? = 1,
        prevReleaseDaysAgo: Int? = 8,
        monitoredSeasons: Int = 1,
        // Default to 1 so tests inherit "there's something to grab"
        // behaviour and only the specific short-circuit tests pass 0.
        // Reflects the common scenario the other tests encode.
        missing: Int = 1,
    ) = SeriesSnapshot(
        seriesId = 1,
        title = "Test",
        tvdbId = 12345,
        monitoredSeasons = monitoredSeasons,
        monitoredEpisodesAired = aired,
        monitoredEpisodesWatched = watched,
        lastWatchedAt = lastWatchDaysAgo?.let { now.minus(Duration.ofDays(it.toLong())) },
        episodeReleaseDate = releaseDaysAgo?.let { now.minus(Duration.ofDays(it.toLong())) },
        previousEpisodeReleaseDate = prevReleaseDaysAgo?.let { now.minus(Duration.ofDays(it.toLong())) },
        monitoredMissingEpisodes = missing,
    )

    // ---------- P1 ----------

    @Test fun p1_caught_up_fresh_episode() {
        assertEquals(1, computePriority(snap(aired = 20, watched = 20, lastWatchDaysAgo = 2, releaseDaysAgo = 1), t, now).priority)
    }

    @Test fun p1_90pct_watched_qualifies() {
        assertEquals(1, computePriority(snap(aired = 10, watched = 9, lastWatchDaysAgo = 2, releaseDaysAgo = 1), t, now).priority)
    }

    @Test fun p1_below_both_gates_does_not_qualify() {
        // Under the OR engagement gate, "failing" P1 now means failing BOTH
        // the pct-min and the absolute-unwatched-count gates. 80% + 10
        // unwatched → neither engagement path opens.
        assertNotEquals(1, computePriority(snap(aired = 50, watched = 40, lastWatchDaysAgo = 2, releaseDaysAgo = 1), t, now).priority)
    }

    @Test fun p1_short_show_count_gate_qualifies() {
        // New behaviour: 1 unwatched on a 12-ep show (92%) obviously P1, but
        // also 3 unwatched on a 12-ep show (75%) should qualify because the
        // absolute-count gate is open — "actively watching" regardless of pct.
        assertEquals(1, computePriority(snap(aired = 12, watched = 9, lastWatchDaysAgo = 2, releaseDaysAgo = 1), t, now).priority)
    }

    @Test fun p1_post_hiatus_within_28_days() {
        assertEquals(1, computePriority(
            snap(aired = 20, watched = 20, lastWatchDaysAgo = 2, releaseDaysAgo = 20, prevReleaseDaysAgo = 35),
            t, now
        ).priority)
    }

    @Test fun p1_post_hiatus_beyond_28_days() {
        assertNotEquals(1, computePriority(
            snap(aired = 20, watched = 20, lastWatchDaysAgo = 2, releaseDaysAgo = 29, prevReleaseDaysAgo = 44),
            t, now
        ).priority)
    }

    @Test fun p1_last_watch_15_days_ago() {
        assertNotEquals(1, computePriority(
            snap(aired = 20, watched = 20, lastWatchDaysAgo = 15, releaseDaysAgo = 1),
            t, now
        ).priority)
    }

    // ---------- P2 ----------

    @Test fun p2_caught_up_lapsed_30_days() {
        assertEquals(2, computePriority(snap(aired = 20, watched = 20, lastWatchDaysAgo = 30, releaseDaysAgo = 30), t, now).priority)
    }

    @Test fun p2_nearly_caught_up_lapsed() {
        // aired=20, watched=17 → 85% (≥ p2_watch_pct_min=0.80). Last watch 30d ago.
        // Old rule (P2 required ≥90%) → dropped to P3. New rule → P2.
        assertEquals(2, computePriority(
            snap(aired = 20, watched = 17, lastWatchDaysAgo = 30, releaseDaysAgo = 30),
            t, now
        ).priority)
    }

    @Test fun p2_exactly_60_days_boundary() {
        assertEquals(2, computePriority(snap(aired = 20, watched = 20, lastWatchDaysAgo = 60, releaseDaysAgo = 60), t, now).priority)
    }

    @Test fun p2_61_days_falls_through() {
        assertNotEquals(2, computePriority(snap(aired = 20, watched = 20, lastWatchDaysAgo = 61, releaseDaysAgo = 61), t, now).priority)
    }

    // ---------- P3 ----------

    @Test fun p3_three_unwatched_recent() {
        assertEquals(3, computePriority(
            snap(aired = 40, watched = 37, lastWatchDaysAgo = 5, releaseDaysAgo = 30, prevReleaseDaysAgo = 37),
            t, now
        ).priority)
    }

    @Test fun p3_four_unwatched_high_pct_still_qualifies() {
        // Long show, 4 unwatched out of 44 = 91%. Old rule: count > 3 → P4.
        // New rule: pct ≥ 75% → engagement gate opens → P3.
        assertEquals(3, computePriority(
            snap(aired = 44, watched = 40, lastWatchDaysAgo = 5, releaseDaysAgo = 30, prevReleaseDaysAgo = 37),
            t, now
        ).priority)
    }

    @Test fun p3_falls_to_p4_only_when_both_gates_fail() {
        // aired=44, watched=30 → 68% pct (< 75%) AND 14 unwatched (> 3) →
        // neither engagement gate passes → P4.
        assertEquals(4, computePriority(
            snap(aired = 44, watched = 30, lastWatchDaysAgo = 5, releaseDaysAgo = 30, prevReleaseDaysAgo = 37),
            t, now
        ).priority)
    }

    @Test fun p3_short_show_three_unwatched_qualifies() {
        // 3 unwatched of 12 (= 75%). Under the new rule the count gate
        // opens the engagement band; the user is still actively watching a
        // short show and shouldn't fall to P4 just because 3/12 crosses
        // percentage-wise.
        assertEquals(3, computePriority(
            snap(aired = 12, watched = 9, lastWatchDaysAgo = 5, releaseDaysAgo = 30, prevReleaseDaysAgo = 37),
            t, now
        ).priority)
    }

    // ---------- P4 ----------

    @Test fun p4_many_unwatched_some_watched() {
        assertEquals(4, computePriority(snap(aired = 20, watched = 10, lastWatchDaysAgo = 5, releaseDaysAgo = 5), t, now).priority)
    }

    @Test fun p4_one_watched_rest_unwatched() {
        assertEquals(4, computePriority(snap(aired = 20, watched = 1, lastWatchDaysAgo = 5, releaseDaysAgo = 5), t, now).priority)
    }

    // ---------- P5 ----------

    @Test fun p5_zero_watched() {
        assertEquals(5, computePriority(snap(aired = 20, watched = 0, lastWatchDaysAgo = null, releaseDaysAgo = 5), t, now).priority)
    }

    @Test fun p5_long_dormant_caught_up() {
        assertEquals(5, computePriority(snap(aired = 20, watched = 18, lastWatchDaysAgo = 90, releaseDaysAgo = 90), t, now).priority)
    }

    @Test fun p5_zero_aired() {
        assertEquals(5, computePriority(snap(aired = 0, watched = 0, lastWatchDaysAgo = null, releaseDaysAgo = null), t, now).priority)
    }

    // ---------- Edge cases ----------

    @Test fun edge_no_release_date_not_p1() {
        assertNotEquals(1, computePriority(snap(aired = 20, watched = 20, lastWatchDaysAgo = 2, releaseDaysAgo = null), t, now).priority)
    }

    @Test fun edge_no_previous_release_hiatus_false() {
        assertNotEquals(1, computePriority(
            snap(aired = 20, watched = 20, lastWatchDaysAgo = 2, releaseDaysAgo = 20, prevReleaseDaysAgo = null),
            t, now
        ).priority)
    }

    // ---------- Nothing-to-download short-circuit ----------

    @Test fun nothing_to_download_collapses_to_p5_over_p2() {
        // Frieren-style: fully watched + fully downloaded but lapsed
        // more than 14d. Old rule: P2. New rule: P5 because there's
        // literally nothing Sonarr can grab.
        val r = computePriority(
            snap(aired = 12, watched = 12, lastWatchDaysAgo = 30, releaseDaysAgo = 30, missing = 0),
            t, now
        )
        assertEquals(5, r.priority)
        assertTrue("status=fully_downloaded" in r.reason, "expected fully_downloaded status in reason; got: ${r.reason}")
    }

    @Test fun nothing_to_download_collapses_to_p5_over_p1() {
        // Live-following shape (watched today + fresh release) but
        // nothing missing. The gate fires before P1 so this is P5.
        assertEquals(5, computePriority(
            snap(aired = 10, watched = 10, lastWatchDaysAgo = 1, releaseDaysAgo = 2, missing = 0),
            t, now
        ).priority)
    }

    @Test fun nothing_to_download_toggle_off_keeps_engagement_rules() {
        // With the gate disabled, the series falls through to the
        // normal engagement evaluation. A caught-up show lapsed 30d
        // with missing=0 returns to P2.
        val tOff = t.copy(p5WhenNothingToDownload = false)
        assertEquals(2, computePriority(
            snap(aired = 12, watched = 12, lastWatchDaysAgo = 30, releaseDaysAgo = 30, missing = 0),
            tOff, now
        ).priority)
    }

    // ---------- P3 returning from dormancy ----------

    @Test fun p3_dormant_show_with_new_release() {
        // User finished the show 6 months ago. A new episode just
        // dropped (missing=1, release=3d). Old rule: P5 (lastWatch too
        // old for P1/P2/P3). New rule: P3 "returning from dormancy".
        val r = computePriority(
            snap(aired = 13, watched = 12, lastWatchDaysAgo = 180, releaseDaysAgo = 3, missing = 1),
            t, now
        )
        assertEquals(3, r.priority)
        assertTrue("status=returning" in r.reason, "expected returning status; got: ${r.reason}")
    }

    @Test fun p3_dormant_rescue_window_bounded() {
        // Same setup but the new episode is 90 days old — outside
        // p3DormantReleaseWindowDays (60). Falls through to P5.
        assertEquals(5, computePriority(
            snap(aired = 13, watched = 12, lastWatchDaysAgo = 180, releaseDaysAgo = 90, missing = 1),
            t, now
        ).priority)
    }

    @Test fun p3_dormant_rescue_requires_prior_engagement() {
        // User only watched 5 of 13 (38% watched). Not historically
        // engaged enough (below p2_watch_pct_min). Even with a fresh
        // release + something missing, stays in P4 (backfill).
        assertEquals(4, computePriority(
            snap(aired = 13, watched = 5, lastWatchDaysAgo = 180, releaseDaysAgo = 3, missing = 1),
            t, now
        ).priority)
    }

    // --- subtitle-decision priority (gate 0 disabled) ---

    /**
     * The "nothing to download" shortcut answers *"does Sonarr need to
     * grab anything?"*, which is the wrong question for subtitles. An
     * episode only reaches the subtitle ladder once it is ON DISK,
     * which is exactly when its series tends to have `missing == 0`.
     *
     * Re:Zero on 2026-08-21 -- 29 of 29 aired watched, actively
     * followed, new episode two days old -- computed as P5 purely
     * because nothing was left to grab. Gating the Whisper rung on
     * P1 therefore could never fire for the episodes that need it.
     */
    @Test fun fully_downloaded_but_actively_watched_is_p5_for_downloads() {
        val s = snap(aired = 29, watched = 29, missing = 0, lastWatchDaysAgo = 1, releaseDaysAgo = 2)
        assertEquals(5, computePriority(s, t, now).priority)
    }

    @Test fun same_series_is_p1_for_subtitle_decisions() {
        val s = snap(aired = 29, watched = 29, missing = 0, lastWatchDaysAgo = 1, releaseDaysAgo = 2)
        val forSubs = t.copy(p5WhenNothingToDownload = false)
        assertEquals(1, computePriority(s, forSubs, now).priority)
    }

    /** A dormant series stays low even with the gate disabled. */
    @Test fun never_watched_series_stays_low_for_subtitle_decisions() {
        val s = snap(aired = 30, watched = 0, missing = 0, lastWatchDaysAgo = null, releaseDaysAgo = 400)
        val forSubs = t.copy(p5WhenNothingToDownload = false)
        assertTrue(computePriority(s, forSubs, now).priority >= 4)
    }

    /** Disabling the gate must not disturb series that still have gaps. */
    @Test fun disabling_gate_does_not_change_series_with_missing_episodes() {
        val s = snap(aired = 20, watched = 20, missing = 3, lastWatchDaysAgo = 2, releaseDaysAgo = 1)
        assertEquals(
            computePriority(s, t, now).priority,
            computePriority(s, t.copy(p5WhenNothingToDownload = false), now).priority,
        )
    }

    // ---------- New arrival ----------

    private val activated = "2026-04-01T00:00:00Z"
    private val na = NewArrivalConfig(enabled = true, activatedAt = activated)

    /** A freshly added series: nothing watched, everything missing. */
    private fun naSnap(
        addedDaysAgo: Int? = 3,
        tags: Set<String> = emptySet(),
        seasonComplete: Boolean = false,
        tagsDegraded: Boolean = false,
        missing: Int = 12,
    ) = SeriesSnapshot(
        seriesId = 1,
        title = "New Show",
        tvdbId = 999,
        monitoredSeasons = 1,
        monitoredEpisodesAired = 12,
        monitoredEpisodesWatched = 0,
        lastWatchedAt = null,
        episodeReleaseDate = null,
        previousEpisodeReleaseDate = null,
        monitoredMissingEpisodes = missing,
        addedAt = addedDaysAgo?.let { now.minus(Duration.ofDays(it.toLong())) },
        tagLabels = tags,
        earliestSeasonComplete = seasonComplete,
        tagsDegraded = tagsDegraded,
    )

    @Test fun new_arrival_without_the_feature_is_still_p5() {
        assertEquals(5, computePriority(naSnap(), t, now).priority)
    }

    @Test fun new_arrival_is_p1_when_enabled() {
        val r = computePriority(naSnap(), t, now, na)
        assertEquals(1, r.priority)
        assertEquals("P1 New arrival", r.label)
    }

    @Test fun new_arrival_suppressed_by_the_bulk_tag() {
        assertEquals(5, computePriority(naSnap(tags = setOf("prioritarr:bulk")), t, now, na).priority)
    }

    @Test fun force_tag_beats_the_bulk_tag() {
        val tags = setOf("prioritarr:bulk", "prioritarr:boost")
        assertEquals(1, computePriority(naSnap(tags = tags), t, now, na).priority)
    }

    // ---------- Case-insensitive tag matching (Important 2) ----------
    //
    // snap.tagLabels normally arrives already lowercased via
    // resolveTagLabels; these tests feed differently-cased values
    // directly to isNewArrival's own comparisons so they don't depend
    // on that upstream normalisation and instead pin isNewArrival's own
    // case-folding of the *configured* tag.

    @Test fun suppress_tag_matches_even_when_the_operator_configured_it_with_different_case() {
        // Operator typed "Prioritarr:Bulk" in the settings card; Sonarr's
        // label reaches here already-lowercased by resolveTagLabels.
        // Without folding the configured value too, this would silently
        // fail to suppress -- exactly the bulk-stampede protection this
        // tag exists for.
        val cfg = na.copy(suppressTag = "Prioritarr:Bulk")
        assertEquals(5, computePriority(naSnap(tags = setOf("prioritarr:bulk")), t, now, cfg).priority)
    }

    @Test fun force_tag_beats_the_age_window_even_with_mismatched_case() {
        // Operator configured "Prioritarr:Boost" (mixed case); the tag
        // must still force the boost in and beat maxAgeDays, proving
        // the force-tag match itself (not just that suppression works).
        val cfg = NewArrivalConfig(enabled = true, activatedAt = activated, maxAgeDays = 2, forceTag = "Prioritarr:Boost")
        val s = naSnap(addedDaysAgo = 10, tags = setOf("prioritarr:boost"))
        assertEquals(1, computePriority(s, t, now, cfg).priority)
    }

    @Test fun force_tag_beats_the_age_window() {
        // added INSIDE the activation window but OUTSIDE maxAgeDays, so
        // this isolates rule 2. (A 400-day-old add would also trip the
        // activation gate, which the force tag must never beat.)
        val cfg = NewArrivalConfig(enabled = true, activatedAt = activated, maxAgeDays = 2)
        val s = naSnap(addedDaysAgo = 10, tags = setOf("prioritarr:boost"))
        assertEquals(1, computePriority(s, t, now, cfg).priority)
    }

    @Test fun series_added_before_activation_is_never_boosted() {
        // added 2026-04-18 minus 400d = 2025-03, well before activatedAt.
        val s = naSnap(addedDaysAgo = 400)
        assertEquals(5, computePriority(s, t, now, na).priority)
    }

    @Test fun force_tag_does_not_beat_the_activation_gate() {
        val cfg = NewArrivalConfig(enabled = true, activatedAt = "2026-04-17T00:00:00Z")
        val s = naSnap(addedDaysAgo = 30, tags = setOf("prioritarr:boost"))
        assertEquals(5, computePriority(s, t, now, cfg).priority)
    }

    @Test fun older_than_max_age_is_not_boosted() {
        val cfg = NewArrivalConfig(enabled = true, activatedAt = activated, maxAgeDays = 2)
        assertEquals(5, computePriority(naSnap(addedDaysAgo = 10), t, now, cfg).priority)
    }

    @Test fun boost_releases_when_the_first_season_is_complete() {
        assertEquals(5, computePriority(naSnap(seasonComplete = true), t, now, na).priority)
    }

    @Test fun degraded_tags_skip_the_boost() {
        assertEquals(5, computePriority(naSnap(tagsDegraded = true), t, now, na).priority)
    }

    @Test fun missing_added_timestamp_is_not_boosted() {
        assertEquals(5, computePriority(naSnap(addedDaysAgo = null), t, now, na).priority)
    }

    @Test fun nothing_to_download_still_wins_over_new_arrival() {
        // Branch ordering guard: the missing==0 gate must stay first.
        val r = computePriority(naSnap(missing = 0), t, now, na)
        assertEquals(5, r.priority)
        assertEquals("P5 Nothing to download", r.label)
    }

    @Test fun unaired_series_is_not_a_new_arrival_even_though_missing_is_zero() {
        // Minor 4: buildSnapshot only counts episodes that have already
        // aired, so a series added before its first episode airs has
        // aired=0 AND missing=0. Gate 0 (the "nothing to download" P5
        // short-circuit) requires aired > 0, so without the
        // monitoredMissingEpisodes > 0 guard in isNewArrival this used
        // to fall through Gate 0 and land on P1 "New arrival" with an
        // empty missing set -- a literal violation of spec eligibility
        // rule 4 ("there is at least one missing monitored episode").
        val s = SeriesSnapshot(
            seriesId = 1,
            title = "Unaired Show",
            tvdbId = 999,
            monitoredSeasons = 1,
            monitoredEpisodesAired = 0,
            monitoredEpisodesWatched = 0,
            lastWatchedAt = null,
            episodeReleaseDate = null,
            previousEpisodeReleaseDate = null,
            monitoredMissingEpisodes = 0,
            addedAt = now.minus(Duration.ofDays(3)),
            tagLabels = emptySet(),
            earliestSeasonComplete = false,
            tagsDegraded = false,
        )
        val r = computePriority(s, t, now, na)
        assertNotEquals(1, r.priority, "an unaired series must not be boosted to P1")
        assertEquals(5, r.priority)
    }

    @Test fun new_arrival_reason_is_pure_key_value() {
        val reason = computePriority(naSnap(), t, now, na).reason
        assertTrue(reason.split(", ").all { it.contains("=") }, "reason not k=v: $reason")
    }

    @Test fun a_future_added_timestamp_is_still_eligible() {
        // Clock skew between Sonarr and prioritarr. maxAgeDays is a lower
        // bound on `added`, not an upper one, so a future stamp qualifies.
        val s = naSnap(addedDaysAgo = -2)
        assertEquals(1, computePriority(s, t, now, na).priority)
    }

    @Test fun config_without_activated_at_never_boosts() {
        // Belt and braces: an override written by hand with no
        // activatedAt must not promote anything.
        val cfg = NewArrivalConfig(enabled = true, activatedAt = null)
        assertEquals(5, computePriority(naSnap(), t, now, cfg).priority)
    }

}
