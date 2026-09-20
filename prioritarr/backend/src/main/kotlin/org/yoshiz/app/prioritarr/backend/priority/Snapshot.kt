package org.yoshiz.app.prioritarr.backend.priority

import java.time.Instant

/**
 * Snapshot of a Sonarr series combined with Tautulli watch history.
 *
 * "Monitored" everywhere in this type means *both* the season is
 * monitored AND the episode is monitored — unmonitored seasons/episodes
 * are fully excluded from [monitoredEpisodesAired] / [monitoredEpisodesWatched],
 * so unmonitored content never influences the priority computation.
 */
data class SeriesSnapshot(
    val seriesId: Long,
    val title: String,
    val tvdbId: Long,
    val monitoredSeasons: Int,
    val monitoredEpisodesAired: Int,
    val monitoredEpisodesWatched: Int,
    val lastWatchedAt: Instant?,
    val episodeReleaseDate: Instant?,
    val previousEpisodeReleaseDate: Instant?,
    /**
     * Count of monitored-aired episodes with no file on disk. The
     * priority engine gates some bands on this: when zero, there's
     * literally nothing prioritarr can grab, so the series collapses
     * to P5 regardless of how engaged the user is.
     */
    val monitoredMissingEpisodes: Int = 0,
    /**
     * True when at least one configured watch provider failed, so the
     * watch counts above are built on partial history. The priority is
     * still computed (partial data beats none) but is cached only
     * briefly — see [priorityCacheTtlMinutes].
     */
    val historyDegraded: Boolean = false,
    /**
     * Sonarr's `series.added`. Null when absent or unparseable, which
     * makes the series ineligible for the new-arrival boost -- a series
     * prioritarr cannot place in time must not enter the top band.
     */
    val addedAt: Instant? = null,
    /** Sonarr tag labels on this series, resolved from tag ids. */
    val tagLabels: Set<String> = emptySet(),
    /**
     * True when every monitored episode of the earliest monitored
     * non-special season is on disk. Release condition for the
     * new-arrival boost.
     */
    val earliestSeasonComplete: Boolean = false,
    /**
     * True when the Sonarr tag map could not be fetched, so [tagLabels]
     * is unreliable. The new-arrival boost is skipped entirely in this
     * state: because boost is the default, applying it blind could
     * promote a whole bulk import.
     */
    val tagsDegraded: Boolean = false,
)

/** Computed priority for a single series. Mirrors PriorityResult in models.py. */
data class PriorityResult(
    val priority: Int, // 1..5
    val label: String,
    val reason: String,
)

/**
 * Bundle returned by [PriorityService.preview] — the actual
 * computed priority, the snapshot that produced it, and the
 * thresholds that were in effect. The UI reads every field so the
 * sandbox can render a complete what-if breakdown.
 */
data class PriorityPreview(
    val snapshot: SeriesSnapshot,
    val result: PriorityResult,
    val thresholds: org.yoshiz.app.prioritarr.backend.config.PriorityThresholds,
)

/**
 * Watched-episode count per watch-history provider, per series.
 * [ok]=false with [errorMessage] when the provider's fetch blew up;
 * the UI still renders the row with a visible "unreachable" state.
 */
@kotlinx.serialization.Serializable
data class ProviderWatchStatus(
    val source: String,
    val ok: Boolean,
    val watchedEpisodeCount: Int,
    val lastWatchedAt: String?,
    val errorMessage: String? = null,
)
