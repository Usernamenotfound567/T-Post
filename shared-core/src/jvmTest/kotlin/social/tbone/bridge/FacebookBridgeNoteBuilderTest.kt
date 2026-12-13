package social.tbone.bridge

import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import social.tbone.nostr.EventKind

class FacebookBridgeNoteBuilderTest {

    private val dummyPubkey = "0".repeat(64)

    @Test
    fun buildsKind1WithBlossomImagesImetaAndHashtags() {
        val post = FacebookPostData(
            fingerprint = "abc123",
            createdAtSec = 1_795_000_000L,
            text = "Launching into #Space with #NASA!",
            permalinkUrl = "https://www.facebook.com/NASA/posts/1",
            imageUrls = listOf("https://scontent.example.net/orig.jpg"),
        )
        val media = listOf(
            UploadedBridgeMedia(
                url = "https://blossom.example/deadbeef.jpg",
                mime = "image/jpeg",
                sha256 = "deadbeef",
                sizeBytes = 12345L,
                width = 1200,
                height = 800,
            ),
        )

        val note = FacebookBridgeNoteBuilder.buildNote(
            pubkey = dummyPubkey,
            post = post,
            uploadedMedia = media,
            includeSourceLink = false,
            timestampMode = BridgeTimestampMode.MATCHED_TIME,
            nowSec = 1_795_000_600L,
        )

        assertEquals(EventKind.TEXT_NOTE, note.kind)
        assertEquals(1_795_000_000L, note.createdAt)
        assertTrue(note.content.contains("Launching into #Space with #NASA!"))
        assertTrue(note.content.contains("https://blossom.example/deadbeef.jpg"))
        assertFalse(note.content.contains("facebook.com"))

        val imeta = note.tags.firstOrNull { it[0].jsonPrimitive.content == "imeta" }
        assertTrue(imeta != null)
        val imetaValues = imeta!!.map { it.jsonPrimitive.content }
        assertTrue("url https://blossom.example/deadbeef.jpg" in imetaValues)
        assertTrue("m image/jpeg" in imetaValues)
        assertTrue("x deadbeef" in imetaValues)
        assertTrue("dim 1200x800" in imetaValues)

        val hashtags = note.tags
            .filter { it[0].jsonPrimitive.content == "t" }
            .map { it[1].jsonPrimitive.content }
        assertEquals(listOf("space", "nasa"), hashtags)
    }

    @Test
    fun includesSharedAttributionAndOptionalSourceLinkAndClampsOldTimestamp() {
        val post = FacebookPostData(
            fingerprint = "def456",
            createdAtSec = 1_700_000_000L, // old post (>24h ago)
            text = "",
            sharedAuthor = "NASA Solar System",
            sharedText = "Send your name to Titan!",
            permalinkUrl = "https://www.facebook.com/NASA",
        )
        val now = 1_795_200_000L

        val note = FacebookBridgeNoteBuilder.buildNote(
            pubkey = dummyPubkey,
            post = post,
            uploadedMedia = emptyList(),
            includeSourceLink = true,
            nowSec = now,
        )

        assertEquals(now, note.createdAt)
        assertTrue(note.content.contains("Shared from NASA Solar System:\nSend your name to Titan!"))
        assertTrue(note.content.contains("https://www.facebook.com/NASA"))
    }

