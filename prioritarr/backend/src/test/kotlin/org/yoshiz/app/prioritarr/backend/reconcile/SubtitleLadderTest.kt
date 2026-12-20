package org.yoshiz.app.prioritarr.backend.reconcile

import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What the fixture's fake `saveState` captures for one episode. */
private data class SavedState(
    val rung: String,
    val attempts: Long,
    val nextRetryAt: String?,
    val upstreamDowns: Long = 0,
)

class SubtitleLadderTest {

    /**
     * A sidecar with enough cues to read as a real episode. The ladder
     * judges content, not just the filename — a one-cue file is how a
     * signs-only track from Bazarr slipped through as SATISFIED.
     */
    private fun plausibleSrt(): String =
        (1..40).joinToString("\n\n") { i ->
            "$i\n00:0${i % 10}:01,000 --> 00:0${i % 10}:02,000\nline $i"
        }

    private fun candidate(dir: Path, name: String, priority: Int = 1) =
        LadderCandidate(
            videoPath = dir.resolve("$name.mkv"),
            seriesId = 236L,
            episodeId = 25749L,
            priority = priority,
            audioLang = "ja",
        )

    private fun ladder(
        candidates: suspend () -> List<LadderCandidate> = { emptyList() },
        retryCandidates: suspend () -> List<LadderCandidate> = { emptyList() },
        extractEmbedded: suspend (Path) -> Boolean = { false },
        hasEmbedded: suspend (Path) -> Boolean = { false },
        replaceWithEmbedded: suspend (Path) -> Boolean? = { null },
        bazarr: suspend (Long, Long) -> Boolean = { _, _ -> false },
        whisper: suspend (Path, String?) -> String? = { _, _ -> null },
        plexSessions: suspend () -> Int? = { 0 },
        congested: suspend () -> Boolean = { false },
        whisperEnabled: Boolean = true,
        state: MutableMap<Long, SavedState> = mutableMapOf(),
        hasJapanese: suspend (Path) -> Boolean = { false },
        translateOn: Boolean = false,
        translate: suspend (Path) -> String? = { null },
    ) = SubtitleLadder(
        candidates = candidates,
        retryCandidates = retryCandidates,
        hasEmbeddedEnglishText = hasEmbedded,
        extractEmbedded = extractEmbedded,
        replaceWithEmbedded = replaceWithEmbedded,
        triggerBazarr = bazarr,
        whisperTranslate = whisper,
        plexSessions = plexSessions,
        congested = congested,
        maxPerSweep = { 10 },
        whisperEnabled = { whisperEnabled },
        whisperMaxPriority = { 2 },
        resumeAfterIdleTicks = { 1 },
        awaitBazarr = {},
        hasJapaneseText = hasJapanese,
        translateEnabled = { translateOn },
        translateJapanese = translate,
        loadState = { id -> state[id]?.let { LadderState(it.rung, it.attempts, it.upstreamDowns) } },
        saveState = { id, rung, _, attempts, nextRetryAt, upstreamDowns ->
            state[id] = SavedState(rung, attempts, nextRetryAt, upstreamDowns)
        },
    )

    private fun hoursFromNow(iso: String?): Double {
        val at = OffsetDateTime.parse(iso!!)
        return java.time.Duration.between(OffsetDateTime.now(ZoneOffset.UTC), at).toMinutes() / 60.0
    }

    @Test
    fun existing_en_srt_short_circuits_without_touching_any_rung() = runBlocking {
        val dir = Files.createTempDirectory("ladder-satisfied")
        Files.writeString(dir.resolve("Ep.mkv"), "x")
        Files.writeString(dir.resolve("Ep.en.srt"), plausibleSrt())

        val l = ladder(
            hasEmbedded = { error("must not probe a satisfied file") },
            bazarr = { _, _ -> error("must not call bazarr") },
            whisper = { _, _ -> error("must not call whisper") },
        )

        assertEquals(LadderOutcome.SATISFIED, l.runOne(candidate(dir, "Ep")))
    }

