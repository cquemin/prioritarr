package org.yoshiz.app.prioritarr.backend.clients

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** Thin wrapper around the Sonarr v3 REST API. Mirrors prioritarr/clients/sonarr.py. */
open class SonarrClient(
    private val baseUrl: String,
    private val apiKey: String,
    private val http: HttpClient,
) {
    private val root: String = baseUrl.trimEnd('/')

    suspend fun getAllSeries(): JsonArray =
        get("/api/v3/series").jsonArray

    suspend fun getSeries(seriesId: Long): JsonObject =
        get("/api/v3/series/$seriesId") as JsonObject

    /**
     * [includeEpisodeFile] defaults to false: it adds a per-episode file
     * join on Sonarr's side, which is the wrong tradeoff for the
     * library-wide callers (episode-cache refresh, priority snapshots)
     * that hit this on an hourly/frequent cadence. Only the sub-ladder
     * candidate builder needs `episodeFile.path` (to link a Sonarr
     * episode row back to the file on disk for Bazarr/Whisper), so only
     * it passes `true`.
     */
    suspend fun getEpisodes(seriesId: Long, includeEpisodeFile: Boolean = false): JsonArray =
        get(
            "/api/v3/episode",
            mapOf("seriesId" to seriesId.toString()) +
                if (includeEpisodeFile) mapOf("includeEpisodeFile" to "true") else emptyMap(),
        ).jsonArray

    /**
     * Fetch a single episode by id, optionally with the joined
     * `episodeFile` object the same way [getEpisodes]'s
     * `includeEpisodeFile` does for the list endpoint. Used by the
     * on-demand sub-ladder trigger to resolve an arbitrary requested
     * episode directly, rather than filtering [getEpisodes]'s bounded
     * per-sweep window (which usually won't contain it).
     *
     * Returns null on a 404 — Sonarr doesn't know this episode id.
     * Any other failure (network, 5xx) propagates so the caller can
     * tell "not found" apart from "Sonarr is unreachable".
     */
    open suspend fun getEpisodeById(episodeId: Long, includeEpisodeFile: Boolean = false): JsonObject? =
        try {
            get(
                "/api/v3/episode/$episodeId",
                if (includeEpisodeFile) mapOf("includeEpisodeFile" to "true") else emptyMap(),
            ) as JsonObject
        } catch (e: io.ktor.client.plugins.ClientRequestException) {
            if (e.response.status == io.ktor.http.HttpStatusCode.NotFound) null else throw e
        }

    open suspend fun getWantedMissing(pageSize: Int = 1000): JsonArray =
        ((get("/api/v3/wanted/missing", mapOf("pageSize" to pageSize.toString())) as JsonObject)
            ["records"] as JsonArray)

    suspend fun getWantedCutoff(pageSize: Int = 1000): JsonArray =
        ((get("/api/v3/wanted/cutoff", mapOf("pageSize" to pageSize.toString())) as JsonObject)
            ["records"] as JsonArray)

    open suspend fun getQueue(pageSize: Int = 1000): JsonArray =
        ((get("/api/v3/queue", mapOf("pageSize" to pageSize.toString())) as JsonObject)
            ["records"] as JsonArray)

    /** All Sonarr commands (queued/started/completed). Used by the wedge watchdog. */
    open suspend fun getCommands(): JsonArray =
        get("/api/v3/command").jsonArray

    /** Restart the Sonarr application process. Fire-and-forget: Sonarr drops the
     *  connection as it restarts, so we intentionally don't parse the response. */
    open suspend fun restartApp() {
        http.post("$root/api/v3/system/restart") {
            header("X-Api-Key", apiKey)
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { })
        }
    }

    /**
     * Cancel a queued Sonarr command. Throws on a non-2xx answer — Sonarr
     * refuses (409) to cancel a command that has already started, and this
     * client doesn't set expectSuccess, so without the check a failed cancel
     * looked exactly like a successful one.
     */
    open suspend fun cancelCommand(id: Long) {
        val resp = http.delete("$root/api/v3/command/$id") {
            header("X-Api-Key", apiKey)
        }
        check(resp.status.value in 200..299) { "Sonarr refused to cancel command $id: HTTP ${resp.status.value}" }
    }

    open suspend fun triggerSeriesSearch(seriesId: Long): JsonObject =
        post("/api/v3/command", buildJsonObject {
            put("name", "SeriesSearch")
            put("seriesId", seriesId)
        }) as JsonObject

    suspend fun triggerSeasonSearch(seriesId: Long, seasonNumber: Int): JsonObject =
        post("/api/v3/command", buildJsonObject {
            put("name", "SeasonSearch")
            put("seriesId", seriesId)
            put("seasonNumber", seasonNumber)
        }) as JsonObject

    suspend fun triggerCutoffSearch(seriesId: Long): JsonObject =
        post("/api/v3/command", buildJsonObject {
            put("name", "CutoffUnmetEpisodeSearch")
            put("seriesId", seriesId)
        }) as JsonObject

    /**
     * Re-search a specific list of episodes. Used by the queue janitor
     * after deleting a stuck release: blacklist the bad release, then
     * tell Sonarr to find a new one for the same episode(s).
     */
    open suspend fun triggerEpisodeSearch(episodeIds: List<Long>): JsonObject =
        post("/api/v3/command", buildJsonObject {
            put("name", "EpisodeSearch")
            putJsonArray("episodeIds") { episodeIds.forEach { add(it) } }
        }) as JsonObject

    /**
     * Find the queue entry whose downloadId matches a known qBit hash
     * or SAB nzo_id, so the janitor can pull the linked
     * episodeIds + the release-info needed to blocklist properly.
     * Returns null if Sonarr has no queue entry for that download —
     * it may have been imported, removed, or never reached Sonarr.
     */
    suspend fun findQueueEntryForDownloadId(downloadId: String): JsonObject? {
        val q = getQueue()
        return q.firstOrNull {
            (it as? JsonObject)?.get("downloadId")
                ?.let { v -> (v as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull }
                ?.equals(downloadId, ignoreCase = true) == true
        } as? JsonObject
    }

    /**
     * Remove a queue entry from Sonarr's view AND blocklist the
     * release in one call. Sonarr will refuse to grab the same
     * release again until manually un-blocklisted.
     */
    suspend fun removeQueueEntry(
        queueId: Long,
        removeFromClient: Boolean = false,
        blocklist: Boolean = true,
        skipRedownload: Boolean = true,
    ): JsonElement =
        delete("/api/v3/queue/$queueId", mapOf(
            "removeFromClient" to removeFromClient.toString(),
            "blocklist" to blocklist.toString(),
            "skipRedownload" to skipRedownload.toString(),
        ))

    /**
     * Probe a single file/folder for import. Sonarr returns a list of
     * candidate matches with `rejections` populated when something
     * blocks import (sample, not-an-upgrade, unknown series, etc.).
     * Empty list = Sonarr can't parse the file at all.
     *
     * Per-file probe avoids the whole-folder mediainfo scan which
     * hangs on directories with hundreds of files.
     */
    /**
     * Delete a specific episode file by id. Used by the watched-
     * archive sweep to reclaim disk space for episodes that have
     * been watched and fall outside the keep window. Sonarr moves
     * the file to the recycle bin (if configured) or hard-deletes.
     */
    suspend fun deleteEpisodeFile(episodeFileId: Long) {
        http.delete("$root/api/v3/episodefile/$episodeFileId") {
            header("X-Api-Key", apiKey)
        }.body<JsonElement?>()
    }

    /** All episode files of a series (`path`, `id`, …). */
    suspend fun getEpisodeFiles(seriesId: Long): JsonArray =
        get("/api/v3/episodefile", mapOf("seriesId" to seriesId.toString())).jsonArray

    /** Episodes linked to one episode file (one, or several for a multi-episode file). */
    suspend fun getEpisodesForFile(episodeFileId: Long): JsonArray =
        get("/api/v3/episode", mapOf("episodeFileId" to episodeFileId.toString())).jsonArray

    /**
     * List all Sonarr tags. Returns `[{id, label}, ...]`.
     */
    suspend fun listTags(): JsonArray = get("/api/v3/tag").jsonArray

    /**
     * Create a Sonarr tag with the given label. Returns the created
     * object (including its assigned id). Sonarr returns 400 if the
     * label is empty or already exists; callers should use
     * [getOrCreateTag] to avoid the duplicate path.
     */
    suspend fun createTag(label: String): JsonObject =
        post("/api/v3/tag", buildJsonObject { put("label", label) }) as JsonObject

    /**
     * Look up a tag by label (case-insensitive match). Returns the
     * tag's id if it exists, or creates one and returns the new id.
     * Safe to call on every reconciler tick — Sonarr's tag list is
     * tiny and the result is memoised by the caller if desired.
     */
    suspend fun getOrCreateTag(label: String): Int {
        val existing = listTags()
            .map { it.jsonObject }
            .firstOrNull { (it["label"]?.jsonPrimitive?.contentOrNull ?: "").equals(label, ignoreCase = true) }
        if (existing != null) {
            return existing["id"]!!.jsonPrimitive.content.toInt()
        }
        val created = createTag(label)
        return created["id"]!!.jsonPrimitive.content.toInt()
    }

    /**
     * Apply (or remove) a tag across multiple series atomically via
     * Sonarr's series editor endpoint. `mode` is "add" or "remove" —
     * either is idempotent: re-adding an already-present tag is a
     * no-op, removing an absent one is a no-op. Passing "replace"
     * would clobber other tags; we never want that.
     */
    suspend fun bulkApplySeriesTag(seriesIds: List<Long>, tagId: Int, mode: String) {
        require(mode == "add" || mode == "remove") { "mode must be 'add' or 'remove'" }
        if (seriesIds.isEmpty()) return
        val body = buildJsonObject {
            putJsonArray("seriesIds") { seriesIds.forEach { add(it) } }
            putJsonArray("tags") { add(tagId) }
            put("applyTags", mode)
        }
        http.put("$root/api/v3/series/editor") {
            header("X-Api-Key", apiKey)
            contentType(ContentType.Application.Json)
            setBody(body)
        }.body<JsonElement?>()
    }

    /**
     * Bulk monitor-flag flip across multiple episodes. Sonarr accepts
     * up to ~500 ids per request; the reconciler only deals with one
     * series at a time so it stays well under that.
     */
    suspend fun setEpisodesMonitored(episodeIds: List<Long>, monitored: Boolean) {
        if (episodeIds.isEmpty()) return
        http.put("$root/api/v3/episode/monitor") {
            header("X-Api-Key", apiKey)
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject {
                put("episodeIds", buildJsonArray { episodeIds.forEach { add(it) } })
                put("monitored", monitored)
            })
        }.body<JsonElement?>()
    }

    /**
     * Set an episode's monitored flag. Used after archiving a
     * watched episode — future backfill/cutoff sweeps shouldn't
     * immediately re-grab what we just cleaned up.
     */
    suspend fun setEpisodeMonitored(episodeId: Long, monitored: Boolean) {
        // Sonarr's episode endpoint takes the full episode payload as
        // the body; fetch-modify-put to stay faithful to the contract.
        val episode = http.get("$root/api/v3/episode/$episodeId") {
            header("X-Api-Key", apiKey)
        }.body<JsonObject>()
        val patched = buildJsonObject {
            for ((k, v) in episode) {
                if (k == "monitored") put(k, monitored) else put(k, v)
            }
        }
        http.post("$root/api/v3/episode/$episodeId/monitor") {
            header("X-Api-Key", apiKey)
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject {
                put("episodeIds", buildJsonArray { add(episodeId) })
                put("monitored", monitored)
            })
        }.body<JsonElement?>()
    }

    /**
     * Fetch a page of Sonarr's application log. Used by the
     * download-detail endpoint to surface grab/import activity for a
     * specific torrent hash or nzo_id — each log entry's `message`
     * field often embeds the downloadId, so the caller greps there.
     */
    suspend fun getLogs(page: Int = 1, pageSize: Int = 200): JsonArray =
        ((get("/api/v3/log", mapOf(
            "page" to page.toString(),
            "pageSize" to pageSize.toString(),
            "sortKey" to "time",
            "sortDirection" to "descending",
        )) as JsonObject)["records"] as JsonArray)

    /**
     * Interactive search for one episode: what Sonarr's "search" button in
     * the episode modal shows, rejections included. Queries every indexer
     * synchronously (about 40 s on this stack), so give the client a long
     * timeout.
     */
    suspend fun searchReleases(episodeId: Long): JsonArray =
        get("/api/v3/release", mapOf("episodeId" to episodeId.toString())).jsonArray

    /**
     * Grab one release from [searchReleases]. Like the UI's download
     * button, this also sends releases Sonarr rejected, which is the point:
     * a subtitle upgrade is "not an upgrade" to Sonarr.
     */
    suspend fun grabRelease(guid: String, indexerId: Long): JsonElement =
        post("/api/v3/release", buildJsonObject {
            put("guid", guid)
            put("indexerId", indexerId)
        })

    suspend fun manualImportProbe(folderOrFile: String): JsonArray =
        get("/api/v3/manualimport", mapOf(
            "folder" to folderOrFile,
            "filterExistingFiles" to "false",
        )).jsonArray

    /**
     * Trigger a ManualImport command for one orphan that
     * [manualImportProbe] returned with no rejections. Sonarr handles
     * the move/hardlink + library scan itself; we only need to forward
     * the candidate match payload.
     */
    suspend fun triggerManualImport(probedItem: JsonObject): JsonObject =
        post("/api/v3/command", buildJsonObject {
            put("name", "ManualImport")
            put("importMode", "auto")
            putJsonArray("files") {
                add(manualImportFile(probedItem, downloadId = null))
            }
        }) as JsonObject

    /**
     * Probe the files of a tracked download. Unlike the folder probe this
     * uses the grab history, so a release Sonarr couldn't parse by title
     * ("matched to series by ID") still resolves to its series + episodes.
     * Don't add `seriesId`: with it Sonarr lists that series' library files
     * instead of the download's.
     */
    suspend fun manualImportProbeForDownload(downloadId: String): JsonArray =
        get("/api/v3/manualimport", mapOf(
            "downloadId" to downloadId,
            "filterExistingFiles" to "false",
        )).jsonArray

    /**
     * ManualImport every probed file of one tracked download, tagged with its
     * downloadId so Sonarr links the import to the grab and clears the queue
     * item — what Sonarr's queue "Manual Import" button does.
     */
    suspend fun triggerManualImportForDownload(downloadId: String, probedItems: List<JsonObject>): JsonObject =
        post("/api/v3/command", buildJsonObject {
            put("name", "ManualImport")
            put("importMode", "auto")
            putJsonArray("files") {
                for (item in probedItems) add(manualImportFile(item, downloadId))
            }
        }) as JsonObject

    private fun manualImportFile(probedItem: JsonObject, downloadId: String?): JsonObject = buildJsonObject {
        put("path", probedItem["path"]?.jsonPrimitive?.contentOrNull.orEmpty())
        put("folderName", probedItem["folderName"]?.jsonPrimitive?.contentOrNull.orEmpty())
        val seriesId = (probedItem["series"] as? JsonObject)?.get("id")?.jsonPrimitive?.longOrNull
        if (seriesId != null) put("seriesId", seriesId)
        putJsonArray("episodeIds") {
            for (e in (probedItem["episodes"] as? JsonArray).orEmpty()) {
                val id = (e as? JsonObject)?.get("id")?.jsonPrimitive?.longOrNull
                if (id != null) add(id)
            }
        }
        probedItem["quality"]?.let { put("quality", it) }
        probedItem["languages"]?.let { put("languages", it) }
        probedItem["releaseGroup"]?.jsonPrimitive?.contentOrNull?.let { put("releaseGroup", it) }
        probedItem["indexerFlags"]?.let { put("indexerFlags", it) }
        if (downloadId != null) put("downloadId", downloadId)
    }

    private suspend fun get(path: String, params: Map<String, String> = emptyMap()): JsonElement =
        http.get("$root$path") {
            header("X-Api-Key", apiKey)
            for ((k, v) in params) parameter(k, v)
        }.body()

    private suspend fun post(path: String, body: JsonElement): JsonElement =
        http.post("$root$path") {
            header("X-Api-Key", apiKey)
            contentType(ContentType.Application.Json)
            setBody(body)
        }.body()

    private suspend fun delete(path: String, params: Map<String, String> = emptyMap()): JsonElement =
        http.delete("$root$path") {
            header("X-Api-Key", apiKey)
            for ((k, v) in params) parameter(k, v)
        }.body()
}

private fun JsonArray?.orEmpty(): JsonArray = this ?: JsonArray(emptyList())
