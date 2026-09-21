package org.yoshiz.app.prioritarr.backend.priority

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.test.runTest
import org.yoshiz.app.prioritarr.backend.clients.SonarrClient
import org.yoshiz.app.prioritarr.backend.config.NewArrivalConfig
import org.yoshiz.app.prioritarr.backend.config.PriorityThresholds
import org.yoshiz.app.prioritarr.backend.database.Database
import org.yoshiz.app.prioritarr.backend.enforcement.NewArrivalSource
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Pins the fail-closed contract of the tag-map fetch inside
 * [PriorityService.buildSnapshot]. The new-arrival boost (Task 4) is
 * default-on, so a thrown `/api/v3/tag` call must set
 * [SeriesSnapshot.tagsDegraded] rather than silently resolving to "no
 * tags" -- the latter would look identical to a real human-added,
 * untagged series and could promote a whole bulk import to the top
 * band. This test exercises the real try/catch in `buildSnapshot`
 * against a mocked Sonarr client, rather than only the pure helpers
 * (`resolveTagLabels`, `earliestMonitoredSeasonComplete`) that
 * `NewArrivalTest` already covers.
 */
class BuildSnapshotTagsDegradedTest {

    private val tempDb: File =
        Files.createTempFile("build-snapshot-tags-test", ".db").toFile().also { it.deleteOnExit() }

    @AfterTest fun cleanup() { tempDb.delete() }

    private class FixedThresholds : ThresholdsSource {
        override fun current(): PriorityThresholds = PriorityThresholds()
        override fun save(next: PriorityThresholds) {}
        override fun reset() {}
    }

    /**
     * enabled=true: buildSnapshot now only fetches the tag map at all
     * when the boost is enabled (Important 1), so these tests -- which
     * exist specifically to pin the tag-fetch fail-closed contract --
     * must enable the feature or the fetch (and therefore the whole
     * behaviour under test) would never happen. [DisabledNewArrival]
     * below covers the disabled-skips-the-fetch path instead.
     */
    private class FixedNewArrival : NewArrivalSource {
        override fun current(): NewArrivalConfig = NewArrivalConfig(enabled = true)
        override fun save(next: NewArrivalConfig) {}
        override fun reset() {}
    }

    private class DisabledNewArrival : NewArrivalSource {
        override fun current(): NewArrivalConfig = NewArrivalConfig(enabled = false)
        override fun save(next: NewArrivalConfig) {}
        override fun reset() {}
    }

    /** Provider that always succeeds with no watches -- stands in for a healthy Tautulli. */
    private class EmptyProvider(override val name: String) : WatchHistoryProvider {
        override suspend fun historyFor(ref: SeriesRef): Result<List<WatchEvent>> =
            Result.success(emptyList())
    }

    private val seriesBody = """
        {"id":1,"title":"Test","tvdbId":999,"tags":[1,2],
         "seasons":[{"seasonNumber":1,"monitored":true}]}
    """.trimIndent()

    private val episodesBody = """
        [{"id":10,"seasonNumber":1,"episodeNumber":1,"monitored":true,"hasFile":false,
          "airDateUtc":"2020-01-01T00:00:00Z"}]
    """.trimIndent()

    private val tagsBody = """[{"id":1,"label":"prioritarr:bulk"},{"id":2,"label":"seerr"}]"""

    private fun MockRequestHandleScope.jsonResponse(body: String) = respond(
        ByteReadChannel(body),
        HttpStatusCode.OK,
        headersOf("Content-Type", ContentType.Application.Json.toString()),
    )

    /** [tagsFail] = true throws inside the MockEngine handler, simulating a transport failure. */
    private fun sonarrOverMock(tagsFail: Boolean): SonarrClient {
        val http = HttpClient(MockEngine { request ->
            val path = request.url.encodedPath
            when {
                path.contains("/tag") && tagsFail -> throw IOException("tag fetch boom")
                path.contains("/tag") -> jsonResponse(tagsBody)
                path.contains("/episode") -> jsonResponse(episodesBody)
                else -> jsonResponse(seriesBody)
            }
        }) { install(ContentNegotiation) { json() } }
        return SonarrClient("http://sonarr", "key", http)
    }

    private fun serviceOver(sonarr: SonarrClient, newArrivalSource: NewArrivalSource = FixedNewArrival()) = PriorityService(
        sonarr = sonarr,
        watchProviders = listOf(EmptyProvider("tautulli")),
        db = Database(tempDb.absolutePath),
        thresholdsSource = FixedThresholds(),
        cacheTtlMinutes = 60,
        newArrivalSource = newArrivalSource,
    )

    @Test fun a_thrown_tag_fetch_marks_the_snapshot_degraded_with_no_labels() = runTest {
        val service = serviceOver(sonarrOverMock(tagsFail = true))

        val snapshot = service.buildSnapshot(1)

        assertNotNull(snapshot)
        assertTrue(snapshot.tagsDegraded, "tagsDegraded must be true when the tag fetch throws")
        assertEquals(emptySet(), snapshot.tagLabels)
        // The fixture's one episode is monitored but has no file, so
        // earliestMonitoredSeasonComplete's wiring in buildSnapshot must
        // resolve to false. Pins the season-set argument it's called
        // with -- a wrong season set would still pass this test suite
        // without this assertion.
        assertFalse(snapshot.earliestSeasonComplete)
    }

    @Test fun a_healthy_tag_fetch_resolves_labels_and_leaves_the_snapshot_undegraded() = runTest {
        val service = serviceOver(sonarrOverMock(tagsFail = false))

        val snapshot = service.buildSnapshot(1)

        assertNotNull(snapshot)
        assertFalse(snapshot.tagsDegraded)
        assertEquals(setOf("prioritarr:bulk", "seerr"), snapshot.tagLabels)
    }

    /**
     * Important 1: a disabled boost must not pay for the `/api/v3/tag`
     * round trip at all, and must never look "degraded" -- a feature
     * that is simply off is not in a failure state. Uses a Sonarr mock
     * whose `/tag` handler always throws, so if buildSnapshot fetched
     * tags anyway this test would fail via a thrown/degraded result
     * instead of silently passing.
     */
    @Test fun a_disabled_boost_never_calls_the_tag_endpoint_and_is_never_degraded() = runTest {
        val service = serviceOver(sonarrOverMock(tagsFail = true), newArrivalSource = DisabledNewArrival())

        val snapshot = service.buildSnapshot(1)

        assertNotNull(snapshot)
        assertFalse(snapshot.tagsDegraded, "a disabled feature must never report degraded")
        assertEquals(emptySet(), snapshot.tagLabels)
    }
}