    @Test
    fun buildsNip10PinnedCommentReplyWithRootTagAndUnwrappedLink() {
        val parentEventId = "a".repeat(64)
        val comment = FacebookPinnedCommentData(
            fingerprint = "cmt1",
            commentId = "222",
            createdAtSec = 1_795_000_030L,
            text = "Read the full story here #Breaking",
            extractedUrls = listOf("https://example.com/full-story"),
            isExplicitlyPinned = true,
        )
        val replyMedia = listOf(
            UploadedBridgeMedia(
                url = "https://blossom.example/cmt.jpg",
                mime = "image/jpeg",
                sha256 = "cafebabe",
                sizeBytes = 4096L,
                width = 640,
                height = 480,
            ),
        )

        val reply = FacebookBridgeNoteBuilder.buildPinnedCommentReply(
            pubkey = dummyPubkey,
            parentEventId = parentEventId,
            parentCreatedAtSec = 1_795_000_000L,
            comment = comment,
            uploadedMedia = replyMedia,
            relayHint = "wss://relay.damus.io",
            timestampMode = BridgeTimestampMode.MATCHED_TIME,
            nowSec = 1_795_000_600L,
        )

        assertEquals(EventKind.TEXT_NOTE, reply.kind)
        assertEquals(1_795_000_030L, reply.createdAt)
        assertTrue(reply.content.contains("Read the full story here #Breaking"))
        assertTrue(reply.content.contains("https://example.com/full-story"))
        assertTrue(reply.content.contains("https://blossom.example/cmt.jpg"))

        val eTag = reply.tags.first { it[0].jsonPrimitive.content == "e" }.map { it.jsonPrimitive.content }
        assertEquals(listOf("e", parentEventId, "wss://relay.damus.io", "root"), eTag)

        val pTag = reply.tags.first { it[0].jsonPrimitive.content == "p" }.map { it.jsonPrimitive.content }
        assertEquals(listOf("p", dummyPubkey), pTag)

        val imeta = reply.tags.first { it[0].jsonPrimitive.content == "imeta" }.map { it.jsonPrimitive.content }
        assertTrue("url https://blossom.example/cmt.jpg" in imeta)

        val hashtags = reply.tags
            .filter { it[0].jsonPrimitive.content == "t" }
            .map { it[1].jsonPrimitive.content }
        assertEquals(listOf("breaking"), hashtags)
    }
    @Test
    fun videoIsPublishedAsVideoNotAsItsPosterFrame() {
        val post = FacebookPostData(
            fingerprint = "vid001",
            createdAtSec = 1_795_000_000L,
            text = "A clip from the launch",
            permalinkUrl = "https://www.facebook.com/NASA/videos/42",
            videos = listOf(
                BridgeVideoAttachment(
                    pageUrl = "https://www.facebook.com/NASA/videos/42",
                    thumbnailUrl = "https://scontent.example.net/poster.jpg",
                ),
            ),
        )
        val media = listOf(
            UploadedBridgeMedia(
                url = "https://blossom.example/c0ffee.mp4",
                mime = "video/mp4",
                sha256 = "c0ffee",
                sizeBytes = 9_000_000L,
                width = 640,
                height = 360,
                kind = BridgeMediaKind.VIDEO,
                durationSeconds = 42.0,
                thumbnailUrl = "https://blossom.example/poster.jpg",
            ),
        )

        val note = FacebookBridgeNoteBuilder.buildNote(
            pubkey = dummyPubkey,
            post = post,
            uploadedMedia = media,
            nowSec = 1_795_000_600L,
        )

        val imeta = note.tags.single { it.first().jsonPrimitive.content == "imeta" }
            .map { it.jsonPrimitive.content }
        assertTrue("video mime must be attached", imeta.contains("m video/mp4"))
        assertTrue(imeta.contains("url https://blossom.example/c0ffee.mp4"))
        assertTrue(imeta.contains("dim 640x360"))
        assertTrue(imeta.contains("duration 42"))
        // The poster rides inside the video's imeta so clients render a player.
        assertTrue(imeta.contains("image https://blossom.example/poster.jpg"))
        assertEquals(1, note.tags.count { it.first().jsonPrimitive.content == "imeta" })
        assertTrue(note.content.contains("https://blossom.example/c0ffee.mp4"))
        assertEquals(EventKind.TEXT_NOTE, note.kind)
    }

    @Test
    fun postWithOnlyAVideoIsPublishable() {
        val post = FacebookPostData(
            fingerprint = "vid002",
            createdAtSec = 1_795_000_000L,
            videos = listOf(
                BridgeVideoAttachment(directUrl = "https://cdn.example.net/clip.mp4"),
            ),
        )
        assertTrue(post.hasPublishableContent)
        // A video with no usable URL is not publishable on its own.
        val broken = post.copy(videos = listOf(BridgeVideoAttachment(pageUrl = "not-a-url")))
        assertFalse(broken.hasPublishableContent)
    }

