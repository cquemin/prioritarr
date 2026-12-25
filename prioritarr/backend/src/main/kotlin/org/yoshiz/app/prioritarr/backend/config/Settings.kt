package org.yoshiz.app.prioritarr.backend.config

import org.yaml.snakeyaml.Yaml
import java.io.File

/**
 * Priority-compute tuning.
 *
 * P1/P2/P3 all use OR gates over two engagement metrics:
 *   (watchPct ≥ pN_watch_pct_min)  OR  (unwatched ≤ p3_unwatched_max)
 * So a user with a few unwatched episodes is "engaged" both on a long
 * show (3/100 left = 97%) and on a short show (3/12 left = 75%).
 *
 * Release recency gates whether P1 is accessible:
 *   release ≤ p1_days_since_release_max  → P1 gate open
 *   release ≤ p1_hiatus_release_window_days AND hiatus detected → P1 gate open
 *   else → P1 gate closed
 *
 * These defaults reproduce the original single-metric behaviour for
 * shows at the ≥90% / ≥80% / ≥75% watch-percent extremes; they only
 * widen things for shows with small absolute unwatched counts that
 * previously got stuck in P4.
 */
@kotlinx.serialization.Serializable
data class PriorityThresholds(
    val p1WatchPctMin: Double = 0.90,
    val p1DaysSinceWatchMax: Int = 14,
    val p1DaysSinceReleaseMax: Int = 7,
    val p1HiatusGapDays: Int = 14,
    val p1HiatusReleaseWindowDays: Int = 28,
    val p2WatchPctMin: Double = 0.80,
    val p2DaysSinceWatchMax: Int = 60,
    val p3WatchPctMin: Double = 0.75,
    val p3UnwatchedMax: Int = 3,
    val p3DaysSinceWatchMax: Int = 60,
    val p4MinWatched: Int = 1,
    /**
     * When true, a series with zero missing monitored-aired episodes
     * (every aired episode has a file) short-circuits to P5
     * regardless of engagement. Meant to suppress "caught up but
     * lapsed" shows that prioritarr can't actually do anything about
     * until a new episode drops. Off = keep the old engagement-only
     * behaviour.
     */
    val p5WhenNothingToDownload: Boolean = true,
    /**
     * For the "dormant show has new content" band: if the user is
     * mostly caught up (>= p2_watch_pct_min) AND missing > 0 AND
     * the latest release lands within this many days, the show is
     * rescued from P5 into P3 — there's something to grab, user
     * was historically engaged, just needs prioritarr to kick off a
     * search. 0 disables the band entirely.
     */
    val p3DormantReleaseWindowDays: Int = 60,
)

/**
 * Scheduler cadences. Every entry here is live-editable via the
 * Settings UI; the schedulers re-read the merged settings each tick
 * so changes propagate within at most one full interval (no restart).
 */
data class Intervals(
    val reconcileMinutes: Int = 15,
    val backfillSweepHours: Int = 2,
    val cutoffSweepHours: Int = 24,
    val backfillMaxSearchesPerSweep: Int = 10,
    val backfillDelayBetweenSearchesSeconds: Int = 30,
    val cutoffMaxSearchesPerSweep: Int = 5,
    // P1/P2 fast-grab pass (see docs/specs/2026-05-15-p1p2-fast-grab-design.md)
    val backfillP1P2MaxPerSweep: Int = 20,
    val backfillP1P2CooldownMinutes: Int = 30,
    val backfillP1P2FollowupEpisodes: Int = 2,
    // P1 fast-grab (see docs/specs/2026-06-01-p1-fast-grab-design.md)
    val p1FastEnabled: Boolean = true,
    val p1FastSweepMinutes: Int = 20,
    val p1FastReleaseDelayMinutes: Int = 60,
    val p1FastWindowHours: Int = 48,
    val p1FastCooldownMinutes: Int = 20,
    val p1FastMaxPerSweep: Int = 10,
    val p1StallMinutes: Int = 30,
    // Previously hard-coded in Main.kt; lifted here so the UI can edit
    // them and the scheduler reads the live values.
    val refreshMappingsMinutes: Int = 60,
    val refreshSeriesCacheMinutes: Int = 5,
    val refreshEpisodeCacheMinutes: Int = 60,
    val refreshPrioritiesMinutes: Int = 30,
    val queueJanitorMinutes: Int = 30,
    val unmonitoredReaperMinutes: Int = 30,
    val traktTokenRefreshHours: Int = 24,
    /** Cadence of the Plex-aware Tdarr pause job. */
    val tdarrPauseMinutes: Int = 1,
    /** Sonarr command-queue watchdog: poll cadence and escalation timers. */
    val sonarrWatchdogIntervalMinutes: Int = 5,
    val sonarrWatchdogStallMinutes: Int = 30,
    val sonarrWatchdogRestartGraceMinutes: Int = 10,
    val sonarrWatchdogCooldownMinutes: Int = 120,
    /** Plex analysis watchdog: poll cadence, item grace, analyze wait, cooldown, items probed per tick. */
    val plexWatchdogIntervalMinutes: Int = 5,
    val plexWatchdogGraceMinutes: Int = 10,
    val plexWatchdogAnalyzeWaitMinutes: Int = 5,
    val plexWatchdogCooldownMinutes: Int = 120,
    val plexWatchdogRecentItems: Int = 20,
    /** qBittorrent watchdog: poll cadence, grace after a container start/restart, cooldown once exhausted. */
    val qbitWatchdogIntervalMinutes: Int = 2,
    val qbitWatchdogGraceMinutes: Int = 3,
    val qbitWatchdogCooldownMinutes: Int = 60,
    /** Import-blocked resolver cadence. */
    val importBlockedResolverMinutes: Int = 30,
    /** Sonarr command-queue is "congested" at/above this many pending searches; backfill defers. */
    val searchCongestionThreshold: Int = 3,
    /** Cadence of the embedded-subtitle → SRT-sidecar extraction sweep. */
    val subExtractIntervalMinutes: Int = 30,
    /** Cadence of the English-SRT ladder sweep. */
    val subLadderIntervalMinutes: Int = 30,
    /**
     * Episodes touched per sweep. Deliberately low: the Bazarr endpoint
     * this drives has no adaptive-search guard, so this cap plus the
     * gates are the only pacing on provider traffic.
     */
    val subLadderMaxPerSweep: Int = 5,
    /**
     * Series SCANNED (i.e. `getEpisodes` calls) per sweep, independent of
     * how many episodes turn out to be due. This is the real fan-out
     * bound: with everything satisfied and nothing due, [subLadderMaxPerSweep]
     * alone never triggers because `out` never fills, so without this cap
     * every series gets an episode-file fan-out call every sweep — the
     * exact pattern that starved Sonarr's SQLite in the 2026-08-14
     * incident. A rotating cursor advances through the priority-sorted
     * library sweep over sweep, so scanning stays bounded while every
     * series still gets covered eventually.
     */
    val subLadderMaxSeriesPerSweep: Int = 10,
    /** Cadence of the subtitle-upgrade sweep. */
    val subUpgradeIntervalMinutes: Int = 60,
    /**
     * Sonarr interactive searches per sweep. Each one queries every
     * indexer (about 40 s here), so this is the pacing on indexer load.
     */
    val subUpgradeMaxSearchesPerSweep: Int = 3,
    /** Japanese-language series whose files get (re-)tiered per sweep; a rotating window. */
    val subUpgradeMaxSeriesPerSweep: Int = 10,
    /** ffprobe calls per sweep, so a 1000-episode series cannot stall one sweep. */
    val subUpgradeMaxProbesPerSweep: Int = 200,
    /** Cadence of the damaged-subtitle sweep; it reads every sidecar, so daily. */
    val subHealIntervalMinutes: Int = 1440,
)

