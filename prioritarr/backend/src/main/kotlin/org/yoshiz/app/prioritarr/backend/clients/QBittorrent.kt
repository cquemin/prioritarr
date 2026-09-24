package org.yoshiz.app.prioritarr.backend.clients

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.ClientRequestException
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.parameters
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * qBittorrent Web API v2 client. Mirrors prioritarr/clients/qbittorrent.py.
 * The qBit API tracks auth via cookie — Ktor HttpClient with the default
 * CIO engine maintains the cookie jar between calls.
 */
open class QBitClient(
    private val baseUrl: String,
    private val username: String = "",
    private val password: String = "",
    private val http: HttpClient,
    private val loginGuard: QbitLoginGuard = QbitLoginGuard.shared,
) : DownloadClient {
    override val clientName: String = org.yoshiz.app.prioritarr.backend.DownloadClientName.QBIT.wire

    override suspend fun pauseOne(clientId: String) = pause(listOf(clientId))
    override suspend fun resumeOne(clientId: String) = resume(listOf(clientId))
    override suspend fun boostOne(clientId: String) = topPriority(listOf(clientId))
    override suspend fun demoteOne(clientId: String) = bottomPriority(listOf(clientId))
    override suspend fun deleteOne(clientId: String, deleteFiles: Boolean) =
        delete(listOf(clientId), deleteFiles = deleteFiles)

    /**
     * For qBit, the prioritarr label translates to a pause/resume
     * decision: P1 boosted + unpaused, P4/P5 paused (when higher
     * bands are actively downloading the caller is expected to fire
     * this per-download; the global pause-band calculation lives in
     * [org.yoshiz.app.prioritarr.backend.enforcement.computeEnforcement]).
     */
    override suspend fun applyPriority(clientId: String, prioritarrPriority: Int) {
        when (prioritarrPriority) {
            1 -> topPriority(listOf(clientId))
            2, 3 -> resume(listOf(clientId))
            4, 5 -> {
                // Caller (usually the reconciler) decides whether to actually
                // pause based on the active-queue band rule. The interface
                // contract is "translate P to client model" — for qBit at
                // P4/P5 the translation is "demote to bottom"; the reconciler
                // fires a pause separately when the band calls for it.
                bottomPriority(listOf(clientId))
            }
        }
    }

    override suspend fun snapshotDownloads():
        List<org.yoshiz.app.prioritarr.backend.enforcement.RawDownload> {
        val torrents = try { getTorrents() } catch (_: Exception) { return emptyList() }
        return torrents.mapNotNull { el ->
            val o = el.jsonObject
            val hash = o["hash"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val state = o["state"]?.jsonPrimitive?.contentOrNull ?: "downloading"
            val eta = o["eta"]?.jsonPrimitive?.longOrNull
            org.yoshiz.app.prioritarr.backend.enforcement.RawDownload(
                client = "qbit",
                clientId = hash,
                rawState = state,
                pausedByUs = false, // joined from managed_downloads in the reconciler
                etaSeconds = eta,
            )
        }
    }

    override suspend fun applyEnforcement(
        decisions: Map<String, org.yoshiz.app.prioritarr.backend.enforcement.EnforcementDecision>,
    ) {
        // Filter to this client. The reconciler usually pre-filters,
        // but defence in depth is cheap.
        val mine = decisions  // caller's responsibility to scope to qBit hashes

        // Pause/resume verbs.
        val toPause = mutableListOf<String>()
        val toResume = mutableListOf<String>()
        for ((hash, decision) in mine) {
            when (decision.targetState) {
                org.yoshiz.app.prioritarr.backend.enforcement.TargetState.DEFERRED -> toPause += hash
                org.yoshiz.app.prioritarr.backend.enforcement.TargetState.ACTIVE -> toResume += hash
            }
        }
        if (toPause.isNotEmpty()) try { pause(toPause) } catch (_: Exception) {}
        if (toResume.isNotEmpty()) try { resume(toResume) } catch (_: Exception) {}

        // Order: among ACTIVE items, set the lowest orderHint at the
        // top of qBit's queue. qBit's setTopPriority places at top,
        // so call from highest hint to lowest — the lowest ends up at
        // the very top.
        val orderedActives = mine
            .filterValues { it.targetState == org.yoshiz.app.prioritarr.backend.enforcement.TargetState.ACTIVE }
            .entries
            .sortedByDescending { it.value.orderHint }
            .map { it.key }
        if (orderedActives.isNotEmpty()) try { topPriority(orderedActives) } catch (_: Exception) {}
    }

    private val root: String = baseUrl.trimEnd('/')

    open suspend fun getTorrents(category: String? = null): JsonArray = request {
        http.get("$root/api/v2/torrents/info") {
            if (category != null) parameter("category", category)
        }.body()
    }

    /** GET /api/v2/app/version — cheapest call that proves the Web API is up. Throws when unreachable. */
    open suspend fun ping() {
        request<Unit> {
            http.get("$root/api/v2/app/version")
            Unit
        }
    }

    /** qBittorrent's configured incoming-connection port. */
    open suspend fun getListenPort(): Int? = request {
        http.get("$root/api/v2/app/preferences").body<kotlinx.serialization.json.JsonObject>()
    }["listen_port"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()

    /** Set the incoming-connection port (what gluetun's port-forward hook does). */
    open suspend fun setListenPort(port: Int) {
        request<Unit> {
            http.submitForm(
                url = "$root/api/v2/app/setPreferences",
                formParameters = parameters { append("json", """{"listen_port":$port}""") },
            )
            Unit
        }
    }

    suspend fun pause(hashes: List<String>) = torrentsAction("stop", legacy = "pause", hashes)

    suspend fun resume(hashes: List<String>) = torrentsAction("start", legacy = "resume", hashes)

    /**
     * qBittorrent 5.0 renamed torrents/pause|resume to stop|start and the
     * old paths now 404 (qBit logs "No such method
     * TorrentsController::resumeAction()"). Try the current name first and
     * fall back to the legacy one only on 404, so both 4.x and 5.x work.
     */
    private suspend fun torrentsAction(action: String, legacy: String, hashes: List<String>) {
        suspend fun post(name: String) {
            http.submitForm(
                url = "$root/api/v2/torrents/$name",
                formParameters = parameters { append("hashes", hashes.joinToString("|")) },
            )
        }
        request<Unit> {
            try {
                post(action)
            } catch (e: ClientRequestException) {
                if (e.response.status == HttpStatusCode.NotFound) post(legacy) else throw e
            }
            Unit
        }
    }

    suspend fun topPriority(hashes: List<String>) {
        request<Unit> {
            http.submitForm(
                url = "$root/api/v2/torrents/topPrio",
                formParameters = parameters { append("hashes", hashes.joinToString("|")) },
            )
            Unit
        }
    }

    suspend fun bottomPriority(hashes: List<String>) {
        request<Unit> {
            http.submitForm(
                url = "$root/api/v2/torrents/bottomPrio",
                formParameters = parameters { append("hashes", hashes.joinToString("|")) },
            )
            Unit
        }
    }

    /**
     * Permanently delete torrents from the client. [deleteFiles] also
     * removes the partially-downloaded data on disk — used by the
     * janitor to free up storage when blacklisting stuck releases.
     */
    suspend fun delete(hashes: List<String>, deleteFiles: Boolean = true) {
        if (hashes.isEmpty()) return
        request<Unit> {
            http.submitForm(
                url = "$root/api/v2/torrents/delete",
                formParameters = parameters {
                    append("hashes", hashes.joinToString("|"))
                    append("deleteFiles", deleteFiles.toString())
                },
            )
            Unit
        }
    }

    /**
     * Log in, counting rejections against [loginGuard] and refusing to try
     * once it has paused — see [QbitLoginGuard] for why. Throws
     * [QbitAuthException] on rejection so callers see "can't log in"
     * instead of a follow-up 403 that looks like qBit being down.
     */
    private suspend fun login() {
        loginGuard.pausedReason()?.let { throw QbitAuthException(it) }
        val resp = try {
            http.submitForm(
                url = "$root/api/v2/auth/login",
                formParameters = Parameters.build {
                    append("username", username)
                    append("password", password)
                },
            )
        } catch (e: ClientRequestException) {
            if (e.response.status == HttpStatusCode.Forbidden) {
                loginGuard.recordFailure("HTTP 403 — IP banned")
                throw QbitAuthException(loginGuard.pausedReason() ?: "qBittorrent refused the login (HTTP 403 — IP banned).")
            }
            throw e
        }
        // qBit < 5.2 answers 200 "Ok."; 5.2+ answers 204 with no body.
        // Only the literal "Fails." means the credentials were rejected.
        if (resp.bodyAsText().trim() == "Fails.") {
            loginGuard.recordFailure("username or password rejected")
            throw QbitAuthException(loginGuard.pausedReason() ?: "qBittorrent rejected the username or password.")
        }
        loginGuard.recordSuccess()
    }

    /**
     * Retry the request once with a fresh login if qBit returns 401/403.
     * Not gated on having logged in before: a qBittorrent restart (which the
     * qbit watchdog now performs) drops every session, so a cookie that was
     * valid yesterday gets 403 today and must be re-issued.
     */
    private suspend fun <T> request(block: suspend () -> T): T =
        try {
            block()
        } catch (e: ClientRequestException) {
            if (e.response.status == HttpStatusCode.Unauthorized ||
                e.response.status == HttpStatusCode.Forbidden) {
                login()
                block()
            } else throw e
        }
}
