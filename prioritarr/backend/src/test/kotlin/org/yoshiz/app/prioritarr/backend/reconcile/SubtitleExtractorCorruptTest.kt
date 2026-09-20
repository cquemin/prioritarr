package org.yoshiz.app.prioritarr.backend.reconcile

import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

class SubtitleExtractorCorruptTest {
    private fun dirWith(vararg names: String): Path {
        val dir = Files.createTempDirectory("sub-corrupt")
        names.forEach { Files.writeString(dir.resolve(it), "x") }
        return dir
    }

    @Test fun corrupt_container_is_counted_separately_and_handed_off_not_an_error() = runTest {
        val dir = dirWith("Fate+Zero - S01E11.mkv")
        val reported = mutableListOf<Path>()
        val extractor = SubtitleExtractor(
            paths = { listOf(dir.toString()) },
            langs = { listOf("en") },
            maxPerRun = { 10 },
            probe = { f -> throw FfmpegProbeException("ffprobe exit 1 for $f", corrupt = true) },
            extract = { _, _, _ -> error("must not extract from a corrupt file") },
            onCorrupt = { reported.add(it) },
        )
        val report = extractor.sweep()
        assertEquals(1, report.corrupt)
        assertEquals(0, report.errors)
        assertEquals(listOf("Fate+Zero - S01E11.mkv"), reported.map { it.fileName.toString() })
    }

    @Test fun known_corrupt_files_are_not_probed_again() = runTest {
        val dir = dirWith("a.mkv", "b.mkv")
        var probes = 0
        val extractor = SubtitleExtractor(
            paths = { listOf(dir.toString()) },
            langs = { listOf("en") },
            maxPerRun = { 10 },
            probe = { probes++; emptyList() },
            extract = { _, _, _ -> false },
            knownCorrupt = { it.fileName.toString() == "a.mkv" },
        )
        val report = extractor.sweep()
        assertEquals(1, probes)
        assertEquals(1, report.corrupt)
    }

    @Test fun transient_probe_failures_stay_errors() = runTest {
        val dir = dirWith("a.mkv")
        var handed = 0
        val extractor = SubtitleExtractor(
            paths = { listOf(dir.toString()) },
            langs = { listOf("en") },
            maxPerRun = { 10 },
            probe = { f -> throw FfmpegProbeException("ffprobe launch failed for $f") },
            extract = { _, _, _ -> false },
            onCorrupt = { handed++ },
        )
        val report = extractor.sweep()
        assertEquals(1, report.errors)
        assertEquals(0, report.corrupt)
        assertEquals(0, handed)
    }
}
