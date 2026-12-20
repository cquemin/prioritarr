package org.yoshiz.app.prioritarr.backend.database

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.Json
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.temporal.ChronoField.NANO_OF_SECOND
import java.time.temporal.ChronoUnit

/**
 * Typed wrapper around the SQLDelight-generated [Db]/[SchemaQueries]
 * layer. The split keeps the queries colocated with the Kotlin helpers
 * that call them and hides the sqldelight machinery from the rest of
 * the app.
 */
class Database(dbPath: String) {

    private val driver = JdbcSqliteDriver("jdbc:sqlite:$dbPath")
    private val db: Db

    init {
        Db.Schema.create(driver)
        db = Db(driver)
        ensureLegacyColumns()
        // One-time migration of p1p2_search_attempts → priority_episode_attempts.
        // Idempotent: INSERT OR IGNORE no-ops if rows already exist with the
        // same (priority_band, episode_id) primary key. Wrapped in try/catch
        // because p1p2_search_attempts may not exist on fresh installs.
        try {
            q.migrateLegacyP1P2Attempts()
        } catch (e: Exception) {
            // Only "no such table" is expected (fresh installs without the legacy
            // table). Re-throw anything else — disk-full, schema mismatch, etc.
            // should not be silently swallowed at boot.
            if (e.message?.contains("no such table", ignoreCase = true) != true) throw e
        }
    }

    /**
     * For databases created before season_number existed on
     * managed_downloads. SQLDelight's CREATE TABLE IF NOT EXISTS won't
     * add new columns to existing tables; we issue an idempotent ALTER
     * here and swallow the "duplicate column" error so this is safe to
     * run on every startup.
     */
    private fun ensureLegacyColumns() {
        try {
            driver.execute(
                null,
                "ALTER TABLE subtitle_ladder_state ADD COLUMN upstream_down_streak INTEGER NOT NULL DEFAULT 0",
                0,
            )
        } catch (e: Exception) {
            if (e.message?.contains("duplicate column", ignoreCase = true) != true) throw e
        }
        try {
            driver.execute(null, "ALTER TABLE managed_downloads ADD COLUMN season_number INTEGER", 0)
        } catch (e: Exception) {
            // SQLite emits "duplicate column name" for the second run.
            // Any other error is surfaced via SQLDelight's normal path on first read.
            if (e.message?.contains("duplicate column", ignoreCase = true) != true) throw e
        }
    }

    /** The underlying generated queries — exposed for advanced callers (mapping cache warm-up, tests). */
    val q: SchemaQueries get() = db.schemaQueries

    // ------------------------------------------------------------------
    // series_priority_cache
    // ------------------------------------------------------------------

    fun upsertPriorityCache(
        seriesId: Long,
        priority: Long,
        watchPct: Double?,
        daysSinceWatch: Long?,
        unwatchedPending: Long?,
        computedAt: String,
        expiresAt: String,
        reason: String?,
    ) {
        q.upsertPriorityCache(
            series_id = seriesId,
            priority = priority,
            watch_pct = watchPct,
            days_since_watch = daysSinceWatch,
            unwatched_pending = unwatchedPending,
            computed_at = computedAt,
            expires_at = expiresAt,
            reason = reason,
        )
    }

    fun getPriorityCache(seriesId: Long): Series_priority_cache? =
        q.selectPriorityCache(seriesId).executeAsOneOrNull()

    fun invalidatePriorityCache(seriesId: Long) {
        q.invalidatePriorityCache(seriesId)
    }

    // ------------------------------------------------------------------
    // trakt_id_cache
    // ------------------------------------------------------------------

    /** Returns the row, or null when this tvdb id has never been resolved. */
    fun getTraktIdCache(tvdbId: Long): Trakt_id_cache? =
        q.selectTraktIdCache(tvdbId).executeAsOneOrNull()

    fun upsertTraktIdCache(tvdbId: Long, traktId: Long?) {
        q.upsertTraktIdCache(
            tvdb_id = tvdbId,
            trakt_id = traktId,
            updated_at = nowIsoOffset(),
        )
    }

    // ------------------------------------------------------------------
    // subtitle_ladder_state
    // ------------------------------------------------------------------

    fun getLadderState(episodeId: Long): Subtitle_ladder_state? =
        q.selectLadderState(episodeId).executeAsOneOrNull()

