package org.yoshiz.app.prioritarr.backend.reconcile

import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile

/**
 * One-off library repair: for every video under the given roots that
 * already has a `<base>.en.srt`, make that sidecar the video's own
 * embedded English dialogue track ([SubtitleExtractor.replaceWithEmbedded]).
 *
 * The ladder does the same thing going forward, but at 5 episodes per
 * 30-minute sweep it would take weeks to reach the existing library.
 * This touches no Sonarr/Bazarr API and no database; the ladder later
 * sees the result as UNCHANGED and marks those episodes as its own.
 *
 * Run inside the container:
 *   java -cp /app/prioritarr.jar \
 *     org.yoshiz.app.prioritarr.backend.reconcile.EmbeddedRepairCliKt [--dry-run] <root>...
 */
fun main(args: Array<String>) = runBlocking {
    val dryRun = "--dry-run" in args
    val roots = args.filterNot { it.startsWith("--") }.map { Paths.get(it) }
    require(roots.isNotEmpty()) { "usage: [--dry-run] <root>..." }

    val extractor = SubtitleExtractor(
        paths = { roots.map { it.toString() } },
        langs = { listOf("en") },
        maxPerRun = { Int.MAX_VALUE },
        probe = FfmpegSubtitleIo::probe,
        extract = FfmpegSubtitleIo::extract,
    )
    val counts = sortedMapOf<String, Int>()
    for (root in roots) {
        val videos = Files.walk(root).use { s ->
            s.filter { it.isRegularFile() && it.extension.lowercase() in SubtitleExtractor.VIDEO_EXTS }
                .sorted().toList()
        }
        for (video in videos) {
            val base = video.fileName.toString().substringBeforeLast('.')
            if (!Files.exists(video.resolveSibling("$base.en.srt"))) continue
            val result = if (dryRun) dryRunCheck(video) else
                runCatching { extractor.replaceWithEmbedded(video, "en").name }.getOrElse { "ERROR" }
            counts.merge(result, 1, Int::plus)
            if (result != EmbeddedReplace.NO_TRACK.name && result != EmbeddedReplace.UNCHANGED.name) {
                println("$result\t$video")
            }
        }
    }
    println("summary: $counts")
}

/** What the real run would do, without writing anything. */
private suspend fun dryRunCheck(video: Path): String = runCatching {
    val full = FfmpegSubtitleIo.probe(video).filter {
        it.codecName.lowercase() in SubtitleExtractor.TEXT_CODECS &&
            (it.language?.lowercase() in setOf("en", "eng", "english")) &&
            it.title?.lowercase()?.let { t -> "sign" in t || "song" in t } != true &&
            !isForcedTrack(it)
    }
    if (full.isEmpty()) EmbeddedReplace.NO_TRACK.name else "WOULD_REPLACE"
}.getOrElse { "ERROR" }
