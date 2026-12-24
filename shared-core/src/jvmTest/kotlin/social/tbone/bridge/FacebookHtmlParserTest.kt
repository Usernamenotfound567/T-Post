package social.tbone.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FacebookHtmlParserTest {

    @Test
    fun parsesPagePluginHtmlWithProfileAlbumsAndSharedStory() {
        val sampleHtml = """
            <html><body><script>
            ["root",[{"constructor":{"__m":"PagePluginV2.react"},"props":{
                "pageID":"100044561550831",
                "pageName":"NASA",
                "pageDescription":"Explore the universe and discover our home planet.",
                "profilePicURL":"https://scontent.example.net/avatar.png",
                "coverPhotoURL":"https://scontent.example.net/cover.jpg",
                "timelinePosts":[
                    {
                        "message":"Album post #space",
                        "createdTime":1795198000,
                        "photoURL":"https://scontent.example.net/first.jpg",
                        "albumPhotoURLs":[
                            "https://scontent.example.net/p1.jpg",
                            "https://scontent.example.net/p2.jpg"
                        ],
                        "attachedStory":null
                    },
                    {
                        "message":"",
                        "createdTime":1795197000,
                        "photoURL":null,
                        "albumPhotoURLs":[],
                        "attachedStory":{
                            "actorName":"NASA Solar System",
                            "message":"Join the Dragonfly mission!",
                            "photoURL":"https://scontent.example.net/shared.jpg"
                        }
                    }
                ]
            }}]]
            </script></body></html>
        """.trimIndent()

        val parsed = FacebookHtmlParser.parsePagePluginHtml(sampleHtml, "https://www.facebook.com/NASA")
        assertNotNull(parsed)
        parsed!!
        assertEquals("100044561550831", parsed.pageId)
        assertEquals("NASA", parsed.name)
        assertEquals("Explore the universe and discover our home planet.", parsed.bio)
        assertEquals("https://scontent.example.net/avatar.png", parsed.avatarUrl)
        assertEquals("https://scontent.example.net/cover.jpg", parsed.bannerUrl)
        assertEquals(2, parsed.posts.size)

        val albumPost = parsed.posts[0]
        assertEquals("Album post #space", albumPost.text)
        assertEquals(listOf("https://scontent.example.net/p1.jpg", "https://scontent.example.net/p2.jpg"), albumPost.imageUrls)

        val sharedPost = parsed.posts[1]
        assertEquals("NASA Solar System", sharedPost.sharedAuthor)
        assertEquals("Join the Dragonfly mission!", sharedPost.sharedText)
        assertEquals(listOf("https://scontent.example.net/shared.jpg"), sharedPost.imageUrls)
    }

    @Test
    fun parsesDesktopProfileFallbackHtmlAndDeduplicatesImages() {
        val sampleHtml = """
            <html>
            <head>
                <title>Mark Zuckerberg</title>
                <meta property="og:title" content="Mark Zuckerberg" />
                <meta property="og:description" content="Mark Zuckerberg. 121,433,940 followers &#xb7; 642,564 talking about this. Bringing the world closer together." />
                <meta property="og:image" content="https://scontent.example.net/og_avatar.jpg?stp=s720x720" />
            </head>
            <body>
                <script type="application/json">{
                    "profile_header_renderer": {
                        "user": {
                            "id": "4",
                            "name": "Mark Zuckerberg",
                            "cover_photo": { "photo": { "image": { "uri": "https://scontent.example.net/banner.jpg" } } }
                        }
                    },
                    "delegate_page": {
                        "best_description": { "text": "Bringing the world closer together." }
                    },
                    "timeline_list_feed_units": {
                        "edges": [{
                            "node": {
                                "post_id": "10118155444854771",
                                "creation_time": 1793554070,
                                "wwwURL": "https://www.facebook.com/zuck/posts/pfbid123",
                                "comet_sections": {
                                    "content": {
                                        "story": {
                                            "message": { "text": "Burger night with the family" },
                                            "attachments": [{
                                                "styles": {
                                                    "attachment": {
                                                        "all_subattachments": {
                                                            "nodes": [{
                                                                "media": {
                                                                    "image": { "uri": "https://scontent.example.net/small.jpg" },
                                                                    "viewer_image": { "uri": "https://scontent.example.net/large.jpg" }
                                                                }
                                                            }]
                                                        }
                                                    }
                                                }
                                            }]
                                        }
                                    }
                                }
                            }
                        }]
                    }
                }</script>
            </body>
            </html>
        """.trimIndent()

        val parsed = FacebookHtmlParser.parseDesktopProfileHtml(sampleHtml, "https://www.facebook.com/zuck")
        assertNotNull(parsed)
        parsed!!
        assertEquals("4", parsed.pageId)
        assertEquals("Mark Zuckerberg", parsed.name)
        assertEquals("Bringing the world closer together.", parsed.bio)
        assertEquals("https://scontent.example.net/og_avatar.jpg?stp=s720x720", parsed.avatarUrl)
        assertEquals("https://scontent.example.net/banner.jpg", parsed.bannerUrl)
        assertEquals(1, parsed.posts.size)
        val post = parsed.posts.first()
        assertEquals("10118155444854771", post.postId)
        assertEquals("Burger night with the family", post.text)
        assertEquals("https://www.facebook.com/zuck/posts/pfbid123", post.permalinkUrl)
        assertEquals(listOf("https://scontent.example.net/large.jpg"), post.imageUrls)
    }

    @Test
    fun rejectsLoginWallHtml() {
        val loginWall = """
            <html><head><title>Facebook - log in or sign up</title></head><body></body></html>
        """.trimIndent()
        assertNull(FacebookHtmlParser.parseDesktopProfileHtml(loginWall, "https://www.facebook.com/private"))
    }

    @Test
    fun fingerprintIsDeterministicIgnoringCdnTokens() {
        val fp1 = FacebookHtmlParser.computePostFingerprint("100044561550831", null, 1795198000L, "Hello   world!", 2)
        val fp2 = FacebookHtmlParser.computePostFingerprint("100044561550831", null, 1795198000L, "hello world!", 2)
        assertEquals(fp1, fp2)
        assertTrue(fp1.length == 32)
    }

    @Test
    fun unwrapsFacebookRedirectLinksAndStripsFbclid() {
        val wrapped = "https://l.facebook.com/l.php?u=https%3A%2F%2Fexample.com%2Farticle%3Fid%3D42%26fbclid%3DIwAR12345&h=AT0xyz"
        assertEquals("https://example.com/article?id=42", FacebookHtmlParser.unwrapFacebookRedirectUrl(wrapped))
    }

    @Test
    fun extractsOnlySameAccountPinnedCommentFromPermalinkHtml() {
        val permalinkHtml = """
            <html><body>
            <script type="application/json">{
                "display_comments": {
                    "edges": [
                        {
                            "node": {
                                "__typename": "Comment",
                                "legacy_fbid": "111",
                                "depth": 0,
                                "created_time": 1795200100,
                                "author": {
                                    "__typename": "User",
                                    "id": "999999",
                                    "name": "Random Commenter"
                                },
                                "body": { "text": "Check out https://spam.example/nope" },
                                "comment_upper_badge_renderer": null,
                                "attachments": []
                            }
                        },
                        {
                            "node": {
                                "__typename": "Comment",
                                "legacy_fbid": "222",
                                "depth": 0,
                                "created_time": 1795200050,
                                "author": {
                                    "__typename": "Page",
                                    "id": "100044561550831",
                                    "name": "NASA"
                                },
                                "body": {
                                    "text": "Read the full mission guide here:",
                                    "ranges": [{
                                        "entity": {
                                            "external_url": "https://l.facebook.com/l.php?u=https%3A%2F%2Fnasa.gov%2Fdragonfly%3Ffbclid%3Dabc&h=123"
                                        }
                                    }]
                                },
                                "comment_upper_badge_renderer": {
                                    "__typename": "XFBCometPinnedCommentUpperBadge",
                                    "text": "Pinned comment"
                                },
                                "attachments": []
                            }
                        }
                    ]
                }
            }</script>
            </body></html>
        """.trimIndent()

        val pinned = FacebookHtmlParser.parsePostPermalinkForPinnedComment(
            html = permalinkHtml,
            pageId = "100044561550831",
            pageName = "NASA",
            canonicalUrl = "https://www.facebook.com/NASA",
        )
        assertNotNull(pinned)
        pinned!!
        assertEquals("222", pinned.commentId)
        assertTrue(pinned.isExplicitlyPinned)
        assertEquals("Read the full mission guide here:", pinned.text)
        assertEquals(listOf("https://nasa.gov/dragonfly"), pinned.extractedUrls)
    }

    @Test
    fun mergeEnrichesPluginPostsWithDesktopPermalinkAndPinnedComment() {
        val plugin = FacebookProfileData(
            canonicalUrl = "https://www.facebook.com/NASA",
            pageId = "100044561550831",
            name = "NASA",
            posts = listOf(
                FacebookPostData(
                    fingerprint = "plugin-fp",
                    createdAtSec = 1795200000L,
                    text = "New James Webb deep field photo released today!",
                    permalinkUrl = "https://www.facebook.com/NASA",
                    imageUrls = listOf("https://scontent.example.net/webb.jpg"),
                ),
            ),
        )
        val pinned = FacebookPinnedCommentData(
            fingerprint = "comment-fp",
            commentId = "555",
            text = "Full-res download: https://webbtelescope.org/deep-field",
            extractedUrls = listOf("https://webbtelescope.org/deep-field"),
            isExplicitlyPinned = true,
        )
        val desktop = FacebookProfileData(
            canonicalUrl = "https://www.facebook.com/NASA",
            pageId = "100044561550831",
            name = "NASA",
            posts = listOf(
                FacebookPostData(
                    fingerprint = "desktop-fp",
                    postId = "987654321",
                    createdAtSec = 1795200000L,
                    text = "New James Webb deep field photo released today!",
                    permalinkUrl = "https://www.facebook.com/NASA/posts/pfbidWebb123",
                    pinnedComment = pinned,
                ),
            ),
        )

        val merged = FacebookHtmlParser.merge(plugin, desktop)
        assertEquals(1, merged.posts.size)
        val post = merged.posts.first()
        assertEquals("plugin-fp", post.fingerprint)
        assertEquals("987654321", post.postId)
        assertEquals("https://www.facebook.com/NASA/posts/pfbidWebb123", post.permalinkUrl)
        assertEquals(pinned, post.pinnedComment)
    }

    @Test
    fun mergeAdoptsDesktopVideoAndDropsPosterImage() {
        val plugin = FacebookProfileData(
            canonicalUrl = "https://www.facebook.com/NASA",
            pageId = "100044561550831",
            name = "NASA",
            posts = listOf(
                FacebookPostData(
                    fingerprint = "plugin-vid",
                    createdAtSec = 1795200000L,
                    text = "A clip from the launch",
                    permalinkUrl = "https://www.facebook.com/NASA",
                    imageUrls = listOf("https://scontent.example.net/poster.jpg"),
                ),
            ),
        )
        val desktop = FacebookProfileData(
            canonicalUrl = "https://www.facebook.com/NASA",
            pageId = "100044561550831",
            name = "NASA",
            posts = listOf(
                FacebookPostData(
                    fingerprint = "desktop-vid",
                    postId = "987654321",
                    createdAtSec = 1795200000L,
                    text = "A clip from the launch",
                    permalinkUrl = "https://www.facebook.com/NASA/posts/pfbidVid123",
                    videos = listOf(
                        BridgeVideoAttachment(
                            pageUrl = "https://www.facebook.com/NASA/videos/42",
                            thumbnailUrl = "https://scontent.example.net/poster.jpg",
                        ),
                    ),
                ),
            ),
        )

        val merged = FacebookHtmlParser.merge(plugin, desktop)
        assertEquals(1, merged.posts.size)
        val post = merged.posts.first()
        assertEquals("plugin-vid", post.fingerprint)
        assertTrue("merged post must carry the desktop video", post.videos.isNotEmpty())
        assertTrue("merged post must not keep the poster as a photo", post.imageUrls.isEmpty())
        assertEquals("987654321", post.postId)
    }

    @Test
    fun differentPostsWithEmptyCaptionsDoNotMatch() {
        val plugin = FacebookProfileData(
            canonicalUrl = "https://www.facebook.com/NASA",
            pageId = "100044561550831",
            name = "NASA",
            posts = listOf(
                FacebookPostData(
                    fingerprint = "plugin-photo-a",
                    createdAtSec = 1795200000L,
                    text = "",
                    permalinkUrl = "https://www.facebook.com/NASA",
                    imageUrls = listOf("https://scontent.example.net/a.jpg"),
                ),
            ),
        )
        val desktop = FacebookProfileData(
            canonicalUrl = "https://www.facebook.com/NASA",
            pageId = "100044561550831",
            name = "NASA",
            posts = listOf(
                FacebookPostData(
                    fingerprint = "desktop-photo-b",
                    postId = "987654321",
                    createdAtSec = 1795200000L,
                    text = "",
                    permalinkUrl = "https://www.facebook.com/NASA/posts/pfbidB123",
                    pinnedComment = FacebookPinnedCommentData(
                        fingerprint = "b-comment",
                        commentId = "555",
                        text = "Link from post B",
                        extractedUrls = listOf("https://b.example.net/link"),
                    ),
                ),
            ),
        )

        val merged = FacebookHtmlParser.merge(plugin, desktop)
        assertEquals("two distinct photo posts stay distinct", 2, merged.posts.size)
        // The desktop post B's comment must stay on post B, never on post A.
        val postA = merged.posts.first { it.fingerprint == "plugin-photo-a" }
        val postB = merged.posts.first { it.fingerprint == "desktop-photo-b" }
        assertNull(postA.pinnedComment)
        assertNotNull(postB.pinnedComment)
    }

    @Test
    fun videoWithNoUsableUrlNeverKeepsPosterAsPhoto() {
        val sampleHtml = """
            <html><head><title>NASA</title></head><body>
            <script type="application/json">{
                "timeline_list_feed_units": {
                    "edges": [{
                        "node": {
                            "post_id": "424242",
                            "creation_time": 1795200000,
                            "wwwURL": "https://www.facebook.com/NASA/posts/pfbid424242",
                            "message": { "text": "A short clip" },
                            "__typename": "Video",
                            "preferred_thumbnail": "https://scontent.example.net/poster.jpg"
                        }
                    }]
                }
            }</script>
            </body></html>
        """.trimIndent()

        val parsed = FacebookHtmlParser.parseDesktopProfileHtml(sampleHtml, "https://www.facebook.com/NASA")
        assertNotNull(parsed)
        parsed!!
        // The timeline node is a Video, so the poster is not a photo.
        val post = parsed.posts.firstOrNull()
        assertNotNull(post)
        post!!
        assertTrue("poster must not be published as a photo", post.imageUrls.isEmpty())
    }

    @Test
    fun nestedSharedStoryCommentsDoNotLeakIntoHostingPost() {
        val sampleHtml = """
            <html><head><title>NASA</title></head><body>
            <script type="application/json">{
                "timeline_list_feed_units": {
                    "edges": [{
                        "node": {
                            "post_id": "424243",
                            "creation_time": 1795201000,
                            "wwwURL": "https://www.facebook.com/NASA/posts/pfbid424243",
                            "message": { "text": "Hosting post" },
                            "attachedStory": {
                                "__typename": "attachedStory",
                                "message": { "text": "Shared story text" },
                                "display_comments": {
                                    "edges": [{
                                        "node": {
                                            "__typename": "Comment",
                                            "legacy_fbid": "777",
                                            "depth": 0,
                                            "created_time": 1795201001,
                                            "author": {
                                                "__typename": "Page",
                                                "id": "100044561550831",
                                                "name": "NASA"
                                            },
                                            "preferred_body": { "text": "Shared story pinned link", "ranges": [{ "entity": { "external_url": "https://shared.example.net/link" } }] }
                                        }
                                    }]
                                }
                            }
                        }
                    }]
                }
            }</script>
            </body></html>
        """.trimIndent()

        val parsed = FacebookHtmlParser.parseDesktopProfileHtml(
            sampleHtml, "https://www.facebook.com/NASA",
        )
        assertNotNull(parsed)
        parsed!!
        val post = parsed.posts.firstOrNull()
        assertNotNull(post)
        post!!
        assertNull("shared story comments must not leak onto the hosting post", post.pinnedComment)
    }

}
