package social.tbone.media.blossom

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Progress reporting during a Blossom upload. The bytes on the wire must be
 * exactly the file whether or not anyone is listening, and a listener must get
 * reports that only move forward and end at the file size.
 */
class BlossomClientProgressTest {

    @Test
    fun `progress ends at the file size and never exceeds it`() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"url":"https://srv.example/blob","sha256":"abc"}"""))
        server.start()
        val file = tempFile(700 * 1024)
        try {
            val updates = mutableListOf<Pair<Long, Long>>()
            val hash = BlossomClient.sha256Hex(file)

            BlossomClient(OkHttpClient()).upload(
                file = file,
                mime = "application/octet-stream",
                serverBaseUrl = server.url("/").toString().trimEnd('/'),
                authHeader = "Nostr token",
                hash = hash,
                onProgress = { sent, total -> updates += sent to total },
            )

            val recorded = server.takeRequest()
            assertEquals("PUT", recorded.method)
            assertEquals("/upload", recorded.path)
            val body: Buffer = recorded.body
            assertEquals(file.length(), body.size)
            assertEquals(file.length().toString(), recorded.getHeader("Content-Length"))
            assertEquals(hash, recorded.getHeader("X-SHA-256"))
            assertArrayEquals(file.readBytes(), body.readByteArray())

            assertTrue("at least the final report is expected", updates.isNotEmpty())
            assertTrue(updates.all { it.second == file.length() })
            assertTrue(updates.all { it.first in 0..it.second })
            assertTrue(updates.zipWithNext().all { (earlier, later) -> earlier.first <= later.first })
            assertEquals(file.length() to file.length(), updates.last())
        } finally {
            server.shutdown()
            file.delete()
        }
    }

    @Test
    fun `without a listener the uploaded bytes are identical`() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody("""{"url":"https://srv.example/blob"}"""))
        server.start()
        val file = tempFile(150 * 1024)
        try {
            val result = BlossomClient(OkHttpClient()).upload(
                file = file,
                mime = "image/jpeg",
                serverBaseUrl = server.url("/").toString().trimEnd('/'),
                authHeader = "Nostr token",
                hash = BlossomClient.sha256Hex(file),
            )

            assertEquals("https://srv.example/blob", result.url)
            val body: Buffer = server.takeRequest().body
            assertEquals(file.length(), body.size)
            assertArrayEquals(file.readBytes(), body.readByteArray())
        } finally {
            server.shutdown()
            file.delete()
        }
    }

    private fun tempFile(size: Int): File = File.createTempFile("blossom-progress", ".bin").apply {
        writeBytes(ByteArray(size) { (it % 251).toByte() })
    }
}
