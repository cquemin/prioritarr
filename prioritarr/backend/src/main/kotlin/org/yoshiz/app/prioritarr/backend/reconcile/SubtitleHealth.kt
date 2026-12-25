package org.yoshiz.app.prioritarr.backend.reconcile

/** What the bytes of an `.srt` sidecar turn out to be. */
enum class SubtitleHealth {
    OK,
    /** Zero bytes, or only whitespace. */
    EMPTY,
    /** Runs of NUL bytes where text should be: a write that never reached the disk. */
    BLANKED,
    /** Not text at all. */
    SCRAMBLED,
    /** Readable text without a single cue. */
    NO_CUES,
    /** A sound ASS script under an `.srt` name. */
    WRONG_TYPE,
    /** Sound, but fewer than [MIN_PLAUSIBLE_CUES] cues. May be legitimate. */
    SHORT,
    ;

    val damaged: Boolean get() = this == EMPTY || this == BLANKED || this == SCRAMBLED || this == NO_CUES
}

/** Above this share of NUL or control bytes a file is not subtitle text. */
private const val MAX_JUNK_SHARE = 0.01

/** A single run this long is damage even when it is a tiny share of a big file. */
private const val NUL_RUN = 64

/**
 * Judge a sidecar by its content.
 *
 * Bytes are read as Latin-1 unless a UTF-16 layout is detected: every byte
 * maps to a character, so legacy encodings (Windows-1252 is common for
 * French) are never mistaken for damage. UTF-16 has to be recognised first,
 * because half of its bytes are legitimately NUL.
 */
fun inspectSubtitle(bytes: ByteArray): SubtitleHealth {
    if (bytes.isEmpty()) return SubtitleHealth.EMPTY
    val text = decodeUtf16(bytes) ?: run {
        val nuls = bytes.count { it == 0.toByte() }
        if (nuls > bytes.size * MAX_JUNK_SHARE || longestNulRun(bytes) >= NUL_RUN) {
            // Random data has NULs too (1 in 256), which stays under the share.
            return SubtitleHealth.BLANKED
        }
        String(bytes, Charsets.ISO_8859_1)
    }
    if (text.isBlank()) return SubtitleHealth.EMPTY
    val control = text.count { it < ' ' && it != '\n' && it != '\r' && it != '\t' && it != '\u000C' }
    if (control > text.length * MAX_JUNK_SHARE) return SubtitleHealth.SCRAMBLED
    if ("-->" !in text) {
        return if ("[Script Info]" in text && "Dialogue:" in text) SubtitleHealth.WRONG_TYPE else SubtitleHealth.NO_CUES
    }
    return if (isPlausibleSubtitle(text)) SubtitleHealth.OK else SubtitleHealth.SHORT
}

private fun decodeUtf16(b: ByteArray): String? {
    if (b.size < 4) return null
    val b0 = b[0].toInt() and 0xFF
    val b1 = b[1].toInt() and 0xFF
    if ((b0 == 0xFF && b1 == 0xFE) || (b0 == 0xFE && b1 == 0xFF)) return String(b, Charsets.UTF_16)
    // No byte-order mark: believe it only if a cue arrow decodes.
    for (cs in listOf(Charsets.UTF_16LE, Charsets.UTF_16BE)) {
        val head = String(b, 0, minOf(b.size, 4096) and 1.inv(), cs)
        if ("-->" in head && '\u0000' !in head) return String(b, cs)
    }
    return null
}

private fun longestNulRun(b: ByteArray): Int {
    var best = 0
    var run = 0
    for (x in b) {
        if (x == 0.toByte()) { if (++run > best) best = run } else run = 0
    }
    return best
}
