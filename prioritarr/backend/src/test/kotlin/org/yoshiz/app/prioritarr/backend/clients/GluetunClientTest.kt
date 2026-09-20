package org.yoshiz.app.prioritarr.backend.clients

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class GluetunClientTest {
    @Test fun forwardedPort_reads_port_field() = runTest {
        var path: String? = null
        val engine = MockEngine { req ->
            path = req.url.encodedPath
            respond("""{"port":38482}""", HttpStatusCode.OK)
        }
        assertEquals(38482, GluetunClient("http://vpn:8000/", HttpClient(engine)).forwardedPort())
        assertEquals("/v1/portforward", path)
    }

    @Test fun unauthorized_route_throws() = runTest {
        val engine = MockEngine { respond("Unauthorized", HttpStatusCode.Unauthorized) }
        assertFailsWith<IllegalStateException> { GluetunClient("http://vpn:8000", HttpClient(engine)).forwardedPort() }
    }
}