    fun upsertLadderState(
        episodeId: Long,
        lastRung: String,
        outcome: String,
        attempts: Long,
        nextRetryAt: String?,
        upstreamDownStreak: Long = 0,
    ) {
        val now = nowIsoOffset()
        q.upsertLadderState(
            episode_id = episodeId,
            last_rung = lastRung,
            outcome = outcome,
            attempts = attempts,
            last_attempt_at = now,
            next_retry_at = nextRetryAt,
            updated_at = now,
            upstream_down_streak = upstreamDownStreak,
        )
    }

    fun ladderEpisodesDue(now: String, limit: Long): List<Subtitle_ladder_state> =
        q.ladderEpisodesDue(now, limit).executeAsList()

    // ------------------------------------------------------------------
    // subtitle_quality
    // ------------------------------------------------------------------

    fun getSubtitleQuality(episodeId: Long): Subtitle_quality? =
        q.selectSubtitleQuality(episodeId).executeAsOneOrNull()

    fun subtitleQualityForSeries(seriesId: Long): List<Subtitle_quality> =
        q.selectSubtitleQualityForSeries(seriesId).executeAsList()

    fun subtitleQualityByStatus(status: String): List<Subtitle_quality> =
        q.selectSubtitleQualityByStatus(status).executeAsList()

    fun subtitleQualityInTiers(tiers: Collection<String>): List<Subtitle_quality> =
        if (tiers.isEmpty()) emptyList() else q.selectSubtitleQualityBelow(tiers).executeAsList()

    fun subtitleQualityCounts(): List<org.yoshiz.app.prioritarr.backend.database.CountSubtitleQualityByTier> =
        q.countSubtitleQualityByTier().executeAsList()

    fun upsertSubtitleQuality(r: Subtitle_quality) {
        q.upsertSubtitleQuality(
            episode_id = r.episode_id, series_id = r.series_id, episode_file_id = r.episode_file_id,
            tier = r.tier, checked_at = r.checked_at, status = r.status, search_attempts = r.search_attempts,
            next_search_at = r.next_search_at, pending_title = r.pending_title,
            pending_download_id = r.pending_download_id, pending_since = r.pending_since,
            pending_from_tier = r.pending_from_tier, pending_from_file_id = r.pending_from_file_id,
            tried_titles = r.tried_titles, last_detail = r.last_detail, priority = r.priority,
            updated_at = nowIsoOffset(),
        )
    }

    // ------------------------------------------------------------------
    // managed_downloads
    // ------------------------------------------------------------------

    fun upsertManagedDownload(
        client: String,
        clientId: String,
        seriesId: Long,
        episodeIds: List<Long>,
        initialPriority: Long,
        currentPriority: Long,
        pausedByUs: Boolean,
        firstSeenAt: String,
        lastReconciledAt: String,
    ) {
        q.upsertManagedDownload(
            client = client,
            client_id = clientId,
            series_id = seriesId,
            episode_ids = Json.encodeToString(ListSerializer(Long.serializer()), episodeIds),
            initial_priority = initialPriority,
            current_priority = currentPriority,
            paused_by_us = if (pausedByUs) 1L else 0L,
            first_seen_at = firstSeenAt,
            last_reconciled_at = lastReconciledAt,
        )
    }

    fun getManagedDownload(client: String, clientId: String): Managed_downloads? =
        q.selectManagedDownload(client, clientId).executeAsOneOrNull()

    fun listManagedDownloads(client: String? = null): List<Managed_downloads> =
        if (client == null) q.listManagedDownloads().executeAsList()
        else q.listManagedDownloadsByClient(client).executeAsList()

    fun deleteManagedDownload(client: String, clientId: String) {
        q.deleteManagedDownload(client, clientId)
    }

    fun setManagedSeasonNumber(client: String, clientId: String, seasonNumber: Int?) {
        q.setManagedSeasonNumber(seasonNumber?.toLong(), client, clientId)
    }

    // ------------------------------------------------------------------
    // p5_sweep_attempts
    // ------------------------------------------------------------------

    /**
     * In-memory shape returned by [listP5Attempts] / [getP5Attempt] —
     * a thin alias over the generated row class so callers don't have
     * to depend on SQLDelight types. Times are epoch seconds (matching
     * the column type).
     */
    data class P5SweepAttempt(
        val seriesId: Long,
        val seasonNumber: Int,
        val lastAttemptedAt: Long,
        val lastMissingCount: Int?,
        val consecutiveEmptyAttempts: Int,
    )

