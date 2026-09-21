package org.yoshiz.app.prioritarr.backend.priority

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.slf4j.LoggerFactory
import org.yoshiz.app.prioritarr.backend.clients.SonarrClient
import org.yoshiz.app.prioritarr.backend.config.PriorityThresholds
import org.yoshiz.app.prioritarr.backend.database.Database
import org.yoshiz.app.prioritarr.backend.enforcement.NewArrivalSource
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime

/**
 * Compute & cache per-series priorities. Tolerant of upstream
 * failures: degrades to a P3 default with
 * reason=dependency_unreachable rather than throwing — webhook
 * handlers must always return a priority per Spec §3.
 *
 * Watch history is pluggable via [watchProviders] — Tautulli and/or
 * Trakt and/or anything else in the future. If the list is empty the
 * service just treats the series as "never watched" (all priorities
 * collapse to P5 with watched=0); that's intentional so prioritarr
 * runs without Tautulli + Trakt configured.
 */
class PriorityService(
    private val sonarr: SonarrClient,
    private val watchProviders: List<WatchHistoryProvider>,
    private val db: Database,
    private val thresholdsSource: ThresholdsSource,
    private val cacheTtlMinutes: Long,
    private val newArrivalSource: NewArrivalSource,
) {
    private val logger = LoggerFactory.getLogger(PriorityService::class.java)

    /**
     * TTL-memoised copy of Sonarr's tag map (id -> label), used only by
     * the new-arrival boost's tag matching. The map is small and
     * changes rarely -- see Spec "Data flow" -- so it is fetched at
     * most once per [cacheTtlMinutes] window rather than once per
     * series. A failed fetch is memoised too, for the shorter
     * [DEGRADED_PRIORITY_CACHE_TTL_MINUTES] window, so a sustained
     * Sonarr tag-endpoint outage logs one WARN per window instead of
     * one per series evaluated in that window.
     *
     * [Volatile] rather than a mutex: this is a best-effort memoisation
     * of a cheap, idempotent read, so a benign race between two
     * concurrent snapshot builds (both miss the cache and both refetch)
     * is acceptable -- same tradeoff [org.yoshiz.app.prioritarr.backend.clients.TraktClient]
     * makes for its own hot-swappable state.
     */
    private data class TagCacheEntry(val tags: Map<Long, String>, val degraded: Boolean, val expiresAt: Instant)

    @Volatile
    private var tagCache: TagCacheEntry? = null

    /**
     * Resolve the Sonarr tag map, but only when the new-arrival boost
     * is enabled -- a disabled feature must not pay for a Sonarr round
     * trip it never uses, and must not report [SeriesSnapshot.tagsDegraded]
     * (a disabled feature is never "degraded", it's just off).
     */
    private suspend fun resolveTagMap(seriesId: Long): Pair<Map<Long, String>, Boolean> {
        if (!newArrivalSource.current().enabled) return emptyMap<Long, String>() to false

        val now = Instant.now()
        tagCache?.let { cached -> if (now < cached.expiresAt) return cached.tags to cached.degraded }

        return try {
            val fresh = sonarr.listTags().associate { el ->
                val o = el.jsonObject
                // Sonarr tag ids are always non-negative, so -1L can never
                // collide with a real id or with a series' seriesTagIds --
                // it's a safe sentinel key for a malformed entry rather
                // than one worth dropping from the map entirely.
                (o["id"]?.jsonPrimitive?.longOrNull ?: -1L) to
                    (o["label"]?.jsonPrimitive?.contentOrNull.orEmpty())
            }
            tagCache = TagCacheEntry(fresh, degraded = false, expiresAt = now.plus(Duration.ofMinutes(cacheTtlMinutes)))
            fresh to false
        } catch (e: Exception) {
            // Fail CLOSED: because the new-arrival boost is default-on, an
            // unreadable tag map could otherwise promote a whole bulk
            // import, so the snapshot is marked degraded and the cascade
            // skips the boost. Memoised (briefly) so a sustained outage
            // doesn't re-log and re-fail this same call for every series.
            logger.warn("tag fetch failed for series {}: {}", seriesId, e.message)
            tagCache = TagCacheEntry(
                emptyMap(),
                degraded = true,
                expiresAt = now.plus(Duration.ofMinutes(DEGRADED_PRIORITY_CACHE_TTL_MINUTES)),
            )
            emptyMap<Long, String>() to true
        }
    }

    suspend fun priorityForSeries(seriesId: Long): PriorityResult {
        db.getPriorityCache(seriesId)?.let { row ->
            try {
                val expires = OffsetDateTime.parse(row.expires_at).toInstant()
                if (Instant.now() < expires) {
                    return PriorityResult(
                        priority = row.priority.toInt(),
                        label = "P${row.priority} (cached)",
                        reason = row.reason.orEmpty(),
                    )
                }
            } catch (_: Exception) { /* fall through */ }
        }

        val snapshot = try {
            buildSnapshot(seriesId)
        } catch (e: Exception) {
            logger.warn("priorityForSeries: snapshot build failed for $seriesId: ${e.message}")
            null
        }
        if (snapshot == null) {
            return PriorityResult(priority = 3, label = "P3 A few unwatched", reason = "dependency_unreachable")
        }

        val result = computePriority(
            snapshot,
            thresholdsSource.current(),
            Instant.now(),
            newArrivalSource.current(),
        )
        val now = Database.nowIsoOffset()
        val ttl = priorityCacheTtlMinutes(cacheTtlMinutes, snapshot.historyDegraded)
        val expires = OffsetDateTime.now().plusMinutes(ttl).format(Database.ISO_OFFSET)
        db.upsertPriorityCache(
            seriesId = seriesId,
            priority = result.priority.toLong(),
            watchPct = null,
            daysSinceWatch = null,
            unwatchedPending = null,
            computedAt = now,
            expiresAt = expires,
            reason = result.reason,
        )
        return result
    }

    /**
     * Compute a priority with [overrides] applied without touching
     * the cache. Returns the snapshot alongside so the sandbox UI can
     * show the raw decision inputs (watchPct, unwatched, days since…).
     *
     * Snapshot building uses the same upstream calls as the real
     * compute — it hits Sonarr + watch providers — so previews have
     * the same data freshness as the real pipeline.
     */
    /**
     * Per-provider snapshot of "how many episodes does each source
     * think are watched for this series, and when was the latest."
     * Powers the drawer's watch-status table and the sync button's
     * "all sources in sync" vs "N out of sync" condition.
     *
     * Each provider's fetch can independently fail; a failed fetch is
     * surfaced with ok=false + errorMessage so the UI can distinguish
     * "unreachable" from "0 watched".
     */
    suspend fun perProviderWatchStatus(seriesId: Long): List<ProviderWatchStatus> {
        val series = try { sonarr.getSeries(seriesId) } catch (_: Exception) { return emptyList() }
        val title = series["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val tvdb = series["tvdbId"]?.jsonPrimitive?.longOrNull
        val ref = SeriesRef(seriesId = seriesId, title = title, tvdbId = tvdb?.takeIf { it > 0 })

        return coroutineScope {
            watchProviders.map { p ->
                async {
                    val result = p.historyFor(ref)
                    val events = result.getOrNull()
                    if (events == null) {
                        ProviderWatchStatus(
                            source = p.name,
                            ok = false,
                            watchedEpisodeCount = 0,
                            lastWatchedAt = null,
                            errorMessage = result.exceptionOrNull()?.message,
                        )
                    } else {
                        // Dedupe by (season, episode) — a provider may
                        // log the same episode twice (rewatch).
                        val watched = events.map { it.season to it.episode }.toSet().size
                        val latest = events.maxByOrNull { it.watchedAt }?.watchedAt?.toString()
                        ProviderWatchStatus(
                            source = p.name,
                            ok = true,
                            watchedEpisodeCount = watched,
                            lastWatchedAt = latest,
                            errorMessage = null,
                        )
                    }
                }
            }.awaitAll()
        }
    }

    /**
     * Priority for SUBTITLE decisions, which is not the same question
     * as priority for downloads.
     *
     * [priorityForSeries] short-circuits to P5 whenever a series has
     * nothing left to grab. That is correct for scheduling downloads
     * and actively wrong here: an episode only reaches the subtitle
     * ladder once it is ON DISK, which is precisely when its series
     * tends to have `missing == 0`. Re:Zero on 2026-08-21 -- 29 of 29
     * aired watched, actively followed, a new episode two days old --
     * computed as P5 for exactly that reason, so gating the Whisper
     * rung on P1 could never fire for the episodes that needed it.
     *
     * Same computation, same thresholds, with only that one gate
     * disabled, so "engaged" still means what it means everywhere
     * else: a dormant series stays P4/P5 and is not dragged in.
     *
     * Deliberately uncached: it answers a different question from the
     * cached value, and the callers are event-driven (a handful of
     * imports a day), not a sweep.
     *
     * Returns 5 when the snapshot can't be built, so an unreachable
     * Sonarr or watch provider fails CLOSED — no expensive Whisper run
     * on a series we could not evaluate.
     */
    suspend fun subtitlePriorityForSeries(seriesId: Long): Int {
        val overrides = thresholdsSource.current().copy(p5WhenNothingToDownload = false)
        return preview(seriesId, overrides)?.result?.priority ?: 5
    }

    suspend fun preview(seriesId: Long, overrides: PriorityThresholds): PriorityPreview? {
        val snap = try { buildSnapshot(seriesId) } catch (_: Exception) { null } ?: return null
        val result = computePriority(snap, overrides, Instant.now(), newArrivalSource.current())
        return PriorityPreview(snapshot = snap, result = result, thresholds = overrides)
    }

    internal suspend fun buildSnapshot(seriesId: Long): SeriesSnapshot? {
        val series = sonarr.getSeries(seriesId)
        val episodes = sonarr.getEpisodes(seriesId)

        val title = series["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val tvdbId = series["tvdbId"]?.jsonPrimitive?.longOrNull ?: 0L
        val now = Instant.now()

        // Tag labels. Sonarr puts only ids on the series, so the labels
        // need a second call -- skipped entirely when the boost is
        // disabled, and TTL-memoised when it isn't. See [resolveTagMap].
        val (tagMap, tagsDegraded) = resolveTagMap(seriesId)
        val seriesTagIds: List<Long> = (series["tags"] as? JsonArray)
            ?.mapNotNull { it.jsonPrimitive.longOrNull }
            ?: emptyList()

        val addedAt: Instant? = series["added"]?.jsonPrimitive?.contentOrNull?.let {
            try { OffsetDateTime.parse(it).toInstant() } catch (_: Exception) { null }
        }

        // Monitored-season set — Sonarr's series.seasons[] has
        // {seasonNumber, monitored}. Episodes whose season is unmonitored
        // are excluded even if the episode itself has monitored=true —
        // the user explicitly opted out of the whole season, so watch
        // percentages computed on the remainder reflect their actual
        // interest. Mirrors Sonarr's own episode-visibility logic.
        val monitoredSeasons: Set<Int> = (series["seasons"] as? JsonArray)
            ?.mapNotNull { el ->
                val s = el.jsonObject
                val n = s["seasonNumber"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                val mon = s["monitored"]?.jsonPrimitive?.booleanOrNull == true
                if (n != null && mon) n else null
            }
            ?.toSet()
            ?: emptySet()

        // Build two parallel indexes over Sonarr's monitored-aired episodes:
        //
        //   monitoredAiredSE: Set<(season, episode)>  — canonical key
        //   monitoredAiredByAbs: Map<Int, (season, episode)>  — absolute → canonical
        //
        // Watch events from upstream sources canonicalise against these:
        // exact (s,e) wins; if absent, fall back to absolute episode
        // number; otherwise drop. This guarantees `watched ≤ aired`
        // (one entry per Sonarr-aired episode at most), and absorbs
        // upstream sources whose season-numbering doesn't match Sonarr
        // (long-running anime where Trakt arcs vs. cours-numbered TVDB
        // seasons give different (season, episode) pairs for the same
        // physical episode).
        val monitoredAiredSE = HashSet<Pair<Int, Int>>()
        val monitoredAiredByAbs = HashMap<Int, Pair<Int, Int>>()
        val missing = mutableListOf<Instant>()
        for (epEl in episodes) {
            val ep = epEl.jsonObject
            if (ep["monitored"]?.jsonPrimitive?.booleanOrNull != true) continue
            val seasonNum = ep["seasonNumber"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            if (seasonNum == null || seasonNum !in monitoredSeasons) continue
            val episodeNum = ep["episodeNumber"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: continue
            val airStr = ep["airDateUtc"]?.jsonPrimitive?.contentOrNull ?: continue
            val airInstant = try {
                OffsetDateTime.parse(airStr).toInstant()
            } catch (_: Exception) { continue }
            if (airInstant > now) continue

            val seKey = seasonNum to episodeNum
            monitoredAiredSE += seKey
            ep["absoluteEpisodeNumber"]?.jsonPrimitive?.intOrNull?.let { abs ->
                monitoredAiredByAbs[abs] = seKey
            }
            if (ep["hasFile"]?.jsonPrimitive?.booleanOrNull != true) {
                missing += airInstant
            }
        }
        missing.sort()
        val monitoredAired = monitoredAiredSE.size
        val episodeReleaseDate = missing.lastOrNull()
        val previousEpisodeReleaseDate = if (missing.size >= 2) missing[missing.size - 2] else null

        // Fan out watch-history fetches across every configured provider
        // concurrently. Partial success is fine — e.g. Tautulli fails,
        // Trakt works: use Trakt's data. Only when every configured
        // provider fails do we degrade to dependency_unreachable.
        val ref = SeriesRef(seriesId = seriesId, title = title, tvdbId = tvdbId.takeIf { it > 0 })
        val historyOutcome = fetchMergedHistory(ref, seriesId)
        val watchEvents = historyOutcome.events ?: return null

        // Canonicalise + dedup watch events against Sonarr's actual
        // monitored-aired set. Each event maps to *at most one*
        // canonical (season, episode); any event we can't resolve is
        // silently dropped.
        val watchedSe = HashSet<Pair<Int, Int>>()
        var lastWatchedAt: Instant? = null
        for (e in watchEvents) {
            val canonical: Pair<Int, Int>? = when {
                (e.season to e.episode) in monitoredAiredSE -> e.season to e.episode
                e.absoluteEpisode != null -> monitoredAiredByAbs[e.absoluteEpisode]
                else -> null
            }
            if (canonical != null) {
                watchedSe += canonical
                if (lastWatchedAt == null || e.watchedAt.isAfter(lastWatchedAt)) {
                    lastWatchedAt = e.watchedAt
                }
            }
        }
        val watched = watchedSe.size

        return SeriesSnapshot(
            seriesId = seriesId,
            title = title,
            tvdbId = tvdbId,
            monitoredSeasons = monitoredSeasons.size,
            monitoredEpisodesAired = monitoredAired,
            monitoredEpisodesWatched = watched,
            lastWatchedAt = lastWatchedAt,
            episodeReleaseDate = episodeReleaseDate,
            previousEpisodeReleaseDate = previousEpisodeReleaseDate,
            monitoredMissingEpisodes = missing.size,
            historyDegraded = historyOutcome.degraded,
            addedAt = addedAt,
            tagLabels = resolveTagLabels(seriesTagIds, tagMap),
            earliestSeasonComplete = earliestMonitoredSeasonComplete(episodes, monitoredSeasons),
            tagsDegraded = tagsDegraded,
        )
    }

    /**
     * Run every provider's [WatchHistoryProvider.historyFor] in
     * parallel, merge the successes, return `null` if every configured
     * provider failed (caller turns this into dependency_unreachable).
     *
     * If the provider list itself is empty (user configured neither
     * Tautulli nor Trakt) we return an empty list — the caller builds
     * a snapshot with watched=0 and computePriority returns P5. That's
     * the correct behaviour: without a watch-history source there's no
     * engagement signal at all, so everything is full-backfill.
     */
    private suspend fun fetchMergedHistory(ref: SeriesRef, seriesId: Long): ProviderFetchOutcome {
        if (watchProviders.isEmpty()) return ProviderFetchOutcome(emptyList(), degraded = false)

        val results = coroutineScope {
            watchProviders.map { p -> async { p.name to p.historyFor(ref) } }.awaitAll()
        }

        val outcome = mergeProviderResults(results)
        if (outcome.events == null) {
            logger.info(
                "buildSnapshot: every watch-history provider failed for series {} (providers={})",
                seriesId,
                results.joinToString(", ") { (name, res) -> "$name=${if (res.isFailure) "fail" else "ok"}" },
            )
        } else if (outcome.degraded) {
            // Partial history still produces a usable priority, but it must
            // not masquerade as a complete one — priorityForSeries caches it
            // with a short TTL so the series is re-scored on recovery.
            logger.info(
                "buildSnapshot: degraded watch history for series {} (providers={})",
                seriesId,
                results.joinToString(", ") { (name, res) -> "$name=${if (res.isFailure) "fail" else "ok"}" },
            )
        }
        return outcome
    }
}