    @Test
    fun satisfied_outcome_schedules_a_future_reverify_not_due_now() = runBlocking {
        // null in next_retry_at means "due now" (ladderEpisodesDue selects
        // next_retry_at IS NULL OR next_retry_at <= ?). If SATISFIED wrote
        // null, an already-done episode would be a candidate on every
        // single sweep, forever, ahead of episodes that actually need work.
        val dir = Files.createTempDirectory("ladder-satisfied-retry")
        Files.writeString(dir.resolve("Ep.mkv"), "x")
        Files.writeString(dir.resolve("Ep.en.srt"), plausibleSrt())

        val state = mutableMapOf<Long, SavedState>()
        val l = ladder(state = state)

        assertEquals(LadderOutcome.SATISFIED, l.runOne(candidate(dir, "Ep")))

        val saved = state.getValue(25749L)
        val nextRetryAt = saved.nextRetryAt
        assertTrue(nextRetryAt != null, "SATISFIED must not store a null next_retry_at")
        // ISO_OFFSET pins the zero-offset suffix to +00:00, never the JDK
        // default 'Z' — a 'Z' row would sort below '+' and never compare
        // as due again.
        assertTrue(nextRetryAt!!.matches(Regex(""".*\+00:00$""")), "unexpected timestamp format: $nextRetryAt")
        assertTrue(
            OffsetDateTime.parse(nextRetryAt).isAfter(OffsetDateTime.now(ZoneOffset.UTC)),
            "SATISFIED must schedule a future re-verify, not due-now: $nextRetryAt",
        )
    }

    @Test
    fun variant_takes_the_free_rung_but_never_whisper() = runBlocking {
        val dir = Files.createTempDirectory("ladder-variant")
        Files.writeString(dir.resolve("Ep.mkv"), "x")
        Files.writeString(dir.resolve("Ep.en.hi.srt"), plausibleSrt())

        var extracted = false
        val l = ladder(
            hasEmbedded = { true },
            extractEmbedded = { extracted = true; true },
            whisper = { _, _ -> error("variant must block whisper") },
        )

        assertEquals(LadderOutcome.SATISFIED, l.runOne(candidate(dir, "Ep")))
        assertTrue(extracted)
    }

    @Test
    fun variant_with_no_embedded_track_is_blocked_not_whispered() = runBlocking {
        val dir = Files.createTempDirectory("ladder-variant-blocked")
        Files.writeString(dir.resolve("Ep.mkv"), "x")
        Files.writeString(dir.resolve("Ep.srt"), plausibleSrt())

        val l = ladder(
            hasEmbedded = { false },
            bazarr = { _, _ -> error("variant must block bazarr") },
            whisper = { _, _ -> error("variant must block whisper") },
        )

        assertEquals(LadderOutcome.BLOCKED_VARIANT, l.runOne(candidate(dir, "Ep")))
    }

    @Test
    fun climbs_to_whisper_and_writes_the_sidecar() = runBlocking {
        val dir = Files.createTempDirectory("ladder-whisper")
        Files.writeString(dir.resolve("Ep.mkv"), "x")

        // Second pass: bazarr already tried, so the ladder reaches whisper.
        val state = mutableMapOf(25749L to SavedState("R2_BAZARR", 1L, null))
        var seenLang: String? = "unset"
        val l = ladder(
            hasEmbedded = { false },
            whisper = { _, lang -> seenLang = lang; "1\n00:00:01,000 --> 00:00:02,000\nHello\n" },
            state = state,
        )

        assertEquals(LadderOutcome.SATISFIED, l.runOne(candidate(dir, "Ep")))
        assertEquals("ja", seenLang)
        assertEquals(
            "1\n00:00:01,000 --> 00:00:02,000\nHello\n",
            Files.readString(dir.resolve("Ep.en.srt")),
        )
    }

    @Test
    fun whisper_failure_is_upstream_down_and_writes_nothing() = runBlocking {
        val dir = Files.createTempDirectory("ladder-whisper-fail")
        Files.writeString(dir.resolve("Ep.mkv"), "x")
        val state = mutableMapOf(25749L to SavedState("R2_BAZARR", 1L, null))

        val l = ladder(hasEmbedded = { false }, whisper = { _, _ -> null }, state = state)

        assertEquals(LadderOutcome.UPSTREAM_DOWN, l.runOne(candidate(dir, "Ep")))
        assertTrue(Files.notExists(dir.resolve("Ep.en.srt")))
        // UPSTREAM_DOWN must not consume a retry attempt: a Bazarr/Whisper
        // outage must never exile a recoverable episode into backoff.
        assertEquals(1L, state.getValue(25749L).attempts)
    }

