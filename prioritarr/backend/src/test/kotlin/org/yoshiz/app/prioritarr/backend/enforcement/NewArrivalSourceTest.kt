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
