package social.tbone.bridge

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.jsonPrimitive
import social.tbone.nostr.UnsignedEvent

/**
 * The "Bridged from &lt;platform&gt; by T-Post" attribution every social bridge
 * puts on its mirrored Nostr identity.
 *
 * Two layers, because Nostr clients render bridged content in two ways:
 *
 *  - **The profile.** The mirrored account's `kind 0` `about` field starts with
 *    the plain sentence, so every client that shows a bio shows it, and the
 *    sentence can be updated later by re-publishing the replaceable metadata
 *    event (which is how bridges created by older versions are upgraded).
 *  - **The events.** Every bridged note/article carries a NIP-48 `proxy` tag
 *    pointing at its source object, so clients that understand the tag can
 *    label or de-duplicate the content. The NIP-89 `client` tag is left to the
 *    signer, exactly as for every other event the app signs.
 *
 * Pure Kotlin so the wording and the tag shape are unit-tested.
 */
object BridgeAttribution {

    const val CLIENT_NAME = "T-Post"

    /**
     * Bumped whenever the wording changes. A bridge row stores the version its
     * published profile was last written with; rows behind
     * [CURRENT_VERSION] are re-published on the next start or sync, which is
     * what updates bridges created by older builds.
     */
    const val CURRENT_VERSION = 1

    private const val PROXY_TAG = "proxy"

    /** Human name of the platform a bridge mirrors, including retired ones. */
    fun sourceName(platformId: String?): String = when {
        BridgePlatform.isRetired(platformId) -> "Mastodon"
        else -> BridgePlatform.fromIdOrNull(platformId)?.displayName
            ?: platformId?.trim()?.takeIf { it.isNotEmpty() }
            ?: "another platform"
    }

    /** The sentence itself, e.g. `Bridged from Facebook by T-Post`. */
    fun line(platformId: String?): String = "Bridged from ${sourceName(platformId)} by $CLIENT_NAME"

    /** Lower-case NIP-48 protocol name for the platform, e.g. `facebook`. */
    fun protocol(platformId: String?): String =
        sourceName(platformId).lowercase().replace(Regex("[^a-z0-9]+"), "")

    /**
     * The mirrored account's `about` text: the attribution line first, then the
     * source account's own bio. A bio that already carries this exact line is
     * not doubled; a *different* bridge's line in the source bio is kept, so a
     * bridge of a bridge still says which platform it came from and by whom.
     */
    fun profileAbout(platformId: String?, sourceBio: String?): String? {
        val attribution = line(platformId)
        val bio = sourceBio?.trim().orEmpty()
        return when {
            bio.isEmpty() -> attribution
            bio.startsWith(attribution) -> bio
            else -> "$attribution\n\n$bio"
        }
    }

    /**
     * NIP-48 `proxy` id for a bridged object: the source permalink when the
     * platform has one, otherwise a stable URN built from the bridge's own
     * de-duplication key (Harbor has no public web permalink, for instance).
     */
    fun sourceObjectId(platformId: String?, permalinkUrl: String?, fingerprint: String): String =
        permalinkUrl?.trim()?.takeIf { it.startsWith("http") }
            ?: "urn:tpost-bridge:${protocol(platformId)}:$fingerprint"

    /**
     * Adds the NIP-48 `proxy` tag to [event] unless one is already present.
     * Always applied to bridged events: mirroring someone else's posts must
     * stay traceable to their source.
     */
    fun decorate(event: UnsignedEvent, platformId: String?, sourceObjectId: String): UnsignedEvent {
        if (event.tags.any { it.name() == PROXY_TAG }) return event
        val proxy = buildJsonArray {
            add(JsonPrimitive(PROXY_TAG))
            add(JsonPrimitive(sourceObjectId))
            add(JsonPrimitive(protocol(platformId)))
        }
        return event.copy(tags = event.tags + listOf(proxy))
    }

    private fun JsonArray.name(): String? = firstOrNull()?.jsonPrimitive?.content
}
