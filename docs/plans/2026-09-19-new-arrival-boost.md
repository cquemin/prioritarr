# New-Arrival Boost Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A series a human just added to Sonarr classifies as `P1 "New arrival"` until its first season is complete, so it downloads first and in episode order, while a bulk import script opts out via a tag.

**Architecture:** One new first-match branch in `computePriority`, fed by four new `SeriesSnapshot` fields (`addedAt`, `tagLabels`, `earliestSeasonComplete`, `tagsDegraded`) and a new `NewArrivalConfig` passed as a parameter. No new priority band, no new job, no new ordering code — the existing P1/P2 episode pass already grabs the five oldest missing episodes in air-date order, and enforcement already boosts P1 torrents to the top of the qBittorrent queue.

**Tech Stack:** Kotlin, Ktor, SQLDelight, kotlinx.serialization, kotlin.test, Gradle, React/TypeScript (frontend card).

**Spec:** `docs/specs/2026-09-19-new-arrival-boost-design.md`

## Global Constraints

- **Ships disabled.** `NewArrivalConfig.enabled` defaults to `false`, like every other prioritarr feature.
- **Activation timestamp is mandatory.** A series whose `added` predates `activatedAt` is never boosted. Without this, enabling the feature promotes all 525 existing series to P1 at once and pauses every P4/P5 download.
- **Fail closed.** When the Sonarr tag map cannot be fetched, the boost is skipped for that evaluation rather than applied blind. A missed boost is recoverable; a bulk stampede is not.
- **`computePriority` stays pure.** It must remain a function of (snapshot, thresholds, now, config) with no I/O, because that is what makes the cascade unit-testable.
- **Branch ordering:** the new branch goes after the existing `missing == 0 → P5 "Nothing to download"` gate and before the P1 engagement gate.
- **Tag names:** suppress = `prioritarr:bulk`, force = `prioritarr:boost`.
- **`maxAgeDays` default = 60.**
- **Reason strings are pure `k=v`** — the UI humaniser parses them.
- Test command from the `prioritarr/` directory: `./gradlew :backend:test`

---

### Task 1: Pure helpers for season completeness and tag resolution

**Files:**
- Create: `prioritarr/backend/src/main/kotlin/org/yoshiz/app/prioritarr/backend/priority/NewArrival.kt`
- Test: `prioritarr/backend/src/test/kotlin/org/yoshiz/app/prioritarr/backend/priority/NewArrivalTest.kt`

**Interfaces:**
- Consumes: nothing (first task)
- Produces:
  - `fun earliestMonitoredSeasonComplete(episodes: JsonArray, monitoredSeasons: Set<Int>): Boolean`
  - `fun resolveTagLabels(seriesTagIds: List<Long>, tagMap: Map<Long, String>): Set<String>`

- [ ] **Step 1: Write the failing tests**

```kotlin
package org.yoshiz.app.prioritarr.backend.priority

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NewArrivalTest {

    /** Sonarr /api/v3/episode shape, trimmed to the fields we read. */
    private fun episodes(vararg rows: Triple<Int, Boolean, Boolean>): JsonArray {
        val items = rows.joinToString(",") { (season, monitored, hasFile) ->
            """{"seasonNumber":$season,"monitored":$monitored,"hasFile":$hasFile}"""
        }
        return Json.parseToJsonElement("[$items]") as JsonArray
    }

    @Test fun earliest_season_incomplete_when_an_episode_is_missing() {
        val eps = episodes(
            Triple(1, true, true),
            Triple(1, true, false),
            Triple(2, true, false),
        )
        assertFalse(earliestMonitoredSeasonComplete(eps, setOf(1, 2)))
    }

    @Test fun earliest_season_complete_when_all_its_episodes_have_files() {
        val eps = episodes(
            Triple(1, true, true),
            Triple(1, true, true),
            Triple(2, true, false),
        )
        assertTrue(earliestMonitoredSeasonComplete(eps, setOf(1, 2)))
    }

    @Test fun specials_are_excluded_from_earliest_season() {
        // Season 0 incomplete, season 1 complete -> released anyway.
        val eps = episodes(
            Triple(0, true, false),
            Triple(1, true, true),
        )
        assertTrue(earliestMonitoredSeasonComplete(eps, setOf(0, 1)))
    }

    @Test fun unmonitored_seasons_are_ignored() {
        // Season 1 is not monitored, so season 2 is the earliest one.
        val eps = episodes(
            Triple(1, true, false),
            Triple(2, true, true),
        )
        assertTrue(earliestMonitoredSeasonComplete(eps, setOf(2)))
    }

    @Test fun unmonitored_episodes_within_the_season_are_ignored() {
        val eps = episodes(
            Triple(1, true, true),
            Triple(1, false, false),
        )
        assertTrue(earliestMonitoredSeasonComplete(eps, setOf(1)))
    }

    @Test fun no_monitored_seasons_is_not_complete() {
        assertFalse(earliestMonitoredSeasonComplete(episodes(), emptySet()))
    }

    @Test fun tag_labels_resolve_and_drop_unknown_ids() {
        val map = mapOf(1L to "prioritarr:bulk", 2L to "seerr")
        assertEquals(setOf("prioritarr:bulk", "seerr"), resolveTagLabels(listOf(1L, 2L, 99L), map))
    }

    @Test fun tag_labels_empty_when_series_has_no_tags() {
        assertEquals(emptySet(), resolveTagLabels(emptyList(), mapOf(1L to "x")))
    }
}
```

- [ ] **Step 2: Run tests to verify they fail**

Run: `cd prioritarr && ./gradlew :backend:test --tests "*NewArrivalTest*"`
Expected: FAIL — unresolved reference `earliestMonitoredSeasonComplete`

- [ ] **Step 3: Write the implementation**

```kotlin
package org.yoshiz.app.prioritarr.backend.priority

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * True when every monitored episode of the earliest monitored
 * non-special season has a file on disk.
 *
 * This is the new-arrival boost's *release* condition: once season 1
 * (or whatever the lowest monitored season is) is fully downloaded,
 * the series stops being a new arrival and re-derives through the
 * normal cascade.
 *
 * Season 0 is excluded — specials are frequently incomplete forever
 * and must not pin a series in the top band. Unmonitored seasons and
 * unmonitored episodes are excluded for the same reason
 * `buildSnapshot` excludes them: the user opted out of them.
 *
 * Returns false when there is no monitored non-special season at all,
 * so "nothing to be complete about" never reads as released.
 */
fun earliestMonitoredSeasonComplete(
    episodes: JsonArray,
    monitoredSeasons: Set<Int>,
): Boolean {
    val eligibleSeasons = monitoredSeasons.filter { it > 0 }
    val earliest = eligibleSeasons.minOrNull() ?: return false

    val seasonEpisodes = episodes
        .map { it.jsonObject }
        .filter { (it["seasonNumber"]?.jsonPrimitive?.intOrNull ?: -1) == earliest }
        .filter { it["monitored"]?.jsonPrimitive?.booleanOrNull == true }

    if (seasonEpisodes.isEmpty()) return false
    return seasonEpisodes.all { it["hasFile"]?.jsonPrimitive?.booleanOrNull == true }
}

/**
 * Map Sonarr tag ids on a series to their labels. Ids with no entry in
 * [tagMap] are dropped — a tag that vanished between the series fetch
 * and the tag fetch simply doesn't match any rule.
 */
fun resolveTagLabels(
    seriesTagIds: List<Long>,
    tagMap: Map<Long, String>,
): Set<String> = seriesTagIds.mapNotNull { tagMap[it] }.toSet()
```

