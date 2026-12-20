package org.yoshiz.app.prioritarr.backend.reconcile

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SrtTranslationTest {
    private val ja = "\uFEFF1\r\n00:00:01,000 --> 00:00:02,500\r\nこんにちは\r\n\r\n2\r\n00:00:03,000 --> 00:00:04,000\r\n行くぞ\r\n悟空\r\n\r\n3\r\n00:00:05,000 --> 00:00:06,000\r\n\r\n"

    @Test fun timings_are_kept_exactly_and_cues_renumbered() = runBlocking {
        val out = translateSrt(ja, batchSize = 1) { texts -> texts.map { "EN(${it.replace("\n", "|")})" } }!!
        assertEquals(
            "1\n00:00:01,000 --> 00:00:02,500\nEN(こんにちは)\n\n2\n00:00:03,000 --> 00:00:04,000\nEN(行くぞ|悟空)\n",
            out,
        )
    }

    @Test fun any_failed_batch_fails_the_file() = runBlocking {
        var n = 0
        assertNull(translateSrt(ja, batchSize = 1) { t -> if (n++ == 0) t else null })
        assertNull(translateSrt(ja) { listOf("only one") })
    }

    @Test fun billable_chars_count_text_only() = assertEquals(11L, billableChars(ja))
}