data class CacheConfig(val priorityTtlMinutes: Int = 60)

/**
 * Bandwidth-aware enforcement knobs. Controls when + whether to
 * pause lower-priority torrents in favour of higher-priority ones
 * based on the actual link utilisation, not just priority alone.
 *
 * Effective cap is picked at each reconcile tick:
 *   quiet mode enabled  -> quiet_mode_max_mbps
 *   inside peak window  -> peak_hours_max_mbps (when set)
 *   otherwise           -> min(max_mbps, observed_peak_mbps * 1.1)
 *
 * Set max_mbps = 0 to disable the whole feature (reverts to the
 * original simple pause-band rule).
 */
@kotlinx.serialization.Serializable
data class BandwidthSettings(
    /** Your line's advertised/real capacity in megabits per second. 0 disables the feature. */
    val maxMbps: Int = 0,
    /** Rolling observed peak the policy may auto-calibrate against. Filled by the telemetry layer; ignored when 0. */
    val observedPeakMbps: Int = 0,
    /** Utilisation at which we start considering pausing lower bands (default 90%). */
    val utilisationThresholdPct: Double = 0.90,
    /** If a lower-band torrent would finish inside this window, don't interrupt it. */
    val etaBufferMinutes: Int = 10,
    /** When P1's observed speed stays below this, it's peer-limited; pausing P4/P5 wouldn't help. */
    val p1MinSpeedKbps: Int = 100,
    /** Peak-hours profile. "HH:MM" start/end (inclusive-exclusive); null disables. */
    val peakHoursStart: String? = null,
    val peakHoursEnd: String? = null,
    val peakHoursMaxMbps: Int? = null,
    /** Manual "I'm streaming / on a call" override; when on, caps at [quietModeMaxMbps]. */
    val quietModeEnabled: Boolean = false,
    val quietModeMaxMbps: Int = 100,
)

data class AuditConfig(
    val retentionDays: Int = 90,
    val webhookDedupeHours: Int = 24,
)

/**
 * P5 backfill ratchet — controls per-(series, season) cooldowns and
 * the search-strategy escalation ladder. Spec:
 * docs/specs/2026-05-05-p5-backfill-season-ratchet-design.md
 *
 * Setting [enabled] = false short-circuits both Pass B of the backfill
 * sweep AND Layer 2 of computeEnforcement; the system reverts to its
 * pre-feature behaviour on the next tick. This is the rollback path.
 */
@kotlinx.serialization.Serializable
data class P5RatchetConfig(
    val enabled: Boolean = false,
    val searchCooldownHours: Int = 24,
    val longCooldownHours: Int = 168,
    val escalationThreshold: Int = 5,
    val includeSpecials: Boolean = false,
    /**
     * Optional override for the bandwidth utilisation threshold below
     * which the ratchet is skipped. When null, falls back to
     * [BandwidthSettings.utilisationThresholdPct] so single-knob users
     * don't have to think about it.
     */
    val bandwidthThresholdPct: Double? = null,
)

/**
 * New-arrival boost. A series a human just added has watched=0 and
 * everything missing, so it matches no engagement gate and falls to the
 * P5 catch-all -- the band swept last and paused whenever a P1 is in
 * flight. This branch lifts it to P1 until its first season is on disk.
 *
 * Attribution cannot be read from Sonarr (the series record has no
 * "added by" field, and the Sonarr UI cannot stamp a tag on add), so
 * the polarity is inverted: boost is the default, and the bulk import
 * script opts out with [suppressTag].
 *
 * Safety:
 *   - Default OFF; operator opts in via the UI or YAML.
 *   - [activatedAt] gates eligibility so enabling the feature cannot
 *     promote the existing library en masse.
 *   - [maxAgeDays] bounds the hold, so an unobtainable episode in
 *     season 1 cannot pin a series at P1 forever.
 */
@kotlinx.serialization.Serializable
data class NewArrivalConfig(
    val enabled: Boolean = false,
    /** Eligibility window on `series.added`, and the hold backstop. */
    val maxAgeDays: Int = 60,
    /** Sonarr tag that opts a series out of the boost. */
    val suppressTag: String = "prioritarr:bulk",
    /** Sonarr tag that forces a series in, overriding age and suppression. */
    val forceTag: String = "prioritarr:boost",
    /**
     * ISO-8601 offset timestamp, set the first time [enabled] flips
     * false -> true. Series added before this are never boosted.
     * Null until first enable.
     */
    val activatedAt: String? = null,
)

/**
 * Archive-watched-episodes feature. Periodically sweeps the library
 * and removes episodes that have been watched AND fall outside the
 * "keep" window (latest season, or last N episodes if that season
 * has more than [latestSeasonMaxEpisodes]). Removed episodes are
 * also set monitored=false in Sonarr so prioritarr's backfill /
 * cutoff sweeps don't immediately re-grab them.
 *
 * Safety:
 *   - Unwatched episodes are NEVER touched.
 *   - Default OFF; operator opts in via the UI or YAML.
 *   - Every action is audit-logged.
 *   - Dry-run mode enumerates without writing.
 */
@kotlinx.serialization.Serializable
data class ArchiveSettings(
    val watchedEnabled: Boolean = false,
    val latestSeasonMaxEpisodes: Int = 30,
    val intervalHours: Int = 168,   // weekly by default
)

/**
 * Trakt→Sonarr unmonitor reconciler. For each series, if Trakt reports
 * an episode as watched AND Sonarr has `hasFile=false, monitored=true`,
 * we flip monitored→false so the backfill sweep stops grinding on an
 * episode you already watched elsewhere.
 *
 * Series with a Sonarr tag named [protectTag] are skipped entirely —
 * the tag acts as a per-series opt-out managed in Sonarr's tags UI
 * (or via prioritarr's drawer/bulk action, which just adds/removes
 * the same tag on the Sonarr series record).
 *
 * Disabled by default (opt-in). Enable flag and tag name are
 * live-editable; scheduler tick cadence requires a restart.
 */
@kotlinx.serialization.Serializable
data class TraktUnmonitorSettings(
    val enabled: Boolean = false,
    val intervalHours: Int = 6,
    val skipSpecials: Boolean = false,
    val protectTag: String = org.yoshiz.app.prioritarr.backend.DEFAULT_PROTECT_TAG,
)

// YAML overlay is parsed as a generic Map<String, Any> — Hoplite was
// silently returning all-nulls on the more strict data-class mapping,
// and we only need four optional sections here. SnakeYAML is the
// transitive dep pulled in by hoplite-yaml; using it directly sidesteps
// the Hoplite auto-binding surprises.

private fun <T : Number> Map<*, *>.num(key: String, coerce: (Number) -> T): T? =
    (this[key] as? Number)?.let(coerce)

/**
 * Top-level application settings. Required fields have no default and
 * must come from env; optional fields default to `null` / sensible
 * defaults and may be absent.
 */
