package org.yoshiz.app.prioritarr.backend.app

import io.ktor.client.request.get
import kotlinx.coroutines.async
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.statuspages.StatusPages
import org.yoshiz.app.prioritarr.backend.auth.apiKey
import org.yoshiz.app.prioritarr.backend.errors.InternalException
import org.yoshiz.app.prioritarr.backend.errors.PrioritarrException
import org.yoshiz.app.prioritarr.backend.errors.respondProblem
import org.yoshiz.app.prioritarr.backend.errors.toProblem
import io.ktor.server.request.path
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import org.yoshiz.app.prioritarr.backend.api.v2.v2Routes
import org.yoshiz.app.prioritarr.backend.api.v2.subtitleQualityRoutes
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.yoshiz.app.prioritarr.backend.health.checkLiveness
import org.yoshiz.app.prioritarr.backend.health.checkReadiness
import org.yoshiz.app.prioritarr.backend.schemas.DependencyStatus
import org.yoshiz.app.prioritarr.backend.schemas.HealthOk
import org.yoshiz.app.prioritarr.backend.schemas.HealthUnhealthy
import org.yoshiz.app.prioritarr.backend.schemas.InjectSeriesMappingRequest
import org.yoshiz.app.prioritarr.backend.schemas.OkResponse
import org.yoshiz.app.prioritarr.backend.schemas.OnGrabIgnored
import org.yoshiz.app.prioritarr.backend.schemas.OnGrabProcessed
import org.yoshiz.app.prioritarr.backend.schemas.OnGrabDuplicate
import org.yoshiz.app.prioritarr.backend.schemas.PlexEventOk
import org.yoshiz.app.prioritarr.backend.schemas.PlexEventUnmatched
import io.ktor.server.application.application
import kotlinx.coroutines.launch
import org.yoshiz.app.prioritarr.backend.webhooks.eventKey
import org.yoshiz.app.prioritarr.backend.webhooks.handleOnGrab
import org.yoshiz.app.prioritarr.backend.webhooks.handleWatched
import org.yoshiz.app.prioritarr.backend.webhooks.parseOnGrabPayload
import org.yoshiz.app.prioritarr.backend.webhooks.parseTautulliWatched
import org.yoshiz.app.prioritarr.backend.webhooks.runOnGrabFollowup
import org.yoshiz.app.prioritarr.backend.webhooks.sonarrImportedFilePath
import org.yoshiz.app.prioritarr.backend.database.Database
import org.yoshiz.app.prioritarr.backend.liveSettings
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime

val appJson = Json {
    encodeDefaults = true
    explicitNulls = true
    ignoreUnknownKeys = true
}

private val logger = LoggerFactory.getLogger("org.yoshiz.app.prioritarr.backend.app")

