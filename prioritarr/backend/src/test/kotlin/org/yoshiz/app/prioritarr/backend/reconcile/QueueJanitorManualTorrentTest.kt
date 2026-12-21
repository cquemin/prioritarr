package org.yoshiz.app.prioritarr.backend.reconcile

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class QueueJanitorManualTorrentTest {
    private fun t(json: String) = Json.parseToJsonElement(json).jsonObject

    @Test
    fun `manual category is user managed`() {
        assertTrue(isUserManagedTorrent(t("""{"hash":"a","category":"manual","tags":""}""")))
        assertTrue(isUserManagedTorrent(t("""{"hash":"a","category":"Manual"}""")))
    }

    @Test
    fun `keep tag is user managed among other tags`() {
        assertTrue(isUserManagedTorrent(t("""{"hash":"a","category":"tv-sonarr","tags":"foo, prioritarr:keep"}""")))
    }

    @Test
    fun `sonarr torrent is not user managed`() {
        assertFalse(isUserManagedTorrent(t("""{"hash":"a","category":"tv-sonarr","tags":"rakshasa"}""")))
        assertFalse(isUserManagedTorrent(t("""{"hash":"a"}""")))
    }
}