    @Test
    fun never_clobbers_a_sidecar_that_appeared_mid_run() = runBlocking {
        val dir = Files.createTempDirectory("ladder-race")
        Files.writeString(dir.resolve("Ep.mkv"), "x")
        val state = mutableMapOf(25749L to SavedState("R2_BAZARR", 1L, null))

        val l = ladder(
            hasEmbedded = { false },
            // Bazarr lands a sidecar while whisper is still running.
            whisper = { _, _ ->
                Files.writeString(dir.resolve("Ep.en.srt"), "FROM BAZARR" + plausibleSrt())
                "FROM WHISPER\n"
            },
            state = state,
        )

        l.runOne(candidate(dir, "Ep"))
        assertTrue(Files.readString(dir.resolve("Ep.en.srt")).startsWith("FROM BAZARR"))

        val leftoverTmp = Files.list(dir).use { s -> s.toList() }
            .filter { it.fileName.toString().endsWith(".tmp") }
        assertTrue(leftoverTmp.isEmpty(), "leftover temp files: $leftoverTmp")
    }

    @Test
    fun sweep_does_nothing_while_plex_is_streaming() = runBlocking {
        val dir = Files.createTempDirectory("ladder-gate-plex")
        Files.writeString(dir.resolve("Ep.mkv"), "x")
        val state = mutableMapOf<Long, SavedState>()

        val l = ladder(
            candidates = { listOf(candidate(dir, "Ep")) },
            plexSessions = { 1 },
            hasEmbedded = { error("gate must stop the sweep") },
            bazarr = { _, _ -> error("gate must stop the sweep") },
            whisper = { _, _ -> error("gate must stop the sweep") },
            state = state,
        )
        val report = l.sweep()
        assertEquals(0, report.considered)
        assertTrue(report.skippedGate > 0)
        assertTrue(state.isEmpty(), "gate-closed sweep must not persist any state")
    }

    @Test
    fun gate_is_re_evaluated_before_every_candidate_and_aborts_the_batch() = runBlocking {
        // The gate is what keeps Whisper off the CPU while Plex streams.
        // A single R3 candidate runs for tens of minutes, so a gate decided
        // once at the top of the sweep is worthless by the second candidate:
        // a stream starting mid-sweep must stop the remaining work.
        val dir = Files.createTempDirectory("ladder-gate-midsweep")
        Files.writeString(dir.resolve("A.mkv"), "x")
        Files.writeString(dir.resolve("A.en.srt"), plausibleSrt())
        Files.writeString(dir.resolve("B.mkv"), "x")
        Files.writeString(dir.resolve("B.en.srt"), plausibleSrt())

        // Idle for the opening gate and the first candidate, streaming by
        // the time the second candidate is up.
        val probes = java.util.concurrent.atomic.AtomicInteger(0)
        val state = mutableMapOf<Long, SavedState>()
        val l = ladder(
            candidates = {
                listOf(
                    candidate(dir, "A").copy(episodeId = 1L),
                    candidate(dir, "B").copy(episodeId = 2L),
                )
            },
            plexSessions = { if (probes.getAndIncrement() < 2) 0 else 1 },
            state = state,
        )

        val report = l.sweep()

        assertEquals(1, report.considered, "second candidate must not have run")
        assertTrue(report.gateAborted, "mid-sweep gate closure must be recorded")
        assertEquals("plex streaming (1)", report.gateReason)
        assertTrue(state.containsKey(1L), "the first candidate still ran")
        assertTrue(!state.containsKey(2L), "the dropped candidate must not be recorded")
    }

