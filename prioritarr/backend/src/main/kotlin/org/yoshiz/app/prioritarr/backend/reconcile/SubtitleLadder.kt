package org.yoshiz.app.prioritarr.backend.reconcile

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import org.yoshiz.app.prioritarr.backend.database.Database
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** One episode the ladder may act on. */
data class LadderCandidate(
    val videoPath: Path,
    val seriesId: Long,
    val episodeId: Long,
    val priority: Int,
    /** ISO-639-1 audio language for Whisper, or null to let it detect. */
    val audioLang: String?,
)

/**
 * Persisted position, reduced to what [SubtitleLadder] needs.
 *
 * [upstreamDowns] counts CONSECUTIVE [LadderOutcome.UPSTREAM_DOWN]
 * outcomes; any other outcome resets it to 0. It is what stops a
 * permanently unreachable Bazarr/Whisper from being retried hourly
 * forever - see [UPSTREAM_DOWN_ESCALATE_AFTER].
 */
data class LadderState(val lastRung: String, val attempts: Long, val upstreamDowns: Long = 0)

/** Rungs after which Bazarr has had its turn. */
private val BAZARR_DONE_RUNGS = setOf(Rung.R2_BAZARR.name, Rung.R2T_TRANSLATE.name, Rung.R3_WHISPER.name)

/** Sidecar names [classifySidecars] treats as variants, in its order. */
private val VARIANT_SUFFIXES = listOf(".en.hi.srt", ".srt")

/**
 * Backstop on [SubtitleLadder.runUntilSettled]. The walk normally ends
 * on SATISFIED or a persisted R4_EXHAUSTED; four hops covers
 * R1 -> R2 -> R3 -> R4 with a spare.
 */
private const val MAX_RUNG_HOPS = 4

/**
 * Per-sweep aggregate surfaced in the job summary.
 *
 * Plain [Int]s: every counter is only ever mutated from within the single
 * call to [SubtitleLadder.sweep] that owns this instance (passed explicitly
 * into [SubtitleLadder.runOne] as a parameter, never as shared mutable
 * state), so there is nothing concurrent here to defend against.
 */
data class LadderReport(
    var considered: Int = 0,
    var satisfied: Int = 0,
    var extracted: Int = 0,
    var bazarrTriggered: Int = 0,
    var whispered: Int = 0,
    var translated: Int = 0,
    var noSource: Int = 0,
    var upstreamDown: Int = 0,
    var skippedGate: Int = 0,
    /**
     * True when the gate closed PART WAY through the batch and the
     * remaining candidates were dropped. Distinct from a sweep that never
     * started: this one means work was already in progress.
     */
    var gateAborted: Boolean = false,
    /**
     * Why the gate last closed, or null if it never did. Surfaced in the
     * job summary: without it a permanently-closed gate (e.g. no Plex
     * configured, so the probe always fails and the gate always fails
     * closed) is indistinguishable in the UI from "nothing was due".
     */
    var gateReason: String? = null,
)

/**
 * Walks episodes up an ordered ladder until each has a plain
 * `<base>.en.srt`.
 *
 * Every rung is a seam so the ordering, gating and backoff logic is
 * testable without ffmpeg, Bazarr, Whisper, Plex or Sonarr.
 *
 * Whisper is serialised globally by [whisperSlot]: it is CPU-bound, and
 * two concurrent runs would starve exactly the Plex playback the gate
 * exists to protect.
 */
