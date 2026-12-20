package org.yoshiz.app.prioritarr.backend.reconcile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SubtitleQualityModelTest {
    private fun s(i: Int, codec: String, lang: String?, title: String? = null, forced: Boolean = false) =
        SubStream(index = i, codecName = codec, language = lang, title = title, forced = forced)

    private val noSidecar = SidecarEvidence(plausibleEnglishSidecar = false)

    // ---- tiers ----

    @Test fun no_english_anywhere_is_none() =
        assertEquals(SubtitleTier.NONE, subtitleTier(listOf(s(0, "subrip", "jpn"), s(1, "subrip", "jpn")), noSidecar))

    @Test fun whisper_sidecar_is_generated() =
        assertEquals(SubtitleTier.GENERATED, subtitleTier(emptyList(), SidecarEvidence(true, sidecarFromWhisper = true)))

    @Test fun forced_only_beats_whisper() = assertEquals(
        SubtitleTier.FORCED,
        subtitleTier(listOf(s(0, "ass", "eng", "English (Forced)", forced = true)), SidecarEvidence(true, sidecarFromWhisper = true)),
    )

    @Test fun signs_track_alone_is_forced() =
        assertEquals(SubtitleTier.FORCED, subtitleTier(listOf(s(0, "ass", "eng", "Signs & Songs")), noSidecar))

    @Test fun forced_sidecar_alone_is_forced() =
        assertEquals(SubtitleTier.FORCED, subtitleTier(emptyList(), SidecarEvidence(false, forcedSidecar = true)))

    @Test fun translated_sidecar_ranks_above_forced_below_ass() {
        val forcedTrack = listOf(s(0, "ass", "eng", "English (Forced)", forced = true))
        assertEquals(SubtitleTier.TRANSLATED, subtitleTier(forcedTrack, SidecarEvidence(true, sidecarTranslated = true)))
        assertTrue(SubtitleTier.TRANSLATED > SubtitleTier.FORCED && SubtitleTier.TRANSLATED < SubtitleTier.EMBEDDED_ASS)
    }

    @Test fun crunchyroll_ass_is_embedded_ass() = assertEquals(
        SubtitleTier.EMBEDDED_ASS,
        subtitleTier(
            listOf(s(0, "ass", "eng", "English (Forced)", forced = true), s(1, "ass", "eng", "English"), s(2, "ass", "fre")),
            SidecarEvidence(true),
        ),
    )

    @Test fun embedded_subrip_is_srt() =
        assertEquals(SubtitleTier.SRT, subtitleTier(listOf(s(0, "subrip", "eng")), noSidecar))

    @Test fun provider_sidecar_counts_as_srt() =
        assertEquals(SubtitleTier.SRT, subtitleTier(listOf(s(0, "subrip", "jpn")), SidecarEvidence(true)))

    @Test fun image_subtitles_do_not_count() =
        assertEquals(SubtitleTier.NONE, subtitleTier(listOf(s(0, "hdmv_pgs_subtitle", "eng")), noSidecar))

    // ---- release title signals (real titles, Beerus S01E09 search 2026-12-20) ----

    @Test fun explicit_multisubs() {
        assertEquals(SubtitleSignal.EXPLICIT, subtitleSignal("[ToonsHub] Dragon Ball Super Beerus S01E09 1080p CR WEB-DL AAC2.0 H.264 (Multi-Subs)"))
        assertEquals(SubtitleSignal.EXPLICIT, subtitleSignal("Dragon Ball Super Beerus S01E09 1080p iQ WEB DL JPN AAC2 0 H 264 MSubs ToonsHub"))
        assertEquals(SubtitleSignal.EXPLICIT, subtitleSignal("[Erai-raws] Dragon Ball Super: Beerus - 08 [1080p CR WEB-DL AVC AAC][MultiSub][D3B06F06]"))
    }

    @Test fun likely_from_source_or_group() {
        assertEquals(SubtitleSignal.LIKELY, subtitleSignal("Dragon Ball Super Beerus S01E09 1080p CR WEB-DL AAC2.0 H.264-VARYG"))
        assertEquals(SubtitleSignal.LIKELY, subtitleSignal("[SubsPlease] Some Show - 09 (1080p) [ABCD1234].mkv"))
    }

    @Test fun disqualified_titles() {
        for (t in listOf(
            "[ToonsHub] Dragon Ball Super Beerus S01E09 1080p AMZN WEB-DL DDP2.0 H.264 (Japanese Sub)",
            "Dragon Ball Super Beerus S01E09 SUBFRENCH 1080p CR WEB-DL AAC2.0 H.264-Tsundere-Raws (VOSTFR)",
            "Dragon.Ball.Super.Beerus.S01E09.1080p.WEB-DL.LEGENDADO.2.0",
            "Dragon.Ball.Super.Beerus.2026.S01E09.PL.Ai.1080p.WEB-DL.AAC2.0.H.264-XuploaD",
            "Show S01E09 1080p CR WEB-DL Dual Audio Multi-Subs",
            "Show S01E09 1080p CR WEB-DL HardSub",
            "Dragon Ball Super Beerus S01E09 SUBFRENCH 1080p ADN WEB-DL AAC2.0 x264-Tsundere-Raws (VOSTFR, MULTI)",
            "Dragon Ball Super Beerus S01E09 1080p AMZN WEB DL JPN DDP2 0 H 264 ToonsHub",
        )) assertEquals(SubtitleSignal.NONE, subtitleSignal(t), t)
    }

    // ---- release selection ----

    private fun r(title: String, res: Int = 1080, cf: Int = 0, w: Int = 0, seeders: Int? = 50,
                  langs: List<String> = listOf("Japanese"), rej: List<String> = listOf("Existing file meets cutoff: SDTV")) =
        ReleaseOption(guid = title, indexerId = 1, title = title, resolution = res, qualityWeight = w,
            customFormatScore = cf, seeders = seeders, languages = langs, rejections = rej)

    @Test fun picks_explicit_over_likely_over_more_seeders() {
        val pick = pickUpgradeRelease(
            listOf(r("Show S01E09 1080p CR WEB-DL-VARYG", seeders = 500), r("Show S01E09 1080p CR WEB-DL (Multi-Subs)", seeders = 20)),
            currentResolution = 1080, tried = emptySet(),
        )
        assertEquals("Show S01E09 1080p CR WEB-DL (Multi-Subs)", pick?.title)
    }

    @Test fun never_downgrades_resolution() =
        assertNull(pickUpgradeRelease(listOf(r("Show S01E09 720p CR WEB-DL (Multi-Subs)", res = 720)), 1080, emptySet()))

    @Test fun real_rejections_disqualify() =
        assertNull(pickUpgradeRelease(listOf(r("Show S01E09 CR (Multi-Subs)", rej = listOf("Release is blocklisted"))), 1080, emptySet()))

    @Test fun dead_torrents_and_foreign_audio_skipped() {
        assertNull(pickUpgradeRelease(listOf(r("Show S01E09 CR (Multi-Subs)", seeders = 0)), 1080, emptySet()))
        assertNull(pickUpgradeRelease(listOf(r("Show S01E09 CR (Multi-Subs)", langs = listOf("Polish"))), 1080, emptySet()))
    }

    @Test fun tried_titles_are_skipped() {
        val t = "Show S01E09 1080p CR WEB-DL (Multi-Subs)"
        assertNull(pickUpgradeRelease(listOf(r(t)), 1080, setOf(normalizeReleaseTitle(t))))
    }

    @Test fun backoff_grows_then_caps() {
        assertEquals(2, upgradeBackoff(1).toHours())
        assertEquals(28, upgradeBackoff(9).toDays())
    }
}
