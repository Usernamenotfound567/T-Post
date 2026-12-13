package social.tbone.media.blossom

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BlossomServerPoolTest {

    private val identity: (List<String>) -> List<String> = { it }
    private val local = listOf("https://a.example", "https://b.example", "https://c.example")
    private val published = listOf("https://mine.example", "https://mine2.example")

    @Test
    fun `auto tries the default server first then the rest of the pool`() {
        val ordered = BlossomServerPool.orderedCandidates(
            pool = local,
            preferred = null,
            default = "https://c.example",
            shuffle = identity,
        )

        assertEquals(listOf("https://c.example", "https://a.example", "https://b.example"), ordered)
    }

    @Test
    fun `a default that is not in the pool is ignored`() {
        val ordered = BlossomServerPool.orderedCandidates(
            pool = local,
            preferred = null,
            default = "https://gone.example",
            shuffle = identity,
        )

        assertEquals(local, ordered)
    }

    @Test
    fun `an explicitly picked server is the only candidate`() {
        val ordered = BlossomServerPool.orderedCandidates(
            pool = local,
            preferred = "https://b.example/",
            default = "https://a.example",
            shuffle = identity,
        )

        assertEquals(listOf("https://b.example"), ordered)
    }

    @Test
    fun `an empty pool with no pick yields no candidates`() {
        assertTrue(BlossomServerPool.orderedCandidates(emptyList(), null, null, identity).isEmpty())
    }

    @Test
    fun `beaver mode uploads only to the published list`() = runBlocking {
        val candidates = BlossomServerPool.resolveUploadCandidates(
            preferredServer = null,
            beaverMode = true,
            localPool = local,
            defaultServer = "https://a.example",
            fetchPublished = { published },
            shuffle = identity,
        )

        assertEquals(published, candidates)
    }

    @Test
    fun `beaver mode falls back to the local list when the published list cannot be read`() = runBlocking {
        val candidates = BlossomServerPool.resolveUploadCandidates(
            preferredServer = null,
            beaverMode = true,
            localPool = local,
            defaultServer = "https://a.example",
            fetchPublished = { emptyList() },
            shuffle = identity,
        )

        assertEquals(local, candidates)
    }

    @Test
    fun `an explicit pick bypasses beaver mode without reading the published list`() = runBlocking {
        var fetchCalls = 0
        val candidates = BlossomServerPool.resolveUploadCandidates(
            preferredServer = "https://a.example",
            beaverMode = true,
            localPool = local,
            defaultServer = "https://a.example",
            fetchPublished = { fetchCalls++; published },
            shuffle = identity,
        )

        assertEquals(listOf("https://a.example"), candidates)
        assertEquals(0, fetchCalls)
    }

    @Test
    fun `without beaver mode the local pool is used and nothing is fetched`() = runBlocking {
        var fetchCalls = 0
        val candidates = BlossomServerPool.resolveUploadCandidates(
            preferredServer = null,
            beaverMode = false,
            localPool = local,
            defaultServer = "https://a.example",
            fetchPublished = { fetchCalls++; published },
            shuffle = identity,
        )

        assertEquals(listOf("https://a.example", "https://b.example", "https://c.example"), candidates)
        assertEquals(0, fetchCalls)
    }

    @Test
    fun `no servers at all yields no candidates for the uploader to report`() = runBlocking {
        assertTrue(
            BlossomServerPool.resolveUploadCandidates(
                preferredServer = null,
                beaverMode = false,
                localPool = emptyList(),
                defaultServer = null,
                fetchPublished = { emptyList() },
                shuffle = identity,
            ).isEmpty(),
        )
    }
}
