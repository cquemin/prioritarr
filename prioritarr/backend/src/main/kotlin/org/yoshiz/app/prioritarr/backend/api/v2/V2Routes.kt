package org.yoshiz.app.prioritarr.backend.api.v2

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.yoshiz.app.prioritarr.backend.app.AppState
import org.yoshiz.app.prioritarr.backend.app.appJson
import org.yoshiz.app.prioritarr.backend.clients.SABClient
import org.yoshiz.app.prioritarr.backend.config.NewArrivalConfig
import org.yoshiz.app.prioritarr.backend.errors.NotFoundException
import org.yoshiz.app.prioritarr.backend.liveSettings
import org.yoshiz.app.prioritarr.backend.errors.UpstreamUnreachableException
import org.yoshiz.app.prioritarr.backend.errors.ValidationException
import org.yoshiz.app.prioritarr.backend.mapping.refreshMappings
import org.yoshiz.app.prioritarr.backend.pagination.PaginatedEnvelope
import org.yoshiz.app.prioritarr.backend.pagination.pageParamsFrom
import org.yoshiz.app.prioritarr.backend.pagination.paginate
import org.yoshiz.app.prioritarr.backend.priority.PriorityResult
import org.yoshiz.app.prioritarr.backend.schemas.ActionResult
import org.yoshiz.app.prioritarr.backend.schemas.AuditEntry
import org.yoshiz.app.prioritarr.backend.schemas.BulkActionResult
import org.yoshiz.app.prioritarr.backend.schemas.BulkDownloadActionRequest
import org.yoshiz.app.prioritarr.backend.schemas.BandwidthStatus
import org.yoshiz.app.prioritarr.backend.schemas.P5RatchetRequest
import org.yoshiz.app.prioritarr.backend.schemas.P5RatchetResponse
import org.yoshiz.app.prioritarr.backend.schemas.P5RatchetSeasonInfo
import org.yoshiz.app.prioritarr.backend.schemas.P5RatchetSeriesStatus
import org.yoshiz.app.prioritarr.backend.schemas.BulkItemResult
import org.yoshiz.app.prioritarr.backend.schemas.DownloadLogEntry
import org.yoshiz.app.prioritarr.backend.schemas.DownloadLogsResponse
import org.yoshiz.app.prioritarr.backend.schemas.ExternalLinks
import org.yoshiz.app.prioritarr.backend.schemas.InjectSeriesMappingRequest
import org.yoshiz.app.prioritarr.backend.schemas.ManagedDownloadWire
import org.yoshiz.app.prioritarr.backend.schemas.MappingSnapshot
import org.yoshiz.app.prioritarr.backend.schemas.NewArrivalRequest
import org.yoshiz.app.prioritarr.backend.schemas.NewArrivalResponse
import org.yoshiz.app.prioritarr.backend.schemas.PriorityResultWire
import org.yoshiz.app.prioritarr.backend.schemas.LibrarySyncReport
import org.yoshiz.app.prioritarr.backend.schemas.ManagedDownloadPreview
import org.yoshiz.app.prioritarr.backend.schemas.MatchedEpisode
import org.yoshiz.app.prioritarr.backend.schemas.OrphanAuditRow
import org.yoshiz.app.prioritarr.backend.schemas.OrphanBulkResult
import org.yoshiz.app.prioritarr.backend.schemas.OrphanPathOutcome
import org.yoshiz.app.prioritarr.backend.schemas.OrphanPathsRequest
import org.yoshiz.app.prioritarr.backend.schemas.OrphanProbeResult
import org.yoshiz.app.prioritarr.backend.schemas.OrphanRenameRequest
import org.yoshiz.app.prioritarr.backend.schemas.OrphanRenameResult
import org.yoshiz.app.prioritarr.backend.schemas.PriorityPreviewEntry
import org.yoshiz.app.prioritarr.backend.schemas.PriorityPreviewRequest
import org.yoshiz.app.prioritarr.backend.schemas.PriorityPreviewResponse
import org.yoshiz.app.prioritarr.backend.schemas.SearchHit
import org.yoshiz.app.prioritarr.backend.schemas.SearchResponse
import org.yoshiz.app.prioritarr.backend.schemas.BulkProtectUnmonitorResponse
import org.yoshiz.app.prioritarr.backend.schemas.JobRunWire
import org.yoshiz.app.prioritarr.backend.schemas.ProtectUnmonitorResponse
import org.yoshiz.app.prioritarr.backend.schemas.SeriesDetail
import org.yoshiz.app.prioritarr.backend.sync.SyncDirection
import org.yoshiz.app.prioritarr.backend.schemas.SeriesSummary
import org.yoshiz.app.prioritarr.backend.schemas.SeriesSyncReport
import org.yoshiz.app.prioritarr.backend.schemas.SettingsRedacted
import io.ktor.server.request.receive

private fun PriorityResult.toWire() = PriorityResultWire(priority, label, reason)

private fun redactSecret(v: String?): String? = if (v.isNullOrBlank()) v else "***"

/**
 * Compute an absolute ISO-8601 expiry timestamp from a Trakt token
 * payload's `created_at` (epoch seconds) + `expires_in` (seconds).
 * Falls back to "now + expires_in" when created_at is absent.
 */
private fun computeExpiresAt(tokens: JsonObject): String {
    val expiresIn = tokens["expires_in"]?.jsonPrimitive?.longOrNull ?: 0L
    val createdAt = tokens["created_at"]?.jsonPrimitive?.longOrNull
    val base = if (createdAt != null) java.time.Instant.ofEpochSecond(createdAt) else java.time.Instant.now()
    return base.plusSeconds(expiresIn).toString()
}

/** Pull `created_at` (epoch seconds) from a Trakt token payload, or now() as fallback. */
private fun computeIssuedAt(tokens: JsonObject): String {
    val createdAt = tokens["created_at"]?.jsonPrimitive?.longOrNull
    return (if (createdAt != null) java.time.Instant.ofEpochSecond(createdAt) else java.time.Instant.now())
        .toString()
}

/**
 * Merge Trakt token payload into the persisted settings override so the
 * next container start picks up the fresh creds. Echoes the full
 * existing override + the new fields so partial updates accumulate.
 */
private fun persistTraktTokens(
    state: org.yoshiz.app.prioritarr.backend.app.AppState,
    tokens: JsonObject,
) {
    val existing = state.db.getSettingsOverride()?.let { raw ->
        try { Json.decodeFromString(org.yoshiz.app.prioritarr.backend.config.EditableSettings.serializer(), raw) }
        catch (_: Exception) { org.yoshiz.app.prioritarr.backend.config.EditableSettings() }
    } ?: org.yoshiz.app.prioritarr.backend.config.EditableSettings()
    val merged = existing.copy(
        traktAccessToken = tokens["access_token"]?.jsonPrimitive?.contentOrNull ?: existing.traktAccessToken,
        traktRefreshToken = tokens["refresh_token"]?.jsonPrimitive?.contentOrNull ?: existing.traktRefreshToken,
        traktTokenExpiresAt = computeExpiresAt(tokens),
        traktTokenIssuedAt = computeIssuedAt(tokens),
    )
    state.db.setSettingsOverride(Json.encodeToString(
        org.yoshiz.app.prioritarr.backend.config.EditableSettings.serializer(),
        merged,
    ))
    state.eventBus.publish("trakt-token-updated", kotlinx.serialization.json.JsonNull)
}

private fun parseSyncDirection(raw: String?): SyncDirection = when (raw?.lowercase()) {
    null, "", "both" -> SyncDirection.BOTH
    "plex-to-trakt", "plex_to_trakt" -> SyncDirection.PLEX_TO_TRAKT
    "trakt-to-plex", "trakt_to_plex" -> SyncDirection.TRAKT_TO_PLEX
    else -> throw ValidationException("direction", "must be one of: both, plex-to-trakt, trakt-to-plex")
}

/**
 * Merge a patch onto the existing override blob. For each field, the
 * patch value wins if non-null; otherwise the existing value (which
 * may itself be null) is kept. This is what lets the UI send only the
 * fields the user actually edited without nuking the rest.
 */
private fun mergeEditable(
    existing: org.yoshiz.app.prioritarr.backend.config.EditableSettings,
    patch: org.yoshiz.app.prioritarr.backend.config.EditableSettings,
): org.yoshiz.app.prioritarr.backend.config.EditableSettings = existing.copy(
    sonarrUrl = patch.sonarrUrl ?: existing.sonarrUrl,
    sonarrApiKey = patch.sonarrApiKey ?: existing.sonarrApiKey,
    tautulliUrl = patch.tautulliUrl ?: existing.tautulliUrl,
    tautulliApiKey = patch.tautulliApiKey ?: existing.tautulliApiKey,
    qbitUrl = patch.qbitUrl ?: existing.qbitUrl,
    qbitUsername = patch.qbitUsername ?: existing.qbitUsername,
    qbitPassword = patch.qbitPassword ?: existing.qbitPassword,
    sabUrl = patch.sabUrl ?: existing.sabUrl,
    sabApiKey = patch.sabApiKey ?: existing.sabApiKey,
    plexUrl = patch.plexUrl ?: existing.plexUrl,
    plexToken = patch.plexToken ?: existing.plexToken,
    tdarrUrl = patch.tdarrUrl ?: existing.tdarrUrl,
    tdarrApiKey = patch.tdarrApiKey ?: existing.tdarrApiKey,
    tdarrPauseEnabled = patch.tdarrPauseEnabled ?: existing.tdarrPauseEnabled,
    tdarrPauseMinutes = patch.tdarrPauseMinutes ?: existing.tdarrPauseMinutes,
    sonarrWatchdogEnabled = patch.sonarrWatchdogEnabled ?: existing.sonarrWatchdogEnabled,
    sonarrWatchdogIntervalMinutes = patch.sonarrWatchdogIntervalMinutes ?: existing.sonarrWatchdogIntervalMinutes,
    sonarrWatchdogStallMinutes = patch.sonarrWatchdogStallMinutes ?: existing.sonarrWatchdogStallMinutes,
    sonarrWatchdogRestartGraceMinutes = patch.sonarrWatchdogRestartGraceMinutes ?: existing.sonarrWatchdogRestartGraceMinutes,
    sonarrWatchdogCooldownMinutes = patch.sonarrWatchdogCooldownMinutes ?: existing.sonarrWatchdogCooldownMinutes,
    plexWatchdogEnabled = patch.plexWatchdogEnabled ?: existing.plexWatchdogEnabled,
    plexWatchdogIntervalMinutes = patch.plexWatchdogIntervalMinutes ?: existing.plexWatchdogIntervalMinutes,
    plexWatchdogGraceMinutes = patch.plexWatchdogGraceMinutes ?: existing.plexWatchdogGraceMinutes,
    plexWatchdogAnalyzeWaitMinutes = patch.plexWatchdogAnalyzeWaitMinutes ?: existing.plexWatchdogAnalyzeWaitMinutes,
    plexWatchdogCooldownMinutes = patch.plexWatchdogCooldownMinutes ?: existing.plexWatchdogCooldownMinutes,
    plexWatchdogRecentItems = patch.plexWatchdogRecentItems ?: existing.plexWatchdogRecentItems,
    qbitWatchdogEnabled = patch.qbitWatchdogEnabled ?: existing.qbitWatchdogEnabled,
    qbitWatchdogPauseSearches = patch.qbitWatchdogPauseSearches ?: existing.qbitWatchdogPauseSearches,
    qbitWatchdogIntervalMinutes = patch.qbitWatchdogIntervalMinutes ?: existing.qbitWatchdogIntervalMinutes,
    qbitWatchdogGraceMinutes = patch.qbitWatchdogGraceMinutes ?: existing.qbitWatchdogGraceMinutes,
    qbitWatchdogCooldownMinutes = patch.qbitWatchdogCooldownMinutes ?: existing.qbitWatchdogCooldownMinutes,
    importBlockedResolverEnabled = patch.importBlockedResolverEnabled ?: existing.importBlockedResolverEnabled,
    importBlockedResolverMinutes = patch.importBlockedResolverMinutes ?: existing.importBlockedResolverMinutes,
    traktClientId = patch.traktClientId ?: existing.traktClientId,
    traktClientSecret = patch.traktClientSecret ?: existing.traktClientSecret,
    traktAccessToken = patch.traktAccessToken ?: existing.traktAccessToken,
    traktRefreshToken = patch.traktRefreshToken ?: existing.traktRefreshToken,
    traktTokenExpiresAt = patch.traktTokenExpiresAt ?: existing.traktTokenExpiresAt,
    traktTokenIssuedAt = patch.traktTokenIssuedAt ?: existing.traktTokenIssuedAt,
    dryRun = patch.dryRun ?: existing.dryRun,
    logLevel = patch.logLevel ?: existing.logLevel,
    uiOrigin = patch.uiOrigin ?: existing.uiOrigin,
    traktUnmonitorEnabled = patch.traktUnmonitorEnabled ?: existing.traktUnmonitorEnabled,
    traktUnmonitorIntervalHours = patch.traktUnmonitorIntervalHours ?: existing.traktUnmonitorIntervalHours,
    traktUnmonitorSkipSpecials = patch.traktUnmonitorSkipSpecials ?: existing.traktUnmonitorSkipSpecials,
    traktUnmonitorProtectTag = patch.traktUnmonitorProtectTag ?: existing.traktUnmonitorProtectTag,
    reconcileMinutes = patch.reconcileMinutes ?: existing.reconcileMinutes,
    backfillSweepHours = patch.backfillSweepHours ?: existing.backfillSweepHours,
    cutoffSweepHours = patch.cutoffSweepHours ?: existing.cutoffSweepHours,
    backfillMaxSearchesPerSweep = patch.backfillMaxSearchesPerSweep ?: existing.backfillMaxSearchesPerSweep,
    backfillDelayBetweenSearchesSeconds = patch.backfillDelayBetweenSearchesSeconds ?: existing.backfillDelayBetweenSearchesSeconds,
    cutoffMaxSearchesPerSweep = patch.cutoffMaxSearchesPerSweep ?: existing.cutoffMaxSearchesPerSweep,
    backfillP1P2MaxPerSweep = patch.backfillP1P2MaxPerSweep ?: existing.backfillP1P2MaxPerSweep,
    backfillP1P2CooldownMinutes = patch.backfillP1P2CooldownMinutes ?: existing.backfillP1P2CooldownMinutes,
    backfillP1P2FollowupEpisodes = patch.backfillP1P2FollowupEpisodes ?: existing.backfillP1P2FollowupEpisodes,
    refreshMappingsMinutes = patch.refreshMappingsMinutes ?: existing.refreshMappingsMinutes,
    refreshSeriesCacheMinutes = patch.refreshSeriesCacheMinutes ?: existing.refreshSeriesCacheMinutes,
    refreshEpisodeCacheMinutes = patch.refreshEpisodeCacheMinutes ?: existing.refreshEpisodeCacheMinutes,
    refreshPrioritiesMinutes = patch.refreshPrioritiesMinutes ?: existing.refreshPrioritiesMinutes,
    queueJanitorMinutes = patch.queueJanitorMinutes ?: existing.queueJanitorMinutes,
    unmonitoredReaperMinutes = patch.unmonitoredReaperMinutes ?: existing.unmonitoredReaperMinutes,
    traktTokenRefreshHours = patch.traktTokenRefreshHours ?: existing.traktTokenRefreshHours,
    orphanReaperIntervalMinutes = patch.orphanReaperIntervalMinutes ?: existing.orphanReaperIntervalMinutes,
    orphanReaperPaths = patch.orphanReaperPaths ?: existing.orphanReaperPaths,
    orphanReaperDedupeCopies = patch.orphanReaperDedupeCopies ?: existing.orphanReaperDedupeCopies,
    subExtractReplaceCorrupt = patch.subExtractReplaceCorrupt ?: existing.subExtractReplaceCorrupt,
    archiveIntervalHours = patch.archiveIntervalHours ?: existing.archiveIntervalHours,
)

