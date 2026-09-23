package org.yoshiz.app.prioritarr.backend.connections

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.request.header
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import org.yoshiz.app.prioritarr.backend.ConnectionTestStatus
import org.yoshiz.app.prioritarr.backend.clients.QbitLoginGuard
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConnectionTesterQbitTest {

    /** Fake qBit: login answers per [login]; version requires the SID cookie. */
    private fun <T> withQbit(
        login: suspend io.ktor.server.application.ApplicationCall.() -> Unit,
        block: suspend (url: String, logins: AtomicInteger) -> T,
    ): T = runBlocking {
        val logins = AtomicInteger()
        val server = embeddedServer(Netty, port = 0) {
            routing {
                post("/api/v2/auth/login") { logins.incrementAndGet(); call.login() }
                get("/api/v2/app/version") {
                    if (call.request.header("Cookie")?.contains("QBT_SID_6880=abc") == true) {
                        call.respondText("v5.2.3")
                    } else call.respond(HttpStatusCode.Forbidden, "Forbidden")
                }
            }
        }.start(wait = false)
        try {
            val port = (server as NettyApplicationEngine).resolvedConnectors().first().port
            block("http://localhost:$port", logins)
        } finally { server.stop(0, 0) }
    }

    private val qbit52Ok: suspend io.ktor.server.application.ApplicationCall.() -> Unit = {
        response.header("Set-Cookie", "QBT_SID_6880=abc; HttpOnly; SameSite=Lax; path=/")
        respond(HttpStatusCode.NoContent)
    }
    private val fails: suspend io.ktor.server.application.ApplicationCall.() -> Unit = {
        respondText("Fails.", ContentType.Text.Plain)
    }

    @Test
    fun `qbit 5_2 empty 204 login is connected and reports the version`() =
        withQbit(qbit52Ok) { url, _ ->
            val guard = QbitLoginGuard()
            val r = testQbit(url, "admin", "pw", guard = guard)
            assertTrue(r.ok, r.detail)
            assertEquals(ConnectionTestStatus.CONNECTED.wire, r.status)
            assertEquals("v5.2.3", r.version)
        }

    @Test
    fun `legacy 200 Ok login is still connected`() =
        withQbit({ respondText("Ok.", ContentType.Text.Plain) }) { url, _ ->
            assertTrue(testQbit(url, "admin", "pw", guard = QbitLoginGuard()).ok)
        }

    @Test
    fun `stops calling qbit after three rejected logins and says why`() =
        withQbit(fails) { url, logins ->
            val guard = QbitLoginGuard()
            repeat(2) {
                assertEquals(ConnectionTestStatus.AUTH_FAILED.wire, testQbit(url, "admin", "bad", guard = guard).status)
            }
            val third = testQbit(url, "admin", "bad", guard = guard)
            assertEquals(ConnectionTestStatus.LOGIN_PAUSED.wire, third.status)
            assertTrue(third.detail!!.contains("3 failed attempts"))

            // Automatic (page-load) tests no longer reach qBit at all.
            val auto = testQbit(url, "admin", "bad", guard = guard)
            assertEquals(ConnectionTestStatus.LOGIN_PAUSED.wire, auto.status)
            assertEquals(3, logins.get())
        }

    @Test
    fun `an explicit test gets one attempt while paused and success clears the pause`() {
        val guard = QbitLoginGuard()
        repeat(3) { guard.recordFailure("username or password rejected") }
        withQbit(qbit52Ok) { url, logins ->
            val r = testQbit(url, "admin", "fixed", manual = true, guard = guard)
            assertTrue(r.ok, r.detail)
            assertEquals(1, logins.get())
            assertFalse(guard.isPaused())
        }
    }

    @Test
    fun `unreachable host does not count as a failed login`() = runBlocking {
        val guard = QbitLoginGuard()
        repeat(5) {
            assertEquals(ConnectionTestStatus.CONNECTION_FAILED.wire, testQbit("http://localhost:1", "a", "b", guard = guard).status)
        }
        assertEquals(0, guard.failureCount())
    }
}