    fun upsertP5Attempt(
        seriesId: Long,
        seasonNumber: Int,
        lastAttemptedAt: Long,
        lastMissingCount: Int?,
        consecutiveEmptyAttempts: Int,
    ) {
        q.upsertP5Attempt(
            series_id = seriesId,
            season_number = seasonNumber.toLong(),
            last_attempted_at = lastAttemptedAt,
            last_missing_count = lastMissingCount?.toLong(),
            consecutive_empty_attempts = consecutiveEmptyAttempts.toLong(),
        )
    }

    fun getP5Attempt(seriesId: Long, seasonNumber: Int): P5SweepAttempt? =
        q.selectP5Attempt(seriesId, seasonNumber.toLong())
            .executeAsOneOrNull()
            ?.let { row ->
                P5SweepAttempt(
                    seriesId = row.series_id,
                    seasonNumber = row.season_number.toInt(),
                    lastAttemptedAt = row.last_attempted_at,
                    lastMissingCount = row.last_missing_count?.toInt(),
                    consecutiveEmptyAttempts = row.consecutive_empty_attempts.toInt(),
                )
            }

    fun listP5Attempts(): List<P5SweepAttempt> =
        q.listP5Attempts().executeAsList().map { row ->
            P5SweepAttempt(
                seriesId = row.series_id,
                seasonNumber = row.season_number.toInt(),
                lastAttemptedAt = row.last_attempted_at,
                lastMissingCount = row.last_missing_count?.toInt(),
                consecutiveEmptyAttempts = row.consecutive_empty_attempts.toInt(),
            )
        }

    fun listP5AttemptsForSeries(seriesId: Long): List<P5SweepAttempt> =
        q.listP5AttemptsForSeries(seriesId).executeAsList().map { row ->
            P5SweepAttempt(
                seriesId = row.series_id,
                seasonNumber = row.season_number.toInt(),
                lastAttemptedAt = row.last_attempted_at,
                lastMissingCount = row.last_missing_count?.toInt(),
                consecutiveEmptyAttempts = row.consecutive_empty_attempts.toInt(),
            )
        }

    fun deleteP5AttemptsForSeries(seriesId: Long) {
        q.deleteP5AttemptsForSeries(seriesId)
    }

    // ------------------------------------------------------------------
    // p1p2_search_attempts
    // ------------------------------------------------------------------

    fun upsertP1P2Attempt(episodeId: Long, lastAttemptedAt: Long) {
        q.upsertP1P2Attempt(
            episode_id = episodeId,
            last_attempted_at = lastAttemptedAt,
        )
    }

    // ------------------------------------------------------------------
    // priority_episode_attempts
    // ------------------------------------------------------------------

    fun upsertPriorityAttempt(band: String, episodeId: Long, lastAttemptedAt: Long) {
        q.upsertPriorityAttempt(
            priority_band = band,
            episode_id = episodeId,
            last_attempted_at = lastAttemptedAt,
        )
    }

    fun listPriorityAttemptedSince(band: String, thresholdEpochSeconds: Long): List<Long> =
        q.listPriorityAttemptedSince(band, thresholdEpochSeconds).executeAsList()

    fun getPriorityAttemptCount(band: String, episodeId: Long): Int? =
        q.getPriorityAttemptCount(band, episodeId).executeAsOneOrNull()?.toInt()

    fun clearPriorityAttempt(band: String, episodeId: Long) {
        q.clearPriorityAttempt(band, episodeId)
    }

    fun deleteAllPriorityEpisodeAttempts() {
        q.deleteAllPriorityEpisodeAttempts()
    }

    // ------------------------------------------------------------------
    // webhook_dedupe
    // ------------------------------------------------------------------

    /**
     * Insert [eventKey] with [receivedAt]. Returns `true` if the row was
     * new, `false` if it was already present (dedupe hit). Matches the
     * semantics as the /webhooks dedupe path: new insert → `true`,
     * duplicate (already seen) → `false`.
     *
     * The `changes()` read must happen inside the same transaction as
     * the INSERT OR IGNORE, otherwise autoCommit resets the counter
     * before we can read it.
     */
    fun tryInsertDedupe(eventKey: String, receivedAt: String): Boolean =
        db.transactionWithResult {
            q.tryInsertDedupe(eventKey, receivedAt)
            q.dedupeChanges().executeAsOne() > 0
        }

