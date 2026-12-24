package social.tbone.bridge

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest

/**
 * Extracts public Facebook profile metadata and timeline posts from:
 *
 *  1. **PagePluginV2 embed HTML** (`https://www.facebook.com/plugins/page.php?...&tabs=timeline`):
 *     Compact (~85 KB), unauthenticated, exposes a clean flat JSON props object
 *     (`pageID`, `pageName`, `pageDescription`, `profilePicURL`, `coverPhotoURL`,
 *     and `timelinePosts` with up to 5 latest posts including full albums and
 *     shared `attachedStory` payloads).
 *  2. **Desktop SSR HTML** (`https://www.facebook.com/<handle>`):
 *     Fallback & enrichment source using OpenGraph `<meta>` tags plus Facebook's
 *     embedded `<script type="application/json">` Relay payloads
 *     (`profile_header_renderer`, `delegate_page.best_description`,
 *     `profile_status_text`, and `timeline_list_feed_units`).
 *
 * Pure Kotlin (no android.* dependencies) so every code path is JVM unit-tested.
 */
object FacebookHtmlParser {

    private val lenientJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private const val PAGE_PLUGIN_MARKER = "\"PagePluginV2.react\""

    /**
     * Nested-story keys whose subtrees must never be scanned for comments of
     * the post they appear in — a shared story's comments belong to the
     * shared story, not to the hosting post.
     */
    private val SKIP_NESTED_STORY_KEYS = setOf(
        "attachedStory", "attached_story", "attached_story_v2", "shared_story", "share",
    )

    private val SCRIPT_JSON_REGEX = Regex(
        """<script\b[^>]*type\s*=\s*["']application/json["'][^>]*>(.*?)</script>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )

    private val META_TAG_REGEX = Regex(
        """<meta\b[^>]*>""",
        RegexOption.IGNORE_CASE,
    )

    private val TITLE_REGEX = Regex(
        """<title[^>]*>(.*?)</title>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )

    private val ATTR_REGEX = Regex(
        """([a-zA-Z0-9_:-]+)\s*=\s*(?:"([^"]*)"|'([^']*)')""",
    )

    /**
     * GraphQL keys that carry a playable Facebook video URL, best first. These
     * are short-lived signed URLs, so they are a bonus rather than the primary
     * path — the post permalink is handed to yt-dlp either way.
     */
    private val FIRST_VIDEO_URL_KEYS = listOf(
        "browser_native_hd_url",
        "browser_native_sd_url",
        "playable_url_quality_hd",
        "playable_url",
        "video_url",
        "videoUrl",
    )

    /** GraphQL keys that carry a video's poster frame. */
    private val FIRST_VIDEO_POSTER_KEYS = listOf(
        "preferred_thumbnail",
        "thumbnailImage",
        "thumbnail",
        "previewImage",
    )

