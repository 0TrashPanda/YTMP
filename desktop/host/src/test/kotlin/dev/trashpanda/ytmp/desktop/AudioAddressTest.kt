package dev.trashpanda.ytmp.desktop

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** The window's audio player on Linux gets songs from the host itself, with a key for that alone. */
class AudioAddressTest {
    private fun host(dir: File) = DesktopHost(
        DesktopHost.Config(port = 5000, key = "app-key", dir = dir, windowBase = "ytmphost://localhost", moduleUrl = "http://127.0.0.1:1", moduleKey = "m", device = "d1"),
    )

    @Test
    fun `its key opens songs and nothing else`() = testApplication {
        val dir = Files.createTempDirectory("ytmp-audio").toFile()
        val host = host(dir)
        application { with(host) { module() } }
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/desktop/audio-address").status)
        val answer = client.get("/api/desktop/audio-address") { header(HttpHeaders.Authorization, "Bearer app-key") }.bodyAsText()
        val address = Json.decodeFromString<DesktopHost.AudioAddress>(answer)
        assertEquals("http://127.0.0.1:5000/api/audio/", address.base)
        assertNotEquals("app-key", address.key)

        val song = client.get("/api/audio/ytm%3Aabc/saved?key=${address.key}")
        assertEquals(HttpStatusCode.OK, song.status)
        assertEquals(listOf("*"), song.headers.getAll(HttpHeaders.AccessControlAllowOrigin))
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/audio/ytm%3Aabc/saved").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/audio/ytm%3Aabc/saved?key=wrong").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/cache?key=${address.key}").status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("/api/cache/clear?key=${address.key}").status)
        // The host started again while the window is open: the same key.
        assertEquals(answer, testAnswer(host(Files.createTempDirectory("ytmp-audio").toFile())))
        dir.deleteRecursively()
    }

    private fun testAnswer(host: DesktopHost): String {
        var answer = ""
        testApplication {
            application { with(host) { module() } }
            answer = client.get("/api/desktop/audio-address") { header(HttpHeaders.Authorization, "Bearer app-key") }.bodyAsText()
        }
        return answer
    }
}