    @Test
    fun a_transient_outage_still_costs_nothing_but_a_sustained_one_escalates() = runBlocking {
        val dir = Files.createTempDirectory("ladder-upstream-escalate")
        Files.writeString(dir.resolve("Ep.mkv"), "x")

        // First failure: flat 1-hour retry, no attempt consumed.
        val state = mutableMapOf(25749L to SavedState("R2_BAZARR", 1L, null, 0L))
        val l = ladder(hasEmbedded = { false }, whisper = { _, _ -> null }, state = state)

        assertEquals(LadderOutcome.UPSTREAM_DOWN, l.runOne(candidate(dir, "Ep")))
        var saved = state.getValue(25749L)
        assertEquals(1L, saved.attempts, "a transient outage must not consume the retry budget")
        assertEquals(1L, saved.upstreamDowns)
        assertTrue(hoursFromNow(saved.nextRetryAt) < 2.0, "expected the 1h outage retry")

        // Nth consecutive failure: the outage is no longer plausibly
        // transient, so the episode joins the normal backoff curve instead
        // of being retried hourly forever.
        state[25749L] = SavedState("R2_BAZARR", 1L, null, (UPSTREAM_DOWN_ESCALATE_AFTER - 1).toLong())
        assertEquals(LadderOutcome.UPSTREAM_DOWN, l.runOne(candidate(dir, "Ep")))
        saved = state.getValue(25749L)
        assertEquals(2L, saved.attempts, "an escalated outage consumes an attempt")
        assertEquals(UPSTREAM_DOWN_ESCALATE_AFTER.toLong(), saved.upstreamDowns)
        assertTrue(hoursFromNow(saved.nextRetryAt) > 24.0, "expected the backoff curve, got the 1h retry")
    }

    @Test
    fun a_recovery_resets_the_outage_streak() = runBlocking {
        val dir = Files.createTempDirectory("ladder-upstream-reset")
        Files.writeString(dir.resolve("Ep.mkv"), "x")
        Files.writeString(dir.resolve("Ep.en.srt"), plausibleSrt())

        val state = mutableMapOf(25749L to SavedState("R3_WHISPER", 1L, null, 4L))
        val l = ladder(state = state)

        assertEquals(LadderOutcome.SATISFIED, l.runOne(candidate(dir, "Ep")))
        assertEquals(0L, state.getValue(25749L).upstreamDowns)
    }

    @Test
    fun an_unextractable_embedded_track_does_not_trap_the_episode_on_r1() = runBlocking {
        val dir = Files.createTempDirectory("ladder-r1-trap")
        Files.writeString(dir.resolve("Ep.mkv"), "x")

        // The file HAS an embedded English text track, but extraction always
        // fails. Without an r1AlreadyTried flag the episode picks R1 forever.
        val state = mutableMapOf<Long, SavedState>()
        var extractCalls = 0
        var bazarrCalls = 0
        val l = ladder(
            hasEmbedded = { true },
            extractEmbedded = { extractCalls++; false },
            bazarr = { _, _ -> bazarrCalls++; true },
            state = state,
        )

        assertEquals(LadderOutcome.NO_SOURCE, l.runOne(candidate(dir, "Ep")))
        assertEquals("R1_EMBEDDED", state.getValue(25749L).rung)

        // Second pass: R1 has had its turn, so the ladder moves on.
        assertEquals(LadderOutcome.NO_SOURCE, l.runOne(candidate(dir, "Ep")))
        assertEquals("R2_BAZARR", state.getValue(25749L).rung)

        // Third pass: still must not fall back to R1 (which would oscillate
        // R1 <-> R2 forever and never reach whisper).
        l.runOne(candidate(dir, "Ep"))
        assertEquals("R3_WHISPER", state.getValue(25749L).rung)
        assertEquals(1, extractCalls, "R1 must be attempted exactly once")
        assertEquals(1, bazarrCalls)
    }