    // ------------------------------------------------------------------
    // audit_log
    // ------------------------------------------------------------------

    fun appendAudit(
        action: String,
        seriesId: Long? = null,
        client: String? = null,
        clientId: String? = null,
        details: JsonElement? = null,
    ) {
        val ts = nowIsoOffset()
        val detailsJson = details?.let { Json.encodeToString(JsonElement.serializer(), it) }
        q.appendAudit(
            ts = ts,
            action = action,
            series_id = seriesId,
            client = client,
            client_id = clientId,
            details = detailsJson,
        )
    }

    /** List audit entries with optional filters, newest first. */
    fun listAudit(
        seriesId: Long? = null,
        action: String? = null,
        since: String? = null,
        limit: Long = 10_000,
    ): List<org.yoshiz.app.prioritarr.backend.schemas.AuditEntry> =
        // Index-friendly path for the series detail page (see Schema.sq).
        (if (seriesId != null && action == null) q.listAuditForSeries(seriesId, since, limit)
        else q.listAuditFiltered(seriesId, action, since, limit))
            .executeAsList()
            .map { row ->
                org.yoshiz.app.prioritarr.backend.schemas.AuditEntry(
                    id = row.id,
                    ts = row.ts,
                    action = row.action,
                    seriesId = row.series_id,
                    client = row.client,
                    clientId = row.client_id,
                    details = row.details?.let { Json.parseToJsonElement(it) },
                )
            }

    // ------------------------------------------------------------------
    // heartbeat
    // ------------------------------------------------------------------

    fun updateHeartbeat() {
        q.upsertHeartbeat(nowIsoOffset())
    }

    fun getHeartbeat(): String? = q.selectHeartbeat().executeAsOneOrNull()

    // ------------------------------------------------------------------
    // priority_thresholds_overrides
    // ------------------------------------------------------------------

    /** Read the JSON-blob override row. Null when no override has been written. */
    fun getThresholdsOverride(): String? =
        q.selectThresholdsOverride().executeAsOneOrNull()?.payload

    fun setThresholdsOverride(payload: String) {
        q.upsertThresholdsOverride(payload, nowIsoOffset())
    }

    fun clearThresholdsOverride() {
        q.deleteThresholdsOverride()
    }

    // ------------------------------------------------------------------
    // app_settings_overrides
    // ------------------------------------------------------------------

    fun getSettingsOverride(): String? =
        q.selectSettingsOverride().executeAsOneOrNull()?.payload

    fun setSettingsOverride(payload: String) {
        q.upsertSettingsOverride(payload, nowIsoOffset())
    }

    fun clearSettingsOverride() {
        q.deleteSettingsOverride()
    }

    // ------------------------------------------------------------------
    // job_runs
    // ------------------------------------------------------------------

    /**
     * Record a single scheduler tick. Always pair the started_at and
     * finished_at from the same wall-clock so duration_ms doesn't
     * drift across timezones. Trims the history for this job to
     * `keep` most recent rows in the same transaction.
     */
    fun recordJobRun(
        jobId: String,
        startedAt: java.time.Instant,
        finishedAt: java.time.Instant,
        status: String,
        summary: String? = null,
        errorMessage: String? = null,
        keep: Long = 50,
    ) {
        val durationMs = java.time.Duration.between(startedAt, finishedAt).toMillis()
        q.transaction {
            q.insertJobRun(
                job_id = jobId,
                started_at = startedAt.toString(),
                finished_at = finishedAt.toString(),
                status = status,
                duration_ms = durationMs,
                summary = summary,
                error_message = errorMessage,
            )
            q.trimJobRuns(job_id = jobId, keep = keep)
        }
    }

    fun listLatestJobRuns() = q.listLatestJobRuns().executeAsList()
    fun selectLatestJobRun(jobId: String) = q.selectLatestJobRun(jobId).executeAsOneOrNull()
    fun selectRecentJobRuns(jobId: String, limit: Long = 10L) =
        q.selectRecentJobRuns(jobId, limit).executeAsList()

    // ------------------------------------------------------------------
    // app_bandwidth_overrides
    // ------------------------------------------------------------------

    fun getBandwidthOverride(): String? =
        q.selectBandwidthOverride().executeAsOneOrNull()?.payload

