package org.yoshiz.app.prioritarr.backend.health

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.slf4j.LoggerFactory
import org.yoshiz.app.prioritarr.backend.ConnectionTestStatus
import org.yoshiz.app.prioritarr.backend.config.Settings
import org.yoshiz.app.prioritarr.backend.connections.ConnectionTestResult
import org.yoshiz.app.prioritarr.backend.database.Database
import org.yoshiz.app.prioritarr.backend.orchestration.parseCommands
import org.yoshiz.app.prioritarr.backend.schemas.ProviderStatus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import java.time.Duration
import java.time.Instant

/**
 * Probes the upstreams Prioritarr reads from and writes a single
 * snapshot row per provider into [Database.upsertProviderHealth].
 * The dashboard banner reads from that table — no historical retention.
 *
 * Lifecycle: registered as a LIGHT scheduler job (cadence ~5 min,
 * weight LIGHT). The scheduler tick invokes [probeAll]; this class
 * doesn't own any timers.
 *
 * Scope (Phase 2a): the six providers Prioritarr currently depends on
 * — Sonarr, Tautulli, qBit, SAB, Plex, Trakt. Bazarr / Whisper /
 * Lingarr arrive with the subtitle orchestrator (Phase 2c).
 *
 * Design notes:
 *   - Each probe is HTTP-only and tiny (one GET, no body parsing).
 *     We don't reuse the heavy clients because their methods are
 *     full-fat data calls; a 1-byte 200 is all we need.
 *   - 401/403 maps to UNAUTH so the banner can show a "click to
 *     re-auth" CTA, distinct from "service down".
 *   - Connection / timeout errors map to UNREACHABLE — the user
 *     usually can't fix that from settings.
 *   - We never throw out of [probeAll]; one bad provider can't take
 *     out the whole probe pass.
 */
