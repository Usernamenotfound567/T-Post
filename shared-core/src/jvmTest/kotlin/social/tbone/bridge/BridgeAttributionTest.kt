package social.tbone.bridge

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import social.tbone.nostr.UnsignedEvent

class BridgeAttributionTest {

    @Test
    fun `line names the platform and T-Post`() {
        assertEquals("Bridged from Facebook by T-Post", BridgeAttribution.line("FACEBOOK"))
        assertEquals("Bridged from Bluesky by T-Post", BridgeAttribution.line("BLUESKY"))
        assertEquals("Bridged from Substack by T-Post", BridgeAttribution.line("SUBSTACK"))
        assertEquals("Bridged from MySpace by T-Post", BridgeAttribution.line("MYSPACE"))
        assertEquals("Bridged from Telegram by T-Post", BridgeAttribution.line("TELEGRAM"))
        assertEquals("Bridged from Harbor by T-Post", BridgeAttribution.line("HARBOR"))
        // A bridge created before Mastodon was removed still names its platform.
        assertEquals("Bridged from Mastodon by T-Post", BridgeAttribution.line("MASTODON"))
    }

    @Test
    fun `unknown platform ids fall back to the stored id or a generic name`() {
        // An id this build does not know is shown as stored rather than hidden.
        assertEquals("Bridged from newthing by T-Post", BridgeAttribution.line("newthing"))
        assertEquals("Bridged from another platform by T-Post", BridgeAttribution.line(" "))
        assertEquals("Bridged from another platform by T-Post", BridgeAttribution.line(null))
    }

    @Test
    fun `profile about puts the attribution line before the source bio`() {
        assertEquals(
            "Bridged from Facebook by T-Post\n\nWe explore the universe.",
            BridgeAttribution.profileAbout("FACEBOOK", "  We explore the universe.  "),
        )
    }

    @Test
    fun `profile about is just the line when the source has no bio`() {
        assertEquals("Bridged from Telegram by T-Post", BridgeAttribution.profileAbout("TELEGRAM", ""))
        assertEquals("Bridged from Telegram by T-Post", BridgeAttribution.profileAbout("TELEGRAM", null))
    }

    @Test
    fun `re-publishing a profile never doubles the line`() {
        val once = BridgeAttribution.profileAbout("FACEBOOK", "Hello")!!
        val twice = BridgeAttribution.profileAbout("FACEBOOK", once)

        assertEquals(once, twice)
    }

    @Test
    fun `a different bridge's line in the source bio is kept`() {
        val about = BridgeAttribution.profileAbout("FACEBOOK", "Bridged from Mastodon by other.bridge\n\nHello")!!

        assertTrue(about.startsWith("Bridged from Facebook by T-Post\n\n"))
        assertTrue(about.contains("Bridged from Mastodon by other.bridge"))
    }

    @Test
    fun `protocol is a lower-case NIP-48 name`() {
        assertEquals("facebook", BridgeAttribution.protocol("FACEBOOK"))
        assertEquals("bluesky", BridgeAttribution.protocol("BLUESKY"))
    }

    @Test
    fun `source object id prefers the permalink and otherwise mints a stable urn`() {
        assertEquals(
            "https://www.facebook.com/NASA/posts/1",
            BridgeAttribution.sourceObjectId("FACEBOOK", "https://www.facebook.com/NASA/posts/1", "abc"),
        )
        assertEquals(
            "urn:tpost-bridge:harbor:abc",
            BridgeAttribution.sourceObjectId("HARBOR", null, "abc"),
        )
        assertEquals(
            "urn:tpost-bridge:harbor:abc",
            BridgeAttribution.sourceObjectId("HARBOR", "not a url", "abc"),
        )
    }

    @Test
    fun `decorate adds the proxy tag exactly once and never a client tag`() {
        val base = UnsignedEvent(
            pubkey = "a".repeat(64),
            createdAt = 1L,
            kind = 1,
            tags = listOf(tag("t", "space")),
            content = "hello",
        )

        val once = BridgeAttribution.decorate(base, "BLUESKY", "https://bsky.app/post/1")
        val twice = BridgeAttribution.decorate(once, "BLUESKY", "https://bsky.app/post/1")

        assertEquals(listOf(tag("t", "space"), tag("proxy", "https://bsky.app/post/1", "bluesky")), once.tags)
        assertEquals(once, twice)
    }

    @Test
    fun `decorate leaves an existing proxy and any client tag alone`() {
        val base = UnsignedEvent(
            pubkey = "a".repeat(64),
            createdAt = 1L,
            kind = 1,
            tags = listOf(tag("client", "Someone"), tag("proxy", "https://x.test/orig", "web")),
            content = "hello",
        )

        assertEquals(base, BridgeAttribution.decorate(base, "FACEBOOK", "https://x.test/1"))
    }

    private fun tag(vararg values: String): JsonArray = buildJsonArray {
        values.forEach { add(JsonPrimitive(it)) }
    }
}
