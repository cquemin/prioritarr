package org.yoshiz.app.prioritarr.backend.orchestration

import org.slf4j.LoggerFactory

private val sqcLogger = LoggerFactory.getLogger("SearchQueueControl")

/**
 * Backfill search command types — cancellable. EpisodeSearch (P1/P2) is deliberately excluded.
 * Names must match what Sonarr reports: prioritarr's cutoff sweep sends
 * `CutoffUnmetEpisodeSearch` (see SonarrClient.triggerCutoffSearch); the
 * previous `CutoffUnmetSearch` matched nothing, so cutoff searches were
 * never cancelled and never counted towards congestion.
 */
val BACKFILL_SEARCH_COMMANDS = setOf("SeriesSearch", "SeasonSearch", "CutoffUnmetEpisodeSearch", "MissingEpisodeSearch")

/** All search command types — counted for congestion. */
val ALL_SEARCH_COMMANDS = BACKFILL_SEARCH_COMMANDS + "EpisodeSearch"

private val ACTIVE_STATUSES = setOf("queued", "started")

/**
 * Sonarr runs 3 commands at once. Backfill may hold at most this many
 * (queued + running) so one slot always stays free for P1 EpisodeSearch
 * and RssSync. On 2026-09-23 three backfill searches (a 13 h Doraemon
 * SeriesSearch among them) held every slot; the P1 searches and an
 * RssSync queued at 03:04 never started.
 */
const val MAX_CONCURRENT_BACKFILL = 2

/** Active (queued/started) search commands of any type — the congestion signal. */
fun pendingSearchCount(commands: List<SonarrCommand>): Int =
    commands.count { it.name in ALL_SEARCH_COMMANDS && it.status in ACTIVE_STATUSES }

/** Active (queued/started) backfill searches. */
fun activeBackfillCount(commands: List<SonarrCommand>): Int =
    commands.count { it.name in BACKFILL_SEARCH_COMMANDS && it.status in ACTIVE_STATUSES }

/**
 * Ids of *queued* backfill searches. Never an EpisodeSearch, and never a
 * running one: Sonarr answers 409 to cancelling a started command, so
 * those can only be waited out.
 */
fun cancellableBackfillSearchIds(commands: List<SonarrCommand>): List<Long> =
    commands.filter { it.name in BACKFILL_SEARCH_COMMANDS && it.status == "queued" }.map { it.id }

/**
 * Reads Sonarr's command queue to throttle/preempt backfill searches.
 * Seam-injected (no HTTP) so it is unit-testable. Fails safe: a command-poll
 * error reports not-congested and cancels nothing, so sweeps proceed as before.
 */
class SearchQueueControl(
    private val getCommands: suspend () -> List<SonarrCommand>,
    private val cancelCommand: suspend (Long) -> Unit,
    private val threshold: () -> Int,
    private val dryRun: () -> Boolean,
    private val maxConcurrentBackfill: () -> Int = { MAX_CONCURRENT_BACKFILL },
) {
    suspend fun isCongested(): Boolean = try {
        pendingSearchCount(getCommands()) >= threshold()
    } catch (e: Exception) {
        sqcLogger.warn("isCongested: command poll failed, treating as uncongested: {}", e.message)
        false
    }

    /**
     * True when another backfill search may be queued without taking
     * Sonarr's last free slot. Checked before *each* backfill search, not
     * once per sweep — a sweep fires several in a row. Fails open like
     * [isCongested].
     */
    suspend fun backfillSlotFree(): Boolean = try {
        activeBackfillCount(getCommands()) < maxConcurrentBackfill()
    } catch (e: Exception) {
        sqcLogger.warn("backfillSlotFree: command poll failed, treating as free: {}", e.message)
        true
    }

    /** Cancel queued backfill searches (never EpisodeSearch). Returns the count targeted. */
    suspend fun cancelBackfill(): Int {
        val commands = try {
            getCommands()
        } catch (e: Exception) {
            sqcLogger.warn("cancelBackfill: command poll failed: {}", e.message)
            return 0
        }
        val running = commands.filter { it.name in BACKFILL_SEARCH_COMMANDS && it.status == "started" }
        if (running.isNotEmpty()) {
            sqcLogger.info(
                "sonarr search control: {} backfill searches already running, Sonarr can't cancel those: {}",
                running.size, running.map { it.id },
            )
        }
        val ids = cancellableBackfillSearchIds(commands)
        if (ids.isEmpty()) return 0
        if (dryRun()) {
            sqcLogger.info("sonarr search control: would cancel {} backfill searches {} [DRY RUN]", ids.size, ids)
        } else {
            sqcLogger.info("sonarr search control: cancelling {} backfill searches {} to prioritise P1/P2", ids.size, ids)
            ids.forEach { runCatching { cancelCommand(it) }.onFailure { e -> sqcLogger.warn("cancel {} failed: {}", it, e.message) } }
        }
        return ids.size
    }
}
