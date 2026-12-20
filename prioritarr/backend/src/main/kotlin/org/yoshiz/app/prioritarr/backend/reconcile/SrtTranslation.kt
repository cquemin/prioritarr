package org.yoshiz.app.prioritarr.backend.reconcile

/** One SRT cue. [timing] is the `00:01:02,345 --> 00:01:04,000` line, kept verbatim. */
data class SrtCue(val timing: String, val text: String)

/**
 * Parse SRT into cues. Cue numbers are dropped (they are rewritten on
 * output); blocks without a `-->` line are skipped.
 */
fun parseSrt(content: String): List<SrtCue> =
    content.replace("\r\n", "\n").replace('\r', '\n').trimStart('\uFEFF')
        .split(Regex("""\n\s*\n"""))
        .mapNotNull { block ->
            val lines = block.trim('\n').lines()
            val t = lines.indexOfFirst { "-->" in it }
            if (t < 0) null else SrtCue(lines[t].trim(), lines.drop(t + 1).joinToString("\n").trim())
        }
        .filter { it.text.isNotBlank() }

fun writeSrt(cues: List<SrtCue>): String =
    cues.mapIndexed { i, c -> "${i + 1}\n${c.timing}\n${c.text}\n" }.joinToString("\n")

/**
 * Translate a subtitle's text while keeping every cue's timing line
 * byte-for-byte. That is the whole point of translating the release's
 * own Japanese track rather than running Whisper on the audio: the
 * Japanese track is already timed to the video, so the English one is
 * too.
 *
 * [translate] receives batches of at most [batchSize] cue texts and must
 * return the same number of translations in order, or null on failure,
 * which aborts the whole file (a half-translated subtitle is worse than
 * none).
 */
suspend fun translateSrt(
    content: String,
    batchSize: Int = 50,
    translate: suspend (List<String>) -> List<String>?,
): String? {
    val cues = parseSrt(content)
    if (cues.isEmpty()) return null
    val out = ArrayList<SrtCue>(cues.size)
    for (chunk in cues.chunked(batchSize)) {
        val translated = translate(chunk.map { it.text }) ?: return null
        if (translated.size != chunk.size) return null
        chunk.zip(translated).forEach { (cue, en) -> out += cue.copy(text = en.trim()) }
    }
    return writeSrt(out)
}

/** Characters DeepL bills for this subtitle: the cue texts only. */
fun billableChars(content: String): Long = parseSrt(content).sumOf { it.text.length.toLong() }