data class Settings(
    val sonarrUrl: String,
    val sonarrApiKey: String,
    val tautulliUrl: String,
    val tautulliApiKey: String,
    val qbitUrl: String,
    val sabUrl: String,
    val sabApiKey: String,

    val qbitUsername: String? = null,
    val qbitPassword: String? = null,
    val plexUrl: String? = null,
    val plexToken: String? = null,

    // Tdarr base URL (e.g. http://tdarr:8265). When set, the Plex-aware
    // pause job can reach Tdarr. [tdarrPauseEnabled] gates whether that
    // job actually runs — both are needed for the feature to act.
    val tdarrUrl: String? = null,
    val tdarrApiKey: String? = null,
    val tdarrPauseEnabled: Boolean = false,

    // ---- English-SRT ladder (Bazarr trigger + Whisper fallback). Default
    // OFF; see subLadderEnabled/subLadderWhisperEnabled below.
    val subLadderEnabled: Boolean = false,
    val subLadderWhisperEnabled: Boolean = false,
    val subLadderWhisperMaxPriority: Int = 2,
    /**
     * Subtitle-upgrade job: grab a better-subtitled release for episodes
     * of Japanese-language series below [subUpgradeTargetTier]. Off by default.
     */
    val subUpgradeEnabled: Boolean = false,
    /** Damaged-subtitle repair job (see SubtitleHealer). Off by default. */
    val subHealEnabled: Boolean = false,
    /** List what sub-heal would do without touching a file. On until switched off. */
    val subHealReportOnly: Boolean = true,
    val subHealPaths: List<String> = listOf(
        "/storage/media/video/anime",
        "/storage/media/video/fitness",
        "/movie_storage/media/video/series",
        "/movie_storage/media/video/french_series",
        "/movie_storage/media/video/movies",
        "/movie_storage/media/video/french_movies",
    ),
    /** Sidecars rebuilt from their video per run (one ffmpeg pass each). */
    val subHealMaxRepairsPerRun: Int = 25,
    /** Bazarr searches per run; providers have daily download quotas. */
    val subHealMaxSearchesPerRun: Int = 10,
    /**
     * DeepL API key for the ladder's translate rung (Japanese text track
     * -> English, timings kept). Blank = rung off. Free keys end in ":fx".
     */
    val deeplApiKey: String? = null,
    /** A [org.yoshiz.app.prioritarr.backend.reconcile.SubtitleTier] name. */
    val subUpgradeTargetTier: String = "EMBEDDED_ASS",
    /** Bazarr's API root, including its base path. */
    val bazarrUrl: String = "http://bazarr:6767/bazarr",
    val bazarrApiKey: String? = null,
    val whisperUrl: String = "http://whisper:9000",

    // Sonarr command-queue watchdog. When enabled, detects commands wedged
    // in "started" state and restarts Sonarr (app-restart, then a scoped
    // docker-socket-proxy container restart if [dockerProxyUrl] is set).
    val sonarrWatchdogEnabled: Boolean = false,
    val dockerProxyUrl: String? = null,
    val sonarrContainerName: String = "sonarr",

    // Plex analysis watchdog. When enabled, detects recently-added Plex
    // items with zero media streams (dead Plex Media Scanner) and recovers
    // them: analyze+refresh, then a container restart via [dockerProxyUrl]
    // when Plex is idle. Requires plexUrl + plexToken.
    val plexWatchdogEnabled: Boolean = false,
    val plexContainerName: String = "plex",

    // qBittorrent watchdog. When enabled, starts/restarts the qbittorrent
    // container via [dockerProxyUrl] when its Web API stays unreachable, and
    // re-syncs its listen port to the port gluetun forwards (needs
    // [gluetunControlUrl]). While qBittorrent is confirmed down, search jobs
    // pause when [qbitWatchdogPauseSearches] is on.
    val qbitWatchdogEnabled: Boolean = false,
    val qbitWatchdogPauseSearches: Boolean = true,
    val qbitContainerName: String = "qbittorrent",
    val vpnContainerName: String = "vpn",
    val gluetunControlUrl: String? = null,

    // Import-blocked resolver. When enabled, manually imports downloads Sonarr
    // blocks with "release was matched to series by ID" (its grab history
    // already names the series + episodes) and removes the duplicate copies
    // left once the episode has a file — without blocklisting them.
    val importBlockedResolverEnabled: Boolean = false,

    // When true, the P1-fast sweep cancels in-flight backfill searches
    // (SeriesSearch/SeasonSearch/CutoffUnmetSearch) before firing P1/P2 so
    // the urgent episode searches run first.
    val cancelBackfillForPriority: Boolean = true,

    // Trakt OAuth credentials. clientId + accessToken must be set for
    // the Trakt provider to be installed; either missing = Trakt
    // disabled, Tautulli alone. clientSecret is only required to mint
    // or refresh tokens via the device-code flow inside prioritarr;
    // refreshToken + tokenExpiresAt enable that refresh.
    val traktClientId: String? = null,
    val traktClientSecret: String? = null,
    val traktAccessToken: String? = null,
    val traktRefreshToken: String? = null,
    val traktTokenExpiresAt: String? = null,
    // Wall-clock at which the current access_token pair was minted.
    // Written on every successful refresh + initial device-code connect.
    // The UI uses this for the "Last refreshed N days ago" hint; without
    // it the UI used to derive an `issuedAt` by subtracting a hardcoded
    // 90 days from `traktTokenExpiresAt`, which gave wrong values now
    // that Trakt issues 7-day access tokens.
    val traktTokenIssuedAt: String? = null,

    val dryRun: Boolean = true,
    val logLevel: String = "INFO",
    val testMode: Boolean = false,

    val apiKey: String? = null,
    val uiOrigin: String? = null,

    val configPath: String? = null,

    val priorityThresholds: PriorityThresholds = PriorityThresholds(),
    val intervals: Intervals = Intervals(),
    val cache: CacheConfig = CacheConfig(),
    val audit: AuditConfig = AuditConfig(),
    val bandwidth: BandwidthSettings = BandwidthSettings(),
    val archive: ArchiveSettings = ArchiveSettings(),
    val traktUnmonitor: TraktUnmonitorSettings = TraktUnmonitorSettings(),
    val p5Ratchet: P5RatchetConfig = P5RatchetConfig(),
    val newArrival: NewArrivalConfig = NewArrivalConfig(),

    /** Paths swept by the OrphanReaper. Empty list disables the reaper. */
    val orphanReaperPaths: List<String> = listOf(
        "/storage/torrents/series",
        "/storage/torrents/movies",
        "/storage/usenet/incomplete",
        "/storage/usenet/complete/series",
        "/storage/usenet/complete/movies",
    ),
    /** OrphanReaper sweep cadence in minutes. */
    val orphanReaperIntervalMinutes: Int = 60,
    /**
     * Delete redundant SAB copies of the same release (`<name>`, `<name>.1`, …),
     * keeping the active copies or else the newest. Off by default.
     */
    val orphanReaperDedupeCopies: Boolean = false,

    // ---- Embedded-subtitle → SRT-sidecar extractor (anime soft-subs).
    // Extracts embedded TEXT subtitle tracks to external `.srt` sidecars
    // so Plex serves them as soft subs instead of burning them in a
    // transcode. Default OFF — inert until explicitly enabled.
    /** Master switch. Must be true (and [subExtractPaths] non-empty) for the job to run. */
    val subExtractEnabled: Boolean = false,
    /** Container-absolute roots to walk for anime video files. Empty disables the job. */
    val subExtractPaths: List<String> = listOf("/storage/media/video/anime"),
    /** Target lang2 codes to extract, in preference order. */
    val subExtractLangs: List<String> = listOf("en", "fr"),
    /** Cap on sidecars written per sweep (bounds ffmpeg work per tick). */
    val subExtractMaxPerRun: Int = 25,
    /**
     * When the extractor finds a video whose container is unreadable (and the
     * header check agrees), delete it through Sonarr and search its monitored
     * episodes. Off by default: detection and skipping happen regardless.
     */
    val subExtractReplaceCorrupt: Boolean = false,
)

/**
 * Subset of [Settings] safe for runtime editing via the Settings UI.
 *
 * Excluded on purpose:
 *   - `apiKey` (the X-Api-Key for /api/v2 — letting the UI rotate it
 *     would lock the user out the moment they save)
 *   - `testMode` (security; env-only)
 *   - `configPath` (env-only path to YAML)
 *   - `priorityThresholds`, `intervals`, `cache`, `audit` (each lives
 *     in its own dedicated UI — thresholds already, intervals/audit
 *     stay env-controlled for now)
 *
 * Every field is nullable: a null in the DB blob means "leave the
 * baseline alone". A non-null value overrides the baseline. Secrets in
 * the GET response are masked to "***" so the UI can show them
 * without leaking them; the UI sends back null (or omits the field)
 * to mean "no change", and a real string to overwrite.
 */
