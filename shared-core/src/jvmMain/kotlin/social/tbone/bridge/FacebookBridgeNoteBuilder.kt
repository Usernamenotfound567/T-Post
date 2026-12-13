package social.tbone.bridge

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import social.tbone.nostr.EventKind
import social.tbone.nostr.UnsignedEvent

/**
 * Converts a scraped [FacebookPostData] plus its Blossom-hosted media into a
 * ready-to-sign [UnsignedEvent].
 *
 * Two shapes exist:
 *  - [buildNote] — the default, a `kind 1` text note (Facebook, Bluesky, Telegram,
 *    MySpace).
 *  - [buildLongFormNote] — a **NIP-23 `kind 30023`** article, used for Substack.
 *    An essay published as `kind 1` loses its title, its headings and, in most
 *    clients, everything past a handful of paragraphs, so long-form sources are
 *    routed here instead.
 *
 * Pure Kotlin (no android.* dependencies) so formatting, NIP-92 `imeta` tags,
 * NIP-12 `#hashtag` tags, NIP-23 metadata tags and timestamp bounds are all JVM
 * unit-tested.
 */
object FacebookBridgeNoteBuilder {

    private val HASHTAG_REGEX = Regex("""(?:^|\s)#([A-Za-z0-9_]{2,50})""")

    fun buildNote(
        pubkey: String,
        post: FacebookPostData,
        uploadedMedia: List<UploadedBridgeMedia>,
        includeSourceLink: Boolean = false,
        timestampMode: BridgeTimestampMode = BridgeTimestampMode.BRIDGED_TIME,
        nowSec: Long = System.currentTimeMillis() / 1000L,
        platformId: String? = null,
    ): UnsignedEvent {
        val parts = mutableListOf<String>()

        val primaryText = post.text.trim()
        if (primaryText.isNotEmpty()) {
            parts += primaryText
        }

        val sharedText = post.sharedText?.trim().orEmpty()
        if (sharedText.isNotEmpty() && !primaryText.contains(sharedText.take(40), ignoreCase = true)) {
            val header = post.sharedAuthor?.trim()?.takeIf { it.isNotEmpty() }?.let { "Shared from $it:" }
            parts += if (header != null) "$header\n$sharedText" else sharedText
        }

        val linkTitle = post.linkTitle?.trim().orEmpty()
        val linkDomain = post.linkDomain?.trim().orEmpty()
        val linkUrl = post.linkUrl?.trim().orEmpty()
        if (linkUrl.isNotEmpty() && !primaryText.contains(linkUrl, ignoreCase = true)) {
            parts += if (linkTitle.isNotEmpty() && !primaryText.contains(linkTitle, ignoreCase = true)) {
                "$linkTitle\n$linkUrl"
            } else {
                linkUrl
            }
        } else if (linkTitle.isNotEmpty() && !primaryText.contains(linkTitle, ignoreCase = true)) {
            parts += if (linkDomain.isNotEmpty()) "$linkTitle ($linkDomain)" else linkTitle
        }

        if (uploadedMedia.isNotEmpty()) {
            parts += uploadedMedia.joinToString("\n") { it.url }
        }

        if (includeSourceLink && !post.permalinkUrl.isNullOrBlank()) {
            parts += post.permalinkUrl
        }

        val content = parts.joinToString("\n\n").trim()

        val tags = mutableListOf<JsonArray>()

        // NIP-36 content-warning tag when the source post carries a CW (e.g. Mastodon).
        post.contentWarning?.trim()?.takeIf { it.isNotEmpty() }?.let { cw ->
            tags += JsonArray(listOf(JsonPrimitive("content-warning"), JsonPrimitive(cw)))
        }

        // NIP-92 imeta tags for every Blossom-hosted attachment so Nostr clients
        // can size, verify and — for videos — play the media inline. A video's
        // poster frame travels in the same tag as `image`, never as its own
        // attachment, so clients show a player instead of a photo.
        for (media in uploadedMedia) {
            tags += imetaTag(media)
        }

        // NIP-12 hashtag tags extracted from the text.
        val seenTags = LinkedHashSet<String>()
        for (m in HASHTAG_REGEX.findAll(content)) {
            val tag = m.groupValues[1].lowercase()
            if (seenTags.add(tag)) {
                tags += JsonArray(listOf(JsonPrimitive("t"), JsonPrimitive(tag)))
            }
        }

        // Timestamp: the bridge's configured mode decides — "time bridged"
        // (default) stamps nowSec, "matched original time" keeps the source
        // platform's publication time with a sanity fallback to nowSec.
        val createdAt = timestampMode.resolveCreatedAt(post.createdAtSec, nowSec)

        val event = UnsignedEvent(
            pubkey = pubkey,
            createdAt = createdAt,
            kind = EventKind.TEXT_NOTE,
            tags = tags,
            content = content,
        )
        return attribute(event, platformId, post.permalinkUrl, post.fingerprint)
    }