    @Test
    fun imetaDurationDropsTheTrailingDecimal() {
        val whole = FacebookBridgeNoteBuilder.imetaTag(
            UploadedBridgeMedia(
                url = "https://blossom.example/v.mp4",
                mime = "video/mp4",
                sha256 = "aa",
                kind = BridgeMediaKind.VIDEO,
                durationSeconds = 12.0,
            ),
        ).map { it.jsonPrimitive.content }
        assertTrue(whole.contains("duration 12"))

        val fractional = FacebookBridgeNoteBuilder.imetaTag(
            UploadedBridgeMedia(
                url = "https://blossom.example/v.mp4",
                mime = "video/mp4",
                sha256 = "aa",
                kind = BridgeMediaKind.VIDEO,
                durationSeconds = 12.34,
            ),
        ).map { it.jsonPrimitive.content }
        assertTrue(fractional.contains("duration 12.3"))
    }

    @Test
    fun imageMediaNeverGetsVideoFields() {
        val tag = FacebookBridgeNoteBuilder.imetaTag(
            UploadedBridgeMedia(
                url = "https://blossom.example/p.jpg",
                mime = "image/jpeg",
                sha256 = "bb",
                durationSeconds = 30.0,
                thumbnailUrl = "https://blossom.example/other.jpg",
            ),
        ).map { it.jsonPrimitive.content }
        assertFalse(tag.any { it.startsWith("duration ") })
        assertFalse(tag.any { it.startsWith("image ") })
    }

    @Test
    fun buildsNip23LongFormArticleForSubstackPosts() {
        val post = FacebookPostData(
            fingerprint = "long1",
            postId = "why-notes-are-not-articles",
            createdAtSec = 1_795_000_000L,
            text = "A short standfirst.",
            permalinkUrl = "https://newsletter.substack.com/p/why-notes-are-not-articles",
            longFormTitle = "Why notes are not articles",
            longFormBody = "## A heading\n\nBody text with #nostr inside.",
            longFormSummary = "A short standfirst.",
        )

        val event = FacebookBridgeNoteBuilder.buildLongFormNote(
            pubkey = dummyPubkey,
            post = post,
            includeSourceLink = true,
            nowSec = 1_795_000_100L,
        )

        assertEquals(EventKind.LONG_FORM_ARTICLE, event.kind)
        assertEquals(30023, event.kind)
        val tags = event.tags.map { row -> row.map { it.jsonPrimitive.content } }
        assertEquals("why-notes-are-not-articles", tags.first { it[0] == "d" }[1])
        assertEquals("Why notes are not articles", tags.first { it[0] == "title" }[1])
        assertEquals("A short standfirst.", tags.first { it[0] == "summary" }[1])
        assertEquals("1795000000", tags.first { it[0] == "published_at" }[1])
        assertEquals("nostr", tags.first { it[0] == "t" }[1])
        assertTrue(event.content.startsWith("## A heading"))
        assertTrue(event.content.contains("https://newsletter.substack.com/p/why-notes-are-not-articles"))
        // Addressable events must never be published as kind 1 notes.
        assertFalse(event.kind == EventKind.TEXT_NOTE)
    }

    @Test
    fun longFormDTagFallsBackToSlugifiedTitleThenFingerprint() {
        val titled = FacebookPostData(
            fingerprint = "fp1",
            createdAtSec = 1_795_000_000L,
            longFormTitle = "Hello, World!  Two",
            longFormBody = "Body",
        )
        assertEquals(
            "hello-world-two",
            FacebookBridgeNoteBuilder.articleIdentifier(titled, "Hello, World!  Two"),
        )
        val untitled = FacebookPostData(
            fingerprint = "0123456789abcdef0123456789abcdef",
            createdAtSec = 1_795_000_000L,
            longFormTitle = "!!!",
            longFormBody = "Body",
        )
        assertEquals(
            "0123456789abcdef0123456789abcdef",
            FacebookBridgeNoteBuilder.articleIdentifier(untitled, "!!!"),
        )
        // A post whose body is truncated to nothing still gets a title rather than a blank article.
        val titleless = FacebookBridgeNoteBuilder.buildLongFormNote(
            pubkey = dummyPubkey,
            post = FacebookPostData(fingerprint = "fp2", createdAtSec = 1_795_000_000L, longFormBody = "\n\n"),
            nowSec = 1_795_000_100L,
        )
        val titleTag = titleless.tags.first { it[0].jsonPrimitive.content == "title" }
        assertEquals("Untitled", titleTag[1].jsonPrimitive.content)
    }