    @Test
    fun a_probe_failure_is_unreadable_with_a_long_backoff_not_an_outage() = runBlocking {
        val dir = Files.createTempDirectory("ladder-unreadable")
        Files.writeString(dir.resolve("Ep.mkv"), "x")

        val state = mutableMapOf<Long, SavedState>()
        val l = ladder(
            hasEmbedded = { throw FfmpegProbeException("ffprobe exit 1") },
            bazarr = { _, _ -> error("an unreadable file must not reach bazarr") },
            whisper = { _, _ -> error("an unreadable file must not reach whisper") },
            state = state,
        )

        assertEquals(LadderOutcome.UNREADABLE, l.runOne(candidate(dir, "Ep")))
        val saved = state.getValue(25749L)
        assertEquals(1L, saved.attempts, "UNREADABLE consumes an attempt; UPSTREAM_DOWN would not")
        assertTrue(hoursFromNow(saved.nextRetryAt) > 12.0, "expected the backoff curve, got the 1h outage retry")
    }

    @Test
    fun a_cancellation_aborts_the_sweep_instead_of_being_swallowed() = runBlocking {
        val dir = Files.createTempDirectory("ladder-cancel")
        Files.writeString(dir.resolve("A.mkv"), "x")
        Files.writeString(dir.resolve("B.mkv"), "x")

        var probed = 0
        val l = ladder(
            candidates = {
                listOf(
                    candidate(dir, "A").copy(episodeId = 1L),
                    candidate(dir, "B").copy(episodeId = 2L),
                )
            },
            hasEmbedded = {
                probed++
                throw kotlinx.coroutines.CancellationException("shutting down")
            },
        )

        var thrown: Throwable? = null
        try {
            l.sweep()
        } catch (e: kotlinx.coroutines.CancellationException) {
            thrown = e
        }
        assertTrue(thrown != null, "cancellation must propagate out of the sweep")
        assertEquals(1, probed, "the sweep must stop at the cancelled candidate")
    }

    @Test
    fun sweep_does_nothing_while_sonarr_is_congested() = runBlocking {
        val dir = Files.createTempDirectory("ladder-gate-congested")
        Files.writeString(dir.resolve("Ep.mkv"), "x")
        val state = mutableMapOf<Long, SavedState>()

        val l = ladder(
            candidates = { listOf(candidate(dir, "Ep")) },
            congested = { true },
            hasEmbedded = { error("gate must stop the sweep") },
            bazarr = { _, _ -> error("gate must stop the sweep") },
            whisper = { _, _ -> error("gate must stop the sweep") },
            state = state,
        )
        val report = l.sweep()
        assertEquals(0, report.considered)
        assertTrue(report.skippedGate > 0)
        assertTrue(state.isEmpty(), "gate-closed sweep must not persist any state")
    }

    /**
     * The end of the Re:Zero S02E10 chain. The ladder rejected Bazarr's
     * 45-byte signs-only sidecar, ran Whisper for ten minutes, then
     * declined to write because a file existed — the very file it had
     * just rejected — and recorded SATISFIED. Whisper must replace a
     * sidecar that failed the plausibility bar.
     */
    @Test
    fun whisper_replaces_an_implausible_sidecar() = runBlocking {
        val dir = Files.createTempDirectory("ladder-replace")
        Files.writeString(dir.resolve("Ep.mkv"), "x")
        Files.writeString(dir.resolve("Ep.en.srt"), "1\n00:23:28,280 --> 00:23:31,290\nI Know Hell\n")
        val l = ladder(bazarr = { _, _ -> true }, whisper = { _, _ -> plausibleSrt() })
        val outcome = l.runUntilSettled(candidate(dir, "Ep"))
        assertEquals(LadderOutcome.SATISFIED, outcome)
        val written = Files.readString(dir.resolve("Ep.en.srt"))
        assertTrue(written.count { it == 0.toChar() } == 0)
        assertTrue(isPlausibleSubtitle(written), "whisper output must have replaced the title card")
        Unit
    }

    /** A real sidecar landing mid-run still wins over machine translation. */
    @Test
    fun whisper_does_not_clobber_a_plausible_sidecar() = runBlocking {
        val dir = Files.createTempDirectory("ladder-keep")
        Files.writeString(dir.resolve("Ep.mkv"), "x")
        val good = "REAL PROVIDER SUB\n" + plausibleSrt()
        Files.writeString(dir.resolve("Ep.en.srt"), good)
        val l = ladder(bazarr = { _, _ -> true }, whisper = { _, _ -> plausibleSrt() })
        l.runUntilSettled(candidate(dir, "Ep"))
        assertTrue(Files.readString(dir.resolve("Ep.en.srt")).startsWith("REAL PROVIDER SUB"))
        Unit
    }