@kotlinx.serialization.Serializable
data class EditableSettings(
    val sonarrUrl: String? = null,
    val sonarrApiKey: String? = null,
    val tautulliUrl: String? = null,
    val tautulliApiKey: String? = null,
    val qbitUrl: String? = null,
    val qbitUsername: String? = null,
    val qbitPassword: String? = null,
    val sabUrl: String? = null,
    val sabApiKey: String? = null,
    val plexUrl: String? = null,
    val plexToken: String? = null,
    val tdarrUrl: String? = null,
    val tdarrApiKey: String? = null,
    val tdarrPauseEnabled: Boolean? = null,
    val tdarrPauseMinutes: Int? = null,
    val sonarrWatchdogEnabled: Boolean? = null,
    val sonarrWatchdogIntervalMinutes: Int? = null,
    val sonarrWatchdogStallMinutes: Int? = null,
    val sonarrWatchdogRestartGraceMinutes: Int? = null,
    val sonarrWatchdogCooldownMinutes: Int? = null,
    val plexWatchdogEnabled: Boolean? = null,
    val plexWatchdogIntervalMinutes: Int? = null,
    val plexWatchdogGraceMinutes: Int? = null,
    val plexWatchdogAnalyzeWaitMinutes: Int? = null,
    val plexWatchdogCooldownMinutes: Int? = null,
    val plexWatchdogRecentItems: Int? = null,
    val qbitWatchdogEnabled: Boolean? = null,
    val qbitWatchdogPauseSearches: Boolean? = null,
    val qbitWatchdogIntervalMinutes: Int? = null,
    val qbitWatchdogGraceMinutes: Int? = null,
    val qbitWatchdogCooldownMinutes: Int? = null,
    val importBlockedResolverEnabled: Boolean? = null,
    val importBlockedResolverMinutes: Int? = null,
    val searchCongestionThreshold: Int? = null,
    val cancelBackfillForPriority: Boolean? = null,
    val traktClientId: String? = null,
    val traktClientSecret: String? = null,
    val traktAccessToken: String? = null,
    val traktRefreshToken: String? = null,
    val traktTokenExpiresAt: String? = null,
    val traktTokenIssuedAt: String? = null,
    val dryRun: Boolean? = null,
    val logLevel: String? = null,
    val uiOrigin: String? = null,
    // Trakt→Sonarr unmonitor reconciler knobs. Flat (not nested) to
    // stay consistent with the rest of EditableSettings; applied
    // onto Settings.traktUnmonitor in applySettingsOverride.
    val traktUnmonitorEnabled: Boolean? = null,
    val traktUnmonitorIntervalHours: Int? = null,
    val traktUnmonitorSkipSpecials: Boolean? = null,
    val traktUnmonitorProtectTag: String? = null,

    // ---- Scheduler cadences (live-editable; see [Intervals]). Each
    // null = "use baseline (env/YAML)". Schedulers re-read these every
    // tick so changes apply within one cycle without restart.
    val reconcileMinutes: Int? = null,
    val backfillSweepHours: Int? = null,
    val cutoffSweepHours: Int? = null,
    val backfillMaxSearchesPerSweep: Int? = null,
    val backfillDelayBetweenSearchesSeconds: Int? = null,
    val cutoffMaxSearchesPerSweep: Int? = null,
    val backfillP1P2MaxPerSweep: Int? = null,
    val backfillP1P2CooldownMinutes: Int? = null,
    val backfillP1P2FollowupEpisodes: Int? = null,
    val p1FastEnabled: Boolean? = null,
    val p1FastSweepMinutes: Int? = null,
    val p1FastReleaseDelayMinutes: Int? = null,
    val p1FastWindowHours: Int? = null,
    val p1FastCooldownMinutes: Int? = null,
    val p1FastMaxPerSweep: Int? = null,
    val p1StallMinutes: Int? = null,
    val refreshMappingsMinutes: Int? = null,
    val refreshSeriesCacheMinutes: Int? = null,
    val refreshEpisodeCacheMinutes: Int? = null,
    val refreshPrioritiesMinutes: Int? = null,
    val queueJanitorMinutes: Int? = null,
    val unmonitoredReaperMinutes: Int? = null,
    val traktTokenRefreshHours: Int? = null,
    // ---- Other cadences not in [Intervals] ----
    val orphanReaperIntervalMinutes: Int? = null,
    val archiveIntervalHours: Int? = null,
    /**
     * Paths the orphan reaper sweeps. Null = use baseline (env). Empty
     * list explicitly disables the reaper. Each entry is a container-
     * absolute path mounted into the prioritarr container.
     */
    val orphanReaperPaths: List<String>? = null,
    val orphanReaperDedupeCopies: Boolean? = null,

    // ---- Embedded-subtitle → SRT-sidecar extractor. Null = use baseline
    // (env/YAML). Live-editable so the job can be toggled from the UI.
    val subExtractEnabled: Boolean? = null,
    val subExtractIntervalMinutes: Int? = null,
    val subExtractPaths: List<String>? = null,
    val subExtractLangs: List<String>? = null,
    val subExtractMaxPerRun: Int? = null,
    val subExtractReplaceCorrupt: Boolean? = null,

    // ---- English-SRT ladder cadence knobs (see [Intervals]). Null = use
    // baseline (env/YAML).
    val subLadderIntervalMinutes: Int? = null,
    val subLadderMaxPerSweep: Int? = null,
    val subLadderMaxSeriesPerSweep: Int? = null,

    // ---- Subtitle-upgrade job. Null = use baseline (env/YAML).
    val subUpgradeEnabled: Boolean? = null,
    val deeplApiKey: String? = null,
    val subUpgradeTargetTier: String? = null,
    val subUpgradeIntervalMinutes: Int? = null,
    val subUpgradeMaxSearchesPerSweep: Int? = null,
    val subUpgradeMaxSeriesPerSweep: Int? = null,
    val subUpgradeMaxProbesPerSweep: Int? = null,

    // ---- Damaged-subtitle repair. Null = use baseline (env/YAML).
    val subHealEnabled: Boolean? = null,
    val subHealReportOnly: Boolean? = null,
    val subHealIntervalMinutes: Int? = null,
    val subHealMaxRepairsPerRun: Int? = null,
    val subHealMaxSearchesPerRun: Int? = null,
)

