package org.yoshiz.app.prioritarr.backend.reconcile

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

internal fun srt(cues: Int, line: String = "Préparez-vous"): String = (1..cues).joinToString("\n") {
    "$it\n00:%02d:%02d,000 --> 00:%02d:%02d,900\n$line $it\n".format(it / 60, it % 60, it / 60, it % 60)
}

class SubtitleHealthTest {
    @Test fun sound_files_in_common_encodings_are_ok() {
        assertEquals(SubtitleHealth.OK, inspectSubtitle(srt(40).toByteArray()))
        assertEquals(SubtitleHealth.OK, inspectSubtitle(srt(40).toByteArray(charset("windows-1252"))))
        assertEquals(SubtitleHealth.OK, inspectSubtitle(srt(40).toByteArray(Charsets.UTF_16)))
        assertEquals(SubtitleHealth.OK, inspectSubtitle(srt(40).toByteArray(Charsets.UTF_16LE)))
    }

    @Test fun empty_and_whitespace_are_empty() {
        assertEquals(SubtitleHealth.EMPTY, inspectSubtitle(ByteArray(0)))
        assertEquals(SubtitleHealth.EMPTY, inspectSubtitle(" \r\n\n".toByteArray()))
    }

    @Test fun nul_filled_files_are_blanked_wholly_or_partly() {
        val good = srt(200).toByteArray()
        assertEquals(SubtitleHealth.BLANKED, inspectSubtitle(ByteArray(27_000)))
        assertEquals(SubtitleHealth.BLANKED, inspectSubtitle(ByteArray(4096) + good))
        assertEquals(SubtitleHealth.BLANKED, inspectSubtitle(good + ByteArray(4096)))
    }

    @Test fun short_nul_run_at_the_end_of_a_big_file_is_still_found() {
        assertEquals(SubtitleHealth.BLANKED, inspectSubtitle(srt(3000).toByteArray() + ByteArray(100)))
    }

    @Test fun a_stray_nul_is_tolerated() {
        assertEquals(SubtitleHealth.OK, inspectSubtitle(srt(100).toByteArray() + ByteArray(1)))
    }

    @Test fun random_bytes_are_scrambled_and_plain_text_has_no_cues() {
        assertEquals(SubtitleHealth.SCRAMBLED, inspectSubtitle(Random(7).nextBytes(50_000)))
        assertEquals(SubtitleHealth.NO_CUES, inspectSubtitle("<html>404 not found</html>".toByteArray()))
    }

    @Test fun ass_named_srt_is_wrong_type_not_damage() {
        val h = inspectSubtitle("[Script Info]\nTitle: x\n[Events]\nDialogue: 0,0:00:01.00,0:00:02.00,D,,0,0,0,,Hi".toByteArray())
        assertEquals(SubtitleHealth.WRONG_TYPE, h)
        assertEquals(false, h.damaged)
    }

    @Test fun a_title_card_is_short_not_damaged() {
        val h = inspectSubtitle(srt(1).toByteArray())
        assertEquals(SubtitleHealth.SHORT, h)
        assertEquals(false, h.damaged)
    }
}