    /**
     * A variant blocks the expensive rungs because it means SOME
     * English exists. A 5-cue signs track is not English content:
     * Tower of God S02E22 sat on BLOCKED_VARIANT with nothing but
     * "Episode 22" on screen, because the block tested the filename.
     */
    @Test
    fun implausible_variant_does_not_block_the_ladder() = runBlocking {
        val dir = Files.createTempDirectory("ladder-bad-variant")
        Files.writeString(dir.resolve("Ep.mkv"), "x")
        Files.writeString(dir.resolve("Ep.en.hi.srt"), "1\n00:00:01,000 --> 00:00:02,000\nEpisode 22\n")
        var whispered = false
        val l = ladder(
            hasEmbedded = { false },
            bazarr = { _, _ -> true },
            whisper = { _, _ -> whispered = true; plausibleSrt() },
        )
        val outcome = l.runUntilSettled(candidate(dir, "Ep"))
        assertTrue(whispered, "a signs-only variant must not block whisper")
        assertEquals(LadderOutcome.SATISFIED, outcome)
        Unit
    }

    // --- runUntilSettled: cascade rungs within one import ---

    /**
     * The bug this exists for: a freshly imported episode with no English
     * track lands on R2, Bazarr has nothing for a release hours old, and
     * runOne records NO_SOURCE and stops. Nothing comes back for it — the
     * sweep orders by the cached download priority, which is P5 for
     * anything already on disk, so R3 is never reached and the episode
     * never gets subtitles. Re:Zero S02E10 reproduced this exactly:
     * "episode 22338 (P3) -> NO_SOURCE" with Whisper idle at 0.12% CPU.
     */
    @Test
    fun run_until_settled_falls_through_bazarr_to_whisper() = runBlocking {
        val dir = Files.createTempDirectory("ladder-cascade")
        Files.writeString(dir.resolve("ep.mkv"), "x")
        var whisperCalls = 0
        val l = ladder(
            bazarr = { _, _ -> true },
            whisper = { path, _ ->
                whisperCalls++
                val out = path.parent.resolve("ep.en.srt")
                Files.writeString(out, plausibleSrt())
                out.toString()
            },
        )
        val outcome = l.runUntilSettled(candidate(dir, "ep"))
        assertEquals(1, whisperCalls, "whisper should be reached after bazarr comes up empty")
        assertEquals(LadderOutcome.SATISFIED, outcome)
        Unit
    }

    /** A single runOne still advances one rung — the sweep relies on it. */
    @Test
    fun run_one_still_advances_a_single_rung() = runBlocking {
        val dir = Files.createTempDirectory("ladder-single")
        Files.writeString(dir.resolve("ep.mkv"), "x")
        var whisperCalls = 0
        val l = ladder(
            bazarr = { _, _ -> true },
            whisper = { _, _ -> whisperCalls++; null },
        )
        l.runOne(candidate(dir, "ep"))
        assertEquals(0, whisperCalls, "runOne must not cascade past bazarr")
        Unit
    }

    /**
     * The walk terminates rather than spinning. Whisper returning null
     * means Whisper itself failed, which is UPSTREAM_DOWN, not
     * NO_SOURCE — so the loop exits on the first non-NO_SOURCE result.
     */
    @Test
    fun run_until_settled_terminates_when_nothing_works() = runBlocking {
        val dir = Files.createTempDirectory("ladder-exhaust")
        Files.writeString(dir.resolve("ep.mkv"), "x")
        var whisperCalls = 0
        val l = ladder(
            bazarr = { _, _ -> true },
            whisper = { _, _ -> whisperCalls++; null },
        )
        val outcome = l.runUntilSettled(candidate(dir, "ep"))
        assertEquals(LadderOutcome.UPSTREAM_DOWN, outcome)
        assertEquals(1, whisperCalls, "whisper tried exactly once per walk")
        Unit
    }


    // ---- an existing sidecar does not beat the embedded English track ----

