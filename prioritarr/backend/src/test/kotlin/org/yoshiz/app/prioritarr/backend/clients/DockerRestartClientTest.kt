package org.yoshiz.app.prioritarr.backend.clients

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class DockerRestartClientTest {
    @Test fun restartContainer_posts_to_docker_restart_endpoint() = runTest {
        var path: String? = null
        var method: HttpMethod? = null
        val engine = MockEngine { req ->
            path = req.url.encodedPath
            method = req.method
            respond("", HttpStatusCode.NoContent)
        }
        val client = DockerRestartClient("http://dockerproxy:2375", HttpClient(engine))

        client.restartContainer("sonarr")

        assertEquals(HttpMethod.Post, method)
        assertEquals("/containers/sonarr/restart", path)
    }

    @Test fun startContainer_accepts_204_and_304_but_surfaces_errors() = runTest {
        var status = HttpStatusCode.NoContent
        var path: String? = null
        val engine = MockEngine { req ->
            path = req.url.encodedPath
            respond("""{"message":"cannot join network of a non running container"}""", status)
        }
        val client = DockerRestartClient("http://dockerproxy:2375", HttpClient(engine))

        client.startContainer("qbittorrent")
        assertEquals("/containers/qbittorrent/start", path)
        status = HttpStatusCode.NotModified
        client.startContainer("qbittorrent")
        status = HttpStatusCode.InternalServerError
        assertFailsWith<IllegalStateException> { client.startContainer("qbittorrent") }
    }

    @Test fun inspectContainer_maps_state_and_network_mode() = runTest {
        val body = """
            {"Id":"afd57958c171","State":{"Status":"exited","Running":false,"ExitCode":255},
             "HostConfig":{"NetworkMode":"container:afd57958c171","RestartPolicy":{"Name":"unless-stopped"}}}
        """.trimIndent()
        val engine = MockEngine { req ->
            if (req.url.encodedPath == "/containers/qbittorrent/json") respond(body, HttpStatusCode.OK)
            else respond("""{"message":"No such container"}""", HttpStatusCode.NotFound)
        }
        val client = DockerRestartClient("http://dockerproxy:2375", HttpClient(engine))

        val s = client.inspectContainer("qbittorrent")!!
        assertEquals("afd57958c171", s.id)
        assertEquals(false, s.running)
        assertEquals("exited", s.status)
        assertEquals("container:afd57958c171", s.networkMode)
        assertNull(client.inspectContainer("missing"))
    }
}