fun Route.v2Routes(state: AppState) {
    // ---- SSE ----
    eventsRoute(state)

    // ---- Stats ----
    statsRoute(state)

    // ---- Health (banner) ----
    healthProvidersRoute(state)

    // ---- Reads ----

    route("/series") {
        get {
            val params = pageParamsFrom(call, allowedSorts = setOf("priority", "title", "id"), defaultSort = "priority")
            // Read-model: series list comes straight from local series_cache
            // (populated by the refreshSeriesCache background job). Pure SQL +
            // in-memory map lookups, no upstream calls in the request path.
            val all = state.db.q.listSeriesCache().executeAsList()
            val allDownloads = state.db.listManagedDownloads()
            val downloadsBySeries: Map<Long, List<org.yoshiz.app.prioritarr.backend.database.Managed_downloads>> =
                allDownloads.groupBy { it.series_id }
            val cacheBySeries = state.db.q.listPriorityCache()
                .executeAsList()
                .associateBy { it.series_id }
            val rows = all.map { row ->
                val cache = cacheBySeries[row.id]
                val dls = downloadsBySeries[row.id].orEmpty()
                SeriesSummary(
                    id = row.id,
                    title = row.title,
                    titleSlug = null,  // filled only by the detail endpoint (cheaper this way)
                    tvdbId = row.tvdb_id,
                    priority = cache?.priority?.toInt(),
                    label = cache?.let { "P${it.priority}" },
                    reason = cache?.reason,
                    computedAt = cache?.computed_at,
                    managedDownloadCount = dls.size,
                    clients = dls.map { it.client }.distinct().sorted(),
                    pausedCount = dls.count { it.paused_by_us == 1L },
                )
            }

            val sorted = when (params.sort) {
                "title" -> rows.sortedBy { it.title }
                "id" -> rows.sortedBy { it.id }
                else -> rows.sortedBy { it.priority ?: Int.MAX_VALUE }
            }.let { if (params.sortDir == org.yoshiz.app.prioritarr.backend.pagination.SortDir.DESC) it.reversed() else it }

            call.respond(paginate(sorted, params))
        }

        get("/{id}") {
            val id = call.parameters["id"]?.toLongOrNull()
                ?: throw ValidationException("id", "must be a number")
            val seriesObj = try {
                state.sonarr.getSeries(id)
            } catch (e: Exception) {
                throw NotFoundException("series $id not found in Sonarr")
            }
            // Some upstream stacks (incl. the WireMock stub) return 200
            // with an arbitrary body for unknown ids. Validate the returned
            // id matches what we asked for, else treat as not found.
            val returnedId = seriesObj["id"]?.jsonPrimitive?.longOrNull
            if (returnedId != id) throw NotFoundException("series $id not found in Sonarr")
            val title = seriesObj["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val titleSlug = seriesObj["titleSlug"]?.jsonPrimitive?.contentOrNull
            val tvdbId = seriesObj["tvdbId"]?.jsonPrimitive?.longOrNull
            // Recompute-on-miss: a just-invalidated row (e.g. right after
            // an import) would otherwise surface as a blank priority until
            // the next refresh-priorities batch. priorityForSeries
            // recomputes + re-caches, so the immediately-following read
            // returns the fresh value.
            val cache = state.db.getPriorityCache(id)
                ?: run {
                    runCatching { state.priorityService.priorityForSeries(id) }
                    state.db.getPriorityCache(id)
                }
            val managed = state.db.listManagedDownloads().filter { it.series_id == id }

            // Fetch live state for this series' downloads so the UI
            // can show "actually paused / downloading / stalled /
            // errored" distinct from "pausedByUs". Single call per
            // client (small payload); if it fails we gracefully fall
            // back to null fields.
            val liveByClientId: Map<String, LiveDownloadState> = fetchLiveStates(state, managed)

            // Fetch episodes once so we can (a) resolve episodeIds to
            // SxxExx + title labels and (b) pick the "next wanted"
            // episode for the drawer's no-downloads fallback.
            val episodes = try { state.sonarr.getEpisodes(id) } catch (_: Exception) { kotlinx.serialization.json.JsonArray(emptyList()) }
            val episodeById: Map<Long, kotlinx.serialization.json.JsonObject> = episodes
                .mapNotNull { el ->
                    val obj = el.jsonObject
                    val epId = obj["id"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
                    epId to obj
                }.toMap()
            fun labelFor(epId: Long): String? {
                val ep = episodeById[epId] ?: return null
                val s = ep["seasonNumber"]?.jsonPrimitive?.longOrNull?.toInt() ?: return null
                val n = ep["episodeNumber"]?.jsonPrimitive?.longOrNull?.toInt() ?: return null
                val t = ep["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
                return if (t.isNotBlank()) "S%02dE%02d %s".format(s, n, t) else "S%02dE%02d".format(s, n)
            }
            val nextWanted: org.yoshiz.app.prioritarr.backend.schemas.WantedEpisodeWire? = run {
                // Prefer the earliest aired+monitored+!hasFile (real
                // backfill candidate); fall back to the earliest
                // unaired monitored episode (upcoming release).
                val now = java.time.Instant.now()
                val monitored = episodes.mapNotNull { el ->
                    val obj = el.jsonObject
                    if (obj["monitored"]?.jsonPrimitive?.booleanOrNull != true) return@mapNotNull null
                    val s = obj["seasonNumber"]?.jsonPrimitive?.longOrNull?.toInt() ?: return@mapNotNull null
                    if (s == 0) return@mapNotNull null
                    obj
                }
                fun airInstant(obj: kotlinx.serialization.json.JsonObject): java.time.Instant? =
                    obj["airDateUtc"]?.jsonPrimitive?.contentOrNull
                        ?.let { runCatching { java.time.OffsetDateTime.parse(it).toInstant() }.getOrNull() }
                val aired = monitored.filter {
                    val t = airInstant(it) ?: return@filter false
                    t <= now && it["hasFile"]?.jsonPrimitive?.booleanOrNull != true
                }.sortedBy { airInstant(it) }
                val upcoming = monitored.filter {
                    val t = airInstant(it) ?: return@filter false
                    t > now
                }.sortedBy { airInstant(it) }
                val chosen = aired.firstOrNull() ?: upcoming.firstOrNull()
                chosen?.let { obj ->
                    val s = obj["seasonNumber"]!!.jsonPrimitive.content.toInt()
                    val n = obj["episodeNumber"]!!.jsonPrimitive.content.toInt()
                    org.yoshiz.app.prioritarr.backend.schemas.WantedEpisodeWire(
                        season = s,
                        number = n,
                        title = obj["title"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        airDateUtc = obj["airDateUtc"]?.jsonPrimitive?.contentOrNull,
                        hasFile = obj["hasFile"]?.jsonPrimitive?.booleanOrNull == true,
                    )
                }
            }

            val downloadWires = managed.map { row ->
                val live = liveByClientId[row.client + ":" + row.client_id]
                val epIds = parseEpisodeIds(row.episode_ids)
                ManagedDownloadWire(
                    client = row.client,
                    clientId = row.client_id,
                    seriesId = row.series_id,
                    seriesTitle = title,
                    episodeIds = epIds,
                    initialPriority = row.initial_priority.toInt(),
                    currentPriority = row.current_priority.toInt(),
                    pausedByUs = row.paused_by_us == 1L,
                    firstSeenAt = row.first_seen_at,
                    lastReconciledAt = row.last_reconciled_at,
                    liveState = live?.state,
                    liveErrorMessage = live?.errorMessage,
                    clientUrl = buildClientDeepLink(state.settings.uiOrigin, row.client, row.client_id),
                    episodeLabels = epIds.mapNotNull { labelFor(it) },
                )
            }

            val summary = SeriesSummary(
                id = id,
                title = title,
                titleSlug = titleSlug,
                tvdbId = tvdbId,
                priority = cache?.priority?.toInt(),
                label = cache?.let { "P${it.priority}" },
                reason = cache?.reason,
                computedAt = cache?.computed_at,
                managedDownloadCount = managed.size,
                clients = managed.map { it.client }.distinct().sorted(),
                pausedCount = managed.count { it.paused_by_us == 1L },
            )
            val priority = cache?.let {
                PriorityResultWire(it.priority.toInt(), "P${it.priority}", it.reason.orEmpty())
            }
            val plexKey = state.mappings.plexKeyForSeriesId(id)
            val links = buildExternalLinks(
                origin = state.settings.uiOrigin,
                titleSlug = titleSlug,
                tvdbId = tvdbId,
                plexKey = plexKey,
                hasQbit = managed.any { it.client == org.yoshiz.app.prioritarr.backend.DownloadClientName.QBIT.wire },
                hasSab = managed.any { it.client == org.yoshiz.app.prioritarr.backend.DownloadClientName.SAB.wire },
            )
            // Resolve the protect-unmonitor state from the Sonarr
            // series row's `tags` array. Cheap — tags list is small
            // and we already have seriesObj in hand. On lookup error
            // default to false rather than blocking the response.
            val protectedFromUnmonitor = run {
                val label = state.settings.traktUnmonitor.protectTag
                if (label.isBlank()) return@run false
                val tagIds = (seriesObj["tags"] as? kotlinx.serialization.json.JsonArray)
                    ?.mapNotNull { it.jsonPrimitive.longOrNull?.toInt() }
                    ?: return@run false
                if (tagIds.isEmpty()) return@run false
                val protectTagId = runCatching { state.sonarr.getOrCreateTag(label) }.getOrNull()
                    ?: return@run false
                protectTagId in tagIds
            }
            call.respond(SeriesDetail(
                summary = summary,
                priority = priority,
                cacheExpiresAt = cache?.expires_at,
                recentAudit = state.db.listAudit(seriesId = id, limit = 10),
                downloads = downloadWires,
                externalLinks = links,
                nextWantedEpisode = nextWanted,
                protectedFromUnmonitor = protectedFromUnmonitor,
            ))
        }

        // Per-provider watch status — how many episodes each watch
        // source (tautulli / plex / trakt) thinks are watched, plus
        // latest watched timestamp. Drives the drawer's watch-status
        // table and the sync-button "needed vs. in sync" decision.
        get("/{id}/watch-status") {
            val id = call.parameters["id"]?.toLongOrNull()
                ?: throw ValidationException("id", "must be a number")
            val statuses = state.priorityService.perProviderWatchStatus(id)
            call.respond(statuses)
        }

        // Per-series cross-source sync. Symmetric: pushes any episodes
        // Plex has watched but Trakt doesn't (and vice versa) so both
        // sides agree on the watch set. Idempotent — re-running is a
        // no-op once both sides converge.
        //
        // ?dryRun=true forces a non-destructive run regardless of the
        // global setting — the report still enumerates everything that
        // would be pushed, but no scrobble / sync/history call fires.
        post("/{id}/sync") {
            val id = call.parameters["id"]?.toLongOrNull()
                ?: throw ValidationException("id", "must be a number")
            val dryRun = call.request.queryParameters["dryRun"]?.equals("true", ignoreCase = true)
                ?: state.settings.dryRun
            val direction = parseSyncDirection(call.request.queryParameters["direction"])
            val report = state.crossSourceSync.syncSeries(id, dryRun = dryRun, direction = direction)
            state.eventBus.publish(
                "series-synced",
                Json.encodeToJsonElement(SeriesSyncReport.serializer(), report),
            )
            call.respond(report)
        }

        post("/{id}/recompute") {
            val id = call.parameters["id"]?.toLongOrNull()
                ?: throw ValidationException("id", "must be a number")
            val existing = try {
                state.sonarr.getSeries(id)
            } catch (e: Exception) {
                throw NotFoundException("series $id not found in Sonarr")
            }
            if (existing["id"]?.jsonPrimitive?.longOrNull != id) {
                throw NotFoundException("series $id not found in Sonarr")
            }
            if (!state.settings.dryRun) {
                state.db.invalidatePriorityCache(id)
            }
            val result = state.priorityService.priorityForSeries(id)
            state.eventBus.publish("priority-recomputed", Json.encodeToJsonElement(
                PriorityResultWire.serializer(), result.toWire()
            ))
            call.respond(ActionResult(
                ok = true,
                dryRun = state.settings.dryRun,
                priority = result.toWire(),
                message = if (state.settings.dryRun) "dry-run: cache not cleared" else null,
            ))
        }

        // Per-series P5 ratchet tile — current backfill season, cooldowns,
        // and strategy for the series detail drawer. Pure SELECT; no side
        // effects. Returns P5RatchetSeriesStatus (all seasons with missing
        // episodes, ascending seasonNumber; currentSeason = lowest eligible).
        get("/{id}/p5-ratchet") {
            val seriesId = call.parameters["id"]?.toLongOrNull()
                ?: return@get call.respond(HttpStatusCode.BadRequest, "missing or invalid id")

            val cfg = state.p5RatchetSource.current()
            val priorityRow = state.db.getPriorityCache(seriesId)
            val isP5 = priorityRow?.priority == 5L

            // Ratchet active = enabled && bandwidth-saturated against the configured threshold.
            // Mirrors the computation in GET /settings/p5-ratchet.
            val bandwidth = state.bandwidthSource.current()
            val totalBps = state.downloadTelemetry.observedPeakTotalBps()
            val ratchetBw = cfg.bandwidthThresholdPct?.let { bandwidth.copy(utilisationThresholdPct = it) } ?: bandwidth
            val ratchetActive = cfg.enabled &&
                org.yoshiz.app.prioritarr.backend.enforcement.BandwidthPolicy
                    .utilisationExceedsThreshold(ratchetBw, totalBps)

            // Build per-season missing counts from Sonarr's per-series episode list.
            val episodes = try { state.sonarr.getEpisodes(seriesId) } catch (_: Exception) {
                kotlinx.serialization.json.JsonArray(emptyList())
            }
            val missingBySeason: Map<Int, Int> = episodes
                .map { it.jsonObject }
                .filter { ep ->
                    (ep["monitored"]?.jsonPrimitive?.booleanOrNull ?: false) &&
                        !(ep["hasFile"]?.jsonPrimitive?.booleanOrNull ?: true)
                }
                .filter { ep ->
                    (ep["seasonNumber"]?.jsonPrimitive?.intOrNull ?: -1) >= (if (cfg.includeSpecials) 0 else 1)
                }
                .groupingBy { ep -> ep["seasonNumber"]!!.jsonPrimitive.int }
                .eachCount()

            val attemptsBySeason: Map<Int, org.yoshiz.app.prioritarr.backend.database.Database.P5SweepAttempt> =
                state.db.listP5AttemptsForSeries(seriesId).associateBy { it.seasonNumber }

            val nowSec = System.currentTimeMillis() / 1000L
            val cooldownSec = cfg.searchCooldownHours * 3600L
            val longCooldownSec = cfg.longCooldownHours * 3600L

            val seasons: List<P5RatchetSeasonInfo> = missingBySeason.entries
                .sortedBy { it.key }
                .map { (seasonNumber, missingCount) ->
                    val attempt = attemptsBySeason[seasonNumber]
                    val lastAttemptedAtIso = attempt?.lastAttemptedAt?.let {
                        java.time.Instant.ofEpochSecond(it).toString()
                    }
                    val counter = attempt?.consecutiveEmptyAttempts ?: 0
                    val (status: String, retryAt: String?) = when {
                        attempt == null -> "eligible" to null
                        counter >= cfg.escalationThreshold &&
                            attempt.lastAttemptedAt + longCooldownSec > nowSec ->
                            "long_cooldown" to java.time.Instant.ofEpochSecond(
                                attempt.lastAttemptedAt + longCooldownSec).toString()
                        attempt.lastAttemptedAt + cooldownSec > nowSec ->
                            "cooling" to java.time.Instant.ofEpochSecond(
                                attempt.lastAttemptedAt + cooldownSec).toString()
                        else -> "eligible" to null
                    }
                    val nextStrategy: String? = if (status == "eligible") {
                        if (counter >= 2) "episode" else "season"
                    } else null
                    P5RatchetSeasonInfo(
                        seasonNumber = seasonNumber,
                        missingCount = missingCount,
                        lastAttemptedAt = lastAttemptedAtIso,
                        consecutiveEmptyAttempts = counter,
                        status = status,
                        nextStrategy = nextStrategy,
                        retryAt = retryAt,
                    )
                }

            // Current season = lowest-seasonNumber eligible season.
            val currentSeason = seasons.firstOrNull { it.status == "eligible" }

            call.respond(P5RatchetSeriesStatus(
                seriesId = seriesId,
                isP5 = isP5,
                ratchetEnabled = cfg.enabled,
                ratchetActive = ratchetActive,
                currentSeason = currentSeason,
                seasons = seasons,
            ))
        }
    }

    // ---- Downloads ----

    route("/downloads") {
        get {
            val params = pageParamsFrom(call, allowedSorts = setOf("clientId", "seriesId", "lastReconciledAt"), defaultSort = "lastReconciledAt", defaultDir = org.yoshiz.app.prioritarr.backend.pagination.SortDir.DESC)
            val clientFilter = call.request.queryParameters["client"]
            // Title lookup served from local series_cache — no upstream call.
            val titleById: Map<Long, String> = state.db.q.listSeriesCache()
                .executeAsList()
                .associate { it.id to it.title }
            val rows = state.db.listManagedDownloads(clientFilter).map { row ->
                ManagedDownloadWire(
                    client = row.client,
                    clientId = row.client_id,
                    seriesId = row.series_id,
                    seriesTitle = titleById[row.series_id],
                    episodeIds = parseEpisodeIds(row.episode_ids),
                    initialPriority = row.initial_priority.toInt(),
                    currentPriority = row.current_priority.toInt(),
                    pausedByUs = row.paused_by_us == 1L,
                    firstSeenAt = row.first_seen_at,
                    lastReconciledAt = row.last_reconciled_at,
                )
            }
            val sorted = when (params.sort) {
                "clientId" -> rows.sortedBy { it.clientId }
                "seriesId" -> rows.sortedBy { it.seriesId }
                else -> rows.sortedBy { it.lastReconciledAt }
            }.let { if (params.sortDir == org.yoshiz.app.prioritarr.backend.pagination.SortDir.DESC) it.reversed() else it }
            call.respond(paginate(sorted, params))
        }

        get("/{client}/{clientId}") {
            val client = call.parameters["client"]!!
            val clientId = call.parameters["clientId"]!!
            val row = state.db.getManagedDownload(client, clientId)
                ?: throw NotFoundException("managed_download $client/$clientId not found")
            val title = try {
                state.sonarr.getSeries(row.series_id)["title"]?.jsonPrimitive?.contentOrNull
            } catch (_: Exception) { null }
            call.respond(ManagedDownloadWire(
                client = row.client,
                clientId = row.client_id,
                seriesId = row.series_id,
                seriesTitle = title,
                episodeIds = parseEpisodeIds(row.episode_ids),
                initialPriority = row.initial_priority.toInt(),
                currentPriority = row.current_priority.toInt(),
                pausedByUs = row.paused_by_us == 1L,
                firstSeenAt = row.first_seen_at,
                lastReconciledAt = row.last_reconciled_at,
            ))
        }

        delete("/{client}/{clientId}") {
            val client = call.parameters["client"]!!
            val clientId = call.parameters["clientId"]!!
            if (state.db.getManagedDownload(client, clientId) == null) {
                throw NotFoundException("managed_download $client/$clientId not found")
            }
            state.db.deleteManagedDownload(client, clientId)
            state.eventBus.publish(
                "download-untracked",
                Json.parseToJsonElement("""{"client":"$client","client_id":"$clientId"}"""),
            )
            call.respond(ActionResult(ok = true, message = "untracked"))
        }

        // ---- Actions ----
        // Per-download log surface. Greps Sonarr's log for mentions
        // of the clientId (hash or nzo_id) — Sonarr logs grab +
        // import activity with the downloadId embedded so this
        // usually catches "Grabbed release X", "Import failed:
        // cannot match episode", "Release rejected: not an upgrade",
        // etc. For SAB: also emits history.fail_message when
        // applicable. For qBit: the global log has no per-item
        // indexing, so only Sonarr logs appear for qBit items.
        get("/{client}/{clientId}/logs") {
            val client = call.parameters["client"]!!
            val clientId = call.parameters["clientId"]!!
            val entries = mutableListOf<DownloadLogEntry>()

            // Sonarr-side log grep
            try {
                val records = state.sonarr.getLogs(pageSize = 500)
                for (r in records) {
                    val obj = (r as? JsonObject) ?: continue
                    val msg = obj["message"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val exc = obj["exception"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val full = listOf(msg, exc).filter { it.isNotBlank() }.joinToString(" | ")
                    if (full.isEmpty()) continue
                    if (!full.contains(clientId, ignoreCase = true)) continue
                    entries += DownloadLogEntry(
                        ts = obj["time"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        source = "sonarr",
                        level = obj["level"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        message = full.take(500),
                    )
                }
            } catch (_: Exception) { /* best effort */ }

            // SAB history entry — surfaces fail_message for failed jobs
            if (client == org.yoshiz.app.prioritarr.backend.DownloadClientName.SAB.wire) {
                try {
                    for (h in state.sab.getHistory(limit = 200)) {
                        val obj = (h as? JsonObject) ?: continue
                        val nzo = obj["nzo_id"]?.jsonPrimitive?.contentOrNull
                        if (nzo != clientId) continue
                        val status = obj["status"]?.jsonPrimitive?.contentOrNull ?: ""
                        val fail = obj["fail_message"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                        val completed = obj["completed"]?.jsonPrimitive?.longOrNull
                        val ts = completed?.let { java.time.Instant.ofEpochSecond(it).toString() } ?: ""
                        entries += DownloadLogEntry(
                            ts = ts,
                            source = "sab",
                            level = if (fail != null) "error" else "info",
                            message = listOfNotNull(status.takeIf { it.isNotBlank() }, fail).joinToString(" — "),
                        )
                    }
                } catch (_: Exception) { /* best effort */ }
            }

            // Newest-first, capped for UI rendering
            val sorted = entries.sortedByDescending { it.ts }.take(100)
            call.respond(DownloadLogsResponse(client = client, clientId = clientId, entries = sorted))
        }

        post("/{client}/{clientId}/actions/{action}") {
            val client = call.parameters["client"]!!
            val clientId = call.parameters["clientId"]!!
            val action = call.parameters["action"]!!
            val row = state.db.getManagedDownload(client, clientId)
                ?: throw NotFoundException("managed_download $client/$clientId not found")

            if (action == "pause" && row.paused_by_us == 1L) {
                call.respond(ActionResult(ok = true, alreadyPaused = true))
                return@post
            }

            if (state.settings.dryRun) {
                state.db.appendAudit(
                    action = org.yoshiz.app.prioritarr.backend.AuditAction.DRY_RUN_ACTION,
                    seriesId = row.series_id,
                    client = client,
                    clientId = clientId,
                    details = Json.parseToJsonElement("""{"requested_action":"$action"}"""),
                )
                call.respond(ActionResult(ok = true, dryRun = true, message = action))
                return@post
            }

            // Dispatch via the DownloadClient registry so adding a
            // third downloader (Transmission/NZBGet) doesn't require
            // touching this switch — new clients register themselves
            // in AppState.downloadClients and flow through here.
            val dc = state.downloadClients[client]
                ?: throw ValidationException("client", "unknown client '$client' (known: ${state.downloadClients.keys.joinToString()})")
            try {
                when (action) {
                    "pause" -> dc.pauseOne(clientId)
                    "resume" -> dc.resumeOne(clientId)
                    "boost" -> dc.boostOne(clientId)
                    "demote" -> dc.demoteOne(clientId)
                    // "delete" removes from the client AND deletes the
                    // file bytes on disk. Also clears the managed_downloads
                    // row so the UI stops listing it. Destructive — the UI
                    // gates this behind a confirmation.
                    "delete" -> {
                        dc.deleteOne(clientId, deleteFiles = true)
                        state.db.deleteManagedDownload(client, clientId)
                    }
                    else -> throw ValidationException("action", "must be pause|resume|boost|demote|delete")
                }
            } catch (e: ValidationException) { throw e }
            catch (e: Exception) {
                throw UpstreamUnreachableException(client, e.message.orEmpty())
            }

            if (action == "pause") {
                state.db.upsertManagedDownload(
                    client = row.client,
                    clientId = row.client_id,
                    seriesId = row.series_id,
                    episodeIds = parseEpisodeIds(row.episode_ids),
                    initialPriority = row.initial_priority,
                    currentPriority = row.current_priority,
                    pausedByUs = true,
                    firstSeenAt = row.first_seen_at,
                    lastReconciledAt = org.yoshiz.app.prioritarr.backend.database.Database.nowIsoOffset(),
                )
            }
            state.eventBus.publish(
                "download-action",
                Json.parseToJsonElement("""{"client":"$client","client_id":"$clientId","action":"$action"}"""),
            )
            call.respond(ActionResult(ok = true, message = action))
        }

        // ---- Bulk action ----
        //
        // Sequential per-item (small selections, clients don't love
        // parallel bursts). Partial failures surface as per-item
        // `ok=false` — the HTTP response is always 200 with a detailed
        // body the UI can render as a mixed-outcome toast.
        post("/bulk") {
            val req = try {
                call.receive<BulkDownloadActionRequest>()
            } catch (e: Exception) {
                throw ValidationException("body", "must be {action, items: [{client, clientId}, ...]}: ${e.message}")
            }
            if (req.items.isEmpty()) {
                throw ValidationException("items", "must contain at least one {client, clientId}")
            }
            if (req.action !in setOf("pause", "resume", "boost", "demote", "delete", "untrack")) {
                throw ValidationException("action", "must be pause|resume|boost|demote|delete|untrack")
            }

            val results = req.items.map { ref ->
                applyDownloadAction(state, ref.client, ref.clientId, req.action)
            }
            val succeeded = results.count { it.ok }
            val failed = results.size - succeeded
            call.respond(BulkActionResult(
                ok = failed == 0,
                dryRun = state.settings.dryRun,
                total = results.size,
                succeeded = succeeded,
                failed = failed,
                results = results,
            ))
        }
    }

    // ---- Audit ----

    get("/audit") {
        val params = pageParamsFrom(call, allowedSorts = setOf("ts", "id"), defaultSort = "ts",
            defaultDir = org.yoshiz.app.prioritarr.backend.pagination.SortDir.DESC)
        val seriesId = call.request.queryParameters["series_id"]?.toLongOrNull()
        val action = call.request.queryParameters["action"]
        val since = call.request.queryParameters["since"]
        val rows = state.db.listAudit(seriesId = seriesId, action = action, since = since, limit = 10_000)
        call.respond(paginate(rows, params))
    }

    // ---- Settings (redacted) ----

    get("/settings") {
        // Read effective settings — boot-time baseline merged with the
        // current DB override — so the UI sees what the live schedulers
        // are actually using, not just the env baseline.
        val s = org.yoshiz.app.prioritarr.backend.liveSettings(state.db, state.settings)
        call.respond(SettingsRedacted(
            sonarrUrl = s.sonarrUrl,
            sonarrApiKey = "***",
            tautulliUrl = s.tautulliUrl,
            tautulliApiKey = "***",
            qbitUrl = s.qbitUrl,
            qbitUsername = s.qbitUsername,
            qbitPassword = redactSecret(s.qbitPassword),
            sabUrl = s.sabUrl,
            sabApiKey = "***",
            plexUrl = s.plexUrl,
            plexToken = redactSecret(s.plexToken),
            tdarrUrl = s.tdarrUrl,
            tdarrApiKey = redactSecret(s.tdarrApiKey),
            tdarrPauseEnabled = s.tdarrPauseEnabled,
            sonarrWatchdogEnabled = s.sonarrWatchdogEnabled,
            plexWatchdogEnabled = s.plexWatchdogEnabled,
            qbitWatchdogEnabled = s.qbitWatchdogEnabled,
            qbitWatchdogPauseSearches = s.qbitWatchdogPauseSearches,
            importBlockedResolverEnabled = s.importBlockedResolverEnabled,
            traktClientId = s.traktClientId,
            traktClientSecret = redactSecret(s.traktClientSecret),
            traktAccessToken = redactSecret(s.traktAccessToken),
            traktRefreshToken = redactSecret(s.traktRefreshToken),
            traktTokenExpiresAt = s.traktTokenExpiresAt,
            traktTokenIssuedAt = s.traktTokenIssuedAt,
            apiKey = redactSecret(s.apiKey),
            uiOrigin = s.uiOrigin,
            dryRun = s.dryRun,
            logLevel = s.logLevel,
            testMode = s.testMode,
            hasOverrides = state.db.getSettingsOverride() != null,
            traktUnmonitorEnabled = s.traktUnmonitor.enabled,
            traktUnmonitorIntervalHours = s.traktUnmonitor.intervalHours,
            traktUnmonitorSkipSpecials = s.traktUnmonitor.skipSpecials,
            traktUnmonitorProtectTag = s.traktUnmonitor.protectTag,
            intervals = org.yoshiz.app.prioritarr.backend.schemas.IntervalsWire(
                reconcileMinutes = s.intervals.reconcileMinutes,
                backfillSweepHours = s.intervals.backfillSweepHours,
                cutoffSweepHours = s.intervals.cutoffSweepHours,
                backfillMaxSearchesPerSweep = s.intervals.backfillMaxSearchesPerSweep,
                backfillDelayBetweenSearchesSeconds = s.intervals.backfillDelayBetweenSearchesSeconds,
                cutoffMaxSearchesPerSweep = s.intervals.cutoffMaxSearchesPerSweep,
                backfillP1P2MaxPerSweep = s.intervals.backfillP1P2MaxPerSweep,
                backfillP1P2CooldownMinutes = s.intervals.backfillP1P2CooldownMinutes,
                backfillP1P2FollowupEpisodes = s.intervals.backfillP1P2FollowupEpisodes,
                refreshMappingsMinutes = s.intervals.refreshMappingsMinutes,
                refreshSeriesCacheMinutes = s.intervals.refreshSeriesCacheMinutes,
                refreshEpisodeCacheMinutes = s.intervals.refreshEpisodeCacheMinutes,
                refreshPrioritiesMinutes = s.intervals.refreshPrioritiesMinutes,
                queueJanitorMinutes = s.intervals.queueJanitorMinutes,
                unmonitoredReaperMinutes = s.intervals.unmonitoredReaperMinutes,
                traktTokenRefreshHours = s.intervals.traktTokenRefreshHours,
                tdarrPauseMinutes = s.intervals.tdarrPauseMinutes,
                sonarrWatchdogIntervalMinutes = s.intervals.sonarrWatchdogIntervalMinutes,
                sonarrWatchdogStallMinutes = s.intervals.sonarrWatchdogStallMinutes,
                sonarrWatchdogRestartGraceMinutes = s.intervals.sonarrWatchdogRestartGraceMinutes,
                sonarrWatchdogCooldownMinutes = s.intervals.sonarrWatchdogCooldownMinutes,
                plexWatchdogIntervalMinutes = s.intervals.plexWatchdogIntervalMinutes,
                plexWatchdogGraceMinutes = s.intervals.plexWatchdogGraceMinutes,
                plexWatchdogAnalyzeWaitMinutes = s.intervals.plexWatchdogAnalyzeWaitMinutes,
                plexWatchdogCooldownMinutes = s.intervals.plexWatchdogCooldownMinutes,
                plexWatchdogRecentItems = s.intervals.plexWatchdogRecentItems,
                qbitWatchdogIntervalMinutes = s.intervals.qbitWatchdogIntervalMinutes,
                qbitWatchdogGraceMinutes = s.intervals.qbitWatchdogGraceMinutes,
                qbitWatchdogCooldownMinutes = s.intervals.qbitWatchdogCooldownMinutes,
                importBlockedResolverMinutes = s.intervals.importBlockedResolverMinutes,
            ),
            orphanReaperIntervalMinutes = s.orphanReaperIntervalMinutes,
            orphanReaperPaths = s.orphanReaperPaths,
            orphanReaperDedupeCopies = s.orphanReaperDedupeCopies,
            subExtractReplaceCorrupt = s.subExtractReplaceCorrupt,
            archiveIntervalHours = s.archive.intervalHours,
        ))
    }

    // Persist editable settings (URLs / creds / dryRun / logLevel /
    // uiOrigin). Stored as a JSON-blob override on top of the env
    // baseline; the new values only take effect after a container
    // restart because clients are constructed once at boot. The
    // response echoes back the merged-and-redacted settings the UI
    // will see at GET time.
    //
    // Field-level merge semantics: any field omitted from the body
    // (or sent as null) is treated as "no change" — the existing
    // override or baseline value is preserved. This lets the UI keep
    // secret fields blank to mean "don't touch".
    post("/settings") {
        val patch = try {
            call.receive<org.yoshiz.app.prioritarr.backend.config.EditableSettings>()
        } catch (e: Exception) {
            throw ValidationException("body", "invalid EditableSettings: ${e.message}")
        }
        // Merge with the existing override so partial updates accumulate.
        val existing = state.db.getSettingsOverride()?.let { raw ->
            try {
                Json.decodeFromString(
                    org.yoshiz.app.prioritarr.backend.config.EditableSettings.serializer(),
                    raw,
                )
            } catch (_: Exception) { null }
        } ?: org.yoshiz.app.prioritarr.backend.config.EditableSettings()
        val merged = mergeEditable(existing, patch)
        state.db.setSettingsOverride(
            Json.encodeToString(
                org.yoshiz.app.prioritarr.backend.config.EditableSettings.serializer(),
                merged,
            ),
        )
        state.eventBus.publish(
            "settings-updated",
            kotlinx.serialization.json.JsonNull,
        )
        // Echo back the live-merged settings so the UI sees the values
        // it just saved (cadences and other live-editable knobs already
        // affect the schedulers; URL/credentials still need a restart,
        // and `hasOverrides` flags that visually).
        val s = org.yoshiz.app.prioritarr.backend.liveSettings(state.db, state.settings)
        call.respond(SettingsRedacted(
            sonarrUrl = s.sonarrUrl,
            sonarrApiKey = "***",
            tautulliUrl = s.tautulliUrl,
            tautulliApiKey = "***",
            qbitUrl = s.qbitUrl,
            qbitUsername = s.qbitUsername,
            qbitPassword = redactSecret(s.qbitPassword),
            sabUrl = s.sabUrl,
            sabApiKey = "***",
            plexUrl = s.plexUrl,
            plexToken = redactSecret(s.plexToken),
            tdarrUrl = s.tdarrUrl,
            tdarrApiKey = redactSecret(s.tdarrApiKey),
            tdarrPauseEnabled = s.tdarrPauseEnabled,
            sonarrWatchdogEnabled = s.sonarrWatchdogEnabled,
            plexWatchdogEnabled = s.plexWatchdogEnabled,
            qbitWatchdogEnabled = s.qbitWatchdogEnabled,
            qbitWatchdogPauseSearches = s.qbitWatchdogPauseSearches,
            importBlockedResolverEnabled = s.importBlockedResolverEnabled,
            traktClientId = s.traktClientId,
            traktClientSecret = redactSecret(s.traktClientSecret),
            traktAccessToken = redactSecret(s.traktAccessToken),
            traktRefreshToken = redactSecret(s.traktRefreshToken),
            traktTokenExpiresAt = s.traktTokenExpiresAt,
            traktTokenIssuedAt = s.traktTokenIssuedAt,
            apiKey = redactSecret(s.apiKey),
            uiOrigin = s.uiOrigin,
            dryRun = s.dryRun,
            logLevel = s.logLevel,
            testMode = s.testMode,
            hasOverrides = true,
            // `s` is already the live-merged snapshot; the cadences
            // come straight from it without needing the `merged` patch.
            traktUnmonitorEnabled = s.traktUnmonitor.enabled,
            traktUnmonitorIntervalHours = s.traktUnmonitor.intervalHours,
            traktUnmonitorSkipSpecials = s.traktUnmonitor.skipSpecials,
            traktUnmonitorProtectTag = s.traktUnmonitor.protectTag,
            intervals = org.yoshiz.app.prioritarr.backend.schemas.IntervalsWire(
                reconcileMinutes = s.intervals.reconcileMinutes,
                backfillSweepHours = s.intervals.backfillSweepHours,
                cutoffSweepHours = s.intervals.cutoffSweepHours,
                backfillMaxSearchesPerSweep = s.intervals.backfillMaxSearchesPerSweep,
                backfillDelayBetweenSearchesSeconds = s.intervals.backfillDelayBetweenSearchesSeconds,
                cutoffMaxSearchesPerSweep = s.intervals.cutoffMaxSearchesPerSweep,
                backfillP1P2MaxPerSweep = s.intervals.backfillP1P2MaxPerSweep,
                backfillP1P2CooldownMinutes = s.intervals.backfillP1P2CooldownMinutes,
                backfillP1P2FollowupEpisodes = s.intervals.backfillP1P2FollowupEpisodes,
                refreshMappingsMinutes = s.intervals.refreshMappingsMinutes,
                refreshSeriesCacheMinutes = s.intervals.refreshSeriesCacheMinutes,
                refreshEpisodeCacheMinutes = s.intervals.refreshEpisodeCacheMinutes,
                refreshPrioritiesMinutes = s.intervals.refreshPrioritiesMinutes,
                queueJanitorMinutes = s.intervals.queueJanitorMinutes,
                unmonitoredReaperMinutes = s.intervals.unmonitoredReaperMinutes,
                traktTokenRefreshHours = s.intervals.traktTokenRefreshHours,
                tdarrPauseMinutes = s.intervals.tdarrPauseMinutes,
                sonarrWatchdogIntervalMinutes = s.intervals.sonarrWatchdogIntervalMinutes,
                sonarrWatchdogStallMinutes = s.intervals.sonarrWatchdogStallMinutes,
                sonarrWatchdogRestartGraceMinutes = s.intervals.sonarrWatchdogRestartGraceMinutes,
                sonarrWatchdogCooldownMinutes = s.intervals.sonarrWatchdogCooldownMinutes,
                plexWatchdogIntervalMinutes = s.intervals.plexWatchdogIntervalMinutes,
                plexWatchdogGraceMinutes = s.intervals.plexWatchdogGraceMinutes,
                plexWatchdogAnalyzeWaitMinutes = s.intervals.plexWatchdogAnalyzeWaitMinutes,
                plexWatchdogCooldownMinutes = s.intervals.plexWatchdogCooldownMinutes,
                plexWatchdogRecentItems = s.intervals.plexWatchdogRecentItems,
                qbitWatchdogIntervalMinutes = s.intervals.qbitWatchdogIntervalMinutes,
                qbitWatchdogGraceMinutes = s.intervals.qbitWatchdogGraceMinutes,
                qbitWatchdogCooldownMinutes = s.intervals.qbitWatchdogCooldownMinutes,
                importBlockedResolverMinutes = s.intervals.importBlockedResolverMinutes,
            ),
            orphanReaperIntervalMinutes = s.orphanReaperIntervalMinutes,
            orphanReaperPaths = s.orphanReaperPaths,
            orphanReaperDedupeCopies = s.orphanReaperDedupeCopies,
            subExtractReplaceCorrupt = s.subExtractReplaceCorrupt,
            archiveIntervalHours = s.archive.intervalHours,
        ))
    }

    delete("/settings") {
        state.db.clearSettingsOverride()
        state.eventBus.publish("settings-reset", kotlinx.serialization.json.JsonNull)
        call.respond(ActionResult(ok = true, message = "override cleared (restart to apply)"))
    }

    // ---- Connection tester ----
    //
    // POST /connections/{service}/test with the candidate URL +
    // credentials. Doesn't require pre-saving; the UI tests draft
    // values before committing. Return shape is
    // [ConnectionTestResult] — success/failure plus a categorised
    // reason ("connection-failed" / "auth-failed" / "version-failed").
    post("/connections/{service}/test") {
        val rawSlug = call.parameters["service"]
            ?: throw ValidationException("service", "missing")
        val service = org.yoshiz.app.prioritarr.backend.ConnectionService.fromWire(rawSlug)
            ?: throw ValidationException("service", "unknown service: $rawSlug")
        val body = call.receiveText()
        val patch = appJson.parseToJsonElement(body).jsonObject
        // Helper: read a field from the request body, falling back to
        // the live setting if the user didn't override (and skipping
        // the redaction sentinel "***" so a redacted echo doesn't get
        // sent as a literal credential).
        // Tracks whether any value differs from the saved one: only a
        // test of the saved settings describes the live connection and
        // may update the health banner.
        var usesDraft = false
        fun field(key: String, baseline: String?): String {
            val provided = patch[key]?.jsonPrimitive?.contentOrNull
            if (!provided.isNullOrBlank() && provided != "***") {
                if (provided != baseline.orEmpty()) usesDraft = true
                return provided
            }
            return baseline.orEmpty()
        }
        // Explicit button press (vs. the auto-test on page load). Lets
        // qBit make one login attempt even while the login guard is paused.
        val manual = patch["manual"]?.jsonPrimitive?.booleanOrNull == true
        // Live settings, not the boot snapshot: the Trakt access_token
        // can be refreshed at runtime (persisted to the DB override), so
        // testing against state.settings would keep using the stale token
        // and report a false "access token rejected" after a refresh.
        // For the other providers liveSettings == state.settings today
        // (their credentials only take effect at boot), so this is a
        // no-op for them — but stays correct if that ever changes.
        val s = liveSettings(state.db, state.settings)
        val result = when (service) {
            org.yoshiz.app.prioritarr.backend.ConnectionService.SONARR -> org.yoshiz.app.prioritarr.backend.connections.testSonarr(
                rawUrl = field("sonarrUrl", s.sonarrUrl),
                apiKey = field("sonarrApiKey", s.sonarrApiKey),
            )
            org.yoshiz.app.prioritarr.backend.ConnectionService.TAUTULLI -> org.yoshiz.app.prioritarr.backend.connections.testTautulli(
                rawUrl = field("tautulliUrl", s.tautulliUrl),
                apiKey = field("tautulliApiKey", s.tautulliApiKey),
            )
            org.yoshiz.app.prioritarr.backend.ConnectionService.QBIT -> org.yoshiz.app.prioritarr.backend.connections.testQbit(
                rawUrl = field("qbitUrl", s.qbitUrl),
                username = field("qbitUsername", s.qbitUsername),
                password = field("qbitPassword", s.qbitPassword),
                manual = manual,
            )
            org.yoshiz.app.prioritarr.backend.ConnectionService.SAB -> org.yoshiz.app.prioritarr.backend.connections.testSab(
                rawUrl = field("sabUrl", s.sabUrl),
                apiKey = field("sabApiKey", s.sabApiKey),
            )
            org.yoshiz.app.prioritarr.backend.ConnectionService.PLEX -> org.yoshiz.app.prioritarr.backend.connections.testPlex(
                rawUrl = field("plexUrl", s.plexUrl),
                token = field("plexToken", s.plexToken),
            )
            org.yoshiz.app.prioritarr.backend.ConnectionService.TRAKT -> org.yoshiz.app.prioritarr.backend.connections.testTrakt(
                clientId = field("traktClientId", s.traktClientId),
                accessToken = field("traktAccessToken", s.traktAccessToken),
            )
            org.yoshiz.app.prioritarr.backend.ConnectionService.TDARR -> org.yoshiz.app.prioritarr.backend.connections.testTdarr(
                rawUrl = field("tdarrUrl", s.tdarrUrl),
                apiKey = field("tdarrApiKey", s.tdarrApiKey),
            )
        }
        if (!usesDraft && service != org.yoshiz.app.prioritarr.backend.ConnectionService.TDARR) {
            org.yoshiz.app.prioritarr.backend.health.HealthMonitor.recordTestResult(state.db, service.wire, result)
        }
        call.respond(result)
    }

    // ---- Webhook auto-config ----
    //
    // GET  /webhooks/{service}/status     — is our notifier registered?
    // POST /webhooks/{service}/configure  — register/update idempotently
    // GET  /webhooks/sab/script           — return the SAB script bytes
    //                                        (manual setup; no API path)
    get("/webhooks/{service}/status") {
        val service = call.parameters["service"]?.lowercase()
            ?: throw ValidationException("service", "missing")
        val s = state.settings
        val result = when (service) {
            "sonarr" -> org.yoshiz.app.prioritarr.backend.webhooks.getSonarrWebhookStatus(
                s.sonarrUrl, s.sonarrApiKey, state.httpClients.first(),
            )
            "tautulli" -> org.yoshiz.app.prioritarr.backend.webhooks.getTautulliWebhookStatus(
                s.tautulliUrl, s.tautulliApiKey, state.httpClients.first(),
            )
            "sab" -> org.yoshiz.app.prioritarr.backend.webhooks.getSabWebhookStatus()
            else -> throw ValidationException("service", "unknown service: $service")
        }
        call.respond(result)
    }

    post("/webhooks/{service}/configure") {
        val service = call.parameters["service"]?.lowercase()
            ?: throw ValidationException("service", "missing")
        val s = state.settings
        val result = when (service) {
            "sonarr" -> org.yoshiz.app.prioritarr.backend.webhooks.configureSonarrWebhook(
                s.sonarrUrl, s.sonarrApiKey, s.apiKey, state.httpClients.first(),
            )
            "tautulli" -> org.yoshiz.app.prioritarr.backend.webhooks.configureTautulliWebhook(
                s.tautulliUrl, s.tautulliApiKey, s.apiKey, state.httpClients.first(),
            )
            "sab" -> throw ValidationException(
                "service",
                "SAB cannot be auto-configured — fetch the script via /webhooks/sab/script and place it in SAB's scripts directory.",
            )
            else -> throw ValidationException("service", "unknown service: $service")
        }
        call.respond(result)
    }

    get("/webhooks/sab/script") {
        // Bundle is in /resources at compile time, lands on the
        // classpath in the final jar. ClassLoader.getResource serves it.
        val stream = javaClass.classLoader.getResourceAsStream("sab-notify.sh")
        if (stream == null) {
            call.respond(io.ktor.http.HttpStatusCode.InternalServerError, "sab-notify.sh not on classpath")
            return@get
        }
        // Plain text; Content-Disposition so a browser save-as picks
        // up the right filename.
        call.response.headers.append(
            io.ktor.http.HttpHeaders.ContentDisposition,
            "attachment; filename=\"sab-notify.sh\"",
        )
        call.respondText(stream.reader().readText(), io.ktor.http.ContentType("text", "x-shellscript"))
    }

    // ---- Trakt OAuth device-code flow ----
    //
    // Three endpoints implement the dance:
    //   POST /trakt/oauth/begin   → returns user_code + verification_url
    //   POST /trakt/oauth/poll    → exchanges device_code for tokens
    //   POST /trakt/oauth/refresh → mints fresh tokens from refresh_token
    //   POST /trakt/oauth/disconnect → wipes the stored tokens
    //
    // All four require client_id + client_secret in settings. The user
    // sets those once (from their Trakt app settings page); thereafter
    // prioritarr handles the rest. Tokens persist via the standard
    // settings override (live until container restart for the running
    // TraktClient — restart picks up the fresh creds).
    post("/trakt/oauth/begin") {
        val helper = state.traktOAuth ?: throw ValidationException(
            "trakt",
            "set traktClientId and traktClientSecret in Settings first (from your Trakt app at trakt.tv/oauth/applications)",
        )
        val resp = helper.begin()
        // Echo straight through — Trakt returns {device_code, user_code,
        // verification_url, expires_in, interval}. Frontend reads
        // user_code + verification_url for display, device_code +
        // interval for the poll loop.
        call.respond(resp)
    }

    post("/trakt/oauth/poll") {
        val helper = state.traktOAuth ?: throw ValidationException("trakt", "client_id/client_secret missing")
        val body = call.receiveText()
        val deviceCode = (appJson.parseToJsonElement(body) as JsonObject)["device_code"]
            ?.jsonPrimitive?.contentOrNull
            ?: throw ValidationException("device_code", "missing")

        val tokens = helper.poll(deviceCode)
        if (tokens == null) {
            // Still pending — UI will retry after `interval` seconds.
            call.respond(io.ktor.http.HttpStatusCode.Accepted, kotlinx.serialization.json.buildJsonObject {
                put("status", "pending")
            })
            return@post
        }

        // Persist + echo the new credentials. We compute expires_at as
        // ISO so the UI can show a friendly countdown without doing
        // math against a relative `expires_in` seconds value. Also
        // hot-swap the running TraktClient so subsequent calls in this
        // process use the new token without a restart.
        persistTraktTokens(state, tokens)
        val newAccess = (tokens["access_token"] as? kotlinx.serialization.json.JsonPrimitive)?.content
        if (newAccess != null) state.traktClient?.updateAccessToken(newAccess)
        call.respond(kotlinx.serialization.json.buildJsonObject {
            put("status", "connected")
            put("tokenExpiresAt", computeExpiresAt(tokens))
            // Restart still recommended if the user STARTS Trakt-disabled
            // — TraktClient is null and we can't conjure one without the
            // boot-time wiring. When already connected, hot-swap covers it.
            put("restartRequired", state.traktClient == null)
        })
    }

    post("/trakt/oauth/refresh") {
        val helper = state.traktOAuth ?: throw ValidationException("trakt", "client_id/client_secret missing")
        // Delegate to the shared helper — it handles missing refresh
        // token, distinguishes 4xx (wipe + reconnect required) from
        // transient 5xx failures, and persists the new tokens. Returns
        // the new access_token on success, null otherwise.
        val newAccess = org.yoshiz.app.prioritarr.backend.refreshTraktTokensFromDb(
            db = state.db, baseline = state.settings, oauth = helper,
        )
        if (newAccess == null) {
            // Wipe-or-skip already happened inside the helper. Surface
            // the same "needs reconnect" state the UI uses for a
            // first-time user — TraktAuthPanel reads `traktAccessToken`
            // from settings and flips to "Connect Trakt" when blank.
            call.respond(io.ktor.http.HttpStatusCode.Conflict, kotlinx.serialization.json.buildJsonObject {
                put("status", "reconnect_required")
                put("detail", "refresh_token missing or rejected by Trakt — start over via Connect Trakt")
            })
            return@post
        }
        state.traktClient?.updateAccessToken(newAccess)
        // Read the freshly-persisted expiry back out of the override
        // blob so the response is consistent with what the helper wrote.
        val newExpiry = state.db.getSettingsOverride()?.let { raw ->
            try {
                Json.decodeFromString(
                    org.yoshiz.app.prioritarr.backend.config.EditableSettings.serializer(), raw,
                ).traktTokenExpiresAt
            } catch (_: Exception) { null }
        }.orEmpty()
        call.respond(kotlinx.serialization.json.buildJsonObject {
            put("status", "refreshed")
            put("tokenExpiresAt", newExpiry)
            put("restartRequired", state.traktClient == null)
        })
    }

    post("/trakt/oauth/disconnect") {
        // Wipe access + refresh tokens. Keeping client_id/secret so the
        // user doesn't have to re-enter them when re-connecting.
        val existing = state.db.getSettingsOverride()?.let { raw ->
            try { Json.decodeFromString(org.yoshiz.app.prioritarr.backend.config.EditableSettings.serializer(), raw) }
            catch (_: Exception) { org.yoshiz.app.prioritarr.backend.config.EditableSettings() }
        } ?: org.yoshiz.app.prioritarr.backend.config.EditableSettings()
        // Empty strings short-circuit the `?:` merge — they're treated
        // as "explicit clear". Use spaces would be cleaner via a sentinel,
        // but for v1 we just wipe via empty-string. Document if it bites.
        val cleared = existing.copy(
            traktAccessToken = "",
            traktRefreshToken = "",
            traktTokenExpiresAt = "",
            traktTokenIssuedAt = "",
        )
        state.db.setSettingsOverride(Json.encodeToString(
            org.yoshiz.app.prioritarr.backend.config.EditableSettings.serializer(),
            cleared,
        ))
        call.respond(ActionResult(ok = true, message = "Trakt tokens cleared (restart to take effect)"))
    }

    // ---- Background-job run history ----
    //
    // Two endpoints:
    //   GET /jobs/runs                — latest run per job_id (drives the grid)
    //   GET /jobs/{jobId}/runs?limit=N — recent runs for one job (drives the detail page)
    //
    // Wire shape mirrors the SQL row exactly so the UI doesn't have to
    // do any reshaping. Status is one of: ok | error | noop.
    get("/jobs/runs") {
        val rows = state.db.listLatestJobRuns().map { r ->
            JobRunWire(
                jobId = r.job_id,
                startedAt = r.started_at,
                finishedAt = r.finished_at,
                status = r.status,
                durationMs = r.duration_ms,
                summary = r.summary,
                errorMessage = r.error_message,
            )
        }
        call.respond(rows)
    }

    get("/jobs/{jobId}/runs") {
        val jobId = call.parameters["jobId"]
            ?: throw ValidationException("jobId", "missing")
        val limit = call.request.queryParameters["limit"]?.toLongOrNull()?.coerceIn(1, 200) ?: 10L
        val rows = state.db.selectRecentJobRuns(jobId, limit).map { r ->
            JobRunWire(
                jobId = r.job_id,
                startedAt = r.started_at,
                finishedAt = r.finished_at,
                status = r.status,
                durationMs = r.duration_ms,
                summary = r.summary,
                errorMessage = r.error_message,
            )
        }
        call.respond(rows)
    }

    // ---- Mappings ----

    get("/mappings") {
        call.respond(MappingSnapshot(
            plexKeyToSeriesId = state.mappings.plexKeyToSeriesId,
            lastRefreshStats = state.mappings.lastRefreshStats,
            tautulliAvailable = state.mappings.tautulliAvailable,
        ))
    }

    // ---- Library-wide cross-source sync ----
    //
    // Walks every series in the local series_cache and runs the same
    // per-series sync. Sequential (no parallelism) to keep upstream
    // pressure low on Plex + Trakt; the typical library is ~150 series
    // and the inner sync is ~3 HTTP calls each, so ~10 minutes worst
    // case. Returns one aggregate report with per-series breakdown.
    post("/sync") {
        val dryRun = call.request.queryParameters["dryRun"]?.equals("true", ignoreCase = true)
            ?: state.settings.dryRun
        val direction = parseSyncDirection(call.request.queryParameters["direction"])
        // Optional cap on the number of series visited per call. The
        // sandbox preview button uses limit=20 so the dry-run completes
        // in seconds instead of minutes; a real (non-dry) sync is
        // intended to walk everything and so is unbounded by default.
        val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceAtLeast(1)
        val all = state.db.q.listSeriesCache().executeAsList()
        val targets = if (limit != null) all.take(limit) else all
        val perSeries = mutableListOf<SeriesSyncReport>()
        var plexTotal = 0
        var traktTotal = 0
        for (row in targets) {
            val r = state.crossSourceSync.syncSeries(row.id, dryRun = dryRun, direction = direction)
            perSeries += r
            plexTotal += r.plexAdded
            traktTotal += r.traktAdded
        }
        val agg = LibrarySyncReport(
            ok = perSeries.all { it.errors.isEmpty() && it.skippedReason == null },
            dryRun = dryRun,
            totalSeries = perSeries.size,
            plexAddedTotal = plexTotal,
            traktAddedTotal = traktTotal,
            perSeries = perSeries,
        )
        state.eventBus.publish(
            "library-synced",
            Json.encodeToJsonElement(LibrarySyncReport.serializer(), agg),
        )
        call.respond(agg)
    }

    // ---- Trakt→Sonarr unmonitor reconciler ----
    //
    // POST /reconcile/trakt-unmonitor — library-wide sweep; honours
    // ?dryRun (defaults to false here so the UI "Run" button actually
    // writes) and ?limit=N for the preview button.
    // PUT  /series/{id}/protect-unmonitor body {"protected": true|false}
    //   — toggles the protect tag on a single series.
    // POST /series/protect-unmonitor/bulk body {"seriesIds":[...], "protected":true|false}
    //   — bulk toggle via Sonarr series editor (atomic).
    post("/reconcile/trakt-unmonitor") {
        val dryRun = call.request.queryParameters["dryRun"]?.equals("true", ignoreCase = true) == true
        val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceAtLeast(1)
        val report = state.traktUnmonitor.reconcileAll(state.settings.traktUnmonitor, dryRun = dryRun, limit = limit)
        state.eventBus.publish(
            "trakt-unmonitor-swept",
            Json.encodeToJsonElement(
                org.yoshiz.app.prioritarr.backend.reconcile.LibraryUnmonitorReport.serializer(),
                report,
            ),
        )
        call.respond(report)
    }

    post("/series/{id}/reconcile/trakt-unmonitor") {
        val id = call.parameters["id"]?.toLongOrNull()
            ?: throw ValidationException("id", "must be a number")
        val dryRun = call.request.queryParameters["dryRun"]?.equals("true", ignoreCase = true) == true
        val report = state.traktUnmonitor.reconcileSeries(id, state.settings.traktUnmonitor, dryRun = dryRun)
        call.respond(report)
    }

    // Single-series protect toggle. Reads + writes via Sonarr tags API
    // — no prioritarr-side storage, so editing in Sonarr's UI and
    // editing here stay in lockstep automatically.
    put("/series/{id}/protect-unmonitor") {
        val id = call.parameters["id"]?.toLongOrNull()
            ?: throw ValidationException("id", "must be a number")
        val body = call.receiveText()
        val parsed = appJson.parseToJsonElement(body).jsonObject
        val protected = parsed["protected"]?.jsonPrimitive?.booleanOrNull
            ?: throw ValidationException("protected", "missing boolean")
        val label = state.settings.traktUnmonitor.protectTag
        val tagId = state.sonarr.getOrCreateTag(label)
        state.sonarr.bulkApplySeriesTag(listOf(id), tagId, if (protected) "add" else "remove")
        state.eventBus.publish(
            "series-protect-toggled",
            Json.parseToJsonElement("""{"seriesId":$id,"protected":$protected,"tag":"${label.replace("\"","\\\"")}"}"""),
        )
        call.respond(ProtectUnmonitorResponse(seriesId = id, protected = protected, tag = label))
    }

    post("/series/protect-unmonitor/bulk") {
        val body = call.receiveText()
        val parsed = appJson.parseToJsonElement(body).jsonObject
        val idsArray = parsed["seriesIds"] as? kotlinx.serialization.json.JsonArray
        val ids = idsArray?.mapNotNull { it.jsonPrimitive.longOrNull }.orEmpty()
        if (ids.isEmpty()) throw ValidationException("seriesIds", "must be a non-empty array")
        val protected = parsed["protected"]?.jsonPrimitive?.booleanOrNull
            ?: throw ValidationException("protected", "missing boolean")
        val label = state.settings.traktUnmonitor.protectTag
        val tagId = state.sonarr.getOrCreateTag(label)
        state.sonarr.bulkApplySeriesTag(ids, tagId, if (protected) "add" else "remove")
        state.eventBus.publish(
            "series-protect-toggled",
            Json.parseToJsonElement("""{"count":${ids.size},"protected":$protected,"tag":"${label.replace("\"","\\\"")}"}"""),
        )
        call.respond(BulkProtectUnmonitorResponse(count = ids.size, protected = protected, tag = label))
    }

    // ---- Watched archiver ----
    //
    // Dry-run by default (safer for operator-initiated sweeps); set
    // ?dryRun=false to actually delete. Uses the in-memory settings
    // snapshot — doesn't honour runtime overrides to the archive
    // config (intentional — archive settings are YAML-driven for
    // this iteration; UI toggle can follow).
    post("/archive/sweep") {
        val dryRun = call.request.queryParameters["dryRun"]?.equals("false", ignoreCase = true) != true
        val report = state.watchedArchiver.sweep(state.settings.archive, dryRun = dryRun)
        call.respond(report)
    }

    // ---- Orphan reaper ----
    //
    // POST /sweep — runs an OrphanReaper.sweep cycle synchronously
    // and returns the report. Honors ?dryRun=true override.
    // GET  /orphans — recent orphan_reaper_* audit entries (the
    // "delete/import/keep" journal — the UI's review surface).
    post("/orphans/sweep") {
        val dryRun = call.request.queryParameters["dryRun"]?.equals("true", ignoreCase = true)
            ?: state.settings.dryRun
        val report = state.orphanReaper.sweep(dryRun = dryRun)
        call.respond(report)
    }

    get("/orphans") {
        val limit = (call.request.queryParameters["limit"]?.toLongOrNull() ?: 500L).coerceIn(1, 5000)
        // SQL-side LIKE on action prefix — filtering in-memory on
        // listAuditFiltered would miss every reaper row whenever the
        // top-N audit rows are dominated by high-frequency events
        // like priority_set.
        val rows = state.db.q.listAuditByActionPrefix("orphan_reaper_%", limit).executeAsList()
        val typed = rows.map { r ->
            OrphanAuditRow(
                id = r.id,
                ts = r.ts,
                action = r.action,
                details = r.details?.let { Json.parseToJsonElement(it) },
            )
        }
        call.respond(typed)
    }

    // ---- Orphan per-file actions ----
    //
    // Bulk-delete: ignore ?dryRun, this is operator-initiated. Each
    // path goes through OrphanReaper.deleteOne which path-validates
    // against cleanupPaths so the UI can't be tricked into rm-ing
    // arbitrary files. Per-path outcome lets the UI render mixed
    // success/failure toasts.
    post("/orphans/delete") {
        val req = try { call.receive<OrphanPathsRequest>() }
        catch (e: Exception) { throw ValidationException("body", "must be {paths:[...]}: ${e.message}") }
        val outcomes = req.paths.map { p ->
            val path = java.nio.file.Paths.get(p)
            val ok = state.orphanReaper.deleteOne(path)
            OrphanPathOutcome(p, ok, if (ok) "deleted" else "rejected (outside cleanup paths or io error)")
        }
        call.respond(OrphanBulkResult(
            total = outcomes.size,
            succeeded = outcomes.count { it.ok },
            outcomes = outcomes,
        ))
    }

    // Rename in place. Use after seeing a "Unknown Series" / parse
    // failure to nudge Sonarr toward a match. Endpoint runs the
    // rename then returns a fresh probe so the UI can show the new
    // verdict without a second roundtrip.
    post("/orphans/rename") {
        val req = try { call.receive<OrphanRenameRequest>() }
        catch (e: Exception) { throw ValidationException("body", "must be {path, newName}: ${e.message}") }
        val from = java.nio.file.Paths.get(req.path)
        val to = state.orphanReaper.renameOne(from, req.newName)
        if (to == null) {
            call.respond(OrphanRenameResult(ok = false, message = "rename rejected — outside cleanup path, illegal name, or io error"))
            return@post
        }
        call.respond(OrphanRenameResult(ok = true, newPath = to.toString()))
    }

    // Re-probe a single path against Sonarr — runs after rename or
    // for any stale "kept" entry whose situation may have changed.
    post("/orphans/probe") {
        val req = try { call.receive<OrphanRenameRequest>() }  // reuses path field
        catch (e: Exception) { throw ValidationException("body", "must be {path}: ${e.message}") }
        val path = java.nio.file.Paths.get(req.path)
        val probe = state.orphanReaper.probeOne(path)
        if (probe == null || probe.size == 0) {
            call.respond(OrphanProbeResult(
                ok = true, canImport = false,
                rejections = listOf("Sonarr couldn't parse this file"),
            ))
            return@post
        }
        val item = probe[0].jsonObject
        val rej = (item["rejections"] as? kotlinx.serialization.json.JsonArray)
            ?.map { (it as JsonObject)["reason"]?.jsonPrimitive?.contentOrNull.orEmpty() }
            ?: emptyList()
        val seriesTitle = (item["series"] as? JsonObject)?.get("title")?.jsonPrimitive?.contentOrNull
        val episodes = (item["episodes"] as? kotlinx.serialization.json.JsonArray)
            ?.mapNotNull { e ->
                val o = (e as? JsonObject) ?: return@mapNotNull null
                val s = o["seasonNumber"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: return@mapNotNull null
                val n = o["episodeNumber"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: return@mapNotNull null
                "S%02dE%02d".format(s, n)
            } ?: emptyList()
        call.respond(OrphanProbeResult(
            ok = true,
            canImport = rej.isEmpty(),
            rejections = rej,
            seriesTitle = seriesTitle,
            episodes = episodes,
        ))
    }

    // Trigger a Sonarr ManualImport for a single orphan that the UI
    // has confirmed (via /orphans/probe) as importable. Used as the
    // "Import" button on the review row; convenience over running a
    // whole sweep.
    post("/orphans/import") {
        val req = try { call.receive<OrphanRenameRequest>() }
        catch (e: Exception) { throw ValidationException("body", "must be {path}: ${e.message}") }
        val path = java.nio.file.Paths.get(req.path)
        val ok = state.orphanReaper.importOne(path)
        call.respond(OrphanPathOutcome(path = req.path, ok = ok,
            message = if (ok) "Sonarr ManualImport queued" else "import failed (probe rejected or io error)"))
    }

    // ---- Search ----
    //
    // Matches series by title OR by any of their monitored episode
    // titles (case-insensitive substring). Backed by the episode_cache
    // read-model so a query is a single SQL scan, not a fan-out to
    // Sonarr. Returns each series at most once; when the match was on
    // an episode, the first matching (season, number, title) is echoed
    // back for UI context.
    get("/search") {
        val q = call.request.queryParameters["q"]?.trim().orEmpty()
        val limit = (call.request.queryParameters["limit"]?.toLongOrNull() ?: 50L).coerceIn(1, 200)
        if (q.length < 2) {
            // Below 2 chars the result set would be too large to be useful
            // (and expensive). Return an empty list rather than 400 so the
            // frontend can render "keep typing" UX without an error path.
            call.respond(SearchResponse(query = q, hits = emptyList()))
            return@get
        }
        val like = "%${q.lowercase()}%"
        val rows = state.db.q.searchSeriesByTitleOrEpisode(like, limit).executeAsList()
        // First-match-per-series — the SQL returned every matching
        // (series, episode) row; collapse to the first hit keeping the
        // "title" match winner if present.
        val bySeries = linkedMapOf<Long, SearchHit>()
        for (row in rows) {
            val existing = bySeries[row.series_id]
            val matchedBy = row.matched_by
            val hit = SearchHit(
                seriesId = row.series_id,
                title = row.series_title,
                matchedBy = matchedBy,
                matchedEpisode = if (matchedBy == "episode" && row.season_number != null && row.episode_number != null && row.episode_title != null) {
                    MatchedEpisode(
                        season = row.season_number.toInt(),
                        number = row.episode_number.toInt(),
                        title = row.episode_title,
                    )
                } else null,
            )
            // Prefer title matches over episode matches when both present.
            if (existing == null || (existing.matchedBy == "episode" && matchedBy == "title")) {
                bySeries[row.series_id] = hit
            }
        }
        call.respond(SearchResponse(query = q, hits = bySeries.values.toList()))
    }

    // ---- Priority thresholds (live-editable) ----
    //
    // GET returns the effective thresholds (baseline ∘ overrides); PUT
    // replaces the override blob entirely with the posted object and
    // invalidates the whole priority cache so the next refresh cycle
    // picks up the new rules. No partial patch on PUT — the UI sends
    // the full object; callers that want to reset can use DELETE.
    get("/settings/thresholds") {
        call.respond(state.thresholdsSource.current())
    }

    post("/settings/thresholds") {
        val next = call.receive<org.yoshiz.app.prioritarr.backend.config.PriorityThresholds>()
        state.thresholdsSource.save(next)
        // Drop the entire priority cache so every series recomputes.
        state.db.q.deleteAllSeriesPriorityCache()
        state.eventBus.publish(
            "thresholds-updated",
            Json.encodeToJsonElement(
                org.yoshiz.app.prioritarr.backend.config.PriorityThresholds.serializer(),
                next,
            ),
        )
        call.respond(state.thresholdsSource.current())
    }

    delete("/settings/thresholds") {
        state.thresholdsSource.reset()
        state.db.q.deleteAllSeriesPriorityCache()
        state.eventBus.publish(
            "thresholds-reset",
            kotlinx.serialization.json.JsonNull,
        )
        call.respond(state.thresholdsSource.current())
    }

    // ---- Bandwidth settings (live-editable) ----
    //
    // GET returns the current BandwidthSettings + a live status
    // block (effective cap + observed total + peak) so the UI can
    // render the operator-facing dashboard. PUT persists a full new
    // object via BandwidthSource; DELETE drops the override and
    // falls back to env/YAML baseline. Changes take effect on the
    // next reconcile tick — no restart.
    get("/settings/bandwidth") {
        val settings = state.bandwidthSource.current()
        // The telemetry's peak is captured in bytes/s directly; the
        // "current total" here is best-effort — we don't want to hit
        // qBit on every GET so fall back to the last observed peak
        // when no live sample exists.
        val observedPeak = state.downloadTelemetry.observedPeakTotalBps()
        // Current = best-effort approximation via the telemetry: sum
        // of all tracked samples' most recent average. Acceptable
        // because the UI polls this every few seconds.
        val currentTotal = 0L  // filled via a dedicated live endpoint if needed
        val cap = org.yoshiz.app.prioritarr.backend.enforcement.BandwidthPolicy
            .effectiveCapBps(settings)
        val isPeak = org.yoshiz.app.prioritarr.backend.enforcement.BandwidthPolicy
            .insidePeakWindow(java.time.LocalTime.now(), settings.peakHoursStart, settings.peakHoursEnd)
        call.respond(BandwidthStatus(
            settings = settings,
            effectiveCapBps = cap,
            currentTotalBps = currentTotal,
            observedPeakBps = observedPeak,
            isPeakWindow = isPeak,
        ))
    }

    post("/settings/bandwidth") {
        val next = call.receive<org.yoshiz.app.prioritarr.backend.config.BandwidthSettings>()
        state.bandwidthSource.save(next)
        state.eventBus.publish(
            "bandwidth-updated",
            Json.encodeToJsonElement(
                org.yoshiz.app.prioritarr.backend.config.BandwidthSettings.serializer(),
                next,
            ),
        )
        call.respond(state.bandwidthSource.current())
    }

    delete("/settings/bandwidth") {
        state.bandwidthSource.reset()
        state.eventBus.publish("bandwidth-reset", kotlinx.serialization.json.JsonNull)
        call.respond(state.bandwidthSource.current())
    }

    // ---- P5 ratchet settings (live-editable) ----
    //
    // GET returns the current P5RatchetConfig plus a live-computed signal
    // (ratchetWouldBeActive + currentUtilisationPct) so the UI can render a
    // "ratchet is hot right now" indicator. PUT persists a full new object;
    // DELETE drops the override and falls back to the env/YAML baseline.
    // Changes take effect on the next reconcile / backfill tick — no restart.
    get("/settings/p5-ratchet") {
        val s = state.p5RatchetSource.current()
        val bandwidth = state.bandwidthSource.current()
        val totalBps = state.downloadTelemetry.observedPeakTotalBps()
        val capBps = org.yoshiz.app.prioritarr.backend.enforcement.BandwidthPolicy
            .effectiveCapBps(bandwidth)
        val util = if (capBps > 0) totalBps.toDouble() / capBps else 0.0
        val ratchetBandwidth = s.bandwidthThresholdPct
            ?.let { bandwidth.copy(utilisationThresholdPct = it) }
            ?: bandwidth
        val active = s.enabled &&
            org.yoshiz.app.prioritarr.backend.enforcement.BandwidthPolicy
                .utilisationExceedsThreshold(ratchetBandwidth, totalBps)
        call.respond(P5RatchetResponse(
            enabled = s.enabled,
            searchCooldownHours = s.searchCooldownHours,
            longCooldownHours = s.longCooldownHours,
            escalationThreshold = s.escalationThreshold,
            includeSpecials = s.includeSpecials,
            bandwidthThresholdPct = s.bandwidthThresholdPct,
            ratchetWouldBeActive = active,
            currentUtilisationPct = util,
        ))
    }

    put("/settings/p5-ratchet") {
        val req = call.receive<P5RatchetRequest>()
        val cfg = org.yoshiz.app.prioritarr.backend.config.P5RatchetConfig(
            enabled = req.enabled,
            searchCooldownHours = req.searchCooldownHours,
            longCooldownHours = req.longCooldownHours,
            escalationThreshold = req.escalationThreshold,
            includeSpecials = req.includeSpecials,
            bandwidthThresholdPct = req.bandwidthThresholdPct,
        )
        state.p5RatchetSource.save(cfg)
        state.eventBus.publish(
            "p5-ratchet-updated",
            Json.encodeToJsonElement(
                org.yoshiz.app.prioritarr.backend.config.P5RatchetConfig.serializer(),
                cfg,
            ),
        )
        call.respond(HttpStatusCode.NoContent)
    }

    delete("/settings/p5-ratchet") {
        state.p5RatchetSource.reset()
        state.eventBus.publish("p5-ratchet-reset", kotlinx.serialization.json.JsonNull)
        call.respond(HttpStatusCode.NoContent)
    }

    // New-arrival boost. GET returns the effective config; PUT persists a
    // full new object; DELETE drops the override and falls back to the
    // env/YAML baseline. Changes take effect on the next priority
    // refresh -- no restart.
    get("/settings/new-arrival") {
        val s = state.newArrivalSource.current()
        call.respond(
            NewArrivalResponse(
                enabled = s.enabled,
                maxAgeDays = s.maxAgeDays,
                suppressTag = s.suppressTag,
                forceTag = s.forceTag,
                activatedAt = s.activatedAt,
            ),
        )
    }

    put("/settings/new-arrival") {
        val body = call.receive<NewArrivalRequest>()
        if (body.maxAgeDays < 1) {
            throw ValidationException("maxAgeDays", "must be >= 1")
        }
        body.activatedAt?.let {
            runCatching { java.time.OffsetDateTime.parse(it) }.getOrNull()
                ?: throw ValidationException("activatedAt", "must be an ISO-8601 offset timestamp")
        }
        state.newArrivalSource.save(
            NewArrivalConfig(
                enabled = body.enabled,
                maxAgeDays = body.maxAgeDays,
                suppressTag = body.suppressTag,
                forceTag = body.forceTag,
                activatedAt = body.activatedAt,
            ),
        )
        val s = state.newArrivalSource.current()
        call.respond(
            NewArrivalResponse(
                enabled = s.enabled,
                maxAgeDays = s.maxAgeDays,
                suppressTag = s.suppressTag,
                forceTag = s.forceTag,
                activatedAt = s.activatedAt,
            ),
        )
    }

    delete("/settings/new-arrival") {
        state.newArrivalSource.reset()
        call.respond(HttpStatusCode.NoContent)
    }

    // ---- What-if preview ----
    //
    // Runs the full compute for up to 3 series using a patched
    // thresholds object, without writing anything. The response
    // carries the decision inputs (pct, unwatched, days) so the UI
    // can show a diff against the currently-cached priority.
    post("/priority/preview") {
        val req = try {
            call.receive<PriorityPreviewRequest>()
        } catch (e: Exception) {
            throw ValidationException("body", "must be {seriesIds:[...], thresholds:{...}}: ${e.message}")
        }
        if (req.seriesIds.isEmpty()) {
            throw ValidationException("seriesIds", "must contain at least one id")
        }
        if (req.seriesIds.size > 10) {
            throw ValidationException("seriesIds", "maximum 10 series per preview")
        }
        val base = state.thresholdsSource.current()
        val patched = org.yoshiz.app.prioritarr.backend.priority.applyPatch(base, req.thresholds)

        val entries = req.seriesIds.map { sid ->
            val preview = state.priorityService.preview(sid, patched)
            val cached = state.db.getPriorityCache(sid)
            val title = state.db.q.selectSeriesCache(sid).executeAsOneOrNull()?.title ?: "(unknown)"
            val managed = state.db.listManagedDownloads().filter { it.series_id == sid }
            if (preview == null) {
                PriorityPreviewEntry(
                    seriesId = sid,
                    title = title,
                    monitoredSeasons = 0,
                    monitoredEpisodesAired = 0,
                    monitoredEpisodesWatched = 0,
                    unwatched = 0,
                    watchPct = 0.0,
                    daysSinceWatch = null,
                    daysSinceRelease = null,
                    previous = cached?.let { PriorityResultWire(it.priority.toInt(), "P${it.priority}", it.reason.orEmpty()) },
                    preview = PriorityResultWire(5, "P5", "snapshot unavailable"),
                    downloads = emptyList(),
                )
            } else {
                val snap = preview.snapshot
                val aired = snap.monitoredEpisodesAired
                val watched = snap.monitoredEpisodesWatched
                val unwatched = aired - watched
                val now = java.time.Instant.now()
                val dsw = snap.lastWatchedAt?.let { java.time.Duration.between(it, now).toDays().toInt() }
                val dsr = snap.episodeReleaseDate?.let { java.time.Duration.between(it, now).toDays().toInt() }

                // Overlay preview priority on each managed download so
                // we can re-run the defer-band calc and report "would
                // still be deferred" per download.
                val overlayedView = managed.map { row ->
                    val overlay = if (row.series_id == sid) preview.result.priority else row.current_priority.toInt()
                    org.yoshiz.app.prioritarr.backend.enforcement.ManagedDownloadView(
                        client = row.client,
                        clientId = row.client_id,
                        priority = overlay,
                        seriesId = row.series_id,
                        seasonNumber = null,
                        episodeNumber = null,
                        state = if (row.paused_by_us == 1L)
                            org.yoshiz.app.prioritarr.backend.enforcement.ManagedState.PAUSED_BY_US
                        else
                            org.yoshiz.app.prioritarr.backend.enforcement.ManagedState.RUNNING,
                        etaSeconds = null,
                    )
                }
                val decisions = org.yoshiz.app.prioritarr.backend.enforcement
                    .computeEnforcement(overlayedView, org.yoshiz.app.prioritarr.backend.enforcement.ComputeEnforcementContext())
                val pausedHashes = decisions
                    .filterValues { it.targetState == org.yoshiz.app.prioritarr.backend.enforcement.TargetState.DEFERRED }
                    .keys

                PriorityPreviewEntry(
                    seriesId = sid,
                    title = title,
                    monitoredSeasons = snap.monitoredSeasons,
                    monitoredEpisodesAired = aired,
                    monitoredEpisodesWatched = watched,
                    unwatched = unwatched,
                    watchPct = if (aired > 0) watched.toDouble() / aired.toDouble() else 0.0,
                    daysSinceWatch = dsw,
                    daysSinceRelease = dsr,
                    previous = cached?.let { PriorityResultWire(it.priority.toInt(), "P${it.priority}", it.reason.orEmpty()) },
                    preview = PriorityResultWire(
                        preview.result.priority,
                        preview.result.label,
                        preview.result.reason,
                    ),
                    downloads = managed.map { row ->
                        ManagedDownloadPreview(
                            client = row.client,
                            clientId = row.client_id,
                            currentPriority = row.current_priority.toInt(),
                            currentlyPausedByUs = row.paused_by_us == 1L,
                            wouldBePaused = row.client_id in pausedHashes,
                        )
                    },
                )
            }
        }
        call.respond(PriorityPreviewResponse(thresholds = patched, entries = entries))
    }

    post("/mappings/refresh") {
        // Use an in-memory cache for the ad-hoc refresh to avoid stomping on
        // the production Redis during dry-run. In non-dry-run mode, the
        // scheduler's periodic refresh uses the real cache; this endpoint is
        // intentionally side-effect-light.
        val cache = org.yoshiz.app.prioritarr.backend.mapping.InMemoryMappingCache()
        val stats = refreshMappings(state.sonarr, state.tautulli, cache, state.mappings, state.plex)
        state.eventBus.publish(
            "mapping-refreshed",
            Json.encodeToJsonElement(org.yoshiz.app.prioritarr.backend.mapping.RefreshStats.serializer(), stats),
        )
        call.respond(ActionResult(ok = true, refreshStats = stats))
    }
}

/**
 * Compute deep-link URLs for a series across every third-party tool
 * we know about. Each field is nullable — if the ingredients for a
 * particular URL aren't available (no plex_key, no titleSlug, no
 * origin), that field stays null and the UI just doesn't render a
 * link for it.
 *
 * This is deliberately string-construction, not a full URL-parse
 * round-trip — the deploy-local Traefik routes (/sonarr, /tautulli,
 * /qbittorrent, /sabnzbd) are stable across prioritarr's user base,
 * and Plex/Trakt public URL shapes are documented API patterns.
 */
private fun buildExternalLinks(
    origin: String?,
    titleSlug: String?,
    tvdbId: Long?,
    plexKey: String?,
    hasQbit: Boolean,
    hasSab: Boolean,
): ExternalLinks {
    val base = origin?.trimEnd('/')
    return ExternalLinks(
        sonarr = if (base != null && titleSlug != null) "$base/sonarr/series/$titleSlug" else null,
        // Trakt's "by TVDB" permalink redirects to the show's canonical page.
        trakt = tvdbId?.let { "https://trakt.tv/search/tvdb/$it?id_type=show" },
        // Tautulli doesn't accept a query-string deep link to a specific
        // media item; users land on the library index and click through.
        // Surface the rating_key in the URL so a future Tautulli release
        // that supports it lights up automatically.
        tautulli = if (base != null && plexKey != null) "$base/tautulli/#?rating_key=$plexKey" else null,
        // Plex web deep links need the server's machine id which we
        // don't track; the subdomain form resolves in most deployments.
        plex = base?.let { it.replace("://", "://plex.").replaceAfter(".", "/") + "web/index.html" }
            ?.takeIf { false }, // disabled until we expose Plex machine id
        qbit = if (base != null && hasQbit) "$base/qbittorrent/" else null,
        sab = if (base != null && hasSab) "$base/sabnzbd/" else null,
    )
}

private fun parseEpisodeIds(raw: String?): List<Long> =
    raw?.let {
        try {
            Json.parseToJsonElement(it).jsonArray.map { e -> e.jsonPrimitive.long }
        } catch (_: Exception) { emptyList() }
    } ?: emptyList()

private val kotlinx.serialization.json.JsonPrimitive.long: Long get() = this.content.toLong()

/**
 * Apply a single-item download action. Used by the bulk endpoint; the
 * existing single-item route throws exceptions directly and is left
 * untouched to avoid churn in its error shape.
 *
 * Returns an outcome instead of throwing — in a bulk batch we want a
 * per-item verdict even when some fail. Dry-run is encoded the same
 * way the single-item path does it (audit entry + ok=true).
 */
private suspend fun applyDownloadAction(
    state: AppState,
    client: String,
    clientId: String,
    action: String,
): BulkItemResult {
    if (action == "untrack") {
        if (state.db.getManagedDownload(client, clientId) == null) {
            return BulkItemResult(client, clientId, ok = false, message = "not tracked")
        }
        state.db.deleteManagedDownload(client, clientId)
        state.eventBus.publish(
            "download-untracked",
            Json.parseToJsonElement("""{"client":"$client","client_id":"$clientId"}"""),
        )
        return BulkItemResult(client, clientId, ok = true, message = "untracked")
    }

    val row = state.db.getManagedDownload(client, clientId)
        ?: return BulkItemResult(client, clientId, ok = false, message = "not tracked")

    if (action == "pause" && row.paused_by_us == 1L) {
        return BulkItemResult(client, clientId, ok = true, message = "already paused")
    }

    if (state.settings.dryRun) {
        state.db.appendAudit(
            action = org.yoshiz.app.prioritarr.backend.AuditAction.DRY_RUN_ACTION,
            seriesId = row.series_id,
            client = client,
            clientId = clientId,
            details = Json.parseToJsonElement("""{"requested_action":"$action"}"""),
        )
        return BulkItemResult(client, clientId, ok = true, message = "dry-run: $action")
    }

    val dc = state.downloadClients[client]
        ?: return BulkItemResult(client, clientId, ok = false, message = "unknown client: $client")
    try {
        when (action) {
            "pause" -> dc.pauseOne(clientId)
            "resume" -> dc.resumeOne(clientId)
            "boost" -> dc.boostOne(clientId)
            "demote" -> dc.demoteOne(clientId)
            "delete" -> {
                dc.deleteOne(clientId, deleteFiles = true)
                state.db.deleteManagedDownload(client, clientId)
            }
            else -> return BulkItemResult(client, clientId, ok = false, message = "unknown action: $action")
        }
    } catch (e: Exception) {
        return BulkItemResult(client, clientId, ok = false, message = "upstream: ${e.message}")
    }

    if (action == "pause") {
        state.db.upsertManagedDownload(
            client = row.client,
            clientId = row.client_id,
            seriesId = row.series_id,
            episodeIds = parseEpisodeIds(row.episode_ids),
            initialPriority = row.initial_priority,
            currentPriority = row.current_priority,
            pausedByUs = true,
            firstSeenAt = row.first_seen_at,
            lastReconciledAt = org.yoshiz.app.prioritarr.backend.database.Database.nowIsoOffset(),
        )
    }
    state.eventBus.publish(
        "download-action",
        Json.parseToJsonElement("""{"client":"$client","client_id":"$clientId","action":"$action"}"""),
    )
    return BulkItemResult(client, clientId, ok = true, message = action)
}

/** Cached-per-request live state for a managed download. */
internal data class LiveDownloadState(val state: String?, val errorMessage: String?)

/**
 * Query qBit + SAB for current state + error messages for the given
 * managed rows. Best-effort: any upstream failure results in null
 * entries rather than failing the whole detail response. Key shape:
 * "<client>:<clientId>" so series with mixed qbit/sab downloads
 * don't collide.
 */
internal suspend fun fetchLiveStates(
    state: org.yoshiz.app.prioritarr.backend.app.AppState,
    managed: List<org.yoshiz.app.prioritarr.backend.database.Managed_downloads>,
): Map<String, LiveDownloadState> {
    val out = HashMap<String, LiveDownloadState>()
    val qbitIds = managed.filter { it.client == org.yoshiz.app.prioritarr.backend.DownloadClientName.QBIT.wire }.map { it.client_id }.toSet()
    val sabIds = managed.filter { it.client == org.yoshiz.app.prioritarr.backend.DownloadClientName.SAB.wire }.map { it.client_id }.toSet()

    if (qbitIds.isNotEmpty()) {
        try {
            for (t in state.qbit.getTorrents()) {
                val obj = (t as? JsonObject) ?: continue
                val hash = obj["hash"]?.jsonPrimitive?.contentOrNull ?: continue
                if (hash !in qbitIds) continue
                val st = obj["state"]?.jsonPrimitive?.contentOrNull
                // qBit exposes no free-form error field; infer from state.
                val err = when (st) {
                    "error" -> "torrent in error state (check qBit UI for details)"
                    "missingFiles" -> "files missing on disk"
                    "stalledDL" -> "stalled — no peers / dead trackers"
                    else -> null
                }
                out["qbit:$hash"] = LiveDownloadState(state = st, errorMessage = err)
            }
        } catch (_: Exception) { /* leave entries null */ }
    }

    if (sabIds.isNotEmpty()) {
        try {
            val slotsQueue = state.sab.getQueue()
            for (s in slotsQueue) {
                val obj = (s as? JsonObject) ?: continue
                val nzoId = obj["nzo_id"]?.jsonPrimitive?.contentOrNull ?: continue
                if (nzoId !in sabIds) continue
                val status = obj["status"]?.jsonPrimitive?.contentOrNull
                out["sab:$nzoId"] = LiveDownloadState(state = status, errorMessage = null)
            }
            // History catches already-finished jobs (may have fail_message).
            for (s in state.sab.getHistory(limit = 200)) {
                val obj = (s as? JsonObject) ?: continue
                val nzoId = obj["nzo_id"]?.jsonPrimitive?.contentOrNull ?: continue
                if (nzoId !in sabIds) continue
                val status = obj["status"]?.jsonPrimitive?.contentOrNull
                val fail = obj["fail_message"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                out["sab:$nzoId"] = LiveDownloadState(state = status, errorMessage = fail)
            }
        } catch (_: Exception) { /* leave entries null */ }
    }
    return out
}

/**
 * Deep-link into the download client's own UI for an item. qBit's
 * WebUI has no per-torrent URL; best we can do is land on the main
 * page. SAB's detail URL uses the nzo_id query param.
 */
internal fun buildClientDeepLink(uiOrigin: String?, client: String, clientId: String): String? {
    val base = uiOrigin?.trimEnd('/') ?: return null
    return when (client) {
        "qbit" -> "$base/qbittorrent/"
        "sab" -> "$base/sabnzbd/?nzo_id=$clientId"
        else -> null
    }
}