    /**
     * Converts a pinned (or top) comment authored by the same Facebook account
     * into a Nostr NIP-10 kind-1 reply pointing to [parentEventId] as `"root"`.
     */
    fun buildPinnedCommentReply(
        pubkey: String,
        parentEventId: String,
        parentCreatedAtSec: Long,
        comment: FacebookPinnedCommentData,
        uploadedMedia: List<UploadedBridgeMedia>,
        relayHint: String = "",
        timestampMode: BridgeTimestampMode = BridgeTimestampMode.BRIDGED_TIME,
        nowSec: Long = System.currentTimeMillis() / 1000L,
        platformId: String? = null,
        parentPermalinkUrl: String? = null,
    ): UnsignedEvent {
        val parts = mutableListOf<String>()

        val commentText = comment.text.trim()
        if (commentText.isNotEmpty()) {
            parts += commentText
        }

        // Append any extracted link URLs (e.g. from comment link cards or entity ranges)
        // that aren't already visible verbatim in the comment text.
        val missingUrls = comment.extractedUrls.filter { url ->
            url.isNotBlank() && !commentText.contains(url, ignoreCase = true)
        }
        if (missingUrls.isNotEmpty()) {
            parts += missingUrls.joinToString("\n")
        }

        if (uploadedMedia.isNotEmpty()) {
            parts += uploadedMedia.joinToString("\n") { it.url }
        }

        val content = parts.joinToString("\n\n").trim()

        val tags = mutableListOf<JsonArray>()
        // NIP-10 explicit root reply tag so every Nostr client threads the
        // author's pinned link/comment directly underneath the bridged post.
        tags += JsonArray(
            listOf(
                JsonPrimitive("e"),
                JsonPrimitive(parentEventId),
                JsonPrimitive(relayHint),
                JsonPrimitive("root"),
            ),
        )
        tags += JsonArray(
            listOf(
                JsonPrimitive("p"),
                JsonPrimitive(pubkey),
            ),
        )

        for (media in uploadedMedia) {
            tags += imetaTag(media)
        }

        val seenTags = LinkedHashSet<String>()
        for (m in HASHTAG_REGEX.findAll(content)) {
            val tag = m.groupValues[1].lowercase()
            if (seenTags.add(tag)) {
                tags += JsonArray(listOf(JsonPrimitive("t"), JsonPrimitive(tag)))
            }
        }

        val candidateTime = timestampMode.resolveCreatedAt(comment.createdAtSec, nowSec)
        val minReplyTime = (parentCreatedAtSec + 1L).coerceAtMost(nowSec)
        val createdAt = maxOf(candidateTime, minReplyTime)

        val event = UnsignedEvent(
            pubkey = pubkey,
            createdAt = createdAt,
            kind = EventKind.TEXT_NOTE,
            tags = tags,
            content = content,
        )
        // The reply's proxy id is its parent's permalink plus a comment marker,
        // so a client can tell the two apart while still linking to the thread.
        val replyPermalink = parentPermalinkUrl
            ?.trim()
            ?.takeIf { it.startsWith("http") }
            ?.let { "$it#comment-${comment.fingerprint}" }
        return attribute(event, platformId, replyPermalink, comment.fingerprint)
    }

