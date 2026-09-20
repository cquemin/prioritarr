package org.yoshiz.app.prioritarr.backend.reconcile

/**
 * A top-level download folder considered by [planRedundantCopies].
 *
 * @param active still in use: in qBittorrent, SAB's queue, or the output
 *        folder of an item in Sonarr's queue.
 */
data class CopyCandidate(
    val name: String,
    val sizeBytes: Long,
    val modifiedMillis: Long,
    val active: Boolean,
)

/** SAB appends `.1`, `.2`, … when a job's folder already exists. */
private val SAB_COPY_SUFFIX = Regex("""\.\d{1,3}$""")

fun baseCopyName(name: String): String = name.replace(SAB_COPY_SUFFIX, "")

/**
 * Names of folders that are redundant copies of the same release.
 *
 * SABnzbd never overwrites: re-downloading a release whose folder exists
 * creates `<name>.1`, `<name>.2`, … Observed 2026-09-13 in
 * /storage/usenet/complete/series: 20 releases with 7–34 copies each
 * (Rage of Bahamut Genesis, Cells at Work, Given, Beastars, 86) — ~800 GB of
 * identical bytes left behind by re-grab loops.
 *
 * Per group of names sharing a [baseCopyName] (2+ members):
 *  - keep every [CopyCandidate.active] copy; if none is active keep the newest;
 *  - delete the other copies, but only those within 1% of a kept copy's size,
 *    so two genuinely different releases whose names merely collide after
 *    stripping a numeric suffix are never touched.
 * At least one copy of every release always survives.
 */
fun planRedundantCopies(candidates: List<CopyCandidate>): List<String> =
    candidates
        .groupBy { baseCopyName(it.name) }
        .values
        .filter { it.size > 1 }
        .flatMap { group ->
            val kept = group.filter { it.active }.ifEmpty { listOf(group.maxBy { it.modifiedMillis }) }
            group
                .filter { c -> c !in kept && !c.active }
                .filter { c -> kept.any { k -> sameSize(c.sizeBytes, k.sizeBytes) } }
                .map { it.name }
        }

private fun sameSize(a: Long, b: Long): Boolean {
    if (a <= 0L || b <= 0L) return false
    val diff = kotlin.math.abs(a - b).toDouble()
    return diff / maxOf(a, b).toDouble() <= 0.01
}