    @Test
    fun timestampModeDefaultsToBridgedTimeAndMatchedKeepsOriginalTime() {
        val now = 1_795_200_000L
        val oldPost = FacebookPostData(
            fingerprint = "ts1",
            createdAtSec = 1_700_000_000L, // long before `now`
            text = "an old post",
        )

        // Default mode: the note carries the bridge time, whatever the source said.
        val bridged = FacebookBridgeNoteBuilder.buildNote(
            pubkey = dummyPubkey,
            post = oldPost,
            uploadedMedia = emptyList(),
            nowSec = now,
        )
        assertEquals(now, bridged.createdAt)

        // Matched mode: the original publication time survives, even for old posts.
        val matched = FacebookBridgeNoteBuilder.buildNote(
            pubkey = dummyPubkey,
            post = oldPost,
            uploadedMedia = emptyList(),
            timestampMode = BridgeTimestampMode.MATCHED_TIME,
            nowSec = now,
        )
        assertEquals(1_700_000_000L, matched.createdAt)

        // Matched falls back to bridge time when the source timestamp is missing.
        val noTime = FacebookPostData(fingerprint = "ts2", createdAtSec = 0L, text = "no timestamp")
        val fallback = FacebookBridgeNoteBuilder.buildNote(
            pubkey = dummyPubkey,
            post = noTime,
            uploadedMedia = emptyList(),
            timestampMode = BridgeTimestampMode.MATCHED_TIME,
            nowSec = now,
        )
        assertEquals(now, fallback.createdAt)

        // Matched tolerates small future clock skew but rejects impossible stamps.
        val skewed = FacebookPostData(fingerprint = "ts3", createdAtSec = now + 3600, text = "skew")
        val skewedNote = FacebookBridgeNoteBuilder.buildNote(
            pubkey = dummyPubkey,
            post = skewed,
            uploadedMedia = emptyList(),
            timestampMode = BridgeTimestampMode.MATCHED_TIME,
            nowSec = now,
        )
        assertEquals(now + 3600, skewedNote.createdAt)

        val brokenClock = FacebookPostData(fingerprint = "ts4", createdAtSec = now + 86_400, text = "broken")
        val brokenNote = FacebookBridgeNoteBuilder.buildNote(
            pubkey = dummyPubkey,
            post = brokenClock,
            uploadedMedia = emptyList(),
            timestampMode = BridgeTimestampMode.MATCHED_TIME,
            nowSec = now,
        )
        assertEquals(now, brokenNote.createdAt)
    }

    @Test
    fun longFormPublishedAtStaysOriginalWhileCreatedAtFollowsMode() {
        val now = 1_795_200_000L
        val post = FacebookPostData(
            fingerprint = "lf-ts",
            createdAtSec = 1_700_000_000L,
            longFormTitle = "Old essay",
            longFormBody = "Body",
        )

        val bridged = FacebookBridgeNoteBuilder.buildLongFormNote(
            pubkey = dummyPubkey,
            post = post,
            nowSec = now,
        )
        val matched = FacebookBridgeNoteBuilder.buildLongFormNote(
            pubkey = dummyPubkey,
            post = post,
            timestampMode = BridgeTimestampMode.MATCHED_TIME,
            nowSec = now,
        )

        assertEquals(now, bridged.createdAt)
        assertEquals(1_700_000_000L, matched.createdAt)
        // NIP-23 `published_at` always carries the original time, in both modes.
        for (event in listOf(bridged, matched)) {
            val publishedAt = event.tags
                .first { it[0].jsonPrimitive.content == "published_at" }[1]
                .jsonPrimitive.content
            assertEquals("1700000000", publishedAt)
        }
    }