/** Apply [override] on top of [base], returning a new [Settings]. */
fun applySettingsOverride(base: Settings, override: EditableSettings): Settings = base.copy(
    sonarrUrl = override.sonarrUrl ?: base.sonarrUrl,
    sonarrApiKey = override.sonarrApiKey ?: base.sonarrApiKey,
    tautulliUrl = override.tautulliUrl ?: base.tautulliUrl,
    tautulliApiKey = override.tautulliApiKey ?: base.tautulliApiKey,
    qbitUrl = override.qbitUrl ?: base.qbitUrl,
    qbitUsername = override.qbitUsername ?: base.qbitUsername,
    qbitPassword = override.qbitPassword ?: base.qbitPassword,
    sabUrl = override.sabUrl ?: base.sabUrl,
    sabApiKey = override.sabApiKey ?: base.sabApiKey,
    plexUrl = override.plexUrl ?: base.plexUrl,
    plexToken = override.plexToken ?: base.plexToken,
    tdarrUrl = override.tdarrUrl ?: base.tdarrUrl,
    tdarrApiKey = override.tdarrApiKey ?: base.tdarrApiKey,
    tdarrPauseEnabled = override.tdarrPauseEnabled ?: base.tdarrPauseEnabled,
    sonarrWatchdogEnabled = override.sonarrWatchdogEnabled ?: base.sonarrWatchdogEnabled,
    plexWatchdogEnabled = override.plexWatchdogEnabled ?: base.plexWatchdogEnabled,
    qbitWatchdogEnabled = override.qbitWatchdogEnabled ?: base.qbitWatchdogEnabled,
    qbitWatchdogPauseSearches = override.qbitWatchdogPauseSearches ?: base.qbitWatchdogPauseSearches,
    importBlockedResolverEnabled = override.importBlockedResolverEnabled ?: base.importBlockedResolverEnabled,
    cancelBackfillForPriority = override.cancelBackfillForPriority ?: base.cancelBackfillForPriority,
    traktClientId = override.traktClientId ?: base.traktClientId,
    traktClientSecret = override.traktClientSecret ?: base.traktClientSecret,
    traktAccessToken = override.traktAccessToken ?: base.traktAccessToken,
    traktRefreshToken = override.traktRefreshToken ?: base.traktRefreshToken,
    traktTokenExpiresAt = override.traktTokenExpiresAt ?: base.traktTokenExpiresAt,
    traktTokenIssuedAt = override.traktTokenIssuedAt ?: base.traktTokenIssuedAt,
    dryRun = override.dryRun ?: base.dryRun,
    logLevel = override.logLevel ?: base.logLevel,
    uiOrigin = override.uiOrigin ?: base.uiOrigin,
    traktUnmonitor = base.traktUnmonitor.copy(
        enabled = override.traktUnmonitorEnabled ?: base.traktUnmonitor.enabled,
        intervalHours = override.traktUnmonitorIntervalHours ?: base.traktUnmonitor.intervalHours,
        skipSpecials = override.traktUnmonitorSkipSpecials ?: base.traktUnmonitor.skipSpecials,
        protectTag = override.traktUnmonitorProtectTag ?: base.traktUnmonitor.protectTag,
    ),
    intervals = base.intervals.copy(
        reconcileMinutes = override.reconcileMinutes ?: base.intervals.reconcileMinutes,
        backfillSweepHours = override.backfillSweepHours ?: base.intervals.backfillSweepHours,
        cutoffSweepHours = override.cutoffSweepHours ?: base.intervals.cutoffSweepHours,
        backfillMaxSearchesPerSweep = override.backfillMaxSearchesPerSweep ?: base.intervals.backfillMaxSearchesPerSweep,
        backfillDelayBetweenSearchesSeconds = override.backfillDelayBetweenSearchesSeconds ?: base.intervals.backfillDelayBetweenSearchesSeconds,
        cutoffMaxSearchesPerSweep = override.cutoffMaxSearchesPerSweep ?: base.intervals.cutoffMaxSearchesPerSweep,
        backfillP1P2MaxPerSweep = override.backfillP1P2MaxPerSweep ?: base.intervals.backfillP1P2MaxPerSweep,
        backfillP1P2CooldownMinutes = override.backfillP1P2CooldownMinutes ?: base.intervals.backfillP1P2CooldownMinutes,
        backfillP1P2FollowupEpisodes = override.backfillP1P2FollowupEpisodes ?: base.intervals.backfillP1P2FollowupEpisodes,
        p1FastEnabled = override.p1FastEnabled ?: base.intervals.p1FastEnabled,
        p1FastSweepMinutes = override.p1FastSweepMinutes ?: base.intervals.p1FastSweepMinutes,
        p1FastReleaseDelayMinutes = override.p1FastReleaseDelayMinutes ?: base.intervals.p1FastReleaseDelayMinutes,
        p1FastWindowHours = override.p1FastWindowHours ?: base.intervals.p1FastWindowHours,
        p1FastCooldownMinutes = override.p1FastCooldownMinutes ?: base.intervals.p1FastCooldownMinutes,
        p1FastMaxPerSweep = override.p1FastMaxPerSweep ?: base.intervals.p1FastMaxPerSweep,
        p1StallMinutes = override.p1StallMinutes ?: base.intervals.p1StallMinutes,
        refreshMappingsMinutes = override.refreshMappingsMinutes ?: base.intervals.refreshMappingsMinutes,
        refreshSeriesCacheMinutes = override.refreshSeriesCacheMinutes ?: base.intervals.refreshSeriesCacheMinutes,
        refreshEpisodeCacheMinutes = override.refreshEpisodeCacheMinutes ?: base.intervals.refreshEpisodeCacheMinutes,
        refreshPrioritiesMinutes = override.refreshPrioritiesMinutes ?: base.intervals.refreshPrioritiesMinutes,
        queueJanitorMinutes = override.queueJanitorMinutes ?: base.intervals.queueJanitorMinutes,
        unmonitoredReaperMinutes = override.unmonitoredReaperMinutes ?: base.intervals.unmonitoredReaperMinutes,
        traktTokenRefreshHours = override.traktTokenRefreshHours ?: base.intervals.traktTokenRefreshHours,
        tdarrPauseMinutes = override.tdarrPauseMinutes ?: base.intervals.tdarrPauseMinutes,
        sonarrWatchdogIntervalMinutes = override.sonarrWatchdogIntervalMinutes ?: base.intervals.sonarrWatchdogIntervalMinutes,
        sonarrWatchdogStallMinutes = override.sonarrWatchdogStallMinutes ?: base.intervals.sonarrWatchdogStallMinutes,
        sonarrWatchdogRestartGraceMinutes = override.sonarrWatchdogRestartGraceMinutes ?: base.intervals.sonarrWatchdogRestartGraceMinutes,
        sonarrWatchdogCooldownMinutes = override.sonarrWatchdogCooldownMinutes ?: base.intervals.sonarrWatchdogCooldownMinutes,
        plexWatchdogIntervalMinutes = override.plexWatchdogIntervalMinutes ?: base.intervals.plexWatchdogIntervalMinutes,
        plexWatchdogGraceMinutes = override.plexWatchdogGraceMinutes ?: base.intervals.plexWatchdogGraceMinutes,
        plexWatchdogAnalyzeWaitMinutes = override.plexWatchdogAnalyzeWaitMinutes ?: base.intervals.plexWatchdogAnalyzeWaitMinutes,
        plexWatchdogCooldownMinutes = override.plexWatchdogCooldownMinutes ?: base.intervals.plexWatchdogCooldownMinutes,
        plexWatchdogRecentItems = override.plexWatchdogRecentItems ?: base.intervals.plexWatchdogRecentItems,
        qbitWatchdogIntervalMinutes = override.qbitWatchdogIntervalMinutes ?: base.intervals.qbitWatchdogIntervalMinutes,
        qbitWatchdogGraceMinutes = override.qbitWatchdogGraceMinutes ?: base.intervals.qbitWatchdogGraceMinutes,
        qbitWatchdogCooldownMinutes = override.qbitWatchdogCooldownMinutes ?: base.intervals.qbitWatchdogCooldownMinutes,
        importBlockedResolverMinutes = override.importBlockedResolverMinutes ?: base.intervals.importBlockedResolverMinutes,
        searchCongestionThreshold = override.searchCongestionThreshold ?: base.intervals.searchCongestionThreshold,
        subExtractIntervalMinutes = override.subExtractIntervalMinutes ?: base.intervals.subExtractIntervalMinutes,
        subLadderIntervalMinutes = override.subLadderIntervalMinutes ?: base.intervals.subLadderIntervalMinutes,
        subLadderMaxPerSweep = override.subLadderMaxPerSweep ?: base.intervals.subLadderMaxPerSweep,
        subLadderMaxSeriesPerSweep = override.subLadderMaxSeriesPerSweep ?: base.intervals.subLadderMaxSeriesPerSweep,
        subUpgradeIntervalMinutes = override.subUpgradeIntervalMinutes ?: base.intervals.subUpgradeIntervalMinutes,
        subUpgradeMaxSearchesPerSweep = override.subUpgradeMaxSearchesPerSweep ?: base.intervals.subUpgradeMaxSearchesPerSweep,
        subUpgradeMaxSeriesPerSweep = override.subUpgradeMaxSeriesPerSweep ?: base.intervals.subUpgradeMaxSeriesPerSweep,
        subUpgradeMaxProbesPerSweep = override.subUpgradeMaxProbesPerSweep ?: base.intervals.subUpgradeMaxProbesPerSweep,
        subHealIntervalMinutes = override.subHealIntervalMinutes ?: base.intervals.subHealIntervalMinutes,
    ),
    subUpgradeEnabled = override.subUpgradeEnabled ?: base.subUpgradeEnabled,
    subHealEnabled = override.subHealEnabled ?: base.subHealEnabled,
    subHealReportOnly = override.subHealReportOnly ?: base.subHealReportOnly,
    subHealMaxRepairsPerRun = override.subHealMaxRepairsPerRun ?: base.subHealMaxRepairsPerRun,
    subHealMaxSearchesPerRun = override.subHealMaxSearchesPerRun ?: base.subHealMaxSearchesPerRun,
    deeplApiKey = override.deeplApiKey ?: base.deeplApiKey,
    subUpgradeTargetTier = override.subUpgradeTargetTier ?: base.subUpgradeTargetTier,
    orphanReaperIntervalMinutes = override.orphanReaperIntervalMinutes ?: base.orphanReaperIntervalMinutes,
    orphanReaperPaths = override.orphanReaperPaths ?: base.orphanReaperPaths,
    orphanReaperDedupeCopies = override.orphanReaperDedupeCopies ?: base.orphanReaperDedupeCopies,
    subExtractEnabled = override.subExtractEnabled ?: base.subExtractEnabled,
    subExtractPaths = override.subExtractPaths ?: base.subExtractPaths,
    subExtractLangs = override.subExtractLangs ?: base.subExtractLangs,
    subExtractMaxPerRun = override.subExtractMaxPerRun ?: base.subExtractMaxPerRun,
    subExtractReplaceCorrupt = override.subExtractReplaceCorrupt ?: base.subExtractReplaceCorrupt,
    archive = base.archive.copy(
        intervalHours = override.archiveIntervalHours ?: base.archive.intervalHours,
    ),
)

