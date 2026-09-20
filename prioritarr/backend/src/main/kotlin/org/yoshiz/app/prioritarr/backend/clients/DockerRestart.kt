package org.yoshiz.app.prioritarr.backend.clients

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.yoshiz.app.prioritarr.backend.orchestration.ContainerStatus

/**
 * Container control through a scoped docker-socket-proxy (HTTP Docker API).
 * Used by the Sonarr, Plex and qBittorrent watchdogs' container rungs.
 */
class DockerRestartClient(
    baseUrl: String,
    private val http: HttpClient,
) {
    private val root: String = baseUrl.trimEnd('/')

    /** POST /containers/{name}/restart — Docker Engine API restart. */
    suspend fun restartContainer(name: String) {
        http.post("$root/containers/$name/restart")
    }

    /**
     * POST /containers/{name}/start. Docker answers 304 when it is already
     * running, which is fine; anything else non-2xx (e.g. the network
     * namespace it joins is gone) is surfaced so the caller logs it.
     */
    suspend fun startContainer(name: String) {
        val res = http.post("$root/containers/$name/start")
        if (!res.status.isSuccess() && res.status != HttpStatusCode.NotModified) {
            throw IllegalStateException("docker start $name: ${res.status} ${res.bodyAsText().take(200)}")
        }
    }

    /** GET /containers/{name}/json reduced to [ContainerStatus]; null when the container doesn't exist. */
    suspend fun inspectContainer(name: String): ContainerStatus? {
        val res = http.get("$root/containers/$name/json")
        if (res.status == HttpStatusCode.NotFound) return null
        if (!res.status.isSuccess()) throw IllegalStateException("docker inspect $name: ${res.status}")
        val o = Json.parseToJsonElement(res.bodyAsText()).jsonObject
        val state = o["State"] as? JsonObject
        return ContainerStatus(
            id = o["Id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            running = state?.get("Running")?.jsonPrimitive?.booleanOrNull == true,
            status = state?.get("Status")?.jsonPrimitive?.contentOrNull ?: "unknown",
            networkMode = (o["HostConfig"] as? JsonObject)?.get("NetworkMode")?.jsonPrimitive?.contentOrNull,
        )
    }
}
