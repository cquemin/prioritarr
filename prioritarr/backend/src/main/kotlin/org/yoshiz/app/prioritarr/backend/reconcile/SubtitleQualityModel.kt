package org.yoshiz.app.prioritarr.backend.reconcile

import java.time.Duration

/**
 * English subtitle quality of one episode file, worst first.
 *
 * Sonarr has no notion of subtitles, so to it an Amazon WEB-DL with
 * Japanese audio and no English track is exactly as good as the
 * Crunchyroll multi-sub release of the same episode: both are
 * WEBDL-1080p, and it never upgrades. prioritarr treats the subtitle
 * as part of the quality and keeps looking until the episode reaches
 * [SubtitleUpgradeConfig.targetTier].
 *
 * Order (user decisions, 2026-12-20): whisper-generated < forced/signs
 * only < translated from the Japanese text track < full embedded ASS < SRT. An `.en.srt` a Bazarr provider
 * delivered counts as [SRT].
 */
enum class SubtitleTier {
    /** No English subtitle at all. */
    NONE,

    /** An `.en.srt` Whisper generated from the audio. */
    GENERATED,

    /** Only a forced / signs / songs English track: on-screen text, no dialogue. */
    FORCED,

    /** The release's Japanese text track machine-translated (DeepL), original timings kept. */
    TRANSLATED,

    /** A full English dialogue track embedded as ASS/SSA. */
    EMBEDDED_ASS,

    /** A full English dialogue track embedded as SRT-like text, or a provider `.en.srt`. */
    SRT,
    ;

    companion object {
        fun parse(s: String?): SubtitleTier? = entries.firstOrNull { it.name.equals(s?.trim(), ignoreCase = true) }
    }
}

/** Plain-text subtitle codecs: SRT-grade, no styling to lose. */
val SRT_LIKE_CODECS = setOf("subrip", "srt", "mov_text", "webvtt", "text")

/** Styled text codecs. */
val ASS_LIKE_CODECS = setOf("ass", "ssa")

/**
 * What sits next to the video on disk, as far as tiering cares.
 *
 * @param plausibleEnglishSidecar a `<base>.en.srt` (or `.en.hi.srt` /
 *   bare `.srt`) passing [isPlausibleSubtitle].
 * @param sidecarFromWhisper the ladder's last rung for this episode was
 *   Whisper, so that sidecar is machine-generated.
 * @param forcedSidecar a `<base>.en.forced.srt` exists.
 */
data class SidecarEvidence(
    val plausibleEnglishSidecar: Boolean,
    val sidecarFromWhisper: Boolean = false,
    val forcedSidecar: Boolean = false,
    /** The ladder's last rung was R2T_TRANSLATE: the sidecar is a translation of the Japanese track. */
    val sidecarTranslated: Boolean = false,
)

/**
 * The best English subtitle this file can offer.
 *
 * Embedded tracks are judged by what the release itself carries; a
 * sidecar the ladder extracted from one of them adds nothing, so it is
 * the track that decides. Image subtitles (PGS, VobSub) are ignored:
 * Plex has to burn them in, which is the transcode this whole pipeline
 * exists to avoid.
 */
fun subtitleTier(streams: List<SubStream>, sidecars: SidecarEvidence): SubtitleTier {
    val english = streams.filter {
        streamMatchesLang(it, "en") && it.codecName.lowercase() in SubtitleExtractor.TEXT_CODECS
    }
    val full = english.filterNot { isSignsSongs(it.title) || isForcedTrack(it) }
    return when {
        full.any { it.codecName.lowercase() in SRT_LIKE_CODECS } -> SubtitleTier.SRT
        full.any { it.codecName.lowercase() in ASS_LIKE_CODECS } -> SubtitleTier.EMBEDDED_ASS
        sidecars.plausibleEnglishSidecar && !sidecars.sidecarFromWhisper && !sidecars.sidecarTranslated -> SubtitleTier.SRT
        sidecars.plausibleEnglishSidecar && sidecars.sidecarTranslated -> SubtitleTier.TRANSLATED
        english.isNotEmpty() || sidecars.forcedSidecar -> SubtitleTier.FORCED
        sidecars.plausibleEnglishSidecar -> SubtitleTier.GENERATED
        else -> SubtitleTier.NONE
    }
}

/** One release from Sonarr's interactive search, reduced to what selection needs. */
data class ReleaseOption(
    val guid: String,
    val indexerId: Long,
    val title: String,
    val resolution: Int,
    val qualityWeight: Int = 0,
    val customFormatScore: Int = 0,
    /** Null for usenet. */
    val seeders: Int? = null,
    val languages: List<String> = emptyList(),
    val rejections: List<String> = emptyList(),
)

/** How confident a release title is that the release carries full English subtitles. */
enum class SubtitleSignal { NONE, LIKELY, EXPLICIT }

