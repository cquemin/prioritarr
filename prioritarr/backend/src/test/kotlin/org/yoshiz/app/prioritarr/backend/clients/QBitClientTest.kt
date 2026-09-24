package org.yoshiz.app.prioritarr.backend.clients

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class QBitClientTest {

    @Test
    fun `getTorrents parses json list`() = runTest {
        val urls = mutableListOf<String>()
        val engine = MockEngine { req ->
            urls += req.url.toString()
            respond(
                ByteReadChannel("""[{"hash":"abc","name":"t1"}]"""),
                HttpStatusCode.OK,
                headersOf("Content-Type", ContentType.Application.Json.toString()),
            )
        }
        val http = HttpClient(engine) { install(ContentNegotiation) { json() } }
        val client = QBitClient("http://vpn:8080", http = http)
        val torrents = client.getTorrents()
        assertEquals(1, torrents.size)
        assertEquals("abc", torrents[0].jsonObject["hash"]!!.jsonPrimitive.content)
        assertTrue(urls[0].endsWith("/api/v2/torrents/info"))
    }

    @Test
    fun `re-logs in on 403 even after an earlier successful login`() = runTest {
        // A qBittorrent restart invalidates the session cookie; every call
        // after that gets 403 until prioritarr logs in again.
        var logins = 0
        var sessionValid = false
        val engine = MockEngine { req ->
            when {
                req.url.encodedPath.endsWith("/auth/login") -> { logins++; sessionValid = true; respond("Ok.", HttpStatusCode.OK) }
                !sessionValid -> respond("Forbidden", HttpStatusCode.Forbidden)
                else -> respond("v5.2.3", HttpStatusCode.OK)
            }
        }
        val http = HttpClient(engine) { expectSuccess = true }
        val client = QBitClient("http://vpn:6880", "admin", "pw", http)

        client.ping()
        assertEquals(1, logins)
        sessionValid = false // qBittorrent restarted
        client.ping()
        assertEquals(2, logins)
    }

    @Test
    fun `accepts qbit 5_2's empty 204 login`() = runTest {
        var sessionValid = false
        val engine = MockEngine { req ->
            when {
                req.url.encodedPath.endsWith("/auth/login") -> { sessionValid = true; respond("", HttpStatusCode.NoContent) }
                !sessionValid -> respond("Forbidden", HttpStatusCode.Forbidden)
                else -> respond("v5.2.3", HttpStatusCode.OK)
            }
        }
        val guard = QbitLoginGuard()
        val client = QBitClient("http://vpn:6880", "admin", "pw", HttpClient(engine) { expectSuccess = true }, guard)
        client.ping()
        assertEquals(0, guard.failureCount())
    }

    @Test
    fun `stops logging in after three rejections and surfaces the reason`() = runTest {
        var logins = 0
        val engine = MockEngine { req ->
            if (req.url.encodedPath.endsWith("/auth/login")) { logins++; respond("Fails.", HttpStatusCode.OK) }
            else respond("Forbidden", HttpStatusCode.Forbidden)
        }
        val guard = QbitLoginGuard()
        val client = QBitClient("http://vpn:6880", "admin", "stale", HttpClient(engine) { expectSuccess = true }, guard)

        repeat(5) { assertFailsWith<QbitAuthException> { client.ping() } }

        assertEquals(3, logins, "qBit bans the IP at 5 failures; we must stop at 3")
        val e = assertFailsWith<QbitAuthException> { client.ping() }
        assertTrue(e.message!!.contains("Stopped logging in"))
    }

    @Test
    fun `pause and resume use qbit 5's stop and start`() = runTest {
        val paths = mutableListOf<String>()
        val engine = MockEngine { req ->
            val path = req.url.encodedPath
            paths += path
            // qBit 5.x: the legacy endpoints are gone.
            if (path.endsWith("/torrents/pause") || path.endsWith("/torrents/resume")) respond("", HttpStatusCode.NotFound)
            else respond("", HttpStatusCode.OK)
        }
        val client = QBitClient("http://vpn:6880", http = HttpClient(engine) { expectSuccess = true }, loginGuard = QbitLoginGuard())
        client.pause(listOf("a"))
        client.resume(listOf("a"))
        assertEquals(listOf("/api/v2/torrents/stop", "/api/v2/torrents/start"), paths)
    }

    @Test
    fun `falls back to pause and resume on qbit 4`() = runTest {
        val paths = mutableListOf<String>()
        val engine = MockEngine { req ->
            val path = req.url.encodedPath
            paths += path
            if (path.endsWith("/torrents/stop") || path.endsWith("/torrents/start")) respond("", HttpStatusCode.NotFound)
            else respond("", HttpStatusCode.OK)
        }
        val client = QBitClient("http://vpn:6880", http = HttpClient(engine) { expectSuccess = true }, loginGuard = QbitLoginGuard())
        client.pause(listOf("a"))
        client.resume(listOf("a"))
        assertEquals(
            listOf("/api/v2/torrents/stop", "/api/v2/torrents/pause", "/api/v2/torrents/start", "/api/v2/torrents/resume"),
            paths,
        )
    }

    @Test
    fun `listen port is read from preferences and written via setPreferences`() = runTest {
        var posted: String? = null
        val engine = MockEngine { req ->
            if (req.url.encodedPath.endsWith("/app/preferences")) {
                respond(
                    ByteReadChannel("""{"listen_port":48601,"dht":true}"""),
                    HttpStatusCode.OK,
                    headersOf("Content-Type", ContentType.Application.Json.toString()),
                )
            } else {
                posted = (req.body as io.ktor.client.request.forms.FormDataContent).formData["json"]
                respond("", HttpStatusCode.OK)
            }
        }
        val http = HttpClient(engine) { install(ContentNegotiation) { json() } }
        val client = QBitClient("http://vpn:6880", http = http)

        assertEquals(48601, client.getListenPort())
        client.setListenPort(38482)
        assertEquals("""{"listen_port":38482}""", posted)
    }
}
