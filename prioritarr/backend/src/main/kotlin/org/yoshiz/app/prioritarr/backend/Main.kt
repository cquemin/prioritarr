package org.yoshiz.app.prioritarr.backend

import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.yoshiz.app.prioritarr.backend.app.AppState
import org.yoshiz.app.prioritarr.backend.app.prioritarrModule
import org.yoshiz.app.prioritarr.backend.app.subtitleLadderRoutes
import org.yoshiz.app.prioritarr.backend.events.EventBus
import org.yoshiz.app.prioritarr.backend.clients.QBitClient
import org.yoshiz.app.prioritarr.backend.clients.SABClient
import org.yoshiz.app.prioritarr.backend.clients.SonarrClient
import org.yoshiz.app.prioritarr.backend.clients.TautulliClient
import org.yoshiz.app.prioritarr.backend.config.loadSettingsFromEnv
import org.yoshiz.app.prioritarr.backend.database.Database
import org.yoshiz.app.prioritarr.backend.http.defaultJsonClient
import org.yoshiz.app.prioritarr.backend.http.qbitClient
import org.yoshiz.app.prioritarr.backend.http.xmlClient
import org.yoshiz.app.prioritarr.backend.mapping.Hydrate
import org.yoshiz.app.prioritarr.backend.mapping.MappingCache
import org.yoshiz.app.prioritarr.backend.mapping.SqliteMappingCache
import org.yoshiz.app.prioritarr.backend.mapping.MappingState
import org.yoshiz.app.prioritarr.backend.mapping.hydrate
import org.yoshiz.app.prioritarr.backend.priority.PriorityService
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime

private val logger = LoggerFactory.getLogger("org.yoshiz.app.prioritarr.backend.Main")

/**
 * Read the latest editable settings override from DB, fall back to an
 * empty patch if missing or unparseable. Used by the Trakt token
 * refresh path so it sees the freshest refresh_token even when the
 * boot-time [Settings] snapshot is stale.
 */
internal fun readEditableOverride(
    db: org.yoshiz.app.prioritarr.backend.database.Database,
): org.yoshiz.app.prioritarr.backend.config.EditableSettings =
    db.getSettingsOverride()?.let { raw ->
        try {
            kotlinx.serialization.json.Json.decodeFromString(
                org.yoshiz.app.prioritarr.backend.config.EditableSettings.serializer(),
                raw,
            )
        } catch (_: Exception) { null }
    } ?: org.yoshiz.app.prioritarr.backend.config.EditableSettings()

/**
 * Snapshot the *currently effective* settings — boot-time baseline
 * with the latest DB override applied. Schedulers call this each tick
 * so cadence + feature-flag changes propagate without restart.
 *
 * Cheap: one DB read + a data-class copy. The DB query has its own
 * SQLDelight prepared statement; we'd need to be deep into the
 * thousands-of-ticks/sec range before it mattered.
 */
internal fun liveSettings(
    db: org.yoshiz.app.prioritarr.backend.database.Database,
    baseline: org.yoshiz.app.prioritarr.backend.config.Settings,
): org.yoshiz.app.prioritarr.backend.config.Settings =
    org.yoshiz.app.prioritarr.backend.config.applySettingsOverride(baseline, readEditableOverride(db))

// `JobOutcome` and the per-tick `trackJob` wrapper used to live here.
// They're now provided by the [scheduler.Scheduler], which calls
// `db.recordJobRun(...)` directly after each launched job finishes.

/**
 * Mint a fresh Trakt access_token from the stored refresh_token,
 * persist the new tokens, and return the new access_token. Returns
 * null when no refresh_token is available or Trakt rejected the
 * refresh — caller should propagate the original auth failure.
 *
 * Persistence happens via the standard settings-override path so a
 * subsequent container restart picks up the same tokens. The running
 * TraktClient also gets a hot-swap via [TraktClient.updateAccessToken]
 * (the on-401 callback variant assigns directly inside the client).
 */
/**
 * Wipe stored Trakt tokens (access + refresh + expiry). Used when
 * Trakt rejects the refresh_token as invalid/expired — the resulting
 * "no tokens" state is identical to first-time setup, so the UI's
 * "Connect Trakt" affordance reappears automatically and the user
 * runs through the device-code flow again. Keeps client_id/secret.
 */
private fun wipeTraktTokens(db: org.yoshiz.app.prioritarr.backend.database.Database) {
    val current = readEditableOverride(db)
    val cleared = current.copy(
        traktAccessToken = "",
        traktRefreshToken = "",
        traktTokenExpiresAt = "",
        traktTokenIssuedAt = "",
    )
    db.setSettingsOverride(
        kotlinx.serialization.json.Json.encodeToString(
            org.yoshiz.app.prioritarr.backend.config.EditableSettings.serializer(),
            cleared,
        ),
    )
}