- [ ] **Step 4: Run tests to verify they pass**

Run: `cd prioritarr && ./gradlew :backend:test --tests "*NewArrivalTest*"`
Expected: PASS (8 tests)

- [ ] **Step 5: Commit**

```bash
git add prioritarr/backend/src/main/kotlin/org/yoshiz/app/prioritarr/backend/priority/NewArrival.kt prioritarr/backend/src/test/kotlin/org/yoshiz/app/prioritarr/backend/priority/NewArrivalTest.kt
git commit -m "feat(priority): add season-completeness and tag-resolution helpers"
```

---

### Task 2: NewArrivalConfig, storage, and the live-editable source

**Files:**
- Modify: `prioritarr/backend/src/main/kotlin/org/yoshiz/app/prioritarr/backend/config/Settings.kt` (add `NewArrivalConfig` next to `P5RatchetConfig` at line 186; add `newArrival` to the settings data class alongside `p5Ratchet` at line 359 and the mutable builder at line 641)
- Modify: `prioritarr/backend/src/main/sqldelight/org/yoshiz/app/prioritarr/backend/database/Schema.sq` (new table after `app_p5_ratchet_overrides` at line 137; new queries after `deleteP5RatchetOverride` at line 512)
- Modify: `prioritarr/backend/src/main/kotlin/org/yoshiz/app/prioritarr/backend/database/Database.kt` (helpers after `clearP5RatchetOverride` at line 478)
- Create: `prioritarr/backend/src/main/kotlin/org/yoshiz/app/prioritarr/backend/enforcement/NewArrivalSource.kt`
- Test: `prioritarr/backend/src/test/kotlin/org/yoshiz/app/prioritarr/backend/enforcement/NewArrivalSourceTest.kt`

**Interfaces:**
- Consumes: nothing from Task 1
- Produces:
  - `data class NewArrivalConfig(enabled: Boolean = false, maxAgeDays: Int = 60, suppressTag: String = "prioritarr:bulk", forceTag: String = "prioritarr:boost", activatedAt: String? = null)` — `activatedAt` is an ISO-8601 offset string, null until first enable
  - `interface NewArrivalSource { fun current(): NewArrivalConfig; fun save(next: NewArrivalConfig); fun reset() }`
  - `class DbNewArrivalSource(store: NewArrivalStore, baseline: NewArrivalConfig) : NewArrivalSource`
  - `interface NewArrivalStore { fun read(): String?; fun write(value: String); fun clear() }` and `class DbNewArrivalStore(db: Database) : NewArrivalStore` — the seam that makes the stamping rule testable without a DB
  - `Database.getNewArrivalOverride(): String?`, `Database.setNewArrivalOverride(payload: String)`, `Database.clearNewArrivalOverride()`

- [ ] **Step 1: Write the failing test**

```kotlin
package org.yoshiz.app.prioritarr.backend.enforcement

import org.yoshiz.app.prioritarr.backend.config.NewArrivalConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NewArrivalSourceTest {

    /** Minimal in-memory stand-in for the single-row override table. */
    private class FakeStore : NewArrivalStore {
        var payload: String? = null
        override fun read(): String? = payload
        override fun write(value: String) { payload = value }
        override fun clear() { payload = null }
    }

    @Test fun baseline_is_returned_when_no_override_exists() {
        val src = DbNewArrivalSource(FakeStore(), NewArrivalConfig())
        val cfg = src.current()
        assertEquals(false, cfg.enabled)
        assertEquals(60, cfg.maxAgeDays)
        assertNull(cfg.activatedAt)
    }

    @Test fun enabling_for_the_first_time_stamps_activated_at() {
        val src = DbNewArrivalSource(FakeStore(), NewArrivalConfig())
        src.save(NewArrivalConfig(enabled = true))
        assertNotNull(src.current().activatedAt)
    }

    @Test fun activated_at_is_not_rewritten_by_later_toggles() {
        val src = DbNewArrivalSource(FakeStore(), NewArrivalConfig())
        src.save(NewArrivalConfig(enabled = true))
        val first = src.current().activatedAt
        src.save(NewArrivalConfig(enabled = false))
        src.save(NewArrivalConfig(enabled = true))
        assertEquals(first, src.current().activatedAt)
    }

    @Test fun an_explicit_activated_at_in_the_payload_is_honoured() {
        // This is the "reset activation window" action -- the one
        // permitted mutation besides the first enable.
        val src = DbNewArrivalSource(FakeStore(), NewArrivalConfig())
        src.save(NewArrivalConfig(enabled = true))
        src.save(NewArrivalConfig(enabled = true, activatedAt = "2030-01-01T00:00:00Z"))
        assertEquals("2030-01-01T00:00:00Z", src.current().activatedAt)
    }

    @Test fun unparseable_override_falls_back_to_baseline() {
        val store = FakeStore()
        store.payload = "{not json"
        val src = DbNewArrivalSource(store, NewArrivalConfig(maxAgeDays = 42))
        assertEquals(42, src.current().maxAgeDays)
    }

    @Test fun reset_drops_the_override() {
        val src = DbNewArrivalSource(FakeStore(), NewArrivalConfig())
        src.save(NewArrivalConfig(enabled = true))
        src.reset()
        assertTrue(!src.current().enabled)
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `cd prioritarr && ./gradlew :backend:test --tests "*NewArrivalSourceTest*"`
Expected: FAIL — unresolved references `NewArrivalConfig`, `NewArrivalStore`, `DbNewArrivalSource`

- [ ] **Step 3: Add the config class**

In `Settings.kt`, immediately after `P5RatchetConfig` (which ends at line 199):

```kotlin
/**
 * New-arrival boost. A series a human just added has watched=0 and
 * everything missing, so it matches no engagement gate and falls to the
 * P5 catch-all -- the band swept last and paused whenever a P1 is in
 * flight. This branch lifts it to P1 until its first season is on disk.
 *
 * Attribution cannot be read from Sonarr (the series record has no
 * "added by" field, and the Sonarr UI cannot stamp a tag on add), so
 * the polarity is inverted: boost is the default, and the bulk import
 * script opts out with [suppressTag].
 *
 * Safety:
 *   - Default OFF; operator opts in via the UI or YAML.
 *   - [activatedAt] gates eligibility so enabling the feature cannot
 *     promote the existing library en masse.
 *   - [maxAgeDays] bounds the hold, so an unobtainable episode in
 *     season 1 cannot pin a series at P1 forever.
 */