    @Test
    fun existing_sidecar_is_replaced_by_the_embedded_track_and_recorded_as_r1() = runBlocking {
        val dir = Files.createTempDirectory("ladder-replace")
        Files.writeString(dir.resolve("Ep.mkv"), "x")
        Files.writeString(dir.resolve("Ep.en.srt"), plausibleSrt())
        val state = mutableMapOf<Long, SavedState>()
        var replaced = 0

        val l = ladder(
            replaceWithEmbedded = { replaced++; true },
            bazarr = { _, _ -> error("must not call bazarr") },
            whisper = { _, _ -> error("must not call whisper") },
            state = state,
        )

        assertEquals(LadderOutcome.SATISFIED, l.runOne(candidate(dir, "Ep")))
        assertEquals(1, replaced)
        assertEquals(Rung.R1_EMBEDDED.name, state.getValue(25749L).rung)
    }

    @Test
    fun a_sidecar_the_ladder_extracted_itself_is_not_probed_again() = runBlocking {
        val dir = Files.createTempDirectory("ladder-ours")
        Files.writeString(dir.resolve("Ep.mkv"), "x")
        Files.writeString(dir.resolve("Ep.en.srt"), plausibleSrt())
        val state = mutableMapOf(25749L to SavedState(Rung.R1_EMBEDDED.name, 0, null))

        val l = ladder(replaceWithEmbedded = { error("must not re-extract our own sidecar") }, state = state)

        assertEquals(LadderOutcome.SATISFIED, l.runOne(candidate(dir, "Ep")))
        // Stays R1 so the next sweep still knows the sidecar is ours.
        assertEquals(Rung.R1_EMBEDDED.name, state.getValue(25749L).rung)
    }

    @Test
    fun existing_sidecar_without_an_embedded_track_stays_r0() = runBlocking {
        val dir = Files.createTempDirectory("ladder-noembed")
        Files.writeString(dir.resolve("Ep.mkv"), "x")
        Files.writeString(dir.resolve("Ep.en.srt"), plausibleSrt())
        val state = mutableMapOf<Long, SavedState>()

        val l = ladder(replaceWithEmbedded = { null }, state = state)

        assertEquals(LadderOutcome.SATISFIED, l.runOne(candidate(dir, "Ep")))
        assertEquals(Rung.R0_SATISFIED.name, state.getValue(25749L).rung)
    }

    @Test
    fun failed_replacement_keeps_the_sidecar_and_does_not_retry_every_sweep() = runBlocking {
        val dir = Files.createTempDirectory("ladder-replace-fail")
        Files.writeString(dir.resolve("Ep.mkv"), "x")
        Files.writeString(dir.resolve("Ep.en.srt"), plausibleSrt())
        val state = mutableMapOf<Long, SavedState>()

        val l = ladder(replaceWithEmbedded = { false }, state = state)

        assertEquals(LadderOutcome.SATISFIED, l.runOne(candidate(dir, "Ep")))
        assertEquals(Rung.R1_EMBEDDED.name, state.getValue(25749L).rung)
    }

    @Test
    fun whisper_outage_retries_whisper_not_bazarr() = runBlocking {
        // 2026-12-20: autoheal restarted Whisper mid-job, the episode was
        // recorded R3_WHISPER / UPSTREAM_DOWN, and the retry went back to
        // Bazarr (only R2 counted as "Bazarr already tried") and from
        // there to R4_EXHAUSTED: Whisper was never tried again.
        val dir = Files.createTempDirectory("ladder-whisper-retry")
        Files.writeString(dir.resolve("Ep.mkv"), "x")
        val state = mutableMapOf(25749L to SavedState(Rung.R3_WHISPER.name, 0, null, upstreamDowns = 1))
        var whispered = false
        val l = ladder(
            hasEmbedded = { false },
            bazarr = { _, _ -> error("bazarr already had its turn") },
            whisper = { _, _ -> whispered = true; plausibleSrt() },
            state = state,
        )
        assertEquals(LadderOutcome.SATISFIED, l.runOne(candidate(dir, "Ep")))
        assertTrue(whispered)
    }

