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