@kotlinx.serialization.Serializable
data class NewArrivalConfig(
    val enabled: Boolean = false,
    /** Eligibility window on `series.added`, and the hold backstop. */
    val maxAgeDays: Int = 60,
    /** Sonarr tag that opts a series out of the boost. */
    val suppressTag: String = "prioritarr:bulk",
    /** Sonarr tag that forces a series in, overriding age and suppression. */
    val forceTag: String = "prioritarr:boost",
    /**
     * ISO-8601 offset timestamp, set the first time [enabled] flips
     * false -> true. Series added before this are never boosted.
     * Null until first enable.
     */
    val activatedAt: String? = null,
)
```

Then add the field to the settings holder at line 359, next to `p5Ratchet`:

```kotlin
    val newArrival: NewArrivalConfig = NewArrivalConfig(),
```

and to the mutable builder at line 641, next to `var p5Ratchet`:

```kotlin
    var newArrival = NewArrivalConfig()
```

- [ ] **Step 4: Add the storage table and queries**

In `Schema.sq`, after the `app_p5_ratchet_overrides` table (line 137-141):

```sql
-- Single-row JSON blob of NewArrivalConfig overrides. Mirrors the
-- p5-ratchet-overrides pattern: edits via /api/v2/settings/new-arrival
-- take effect on the next priority refresh (no restart).
CREATE TABLE IF NOT EXISTS app_new_arrival_overrides (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    payload TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
```

and after `deleteP5RatchetOverride` (line 512):

```sql
-- ------------------------------------------------------------------
-- app_new_arrival_overrides
-- ------------------------------------------------------------------

upsertNewArrivalOverride:
INSERT INTO app_new_arrival_overrides (id, payload, updated_at)
VALUES (1, ?, ?)
ON CONFLICT(id) DO UPDATE SET payload = excluded.payload, updated_at = excluded.updated_at;

selectNewArrivalOverride:
SELECT payload FROM app_new_arrival_overrides WHERE id = 1;

deleteNewArrivalOverride:
DELETE FROM app_new_arrival_overrides WHERE id = 1;
```

In `Database.kt`, after `clearP5RatchetOverride` (line 478):

```kotlin
    // ------------------------------------------------------------------
    // app_new_arrival_overrides
    // ------------------------------------------------------------------

    fun getNewArrivalOverride(): String? =
        q.selectNewArrivalOverride().executeAsOneOrNull()

    fun setNewArrivalOverride(payload: String) {
        q.upsertNewArrivalOverride(payload, nowIsoOffset())
    }

    fun clearNewArrivalOverride() {
        q.deleteNewArrivalOverride()
    }
```

- [ ] **Step 5: Write the source**

Create `NewArrivalSource.kt`. Note the `NewArrivalStore` seam — it exists so the activation-stamping logic is testable without a real database, which is the only behaviour here worth testing.

```kotlin
package org.yoshiz.app.prioritarr.backend.enforcement

import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import org.yoshiz.app.prioritarr.backend.config.NewArrivalConfig
import org.yoshiz.app.prioritarr.backend.database.Database
import java.time.OffsetDateTime

/**
 * Storage seam for the single-row override blob. Exists so
 * [DbNewArrivalSource]'s activation-stamping rule can be unit-tested
 * without a database.
 */
interface NewArrivalStore {
    fun read(): String?
    fun write(value: String)
    fun clear()
}

/** Production [NewArrivalStore] backed by `app_new_arrival_overrides`. */
class DbNewArrivalStore(private val db: Database) : NewArrivalStore {
    override fun read(): String? = db.getNewArrivalOverride()
    override fun write(value: String) { db.setNewArrivalOverride(value) }
    override fun clear() { db.clearNewArrivalOverride() }
}

/**
 * Live-editable new-arrival configuration. Mirrors [P5RatchetSource]'s
 * pattern: read the baseline from config, overlay the persisted
 * override on each call, so operator changes take effect without a
 * restart.
 */
interface NewArrivalSource {
    fun current(): NewArrivalConfig
    fun save(next: NewArrivalConfig)
    fun reset()
}

class DbNewArrivalSource(
    private val store: NewArrivalStore,
    private val baseline: NewArrivalConfig,
) : NewArrivalSource {
    private val logger = LoggerFactory.getLogger(DbNewArrivalSource::class.java)

    override fun current(): NewArrivalConfig {
        val raw = store.read() ?: return baseline
        return try {
            Json.decodeFromString(NewArrivalConfig.serializer(), raw)
        } catch (e: Exception) {
            logger.warn("new-arrival override unparseable: {}; using baseline", e.message)
            baseline
        }
    }

    /**
     * Persist [next]. The first time the feature is enabled, stamp
     * `activatedAt` -- series added before that instant are never
     * boosted, which is what stops enabling the feature from promoting
     * the whole existing library at once.
     *
     * An `activatedAt` supplied explicitly in [next] is honoured (the
     * "reset activation window" action). Otherwise an already-stamped
     * value is carried forward untouched.
     */
    override fun save(next: NewArrivalConfig) {
        val existing = current().activatedAt
        val stamped = when {
            next.activatedAt != null -> next
            existing != null -> next.copy(activatedAt = existing)
            next.enabled -> next.copy(activatedAt = OffsetDateTime.now().toString())
            else -> next
        }
        store.write(Json.encodeToString(NewArrivalConfig.serializer(), stamped))
    }

    override fun reset() { store.clear() }
}
```

- [ ] **Step 6: Run tests to verify they pass**

Run: `cd prioritarr && ./gradlew :backend:test --tests "*NewArrivalSourceTest*"`
Expected: PASS (6 tests)

- [ ] **Step 7: Commit**

```bash
git add prioritarr/backend/src/main/kotlin/org/yoshiz/app/prioritarr/backend/config/Settings.kt prioritarr/backend/src/main/kotlin/org/yoshiz/app/prioritarr/backend/database/Database.kt prioritarr/backend/src/main/sqldelight/org/yoshiz/app/prioritarr/backend/database/Schema.sq prioritarr/backend/src/main/kotlin/org/yoshiz/app/prioritarr/backend/enforcement/NewArrivalSource.kt prioritarr/backend/src/test/kotlin/org/yoshiz/app/prioritarr/backend/enforcement/NewArrivalSourceTest.kt
git commit -m "feat(config): add NewArrivalConfig with activation-timestamp stamping"
```

---

### Task 3: Snapshot fields and buildSnapshot wiring

**Files:**
- Modify: `prioritarr/backend/src/main/kotlin/org/yoshiz/app/prioritarr/backend/priority/Snapshot.kt:13-37`
- Modify: `prioritarr/backend/src/main/kotlin/org/yoshiz/app/prioritarr/backend/priority/PriorityService.kt:174-282`
- Test: `prioritarr/backend/src/test/kotlin/org/yoshiz/app/prioritarr/backend/priority/NewArrivalTest.kt` (extend)

**Interfaces:**
- Consumes: `earliestMonitoredSeasonComplete`, `resolveTagLabels` from Task 1
- Produces: `SeriesSnapshot.addedAt: Instant?`, `SeriesSnapshot.tagLabels: Set<String>`, `SeriesSnapshot.earliestSeasonComplete: Boolean`, `SeriesSnapshot.tagsDegraded: Boolean`

- [ ] **Step 1: Write the failing test**

Append to `NewArrivalTest.kt`, and add `import kotlin.test.assertNull` to its imports:

```kotlin
    @Test fun snapshot_defaults_keep_existing_construction_sites_working() {
        val s = SeriesSnapshot(
            seriesId = 1,
            title = "T",
            tvdbId = 1,
            monitoredSeasons = 1,
            monitoredEpisodesAired = 1,
            monitoredEpisodesWatched = 0,
            lastWatchedAt = null,
            episodeReleaseDate = null,
            previousEpisodeReleaseDate = null,
        )
        assertNull(s.addedAt)
        assertEquals(emptySet(), s.tagLabels)
        assertFalse(s.earliestSeasonComplete)
        assertFalse(s.tagsDegraded)
    }
```

- [ ] **Step 2: Run test to verify it fails**

Run: `cd prioritarr && ./gradlew :backend:test --tests "*NewArrivalTest*"`
Expected: FAIL — unresolved reference `addedAt`

- [ ] **Step 3: Add the snapshot fields**

In `Snapshot.kt`, append to `SeriesSnapshot` after `historyDegraded` (line 36). All four have defaults so no existing construction site breaks:

```kotlin
    /**
     * Sonarr's `series.added`. Null when absent or unparseable, which
     * makes the series ineligible for the new-arrival boost -- a series
     * prioritarr cannot place in time must not enter the top band.
     */
    val addedAt: Instant? = null,
    /** Sonarr tag labels on this series, resolved from tag ids. */
    val tagLabels: Set<String> = emptySet(),
    /**
     * True when every monitored episode of the earliest monitored
     * non-special season is on disk. Release condition for the
     * new-arrival boost.
     */
    val earliestSeasonComplete: Boolean = false,
    /**
     * True when the Sonarr tag map could not be fetched, so [tagLabels]
     * is unreliable. The new-arrival boost is skipped entirely in this
     * state: because boost is the default, applying it blind could
     * promote a whole bulk import.
     */
    val tagsDegraded: Boolean = false,
```

- [ ] **Step 4: Run test to verify it passes**

Run: `cd prioritarr && ./gradlew :backend:test --tests "*NewArrivalTest*"`
Expected: PASS

- [ ] **Step 5: Wire buildSnapshot**

In `PriorityService.buildSnapshot`, after `val tvdbId = ...` (line 180), add the tag map fetch. Fail closed:

```kotlin
        // Tag labels. Sonarr puts only ids on the series, so the labels
        // need a second call. Fail CLOSED: because the new-arrival boost
        // is default-on, an unreadable tag map could otherwise promote a
        // whole bulk import, so we mark the snapshot degraded and the
        // cascade skips the boost.
        var tagsDegraded = false
        val tagMap: Map<Long, String> = try {
            sonarr.listTags().associate { el ->
                val o = el.jsonObject
                (o["id"]?.jsonPrimitive?.longOrNull ?: -1L) to
                    (o["label"]?.jsonPrimitive?.contentOrNull.orEmpty())
            }
        } catch (e: Exception) {
            logger.warn("tag fetch failed for series {}: {}", seriesId, e.message)
            tagsDegraded = true
            emptyMap()
        }
        val seriesTagIds: List<Long> = (series["tags"] as? JsonArray)
            ?.mapNotNull { it.jsonPrimitive.longOrNull }
            ?: emptyList()

        val addedAt: Instant? = series["added"]?.jsonPrimitive?.contentOrNull?.let {
            try { OffsetDateTime.parse(it).toInstant() } catch (_: Exception) { null }
        }
```

Then extend the `SeriesSnapshot(...)` return at line 269:

```kotlin
            historyDegraded = historyOutcome.degraded,
            addedAt = addedAt,
            tagLabels = resolveTagLabels(seriesTagIds, tagMap),
            earliestSeasonComplete = earliestMonitoredSeasonComplete(episodes, monitoredSeasons),
            tagsDegraded = tagsDegraded,
```

Add these imports: `java.time.OffsetDateTime`, `kotlinx.serialization.json.contentOrNull`, `kotlinx.serialization.json.longOrNull`, `kotlinx.serialization.json.JsonArray`.

- [ ] **Step 6: Run the full suite**

Run: `cd prioritarr && ./gradlew :backend:test`
Expected: PASS — all existing tests still green, proving the snapshot change is additive.

- [ ] **Step 7: Commit**

```bash
git add prioritarr/backend/src/main/kotlin/org/yoshiz/app/prioritarr/backend/priority/Snapshot.kt prioritarr/backend/src/main/kotlin/org/yoshiz/app/prioritarr/backend/priority/PriorityService.kt prioritarr/backend/src/test/kotlin/org/yoshiz/app/prioritarr/backend/priority/NewArrivalTest.kt
git commit -m "feat(priority): carry addedAt, tags and season-completeness on the snapshot"
```

---

### Task 4: The P1 "New arrival" cascade branch

**Files:**
- Modify: `prioritarr/backend/src/main/kotlin/org/yoshiz/app/prioritarr/backend/priority/Compute.kt:32-60`
- Test: `prioritarr/backend/src/test/kotlin/org/yoshiz/app/prioritarr/backend/priority/ComputeTest.kt`

**Interfaces:**
- Consumes: `NewArrivalConfig` from Task 2; snapshot fields from Task 3
- Produces: `computePriority(snap, t, now, na: NewArrivalConfig = NewArrivalConfig()): PriorityResult` — the added fourth parameter is defaulted, so every existing call site keeps compiling and keeps today's behaviour.

- [ ] **Step 1: Write the failing tests**

Append to `ComputeTest.kt`. Note the local `naSnap` helper — the existing `snap()` helper is deliberately left untouched so the existing tests keep proving the branch is additive.

```kotlin
    // ---------- New arrival ----------

    private val activated = "2026-04-01T00:00:00Z"
    private val na = NewArrivalConfig(enabled = true, activatedAt = activated)

    /** A freshly added series: nothing watched, everything missing. */
    private fun naSnap(
        addedDaysAgo: Int? = 3,
        tags: Set<String> = emptySet(),
        seasonComplete: Boolean = false,
        tagsDegraded: Boolean = false,
        missing: Int = 12,
    ) = SeriesSnapshot(
        seriesId = 1,
        title = "New Show",
        tvdbId = 999,
        monitoredSeasons = 1,
        monitoredEpisodesAired = 12,
        monitoredEpisodesWatched = 0,
        lastWatchedAt = null,
        episodeReleaseDate = null,
        previousEpisodeReleaseDate = null,
        monitoredMissingEpisodes = missing,
        addedAt = addedDaysAgo?.let { now.minus(Duration.ofDays(it.toLong())) },
        tagLabels = tags,
        earliestSeasonComplete = seasonComplete,
        tagsDegraded = tagsDegraded,
    )

    @Test fun new_arrival_without_the_feature_is_still_p5() {
        assertEquals(5, computePriority(naSnap(), t, now).priority)
    }

    @Test fun new_arrival_is_p1_when_enabled() {
        val r = computePriority(naSnap(), t, now, na)
        assertEquals(1, r.priority)
        assertEquals("P1 New arrival", r.label)
    }

    @Test fun new_arrival_suppressed_by_the_bulk_tag() {
        assertEquals(5, computePriority(naSnap(tags = setOf("prioritarr:bulk")), t, now, na).priority)
    }

    @Test fun force_tag_beats_the_bulk_tag() {
        val tags = setOf("prioritarr:bulk", "prioritarr:boost")
        assertEquals(1, computePriority(naSnap(tags = tags), t, now, na).priority)
    }

    @Test fun force_tag_beats_the_age_window() {
        // added INSIDE the activation window but OUTSIDE maxAgeDays, so
        // this isolates rule 2. (A 400-day-old add would also trip the
        // activation gate, which the force tag must never beat.)
        val cfg = NewArrivalConfig(enabled = true, activatedAt = activated, maxAgeDays = 2)
        val s = naSnap(addedDaysAgo = 10, tags = setOf("prioritarr:boost"))
        assertEquals(1, computePriority(s, t, now, cfg).priority)
    }

    @Test fun series_added_before_activation_is_never_boosted() {
        // added 2026-04-18 minus 400d = 2025-03, well before activatedAt.
        val s = naSnap(addedDaysAgo = 400)
        assertEquals(5, computePriority(s, t, now, na).priority)
    }

    @Test fun force_tag_does_not_beat_the_activation_gate() {
        val cfg = NewArrivalConfig(enabled = true, activatedAt = "2026-04-17T00:00:00Z")
        val s = naSnap(addedDaysAgo = 30, tags = setOf("prioritarr:boost"))
        assertEquals(5, computePriority(s, t, now, cfg).priority)
    }

    @Test fun older_than_max_age_is_not_boosted() {
        val cfg = NewArrivalConfig(enabled = true, activatedAt = activated, maxAgeDays = 2)
        assertEquals(5, computePriority(naSnap(addedDaysAgo = 10), t, now, cfg).priority)
    }

    @Test fun boost_releases_when_the_first_season_is_complete() {
        assertEquals(5, computePriority(naSnap(seasonComplete = true), t, now, na).priority)
    }

    @Test fun degraded_tags_skip_the_boost() {
        assertEquals(5, computePriority(naSnap(tagsDegraded = true), t, now, na).priority)
    }

    @Test fun missing_added_timestamp_is_not_boosted() {
        assertEquals(5, computePriority(naSnap(addedDaysAgo = null), t, now, na).priority)
    }

    @Test fun nothing_to_download_still_wins_over_new_arrival() {
        // Branch ordering guard: the missing==0 gate must stay first.
        val r = computePriority(naSnap(missing = 0), t, now, na)
        assertEquals(5, r.priority)
        assertEquals("P5 Nothing to download", r.label)
    }

    @Test fun new_arrival_reason_is_pure_key_value() {
        val reason = computePriority(naSnap(), t, now, na).reason
        assertTrue(reason.split(", ").all { it.contains("=") }, "reason not k=v: $reason")
    }

    @Test fun a_future_added_timestamp_is_still_eligible() {
        // Clock skew between Sonarr and prioritarr. maxAgeDays is a lower
        // bound on `added`, not an upper one, so a future stamp qualifies.
        val s = naSnap(addedDaysAgo = -2)
        assertEquals(1, computePriority(s, t, now, na).priority)
    }

    @Test fun config_without_activated_at_never_boosts() {
        // Belt and braces: an override written by hand with no
        // activatedAt must not promote anything.
        val cfg = NewArrivalConfig(enabled = true, activatedAt = null)
        assertEquals(5, computePriority(naSnap(), t, now, cfg).priority)
    }
```

Add these imports to the file: `org.yoshiz.app.prioritarr.backend.config.NewArrivalConfig`.

- [ ] **Step 2: Run tests to verify they fail**

Run: `cd prioritarr && ./gradlew :backend:test --tests "*ComputeTest*"`
Expected: FAIL — `computePriority` takes no fourth argument

- [ ] **Step 3: Implement the branch**

In `Compute.kt`, change the signature:

```kotlin
fun computePriority(
    snap: SeriesSnapshot,
    t: PriorityThresholds,
    now: Instant = Instant.now(),
    na: NewArrivalConfig = NewArrivalConfig(),
): PriorityResult {
```

Add `import org.yoshiz.app.prioritarr.backend.config.NewArrivalConfig`.

Then insert this immediately after the Gate 0 `missing == 0` block (which ends at line 59) and before the engagement-gate comment:

```kotlin
    // ---- Gate 0b: new arrival ----
    // A series a human just added has watched=0 and everything missing,
    // so every engagement gate below fails and it lands in the P5
    // catch-all -- swept last, paused whenever a P1 is in flight. Lift
    // it to P1 until its first season is on disk so it downloads first
    // and, via the P1/P2 episode pass, in air-date order.
    if (isNewArrival(snap, na, now)) {
        return PriorityResult(
            priority = 1,
            label = "P1 New arrival",
            reason = "added=${snap.addedAt}, missing=$missing, " +
                "season1_complete=false, tags=${snap.tagLabels.joinToString("|").ifEmpty { "none" }}",
        )
    }
```

And add the predicate at the bottom of the file, next to the other private helpers:

```kotlin
/**
 * Eligibility for the new-arrival boost.
 *
 * Attribution cannot be read from Sonarr, so boost is the default and
 * the bulk import script opts out via [NewArrivalConfig.suppressTag].
 * [NewArrivalConfig.forceTag] overrides both the age window and
 * suppression -- but never the activation gate, which exists to stop a
 * pre-existing library from stampeding into P1.
 */
internal fun isNewArrival(
    snap: SeriesSnapshot,
    na: NewArrivalConfig,
    now: Instant,
): Boolean {
    if (!na.enabled) return false
    // Fail closed: without a trustworthy tag map we cannot tell a bulk
    // import from a human add, and boost is the default.
    if (snap.tagsDegraded) return false
    if (snap.earliestSeasonComplete) return false

    val added = snap.addedAt ?: return false

    val activatedAt = na.activatedAt ?: return false
    val activatedInstant = try {
        OffsetDateTime.parse(activatedAt).toInstant()
    } catch (_: Exception) {
        return false
    }
    if (added.isBefore(activatedInstant)) return false

    val forced = na.forceTag.isNotEmpty() && na.forceTag in snap.tagLabels
    if (forced) return true

    if (na.suppressTag.isNotEmpty() && na.suppressTag in snap.tagLabels) return false
    return daysBetween(added, now) <= na.maxAgeDays
}
```

Add `import java.time.OffsetDateTime` to `Compute.kt`.

- [ ] **Step 4: Run the full suite**

Run: `cd prioritarr && ./gradlew :backend:test`
Expected: PASS — the 13 new ComputeTest cases plus every pre-existing test. Any pre-existing failure means the branch is not additive; fix before committing.

- [ ] **Step 5: Commit**

```bash
git add prioritarr/backend/src/main/kotlin/org/yoshiz/app/prioritarr/backend/priority/Compute.kt prioritarr/backend/src/test/kotlin/org/yoshiz/app/prioritarr/backend/priority/ComputeTest.kt
git commit -m "feat(priority): classify freshly added series as P1 New arrival"
```

---

### Task 5: Wire the config through AppState and the settings API

**Files:**
- Modify: `prioritarr/backend/src/main/kotlin/org/yoshiz/app/prioritarr/backend/app/AppState.kt:53`
- Modify: `prioritarr/backend/src/main/kotlin/org/yoshiz/app/prioritarr/backend/Main.kt:302-308` (PriorityService construction) and `:420-422` (AppState construction)
- Modify: `prioritarr/backend/src/main/kotlin/org/yoshiz/app/prioritarr/backend/priority/PriorityService.kt:32-38,65,170`
- Modify: `prioritarr/backend/src/main/kotlin/org/yoshiz/app/prioritarr/backend/config/Settings.kt:641,809` (env + YAML layering)
- Modify: `prioritarr/backend/src/main/kotlin/org/yoshiz/app/prioritarr/backend/schemas/V2.kt` (DTOs after `P5RatchetResponse` at line 290)
- Modify: `prioritarr/backend/src/main/kotlin/org/yoshiz/app/prioritarr/backend/api/v2/V2Routes.kt` (routes next to `/settings/p5-ratchet` at line 1713)

**Interfaces:**
- Consumes: `NewArrivalConfig`, `NewArrivalSource`, `DbNewArrivalSource`, `DbNewArrivalStore` from Task 2; `computePriority(..., na)` from Task 4
- Produces: `GET/PUT/DELETE /api/v2/settings/new-arrival`; `NewArrivalRequest`, `NewArrivalResponse`

- [ ] **Step 1: Add the DTOs**

In `V2.kt`, after `P5RatchetResponse` (line 290):

```kotlin
/**
 * Mirrors [org.yoshiz.app.prioritarr.backend.config.NewArrivalConfig] exactly so the
 * settings card can round-trip it.
 */
@kotlinx.serialization.Serializable
data class NewArrivalRequest(
    val enabled: Boolean,
    val maxAgeDays: Int,
    val suppressTag: String,
    val forceTag: String,
    /** Null leaves the stamped value alone; a value resets the window. */
    val activatedAt: String? = null,
)

@kotlinx.serialization.Serializable
data class NewArrivalResponse(
    val enabled: Boolean,
    val maxAgeDays: Int,
    val suppressTag: String,
    val forceTag: String,
    val activatedAt: String?,
)
```

- [ ] **Step 2: Wire AppState and Main**

In `AppState.kt`, add the import and the property immediately after `p5RatchetSource` (line 53):

```kotlin
import org.yoshiz.app.prioritarr.backend.enforcement.NewArrivalSource
```

```kotlin
    val newArrivalSource: NewArrivalSource,
```

In `Main.kt`, in the `AppState(...)` construction, immediately after the `p5RatchetSource = ...` argument (lines 420-422):

```kotlin
        newArrivalSource = org.yoshiz.app.prioritarr.backend.enforcement.DbNewArrivalSource(
            store = org.yoshiz.app.prioritarr.backend.enforcement.DbNewArrivalStore(db),
            baseline = settings.newArrival,
        ),
```

- [ ] **Step 3: Pass the config into computePriority**

`PriorityService` is constructed at `Main.kt:302` *before* `AppState`, so it cannot read the source off `AppState`. Inject it directly, matching how it already receives `thresholdsSource`.

In `PriorityService.kt`, extend the constructor (lines 32-38):

```kotlin
class PriorityService(
    private val sonarr: SonarrClient,
    private val watchProviders: List<WatchHistoryProvider>,
    private val db: Database,
    private val thresholdsSource: ThresholdsSource,
    private val cacheTtlMinutes: Long,
    private val newArrivalSource: NewArrivalSource,
) {
```

Add `import org.yoshiz.app.prioritarr.backend.enforcement.NewArrivalSource`.

Update both call sites. Line 65:

```kotlin
        val result = computePriority(
            snapshot,
            thresholdsSource.current(),
            Instant.now(),
            newArrivalSource.current(),
        )
```

Line 170 — this is the Settings what-if preview, which must reflect the boost or the preview lies about which band a series would land in:

```kotlin
        val result = computePriority(snap, overrides, Instant.now(), newArrivalSource.current())
```

In `Main.kt:302-308`, add the argument to the construction:

```kotlin
    val newArrivalSource = org.yoshiz.app.prioritarr.backend.enforcement.DbNewArrivalSource(
        store = org.yoshiz.app.prioritarr.backend.enforcement.DbNewArrivalStore(db),
        baseline = settings.newArrival,
    )

    val priorityService = PriorityService(
        sonarr = sonarr,
        watchProviders = watchProviders,
        db = db,
        thresholdsSource = thresholdsSource,
        cacheTtlMinutes = settings.cache.priorityTtlMinutes.toLong(),
        newArrivalSource = newArrivalSource,
    )
```

Then reuse that same `newArrivalSource` local in the `AppState(...)` construction from Step 2 rather than building a second one — two sources would read the same table but is needless duplication:

```kotlin
        newArrivalSource = newArrivalSource,
```

- [ ] **Step 4: Add the routes**

In `V2Routes.kt`, next to the `/settings/p5-ratchet` routes (line 1713):

```kotlin
    // New-arrival boost. GET returns the effective config; PUT persists a
    // full new object; DELETE drops the override and falls back to the
    // env/YAML baseline. Changes take effect on the next priority
    // refresh -- no restart.
    get("/settings/new-arrival") {
        val s = state.newArrivalSource.current()
        call.respond(
            NewArrivalResponse(
                enabled = s.enabled,
                maxAgeDays = s.maxAgeDays,
                suppressTag = s.suppressTag,
                forceTag = s.forceTag,
                activatedAt = s.activatedAt,
            ),
        )
    }

    put("/settings/new-arrival") {
        val body = call.receive<NewArrivalRequest>()
        if (body.maxAgeDays < 1) {
            return@put call.respond(HttpStatusCode.BadRequest, "maxAgeDays must be >= 1")
        }
        state.newArrivalSource.save(
            NewArrivalConfig(
                enabled = body.enabled,
                maxAgeDays = body.maxAgeDays,
                suppressTag = body.suppressTag,
                forceTag = body.forceTag,
                activatedAt = body.activatedAt,
            ),
        )
        val s = state.newArrivalSource.current()
        call.respond(
            NewArrivalResponse(
                enabled = s.enabled,
                maxAgeDays = s.maxAgeDays,
                suppressTag = s.suppressTag,
                forceTag = s.forceTag,
                activatedAt = s.activatedAt,
            ),
        )
    }

    delete("/settings/new-arrival") {
        state.newArrivalSource.reset()
        call.respond(HttpStatusCode.NoContent)
    }
```

- [ ] **Step 5: Add the env toggle and YAML block**

Configuration layers lowest-first: env toggle, then YAML seed, then the DB override from the UI. So the env value seeds the declaration and the YAML block overrides it.

In `Settings.kt`, replace the plain declaration added in Task 2 (line 641) with the env-seeded one:

```kotlin
    var newArrival = NewArrivalConfig(
        enabled = (env("NEW_ARRIVAL_BOOST_ENABLED", "false") ?: "false").lowercase() in TRUTHY,
    )
```

(`env` already prefixes `PRIORITARR_`, so the container variable is `PRIORITARR_NEW_ARRIVAL_BOOST_ENABLED`.)

Immediately after the `p5_ratchet` YAML block (lines 728-737), add:

```kotlin
        (root["new_arrival"] as? Map<*, *>)?.let { o ->
            newArrival = newArrival.copy(
                enabled = (o["enabled"] as? Boolean) ?: newArrival.enabled,
                maxAgeDays = o.num("max_age_days") { it.toInt() } ?: newArrival.maxAgeDays,
                suppressTag = (o["suppress_tag"] as? String) ?: newArrival.suppressTag,
                forceTag = (o["force_tag"] as? String) ?: newArrival.forceTag,
            )
        }
```

`activatedAt` is deliberately absent — it is owned by `DbNewArrivalSource`, never by YAML.

Finally, pass it through in the settings construction beside `p5Ratchet = p5Ratchet,` (line 809):

```kotlin
        newArrival = newArrival,
```

- [ ] **Step 6: Build and run the full suite**

Run: `cd prioritarr && ./gradlew :backend:test`
Expected: PASS, and the project compiles with the new constructor parameters threaded through.

- [ ] **Step 7: Commit**

```bash
git add prioritarr/backend/src/main/kotlin/org/yoshiz/app/prioritarr/backend/app/ prioritarr/backend/src/main/kotlin/org/yoshiz/app/prioritarr/backend/schemas/V2.kt prioritarr/backend/src/main/kotlin/org/yoshiz/app/prioritarr/backend/api/v2/V2Routes.kt prioritarr/backend/src/main/kotlin/org/yoshiz/app/prioritarr/backend/config/Settings.kt prioritarr/backend/src/main/kotlin/org/yoshiz/app/prioritarr/backend/priority/PriorityService.kt
git commit -m "feat(api): expose the new-arrival boost settings endpoint"
```

---

### Task 6: Settings card in the UI

**Files:**
- Modify: `prioritarr/frontend/src/hooks/queries.ts` (query + mutation for `/settings/new-arrival`)
- Modify: `prioritarr/frontend/src/pages/SettingsPage.tsx` (card)

**Interfaces:**
- Consumes: `GET/PUT/DELETE /api/v2/settings/new-arrival` from Task 5
- Produces: nothing consumed by later tasks

- [ ] **Step 1: Add the query hooks**

In `queries.ts`, immediately after `useResetP5Ratchet` (line 437):

```ts
// New-arrival boost — lifts a freshly added series to P1 until its first
// season is on disk. Live-editable; takes effect on the next priority
// refresh (no restart).
export interface NewArrivalSettings {
  enabled: boolean
  maxAgeDays: number
  suppressTag: string
  forceTag: string
  activatedAt: string | null
}

export function useNewArrival() {
  return useQuery({
    queryKey: ['new-arrival'],
    queryFn: () => rawFetch<NewArrivalSettings>('/api/v2/settings/new-arrival'),
    refetchInterval: 10_000,
  })
}
export function useSaveNewArrival() {
  const qc = useQueryClient()
  return useMutation({
    mutationFn: (next: NewArrivalSettings) =>
      rawFetch<void>('/api/v2/settings/new-arrival', {
        method: 'PUT', body: JSON.stringify(next),
      }),
    onSuccess: () => qc.invalidateQueries({ queryKey: ['new-arrival'] }),
  })
}
export function useResetNewArrival() {
  const qc = useQueryClient()
  return useMutation({
    mutationFn: () => rawFetch<void>('/api/v2/settings/new-arrival', { method: 'DELETE' }),
    onSuccess: () => qc.invalidateQueries({ queryKey: ['new-arrival'] }),
  })
}
```

- [ ] **Step 2: Add the card**

In `SettingsPage.tsx`, add a card beside the P5-ratchet one. Copy the P5-ratchet card's JSX wrapper (heading, description paragraph, field rows, save/reset buttons) so the layout matches, and fill it with these fields and this copy:

- **Heading:** `New-arrival boost`
- **Description:** "A series you just added has nothing watched and everything missing, so it would otherwise fall to P5 — the band that downloads last. This lifts it to P1 until its first season is complete. The boost is the default: anything you add from Seerr, the Plex watchlist or the Sonarr UI gets it. A bulk import script opts out by tagging the series."
- **Toggle:** `enabled`
- **Number input:** `maxAgeDays`, `min={1}`, label "Eligibility window (days)", helper "Also the backstop: a season 1 with an unobtainable episode cannot hold P1 past this."
- **Text input:** `suppressTag`, label "Suppress tag"
- **Text input:** `forceTag`, label "Force tag", helper "Overrides the window and the suppress tag — but never the activation window."
- **Read-only:** `activatedAt`, label "Activation window", helper "Series added before this are never boosted. This is what stops your existing library being promoted when you enable the feature."
- **Button:** "Reset activation window", calling
  `save({ ...current, activatedAt: new Date().toISOString() })`

Wire the three hooks from Step 1 exactly as the P5-ratchet card wires `useP5Ratchet` / `useSaveP5Ratchet` / `useResetP5Ratchet`.

- [ ] **Step 3: Verify in the browser**

Run the frontend dev server as the repo's README describes, open Settings, toggle the feature, confirm `activatedAt` appears and survives a page reload, and confirm "Reset activation window" moves it.

- [ ] **Step 4: Commit**

```bash
git add prioritarr/frontend/src/hooks/queries.ts prioritarr/frontend/src/pages/SettingsPage.tsx
git commit -m "feat(ui): add the new-arrival boost settings card"
```

---

### Task 7: Documentation and Seerr tag stamping

**Files:**
- Modify: `README.md` (config reference, and the priority decision graph in the "Priority decision graph" section)
- Modify: `D:\docker\media-stack-v3.yml` (prioritarr env block — separate repo, separate commit)

**Interfaces:**
- Consumes: the env var name from Task 5
- Produces: nothing

- [ ] **Step 1: Update the README decision graph**

Add the new first-match branch to the mermaid graph after the `G0` "nothing to download" node, so the documented cascade matches the code:

```
    G0 -->|no| GNA{new arrival?<br/>enabled AND added > activatedAt<br/>AND within maxAgeDays<br/>AND season 1 incomplete<br/>AND not suppressed}
    GNA -->|yes| PNA([**P1** New arrival])
    GNA -->|no| G1{...}
```

Re-point the existing `G0 -->|no| G1` edge to `GNA`.

- [ ] **Step 2: Document the config**

Add `NewArrivalConfig` to the README's configuration reference with the same table shape the other configs use, including `PRIORITARR_NEW_ARRIVAL_BOOST_ENABLED` in the env-vars list, and state plainly that boost is the default and the bulk script opts out.

- [ ] **Step 3: Commit the prioritarr docs**

```bash
git add README.md
git commit -m "docs: document the new-arrival boost"
```

- [ ] **Step 4: Enable the toggle in the stack**

In `D:\docker\media-stack-v3.yml`, in the prioritarr `environment:` block, add with a comment explaining the activation-window safeguard:

```yaml
      # New-arrival boost. A series added from Seerr, the Plex watchlist or
      # the Sonarr UI has watched=0 and everything missing, so it matched no
      # engagement gate and fell to the P5 catch-all -- swept last, paused
      # whenever a P1 is in flight. The boost lifts it to P1 until season 1
      # is on disk. Boost is the DEFAULT; the bulk import script opts out
      # with the `prioritarr:bulk` Sonarr tag. An activation timestamp is
      # stamped on first enable so the 525 pre-existing series are never
      # promoted.
      PRIORITARR_NEW_ARRIVAL_BOOST_ENABLED: "true"
```

- [ ] **Step 5: Configure the Seerr tag (manual, in the Seerr UI)**

On both Sonarr entries in Seerr → Settings → Services, set **Tags** to `seerr`. This does not affect the boost decision — it makes the origin visible in Sonarr and the prioritarr UI, and lets a future rule treat Seerr-originated adds differently without a migration.

Confirm again while you are there that **"Search for missing episodes" is OFF** on both entries. With it on, Sonarr grabs every season the moment Seerr adds the show and the boost is decorative.

- [ ] **Step 6: Commit the stack change**

```bash
cd /d/docker
git add media-stack-v3.yml
git commit -m "feat(prioritarr): enable the new-arrival boost"
```

---

## Rollout verification

The spec calls for proof that the change is additive on the live library.
`GET /api/v2/stats` returns the per-band counts, so this is a real
before/after comparison rather than an eyeball.

- [ ] **Capture the baseline before deploying**

```bash
curl -s -H "X-Api-Key: $PRIORITARR_API_KEY" http://localhost:8000/api/v2/stats \
  | python -c "import sys,json; d=json.load(sys.stdin)['priorityDistribution']; print(json.dumps(d, sort_keys=True))" \
  > /tmp/prio-before.json
cat /tmp/prio-before.json
```

- [ ] **Deploy**

```bash
cd /d/git/prioritarr && ./scripts/build-image.ps1
cd /d/docker && docker compose -f media-stack-v3.yml up -d --no-deps --force-recreate prioritarr
```

- [ ] **Feature disabled: distribution must be identical**

Wait for one priority-refresh cycle (30 min) or trigger a refresh from the UI, then:

```bash
curl -s -H "X-Api-Key: $PRIORITARR_API_KEY" http://localhost:8000/api/v2/stats \
  | python -c "import sys,json; d=json.load(sys.stdin)['priorityDistribution']; print(json.dumps(d, sort_keys=True))" \
  > /tmp/prio-after.json
diff /tmp/prio-before.json /tmp/prio-after.json && echo "IDENTICAL"
```

Expected: `IDENTICAL`. Any difference means the branch is not additive — stop and investigate before enabling.

- [ ] **Enable and confirm the activation gate holds**

Flip the toggle in the Settings card, confirm `activatedAt` appears, then re-run the stats comparison above. Expected: still `IDENTICAL`, because every one of the 525 existing series was added before `activatedAt`. This is the single most important check in the rollout — if the distribution moves here, the activation gate is broken and the library is about to stampede into P1.

- [ ] **End to end**

Add one show through Seerr. Confirm it shows `P1 New arrival` in the UI with a reason string carrying `added=`, that the backfill sweep logs `[backfill-p1p2] triggered: series <id> eps [...]` for S01E01–E05 in air-date order, and that the series drops back into the normal cascade once season 1 is complete.