    @Test
    fun due_outage_retries_are_swept_ahead_of_the_rotating_window() = runBlocking {
        val dir = Files.createTempDirectory("ladder-retry-pass")
        Files.writeString(dir.resolve("Ep.mkv"), "x")
        Files.writeString(dir.resolve("Ep.en.srt"), plausibleSrt())
        val retry = candidate(dir, "Ep").copy(episodeId = 1L)
        val windowed = candidate(dir, "Ep").copy(episodeId = 2L)
        val l = ladder(
            candidates = { listOf(windowed, retry) },
            retryCandidates = { listOf(retry) },
            replaceWithEmbedded = { null },
        )
        val report = l.sweep()
        assertEquals(2, report.considered)
    }

    @Test
    fun after_bazarr_a_japanese_text_track_is_translated_before_whisper() = runBlocking {
        val dir = Files.createTempDirectory("ladder-translate")
        Files.writeString(dir.resolve("Ep.mkv"), "x")
        val state = mutableMapOf(25749L to SavedState(Rung.R2_BAZARR.name, 1, null))
        val l = ladder(
            hasJapanese = { true }, translateOn = true, translate = { plausibleSrt() },
            whisper = { _, _ -> error("translation outranks whisper") }, state = state,
        )
        assertEquals(LadderOutcome.SATISFIED, l.runOne(candidate(dir, "Ep")))
        assertEquals(Rung.R2T_TRANSLATE.name, state.getValue(25749L).rung)
        assertTrue(Files.exists(dir.resolve("Ep.en.srt")))
    }

    @Test
    fun translate_off_or_no_japanese_track_goes_to_whisper() = runBlocking {
        for ((on, ja) in listOf(false to true, true to false)) {
            val dir = Files.createTempDirectory("ladder-no-translate")
            Files.writeString(dir.resolve("Ep.mkv"), "x")
            var whispered = false
            val l = ladder(
                hasJapanese = { ja }, translateOn = on, translate = { error("must not translate") },
                whisper = { _, _ -> whispered = true; plausibleSrt() },
                state = mutableMapOf(25749L to SavedState(Rung.R2_BAZARR.name, 1, null)),
            )
            l.runOne(candidate(dir, "Ep"))
            assertTrue(whispered, "on=$on ja=$ja")
        }
    }

    @Test
    fun translation_outage_retries_translation_until_it_escalates() = runBlocking {
        val dir = Files.createTempDirectory("ladder-translate-outage")
        Files.writeString(dir.resolve("Ep.mkv"), "x")
        val state = mutableMapOf(25749L to SavedState(Rung.R2T_TRANSLATE.name, 0, null, upstreamDowns = 2))
        var translated = 0
        var whispered = false
        val l = ladder(
            hasJapanese = { true }, translateOn = true, translate = { translated++; null },
            whisper = { _, _ -> whispered = true; plausibleSrt() }, state = state,
        )
        assertEquals(LadderOutcome.UPSTREAM_DOWN, l.runOne(candidate(dir, "Ep")))
        assertEquals(1, translated)
        assertTrue(!whispered)
        state[25749L] = SavedState(Rung.R2T_TRANSLATE.name, 1, null, upstreamDowns = UPSTREAM_DOWN_ESCALATE_AFTER.toLong())
        assertEquals(LadderOutcome.SATISFIED, l.runOne(candidate(dir, "Ep")))
        assertTrue(whispered)
    }

    @Test
    fun a_translated_sidecar_keeps_its_rung_on_recheck() = runBlocking {
        val dir = Files.createTempDirectory("ladder-translate-keep")
        Files.writeString(dir.resolve("Ep.mkv"), "x")
        Files.writeString(dir.resolve("Ep.en.srt"), plausibleSrt())
        val state = mutableMapOf(25749L to SavedState(Rung.R2T_TRANSLATE.name, 0, null))
        val l = ladder(replaceWithEmbedded = { null }, state = state)
        assertEquals(LadderOutcome.SATISFIED, l.runOne(candidate(dir, "Ep")))
        assertEquals(Rung.R2T_TRANSLATE.name, state.getValue(25749L).rung)
    }
}