fun Application.prioritarrModule(
    state: AppState,
    /**
     * Run the English-SRT ladder for episodes Sonarr has just imported.
     *
     * An import is the one moment we know both that the file exists and
     * that the series is one the viewer follows, and it is naturally
     * bounded — this box sees ~3 imports a day, versus the ~1,750
     * episodes a library sweep would consider. That is what makes the
     * expensive Whisper rung affordable here.
     *
     * Injected rather than read off [AppState] because the ladder is
     * built after the state object in Main.kt. Defaults to a no-op so
     * the module can be installed in tests without one.
     */
    runLadderForImport: suspend (seriesId: Long, episodeIds: List<Long>) -> Unit = { _, _ -> },
) {
    install(ContentNegotiation) { json(appJson) }

    // Spec C §10 — CORS for /api/v2/*. Allow localhost for dev + the
    // configured UI origin for prod. Credentials off; API key lives in
    // a header, not a cookie, so credentials are not needed.
    install(io.ktor.server.plugins.cors.routing.CORS) {
        allowHost("localhost", schemes = listOf("http", "https"))
        allowHost("localhost:5173", schemes = listOf("http"))
        allowHost("localhost:3000", schemes = listOf("http"))
        state.settings.uiOrigin?.let { origin ->
            val scheme = origin.substringBefore("://", "https")
            val hostPort = origin.substringAfter("://")
            allowHost(hostPort, schemes = listOf(scheme))
        }
        allowMethod(io.ktor.http.HttpMethod.Get)
        allowMethod(io.ktor.http.HttpMethod.Post)
        allowMethod(io.ktor.http.HttpMethod.Delete)
        allowMethod(io.ktor.http.HttpMethod.Options)
        allowHeader(io.ktor.http.HttpHeaders.ContentType)
        allowHeader("X-Api-Key")
        allowHeader(io.ktor.http.HttpHeaders.Authorization)
        allowHeader("Last-Event-ID")
    }

    // Spec §5.3 "always-200 webhook" shield — any unhandled exception on
    // webhook paths is downgraded to a 200 JSON body. Health/ready/testing
    // retain normal error semantics.
    install(StatusPages) {
        exception<Throwable> { call, cause ->
            val path = call.request.path()
            when {
                // Spec A §5.3 always-200 webhooks — never emit an error body.
                path == "/api/sonarr/on-grab" -> {
                    logger.warn("sonarr on-grab webhook exception: ${cause.message}")
                    call.respond(OnGrabIgnored(eventType = "unknown"))
                }
                path == "/api/plex-event" -> {
                    logger.warn("plex-event webhook exception: ${cause.message}")
                    call.respond(PlexEventUnmatched(plex_key = ""))
                }
                // Spec C §6 — /api/v2/* errors use RFC 7807 Problem Details.
                cause is PrioritarrException -> {
                    call.respondProblem(cause.toProblem(path), cause.httpStatus)
                }
                path.startsWith("/api/v2/") -> {
                    logger.error("unhandled v2 exception on $path", cause)
                    call.respondProblem(
                        InternalException(cause.message.orEmpty()).toProblem(path),
                        HttpStatusCode.InternalServerError,
                    )
                }
                else -> call.respondText(
                    """{"detail":"${cause.message?.replace("\"", "'")}"}""",
                    ContentType.Application.Json,
                    HttpStatusCode.InternalServerError,
                )
            }
        }
    }

    // Spec C §5 — X-Api-Key auth, applied only to /api/v2/* in routing{}.
    install(Authentication) {
        apiKey("api_key") {
            expectedKey = state.settings.apiKey
        }
    }
    if (state.settings.apiKey == null) {
        logger.warn("PRIORITARR_API_KEY is not set — /api/v2/* endpoints will accept all requests.")
    }

    routing {
        get("/health") {
            val (ok, body) = checkLiveness(state.db)
            if (ok) call.respond(HttpStatusCode.OK, body as HealthOk)
            else call.respond(HttpStatusCode.ServiceUnavailable, body as HealthUnhealthy)
        }

        get("/ready") {
            val deps = checkDependencies(state)
            val body = checkReadiness(state.db, deps)
            val status = if (body.status == "ok") HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable
            call.respond(status, body)
        }

        get("/openapi.json") {
            // Spec B §8.1: serve the committed openapi.json verbatim. Loaded
            // from the classpath where the build plugin drops it.
            val stream = javaClass.classLoader.getResourceAsStream("openapi.json")
            if (stream == null) {
                call.respondText("""{"detail":"openapi.json not on classpath"}""",
                    ContentType.Application.Json, HttpStatusCode.InternalServerError)
            } else {
                call.respondText(stream.reader().readText(), ContentType.Application.Json)
            }
        }

        versionRoute()

        post("/api/sonarr/on-grab") {
            val raw = call.receiveText()
            val payload = appJson.parseToJsonElement(raw) as JsonObject
            val eventType = payload["eventType"]?.jsonPrimitive?.contentOrNull ?: "unknown"

            // Route by eventType. Grab is the original flow; the other
            // events fire SSE notifications so the UI's drawer can
            // invalidate its detail query without waiting for the
            // next poll. Test events just 200 so Sonarr's "Test
            // connection" button succeeds.
            when (eventType) {
                "Grab" -> {
                    val event = parseOnGrabPayload(payload)
                    val priorityResult = state.priorityService.priorityForSeries(event.seriesId)
                    // handleOnGrab does its own dedupe + upsert + audit.
                    val processed = handleOnGrab(
                        event, state.db, priorityResult.priority, dryRun = state.settings.dryRun
                    )
                    if (processed) {
                        application.launch {
                            val s = liveSettings(state.db, state.settings)
                            runOnGrabFollowup(
                                event = event,
                                priority = priorityResult.priority,
                                sonarr = state.sonarr,
                                db = state.db,
                                followupCap = s.intervals.backfillP1P2FollowupEpisodes,
                                cooldownSeconds = s.intervals.backfillP1P2CooldownMinutes * 60L,
                            )
                        }
                        if (priorityResult.priority == 1) {
                            application.launch {
                                // Give Sonarr a moment to register the grab in
                                // the download client, then force the fresh P1
                                // download to top-of-queue immediately rather
                                // than waiting for the next 15-min reconcile.
                                kotlinx.coroutines.delay(5_000)
                                val rs = liveSettings(state.db, state.settings)
                                runCatching {
                                    org.yoshiz.app.prioritarr.backend.reconcile.reconcileAll(
                                        qbit = state.qbit,
                                        sab = state.sab,
                                        sonarr = state.sonarr,
                                        db = state.db,
                                        priorityService = state.priorityService,
                                        bandwidth = state.bandwidthSource.current(),
                                        p5Ratchet = state.p5RatchetSource.current(),
                                        telemetry = state.downloadTelemetry,
                                        dryRun = rs.dryRun,
                                    )
                                }.onFailure {
                                    logger.warn("p1-grab enforcement nudge failed: ${it.message}")
                                }
                            }
                        }
                        call.respond(OnGrabProcessed(priority = priorityResult.priority, label = priorityResult.label))
                    } else {
                        call.respond(OnGrabDuplicate(priority = priorityResult.priority, label = priorityResult.label))
                    }
                }

                // Episode imported — Sonarr moved the downloaded file
                // into the library. Invalidate the priority cache so
                // the drawer's "Why this priority" recomputes with the
                // new hasFile state, then push an SSE event.
                "Download" -> {
                    val seriesId = (payload["series"] as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                    val episodes = (payload["episodes"] as? kotlinx.serialization.json.JsonArray).orEmpty()
                        .mapNotNull { (it as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull?.toLongOrNull() }
                    if (seriesId != null) {
                        state.db.invalidatePriorityCache(seriesId)
                        episodes.forEach { state.db.clearPriorityAttempt(Database.BAND_P1P2, it) }
                        state.eventBus.publish(
                            "episode-imported",
                            kotlinx.serialization.json.Json.parseToJsonElement(
                                """{"series_id":$seriesId,"episode_ids":${episodes}}""",
                            ),
                        )
                        logger.info("[sonarr-webhook] Download: series {} episodes {}", seriesId, episodes)
                        application.launch {
                            org.yoshiz.app.prioritarr.backend.webhooks.recomputeAfterImport(
                                seriesId = seriesId,
                                importedEpisodeIds = episodes,
                                fetchEpisodes = { state.sonarr.getEpisodes(it) },
                                recompute = { state.priorityService.priorityForSeries(it); Unit },
                            )
                        }
                    }

                    // Event-driven subtitle extraction: the instant Sonarr
                    // imports a file, turn its embedded TEXT sub into an
                    // external .srt sidecar (same logic as the sub-extract
                    // backfill job, applied to just this file). Fire-and-forget
                    // so the webhook still responds immediately.
                    val s = liveSettings(state.db, state.settings)
                    if (s.subExtractEnabled) {
                        val filePath = sonarrImportedFilePath(payload)
                        if (filePath != null && s.subExtractPaths.any {
                                filePath.startsWith(it.trimEnd('/') + "/") || filePath == it
                            }
                        ) {
                            application.launch {
                                runCatching {
                                    state.subtitleExtractor.extractForFile(java.nio.file.Paths.get(filePath))
                                }.onFailure {
                                    logger.warn(
                                        "[sonarr-webhook] on-import sub-extract failed for {}: {}",
                                        filePath, it.message,
                                    )
                                }
                            }
                        }
                    }
                    // Then the rest of the ladder. Extraction above only
                    // covers rung 1 (embedded English track); an episode
                    // whose release ships no English subs at all — the
                    // case that started this — still has nothing, and
                    // needs Bazarr and then Whisper. Fire-and-forget,
                    // after the extraction above so a sidecar it just
                    // wrote is seen and the ladder stops at SATISFIED.
                    //
                    // Deliberately NOT behind the Plex-idle gate the
                    // sweep uses. That gate protects a 1,750-episode
                    // backfill; this path is ~3 episodes a day, and it
                    // is the ONLY path that can reach Whisper — the
                    // sweep orders candidates by the cached download
                    // priority, which is P5 for anything already on
                    // disk, so deferring here would mean the episode
                    // simply never gets subtitles. Whisper is capped at
                    // 8 CPUs in compose, which leaves room for a live
                    // transcode alongside it.
                    if (s.subLadderEnabled && seriesId != null && episodes.isNotEmpty()) {
                        application.launch {
                            runCatching { runLadderForImport(seriesId, episodes) }
                                .onFailure {
                                    logger.warn(
                                        "[sonarr-webhook] on-import sub-ladder failed for series {}: {}",
                                        seriesId, it.message,
                                    )
                                }
                        }
                    }
                    call.respond(OnGrabIgnored(eventType = eventType))
                }

                // Episode file deleted — user removed via Sonarr UI or
                // the watched-archiver. Push so any open drawer re-fetches.
                "EpisodeFileDelete" -> {
                    val seriesId = (payload["series"] as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                    if (seriesId != null) {
                        state.eventBus.publish(
                            "episode-deleted",
                            kotlinx.serialization.json.Json.parseToJsonElement("""{"series_id":$seriesId}"""),
                        )
                        logger.info("[sonarr-webhook] EpisodeFileDelete: series {}", seriesId)
                    }
                    call.respond(OnGrabIgnored(eventType = eventType))
                }

                // Series removed — clear priority cache + any managed
                // downloads that may still reference it.
                "SeriesDelete" -> {
                    val seriesId = (payload["series"] as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                    if (seriesId != null) {
                        state.db.invalidatePriorityCache(seriesId)
                        state.eventBus.publish(
                            "series-removed",
                            kotlinx.serialization.json.Json.parseToJsonElement("""{"series_id":$seriesId}"""),
                        )
                        logger.info("[sonarr-webhook] SeriesDelete: series {}", seriesId)
                    }
                    call.respond(OnGrabIgnored(eventType = eventType))
                }

                // Import failed — surface in the UI so operator can
                // investigate. Usually means Sonarr couldn't match
                // the file or a permission / path issue occurred.
                "ManualInteractionRequired" -> {
                    val seriesId = (payload["series"] as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                    val msg = payload["message"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    state.eventBus.publish(
                        "import-failed",
                        kotlinx.serialization.json.Json.parseToJsonElement(
                            """{"series_id":${seriesId ?: "null"},"message":"${msg.replace("\"", "\\\"")}"}""",
                        ),
                    )
                    logger.warn("[sonarr-webhook] ManualInteractionRequired: series {} msg={}", seriesId, msg)
                    call.respond(OnGrabIgnored(eventType = eventType))
                }

                // Test + everything else: 200 so Sonarr's test button
                // succeeds and new event types don't 500.
                else -> {
                    call.respond(OnGrabIgnored(eventType = eventType))
                }
            }
        }

        // SAB post-processing webhook. Configure SAB with a
        // "Post-Processing Script" that curls this endpoint on
        // completion (wrapper script in /config/scripts/). Fields
        // we care about: nzo_id, status (Completed / Failed),
        // fail_message, category. Emits download-completed or
        // download-failed so the UI flips the state promptly
        // rather than waiting for the 15-min reconcile.
        post("/api/sab/webhook") {
            val raw = try { call.receiveText() } catch (_: Exception) { "" }
            val nzoId = call.request.queryParameters["nzo_id"]
                ?: call.request.queryParameters["nzo"]
                ?: runCatching { (appJson.parseToJsonElement(raw) as JsonObject)["nzo_id"]?.jsonPrimitive?.contentOrNull }.getOrNull()
            val status = call.request.queryParameters["status"]
                ?: runCatching { (appJson.parseToJsonElement(raw) as JsonObject)["status"]?.jsonPrimitive?.contentOrNull }.getOrNull()
            val failMessage = call.request.queryParameters["fail_message"]
                ?: runCatching { (appJson.parseToJsonElement(raw) as JsonObject)["fail_message"]?.jsonPrimitive?.contentOrNull }.getOrNull()
            if (nzoId == null) {
                call.respond(io.ktor.http.HttpStatusCode.BadRequest, OnGrabIgnored(eventType = "sab:missing_nzo_id"))
                return@post
            }
            val eventName = when {
                status.equals("Failed", ignoreCase = true) -> "download-failed"
                status.equals("Completed", ignoreCase = true) -> "download-completed"
                else -> "download-status-update"
            }
            state.eventBus.publish(
                eventName,
                kotlinx.serialization.json.Json.parseToJsonElement(
                    """{"nzo_id":"${nzoId.replace("\"","\\\"")}","status":"${status ?: ""}","fail_message":"${(failMessage ?: "").replace("\"","\\\"")}"}""",
                ),
            )
            logger.info("[sab-webhook] {} nzo={} status={}", eventName, nzoId, status)
            call.respond(OnGrabProcessed(priority = 0, label = eventName))
        }

        post("/api/plex-event") {
            val raw = call.receiveText()
            val payload = appJson.parseToJsonElement(raw) as JsonObject
            val event = parseTautulliWatched(payload)
            val seriesId = state.mappings.seriesIdForPlexKey(event.plexShowKey)

            if (seriesId == null) {
                call.respond(PlexEventUnmatched(plex_key = event.plexShowKey))
                return@post
            }
            handleWatched(seriesId, state.db)
            call.respond(PlexEventOk(series_id = seriesId))
        }

        authenticate("api_key") {
            route("/api/v2") {
                v2Routes(state)
                subtitleQualityRoutes(state) {
                    org.yoshiz.app.prioritarr.backend.liveSettings(state.db, state.settings)
                }
            }
        }

        if (state.settings.testMode) {
            logger.warn(
                "PRIORITARR_TEST_MODE is enabled — test-mode endpoints mounted at " +
                    "/api/v1/_testing/*. Never enable this in production."
            )
            post("/api/v1/_testing/reset") {
                state.db.resetAllState()
                state.mappings.clear()
                call.respond(OkResponse())
            }

            // Fill series_cache from Sonarr now. The scheduler's
            // refresh-series-cache is a HEAVY job (one launch per tick,
            // alphabetical), so a fresh container can wait many minutes
            // for it; the UI end-to-end test needs the series at once.
            post("/api/v1/_testing/refresh-series-cache") {
                org.yoshiz.app.prioritarr.backend.series.refreshSeriesCache(state.sonarr, state.db)
                call.respond(OkResponse())
            }

            post("/api/v1/_testing/stale-heartbeat") {
                val staleTs = OffsetDateTime.now().minusDays(365)
                    .format(org.yoshiz.app.prioritarr.backend.database.Database.ISO_OFFSET)
                state.db.q.upsertHeartbeat(staleTs)
                call.respond(OkResponse())
            }

            post("/api/v1/_testing/inject-series-mapping") {
                val body = call.receiveText()
                val req = appJson.decodeFromString(InjectSeriesMappingRequest.serializer(), body)
                state.mappings.inject(req.plex_key, req.series_id)
                call.respond(OkResponse())
            }
        }

        // ---- Static UI (Spec D Task 14) ----
        // Serve the bundled React app from the /static/ resource tree.
        // Implemented manually (no Ktor static DSL) so the SPA fallback
        // is explicit. IMPORTANT: this block must come AFTER every
        // /api/* route so the API wins the router race.
        get("/{path...}") {
            val raw = call.parameters.getAll("path")?.joinToString("/").orEmpty()
            val path = if (raw.isEmpty() || !raw.contains('.')) "static/index.html" else "static/$raw"
            // A missing asset is a 404, never index.html: served as
            // JavaScript, the HTML fallback blanks the page with
            // "Unexpected token '<'" instead of failing visibly.
            val stream = javaClass.classLoader.getResourceAsStream(path)
                ?: return@get call.respondText(
                    if (path == "static/index.html") "UI not bundled." else "Not found.",
                    status = HttpStatusCode.NotFound,
                )
            val contentType = when (path.substringAfterLast('.').lowercase()) {
                "html" -> ContentType.Text.Html
                "js" -> ContentType.Text.JavaScript
                "css" -> ContentType.Text.CSS
                "json" -> ContentType.Application.Json
                "svg" -> ContentType.Image.SVG
                "png" -> ContentType.Image.PNG
                "ico" -> ContentType("image", "x-icon")
                else -> ContentType.Application.OctetStream
            }
            call.respondBytes(stream.readBytes(), contentType)
        }
    }
}

/**
 * On-demand ladder trigger — "do this one episode now". Bypasses the
 * priority gate and the backoff schedule entirely (both live inside
 * [org.yoshiz.app.prioritarr.backend.reconcile.SubtitleLadder.sweep],
 * which this route never calls); it still runs the requested episode
 * through [org.yoshiz.app.prioritarr.backend.reconcile.SubtitleLadder.runOne],
 * so the never-clobber sidecar guarantee and the global Whisper mutex
 * both still apply. One call climbs exactly one rung — a `NO_SOURCE`
 * response after only a Bazarr trigger is expected, not a bug; Bazarr
 * resolves asynchronously and the result shows up on a later call.
 *
 * Requires the `api_key` auth provider ([Authentication] + the
 * `apiKey` extension) to already be installed on the [Application] —
 * same requirement as every other v2-prefixed route below. This is
 * NOT optional here: an unauthenticated caller could trigger a
 * Whisper `task=translate` run (minutes of saturated CPU) for an
 * arbitrary episode id, on a box that also serves live Plex
 * transcodes, and this route deliberately bypasses the Plex/
 * congestion gate that normally keeps the ladder off the CPU during
 * playback.
 *
 * Responds via [io.ktor.server.response.respondText] with hand-built
 * JSON, matching this file's existing style (see the openapi.json
 * handler and the StatusPages catch-all above) rather than
 * `call.respond(...)` + ContentNegotiation.
 *
 * @param enabled live read of `subLadderEnabled`. False responds 503
 *   and runs nothing: the feature ships disabled, and that has to hold
 *   for the HTTP surface too, or an api-key holder can start a
 *   multi-minute Whisper run (gate deliberately bypassed) on a feature
 *   the operator has switched off.
 * @param runLadderFor returns the ladder outcome's name, or null when
 *   the episode is unknown to Sonarr (or has no file yet to act on).
 */
fun Application.subtitleLadderRoutes(
    enabled: () -> Boolean,
    runLadderFor: suspend (Long) -> String?,
) {
    // Single-flight: only R3 is serialised inside the ladder, so N
    // concurrent POSTs would otherwise spawn N concurrent ffprobe/ffmpeg
    // processes before ever reaching the whisper mutex. Rejecting (rather
    // than queueing) is deliberate - a queued request would just stack
    // minutes of CPU work behind the one already running.
    val inFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    routing {
        // Same auth wrapper as every other /api/v2/* route (see the
        // authenticate("api_key") { route("/api/v2") { v2Routes(state) } }
        // block above): this endpoint triggers a Whisper task=translate
        // run on a caller-supplied episode id, which is real CPU cost and
        // deliberately bypasses the Plex/congestion gate (a manual request
        // means "now"). Leaving it unauthenticated would make it a trivial
        // CPU-exhaustion vector against the same box serving live Plex
        // transcodes.
        authenticate("api_key") {
            route("/api/v2") {
                post("/subtitles/ladder/{episodeId}") {
                    if (!enabled()) {
                        call.respondText(
                            """{"error":"sub-ladder is disabled"}""",
                            ContentType.Application.Json,
                            HttpStatusCode.ServiceUnavailable,
                        )
                        return@post
                    }
                    val id = call.parameters["episodeId"]?.toLongOrNull()
                    if (id == null) {
                        call.respondText(
                            """{"error":"episodeId must be numeric"}""",
                            ContentType.Application.Json,
                            HttpStatusCode.BadRequest,
                        )
                        return@post
                    }
                    if (!inFlight.compareAndSet(false, true)) {
                        call.respondText(
                            """{"error":"a ladder run is already in progress"}""",
                            ContentType.Application.Json,
                            HttpStatusCode.TooManyRequests,
                        )
                        return@post
                    }
                    val outcome = try {
                        runLadderFor(id)
                    } finally {
                        inFlight.set(false)
                    }
                    if (outcome == null) {
                        call.respondText(
                            """{"error":"episode not found"}""",
                            ContentType.Application.Json,
                            HttpStatusCode.NotFound,
                        )
                    } else {
                        call.respondText(
                            """{"outcome":"$outcome"}""",
                            ContentType.Application.Json,
                            HttpStatusCode.OK,
                        )
                    }
                }
            }
        }
    }
}

/**
 * TCP-only probe client with 2s connect+read timeouts. Used by /ready
 * to avoid inheriting the 120s timeouts of the main Sonarr/Tautulli
 * clients. Only the fact that /some-url responds is interesting, not
 * the body.
 */
private val probeClient by lazy {
    io.ktor.client.HttpClient(io.ktor.client.engine.cio.CIO) {
        install(io.ktor.client.plugins.HttpTimeout) {
            requestTimeoutMillis = 2_000
            connectTimeoutMillis = 2_000
            socketTimeoutMillis = 2_000
        }
        expectSuccess = false
    }
}

/**
 * Four upstream reachability probes in parallel, 2s max each.
 * A probe succeeds if the upstream answers with *any* HTTP response
 * (2xx, 3xx, 4xx all count as "reachable"). 5xx or no response →
 * UNREACHABLE.
 */
private suspend fun checkDependencies(state: AppState): Map<String, DependencyStatus> = kotlinx.coroutines.coroutineScope scope@{
    suspend fun probe(url: String): DependencyStatus = try {
        val resp = probeClient.get(url)
        if (resp.status.value < 500) DependencyStatus.OK else DependencyStatus.UNREACHABLE
    } catch (e: Exception) {
        DependencyStatus.UNREACHABLE
    }
    val sonarr = async { probe(state.settings.sonarrUrl.trimEnd('/') + "/api/v3/system/status") }
    val tautulli = async { probe(state.settings.tautulliUrl.trimEnd('/') + "/api/v2?apikey=${state.settings.tautulliApiKey}&cmd=arnold") }
    val qbit = async { probe(state.settings.qbitUrl.trimEnd('/') + "/api/v2/app/version") }
    val sab = async { probe(state.settings.sabUrl.trimEnd('/') + "/sabnzbd/api?mode=version&output=json&apikey=${state.settings.sabApiKey}") }
    mapOf(
        "sonarr" to sonarr.await(),
        "tautulli" to tautulli.await(),
        "qbit" to qbit.await(),
        "sab" to sab.await(),
    )
}