    /**
     * Builds a NIP-23 long-form article (`kind 30023`) from a long-form source post.
     *
     * Tags, per NIP-23:
     *  - `d` — addressable identifier, derived from the source slug so re-syncing the
     *    same article replaces the old event instead of duplicating it;
     *  - `title`, `summary`, `published_at` — the article's identity in clients;
     *  - `t` — hashtags, matching the note path;
     *  - `imeta` — the same NIP-92 media tags as notes, so article images still
     *    resolve to the user's own Blossom server.
     *
     * Content is Markdown (what NIP-23 consumers render), and the source link is
     * appended only when the bridge asks for it, exactly like [buildNote].
     */
    fun buildLongFormNote(
        pubkey: String,
        post: FacebookPostData,
        uploadedMedia: List<UploadedBridgeMedia> = emptyList(),
        includeSourceLink: Boolean = false,
        timestampMode: BridgeTimestampMode = BridgeTimestampMode.BRIDGED_TIME,
        nowSec: Long = System.currentTimeMillis() / 1000L,
        platformId: String? = null,
    ): UnsignedEvent {
        val body = post.longFormBody?.trim().orEmpty()
        val title = post.longFormTitle?.trim()?.takeIf { it.isNotEmpty() }
            ?: body.lineSequence().firstOrNull { it.isNotBlank() }?.take(120)
            ?: "Untitled"

        val parts = mutableListOf<String>()
        if (body.isNotEmpty()) parts += body
        if (uploadedMedia.isNotEmpty()) parts += uploadedMedia.joinToString("\n") { it.url }
        if (includeSourceLink) {
            post.permalinkUrl?.trim()?.takeIf { it.startsWith("http") }?.let { parts += it }
        }
        val content = parts.joinToString("\n\n").trim()

        val tags = mutableListOf<JsonArray>()
        tags += JsonArray(listOf(JsonPrimitive("d"), JsonPrimitive(articleIdentifier(post, title))))
        tags += JsonArray(listOf(JsonPrimitive("title"), JsonPrimitive(title)))

        post.longFormSummary?.trim()?.takeIf { it.isNotEmpty() && it != body }?.let { summary ->
            tags += JsonArray(listOf(JsonPrimitive("summary"), JsonPrimitive(summary)))
        }
        // NIP-23 wants the *original* publication time in `published_at`
        // regardless of mode; the event's own createdAt follows the bridge's
        // timestamp mode (bridge time by default, matched time when chosen).
        if (post.createdAtSec > 0L) {
            tags += JsonArray(
                listOf(JsonPrimitive("published_at"), JsonPrimitive(post.createdAtSec.toString())),
            )
        }

        post.contentWarning?.trim()?.takeIf { it.isNotEmpty() }?.let { cw ->
            tags += JsonArray(listOf(JsonPrimitive("content-warning"), JsonPrimitive(cw)))
        }

        for (media in uploadedMedia) {
            tags += imetaTag(media)
        }

        val seenTags = LinkedHashSet<String>()
        for (m in HASHTAG_REGEX.findAll(content)) {
            val tag = m.groupValues[1].lowercase()
            if (seenTags.add(tag)) {
                tags += JsonArray(listOf(JsonPrimitive("t"), JsonPrimitive(tag)))
            }
        }

        val createdAt = timestampMode.resolveCreatedAt(post.createdAtSec, nowSec)

        val event = UnsignedEvent(
            pubkey = pubkey,
            createdAt = createdAt,
            kind = EventKind.LONG_FORM_ARTICLE,
            tags = tags,
            content = content,
        )
        return attribute(event, platformId, post.permalinkUrl, post.fingerprint)
    }

    /**
     * Labels a bridged event "Bridged from <platform> by T-Post" the way Nostr
     * clients read it: a NIP-48 `proxy` tag for the source object and a NIP-89
     * `client` tag for the bridge. No-op when [platformId] is unknown.
     */
    private fun attribute(
        event: UnsignedEvent,
        platformId: String?,
        permalinkUrl: String?,
        fingerprint: String,
    ): UnsignedEvent {
        if (platformId.isNullOrBlank()) return event
        return BridgeAttribution.decorate(
            event = event,
            platformId = platformId,
            sourceObjectId = BridgeAttribution.sourceObjectId(platformId, permalinkUrl, fingerprint),
        )
    }

    /**
     * Stable `d` tag value: the source slug when there is one (so the same article
     * is replaceable across syncs), otherwise a slugified title. Never empty —
     * `kind 30023` without `d` is not addressable.
     */
    internal fun articleIdentifier(post: FacebookPostData, title: String): String {
        val slug = post.postId?.trim()?.takeIf { it.isNotEmpty() }
            ?: post.permalinkUrl?.trim()?.trimEnd('/')?.substringAfterLast('/')
                ?.takeIf { it.isNotEmpty() }
        if (slug != null) return slug.take(120)
        val titleSlug = title.lowercase()
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
            .take(80)
        return titleSlug.ifEmpty { post.fingerprint.take(32) }
    }

    /**
     * Builds one NIP-92 `imeta` tag.
     *
     * Videos additionally carry `duration` and, when a poster was uploaded,
     * `image` + `blurhash`. Sending `m video/mp4` is what makes a client render a
     * player: a video URL announced as `image/jpeg` (the pre-0.9 behaviour, which
     * uploaded the poster frame) is indistinguishable from a photo.
     */
    internal fun imetaTag(media: UploadedBridgeMedia): JsonArray {
        val fields = mutableListOf("imeta", "url ${media.url}", "m ${media.mime.ifBlank { "image/jpeg" }}")
        if (media.sha256.isNotBlank()) fields += "x ${media.sha256}"
        if (media.sizeBytes > 0L) fields += "size ${media.sizeBytes}"
        if (media.width != null && media.height != null && media.width > 0 && media.height > 0) {
            fields += "dim ${media.width}x${media.height}"
        }
        if (media.isVideo) {
            val duration = media.durationSeconds
            if (duration != null && duration > 0.0) {
                fields += "duration ${formatSeconds(duration)}"
            }
            media.thumbnailUrl?.takeIf { it.startsWith("http") }?.let { fields += "image $it" }
            media.blurhash?.takeIf { it.isNotBlank() }?.let { fields += "blurhash $it" }
        }
        return JsonArray(fields.map { JsonPrimitive(it) })
    }

    /** One decimal at most, and `12` rather than `12.0` — some clients reject the latter. */
    private fun formatSeconds(seconds: Double): String {
        val rounded = kotlin.math.round(seconds * 10.0) / 10.0
        return if (rounded % 1.0 == 0.0) rounded.toLong().toString() else rounded.toString()
    }
}