    @Test
    fun notesCarryBridgedFromAttributionTagsForTheirPlatform() {
        val post = FacebookPostData(
            fingerprint = "attr1",
            createdAtSec = 1_795_000_000L,
            text = "Hello",
            permalinkUrl = "https://www.facebook.com/NASA/posts/1",
        )

        val note = FacebookBridgeNoteBuilder.buildNote(
            pubkey = dummyPubkey,
            post = post,
            uploadedMedia = emptyList(),
            platformId = "FACEBOOK",
        )

        val tags = note.tags.map { row -> row.map { it.jsonPrimitive.content } }
        assertEquals(listOf("proxy", "https://www.facebook.com/NASA/posts/1", "facebook"), tags.first { it[0] == "proxy" })
        // The client tag is the signer's job (as for every other event), not the builder's.
        assertTrue(tags.none { it[0] == "client" })
    }

    @Test
    fun longFormAndPinnedRepliesAreAttributedToo() {
        val article = FacebookBridgeNoteBuilder.buildLongFormNote(
            pubkey = dummyPubkey,
            post = FacebookPostData(
                fingerprint = "attr2",
                createdAtSec = 1_795_000_000L,
                permalinkUrl = "https://newsletter.substack.com/p/essay",
                longFormTitle = "Essay",
                longFormBody = "Body",
            ),
            platformId = "SUBSTACK",
        )
        val articleProxy = article.tags.first { it[0].jsonPrimitive.content == "proxy" }
            .map { it.jsonPrimitive.content }
        assertEquals(listOf("proxy", "https://newsletter.substack.com/p/essay", "substack"), articleProxy)

        val reply = FacebookBridgeNoteBuilder.buildPinnedCommentReply(
            pubkey = dummyPubkey,
            parentEventId = "b".repeat(64),
            parentCreatedAtSec = 1_795_000_000L,
            comment = FacebookPinnedCommentData(fingerprint = "cmtattr", text = "A pinned link"),
            uploadedMedia = emptyList(),
            platformId = "TELEGRAM",
            parentPermalinkUrl = "https://t.me/s/durov/42",
        )
        val replyProxy = reply.tags.first { it[0].jsonPrimitive.content == "proxy" }
            .map { it.jsonPrimitive.content }
        assertEquals(listOf("proxy", "https://t.me/s/durov/42#comment-cmtattr", "telegram"), replyProxy)
    }

    @Test
    fun postsWithoutAPermalinkGetAStableUrnInsteadOfNoProxyTag() {
        val note = FacebookBridgeNoteBuilder.buildNote(
            pubkey = dummyPubkey,
            post = FacebookPostData(fingerprint = "no-link", createdAtSec = 1_795_000_000L, text = "Hello"),
            uploadedMedia = emptyList(),
            platformId = "HARBOR",
        )

        val proxy = note.tags.first { it[0].jsonPrimitive.content == "proxy" }.map { it.jsonPrimitive.content }
        assertEquals(listOf("proxy", "urn:tpost-bridge:harbor:no-link", "harbor"), proxy)
    }

    @Test
    fun withoutAKnownPlatformNoAttributionTagsAreAdded() {
        val note = FacebookBridgeNoteBuilder.buildNote(
            pubkey = dummyPubkey,
            post = FacebookPostData(fingerprint = "plain", createdAtSec = 1_795_000_000L, text = "Hello"),
            uploadedMedia = emptyList(),
        )

        assertTrue(note.tags.none { it[0].jsonPrimitive.content == "proxy" })
        assertTrue(note.tags.none { it[0].jsonPrimitive.content == "client" })
    }

    @Test
    fun timestampModeFromIdResolvesUnknownValuesToBridged() {
        assertEquals(BridgeTimestampMode.BRIDGED_TIME, BridgeTimestampMode.fromId(null))
        assertEquals(BridgeTimestampMode.BRIDGED_TIME, BridgeTimestampMode.fromId("nonsense"))
        assertEquals(BridgeTimestampMode.BRIDGED_TIME, BridgeTimestampMode.fromId("bridged"))
        assertEquals(BridgeTimestampMode.MATCHED_TIME, BridgeTimestampMode.fromId("matched"))
        assertEquals(BridgeTimestampMode.MATCHED_TIME, BridgeTimestampMode.fromId(" MATCHED "))
    }
}