    private val INLINE_URL_REGEX = Regex(
        """https?://[^\s<>"'\u0000-\u001F]+""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Parses `https://www.facebook.com/plugins/page.php` HTML.
     * Returns `null` when `PagePluginV2.react` props are not present (e.g. a
     * non-embeddable personal profile or an error page).
     */
    fun parsePagePluginHtml(html: String, canonicalUrl: String): FacebookProfileData? {
        val propsJson = extractJsonObjectAfterMarker(html, PAGE_PLUGIN_MARKER, "\"props\":")
            ?: return null
        val root = runCatching { lenientJson.parseToJsonElement(propsJson).jsonObject }
            .getOrNull() ?: return null

        val pageName = root.str("pageName")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val pageId = root.str("pageID")?.trim()?.takeIf { it.isNotEmpty() }
        val bio = root.str("pageDescription")?.trim().orEmpty()
        val avatarUrl = root.str("profilePicURL")?.takeIf { it.startsWith("http") }
        val bannerUrl = root.str("coverPhotoURL")?.takeIf { it.startsWith("http") }

        val posts = mutableListOf<FacebookPostData>()
        val timelinePosts = root["timelinePosts"] as? JsonArray ?: JsonArray(emptyList())
        for (elem in timelinePosts) {
            val obj = elem as? JsonObject ?: continue
            val createdTime = obj.long("createdTime") ?: continue
            val message = obj.str("message")?.trim().orEmpty()
            val linkTitle = obj.str("linkTitle")?.trim()?.takeIf { it.isNotEmpty() }
            val linkDomain = obj.str("linkDomain")?.trim()?.takeIf { it.isNotEmpty() }

            val attached = obj["attachedStory"] as? JsonObject
            val sharedAuthor = attached?.str("actorName")?.trim()?.takeIf { it.isNotEmpty() }
            val sharedText = attached?.str("message")?.trim()?.takeIf { it.isNotEmpty() }

            val images = LinkedHashSet<String>()
            val album = obj["albumPhotoURLs"] as? JsonArray
            if (album != null && album.isNotEmpty()) {
                for (u in album) {
                    val url = (u as? JsonPrimitive)?.contentOrNull?.trim()
                    if (!url.isNullOrEmpty() && url.startsWith("http")) images += url
                }
            } else {
                obj.str("photoURL")?.trim()?.takeIf { it.startsWith("http") }?.let { images += it }
            }
            if (images.isEmpty()) {
                attached?.str("photoURL")?.trim()?.takeIf { it.startsWith("http") }?.let { images += it }
            }

            // The page plugin exposes no per-post permalink, so a video can only
            // be bridged when the payload carries a direct playback URL.
            val pluginVideoUrl = FIRST_VIDEO_URL_KEYS.firstNotNullOfOrNull { key ->
                obj.str(key)?.trim()?.takeIf { it.startsWith("http") }
            }
            val videos = if (pluginVideoUrl != null) {
                listOf(
                    BridgeVideoAttachment(
                        directUrl = pluginVideoUrl,
                        thumbnailUrl = images.firstOrNull(),
                    ),
                )
            } else {
                emptyList()
            }
            if (videos.isNotEmpty()) images.clear()

            val fingerprint = computePostFingerprint(
                scope = pageId ?: canonicalUrl,
                postId = null,
                createdAtSec = createdTime,
                text = message.ifBlank { sharedText.orEmpty() },
                imageCount = images.size,
            )

            val post = FacebookPostData(
                fingerprint = fingerprint,
                postId = null,
                createdAtSec = createdTime,
                text = message,
                sharedAuthor = sharedAuthor,
                sharedText = sharedText,
                linkTitle = linkTitle,
                linkDomain = linkDomain,
                permalinkUrl = canonicalUrl,
                imageUrls = images.toList(),
                videos = videos,
            )
            if (post.hasPublishableContent) posts += post
        }

        return FacebookProfileData(
            canonicalUrl = canonicalUrl,
            pageId = pageId,
            name = pageName,
            bio = bio,
            avatarUrl = avatarUrl,
            bannerUrl = bannerUrl,
            posts = posts.distinctBy { it.fingerprint }.sortedByDescending { it.createdAtSec },
        )
    }

    /**
     * Parses a desktop `https://www.facebook.com/<handle>` SSR HTML response.
     * Used as fallback for profiles that don't expose `PagePluginV2.react` and
     * as an enrichment source for higher-resolution avatars or missing bios.
     */
    fun parseDesktopProfileHtml(html: String, canonicalUrl: String): FacebookProfileData? {
        val meta = extractMetaTags(html)
        val rawTitle = meta["og:title"]
            ?: TITLE_REGEX.find(html)?.groupValues?.getOrNull(1)?.let(::unescapeHtml)?.trim()

        // Detect login wall / generic landing page.
        if (rawTitle != null && isLoginWallTitle(rawTitle)) {
            return null
        }

        var pageId: String? = null
        var name: String? = rawTitle?.let(::cleanFacebookTitle)
        var bio: String? = null
        var avatarUrl: String? = meta["og:image"]?.takeIf { it.startsWith("http") }
        var bannerUrl: String? = null

        val postsByFingerprint = LinkedHashMap<String, FacebookPostData>()
        val storyNodes = mutableListOf<JsonObject>()

        for (match in SCRIPT_JSON_REGEX.findAll(html)) {
            val rawJson = match.groupValues[1].trim()
            if (rawJson.isEmpty()) continue
            val root = runCatching { lenientJson.parseToJsonElement(rawJson) }.getOrNull() ?: continue

            walkJsonObjects(root) { obj ->
                // 1. Profile header renderer (authoritative name, ID, avatar, cover)
                val header = obj["profile_header_renderer"] as? JsonObject
                val headerUser = header?.get("user") as? JsonObject
                if (headerUser != null) {
                    headerUser.str("name")?.trim()?.takeIf { it.isNotEmpty() }?.let { name = it }
                    headerUser.str("id")?.trim()?.takeIf { it.isNotEmpty() }?.let { pageId = it }
                    if (avatarUrl == null) {
                        val picLarge = (headerUser["profilePicLarge"] as? JsonObject)?.str("uri")
                        val picMed = (headerUser["profilePicMedium"] as? JsonObject)?.str("uri")
                        avatarUrl = (picLarge ?: picMed)?.takeIf { it.startsWith("http") }
                    }
                    if (bannerUrl == null) {
                        val coverPhoto = headerUser["cover_photo"] as? JsonObject
                        val photo = coverPhoto?.get("photo") as? JsonObject
                        val coverImg = (photo?.get("image") as? JsonObject)?.str("uri")
                        bannerUrl = coverImg?.takeIf { it.startsWith("http") }
                    }
                }

                // 2. Bio / intro description
                if (bio.isNullOrBlank()) {
                    val delegatePage = obj["delegate_page"] as? JsonObject
                    val delegateDesc = (delegatePage?.get("best_description") as? JsonObject)?.str("text")
                    val bestDesc = (obj["best_description"] as? JsonObject)?.str("text")
                    val statusText = (obj["profile_status_text"] as? JsonObject)?.str("text")
                    val candidate = (delegateDesc ?: bestDesc ?: statusText)?.trim()
                    if (!candidate.isNullOrEmpty()) bio = candidate
                }

                // 3. Collect timeline feed units so we can parse them once pageId/name are resolved.
                val feedUnits = obj["timeline_list_feed_units"] as? JsonObject
                val edges = feedUnits?.get("edges") as? JsonArray
                if (edges != null) {
                    for (edgeElem in edges) {
                        val node = (edgeElem as? JsonObject)?.get("node") as? JsonObject ?: continue
                        storyNodes += node
                    }
                }
            }
        }

        // Fall back to og:description for bio if embedded JSON had none.
        if (bio.isNullOrBlank()) {
            val ogDesc = meta["og:description"]?.trim().orEmpty()
            bio = extractBioFromOgDescription(ogDesc, name)
        }

        val resolvedName = name?.trim()?.takeIf { it.isNotEmpty() && !isLoginWallTitle(it) }
            ?: return null

        for (node in storyNodes) {
            val parsed = extractStoryNode(
                node = node,
                scope = pageId ?: canonicalUrl,
                canonicalUrl = canonicalUrl,
                pageId = pageId,
                pageName = resolvedName,
            )
            if (parsed != null && parsed.hasPublishableContent) {
                postsByFingerprint.putIfAbsent(parsed.fingerprint, parsed)
            }
        }

        return FacebookProfileData(
            canonicalUrl = canonicalUrl,
            pageId = pageId,
            name = resolvedName,
            bio = bio.orEmpty().trim(),
            avatarUrl = avatarUrl,
            bannerUrl = bannerUrl,
            posts = postsByFingerprint.values.sortedByDescending { it.createdAtSec },
        )
    }

    /**
     * Parses a fetched Facebook post permalink page (`https://www.facebook.com/.../posts/...`)
     * to find a pinned (or top) top-level comment authored by the same Facebook account.
     */
    fun parsePostPermalinkForPinnedComment(
        html: String,
        pageId: String?,
        pageName: String,
        canonicalUrl: String,
    ): FacebookPinnedCommentData? {
        val candidates = mutableListOf<FacebookPinnedCommentData>()
        for (match in SCRIPT_JSON_REGEX.findAll(html)) {
            val rawJson = match.groupValues[1].trim()
            if (rawJson.isEmpty()) continue
            if (!rawJson.contains("author", ignoreCase = true)) continue
            val root = runCatching { lenientJson.parseToJsonElement(rawJson) }.getOrNull() ?: continue
            collectSameAuthorComments(
                element = root,
                pageId = pageId,
                pageName = pageName,
                canonicalUrl = canonicalUrl,
                scope = pageId ?: canonicalUrl,
                out = candidates,
            )
        }
        return selectBestPinnedAuthorComment(candidates)
    }

    /**
     * Merges a primary [FacebookProfileData] (typically from PagePluginV2) with
     * an enrichment/fallback snapshot (typically from desktop SSR HTML), keeping
     * the richest profile fields, enriching matched posts with permalinks and
     * pinned author comments, and producing a deduplicated union of posts.
     */
    fun merge(primary: FacebookProfileData, secondary: FacebookProfileData?): FacebookProfileData {
        if (secondary == null) return primary

        val mergedPosts = LinkedHashMap<String, FacebookPostData>()
        // Index primary posts first (usually 5 from PagePluginV2).
        for (p in primary.posts) {
            mergedPosts[p.fingerprint] = p
        }
        // Enrich matching posts with desktop postId / permalinkUrl / pinnedComment,
        // or append genuinely distinct posts.
        for (sp in secondary.posts) {
            val matchedKey = mergedPosts.entries.firstOrNull { (_, existing) ->
                existing.fingerprint == sp.fingerprint ||
                    postsRepresentSameStory(existing, sp, primary.canonicalUrl)
            }?.key

            if (matchedKey != null) {
                val existing = mergedPosts[matchedKey]!!
                val betterPermalink = when {
                    isPostPermalink(existing.permalinkUrl, primary.canonicalUrl) -> existing.permalinkUrl
                    isPostPermalink(sp.permalinkUrl, primary.canonicalUrl) -> sp.permalinkUrl
                    else -> existing.permalinkUrl ?: sp.permalinkUrl
                }
                // When the plugin sees this as a photo post but the desktop SSR
                // sees it as a video, the video must win: adopt the desktop's
                // video attachment and drop the plugin's images that are the
                // video's poster frame. Publishing the poster as a photo is
                // exactly the bug this merge exists to fix.
                val mergedVideos = existing.videos.ifEmpty { sp.videos }
                val mergedImages = if (existing.videos.isEmpty() && sp.videos.isNotEmpty()) {
                    val posterUrls = sp.videos.mapNotNull { it.thumbnailUrl }.toSet()
                    when {
                        existing.imageUrls.size <= 1 -> emptyList() // single-image plugin post is the poster
                        else -> existing.imageUrls.filter { url -> url !in posterUrls }
                    }
                } else {
                    existing.imageUrls
                }
                mergedPosts[matchedKey] = existing.copy(
                    postId = existing.postId ?: sp.postId,
                    permalinkUrl = betterPermalink,
                    pinnedComment = existing.pinnedComment ?: sp.pinnedComment,
                    imageUrls = mergedImages,
                    videos = mergedVideos,
                )
            } else {
                mergedPosts[sp.fingerprint] = sp
            }
        }

        // Prefer higher-resolution og:image avatar from desktop HTML when available.
        val bestAvatar = when {
            !secondary.avatarUrl.isNullOrBlank() && isHigherResAvatar(secondary.avatarUrl, primary.avatarUrl) ->
                secondary.avatarUrl
            !primary.avatarUrl.isNullOrBlank() -> primary.avatarUrl
            else -> secondary.avatarUrl
        }

        return FacebookProfileData(
            canonicalUrl = primary.canonicalUrl,
            pageId = primary.pageId ?: secondary.pageId,
            name = primary.name.ifBlank { secondary.name },
            bio = primary.bio.ifBlank { secondary.bio },
            avatarUrl = bestAvatar,
            bannerUrl = primary.bannerUrl ?: secondary.bannerUrl,
            posts = mergedPosts.values.sortedByDescending { it.createdAtSec },
        )
    }

    /**
     * Computes a deterministic post fingerprint stable across repeated fetches.
     *
     * Note: CDN image URLs carry expiring `oh=`/`oe=` query tokens, so they are
     * intentionally excluded from the fingerprint.
     */
    fun computePostFingerprint(
        scope: String,
        postId: String?,
        createdAtSec: Long,
        text: String,
        imageCount: Int,
    ): String {
        val normalizedScope = scope.trim().lowercase()
        val raw = if (!postId.isNullOrBlank() && postId.all { it.isDigit() }) {
            "$normalizedScope|id:$postId"
        } else {
            val textKey = normalizeForKey(text).take(120)
            "$normalizedScope|t:$createdAtSec|m:$imageCount|x:$textKey"
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(32)
    }

    /**
     * Computes a deterministic comment fingerprint stable across repeated fetches.
     */
    fun computeCommentFingerprint(
        scope: String,
        commentId: String?,
        text: String,
        urls: List<String>,
    ): String {
        val normalizedScope = scope.trim().lowercase()
        val raw = if (!commentId.isNullOrBlank()) {
            "$normalizedScope|cid:${commentId.trim()}"
        } else {
            val textKey = normalizeForKey(text).take(160)
            val urlKey = urls.joinToString("|") { it.trim().lowercase() }.take(200)
            "$normalizedScope|cx:$textKey|cu:$urlKey"
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(32)
    }

    /**
     * Returns true when [url] points to a specific Facebook post (rather than
     * the profile root page).
     */
    fun isPostPermalink(url: String?, canonicalProfileUrl: String): Boolean {
        if (url.isNullOrBlank()) return false
        val cleaned = url.trim().trimEnd('/')
        val root = canonicalProfileUrl.trim().trimEnd('/')
        if (cleaned.equals(root, ignoreCase = true)) return false
        return cleaned.contains("/posts/", ignoreCase = true) ||
            cleaned.contains("/photos/", ignoreCase = true) ||
            cleaned.contains("/videos/", ignoreCase = true) ||
            cleaned.contains("/permalink/", ignoreCase = true) ||
            cleaned.contains("story_fbid=", ignoreCase = true) ||
            cleaned.contains("pfbid", ignoreCase = true)
    }

    /**
     * Unwraps Facebook's outbound link shim (`https://l.facebook.com/l.php?u=...`)
     * and strips Facebook's `fbclid` tracking query parameter when present.
     */
    fun unwrapFacebookRedirectUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return trimmed
        }
        var result = trimmed
        runCatching {
            val uri = URI(trimmed)
            val host = uri.host?.lowercase().orEmpty()
            if ((host == "l.facebook.com" || host == "lm.facebook.com") &&
                uri.path.orEmpty().startsWith("/l.php")
            ) {
                val query = uri.rawQuery.orEmpty()
                val uParam = query.split('&')
                    .mapNotNull { part ->
                        val eq = part.indexOf('=')
                        if (eq > 0 && part.substring(0, eq) == "u") {
                            URLDecoder.decode(part.substring(eq + 1), "UTF-8")
                        } else {
                            null
                        }
                    }
                    .firstOrNull()
                if (!uParam.isNullOrBlank() &&
                    (uParam.startsWith("http://", ignoreCase = true) ||
                        uParam.startsWith("https://", ignoreCase = true))
                ) {
                    result = uParam
                }
            }
        }
        return stripFbclidParam(result)
    }

    // ── Internal helpers ─────────────────────────────────────────────────────

    private fun stripFbclidParam(url: String): String = runCatching {
        val uri = URI(url)
        val rawQuery = uri.rawQuery ?: return@runCatching url
        val kept = rawQuery.split('&').filter { part ->
            val key = part.substringBefore('=').lowercase()
            key != "fbclid" && key != "__tn__" && key != "__cft__[0]"
        }
        if (kept.size == rawQuery.split('&').size) return@runCatching url
        val rebuiltQuery = kept.takeIf { it.isNotEmpty() }?.joinToString("&")
        val base = url.substringBefore('?')
        val fragment = url.substringAfter('#', missingDelimiterValue = "").takeIf { it.isNotEmpty() }
        buildString {
            append(base)
            if (rebuiltQuery != null) {
                append('?')
                append(rebuiltQuery)
            }
            if (fragment != null) {
                append('#')
                append(fragment)
            }
        }
    }.getOrDefault(url)

    private fun postsRepresentSameStory(a: FacebookPostData, b: FacebookPostData, canonicalUrl: String? = null): Boolean {
        // Same Facebook post id always means the same story.
        if (!a.postId.isNullOrBlank() && !b.postId.isNullOrBlank() && a.postId == b.postId) {
            return true
        }
        // Same post permalink means the same story. Profile-root permalinks
        // (set by the plugin path) must never match — they are identical for
        // every post of the profile.
        if (canonicalUrl != null) {
            val aPermalink = a.permalinkUrl
            val bPermalink = b.permalinkUrl
            if (aPermalink != null && bPermalink != null &&
                isPostPermalink(aPermalink, canonicalUrl) && isPostPermalink(bPermalink, canonicalUrl) &&
                aPermalink == bPermalink) {
                return true
            }
        }
        val textA = normalizeForKey(a.text).take(60)
        val textB = normalizeForKey(b.text).take(60)
        // Empty captions must never match — two different photo posts at the
        // same second (or a photo and a text post) are different stories.
        if (textA.isBlank() || textB.isBlank() || textA != textB) return false
        if (a.createdAtSec == b.createdAtSec) return true
        // Allow small timestamp skew (<= 120s).
        val timeDiff = kotlin.math.abs(a.createdAtSec - b.createdAtSec)
        return timeDiff <= 120L
    }

    private fun extractStoryNode(
        node: JsonObject,
        scope: String,
        canonicalUrl: String,
        pageId: String?,
        pageName: String,
    ): FacebookPostData? {
        val postId = node.str("post_id")?.takeIf { it.isNotBlank() }
        var creationTime: Long? = node.long("creation_time")
        var message: String? = null
        var permalink: String? = node.str("wwwURL") ?: node.str("permalink_url")
        val images = LinkedHashSet<String>()
        var videoDirectUrl: String? = null
        var videoPosterUrl: String? = null
        var videoDeclared = false

        walkJsonObjects(node, SKIP_NESTED_STORY_KEYS) { d ->
            if (creationTime == null) {
                d.long("creation_time")?.let { creationTime = it }
            }
            if (permalink == null) {
                (d.str("wwwURL") ?: d.str("permalink_url"))
                    ?.takeIf { it.startsWith("http") }
                    ?.let { permalink = it }
            }
            if (message == null) {
                val msgObj = d["message"] as? JsonObject
                val msgText = msgObj?.str("text")?.trim()
                if (!msgText.isNullOrEmpty()) message = msgText
            }
            // A story that carries a Video node (or a native playback URL) is a
            // video, not a photo album. Recording that here is what stops the
            // bridge from uploading the poster frame as the post's picture.
            if (d.str("__typename").equals("Video", ignoreCase = true)) videoDeclared = true
            if (videoDirectUrl == null) {
                videoDirectUrl = FIRST_VIDEO_URL_KEYS.firstNotNullOfOrNull { key ->
                    d.str(key)?.takeIf { it.startsWith("http") }
                }
            }
            if (videoPosterUrl == null) {
                videoPosterUrl = FIRST_VIDEO_POSTER_KEYS.firstNotNullOfOrNull { key ->
                    d.str(key)?.takeIf { it.startsWith("http") }
                }
            }
            // Prefer high-res viewer_image / photo_image over small thumbnails.
            // Skip comment attachments when collecting post-level images.
            if (d.str("__typename") != "Comment") {
                val attachments = d["attachments"] as? JsonArray
                if (attachments != null) {
                    for (att in attachments) {
                        collectAttachmentImages(att, images)
                    }
                }
            }
        }

        val videoPermalink = permalink?.takeIf { url ->
            url.contains("/videos/", ignoreCase = true) || url.contains("/watch", ignoreCase = true)
        }
        val isVideo = videoDeclared || videoDirectUrl != null || videoPermalink != null
        val videos = if (isVideo) {
            listOf(
                BridgeVideoAttachment(
                    pageUrl = videoPermalink ?: permalink,
                    directUrl = videoDirectUrl,
                    thumbnailUrl = videoPosterUrl ?: images.firstOrNull(),
                ),
            ).filter { it.isUsable }
        } else {
            emptyList()
        }
        if (isVideo) {
            // The poster belongs to the video, not to the photo album. This is
            // done even when the video itself is unusable (e.g. the timeline
            // payload carried no usable playback URL): the thumbnail is never
            // a photo, and must not be published as one.
            (videoPosterUrl ?: images.firstOrNull())?.let { images.remove(it) }
        }

        val sameAuthorComments = mutableListOf<FacebookPinnedCommentData>()
        collectSameAuthorComments(
            element = node,
            pageId = pageId,
            pageName = pageName,
            canonicalUrl = canonicalUrl,
            scope = scope,
            out = sameAuthorComments,
        )
        val pinnedComment = selectBestPinnedAuthorComment(sameAuthorComments)

        val ctime = creationTime ?: return null
        val text = message.orEmpty()
        val fp = computePostFingerprint(
            scope = scope,
            postId = postId,
            createdAtSec = ctime,
            text = text,
            imageCount = images.size,
        )
        return FacebookPostData(
            fingerprint = fp,
            postId = postId,
            createdAtSec = ctime,
            text = text,
            permalinkUrl = permalink ?: canonicalUrl,
            imageUrls = images.toList(),
            videos = videos,
            pinnedComment = pinnedComment,
        )
    }

    private fun collectSameAuthorComments(
        element: JsonElement,
        pageId: String?,
        pageName: String,
        canonicalUrl: String,
        scope: String,
        out: MutableList<FacebookPinnedCommentData>,
    ) {
        val seenKeys = HashSet<String>()

        fun maybeAddComment(commentObj: JsonObject, forcedPinned: Boolean, fromInterestingTop: Boolean) {
            // Only consider top-level comments (depth == 0 or omitted), never nested replies to others.
            val depth = (commentObj["depth"] as? JsonPrimitive)?.intOrNull ?: 0
            if (depth != 0) return

            val authorObj = commentObj["author"] as? JsonObject ?: return
            if (!isSameFacebookAuthor(commentObj, authorObj, pageId, pageName, canonicalUrl)) {
                return
            }

            val rawText = (commentObj["preferred_body"] as? JsonObject)?.str("text")
                ?: (commentObj["body"] as? JsonObject)?.str("text")
                ?: ""
            val cleanedText = unwrapUrlsInText(rawText.trim())

            val extractedUrls = LinkedHashSet<String>()
            extractUrlsFromComment(commentObj, cleanedText, extractedUrls)

            val commentImages = LinkedHashSet<String>()
            val attachments = commentObj["attachments"] as? JsonArray
            if (attachments != null) {
                for (att in attachments) {
                    collectAttachmentImages(att, commentImages)
                }
            }

            val isPinned = forcedPinned || isPinnedCommentObject(commentObj)
            val commentId = commentObj.str("legacy_fbid") ?: commentObj.str("id")
            val createdAt = commentObj.long("created_time") ?: 0L
            val fp = computeCommentFingerprint(
                scope = scope,
                commentId = commentId,
                text = cleanedText,
                urls = extractedUrls.toList(),
            )
            val candidate = FacebookPinnedCommentData(
                fingerprint = fp,
                commentId = commentId,
                authorName = authorObj.str("name").orEmpty(),
                authorId = authorObj.str("id"),
                createdAtSec = createdAt,
                text = cleanedText,
                extractedUrls = extractedUrls.toList(),
                imageUrls = commentImages.toList(),
                isExplicitlyPinned = isPinned,
            )
            if (!candidate.hasPublishableContent) return

            // Record if explicitly pinned OR surfaced as top/interesting comment by the post author
            // OR carries an outbound link / photo.
            val eligible = isPinned || fromInterestingTop ||
                candidate.extractedUrls.isNotEmpty() || candidate.imageUrls.isNotEmpty()
            if (!eligible) return

            val dedupKey = commentId ?: fp
            if (seenKeys.add(dedupKey)) {
                out += candidate
            } else if (isPinned) {
                // Upgrade an earlier non-pinned entry to explicitly pinned if the pinned wrapper visits it.
                val idx = out.indexOfFirst { (it.commentId ?: it.fingerprint) == dedupKey }
                if (idx >= 0 && !out[idx].isExplicitlyPinned) {
                    out[idx] = out[idx].copy(isExplicitlyPinned = true)
                }
            }
        }

        walkJsonObjects(element, SKIP_NESTED_STORY_KEYS) { obj ->
            // Explicit pinned_comment wrapper when present.
            val pinnedObj = obj["pinned_comment"] as? JsonObject
            if (pinnedObj != null) {
                val inner = (pinnedObj["comment"] as? JsonObject) ?: pinnedObj
                maybeAddComment(inner, forcedPinned = true, fromInterestingTop = true)
            }

            // Comet's interesting_top_level_comments surfaces pinned / highlighted comments first.
            val interesting = obj["interesting_top_level_comments"] as? JsonArray
            if (interesting != null) {
                for (item in interesting) {
                    val c = (item as? JsonObject)?.get("comment") as? JsonObject ?: continue
                    maybeAddComment(c, forcedPinned = false, fromInterestingTop = true)
                }
            }

            // General Comment nodes on post permalink pages (display_comments / comments.edges).
            val isCommentNode = obj.str("__typename") == "Comment" ||
                (obj.containsKey("author") && (obj.containsKey("body") || obj.containsKey("preferred_body")))
            if (isCommentNode) {
                maybeAddComment(obj, forcedPinned = false, fromInterestingTop = false)
            }
        }
    }

    private fun selectBestPinnedAuthorComment(
        candidates: List<FacebookPinnedCommentData>,
    ): FacebookPinnedCommentData? {
        if (candidates.isEmpty()) return null
        // 1. Explicitly pinned comment by the same account always wins.
        candidates.firstOrNull { it.isExplicitlyPinned }?.let { return it }
        // 2. Otherwise prefer a top-level comment by the same account containing a link.
        candidates.firstOrNull { it.extractedUrls.isNotEmpty() }?.let { return it }
        // 3. Otherwise the first top-level same-author comment surfaced by Facebook.
        return candidates.first()
    }

    private fun isSameFacebookAuthor(
        commentObj: JsonObject,
        authorObj: JsonObject,
        pageId: String?,
        pageName: String,
        canonicalUrl: String,
    ): Boolean {
        val authorId = authorObj.str("id")?.trim()
        if (!pageId.isNullOrBlank() && !authorId.isNullOrBlank() && authorId == pageId.trim()) {
            return true
        }

        val authorUrl = authorObj.str("url")?.trim()
        if (!authorUrl.isNullOrBlank()) {
            val normalizedAuthorUrl = FacebookUrlNormalizer.normalize(authorUrl)
            if (normalizedAuthorUrl != null && normalizedAuthorUrl.equals(canonicalUrl, ignoreCase = true)) {
                return true
            }
        }

        // Check explicit "Author" badge rendered by Facebook Comet on author comments.
        val hasAuthorBadge = hasAuthorIdentityBadge(commentObj)
        val authorName = authorObj.str("name")?.trim().orEmpty()
        if (hasAuthorBadge && (pageName.isBlank() || authorName.equals(pageName.trim(), ignoreCase = true))) {
            return true
        }

        val authorType = authorObj.str("__typename")
        if (pageName.isNotBlank() &&
            authorName.equals(pageName.trim(), ignoreCase = true) &&
            (authorType.equals("Page", ignoreCase = true) || authorType == null)
        ) {
            return true
        }

        return false
    }

    private fun isPinnedCommentObject(commentObj: JsonObject): Boolean {
        if ((commentObj["is_pinned"] as? JsonPrimitive)?.booleanOrNull == true) return true
        if ((commentObj["is_author_pinned"] as? JsonPrimitive)?.booleanOrNull == true) return true
        val upperBadge = commentObj["comment_upper_badge_renderer"]
        if (upperBadge != null && upperBadge is JsonObject) {
            val raw = upperBadge.toString().lowercase()
            if (raw.contains("pin")) return true
        }
        return false
    }

    private fun hasAuthorIdentityBadge(commentObj: JsonObject): Boolean {
        val badgeObj = commentObj["comet_comment_author_name_and_badges_renderer"] as? JsonObject
            ?: return false
        var found = false
        walkJsonObjects(badgeObj) { obj ->
            if (found) return@walkJsonObjects
            if ((obj["is_author"] as? JsonPrimitive)?.booleanOrNull == true) {
                found = true
                return@walkJsonObjects
            }
            val typeName = obj.str("__typename").orEmpty().lowercase()
            if (typeName.contains("authorbadge") || typeName.contains("author_badge")) {
                found = true
                return@walkJsonObjects
            }
            val label = (obj.str("text") ?: obj.str("label") ?: obj.str("badge_text")).orEmpty().trim()
            if (label.equals("author", ignoreCase = true) || label.equals("creator", ignoreCase = true)) {
                found = true
            }
        }
        return found
    }

    private fun extractUrlsFromComment(
        commentObj: JsonObject,
        cleanedText: String,
        out: LinkedHashSet<String>,
    ) {
        // 1. Inline URLs in comment body text.
        for (m in INLINE_URL_REGEX.findAll(cleanedText)) {
            val cleaned = unwrapFacebookRedirectUrl(m.value.trimEnd('.', ',', ';', ')', ']', '!'))
            if (isExternalOrLinkUrl(cleaned)) out += cleaned
        }

        // 2. Entity URLs inside body.ranges / preferred_body.ranges (Facebook often
        //    stores the full target URL in entity.external_url or entity.url).
        for (bodyKey in listOf("preferred_body", "body")) {
            val bodyObj = commentObj[bodyKey] as? JsonObject ?: continue
            val ranges = bodyObj["ranges"] as? JsonArray ?: continue
            for (r in ranges) {
                val entity = (r as? JsonObject)?.get("entity") as? JsonObject ?: continue
                val candidate = entity.str("external_url") ?: entity.str("url") ?: continue
                val cleaned = unwrapFacebookRedirectUrl(candidate)
                if (isExternalOrLinkUrl(cleaned)) out += cleaned
            }
        }

        // 3. Link-preview attachments (e.g. a card attachment on a comment).
        val attachments = commentObj["attachments"] as? JsonArray ?: return
        walkJsonObjects(attachments) { obj ->
            val candidate = obj.str("external_url")
                ?: (obj["web_link"] as? JsonObject)?.str("url")
                ?: (obj["target"] as? JsonObject)?.str("external_url")
                ?: obj.str("url")
            if (!candidate.isNullOrBlank()) {
                val cleaned = unwrapFacebookRedirectUrl(candidate)
                if (isExternalOrLinkUrl(cleaned)) out += cleaned
            }
        }
    }

    private fun unwrapUrlsInText(text: String): String {
        if (!text.contains("facebook.com/l.php", ignoreCase = true) && !text.contains("fbclid=", ignoreCase = true)) {
            return text
        }
        return INLINE_URL_REGEX.replace(text) { m ->
            unwrapFacebookRedirectUrl(m.value)
        }
    }

    private fun isExternalOrLinkUrl(url: String): Boolean {
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            return false
        }
        val lower = url.lowercase()
        // Exclude Facebook CDN image assets and profile links to the page itself.
        if (lower.contains("fbcdn.net") || lower.contains("fbsbx.com")) return false
        if (lower.contains("facebook.com/hashtag/")) return false
        return true
    }

    private fun collectAttachmentImages(element: JsonElement, out: LinkedHashSet<String>) {
        // Walk media objects inside attachments; pick one best URI per media item
        // (viewer_image > photo_image > image > preferred_thumbnail.image) so we
        // don't emit both thumbnail and full-res copies of the same photo.
        walkJsonObjects(element) { obj ->
            val media = obj["media"] as? JsonObject ?: return@walkJsonObjects
            val best = (media["viewer_image"] as? JsonObject)?.str("uri")
                ?: (media["photo_image"] as? JsonObject)?.str("uri")
                ?: (media["image"] as? JsonObject)?.str("uri")
                ?: ((media["preferred_thumbnail"] as? JsonObject)?.get("image") as? JsonObject)?.str("uri")
                ?: (media["thumbnailImage"] as? JsonObject)?.str("uri")
            if (!best.isNullOrBlank() && best.startsWith("http")) {
                out += best
            }
        }
    }

    private fun extractJsonObjectAfterMarker(
        source: String,
        marker: String,
        keyPrefix: String,
    ): String? {
        val markerIdx = source.indexOf(marker)
        if (markerIdx < 0) return null
        val keyIdx = source.indexOf(keyPrefix, markerIdx)
        if (keyIdx < 0) return null
        val openBrace = source.indexOf('{', keyIdx + keyPrefix.length)
        if (openBrace < 0) return null

        var depth = 0
        var inString = false
        var escaped = false
        for (i in openBrace until source.length) {
            val c = source[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return source.substring(openBrace, i + 1)
                    }
                }
            }
        }
        return null
    }

    private fun extractMetaTags(html: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for (match in META_TAG_REGEX.findAll(html)) {
            val tag = match.value
            val attrs = HashMap<String, String>()
            for (attr in ATTR_REGEX.findAll(tag)) {
                val key = attr.groupValues[1].lowercase()
                val value = attr.groupValues[2].ifEmpty { attr.groupValues[3] }
                attrs[key] = unescapeHtml(value)
            }
            val prop = attrs["property"] ?: attrs["name"] ?: continue
            val content = attrs["content"] ?: continue
            result.putIfAbsent(prop.lowercase(), content)
        }
        return result
    }

    private fun extractBioFromOgDescription(ogDesc: String, name: String?): String {
        if (ogDesc.isBlank()) return ""
        // Typical format: "Mark Zuckerberg. 121,433,940 followers · 642,564 talking about this. Bringing the world closer together."
        val talkingMarker = "talking about this."
        val idx = ogDesc.indexOf(talkingMarker, ignoreCase = true)
        if (idx >= 0) {
            return ogDesc.substring(idx + talkingMarker.length).trim()
        }
        val likesMarker = "likes."
        val lIdx = ogDesc.indexOf(likesMarker, ignoreCase = true)
        if (lIdx >= 0) {
            return ogDesc.substring(lIdx + likesMarker.length).trim()
        }
        val cleaned = if (!name.isNullOrBlank() && ogDesc.startsWith("$name.", ignoreCase = true)) {
            ogDesc.substring(name.length + 1).trim()
        } else {
            ogDesc
        }
        return cleaned
    }

    private fun cleanFacebookTitle(title: String): String = title
        .removeSuffix(" | Facebook")
        .removeSuffix(" - Facebook")
        .removeSuffix(" - Home | Facebook")
        .trim()

    private fun isLoginWallTitle(title: String): Boolean {
        val lower = title.lowercase()
        return lower == "facebook" ||
            lower.contains("log in or sign up") ||
            lower.contains("log into facebook") ||
            lower.contains("content not found") ||
            lower.contains("page not found")
    }

    private fun isHigherResAvatar(candidate: String, existing: String?): Boolean {
        if (existing.isNullOrBlank()) return true
        // og:image usually has s720x720 whereas plugin avatar can be smaller (e.g. s200x200 or p50x50)
        val candSize = extractCdnSizeHint(candidate)
        val existSize = extractCdnSizeHint(existing)
        return candSize > existSize
    }

    private fun extractCdnSizeHint(url: String): Int {
        val m = Regex("""[sp](\d{2,4})x(\d{2,4})""").find(url)
        return m?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 400
    }

    private fun normalizeForKey(text: String): String = text
        .lowercase()
        .replace(Regex("""\s+"""), " ")
        .trim()

    private fun walkJsonObjects(element: JsonElement, visitor: (JsonObject) -> Unit) {
        walkJsonObjects(element, emptySet(), visitor)
    }

    /**
     * Walks [element], visiting every JsonObject with [visitor]. [skipKeys] names
     * keys whose subtrees must not be visited at all — a nested shared-story
     * subtree (e.g. `attachedStory`) belongs to a *different* post, so it is
     * skipped by the comment collector to keep pinned comments on the right post.
     */
    private fun walkJsonObjects(element: JsonElement, skipKeys: Set<String>, visitor: (JsonObject) -> Unit) {
        when (element) {
            is JsonObject -> {
                visitor(element)
                for ((key, value) in element.entries) {
                    if (key !in skipKeys) walkJsonObjects(value, skipKeys, visitor)
                }
            }
            is JsonArray -> {
                for (item in element) {
                    walkJsonObjects(item, skipKeys, visitor)
                }
            }
            else -> Unit
        }
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun JsonObject.long(key: String): Long? =
        (this[key] as? JsonPrimitive)?.longOrNull

    internal fun unescapeHtml(input: String): String {
        if (!input.contains('&')) return input
        var out = input
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#039;", "'")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
        out = Regex("""&#x([0-9A-Fa-f]+);""").replace(out) { m ->
            val cp = m.groupValues[1].toIntOrNull(16)
            if (cp != null && Character.isValidCodePoint(cp)) String(Character.toChars(cp)) else m.value
        }
        out = Regex("""&#(\d+);""").replace(out) { m ->
            val cp = m.groupValues[1].toIntOrNull()
            if (cp != null && Character.isValidCodePoint(cp)) String(Character.toChars(cp)) else m.value
        }
        return out
    }
}
