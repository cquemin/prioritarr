package org.yoshiz.app.prioritarr.backend.clients

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.add

/** Characters used and allowed in the current DeepL billing period. */
data class DeepLUsage(val used: Long, val limit: Long) {
    val remaining: Long get() = (limit - used).coerceAtLeast(0)
}

/**
 * Minimal DeepL API client: text translation and usage.
 *
 * Free-plan keys end in `:fx` and must use api-free.deepl.com; paid keys
 * use api.deepl.com. The free plan allows 500,000 characters a month,
 * which is why callers check [usage] before translating a file.
 */
class DeepLClient(private val apiKey: String, private val http: HttpClient) {
    private val root = if (apiKey.trim().endsWith(":fx")) "https://api-free.deepl.com" else "https://api.deepl.com"

    suspend fun usage(): DeepLUsage? {
        val resp = http.get("$root/v2/usage") { header("Authorization", "DeepL-Auth-Key $apiKey") }
        if (!resp.status.isSuccess()) return null
        val o = resp.body<JsonObject>()
        return DeepLUsage(
            used = o["character_count"]?.jsonPrimitive?.longOrNull ?: return null,
            limit = o["character_limit"]?.jsonPrimitive?.longOrNull ?: return null,
        )
    }

    /** Translate [texts] Japanese -> English, in order; null on any API error (quota included). */
    suspend fun translate(texts: List<String>, source: String = "JA", target: String = "EN-US"): List<String>? {
        val resp = http.post("$root/v2/translate") {
            header("Authorization", "DeepL-Auth-Key $apiKey")
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject {
                putJsonArray("text") { texts.forEach { add(it) } }
                put("source_lang", source)
                put("target_lang", target)
                // One cue is one sentence group; keep its line breaks.
                put("preserve_formatting", true)
            })
        }
        if (!resp.status.isSuccess()) return null
        val arr = resp.body<JsonObject>()["translations"] as? JsonArray ?: return null
        return arr.map { (it as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull ?: return null }
    }
}
