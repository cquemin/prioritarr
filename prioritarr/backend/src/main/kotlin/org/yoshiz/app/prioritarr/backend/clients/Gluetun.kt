package org.yoshiz.app.prioritarr.backend.clients

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Read-only client for gluetun's control server. The route must be allowed
 * for the caller in gluetun's `/gluetun/auth/config.toml`
 * (`"GET /v1/portforward"`), otherwise gluetun answers 401.
 */
class GluetunClient(
    baseUrl: String,
    private val http: HttpClient,
) {
    private val root: String = baseUrl.trimEnd('/')

    /** Currently forwarded port; 0 while forwarding is still being negotiated. */
    suspend fun forwardedPort(): Int {
        val res = http.get("$root/v1/portforward")
        if (!res.status.isSuccess()) throw IllegalStateException("gluetun portforward: ${res.status}")
        return Json.parseToJsonElement(res.bodyAsText()).jsonObject["port"]?.jsonPrimitive?.intOrNull
            ?: throw IllegalStateException("gluetun portforward: no port in response")
    }
}