internal suspend fun refreshTraktTokensFromDb(
    db: org.yoshiz.app.prioritarr.backend.database.Database,
    baseline: org.yoshiz.app.prioritarr.backend.config.Settings,
    oauth: org.yoshiz.app.prioritarr.backend.clients.TraktOAuth,
): String? {
    val current = readEditableOverride(db)
    val refreshToken = current.traktRefreshToken?.takeIf { it.isNotBlank() }
        ?: baseline.traktRefreshToken?.takeIf { it.isNotBlank() }
    if (refreshToken == null) {
        logger.warn("trakt-refresh: no refresh_token stored — cannot auto-refresh")
        return null
    }
    val tokens = try {
        oauth.refresh(refreshToken)
    } catch (e: io.ktor.client.plugins.ClientRequestException) {
        // 4xx from /oauth/token = refresh_token is invalid or revoked
        // (typical after >90 days idle, manual revoke at trakt.tv, or
        // app credentials rotated). Wipe so the UI flips back to the
        // "Connect Trakt" affordance — same state as a fresh user.
        logger.warn("trakt-refresh: refresh_token rejected ({}); wiping stored tokens", e.response.status)
        wipeTraktTokens(db)
        return null
    } catch (e: Exception) {
        // 5xx or network error — keep tokens, retry next tick.
        logger.warn("trakt-refresh: transient failure, will retry: {}", e.message)
        return null
    }
    val newAccess = (tokens["access_token"] as? kotlinx.serialization.json.JsonPrimitive)?.content
    if (newAccess.isNullOrBlank()) {
        logger.warn("trakt-refresh: response missing access_token")
        return null
    }
    val newRefresh = (tokens["refresh_token"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: refreshToken
    val expiresIn = (tokens["expires_in"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull() ?: 0L
    val createdAt = (tokens["created_at"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull()
    val issuedAt = (createdAt?.let { Instant.ofEpochSecond(it) } ?: Instant.now())
    val expiresAt = issuedAt.plusSeconds(expiresIn).toString()
    val merged = current.copy(
        traktAccessToken = newAccess,
        traktRefreshToken = newRefresh,
        traktTokenExpiresAt = expiresAt,
        traktTokenIssuedAt = issuedAt.toString(),
    )
    db.setSettingsOverride(
        kotlinx.serialization.json.Json.encodeToString(
            org.yoshiz.app.prioritarr.backend.config.EditableSettings.serializer(),
            merged,
        ),
    )
    logger.info("trakt-refresh: token refreshed; new expiry={}", expiresAt)
    return newAccess
}

fun main() {
    val baseSettings = loadSettingsFromEnv()
    val db = Database("/config/state.db")

    // Apply persisted DB overrides on top of the env-loaded baseline.
    // Edits made via the Settings UI persist here and only take effect
    // at boot — clients are constructed once and held in AppState.
    val settings = run {
        val raw = db.getSettingsOverride() ?: return@run baseSettings
        try {
            val patch = kotlinx.serialization.json.Json.decodeFromString(
                org.yoshiz.app.prioritarr.backend.config.EditableSettings.serializer(),
                raw,
            )
            org.yoshiz.app.prioritarr.backend.config.applySettingsOverride(baseSettings, patch)
        } catch (e: Exception) {
            logger.warn("settings override unparseable: {}; using env baseline", e.message)
            baseSettings
        }
    }
    logger.info("prioritarr (kotlin) starting (dry_run={}, test_mode={})", settings.dryRun, settings.testMode)
    logger.info(
        "prioritarr {} ({}, built {})",
        org.yoshiz.app.prioritarr.backend.app.BuildInfo.version,
        org.yoshiz.app.prioritarr.backend.app.BuildInfo.gitSha,
        org.yoshiz.app.prioritarr.backend.app.BuildInfo.buildTime,
    )

    val sonarrHttp = defaultJsonClient()
    val tautulliHttp = defaultJsonClient()
    val plexHttp = xmlClient()
    val qbitHttp = qbitClient()
    val sabHttp = defaultJsonClient()
    val traktHttp = defaultJsonClient()
    // Tiny dedicated HTTP client for health probes — short timeouts so a
    // hung upstream can't stall a scheduler tick the way a 120s default
    // probe would. Closing handled via AppState.httpClients ownership.
    val healthHttp = defaultJsonClient(timeoutMs = 10_000)
    // DeepL: a 50-cue batch is a few seconds; leave room for slow days.
    val deeplHttp = defaultJsonClient(timeoutMs = 60_000)
    // Whisper needs its own client with a long timeout: a task=translate
    // pass over a 20+ minute episode takes minutes, not seconds. Reusing
    // healthHttp's 10s timeout would make every real call fail with a
    // timeout -> null -> UPSTREAM_DOWN, so the sub-ladder Whisper rung
    // would never actually produce a subtitle. 3600s matches Bazarr's own
    // whisper-provider timeout for the same workload.
    val whisperHttp = defaultJsonClient(timeoutMs = 3_600_000)

    val sonarr = SonarrClient(settings.sonarrUrl, settings.sonarrApiKey, sonarrHttp)
    val tautulli = TautulliClient(settings.tautulliUrl, settings.tautulliApiKey, tautulliHttp)
    val qbit = QBitClient(settings.qbitUrl, settings.qbitUsername.orEmpty(), settings.qbitPassword.orEmpty(), qbitHttp)
    val sab = SABClient(settings.sabUrl, settings.sabApiKey, sabHttp)
    // Plex direct client — only built when both URL + token configured.
    // Used by both PlexHistoryProvider (read) and CrossSourceSync (write).
    val plexClient: org.yoshiz.app.prioritarr.backend.clients.PlexClient? =
        if (!settings.plexUrl.isNullOrBlank() && !settings.plexToken.isNullOrBlank()) {
            org.yoshiz.app.prioritarr.backend.clients.PlexClient(settings.plexUrl, settings.plexToken, plexHttp)
        } else null

    // Tdarr client for the Plex-aware pause job. Built whenever a URL is
    // configured; the job's prerequisite also checks tdarrPauseEnabled,
    // so the client can exist while the feature is off. Short timeout —
    // a hung Tdarr must not stall a scheduler tick.
    val tdarrHttp = defaultJsonClient(timeoutMs = 15_000)
    val tdarrClient: org.yoshiz.app.prioritarr.backend.clients.TdarrClient? =
        if (!settings.tdarrUrl.isNullOrBlank()) {
            org.yoshiz.app.prioritarr.backend.clients.TdarrClient(settings.tdarrUrl, tdarrHttp, settings.tdarrApiKey)
        } else null

    val mappings = MappingState()

    val cache: MappingCache = SqliteMappingCache(db)
    // Re-hydrate the plex-key map at startup so webhooks work before the
    // first refresh. TVDB + title maps fill in on the next refresh cycle.
    mappings.hydrate(Hydrate.seed(cache.load()))

    // Assemble whichever watch-history providers are configured. Tautulli
    // is always included (the app won't start without its URL + key);
    // Plex + Trakt join if their respective env vars are set. The Trakt
    // client is also stored separately so cross-source sync can reach it.
    val tautulliProvider = org.yoshiz.app.prioritarr.backend.priority.TautulliHistoryProvider(tautulli, mappings)
    val plexProvider: org.yoshiz.app.prioritarr.backend.priority.WatchHistoryProvider? =
        if (plexClient != null) {
            logger.info("plex: direct watch-history provider enabled")
            org.yoshiz.app.prioritarr.backend.priority.PlexHistoryProvider(plexClient, mappings)
        } else {
            logger.info("plex: direct provider disabled (URL/token not configured)")
            null
        }
    // OAuth helper available whenever client_id + client_secret are
    // both present. Used by the on-401 reactive refresh and the daily
    // proactive refresh job.
    val traktOAuth: org.yoshiz.app.prioritarr.backend.clients.TraktOAuth? =
        if (!settings.traktClientId.isNullOrBlank() && !settings.traktClientSecret.isNullOrBlank()) {
            org.yoshiz.app.prioritarr.backend.clients.TraktOAuth(
                clientId = settings.traktClientId,
                clientSecret = settings.traktClientSecret,
                http = traktHttp,
            )
        } else null

    val traktClient: org.yoshiz.app.prioritarr.backend.clients.TraktClient? =
        if (settings.traktClientId != null && settings.traktAccessToken != null) {
            org.yoshiz.app.prioritarr.backend.clients.TraktClient(
                clientId = settings.traktClientId,
                initialAccessToken = settings.traktAccessToken,
                http = traktHttp,
                onRefreshNeeded = if (traktOAuth != null) {
                    // Reactive refresh: runs on the FIRST 401, persists
                    // the new tokens, returns the new access_token so
                    // the failing request can be retried in-flight.
                    suspend { refreshTraktTokensFromDb(db, settings, traktOAuth) }
                } else null,
            )
        } else null
    val traktProvider: org.yoshiz.app.prioritarr.backend.priority.WatchHistoryProvider? =
        if (traktClient != null) {
            logger.info("trakt: watch-history provider enabled")
            org.yoshiz.app.prioritarr.backend.priority.TraktHistoryProvider(
                traktClient,
                store = org.yoshiz.app.prioritarr.backend.priority.DbTraktIdStore(db),
            )
        } else {
            logger.info("trakt: not configured, using other providers only")
            null
        }
    val watchProviders = listOfNotNull(tautulliProvider, plexProvider, traktProvider)
    val crossSourceSync = org.yoshiz.app.prioritarr.backend.sync.CrossSourceSync(
        sonarr = sonarr,
        plex = plexClient,
        trakt = traktClient,
        mappings = mappings,
    )

    val thresholdsSource = org.yoshiz.app.prioritarr.backend.priority.DbThresholdsSource(
        db = db,
        baseline = settings.priorityThresholds,
    )
    val newArrivalSource = org.yoshiz.app.prioritarr.backend.enforcement.DbNewArrivalSource(
        store = org.yoshiz.app.prioritarr.backend.enforcement.DbNewArrivalStore(db),
        baseline = settings.newArrival,
    )

    val priorityService = PriorityService(
        sonarr = sonarr,
        watchProviders = watchProviders,
        db = db,
        thresholdsSource = thresholdsSource,
        cacheTtlMinutes = settings.cache.priorityTtlMinutes.toLong(),
        newArrivalSource = newArrivalSource,
    )

    val orphanReaper = org.yoshiz.app.prioritarr.backend.reconcile.OrphanReaper(
        qbit = qbit, sab = sab, sonarr = sonarr, db = db,
        cleanupPaths = { liveSettings(db, settings).orphanReaperPaths },
        autoImport = true,
        dedupeCopies = { liveSettings(db, settings).orphanReaperDedupeCopies },
    )
    // Embedded-subtitle → SRT-sidecar extractor. Config (enabled/paths/
    // langs/cap) is read live inside each lambda; the ffprobe/ffmpeg
    // subprocesses are the real FfmpegSubtitleIo seams.
    // Corrupt-container registry + optional Sonarr replacement for files the
    // extractor's ffprobe can't even open (see CorruptMediaRemediator KDoc).
    val corruptMedia = org.yoshiz.app.prioritarr.backend.reconcile.CorruptMediaRemediator(
        readHead = { p -> runCatching { java.nio.file.Files.newInputStream(p).use { it.readNBytes(16) } }.getOrNull() },
        findEpisodeFile = { p ->
            val path = p.toString()
            val series = sonarr.getAllSeries().mapNotNull { it as? JsonObject }.firstOrNull { s ->
                val root = s["path"]?.jsonPrimitive?.contentOrNull?.trimEnd('/') ?: return@firstOrNull false
                path.startsWith("$root/")
            }
            series?.let { s ->
                val seriesId = s["id"]!!.jsonPrimitive.longOrNull!!
                sonarr.getEpisodeFiles(seriesId).mapNotNull { it as? JsonObject }
                    .firstOrNull { it["path"]?.jsonPrimitive?.contentOrNull == path }
                    ?.let { ef ->
                        val fileId = ef["id"]!!.jsonPrimitive.longOrNull!!
                        val episodes = sonarr.getEpisodesForFile(fileId).mapNotNull { it as? JsonObject }
                        org.yoshiz.app.prioritarr.backend.reconcile.EpisodeFileRef(
                            episodeFileId = fileId,
                            seriesId = seriesId,
                            episodeIds = episodes.mapNotNull { it["id"]?.jsonPrimitive?.longOrNull },
                            anyMonitored = episodes.any { it["monitored"]?.jsonPrimitive?.contentOrNull == "true" },
                        )
                    }
            }
        },
        deleteEpisodeFile = { id -> sonarr.deleteEpisodeFile(id) },
        searchEpisodes = { ids -> sonarr.triggerEpisodeSearch(ids) },
        audit = { action, p, seriesId, detail ->
            db.appendAudit(
                action = action,
                seriesId = seriesId,
                details = kotlinx.serialization.json.buildJsonObject {
                    put("path", kotlinx.serialization.json.JsonPrimitive(p.toString()))
                    put("detail", kotlinx.serialization.json.JsonPrimitive(detail))
                },
            )
        },
        replaceEnabled = { liveSettings(db, settings).subExtractReplaceCorrupt },
        dryRun = { liveSettings(db, settings).dryRun },
        now = { java.time.Instant.now() },
    )
    val subtitleExtractor = org.yoshiz.app.prioritarr.backend.reconcile.SubtitleExtractor(
        paths = { liveSettings(db, settings).subExtractPaths },
        langs = { liveSettings(db, settings).subExtractLangs },
        maxPerRun = { liveSettings(db, settings).subExtractMaxPerRun },
        probe = org.yoshiz.app.prioritarr.backend.reconcile.FfmpegSubtitleIo::probe,
        extract = org.yoshiz.app.prioritarr.backend.reconcile.FfmpegSubtitleIo::extract,
        // Without this, convertSidecar falls back to its default { _, _ -> false }
        // and the ASS-sidecar→SRT conversion rung is completely inert in
        // production — it was built but never wired until now.
        convertSidecar = org.yoshiz.app.prioritarr.backend.reconcile.FfmpegSubtitleIo::convertSubtitleFile,
        // Order the sweep by prioritarr priority (P1 first) so actively-watched
        // shows get sidecars before the per-run cap is spent. Any failure here
        // returns an empty list → the extractor falls back to the flat walk.
        orderedDirs = orderedDirs@{
            runCatching {
                val s = liveSettings(db, settings)
                val subExtractPaths = s.subExtractPaths
                if (subExtractPaths.isEmpty()) return@orderedDirs emptyList<String>()
                val dirs = sonarr.getAllSeries().mapNotNull { el ->
                    val obj = el as? JsonObject ?: return@mapNotNull null
                    val id = obj["id"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
                    val path = obj["path"]?.jsonPrimitive?.contentOrNull
                        ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val priority = priorityService.priorityForSeries(id).priority
                    org.yoshiz.app.prioritarr.backend.reconcile.SeriesDir(path, priority)
                }
                org.yoshiz.app.prioritarr.backend.reconcile.orderSeriesDirsByPriority(dirs, subExtractPaths)
            }.getOrElse { e ->
                org.slf4j.LoggerFactory.getLogger("org.yoshiz.app.prioritarr.backend.Main")
                    .warn("sub-extract: priority ordering failed, falling back to flat walk: {}", e.message)
                emptyList()
            }
        },
        knownCorrupt = corruptMedia::isKnownCorrupt,
        onCorrupt = { p -> corruptMedia.onCorrupt(p) },
    )
    val watchedArchiver = org.yoshiz.app.prioritarr.backend.reconcile.WatchedArchiver(
        sonarr = sonarr,
        watchProviders = watchProviders,
        db = db,
    )
    val traktUnmonitor = org.yoshiz.app.prioritarr.backend.reconcile.TraktUnmonitorReconciler(
        sonarr = sonarr,
        trakt = traktClient,
        db = db,
    )

    val state = AppState(
        settings = settings,
        db = db,
        sonarr = sonarr,
        tautulli = tautulli,
        qbit = qbit,
        sab = sab,
        downloadClients = mapOf(qbit.clientName to qbit, sab.clientName to sab),
        downloadTelemetry = org.yoshiz.app.prioritarr.backend.enforcement.DownloadTelemetry(),
        bandwidthSource = org.yoshiz.app.prioritarr.backend.enforcement.DbBandwidthSource(
            db = db, baseline = settings.bandwidth,
        ),
        p5RatchetSource = org.yoshiz.app.prioritarr.backend.enforcement.DbP5RatchetSource(
            db = db, baseline = settings.p5Ratchet,
        ),
        newArrivalSource = newArrivalSource,
        mappings = mappings,
        priorityService = priorityService,
        thresholdsSource = thresholdsSource,
        crossSourceSync = crossSourceSync,
        orphanReaper = orphanReaper,
        subtitleExtractor = subtitleExtractor,
        watchedArchiver = watchedArchiver,
        traktUnmonitor = traktUnmonitor,
        traktClient = traktClient,
        traktOAuth = traktOAuth,
        tdarr = tdarrClient,
        plex = plexClient,
        eventBus = EventBus(),
        httpClients = listOf(sonarrHttp, tautulliHttp, plexHttp, qbitHttp, sabHttp, traktHttp, healthHttp, tdarrHttp, whisperHttp),
    )

    // Heartbeat coroutine — enough to make /health flip to 200 after startup.
    val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    scope.launch {
        while (isActive) {
            try {
                db.updateHeartbeat()
            } catch (e: Exception) {
                logger.warn("heartbeat write failed: {}", e.message)
            }
            delay(30_000)
        }
    }

    // SSE heartbeat event publisher (distinct from the db heartbeat above).
    org.yoshiz.app.prioritarr.backend.api.v2.startHeartbeat(state, scope.coroutineContext[Job]!!)

    // Background jobs — declarative registry driving a single tick
    // loop in [Scheduler]. Each [JobDefinition]'s prerequisites +
    // cadence are read live (same liveSettings pattern as before),
    // so toggling a job mid-session takes effect on the next tick
    // without a container restart. Heavy jobs are capped at 1 per
    // tick to prevent dogpiling Sonarr.
    val queueJanitor = org.yoshiz.app.prioritarr.backend.reconcile.QueueJanitor(
        sonarr = sonarr, qbit = qbit, sab = sab, db = db,
        p1StuckAfter = java.time.Duration.ofMinutes(settings.intervals.p1StallMinutes.toLong()),
    )
    val unmonitoredReaper = org.yoshiz.app.prioritarr.backend.reconcile.UnmonitoredReaper(
        sonarr = sonarr, db = db,
    )

    val healthMonitor = org.yoshiz.app.prioritarr.backend.health.HealthMonitor(
        db = db,
        // Live provider, not the boot snapshot: picks up a Trakt token
        // refreshed at runtime (persisted to the DB override) so the
        // health banner clears without a restart. Mirrors the scheduler
        // job cadences below which also read liveSettings(db, settings).
        settingsProvider = { liveSettings(db, settings) },
        http = healthHttp,
        traktRateLimitedUntil = { traktClient?.rateLimitedUntil() },
        qbitLoginPausedReason = { org.yoshiz.app.prioritarr.backend.clients.QbitLoginGuard.shared.pausedReason() },
    )

    // Stateful across ticks (carries the consecutive-idle counter that
    // debounces Plex's mid-playback false-negatives), so it's built once
    // here rather than per tick. Non-null only when both clients exist;
    // the job's prerequisite guards the same condition.
    val tdarrPlexPause: org.yoshiz.app.prioritarr.backend.orchestration.TdarrPlexPause? =
        if (plexClient != null && tdarrClient != null) {
            org.yoshiz.app.prioritarr.backend.orchestration.TdarrPlexPause(
                sessionCount = plexClient::activeSessionCount,
                isPaused = tdarrClient::isPaused,
                setPaused = tdarrClient::setPaused,
            )
        } else {
            null
        }

    // Sonarr command-queue watchdog: detect commands wedged in "started" state
    // and recover via escalating restarts (app-restart x3, then a scoped
    // docker-socket-proxy container restart). Stateful, so built once. The
    // container fallback is wired only when a docker proxy URL is configured.
    val dockerRestartClient: org.yoshiz.app.prioritarr.backend.clients.DockerRestartClient? =
        settings.dockerProxyUrl?.let {
            org.yoshiz.app.prioritarr.backend.clients.DockerRestartClient(it, tdarrHttp)
        }
    // Stuck = no progress-message change for stallMinutes, not merely a long
    // runtime (see CommandProgressTracker).
    val sonarrCommandProgress = org.yoshiz.app.prioritarr.backend.orchestration.CommandProgressTracker()
    val sonarrWatchdog = org.yoshiz.app.prioritarr.backend.orchestration.SonarrWatchdog(
        getStuckCommands = {
            val now = java.time.Instant.now()
            val commands = org.yoshiz.app.prioritarr.backend.orchestration.parseCommands(sonarr.getCommands())
            org.yoshiz.app.prioritarr.backend.orchestration.stuckCommands(
                commands,
                now,
                liveSettings(db, settings).intervals.sonarrWatchdogStallMinutes,
                sonarrCommandProgress.observe(commands, now),
            )
        },
        appRestart = { sonarr.restartApp() },
        containerRestart = dockerRestartClient?.let { dc ->
            { dc.restartContainer(liveSettings(db, settings).sonarrContainerName) }
        },
        now = { java.time.Instant.now() },
        cfg = org.yoshiz.app.prioritarr.backend.orchestration.WatchdogConfig(
            stallMinutes = settings.intervals.sonarrWatchdogStallMinutes,
            confirmChecks = 2,
            graceMinutes = settings.intervals.sonarrWatchdogRestartGraceMinutes,
            cooldownMinutes = settings.intervals.sonarrWatchdogCooldownMinutes,
        ),
        dryRun = { liveSettings(db, settings).dryRun },
    )

    // Plex analysis watchdog: items Plex added with zero media streams mean
    // the Plex Media Scanner child process is dying (seen when the library
    // DB's -wal/-shm sidecars vanished from the 9p-mounted /config). Ladder:
    // analyze+refresh → container restart when idle → cooldown. Stateful,
    // so built once; null when Plex isn't configured (job prereq guards it).
    val plexWatchdog: org.yoshiz.app.prioritarr.backend.orchestration.PlexWatchdog? =
        plexClient?.let { plex ->
            org.yoshiz.app.prioritarr.backend.orchestration.PlexWatchdog(
                listRecentItems = {
                    val limit = liveSettings(db, settings).intervals.plexWatchdogRecentItems
                    plex.getLibrarySections()
                        .filter { it["type"] == "show" || it["type"] == "movie" }
                        .flatMap { section ->
                            plex.getRecentlyAdded(section["id"]!!, section["type"]!!, limit).map { item ->
                                org.yoshiz.app.prioritarr.backend.orchestration.PlexRecentItem(
                                    ratingKey = item["rating_key"] as String,
                                    title = item["title"] as String,
                                    addedAt = java.time.Instant.ofEpochSecond(item["added_at"] as Long),
                                )
                            }
                        }
                        .sortedByDescending { it.addedAt }
                        .take(limit)
                },
                streamCount = { key -> plex.getStreamCount(key) },
                analyze = { key -> plex.analyzeItem(key) },
                refresh = { key -> plex.refreshItem(key) },
                activeSessions = { plex.activeSessionCountOrNull() },
                containerRestart = dockerRestartClient?.let { dc ->
                    { dc.restartContainer(liveSettings(db, settings).plexContainerName) }
                },
                now = { java.time.Instant.now() },
                cfg = {
                    val i = liveSettings(db, settings).intervals
                    org.yoshiz.app.prioritarr.backend.orchestration.PlexWatchdogConfig(
                        graceMinutes = i.plexWatchdogGraceMinutes,
                        analyzeWaitMinutes = i.plexWatchdogAnalyzeWaitMinutes,
                        cooldownMinutes = i.plexWatchdogCooldownMinutes,
                    )
                },
                dryRun = { liveSettings(db, settings).dryRun },
            )
        }

    // qBittorrent watchdog: qbittorrent shares the VPN container's network, and
    // on 2026-09-13 Docker Desktop left it Exited(255) after startup with no
    // retry; gluetun's port-forward hook had also fired while it was down, so
    // it listened on a stale port afterwards. Ladder: start/restart via the
    // docker proxy → cooldown; plus listen-port sync to gluetun's forwarded
    // port. Stateful, so built once. Search jobs consult isConfirmedDown().
    val gluetunClient: org.yoshiz.app.prioritarr.backend.clients.GluetunClient? =
        settings.gluetunControlUrl?.let {
            org.yoshiz.app.prioritarr.backend.clients.GluetunClient(it, healthHttp)
        }
    val qbitWatchdog = org.yoshiz.app.prioritarr.backend.orchestration.QbitWatchdog(
        ping = { qbit.ping() },
        getListenPort = { qbit.getListenPort() },
        setListenPort = { port -> qbit.setListenPort(port) },
        forwardedPort = { gluetunClient?.forwardedPort() },
        inspect = dockerRestartClient?.let { dc -> { name -> dc.inspectContainer(name) } },
        startContainer = { name -> dockerRestartClient!!.startContainer(name) },
        restartContainer = { name -> dockerRestartClient!!.restartContainer(name) },
        containerNames = {
            val s = liveSettings(db, settings)
            s.qbitContainerName to s.vpnContainerName
        },
        now = { java.time.Instant.now() },
        cfg = {
            val i = liveSettings(db, settings).intervals
            org.yoshiz.app.prioritarr.backend.orchestration.QbitWatchdogConfig(
                confirmTicks = 2,
                graceMinutes = i.qbitWatchdogGraceMinutes,
                maxAttempts = 2,
                cooldownMinutes = i.qbitWatchdogCooldownMinutes,
            )
        },
        dryRun = { liveSettings(db, settings).dryRun },
    )
    // Searching while nothing can download only burns indexer quota — on
    // 2026-09-13 it tripped Prowlarr's limits and locked every indexer out.
    val searchesPausedForQbit: () -> Boolean = {
        val s = liveSettings(db, settings)
        s.qbitWatchdogEnabled && s.qbitWatchdogPauseSearches && qbitWatchdog.isConfirmedDown()
    }
    val qbitDownOutcome = org.yoshiz.app.prioritarr.backend.scheduler.JobOutcome(
        summary = "skipped: qbittorrent is down (qbit-watchdog)", noop = true,
    )

    // Imports Sonarr queue items blocked with "matched to series by ID" and
    // clears their duplicate re-downloads. Stateful (pending imports), so
    // built once. See ImportBlockedResolver KDoc for the 2026-09-13 incident.
    val importBlockedResolver = org.yoshiz.app.prioritarr.backend.reconcile.ImportBlockedResolver(
        listQueue = { org.yoshiz.app.prioritarr.backend.reconcile.parseQueueDownloads(sonarr.getQueue()) },
        episodesWithFile = { ids ->
            ids.filter { id ->
                sonarr.getEpisodeById(id)?.get("hasFile")
                    ?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content == "true" } == true
            }.toSet()
        },
        probe = { id ->
            org.yoshiz.app.prioritarr.backend.reconcile.parseImportProbe(sonarr.manualImportProbeForDownload(id))
        },
        manualImport = { id ->
            val items = sonarr.manualImportProbeForDownload(id).mapNotNull { it as? kotlinx.serialization.json.JsonObject }
            sonarr.triggerManualImportForDownload(id, items)
        },
        removeFromQueue = { qid -> sonarr.removeQueueEntry(qid, removeFromClient = true, blocklist = false) },
        rejectMalicious = { qid -> sonarr.removeQueueEntry(qid, removeFromClient = true, blocklist = true, skipRedownload = false) },
        audit = { action, d, detail ->
            db.appendAudit(
                action = action,
                seriesId = d.seriesId,
                clientId = d.downloadId,
                details = kotlinx.serialization.json.buildJsonObject {
                    put("title", kotlinx.serialization.json.JsonPrimitive(d.title))
                    put("detail", kotlinx.serialization.json.JsonPrimitive(detail))
                },
            )
        },
        now = { java.time.Instant.now() },
        importWaitMinutes = { 15 },
        maxImportsPerSweep = { 20 },
        dryRun = { liveSettings(db, settings).dryRun },
    )

    // Throttles the backfill search flood and cancels in-flight backfill
    // searches so P1/P2 episode searches run first. Reads Sonarr's command
    // queue; threshold + dryRun are live.
    val searchQueueControl = org.yoshiz.app.prioritarr.backend.orchestration.SearchQueueControl(
        getCommands = {
            org.yoshiz.app.prioritarr.backend.orchestration.parseCommands(sonarr.getCommands())
        },
        cancelCommand = { id -> sonarr.cancelCommand(id) },
        threshold = { liveSettings(db, settings).intervals.searchCongestionThreshold },
        dryRun = { liveSettings(db, settings).dryRun },
    )

    // English-SRT ladder (Task 8 wiring). Ships disabled via
    // subLadderEnabled; see JobId.SUB_LADDER registration below.
    // BazarrClient has existed but was never constructed anywhere until now.
    // Constructor order is (baseUrl, apiKey, http) — see clients/Bazarr.kt:25.
    val bazarrClient = org.yoshiz.app.prioritarr.backend.clients.BazarrClient(
        baseUrl = settings.bazarrUrl,
        apiKey = settings.bazarrApiKey ?: "",
        http = healthHttp,
    )
    val subtitleHealer = org.yoshiz.app.prioritarr.backend.reconcile.SubtitleHealer(
        paths = { liveSettings(db, settings).subHealPaths },
        langs = { liveSettings(db, settings).subExtractLangs },
        maxRepairs = { liveSettings(db, settings).subHealMaxRepairsPerRun },
        maxSearches = { liveSettings(db, settings).subHealMaxSearchesPerRun },
        reportOnly = { liveSettings(db, settings).let { it.subHealReportOnly || it.dryRun } },
        probe = org.yoshiz.app.prioritarr.backend.reconcile.FfmpegSubtitleIo::probe,
        rebuild = { video, lang ->
            subtitleExtractor.replaceWithEmbedded(video, lang, backupSuffix = ".broken", moveHiAside = false)
        },
        resolveEpisode = { video ->
            org.yoshiz.app.prioritarr.backend.reconcile.resolveSonarrEpisode(sonarr, video)
        },
        searchBazarr = bazarrClient::triggerEpisodeSearch,
        onChange = { f ->
            db.appendAudit(
                action = "sub_heal_${f.action.name.lowercase()}",
                details = kotlinx.serialization.json.buildJsonObject {
                    put("path", kotlinx.serialization.json.JsonPrimitive(f.path))
                    put("detail", kotlinx.serialization.json.JsonPrimitive("${f.lang} subtitle was ${f.health.name}"))
                },
            )
        },
    )
    // whisperHttp (long timeout — see its declaration above) was built
    // earlier alongside healthHttp so it's available to AppState.httpClients.
    val whisperClient = org.yoshiz.app.prioritarr.backend.clients.WhisperClient(
        http = whisperHttp,
        baseUrl = settings.whisperUrl,
    )

    // Rotating cursor into the priority-sorted series list, shared across
    // sweeps so the per-sweep series scan advances through the library
    // instead of rescanning the same top-N every time. In-memory only —
    // losing it on restart just restarts the rotation from P1, which is
    // harmless (see buildLadderCandidates KDoc).
    val subLadderSeriesCursor = java.util.concurrent.atomic.AtomicInteger(0)

    val subtitleLadder = org.yoshiz.app.prioritarr.backend.reconcile.SubtitleLadder(
        candidates = { buildLadderCandidates(sonarr, db, liveSettings(db, settings), subLadderSeriesCursor) },
        // Outage retries resolve through Sonarr directly, with the
        // subtitle priority, so a Whisper run killed by a restart is
        // retried within the hour instead of when the rotating window
        // comes back round (and with P5, which never allows Whisper).
        retryCandidates = {
            db.ladderEpisodesDue(org.yoshiz.app.prioritarr.backend.database.Database.nowIsoOffset(), 200)
                .filter { it.outcome == org.yoshiz.app.prioritarr.backend.reconcile.LadderOutcome.UPSTREAM_DOWN.name }
                .take(liveSettings(db, settings).intervals.subLadderMaxPerSweep)
                .mapNotNull { resolveLadderCandidateById(sonarr, priorityService, it.episode_id) }
        },
        hasEmbeddedEnglishText = { path ->
            org.yoshiz.app.prioritarr.backend.reconcile.FfmpegSubtitleIo.probe(path).any { s ->
                s.codecName.lowercase() in org.yoshiz.app.prioritarr.backend.reconcile.SubtitleExtractor.TEXT_CODECS &&
                    (s.language?.lowercase()?.trim().let { it == "en" || it == "eng" || it == "english" } ||
                        (s.language.isNullOrBlank() && s.title?.lowercase()?.contains("english") == true))
            }
        },
        extractEmbedded = { path ->
            subtitleExtractor.extractForFile(path)
            // Deliberately NOT `report.extracted > 0`: that counts sidecars
            // written in ANY configured language (subExtractLangs is
            // ["en","fr"]), so an English failure alongside a French success
            // would be recorded SATISFIED with no .en.srt on disk at all -
            // and then not looked at again for 7 days. The ladder's entire
            // contract is the English file, so assert exactly that file.
            // Existence is not success. A signs-only sidecar from a
            // provider leaves a file called <stem>.en.srt on disk, and
            // checking only for the name made R1 report success for
            // Captain Tsubasa S02E16 — 5 cues of sign text — which the
            // ladder then recorded SATISFIED. Assert the same content
            // bar the rest of the ladder uses.
            val name = path.fileName.toString()
            val stem = name.substringBeforeLast('.', name)
            val en = path.parent?.resolve("$stem.en.srt")
            en != null && java.nio.file.Files.exists(en) &&
                org.yoshiz.app.prioritarr.backend.reconcile.isPlausibleSubtitle(
                    runCatching { java.nio.file.Files.readString(en) }.getOrDefault(""),
                )
        },
        replaceWithEmbedded = { path ->
            when (subtitleExtractor.replaceWithEmbedded(path, "en")) {
                org.yoshiz.app.prioritarr.backend.reconcile.EmbeddedReplace.NO_TRACK -> null
                org.yoshiz.app.prioritarr.backend.reconcile.EmbeddedReplace.FAILED -> false
                else -> true
            }
        },
        triggerBazarr = { seriesId, episodeId ->
            bazarrClient.triggerEpisodeSearch(seriesId, episodeId, "en")
        },
        whisperTranslate = { path, lang ->
            val tmpWav = java.nio.file.Files.createTempFile("sub-ladder-", ".wav")
            try {
                if (org.yoshiz.app.prioritarr.backend.reconcile.FfmpegAudioIo.extractWav(path, tmpWav)) {
                    whisperClient.translateToSrt(tmpWav, lang)
                } else null
            } finally {
                java.nio.file.Files.deleteIfExists(tmpWav)
            }
        },
        plexSessions = { plexClient?.activeSessionCountOrNull() },
        congested = { searchQueueControl.isCongested() },
        maxPerSweep = { liveSettings(db, settings).intervals.subLadderMaxPerSweep },
        whisperEnabled = { liveSettings(db, settings).subLadderWhisperEnabled },
        whisperMaxPriority = { liveSettings(db, settings).subLadderWhisperMaxPriority },
        resumeAfterIdleTicks = { 3 },
        hasJapaneseText = { path -> subtitleExtractor.japaneseDialogueSrt(path) != null },
        translateEnabled = { !liveSettings(db, settings).deeplApiKey.isNullOrBlank() },
        translateJapanese = translate@{ path ->
            val key = liveSettings(db, settings).deeplApiKey?.takeIf { it.isNotBlank() } ?: return@translate null
            val ja = subtitleExtractor.japaneseDialogueSrt(path) ?: return@translate null
            val deepl = org.yoshiz.app.prioritarr.backend.clients.DeepLClient(key, deeplHttp)
            // Check the monthly allowance first: a file DeepL cuts off
            // half-way is billed and still useless.
            val need = org.yoshiz.app.prioritarr.backend.reconcile.billableChars(ja)
            val usage = deepl.usage()
            if (usage == null || usage.remaining < need) {
                logger.warn(
                    "sub-ladder: DeepL {} for {} ({} chars needed)",
                    if (usage == null) "usage check failed" else "quota too low (${usage.remaining} left)", path, need,
                )
                return@translate null
            }
            org.yoshiz.app.prioritarr.backend.reconcile.translateSrt(ja) { texts -> deepl.translate(texts) }
                ?.also { logger.info("sub-ladder: translated {} from Japanese ({} chars)", path, need) }
        },
        loadState = { id ->
            db.getLadderState(id)?.let {
                org.yoshiz.app.prioritarr.backend.reconcile.LadderState(
                    it.last_rung, it.attempts, it.upstream_down_streak,
                )
            }
        },
        saveState = { id, rung, outcome, attempts, next, upstreamDowns ->
            db.upsertLadderState(id, rung, outcome, attempts, next, upstreamDowns)
        },
    )

    val subtitleUpgrader = org.yoshiz.app.prioritarr.backend.reconcile.buildSubtitleUpgrader(
        sonarr = sonarr,
        search = sonarr,
        db = db,
        settings = { liveSettings(db, settings) },
        seriesCursor = java.util.concurrent.atomic.AtomicInteger(0),
    )

    val scheduler = org.yoshiz.app.prioritarr.backend.scheduler.Scheduler(
        db = db,
        jobs = buildList {
            add(org.yoshiz.app.prioritarr.backend.scheduler.JobDefinition(
                id = JobId.REFRESH_MAPPINGS,
                cadenceMinutes = { liveSettings(db, settings).intervals.refreshMappingsMinutes.toLong() },
                weight = org.yoshiz.app.prioritarr.backend.scheduler.JobWeight.HEAVY,
                run = {
                    org.yoshiz.app.prioritarr.backend.mapping.refreshMappings(sonarr, tautulli, cache, mappings, plexClient)
                    state.eventBus.publish("mapping-refreshed", kotlinx.serialization.json.JsonNull)
                    org.yoshiz.app.prioritarr.backend.scheduler.JobOutcome()
                },
            ))
            add(org.yoshiz.app.prioritarr.backend.scheduler.JobDefinition(
                id = JobId.REFRESH_SERIES_CACHE,
                cadenceMinutes = { liveSettings(db, settings).intervals.refreshSeriesCacheMinutes.toLong() },
                weight = org.yoshiz.app.prioritarr.backend.scheduler.JobWeight.HEAVY,
                run = {
                    org.yoshiz.app.prioritarr.backend.series.refreshSeriesCache(sonarr, db)
                    org.yoshiz.app.prioritarr.backend.scheduler.JobOutcome()
                },
            ))
            add(org.yoshiz.app.prioritarr.backend.scheduler.JobDefinition(
                id = JobId.REFRESH_EPISODE_CACHE,
                cadenceMinutes = { liveSettings(db, settings).intervals.refreshEpisodeCacheMinutes.toLong() },
                weight = org.yoshiz.app.prioritarr.backend.scheduler.JobWeight.HEAVY,
                firstRunDelayMinutes = 1,  // wait for series_cache to seed
                run = {
                    org.yoshiz.app.prioritarr.backend.series.refreshEpisodeCache(sonarr, db)
                    org.yoshiz.app.prioritarr.backend.scheduler.JobOutcome()
                },
            ))
            add(org.yoshiz.app.prioritarr.backend.scheduler.JobDefinition(
                id = JobId.RECONCILE,
                cadenceMinutes = { liveSettings(db, settings).intervals.reconcileMinutes.toLong() },
                weight = org.yoshiz.app.prioritarr.backend.scheduler.JobWeight.LIGHT,
                run = {
                    val s = liveSettings(db, settings)
                    org.yoshiz.app.prioritarr.backend.reconcile.reconcileAll(
                        qbit = qbit,
                        sab = sab,
                        sonarr = sonarr,
                        db = db,
                        priorityService = priorityService,
                        bandwidth = state.bandwidthSource.current(),
                        p5Ratchet = state.p5RatchetSource.current(),
                        telemetry = state.downloadTelemetry,
                        dryRun = s.dryRun,
                    )
                    org.yoshiz.app.prioritarr.backend.scheduler.JobOutcome()
                },
            ))
            add(org.yoshiz.app.prioritarr.backend.scheduler.JobDefinition(
                id = JobId.REFRESH_PRIORITIES,
                cadenceMinutes = { liveSettings(db, settings).intervals.refreshPrioritiesMinutes.toLong() },
                weight = org.yoshiz.app.prioritarr.backend.scheduler.JobWeight.HEAVY,
                run = {
                    try {
                        org.yoshiz.app.prioritarr.backend.priority.refreshAllPriorities(sonarr, priorityService)
                        org.yoshiz.app.prioritarr.backend.scheduler.JobOutcome()
                    } finally {
                        state.prioritiesPrimed.set(true)
                    }
                },
            ))
            add(org.yoshiz.app.prioritarr.backend.scheduler.JobDefinition(
                id = JobId.QUEUE_JANITOR,
                cadenceMinutes = { liveSettings(db, settings).intervals.queueJanitorMinutes.toLong() },
                weight = org.yoshiz.app.prioritarr.backend.scheduler.JobWeight.LIGHT,
                run = {
                    queueJanitor.sweep(dryRun = liveSettings(db, settings).dryRun)
                    org.yoshiz.app.prioritarr.backend.scheduler.JobOutcome()
                },
            ))
            add(org.yoshiz.app.prioritarr.backend.scheduler.JobDefinition(
                id = JobId.UNMONITORED_REAPER,
                cadenceMinutes = { liveSettings(db, settings).intervals.unmonitoredReaperMinutes.toLong() },
                weight = org.yoshiz.app.prioritarr.backend.scheduler.JobWeight.LIGHT,
                firstRunDelayMinutes = 2,
                run = {
                    unmonitoredReaper.sweep(dryRun = liveSettings(db, settings).dryRun)
                    org.yoshiz.app.prioritarr.backend.scheduler.JobOutcome()
                },
            ))
            add(org.yoshiz.app.prioritarr.backend.scheduler.JobDefinition(
                id = JobId.TDARR_PLEX_PAUSE,
                // Poll every minute: pause Tdarr's CPU transcoding while
                // Plex is streaming, resume when idle. Reactive prereq —
                // flipping tdarrPauseEnabled takes effect within ~60s.
                cadenceMinutes = { liveSettings(db, settings).intervals.tdarrPauseMinutes.toLong() },
                prerequisites = {
                    liveSettings(db, settings).tdarrPauseEnabled && plexClient != null && tdarrClient != null
                },
                weight = org.yoshiz.app.prioritarr.backend.scheduler.JobWeight.LIGHT,
                run = {
                    tdarrPlexPause!!.reconcile()
                },
            ))
            add(org.yoshiz.app.prioritarr.backend.scheduler.JobDefinition(
                id = JobId.SONARR_WATCHDOG,
                // Detect a wedged Sonarr command executor (commands stuck in
                // "started") and restart Sonarr. Reactive prereq — flipping
                // sonarrWatchdogEnabled takes effect within ~1 tick.
                cadenceMinutes = { liveSettings(db, settings).intervals.sonarrWatchdogIntervalMinutes.toLong() },
                prerequisites = {
                    liveSettings(db, settings).sonarrWatchdogEnabled
                },
                weight = org.yoshiz.app.prioritarr.backend.scheduler.JobWeight.LIGHT,
                run = {
                    sonarrWatchdog.reconcile()
                },
            ))
            add(org.yoshiz.app.prioritarr.backend.scheduler.JobDefinition(
                id = JobId.PLEX_WATCHDOG,
                // Detect Plex items added with zero media streams (dead
                // scanner) and recover via analyze → container restart.
                // Reactive prereq — flipping plexWatchdogEnabled takes
                // effect within ~1 tick; also needs a Plex client.
                cadenceMinutes = { liveSettings(db, settings).intervals.plexWatchdogIntervalMinutes.toLong() },
                prerequisites = {
                    plexWatchdog != null && liveSettings(db, settings).plexWatchdogEnabled
                },
                weight = org.yoshiz.app.prioritarr.backend.scheduler.JobWeight.LIGHT,
                run = {
                    plexWatchdog!!.reconcile()
                },
            ))
            add(org.yoshiz.app.prioritarr.backend.scheduler.JobDefinition(
                id = JobId.QBIT_WATCHDOG,
                // Keep qBittorrent up behind the VPN: start/restart its
                // container when unreachable, re-sync the forwarded listen
                // port. Reactive prereq — flipping qbitWatchdogEnabled takes
                // effect within ~1 tick.
                cadenceMinutes = { liveSettings(db, settings).intervals.qbitWatchdogIntervalMinutes.toLong() },
                prerequisites = { liveSettings(db, settings).qbitWatchdogEnabled },
                weight = org.yoshiz.app.prioritarr.backend.scheduler.JobWeight.LIGHT,
                run = {
                    qbitWatchdog.reconcile()
                },
            ))
            add(org.yoshiz.app.prioritarr.backend.scheduler.JobDefinition(
                id = JobId.IMPORT_BLOCKED_RESOLVER,
                cadenceMinutes = { liveSettings(db, settings).intervals.importBlockedResolverMinutes.toLong() },
                prerequisites = { liveSettings(db, settings).importBlockedResolverEnabled },
                weight = org.yoshiz.app.prioritarr.backend.scheduler.JobWeight.LIGHT,
                firstRunDelayMinutes = 3,
                run = {
                    importBlockedResolver.sweep()
                },
            ))
            add(org.yoshiz.app.prioritarr.backend.scheduler.JobDefinition(
                id = JobId.TRAKT_UNMONITOR,
                cadenceMinutes = { liveSettings(db, settings).traktUnmonitor.intervalHours.toLong() * 60L },
                // Reactive prereq: enabling the toggle flips this true,
                // and the next tick (≤60s later) runs the reconciler —
                // no restart needed.
                prerequisites = { liveSettings(db, settings).traktUnmonitor.enabled },
                weight = org.yoshiz.app.prioritarr.backend.scheduler.JobWeight.HEAVY,
                firstRunDelayMinutes = 15,
                run = {
                    val s = liveSettings(db, settings)
                    val report = traktUnmonitor.reconcileAll(s.traktUnmonitor, dryRun = s.dryRun)
                    org.yoshiz.app.prioritarr.backend.scheduler.JobOutcome(
                        summary = "${report.totalSeries} series, ${report.unmonitoredTotal} unmonitored",
                    )
                },
            ))
            if (traktOAuth != null && traktClient != null) {
                add(org.yoshiz.app.prioritarr.backend.scheduler.JobDefinition(
                    id = JobId.TRAKT_TOKEN_REFRESH,
                    cadenceMinutes = { liveSettings(db, settings).intervals.traktTokenRefreshHours.toLong() * 60L },
                    weight = org.yoshiz.app.prioritarr.backend.scheduler.JobWeight.LIGHT,
                    firstRunDelayMinutes = 30,
                    run = {
                        val current = readEditableOverride(db)
                        val expiresIso = current.traktTokenExpiresAt?.takeIf { it.isNotBlank() }
                            ?: settings.traktTokenExpiresAt?.takeIf { it.isNotBlank() }
                        if (expiresIso == null) {
                            org.yoshiz.app.prioritarr.backend.scheduler.JobOutcome(summary = "no expiry set", noop = true)
                        } else {
                            val expires = OffsetDateTime.parse(expiresIso).toInstant()
                            val daysLeft = Duration.between(Instant.now(), expires).toDays()
                            if (daysLeft > 7) {
                                org.yoshiz.app.prioritarr.backend.scheduler.JobOutcome(summary = "$daysLeft days left, no refresh needed", noop = true)
                            } else {
                                logger.info("trakt-refresh: token expires in {} days; proactively refreshing", daysLeft)
                                val newToken = refreshTraktTokensFromDb(db, settings, traktOAuth)
                                if (newToken != null) {
                                    traktClient.updateAccessToken(newToken)
                                    org.yoshiz.app.prioritarr.backend.scheduler.JobOutcome(summary = "refreshed (was $daysLeft days from expiry)")
                                } else {
                                    org.yoshiz.app.prioritarr.backend.scheduler.JobOutcome(summary = "refresh failed; tokens cleared, awaits reconnect")
                                }
                            }
                        }
                    },
                ))
            }
            add(org.yoshiz.app.prioritarr.backend.scheduler.JobDefinition(
                id = JobId.WATCHED_ARCHIVER,
                cadenceMinutes = { liveSettings(db, settings).archive.intervalHours.toLong() * 60L },
                prerequisites = { liveSettings(db, settings).archive.watchedEnabled },
                weight = org.yoshiz.app.prioritarr.backend.scheduler.JobWeight.HEAVY,
                firstRunDelayMinutes = 10,
                run = {
                    val s = liveSettings(db, settings)
                    val report = watchedArchiver.sweep(s.archive, dryRun = s.dryRun)
                    org.yoshiz.app.prioritarr.backend.scheduler.JobOutcome(
                        summary = "${report.seriesVisited} series, ${report.deleted} deleted",
                    )
                },
            ))
            add(org.yoshiz.app.prioritarr.backend.scheduler.JobDefinition(
                id = JobId.AUDIT_PRUNE,
                // Database.prune() (90-day audit retention + 24h dedupe
                // window) existed but nothing ever called it: audit_log
                // grew to 4.5M rows / 1.5 GB and its unindexed reads
                // locked the whole DB for minutes. Daily is plenty.
                cadenceMinutes = { 24L * 60L },
                weight = org.yoshiz.app.prioritarr.backend.scheduler.JobWeight.LIGHT,
                firstRunDelayMinutes = 10,
                run = {
                    db.prune()
                    org.yoshiz.app.prioritarr.backend.scheduler.JobOutcome(summary = "pruned audit_log (90 d) + dedupe (24 h)")
                },
            ))
            add(org.yoshiz.app.prioritarr.backend.scheduler.JobDefinition(
                id = JobId.ORPHAN_REAPER,
                cadenceMinutes = { liveSettings(db, settings).orphanReaperIntervalMinutes.toLong() },
                // Skip if the path list is empty — operator's way of
                // disabling the reaper without disabling the cadence.
                prerequisites = { liveSettings(db, settings).orphanReaperPaths.isNotEmpty() },
                weight = org.yoshiz.app.prioritarr.backend.scheduler.JobWeight.LIGHT,
                firstRunDelayMinutes = 5,
                run = {
                    orphanReaper.sweep(dryRun = liveSettings(db, settings).dryRun)
                    org.yoshiz.app.prioritarr.backend.scheduler.JobOutcome()
                },
            ))
            add(org.yoshiz.app.prioritarr.backend.scheduler.JobDefinition(
                id = JobId.SUB_EXTRACT,
                cadenceMinutes = { liveSettings(db, settings).intervals.subExtractIntervalMinutes.toLong() },
                // Off by default; enabling + a non-empty path list turns it
                // on within ~1 tick, no restart. Reactive prereq.
                prerequisites = {
                    val s = liveSettings(db, settings)
                    s.subExtractEnabled && s.subExtractPaths.isNotEmpty()
                },
                // LIGHT (like orphan-reaper/unmonitored-reaper): the FS walk +
                // ffprobe run on Dispatchers.IO and the run is self-capped
                // (subExtractMaxPerRun). HEAVY would starve here — the single
                // HEAVY slot/tick is perpetually taken by the refresh-* jobs
                // that sort before "sub-extract".
                weight = org.yoshiz.app.prioritarr.backend.scheduler.JobWeight.LIGHT,
                firstRunDelayMinutes = 2,
                run = {
                    val report = subtitleExtractor.sweep()
                    org.yoshiz.app.prioritarr.backend.scheduler.JobOutcome(
                        summary = "scanned=${report.filesScanned} extracted=${report.extracted} " +
                            "hasSidecar=${report.skippedHasSidecar} noText=${report.skippedNoTextTrack} " +
                            "errors=${report.errors} corrupt=${report.corrupt}" + if (report.capHit) " (cap hit)" else "",
                    )
                },
            ))
            add(org.yoshiz.app.prioritarr.backend.scheduler.JobDefinition(
                id = JobId.SUB_LADDER,
                cadenceMinutes = { liveSettings(db, settings).intervals.subLadderIntervalMinutes.toLong() },
                // Every one of these is required for the job to do anything
                // at all, so the job reports "prerequisites not met" instead
                // of running green and silently producing nothing:
                //
                //  - bazarrApiKey: defaults to "" when unset; enabling
                //    without a key fires the Bazarr rung every sweep, gets
                //    401s forever, and never notices.
                //  - subExtractPaths: buildLadderCandidates returns an empty
                //    list when the root list is empty, so the ladder would
                //    tick forever with considered=0. (SUB_EXTRACT already
                //    checks its paths the same way.)
                //  - plexUrl/plexToken: plexClient is only built when BOTH
                //    are set, so without them activeSessionCountOrNull() is
                //    null, the gate fails closed on every single tick by
                //    design, and the feature is permanently inert.
                prerequisites = {
                    val s = liveSettings(db, settings)
                    s.subLadderEnabled &&
                        !s.bazarrApiKey.isNullOrBlank() &&
                        s.subExtractPaths.isNotEmpty() &&
                        !s.plexUrl.isNullOrBlank() &&
                        !s.plexToken.isNullOrBlank()
                },
                // LIGHT for the same reason sub-extract is: the single HEAVY
                // slot per tick is permanently held by the refresh-* jobs.
                weight = org.yoshiz.app.prioritarr.backend.scheduler.JobWeight.LIGHT,
                firstRunDelayMinutes = 3,
                run = {
                    val r = subtitleLadder.sweep()
                    org.yoshiz.app.prioritarr.backend.scheduler.JobOutcome(
                        // skippedGate + the gate reason are part of the
                        // summary on purpose: a gate that is closed on every
                        // tick (Plex unreachable, or a stream that never
                        // ends) otherwise looks exactly like "nothing was
                        // due", and the only trace was a DEBUG log line.
                        summary = "considered=${r.considered} satisfied=${r.satisfied} " +
                            "bazarr=${r.bazarrTriggered} whisper=${r.whispered} " +
                            "noSource=${r.noSource} upstreamDown=${r.upstreamDown} " +
                            "skippedGate=${r.skippedGate}" +
                            (r.gateReason?.let { " gate=$it" } ?: "") +
                            (if (r.gateAborted) " (batch aborted mid-sweep)" else ""),
                        noop = r.considered == 0,
                    )
                },
            ))
            add(org.yoshiz.app.prioritarr.backend.scheduler.JobDefinition(
                id = JobId.SUB_UPGRADE,
                cadenceMinutes = { liveSettings(db, settings).intervals.subUpgradeIntervalMinutes.toLong() },
                prerequisites = { liveSettings(db, settings).subUpgradeEnabled },
                // LIGHT: its Sonarr load is a handful of searches and one
                // getEpisodes per windowed series, like the sub ladder.
                weight = org.yoshiz.app.prioritarr.backend.scheduler.JobWeight.LIGHT,
                firstRunDelayMinutes = 5,
                run = run@{
                    if (searchesPausedForQbit()) return@run qbitDownOutcome
                    val r = subtitleUpgrader.sweep()
                    org.yoshiz.app.prioritarr.backend.scheduler.JobOutcome(
                        summary = r.summary(),
                        noop = r.probed == 0 && r.searched == 0 && r.forcedImports == 0 &&
                            r.improved == 0 && r.notImproved == 0,
                    )
                },
            ))
            add(org.yoshiz.app.prioritarr.backend.scheduler.JobDefinition(
                id = JobId.SUB_HEAL,
                cadenceMinutes = { liveSettings(db, settings).intervals.subHealIntervalMinutes.toLong() },
                prerequisites = {
                    val s = liveSettings(db, settings)
                    // Without Bazarr every search would fail; report-only needs nothing.
                    s.subHealEnabled && (s.subHealReportOnly || !s.bazarrApiKey.isNullOrBlank())
                },
                weight = org.yoshiz.app.prioritarr.backend.scheduler.JobWeight.LIGHT,
                firstRunDelayMinutes = 8,
                run = {
                    val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        subtitleHealer.sweep().also {
                            java.nio.file.Files.writeString(
                                java.nio.file.Paths.get("/config/sub-heal-report.json"),
                                kotlinx.serialization.json.Json { prettyPrint = true; encodeDefaults = true }
                                    .encodeToString(org.yoshiz.app.prioritarr.backend.reconcile.HealReport.serializer(), it),
                            )
                        }
                    }
                    org.yoshiz.app.prioritarr.backend.scheduler.JobOutcome(
                        summary = r.summary(), noop = r.findings.isEmpty(),
                    )
                },
            ))
            add(org.yoshiz.app.prioritarr.backend.scheduler.JobDefinition(
                id = JobId.BACKFILL_SWEEP,
                cadenceMinutes = { liveSettings(db, settings).intervals.backfillSweepHours.toLong() * 60L },
                prerequisites = { state.prioritiesPrimed.get() },
                weight = org.yoshiz.app.prioritarr.backend.scheduler.JobWeight.LIGHT,
                run = run@{
                    if (searchesPausedForQbit()) return@run qbitDownOutcome
                    val s = liveSettings(db, settings)
                    org.yoshiz.app.prioritarr.backend.sweep.runBackfillSweep(
                        sonarr = sonarr,
                        priorityService = priorityService,
                        db = db,
                        p5Ratchet = state.p5RatchetSource.current(),
                        bandwidth = state.bandwidthSource.current(),
                        telemetry = state.downloadTelemetry,
                        maxSearches = s.intervals.backfillMaxSearchesPerSweep,
                        delaySeconds = s.intervals.backfillDelayBetweenSearchesSeconds,
                        dryRun = s.dryRun,
                        p1p2MaxPerSweep = s.intervals.backfillP1P2MaxPerSweep,
                        p1p2CooldownMinutes = s.intervals.backfillP1P2CooldownMinutes,
                        lowPriorityCongested = searchQueueControl.isCongested(),
                        backfillSlotFree = { searchQueueControl.backfillSlotFree() },
                    )
                    org.yoshiz.app.prioritarr.backend.scheduler.JobOutcome()
                },
            ))
            add(org.yoshiz.app.prioritarr.backend.scheduler.JobDefinition(
                id = JobId.P1_FAST_SWEEP,
                cadenceMinutes = { liveSettings(db, settings).intervals.p1FastSweepMinutes.toLong() },
                // Off when disabled, and never before the priority cache
                // is primed (same guard as backfill-sweep).
                prerequisites = {
                    val s = liveSettings(db, settings)
                    s.intervals.p1FastEnabled && state.prioritiesPrimed.get()
                },
                weight = org.yoshiz.app.prioritarr.backend.scheduler.JobWeight.LIGHT,
                run = run@{
                    if (searchesPausedForQbit()) return@run qbitDownOutcome
                    val s = liveSettings(db, settings)
                    org.yoshiz.app.prioritarr.backend.sweep.runFastP1Sweep(
                        sonarr = sonarr,
                        priorityService = priorityService,
                        db = db,
                        releaseDelayMinutes = s.intervals.p1FastReleaseDelayMinutes,
                        windowHours = s.intervals.p1FastWindowHours,
                        cooldownMinutes = s.intervals.p1FastCooldownMinutes,
                        maxPerSweep = s.intervals.p1FastMaxPerSweep,
                        dryRun = s.dryRun,
                        searchQueueControl = searchQueueControl,
                        cancelBackfillForPriority = s.cancelBackfillForPriority,
                    )
                    queueJanitor.sweepP1Fast(dryRun = s.dryRun)
                    org.yoshiz.app.prioritarr.backend.scheduler.JobOutcome()
                },
            ))
            add(org.yoshiz.app.prioritarr.backend.scheduler.JobDefinition(
                id = JobId.CUTOFF_SWEEP,
                cadenceMinutes = { liveSettings(db, settings).intervals.cutoffSweepHours.toLong() * 60L },
                weight = org.yoshiz.app.prioritarr.backend.scheduler.JobWeight.LIGHT,
                run = {
                    val s = liveSettings(db, settings)
                    if (searchesPausedForQbit()) {
                        qbitDownOutcome
                    } else if (searchQueueControl.isCongested()) {
                        org.yoshiz.app.prioritarr.backend.scheduler.JobOutcome(
                            summary = "skipped: sonarr search queue congested", noop = true,
                        )
                    } else {
                        org.yoshiz.app.prioritarr.backend.sweep.runCutoffSweep(
                            sonarr, priorityService,
                            maxSearches = s.intervals.cutoffMaxSearchesPerSweep,
                            delaySeconds = s.intervals.backfillDelayBetweenSearchesSeconds,
                            dryRun = s.dryRun,
                            backfillSlotFree = { searchQueueControl.backfillSlotFree() },
                        )
                        org.yoshiz.app.prioritarr.backend.scheduler.JobOutcome()
                    }
                },
            ))
            add(org.yoshiz.app.prioritarr.backend.scheduler.JobDefinition(
                id = JobId.HEALTH_MONITOR,
                // Cadence intentionally hard-coded for now — surfacing it
                // as a setting buys little (5 min is a fine default and
                // changing it doesn't change correctness) and adds a UI
                // knob users would mostly leave alone. Drops to 1 min while
                // something is failing so a transient outage (typically
                // upstreams still booting) clears from the banner quickly.
                cadenceMinutes = { if (healthMonitor.hasFailures) 1L else 5L },
                weight = org.yoshiz.app.prioritarr.backend.scheduler.JobWeight.LIGHT,
                // Run once a few seconds after boot so the dashboard
                // banner doesn't sit empty on first paint.
                firstRunDelayMinutes = 0,
                run = {
                    val unhealthy = healthMonitor.probeAll()
                    org.yoshiz.app.prioritarr.backend.scheduler.JobOutcome(
                        summary = if (unhealthy == 0) "all healthy" else "$unhealthy unhealthy",
                    )
                },
            ))
        },
    )
    scheduler.start(scope)

    embeddedServer(Netty, port = 8000, host = "0.0.0.0") {
        prioritarrModule(state) { _, episodeIds ->
            // One episode at a time: rung 3 shells out to Whisper for
            // minutes at a stretch, and a multi-episode season pack
            // would otherwise start them all at once.
            for (episodeId in episodeIds) {
                val candidate = resolveLadderCandidateById(sonarr, state.priorityService, episodeId)
                if (candidate == null) {
                    logger.info("on-import ladder: episode {} has no file yet, skipping", episodeId)
                    continue
                }
                // Cascading, not a single rung: a fresh import that lands
                // on Bazarr and finds nothing must fall through to
                // Whisper in the same pass, because nothing comes back
                // for it afterwards. See runUntilSettled.
                val outcome = subtitleLadder.runUntilSettled(candidate)
                logger.info(
                    "on-import ladder: episode {} (P{}) -> {}",
                    episodeId, candidate.priority, outcome,
                )
                // After the ladder, so a sidecar it just extracted or
                // replaced is what gets tiered. Also resolves a pending
                // subtitle upgrade the moment its file lands.
                if (liveSettings(db, settings).subUpgradeEnabled) {
                    try {
                        val inScope = org.yoshiz.app.prioritarr.backend.reconcile.isJapaneseSeries(sonarr.getSeries(candidate.seriesId))
                        if (inScope) subtitleUpgrader.onImport(episodeId)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.warn("on-import sub-upgrade: episode {} failed: {}", episodeId, e.message)
                    }
                }
            }
        }
        subtitleLadderRoutes(
            // "Ships disabled" has to hold for the HTTP surface too: this
            // route deliberately bypasses the Plex/congestion gate, so while
            // the feature is off an api-key holder could otherwise start a
            // multi-minute Whisper run on a box serving live transcodes.
            enabled = { liveSettings(db, settings).subLadderEnabled },
        ) { episodeId ->
            resolveLadderCandidateById(sonarr, state.priorityService, episodeId)
                ?.let { subtitleLadder.runOne(it).name }
        }
    }.start(wait = true)
}

/**
 * Resolve a single [org.yoshiz.app.prioritarr.backend.reconcile.LadderCandidate]
 * for the on-demand trigger by reading Sonarr directly for that one
 * episode id.
 *
 * Deliberately does NOT filter [buildLadderCandidates]'s output:
 * that function now scans only a bounded rotating window of series
 * per sweep (see its KDoc — capped by `subLadderMaxSeriesPerSweep` to
 * avoid the 2026-08-14 Sonarr-SQLite-starvation incident), so most
 * calls would not find an arbitrary requested episode in it at all.
 * An explicit "do this one now" request has to resolve regardless of
 * where the rotating window currently sits.
 *
 * Returns null when Sonarr doesn't know the episode id, or the
 * episode has no file yet — there is nothing on disk for the ladder
 * to act on either way, and the route surfaces both as 404.
 */
private suspend fun resolveLadderCandidateById(
    sonarr: SonarrClient,
    priorityService: org.yoshiz.app.prioritarr.backend.priority.PriorityService,
    episodeId: Long,
): org.yoshiz.app.prioritarr.backend.reconcile.LadderCandidate? {
    val episode = sonarr.getEpisodeById(episodeId, includeEpisodeFile = true) ?: return null
    if (episode["hasFile"]?.jsonPrimitive?.contentOrNull != "true") return null
    val seriesId = episode["seriesId"]?.jsonPrimitive?.longOrNull ?: return null
    val filePath = (episode["episodeFile"] as? JsonObject)
        ?.get("path")?.jsonPrimitive?.contentOrNull ?: return null
    // Subtitle priority, NOT the cached download priority. The cached
    // value short-circuits to P5 for any series with nothing left to
    // grab, which is every series whose episode is already on disk —
    // so gating the Whisper rung on it could never fire. See
    // PriorityService.subtitlePriorityForSeries.
    val priority = priorityService.subtitlePriorityForSeries(seriesId)

    return org.yoshiz.app.prioritarr.backend.reconcile.LadderCandidate(
        videoPath = java.nio.file.Paths.get(filePath),
        seriesId = seriesId,
        episodeId = episodeId,
        priority = priority,
        audioLang = "ja",
    )
}

/**
 * Enumerate ladder candidates in prioritarr priority order (P1 first),
 * with the series-level scan itself bounded by [seriesCursor] —
 * independent of the `subLadderMaxPerSweep` episode budget.
 *
 * Sonarr is the source of episode identity because Bazarr's search
 * endpoint needs `seriesid` + `episodeid`, and matching on the
 * episodeFile path is the only robust link from a file on disk back to
 * an episode row.
 *
 * Priority comes from [Database.getPriorityCache] ONLY — never
 * `PriorityService.priorityForSeries`, which *computes* (and on a cold
 * cache, fans out per-series to Sonarr/Tautulli/Trakt) rather than just
 * reads. A series with no cached row sorts last (falls back to
 * priority 5, the same P3-adjacent default `PriorityService` itself
 * uses on a dependency failure); the `refresh-priorities` job warms the
 * cache on its own schedule.
 *
 * Bounding on series count (not just the episode budget) matters
 * because the episode budget alone doesn't bound anything in steady
 * state: once the library is caught up (every episode satisfied,
 * `next_retry_at` days out), `out` never fills, so a series-unbounded
 * loop would call `getEpisodes(includeEpisodeFile=true)` for every
 * series, every sweep — the exact fan-out that starved Sonarr's SQLite
 * in the 2026-08-14 incident. [seriesCursor] caps the scan at
 * `subLadderMaxSeriesPerSweep` series regardless, rotating through the
 * priority-sorted list sweep over sweep so the whole library still gets
 * covered eventually.
 */
internal suspend fun buildLadderCandidates(
    sonarr: SonarrClient,
    db: Database,
    s: org.yoshiz.app.prioritarr.backend.config.Settings,
    seriesCursor: java.util.concurrent.atomic.AtomicInteger,
): List<org.yoshiz.app.prioritarr.backend.reconcile.LadderCandidate> {
    val roots = s.subExtractPaths.map { it.trimEnd('/') }
    if (roots.isEmpty()) return emptyList()

    val allSeries = sonarr.getAllSeries().mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val id = o["id"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
        val path = o["path"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        if (roots.none { path == it || path.startsWith("$it/") }) return@mapNotNull null
        val cachedPriority = db.getPriorityCache(id)?.priority?.toInt() ?: 5
        Triple(id, path, cachedPriority)
    }.sortedBy { it.third }
    val size = allSeries.size
    if (size == 0) return emptyList()

    val maxSeries = s.intervals.subLadderMaxSeriesPerSweep.coerceAtLeast(0).coerceAtMost(size)
    if (maxSeries == 0) return emptyList()

    // Rotating window: this sweep scans [start, start+maxSeries), the next
    // sweep continues where this one left off, wrapping around at [size].
    // getAndAccumulate keeps the stored cursor small (always < size at the
    // time it was written) so it never grows unbounded across restarts.
    val rawStart = seriesCursor.getAndAccumulate(maxSeries) { cur, add -> (cur + add) % size }
    val start = rawStart % size
    val window = (0 until maxSeries).map { allSeries[(start + it) % size] }

    val out = mutableListOf<org.yoshiz.app.prioritarr.backend.reconcile.LadderCandidate>()
    val episodeBudget = s.intervals.subLadderMaxPerSweep.coerceAtLeast(0)
    for ((seriesId, _, priority) in window) {
        if (out.size >= episodeBudget) break
        for (el in sonarr.getEpisodes(seriesId, includeEpisodeFile = true)) {
            val o = el as? JsonObject ?: continue
            if (o["hasFile"]?.jsonPrimitive?.contentOrNull != "true") continue
            val epId = o["id"]?.jsonPrimitive?.longOrNull ?: continue
            val filePath = (o["episodeFile"] as? JsonObject)
                ?.get("path")?.jsonPrimitive?.contentOrNull ?: continue
            val due = db.getLadderState(epId)?.next_retry_at
            if (due != null && due > Database.nowIsoOffset()) continue
            if (out.size >= episodeBudget) break
            out += org.yoshiz.app.prioritarr.backend.reconcile.LadderCandidate(
                videoPath = java.nio.file.Paths.get(filePath),
                seriesId = seriesId,
                episodeId = epId,
                priority = priority,
                audioLang = "ja",
            )
        }
    }
    return out
}