class HealthMonitor(
    private val db: Database,
    private val settingsProvider: () -> Settings,
    private val http: HttpClient,
    /**
     * When Trakt's rate-limit breaker is open, this returns the instant it
     * clears. The health probe is one cheap call and sails through a limit
     * that is failing hundreds of real history fetches, so without this
     * signal the dashboard reports "ok" during an outage that is actively
     * degrading priority scoring.
     */
    private val traktRateLimitedUntil: () -> java.time.Instant? = { null },
    /**
     * Non-null while [org.yoshiz.app.prioritarr.backend.clients.QbitLoginGuard]
     * has paused qBit logins. The qBit probe itself is unauthenticated
     * (it can't trip qBit's IP ban), so without this the banner would
     * show qBit healthy while every real call is refused.
     */
    private val qbitLoginPausedReason: () -> String? = { null },
    private val now: () -> Instant = { Instant.now() },
) {

    private val logger = LoggerFactory.getLogger(HealthMonitor::class.java)

    /** What lands in `provider_health.detail` and the API payload. */
    private data class Probe(val status: ProviderStatus, val detail: String?)

    /**
     * Run every probe (in parallel) and persist results. Returns the
     * count of providers in non-OK state for the scheduler summary.
     *
     * Settings are snapshotted once per pass via [settingsProvider]
     * (typically `liveSettings(db, baseline)`) and passed into each
     * probe — that way a credential that changes at runtime, notably
     * a Trakt access_token minted by the refresh flow and persisted to
     * the DB override (not the boot Settings), is picked up on the
     * next pass instead of staying stale until a restart. Passing
     * `Settings` as a `val` parameter (vs. a mutable field) also keeps
     * Kotlin smart-casts working inside each probe.
     */
    suspend fun probeAll(): Int = coroutineScope {
        val settings = settingsProvider()
        val now = Database.nowIsoOffset()
        val results = listOf(
            async { "sonarr" to probeSonarr(settings) },
            async { "tautulli" to probeTautulli(settings) },
            async { "qbit" to probeQbit(settings) },
            async { "sab" to probeSab(settings) },
            async { "plex" to probePlex(settings) },
            async { "trakt" to probeTrakt(settings) },
        ).awaitAll()

        var unhealthy = 0
        var failing = false
        for ((provider, probe) in results) {
            val statusWire = serialName(probe.status)
            // last_ok bump is "only when status==ok" — pass null otherwise
            // so the SQL COALESCE preserves the previous good timestamp.
            val lastOk = if (probe.status == ProviderStatus.OK) now else null
            db.upsertProviderHealth(
                provider = provider,
                status = statusWire,
                lastOk = lastOk,
                lastCheck = now,
                detail = probe.detail,
            )
            if (probe.status != ProviderStatus.OK) unhealthy++
            if (probe.status == ProviderStatus.UNAUTH || probe.status == ProviderStatus.UNREACHABLE) failing = true
        }
        hasFailures = failing
        unhealthy
    }

    /**
     * True when the last pass found a provider down or rejecting auth
     * ("not configured" doesn't count). The scheduler re-probes every
     * minute while this holds, so a boot-time failure — upstreams still
     * starting — clears in about a minute instead of lingering for a
     * full 5-minute cadence.
     */
    @Volatile var hasFailures: Boolean = false
        private set

    // ------------------------------------------------------------------
    // per-provider probes
    // ------------------------------------------------------------------

    private suspend fun probeSonarr(s: Settings): Probe {
        if (s.sonarrUrl.isBlank() || s.sonarrApiKey.isBlank()) {
            return Probe(ProviderStatus.UNKNOWN, "not configured")
        }
        val status = probeWithApiKeyHeader(
            url = "${s.sonarrUrl.trimEnd('/')}/api/v3/system/status",
            keyHeader = "X-Api-Key",
            keyValue = s.sonarrApiKey,
        )
        if (status.status != ProviderStatus.OK) return status
        return probeSonarrRssBacklog(s) ?: status
    }

    /**
     * Sonarr answering its API doesn't mean it's grabbing anything. New
     * episodes are only found by RssSync, and when every command slot is
     * held (long backfill searches, a wedge) RssSync just sits `queued`.
     * On 2026-09-23 one waited from 03:04 onward while two P1 episodes
     * aired, with every probe reporting Sonarr "ok". Flags an RssSync
     * queued longer than [RSS_QUEUED_ALERT_MINUTES]; best-effort, a failed
     * command poll never downgrades an otherwise healthy Sonarr.
     */
    private suspend fun probeSonarrRssBacklog(s: Settings): Probe? = runCatching {
        val resp: HttpResponse = http.get("${s.sonarrUrl.trimEnd('/')}/api/v3/command") {
            header("X-Api-Key", s.sonarrApiKey)
        }
        if (resp.status.value !in 200..299) return@runCatching null
        val commands = parseCommands(Json.parseToJsonElement(resp.bodyAsText()).jsonArray)
        val oldest = commands
            .filter { it.name == "RssSync" && it.status == "queued" && it.queued != null }
            .minByOrNull { it.queued!! } ?: return@runCatching null
        val minutes = Duration.between(oldest.queued, now()).toMinutes()
        if (minutes < RSS_QUEUED_ALERT_MINUTES) null
        else Probe(
            ProviderStatus.UNREACHABLE,
            "RSS sync has been queued for $minutes min — Sonarr's command slots are full, so new episodes aren't being grabbed",
        )
    }.getOrNull()

    private suspend fun probeTautulli(s: Settings): Probe {
        if (s.tautulliUrl.isNullOrBlank() || s.tautulliApiKey.isNullOrBlank()) {
            return Probe(ProviderStatus.UNKNOWN, "not configured")
        }
        // Tautulli auths via apikey query param. `cmd=arnold` returns a
        // famous quote — cheap, no library access, clear 200/401 split.
        return probeRaw(
            url = "${s.tautulliUrl.trimEnd('/')}/api/v2",
            params = mapOf("apikey" to s.tautulliApiKey, "cmd" to "arnold"),
        )
    }

    private suspend fun probeQbit(s: Settings): Probe {
        if (s.qbitUrl.isNullOrBlank()) {
            return Probe(ProviderStatus.UNKNOWN, "not configured")
        }
        qbitLoginPausedReason()?.let { return Probe(ProviderStatus.UNAUTH, it) }
        // Unauthenticated probe — just confirms qBit is reachable. Auth
        // is checked separately by the existing QBitClient on first use.
        return probeRaw(
            url = "${s.qbitUrl.trimEnd('/')}/api/v2/app/version",
        )
    }

    private suspend fun probeSab(s: Settings): Probe {
        if (s.sabUrl.isNullOrBlank() || s.sabApiKey.isNullOrBlank()) {
            return Probe(ProviderStatus.UNKNOWN, "not configured")
        }
        return probeRaw(
            url = "${s.sabUrl.trimEnd('/')}/api",
            params = mapOf("apikey" to s.sabApiKey, "mode" to "version", "output" to "json"),
        )
    }

    private suspend fun probePlex(s: Settings): Probe {
        if (s.plexUrl.isNullOrBlank() || s.plexToken.isNullOrBlank()) {
            return Probe(ProviderStatus.UNKNOWN, "not configured")
        }
        // /identity is unauthenticated, just confirms reachability. Use
        // /myplex/account when token validation matters; for the banner
        // we keep it cheap and let real calls surface auth issues.
        return probeRaw(
            url = "${s.plexUrl.trimEnd('/')}/identity",
        )
    }

    private suspend fun probeTrakt(s: Settings): Probe {
        // Token expiry is the canonical failure mode. /users/settings
        // requires a valid access_token and Trakt API headers.
        val accessToken = s.traktAccessToken?.takeIf { it.isNotBlank() }
            ?: return Probe(ProviderStatus.UNKNOWN, "not configured")
        val clientId = s.traktClientId?.takeIf { it.isNotBlank() }
            ?: return Probe(ProviderStatus.UNKNOWN, "client_id missing")
        // Report the breaker before probing: a 429 that is failing real
        // workload must not look healthy just because one extra call fits.
        traktRateLimitedUntil()?.let { until ->
            if (java.time.Instant.now().isBefore(until)) {
                return Probe(ProviderStatus.UNREACHABLE, "rate limited until $until")
            }
        }
        return runCatching {
            val resp: HttpResponse = http.get("https://api.trakt.tv/users/settings") {
                header("Authorization", "Bearer $accessToken")
                header("trakt-api-version", "2")
                header("trakt-api-key", clientId)
            }
            classify(resp.status)
        }.getOrElse { e -> Probe(ProviderStatus.UNREACHABLE, e.message ?: e::class.simpleName) }
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    /** GET with X-Api-Key (Sonarr-style). 401/403 → UNAUTH. */
    private suspend fun probeWithApiKeyHeader(url: String, keyHeader: String, keyValue: String): Probe =
        runCatching {
            val resp: HttpResponse = http.get(url) { header(keyHeader, keyValue) }
            classify(resp.status)
        }.getOrElse { e -> Probe(ProviderStatus.UNREACHABLE, e.message ?: e::class.simpleName) }

    /** GET with optional query params. */
    private suspend fun probeRaw(url: String, params: Map<String, String> = emptyMap()): Probe =
        runCatching {
            val resp: HttpResponse = http.get(url) {
                for ((k, v) in params) parameter(k, v)
            }
            classify(resp.status)
        }.getOrElse { e -> Probe(ProviderStatus.UNREACHABLE, e.message ?: e::class.simpleName) }

    private fun classify(status: HttpStatusCode): Probe = when {
        status.value in 200..299 -> Probe(ProviderStatus.OK, null)
        status == HttpStatusCode.Unauthorized || status == HttpStatusCode.Forbidden ->
            Probe(ProviderStatus.UNAUTH, "HTTP ${status.value} ${status.description}")
        else -> Probe(ProviderStatus.UNREACHABLE, "HTTP ${status.value} ${status.description}")
    }

    companion object {
        /** RssSync normally waits seconds; half an hour queued means it isn't going to run. */
        const val RSS_QUEUED_ALERT_MINUTES = 30L

        /**
         * Persist a Connections-tab test result as the provider's health
         * row, so the banner and the card read the same state: a passing
         * test clears the banner immediately instead of at the next pass.
         * Callers must only do this when the test ran against the saved
         * settings — a draft URL/key describes a hypothetical, not the
         * live connection.
         */
        fun recordTestResult(db: Database, provider: String, result: ConnectionTestResult) {
            val now = Database.nowIsoOffset()
            val status = when (result.status) {
                ConnectionTestStatus.CONNECTED.wire -> ProviderStatus.OK
                ConnectionTestStatus.AUTH_FAILED.wire, ConnectionTestStatus.LOGIN_PAUSED.wire -> ProviderStatus.UNAUTH
                else -> ProviderStatus.UNREACHABLE
            }
            db.upsertProviderHealth(
                provider = provider,
                status = serialName(status),
                lastOk = if (status == ProviderStatus.OK) now else null,
                lastCheck = now,
                detail = if (status == ProviderStatus.OK) null else result.detail ?: result.status,
            )
        }

        private fun serialName(s: ProviderStatus): String = when (s) {
            ProviderStatus.OK -> "ok"
            ProviderStatus.UNAUTH -> "unauth"
            ProviderStatus.UNREACHABLE -> "unreachable"
            ProviderStatus.UNKNOWN -> "unknown"
        }
    }
}