class SubtitleLadder(
    private val candidates: suspend () -> List<LadderCandidate>,
    /**
     * Episodes whose last attempt hit an outage and are due again. Taken
     * ahead of [candidates]: those come from a rotating window of a few
     * series per sweep, which can take a day to come back round to an
     * episode, and they carry the cached DOWNLOAD priority (P5 once the
     * file is on disk), which keeps Whisper from ever being eligible.
     */
    private val retryCandidates: suspend () -> List<LadderCandidate> = { emptyList() },
    private val hasEmbeddedEnglishText: suspend (Path) -> Boolean,
    private val extractEmbedded: suspend (Path) -> Boolean,
    /**
     * Make an EXISTING `<base>.en.srt` the embedded English dialogue
     * track. null = the file has no such track (keep the sidecar),
     * true = the sidecar now is that track, false = extraction failed
     * and the original sidecar was kept.
     */
    private val replaceWithEmbedded: suspend (Path) -> Boolean? = { null },
    private val triggerBazarr: suspend (seriesId: Long, episodeId: Long) -> Boolean,
    private val whisperTranslate: suspend (Path, String?) -> String?,
    private val plexSessions: suspend () -> Int?,
    private val congested: suspend () -> Boolean,
    private val maxPerSweep: () -> Int,
    private val whisperEnabled: () -> Boolean,
    private val whisperMaxPriority: () -> Int,
    private val resumeAfterIdleTicks: () -> Int,
    /**
     * Grace period after triggering Bazarr, before [runUntilSettled]
     * falls through to Whisper. Injected so tests don't sleep.
     */
    private val awaitBazarr: suspend () -> Unit = { kotlinx.coroutines.delay(90_000) },
    /** Does the file (or a `.ja.srt` sidecar) carry a full Japanese text track? */
    private val hasJapaneseText: suspend (Path) -> Boolean = { false },
    /** Is a translation backend configured (a DeepL key)? */
    private val translateEnabled: () -> Boolean = { false },
    /**
     * English SRT translated from the Japanese text track with its
     * timings kept, or null when the backend failed or is out of quota.
     */
    private val translateJapanese: suspend (Path) -> String? = { null },
    /**
     * Read a sidecar's text so its content can be judged, not just its
     * name. Injected like the rest of the I/O so the decision logic
     * stays testable without a filesystem.
     */
    private val readSidecar: (Path) -> String? = { p ->
        runCatching { java.nio.file.Files.readString(p) }.getOrNull()
    },
    private val loadState: (Long) -> LadderState?,
    private val saveState: (
        episodeId: Long,
        rung: String,
        outcome: String,
        attempts: Long,
        nextRetryAt: String?,
        upstreamDowns: Long,
    ) -> Unit,
) {
    private val logger = LoggerFactory.getLogger(SubtitleLadder::class.java)

    /** Carried across ticks to debounce Plex's mid-playback zero reports. */
    private val idleTicks = AtomicInteger(0)

    /** Global Whisper mutex — one transcription at a time, process-wide. */
    private val whisperSlot = Mutex()

    suspend fun sweep(): LadderReport {
        val report = LadderReport()

        val gate = evaluateGate()
        if (!gate.open) {
            report.skippedGate = 1
            report.gateReason = gate.reason
            logger.debug("sub-ladder: standing down - {}", gate.reason)
            return report
        }

        val retries = try { retryCandidates() } catch (e: CancellationException) { throw e } catch (e: Exception) {
            logger.warn("sub-ladder: retry lookup failed: {}", e.message)
            emptyList()
        }
        val batch = (retries + candidates()).distinctBy { it.episodeId }.take(maxPerSweep().coerceAtLeast(0))
        for (c in batch) {
            // Re-evaluated before EVERY candidate, not once per sweep. A
            // single R3 candidate runs for tens of minutes, so five of them
            // is a sweep spanning 03:00 -> 06:20; a gate decided at 03:00
            // says nothing about 03:10, and a stream starting then would
            // compete with hours of Whisper - the exact workload this gate
            // exists to keep off the CPU.
            //
            // This is also the mandatory pre-R3 check: the rung for a
            // candidate is only chosen inside runOne, so gating here gates
            // every rung, R3 included. An R3 run already in flight cannot be
            // preempted (neither the ffmpeg decode nor the Whisper call is
            // interruptible mid-episode), so the guarantee is "at most one
            // episode of Whisper overlaps a new stream", not zero.
            val g = evaluateGate()
            if (!g.open) {
                report.skippedGate++
                report.gateReason = g.reason
                report.gateAborted = true
                logger.info(
                    "sub-ladder: gate closed mid-sweep after {} candidate(s), dropping {} - {}",
                    report.considered, batch.size - report.considered, g.reason,
                )
                break
            }
            report.considered++
            try {
                when (runOne(c, report)) {
                    LadderOutcome.SATISFIED -> report.satisfied++
                    LadderOutcome.NO_SOURCE -> report.noSource++
                    LadderOutcome.UPSTREAM_DOWN -> report.upstreamDown++
                    LadderOutcome.UNREADABLE -> report.noSource++
                    LadderOutcome.BLOCKED_VARIANT -> {}
                }
            } catch (e: CancellationException) {
                // Shutdown. MUST propagate: CancellationException is an
                // Exception, so the catch below would otherwise swallow it
                // and the loop would carry on to the next candidate - making
                // a multi-hour sweep impossible to interrupt.
                throw e
            } catch (e: Exception) {
                // One candidate's DB hiccup (SQLite BUSY is realistic on
                // this box) must not abort the rest of the batch.
                logger.warn("sub-ladder: candidate {} failed unexpectedly: {}", c.episodeId, e.message)
                report.noSource++
            }
        }
        logger.info(
            "sub-ladder: considered={} satisfied={} extracted={} bazarr={} whisper={} noSource={} " +
                "upstreamDown={} gateAborted={}",
            report.considered, report.satisfied, report.extracted,
            report.bazarrTriggered, report.whispered, report.noSource, report.upstreamDown,
            report.gateAborted,
        )
        return report
    }

    /**
     * Evaluate the Plex/congestion gate and carry the debounce counter
     * into the next evaluation.
     *
     * Cheap by construction: [plexSessions] is one call to Plex and
     * [congested] one to Sonarr's command queue. Two requests per
     * candidate is nothing against tens of minutes of work per candidate.
     */
    private suspend fun evaluateGate(): LadderGate {
        val gate = decideLadderGate(
            plexSessions = try { plexSessions() } catch (_: Exception) { null },
            congested = try { congested() } catch (_: Exception) { false },
            idleTicks = idleTicks.get(),
            resumeAfterIdleTicks = resumeAfterIdleTicks(),
        )
        idleTicks.set(gate.idleTicks)
        return gate
    }

    /**
     * Climb one episode by exactly one rung and record the outcome.
     *
     * One rung per call on purpose: R2 is asynchronous inside Bazarr, so
     * the result only exists on a later sweep. Persisting `lastRung` is
     * what lets the next pass know Bazarr has already had its turn and
     * move on to Whisper.
     *
     * [report], when supplied by [sweep], is where rung counters get
     * attributed. It is passed as a plain parameter rather than kept as
     * shared mutable state, so concurrent on-demand calls (outside any
     * sweep) and overlapping sweeps can never misattribute each other's
     * counters.
     */
    /**
     * Walk the ladder for one episode until it either succeeds or runs
     * out of rungs, rather than advancing a single rung per call.
     *
     * [runOne] deliberately takes one step: the sweep wants to spread
     * work over many episodes, and a rung that failed gets a backoff
     * before the next is tried. The import path wants the opposite. A
     * freshly imported episode with no English track lands on R2, Bazarr
     * has nothing for a release that is hours old, and the run records
     * NO_SOURCE with a one-day backoff — and nothing ever comes back for
     * it, because the sweep orders candidates by the cached download
     * priority, which is P5 for anything already on disk, so it never
     * reaches R3. The episode simply never gets subtitles.
     *
     * Bounded by [MAX_RUNG_HOPS] and by the persisted rung: each call
     * records where it got to, so the next call's [nextRung] advances,
     * and R4_EXHAUSTED stops the walk. The bound is a backstop against a
     * rung that somehow fails to advance, not the normal exit.
     */
    suspend fun runUntilSettled(candidate: LadderCandidate, report: LadderReport? = null): LadderOutcome {
        var outcome = runOne(candidate, report)
        var hops = 0
        while (outcome == LadderOutcome.NO_SOURCE && hops++ < MAX_RUNG_HOPS) {
            val rung = loadState(candidate.episodeId)?.lastRung
            if (rung == Rung.R4_EXHAUSTED.name) break
            // Bazarr searches asynchronously: a successful trigger only
            // means "queued", which is why R2 records NO_SOURCE rather
            // than waiting. Falling straight through would spend ten
            // minutes of Whisper on an episode Bazarr is about to
            // deliver, so give it a moment and let the next hop re-read
            // the sidecars.
            if (rung == Rung.R2_BAZARR.name) awaitBazarr()
            outcome = runOne(candidate, report)
        }
        return outcome
    }

    suspend fun runOne(candidate: LadderCandidate, report: LadderReport? = null): LadderOutcome {
        // Loaded once up front (rather than again inside record()) since
        // both the bazarrAlreadyTried check and every record() call need
        // it: one DB read per candidate instead of two.
        val prior = loadState(candidate.episodeId)

        val file = candidate.videoPath
        val dir = file.parent ?: return record(candidate, Rung.R4_EXHAUSTED, LadderOutcome.UNREADABLE, prior)
        val base = baseNameOf(file)
        // Name first, then content. A file called <base>.en.srt is not
        // proof of a subtitle: Bazarr delivered a 45-byte signs-only
        // track for Re:Zero S02E10 — one cue reading "I Know Hell", the
        // episode title card — scored 87% and synced. Accepting it as
        // SATISFIED stopped the ladder for good and left Plex showing a
        // single line for a 24-minute episode. An implausible sidecar is
        // downgraded to NONE so the remaining rungs run and overwrite it.
        val named = classifySidecars(siblingNames(dir), base)
        val sidecar = when (named) {
            SidecarState.SATISFIED ->
                if (isPlausibleSubtitle(readSidecar(dir.resolve("$base.en.srt")).orEmpty())) {
                    SidecarState.SATISFIED
                } else {
                    SidecarState.NONE
                }
            // A variant blocks the expensive rungs because it means SOME
            // English exists. A 5-cue signs track is not English content,
            // and letting it block left Tower of God S02E22 stuck on
            // BLOCKED_VARIANT with nothing but "Episode 22" on screen.
            SidecarState.VARIANT_ONLY ->
                if (VARIANT_SUFFIXES.any { isPlausibleSubtitle(readSidecar(dir.resolve("$base$it")).orEmpty()) }) {
                    SidecarState.VARIANT_ONLY
                } else {
                    SidecarState.NONE
                }
            SidecarState.NONE -> SidecarState.NONE
        }

        if (sidecar == SidecarState.SATISFIED) {
            // A sidecar is not automatically the right one. When the
            // release carries its own English dialogue track, a
            // downloaded or Whisper sidecar is at best a copy of it and
            // at worst 10-60 s off (Bazarr's SubSync aligned against the
            // Forced signs track). R1_EMBEDDED marks a sidecar the ladder
            // extracted itself, so each episode is probed once, not every
            // sweep - and a failed replace is not retried in a loop.
            if (prior?.lastRung == Rung.R1_EMBEDDED.name) {
                return record(candidate, Rung.R1_EMBEDDED, LadderOutcome.SATISFIED, prior)
            }
            val replaced = try {
                replaceWithEmbedded(file)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("sub-ladder: replace failed for {}: {}", file, e.message)
                false
            }
            if (replaced == true) report?.let { it.extracted++ }
            // A sidecar the ladder made itself keeps its rung: that is the
            // only record that it is a translation or a Whisper transcript,
            // and the subtitle tier is read from it.
            val keep = prior?.lastRung?.takeIf { it == Rung.R2T_TRANSLATE.name || it == Rung.R3_WHISPER.name }
            val rung = when {
                replaced != null -> Rung.R1_EMBEDDED
                keep != null -> Rung.valueOf(keep)
                else -> Rung.R0_SATISFIED
            }
            return record(candidate, rung, LadderOutcome.SATISFIED, prior)
        }

        val embedded = try {
            hasEmbeddedEnglishText(file)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("sub-ladder: probe failed for {}: {}", file, e.message)
            return record(candidate, Rung.R1_EMBEDDED, LadderOutcome.UNREADABLE, prior)
        }

        val rung = nextRung(
            sidecar = sidecar,
            hasEmbeddedEnglishText = embedded,
            priority = candidate.priority,
            whisperMaxPriority = whisperMaxPriority(),
            whisperEnabled = whisperEnabled(),
            // R3 counts too: a Whisper run that hit an outage must retry
            // Whisper, not start over at Bazarr - from where the episode
            // fell to R4_EXHAUSTED and Whisper was never tried again.
            bazarrAlreadyTried = prior?.lastRung in BAZARR_DONE_RUNGS,
            // Compared on rung ORDER, not equality: an episode parked on
            // R2/R3/R4 has demonstrably already had its R1 turn, and an
            // equality check would let a file whose English track never
            // extracts drop back to R1 on the very next sweep and oscillate
            // R1 <-> R2 forever without ever reaching Whisper.
            r1AlreadyTried = reachedAtLeast(prior, Rung.R1_EMBEDDED),
            hasJapaneseText = translateEnabled() && prior?.lastRung in BAZARR_DONE_RUNGS &&
                !translateTried(prior) && probeJapanese(file),
            translateEnabled = translateEnabled(),
            translateAlreadyTried = translateTried(prior),
        )

        return when (rung) {
            Rung.R0_SATISFIED -> record(candidate, rung, LadderOutcome.SATISFIED, prior)

            Rung.R1_EMBEDDED -> {
                val ok = try {
                    extractEmbedded(file)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) { false }
                if (ok) report?.let { it.extracted++ }
                record(candidate, rung, if (ok) LadderOutcome.SATISFIED else LadderOutcome.NO_SOURCE, prior)
            }

            Rung.R2_BAZARR -> {
                val ok = try {
                    triggerBazarr(candidate.seriesId, candidate.episodeId)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) { false }
                if (ok) report?.let { it.bazarrTriggered++ }
                // Bazarr searches asynchronously: a successful trigger only
                // means "queued". The result, if any, is seen next sweep.
                record(candidate, rung, if (ok) LadderOutcome.NO_SOURCE else LadderOutcome.UPSTREAM_DOWN, prior)
            }

            Rung.R2T_TRANSLATE -> {
                val srt = try {
                    translateJapanese(file)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.warn("sub-ladder: translation failed for {}: {}", file, e.message)
                    null
                }
                if (srt.isNullOrBlank() || !isPlausibleSubtitle(srt)) {
                    record(candidate, rung, LadderOutcome.UPSTREAM_DOWN, prior)
                } else {
                    report?.let { it.translated++ }
                    writeSidecarOverImplausible(dir, base, srt)
                    record(candidate, rung, LadderOutcome.SATISFIED, prior)
                }
            }

            Rung.R3_WHISPER -> whisperSlot.withLock {
                val srt = try {
                    whisperTranslate(file, candidate.audioLang)
                } catch (e: CancellationException) {
                    // Shutdown must not be recorded as an upstream outage:
                    // that would persist a bogus row and, worse, make the
                    // cancellation invisible to the caller.
                    throw e
                } catch (e: Exception) {
                    logger.warn("sub-ladder: whisper failed for {}: {}", file, e.message)
                    null
                }
                if (srt.isNullOrBlank()) {
                    record(candidate, rung, LadderOutcome.UPSTREAM_DOWN, prior)
                } else {
                    report?.let { it.whispered++ }
                    // Either we wrote it, or Bazarr beat us to it mid-run.
                    // Both mean the episode now has its .en.srt.
                    writeSidecarOverImplausible(dir, base, srt)
                    record(candidate, rung, LadderOutcome.SATISFIED, prior)
                }
            }

            Rung.R4_EXHAUSTED -> {
                val outcome =
                    if (sidecar == SidecarState.VARIANT_ONLY) LadderOutcome.BLOCKED_VARIANT
                    else LadderOutcome.NO_SOURCE
                record(candidate, rung, outcome, prior)
            }
        }
    }

    /**
     * Write `<base>.en.srt`, but never over an existing one.
     *
     * Existence is re-checked immediately before the move, closing the
     * window where Bazarr lands a sidecar during a long Whisper run.
     * Returns false when we deliberately kept the existing file.
     */
    /**
     * Write Whisper's output unless a sidecar worth keeping is already
     * there.
     *
     * "Absent" was the wrong test. Re:Zero S02E10: the ladder rejected
     * Bazarr's 45-byte signs-only sidecar, ran Whisper for ten minutes,
     * then declined to write because a file existed — the very file it
     * had just rejected — and recorded SATISFIED. The episode kept its
     * title card, the CPU was spent for nothing, and the log said the
     * pipeline had succeeded.
     *
     * A plausible sidecar still wins: if Bazarr landed a real subtitle
     * mid-run, that is a better result than a machine translation and
     * must not be clobbered.
     */
    private fun writeSidecarOverImplausible(dir: Path, base: String, content: String): Boolean {
        val target = dir.resolve("$base.en.srt")
        if (Files.exists(target) && isPlausibleSubtitle(readSidecar(target).orEmpty())) return false
        // Unique tmp name: the deterministic one already races.
        val tmp = dir.resolve("$base.en.srt.${UUID.randomUUID()}.tmp")
        return try {
            Files.writeString(tmp, content)
            if (Files.exists(target) && isPlausibleSubtitle(readSidecar(target).orEmpty())) {
                Files.deleteIfExists(tmp)
                false
            } else {
                try {
                    Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (_: Exception) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
                }
                true
            }
        } catch (e: Exception) {
            logger.warn("sub-ladder: failed writing {}: {}", target, e.message)
            Files.deleteIfExists(tmp)
            false
        }
    }

    /**
     * Translation has had its turn: Whisper ran after it, or it ended in
     * something other than an outage, or its outages escalated (a bad key
     * or a dead backend must not hold Whisper back forever).
     */
    private fun translateTried(prior: LadderState?): Boolean = when (prior?.lastRung) {
        Rung.R3_WHISPER.name -> true
        Rung.R2T_TRANSLATE.name -> prior.upstreamDowns == 0L || upstreamDownExhausted(prior.upstreamDowns)
        else -> false
    }

    private suspend fun probeJapanese(file: Path): Boolean = try {
        hasJapaneseText(file)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    /** Has this episode already been at [rung] or beyond? */
    private fun reachedAtLeast(prior: LadderState?, rung: Rung): Boolean {
        val last = prior?.lastRung ?: return false
        val parsed = try { Rung.valueOf(last) } catch (_: IllegalArgumentException) { return false }
        return parsed.ordinal >= rung.ordinal
    }

    private fun record(c: LadderCandidate, rung: Rung, outcome: LadderOutcome, prior: LadderState?): LadderOutcome {
        val priorAttempts = prior?.attempts ?: 0L
        // Consecutive outage count; ANY other outcome resets it, so only a
        // sustained (no longer plausibly transient) outage escalates.
        val upstreamDowns =
            if (outcome == LadderOutcome.UPSTREAM_DOWN) (prior?.upstreamDowns ?: 0L) + 1 else 0L
        // Past the threshold the episode stops getting the flat 1-hour
        // outage retry and joins the normal backoff curve - which also
        // means it finally starts consuming attempts. Without this, a
        // misconfigured upstream (whisperUrl pointing at a container that
        // does not exist) churns every whisper-eligible episode through a
        // full ffmpeg audio decode every hour, forever, while the job
        // reports green and produces zero subtitles.
        val escalated = upstreamDownExhausted(upstreamDowns)
        val attempts =
            if (consumesAttempt(outcome) || escalated) priorAttempts + 1 else priorAttempts
        if (escalated) {
            logger.warn(
                "sub-ladder: episode {} has {} consecutive upstream failures at {} - " +
                    "escalating to the normal backoff curve (attempts={})",
                c.episodeId, upstreamDowns, rung.name, attempts,
            )
        }
        val nextRetryAt = if (escalated) isoPlus(backoffFor(attempts.toInt())) else when (outcome) {
            // NOT null: null means "due now" (ladderEpisodesDue selects
            // next_retry_at IS NULL OR next_retry_at <= ?), so a satisfied
            // episode would be re-selected, and re-confirmed, on every
            // single sweep, burning the whole per-sweep budget on episodes
            // that already have nothing to do. A week gives cheap
            // self-healing if the sidecar is later deleted or replaced.
            LadderOutcome.SATISFIED -> isoPlus(java.time.Duration.ofDays(7))
            // Retry an outage soon; it is our fault, not the file's.
            LadderOutcome.UPSTREAM_DOWN -> isoPlus(java.time.Duration.ofHours(1))
            // A variant sidecar blocks R2/R3 until someone resolves it by
            // hand; 28d is not a real retry cadence, just a cap on how
            // often we re-verify the variant is still there.
            LadderOutcome.BLOCKED_VARIANT -> isoPlus(java.time.Duration.ofDays(28))
            else -> isoPlus(backoffFor(attempts.toInt()))
        }
        saveState(c.episodeId, rung.name, outcome.name, attempts, nextRetryAt, upstreamDowns)
        return outcome
    }

    /**
     * Timestamps MUST be formatted with [Database.ISO_OFFSET], never
     * `OffsetDateTime.toString()`.
     *
     * `next_retry_at` is compared lexicographically in SQL
     * (`next_retry_at <= ?`), so the written format has to match what
     * every other writer and reader uses. The JDK prints `Z` for a zero
     * offset while `ISO_OFFSET` pins it to `+00:00`, and `'Z'` (0x5A)
     * sorts ABOVE `'+'` (0x2B) — a `Z`-formatted row would never compare
     * as due, and the episode would silently never be retried again.
     * `Database.ISO_OFFSET` exists precisely to avoid this.
     */
    private fun isoPlus(d: java.time.Duration): String =
        OffsetDateTime.now(ZoneOffset.UTC).plus(d).format(Database.ISO_OFFSET)

    private fun siblingNames(dir: Path): Set<String> = try {
        Files.list(dir).use { s -> s.map { it.fileName.toString() }.toList().toSet() }
    } catch (_: Exception) {
        emptySet()
    }

    private fun baseNameOf(file: Path): String {
        val n = file.fileName.toString()
        val dot = n.lastIndexOf('.')
        return if (dot > 0) n.substring(0, dot) else n
    }
}