private val TRUTHY = setOf("true", "1", "yes")

/** Build a [Settings] from PRIORITARR_* env vars, overlaid with YAML if CONFIG_PATH is set. */
fun loadSettingsFromEnv(): Settings =
    loadSettingsFrom(System.getenv().toMap())

/** Test-friendly overload that reads from an explicit env map. */
fun loadSettingsFrom(envMap: Map<String, String>): Settings {
    fun env(key: String, default: String? = null): String? =
        envMap["PRIORITARR_$key"] ?: default

    fun envRequired(key: String): String =
        env(key) ?: throw IllegalStateException(
            "Required environment variable PRIORITARR_$key is not set."
        )

    val configPath = env("CONFIG_PATH")

    var thresholds = PriorityThresholds()
    var intervals = Intervals()
    var cache = CacheConfig()
    var audit = AuditConfig()
    var bandwidth = BandwidthSettings()
    var archive = ArchiveSettings()
    var traktUnmonitor = TraktUnmonitorSettings()
    var p5Ratchet = P5RatchetConfig()
    var newArrival = NewArrivalConfig(
        enabled = (env("NEW_ARRIVAL_BOOST_ENABLED", "false") ?: "false").lowercase() in TRUTHY,
    )

    if (configPath != null && File(configPath).exists()) {
        @Suppress("UNCHECKED_CAST")
        val root = (Yaml().load<Map<String, Any>>(File(configPath).reader())
            ?: emptyMap<String, Any>()) as Map<String, Any>

        (root["priority_thresholds"] as? Map<*, *>)?.let { o ->
            thresholds = thresholds.copy(
                p1WatchPctMin = o.num("p1_watch_pct_min") { it.toDouble() } ?: thresholds.p1WatchPctMin,
                p1DaysSinceWatchMax = o.num("p1_days_since_watch_max") { it.toInt() } ?: thresholds.p1DaysSinceWatchMax,
                p1DaysSinceReleaseMax = o.num("p1_days_since_release_max") { it.toInt() } ?: thresholds.p1DaysSinceReleaseMax,
                p1HiatusGapDays = o.num("p1_hiatus_gap_days") { it.toInt() } ?: thresholds.p1HiatusGapDays,
                p1HiatusReleaseWindowDays = o.num("p1_hiatus_release_window_days") { it.toInt() } ?: thresholds.p1HiatusReleaseWindowDays,
                p2WatchPctMin = o.num("p2_watch_pct_min") { it.toDouble() } ?: thresholds.p2WatchPctMin,
                p2DaysSinceWatchMax = o.num("p2_days_since_watch_max") { it.toInt() } ?: thresholds.p2DaysSinceWatchMax,
                p3WatchPctMin = o.num("p3_watch_pct_min") { it.toDouble() } ?: thresholds.p3WatchPctMin,
                p3UnwatchedMax = o.num("p3_unwatched_max") { it.toInt() } ?: thresholds.p3UnwatchedMax,
                p3DaysSinceWatchMax = o.num("p3_days_since_watch_max") { it.toInt() } ?: thresholds.p3DaysSinceWatchMax,
                p4MinWatched = o.num("p4_min_watched") { it.toInt() } ?: thresholds.p4MinWatched,
                p5WhenNothingToDownload = (o["p5_when_nothing_to_download"] as? Boolean) ?: thresholds.p5WhenNothingToDownload,
                p3DormantReleaseWindowDays = o.num("p3_dormant_release_window_days") { it.toInt() } ?: thresholds.p3DormantReleaseWindowDays,
            )
        }
        (root["intervals"] as? Map<*, *>)?.let { o ->
            intervals = intervals.copy(
                reconcileMinutes = o.num("reconcile_minutes") { it.toInt() } ?: intervals.reconcileMinutes,
                backfillSweepHours = o.num("backfill_sweep_hours") { it.toInt() } ?: intervals.backfillSweepHours,
                cutoffSweepHours = o.num("cutoff_sweep_hours") { it.toInt() } ?: intervals.cutoffSweepHours,
                backfillMaxSearchesPerSweep = o.num("backfill_max_searches_per_sweep") { it.toInt() } ?: intervals.backfillMaxSearchesPerSweep,
                backfillDelayBetweenSearchesSeconds = o.num("backfill_delay_between_searches_seconds") { it.toInt() } ?: intervals.backfillDelayBetweenSearchesSeconds,
                cutoffMaxSearchesPerSweep = o.num("cutoff_max_searches_per_sweep") { it.toInt() } ?: intervals.cutoffMaxSearchesPerSweep,
                backfillP1P2MaxPerSweep = o.num("backfill_p1_p2_max_per_sweep") { it.toInt() } ?: intervals.backfillP1P2MaxPerSweep,
                backfillP1P2CooldownMinutes = o.num("backfill_p1_p2_cooldown_minutes") { it.toInt() } ?: intervals.backfillP1P2CooldownMinutes,
                backfillP1P2FollowupEpisodes = o.num("backfill_p1_p2_followup_episodes") { it.toInt() } ?: intervals.backfillP1P2FollowupEpisodes,
                p1FastEnabled = (o["p1_fast_enabled"] as? Boolean) ?: intervals.p1FastEnabled,
                p1FastSweepMinutes = o.num("p1_fast_sweep_minutes") { it.toInt() } ?: intervals.p1FastSweepMinutes,
                p1FastReleaseDelayMinutes = o.num("p1_fast_release_delay_minutes") { it.toInt() } ?: intervals.p1FastReleaseDelayMinutes,
                p1FastWindowHours = o.num("p1_fast_window_hours") { it.toInt() } ?: intervals.p1FastWindowHours,
                p1FastCooldownMinutes = o.num("p1_fast_cooldown_minutes") { it.toInt() } ?: intervals.p1FastCooldownMinutes,
                p1FastMaxPerSweep = o.num("p1_fast_max_per_sweep") { it.toInt() } ?: intervals.p1FastMaxPerSweep,
                p1StallMinutes = o.num("p1_stall_minutes") { it.toInt() } ?: intervals.p1StallMinutes,
                tdarrPauseMinutes = o.num("tdarr_pause_minutes") { it.toInt() } ?: intervals.tdarrPauseMinutes,
                sonarrWatchdogIntervalMinutes = o.num("sonarr_watchdog_interval_minutes") { it.toInt() } ?: intervals.sonarrWatchdogIntervalMinutes,
                sonarrWatchdogStallMinutes = o.num("sonarr_watchdog_stall_minutes") { it.toInt() } ?: intervals.sonarrWatchdogStallMinutes,
                sonarrWatchdogRestartGraceMinutes = o.num("sonarr_watchdog_grace_minutes") { it.toInt() } ?: intervals.sonarrWatchdogRestartGraceMinutes,
                sonarrWatchdogCooldownMinutes = o.num("sonarr_watchdog_cooldown_minutes") { it.toInt() } ?: intervals.sonarrWatchdogCooldownMinutes,
                plexWatchdogIntervalMinutes = o.num("plex_watchdog_interval_minutes") { it.toInt() } ?: intervals.plexWatchdogIntervalMinutes,
                plexWatchdogGraceMinutes = o.num("plex_watchdog_grace_minutes") { it.toInt() } ?: intervals.plexWatchdogGraceMinutes,
                plexWatchdogAnalyzeWaitMinutes = o.num("plex_watchdog_analyze_wait_minutes") { it.toInt() } ?: intervals.plexWatchdogAnalyzeWaitMinutes,
                plexWatchdogCooldownMinutes = o.num("plex_watchdog_cooldown_minutes") { it.toInt() } ?: intervals.plexWatchdogCooldownMinutes,
                plexWatchdogRecentItems = o.num("plex_watchdog_recent_items") { it.toInt() } ?: intervals.plexWatchdogRecentItems,
                qbitWatchdogIntervalMinutes = o.num("qbit_watchdog_interval_minutes") { it.toInt() } ?: intervals.qbitWatchdogIntervalMinutes,
                qbitWatchdogGraceMinutes = o.num("qbit_watchdog_grace_minutes") { it.toInt() } ?: intervals.qbitWatchdogGraceMinutes,
                qbitWatchdogCooldownMinutes = o.num("qbit_watchdog_cooldown_minutes") { it.toInt() } ?: intervals.qbitWatchdogCooldownMinutes,
                importBlockedResolverMinutes = o.num("import_blocked_resolver_minutes") { it.toInt() } ?: intervals.importBlockedResolverMinutes,
                searchCongestionThreshold = o.num("search_congestion_threshold") { it.toInt() } ?: intervals.searchCongestionThreshold,
                subExtractIntervalMinutes = o.num("sub_extract_interval_minutes") { it.toInt() } ?: intervals.subExtractIntervalMinutes,
                subLadderIntervalMinutes = o.num("sub_ladder_interval_minutes") { it.toInt() } ?: intervals.subLadderIntervalMinutes,
                subLadderMaxPerSweep = o.num("sub_ladder_max_per_sweep") { it.toInt() } ?: intervals.subLadderMaxPerSweep,
                subLadderMaxSeriesPerSweep = o.num("sub_ladder_max_series_per_sweep") { it.toInt() } ?: intervals.subLadderMaxSeriesPerSweep,
                subUpgradeIntervalMinutes = o.num("sub_upgrade_interval_minutes") { it.toInt() } ?: intervals.subUpgradeIntervalMinutes,
                subUpgradeMaxSearchesPerSweep = o.num("sub_upgrade_max_searches_per_sweep") { it.toInt() } ?: intervals.subUpgradeMaxSearchesPerSweep,
                subUpgradeMaxSeriesPerSweep = o.num("sub_upgrade_max_series_per_sweep") { it.toInt() } ?: intervals.subUpgradeMaxSeriesPerSweep,
                subUpgradeMaxProbesPerSweep = o.num("sub_upgrade_max_probes_per_sweep") { it.toInt() } ?: intervals.subUpgradeMaxProbesPerSweep,
                subHealIntervalMinutes = o.num("sub_heal_interval_minutes") { it.toInt() } ?: intervals.subHealIntervalMinutes,
            )
        }
        (root["cache"] as? Map<*, *>)?.let { o ->
            cache = cache.copy(priorityTtlMinutes = o.num("priority_ttl_minutes") { it.toInt() } ?: cache.priorityTtlMinutes)
        }
        (root["audit"] as? Map<*, *>)?.let { o ->
            audit = audit.copy(
                retentionDays = o.num("retention_days") { it.toInt() } ?: audit.retentionDays,
                webhookDedupeHours = o.num("webhook_dedupe_hours") { it.toInt() } ?: audit.webhookDedupeHours,
            )
        }
        (root["archive"] as? Map<*, *>)?.let { o ->
            archive = archive.copy(
                watchedEnabled = (o["watched_enabled"] as? Boolean) ?: archive.watchedEnabled,
                latestSeasonMaxEpisodes = o.num("latest_season_max_episodes") { it.toInt() } ?: archive.latestSeasonMaxEpisodes,
                intervalHours = o.num("interval_hours") { it.toInt() } ?: archive.intervalHours,
            )
        }
        (root["trakt_unmonitor"] as? Map<*, *>)?.let { o ->
            traktUnmonitor = traktUnmonitor.copy(
                enabled = (o["enabled"] as? Boolean) ?: traktUnmonitor.enabled,
                intervalHours = o.num("interval_hours") { it.toInt() } ?: traktUnmonitor.intervalHours,
                skipSpecials = (o["skip_specials"] as? Boolean) ?: traktUnmonitor.skipSpecials,
                protectTag = (o["protect_tag"] as? String) ?: traktUnmonitor.protectTag,
            )
        }
        (root["p5_ratchet"] as? Map<*, *>)?.let { o ->
            p5Ratchet = p5Ratchet.copy(
                enabled = (o["enabled"] as? Boolean) ?: p5Ratchet.enabled,
                searchCooldownHours = o.num("search_cooldown_hours") { it.toInt() } ?: p5Ratchet.searchCooldownHours,
                longCooldownHours = o.num("long_cooldown_hours") { it.toInt() } ?: p5Ratchet.longCooldownHours,
                escalationThreshold = o.num("escalation_threshold") { it.toInt() } ?: p5Ratchet.escalationThreshold,
                includeSpecials = (o["include_specials"] as? Boolean) ?: p5Ratchet.includeSpecials,
                bandwidthThresholdPct = o.num("bandwidth_threshold_pct") { it.toDouble() } ?: p5Ratchet.bandwidthThresholdPct,
            )
        }
        (root["new_arrival"] as? Map<*, *>)?.let { o ->
            newArrival = newArrival.copy(
                enabled = (o["enabled"] as? Boolean) ?: newArrival.enabled,
                maxAgeDays = o.num("max_age_days") { it.toInt() } ?: newArrival.maxAgeDays,
                suppressTag = (o["suppress_tag"] as? String) ?: newArrival.suppressTag,
                forceTag = (o["force_tag"] as? String) ?: newArrival.forceTag,
            )
        }
        (root["bandwidth"] as? Map<*, *>)?.let { o ->
            bandwidth = bandwidth.copy(
                maxMbps = o.num("max_mbps") { it.toInt() } ?: bandwidth.maxMbps,
                utilisationThresholdPct = o.num("utilisation_threshold_pct") { it.toDouble() } ?: bandwidth.utilisationThresholdPct,
                etaBufferMinutes = o.num("eta_buffer_minutes") { it.toInt() } ?: bandwidth.etaBufferMinutes,
                p1MinSpeedKbps = o.num("p1_min_speed_kbps") { it.toInt() } ?: bandwidth.p1MinSpeedKbps,
                peakHoursStart = o["peak_hours_start"] as? String ?: bandwidth.peakHoursStart,
                peakHoursEnd = o["peak_hours_end"] as? String ?: bandwidth.peakHoursEnd,
                peakHoursMaxMbps = o.num("peak_hours_max_mbps") { it.toInt() } ?: bandwidth.peakHoursMaxMbps,
                quietModeEnabled = (o["quiet_mode_enabled"] as? Boolean) ?: bandwidth.quietModeEnabled,
                quietModeMaxMbps = o.num("quiet_mode_max_mbps") { it.toInt() } ?: bandwidth.quietModeMaxMbps,
            )
        }
    }

    val dryRun = (env("DRY_RUN", "true") ?: "true").lowercase() !in setOf("false", "0", "no")
    val testMode = (env("TEST_MODE", "false") ?: "false").lowercase() in TRUTHY

    return Settings(
        sonarrUrl = envRequired("SONARR_URL"),
        sonarrApiKey = envRequired("SONARR_API_KEY"),
        tautulliUrl = envRequired("TAUTULLI_URL"),
        tautulliApiKey = envRequired("TAUTULLI_API_KEY"),
        qbitUrl = envRequired("QBIT_URL"),
        sabUrl = envRequired("SAB_URL"),
        sabApiKey = envRequired("SAB_API_KEY"),
        qbitUsername = env("QBIT_USERNAME"),
        qbitPassword = env("QBIT_PASSWORD"),
        plexUrl = env("PLEX_URL"),
        plexToken = env("PLEX_TOKEN"),
        tdarrUrl = env("TDARR_URL"),
        tdarrApiKey = env("TDARR_API_KEY"),
        tdarrPauseEnabled = (env("TDARR_PAUSE_ENABLED", "false") ?: "false").lowercase() in TRUTHY,
        subLadderEnabled = (env("SUB_LADDER_ENABLED", "false") ?: "false").lowercase() in TRUTHY,
        subLadderWhisperEnabled = (env("SUB_LADDER_WHISPER_ENABLED", "false") ?: "false").lowercase() in TRUTHY,
        subLadderWhisperMaxPriority = env("SUB_LADDER_WHISPER_MAX_PRIORITY", "2")?.toIntOrNull() ?: 2,
        subUpgradeEnabled = (env("SUB_UPGRADE_ENABLED", "false") ?: "false").lowercase() in TRUTHY,
        subHealEnabled = (env("SUB_HEAL_ENABLED", "false") ?: "false").lowercase() in TRUTHY,
        subHealReportOnly = (env("SUB_HEAL_REPORT_ONLY", "true") ?: "true").lowercase() in TRUTHY,
        deeplApiKey = env("DEEPL_API_KEY")?.takeIf { it.isNotBlank() },
        subUpgradeTargetTier = env("SUB_UPGRADE_TARGET_TIER", "EMBEDDED_ASS")?.trim()?.uppercase() ?: "EMBEDDED_ASS",
        bazarrUrl = env("BAZARR_URL", "http://bazarr:6767/bazarr") ?: "http://bazarr:6767/bazarr",
        bazarrApiKey = env("BAZARR_API_KEY")?.takeIf { it.isNotBlank() },
        whisperUrl = env("WHISPER_URL", "http://whisper:9000") ?: "http://whisper:9000",
        sonarrWatchdogEnabled = (env("SONARR_WATCHDOG_ENABLED", "false") ?: "false").lowercase() in TRUTHY,
        dockerProxyUrl = env("DOCKER_PROXY_URL")?.takeIf { it.isNotBlank() },
        sonarrContainerName = env("SONARR_CONTAINER_NAME", "sonarr") ?: "sonarr",
        plexWatchdogEnabled = (env("PLEX_WATCHDOG_ENABLED", "false") ?: "false").lowercase() in TRUTHY,
        plexContainerName = env("PLEX_CONTAINER_NAME", "plex") ?: "plex",
        qbitWatchdogEnabled = (env("QBIT_WATCHDOG_ENABLED", "false") ?: "false").lowercase() in TRUTHY,
        qbitWatchdogPauseSearches = (env("QBIT_WATCHDOG_PAUSE_SEARCHES", "true") ?: "true").lowercase() in TRUTHY,
        qbitContainerName = env("QBIT_CONTAINER_NAME", "qbittorrent") ?: "qbittorrent",
        vpnContainerName = env("VPN_CONTAINER_NAME", "vpn") ?: "vpn",
        gluetunControlUrl = env("GLUETUN_CONTROL_URL")?.takeIf { it.isNotBlank() },
        importBlockedResolverEnabled = (env("IMPORT_BLOCKED_RESOLVER_ENABLED", "false") ?: "false").lowercase() in TRUTHY,
        orphanReaperDedupeCopies = (env("ORPHAN_REAPER_DEDUPE_COPIES", "false") ?: "false").lowercase() in TRUTHY,
        cancelBackfillForPriority = (env("CANCEL_BACKFILL_FOR_PRIORITY", "true") ?: "true").lowercase() in TRUTHY,
        traktClientId = env("TRAKT_CLIENT_ID"),
        traktClientSecret = env("TRAKT_CLIENT_SECRET"),
        traktAccessToken = env("TRAKT_ACCESS_TOKEN"),
        traktRefreshToken = env("TRAKT_REFRESH_TOKEN"),
        traktTokenExpiresAt = env("TRAKT_TOKEN_EXPIRES_AT"),
        traktTokenIssuedAt = env("TRAKT_TOKEN_ISSUED_AT"),
        dryRun = dryRun,
        logLevel = env("LOG_LEVEL", "INFO") ?: "INFO",
        testMode = testMode,
        apiKey = env("API_KEY"),
        uiOrigin = env("UI_ORIGIN"),
        configPath = configPath,
        priorityThresholds = thresholds,
        intervals = intervals,
        cache = cache,
        audit = audit,
        bandwidth = bandwidth,
        archive = archive,
        traktUnmonitor = traktUnmonitor,
        p5Ratchet = p5Ratchet,
        newArrival = newArrival,
        subExtractEnabled = (env("SUB_EXTRACT_ENABLED", "false") ?: "false").lowercase() in TRUTHY,
        subExtractPaths = env("SUB_EXTRACT_PATHS")
            ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
            ?: listOf("/storage/media/video/anime"),
        subExtractLangs = env("SUB_EXTRACT_LANGS")
            ?.split(",")?.map { it.trim().lowercase() }?.filter { it.isNotEmpty() }
            ?: listOf("en", "fr"),
        subExtractMaxPerRun = env("SUB_EXTRACT_MAX_PER_RUN")?.toIntOrNull() ?: 25,
        subExtractReplaceCorrupt = (env("SUB_EXTRACT_REPLACE_CORRUPT", "false") ?: "false").lowercase() in TRUTHY,
    )
}