private val EXPLICIT_SUBS = Regex(
    """\b(multi ?subs?|msubs?|multisubs?|eng(lish)? ?subs?|eng(lish)? ?subbed|subbed)\b""",
)

/**
 * Sources and groups whose releases carry the English Crunchyroll /
 * HIDIVE / Bilibili tracks. ADN is deliberately absent: it is French.
 */
private val LIKELY_SUBS = Regex(
    """\b(cr|crunchyroll|hidive|hidi|b ?global|bili(bili)?|subsplease|erai raws|varyg|horriblesubs|ember|asw)\b""",
)

/**
 * Anything that says "not the English subtitle you want": French or
 * other-language subs, an English dub, burned-in subs, or a raw.
 * Checked before the positive signals, so "CR ... VOSTFR" is out.
 */
private val DISQUALIFYING = Regex(
    """\b(vostfr|subfrench|french|legendado|legendas|subita|vosti|dub|dubbed|dual ?audio|hard ?subs?|hardsubbed|raws?|japanese subs?|jpn? subs?|pl)\b""",
)

/** Lower-case, separators to spaces, so `Multi-Subs` and `Multi.Subs` read the same. */
fun normalizeReleaseTitle(title: String): String =
    title.lowercase().replace(Regex("""[._\-\[\]()]+"""), " ").replace(Regex("""\s+"""), " ").trim()

fun subtitleSignal(title: String): SubtitleSignal {
    // "Erai-raws" is a subbing group, not a raw: take it out before the
    // raw check, then let it count as a positive signal.
    val t = normalizeReleaseTitle(title)
    if (DISQUALIFYING.containsMatchIn(t.replace("erai raws", "erai"))) return SubtitleSignal.NONE
    if (EXPLICIT_SUBS.containsMatchIn(t)) return SubtitleSignal.EXPLICIT
    if (LIKELY_SUBS.containsMatchIn(t)) return SubtitleSignal.LIKELY
    return SubtitleSignal.NONE
}

/**
 * Rejections that only say "Sonarr already has this quality". Those are
 * exactly what a subtitle upgrade has to override; anything else
 * (blocklisted, wrong episode, size, unknown series) disqualifies.
 */
fun isQualityOnlyRejection(r: String): Boolean {
    val l = r.lowercase()
    return "cutoff" in l || "upgrade" in l
}

/**
 * Pick the release to grab for a subtitle upgrade, or null.
 *
 * Only releases whose title signals English subtitles, at the same or a
 * higher resolution as the current file, with audio that is Japanese
 * (or unparsed), alive on the tracker, and not already tried. Explicit
 * "Multi-Subs" beats a source-only hint like "CR WEB-DL"; then Sonarr's
 * own custom-format score and quality weight decide, then seeders.
 */
fun pickUpgradeRelease(
    releases: List<ReleaseOption>,
    currentResolution: Int,
    tried: Set<String>,
): ReleaseOption? = releases
    .asSequence()
    .filter { it.resolution >= currentResolution }
    .filter { it.rejections.all(::isQualityOnlyRejection) }
    .filter { it.seeders == null || it.seeders > 0 }
    .filter { r -> r.languages.isEmpty() || r.languages.any { it.equals("Japanese", true) || it.equals("Unknown", true) } }
    .filter { normalizeReleaseTitle(it.title) !in tried }
    .map { it to subtitleSignal(it.title) }
    .filter { it.second != SubtitleSignal.NONE }
    .sortedWith(
        compareByDescending<Pair<ReleaseOption, SubtitleSignal>> { it.second.ordinal }
            .thenByDescending { it.first.customFormatScore }
            .thenByDescending { it.first.qualityWeight }
            .thenByDescending { it.first.seeders ?: Int.MAX_VALUE },
    )
    .firstOrNull()?.first

/**
 * Wait before the next search after one that found nothing to grab, or
 * a grab that did not improve the tier. Short at first, because the
 * subtitled release of a new episode usually appears within hours of
 * the raw one, then backing off to monthly for back-catalogue.
 */
fun upgradeBackoff(attempts: Int): Duration = when {
    attempts <= 1 -> Duration.ofHours(2)
    attempts == 2 -> Duration.ofHours(6)
    attempts == 3 -> Duration.ofDays(1)
    attempts == 4 -> Duration.ofDays(3)
    attempts == 5 -> Duration.ofDays(7)
    else -> Duration.ofDays(28)
}

/** Where an episode's subtitle upgrade stands. */
enum class UpgradeStatus {
    /** Below target, waiting for its next search. */
    WAITING,

    /** A release was grabbed; waiting for it to download and import. */
    PENDING,

    /** At or above the target tier. */
    AT_TARGET,

    /** Out of scope: the series is not Japanese-language. */
    NOT_APPLICABLE,
}