    fun setBandwidthOverride(payload: String) {
        q.upsertBandwidthOverride(payload, nowIsoOffset())
    }

    fun clearBandwidthOverride() {
        q.deleteBandwidthOverride()
    }

    // ------------------------------------------------------------------
    // app_p5_ratchet_overrides
    // ------------------------------------------------------------------

    fun getP5RatchetOverride(): String? =
        q.selectP5RatchetOverride().executeAsOneOrNull()

    fun setP5RatchetOverride(payload: String) {
        q.upsertP5RatchetOverride(payload, nowIsoOffset())
    }

    fun clearP5RatchetOverride() {
        q.deleteP5RatchetOverride()
    }

    // ------------------------------------------------------------------
    // app_new_arrival_overrides
    // ------------------------------------------------------------------

    fun getNewArrivalOverride(): String? =
        q.selectNewArrivalOverride().executeAsOneOrNull()

    fun setNewArrivalOverride(payload: String) {
        q.upsertNewArrivalOverride(payload, nowIsoOffset())
    }

    fun clearNewArrivalOverride() {
        q.deleteNewArrivalOverride()
    }

    // ------------------------------------------------------------------
    // provider_health
    // ------------------------------------------------------------------

    /**
     * Persist the latest probe result for a single upstream. When
     * [status] is `"ok"`, [lastOk] is bumped; on non-ok results pass
     * `lastOk = null` so the SQL COALESCE preserves the previous good
     * timestamp (banner can show "last seen healthy" alongside the
     * current failure).
     */
    fun upsertProviderHealth(
        provider: String,
        status: String,
        lastOk: String?,
        lastCheck: String,
        detail: String?,
    ) {
        q.upsertProviderHealth(
            provider = provider,
            status = status,
            last_ok = lastOk,
            last_check = lastCheck,
            detail = detail?.take(500),
        )
    }

    fun listProviderHealth() = q.listProviderHealth().executeAsList()

    // ------------------------------------------------------------------
    // prune
    // ------------------------------------------------------------------

    /** Test-mode only: truncate every mutable table in one transaction. */
    fun resetAllState() {
        db.transaction {
            q.deleteAllManagedDownloads()
            q.deleteAllP5SweepAttempts()
            q.deleteAllPriorityEpisodeAttempts()
            q.deleteAllWebhookDedupe()
            q.deleteAllAuditLog()
            q.deleteAllSeriesPriorityCache()
            q.deleteAllHeartbeat()
        }
    }

    fun prune(dedupeHours: Long = 24, retentionDays: Long = 90) {
        val now = OffsetDateTime.now(ZoneOffset.UTC)
        val dedupeCutoff = now.minus(dedupeHours, ChronoUnit.HOURS).format(ISO_OFFSET)
        val auditCutoff = now.minus(retentionDays, ChronoUnit.DAYS).format(ISO_OFFSET)
        q.pruneDedupe(dedupeCutoff)
        q.pruneAudit(auditCutoff)
    }

    companion object {
        /** Priority bands used as the `priority_band` column value in priority_episode_attempts. */
        const val BAND_P1P2 = "p1p2"
        const val BAND_P3P4 = "p3p4"
        const val BAND_P1_FAST = "p1_fast"

        /**
         * ISO 8601 with explicit '+00:00' offset (NOT 'Z') — matches
         * the historical Python `datetime.now(timezone.utc).isoformat()`
         * format. The contract-test regex `\+\d{2}:\d{2}$` still
         * enforces the explicit offset, which is why we don't use
         * [DateTimeFormatter.ISO_OFFSET_DATE_TIME] (it prints `Z`).
         *
         * Can't use [DateTimeFormatter.ISO_OFFSET_DATE_TIME] directly
         * because the JDK prints `Z` for zero offset. We build a custom
         * formatter that pins the zero-offset rendering to `+00:00`.
         */
        val ISO_OFFSET: DateTimeFormatter = DateTimeFormatterBuilder()
            .append(DateTimeFormatter.ISO_LOCAL_DATE)
            .appendLiteral('T')
            .append(DateTimeFormatter.ofPattern("HH:mm:ss"))
            .appendFraction(NANO_OF_SECOND, 6, 6, true)
            .appendOffset("+HH:MM", "+00:00")
            .toFormatter()

        fun nowIsoOffset(): String =
            OffsetDateTime.now(ZoneOffset.UTC).format(ISO_OFFSET)
    }
}
