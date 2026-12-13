package social.tbone.media.blossom

/**
 * Pure server-selection policy for uploads — kept free of Android/OkHttp types
 * so the exact ordering rules can be unit-tested.
 *
 * Ported from upstream T-Bone; the two rules below are upstream's, unchanged.
 */
object BlossomServerPool {

    /**
     * Orders the list of servers an upload may be tried against:
     *
     *  - When [preferred] is explicitly chosen on the upload screen, it is a hard
     *    user override: **only** `[preferred]` is returned. Settings rules
     *    (Beaver Mode, default server, enabled pool) are bypassed and the
     *    upload will never silently fail over to a different server the user
     *    did not choose.
     *  - When [preferred] is null/blank (auto / Settings rules), [default]
     *    (if present in [pool]) is tried first, followed by every remaining
     *    member of [pool] (shuffled) for automatic failover.
     *
     * Entries that are not in [pool] are ignored for [default], and duplicates
     * are collapsed so a server can never be tried twice in one upload.
     *
     * [shuffle] is injectable so tests get deterministic order.
     */
    fun orderedCandidates(
        pool: List<String>,
        preferred: String?,
        default: String?,
        shuffle: (List<String>) -> List<String> = { it.shuffled() },
    ): List<String> {
        val explicit = preferred?.trim()?.trimEnd('/')?.takeIf { it.isNotBlank() }
        if (explicit != null) {
            return listOf(explicit)
        }
        val ordered = LinkedHashSet<String>()
        default?.let { if (it in pool) ordered += it }
        ordered += shuffle(pool)
        // Nothing enabled and nothing explicitly picked: fail closed rather than
        // inventing a server.
        return ordered.toList()
    }

    /**
     * Resolves the exact ordered server list for one upload.
     *
     * When [preferredServer] is non-blank (an explicit pick on the upload
     * screen), Beaver Mode and Settings rules are bypassed completely —
     * [fetchPublished] is never called and ONLY that server is returned.
     *
     * Beaver Mode: the online (published) list is the authority, re-read on
     * every upload, so a change made from another client takes effect on the
     * very next upload. A failed/empty fetch falls back to the local list.
     *
     * [shuffle] is injectable so tests get deterministic order.
     */
    suspend fun resolveUploadCandidates(
        preferredServer: String?,
        beaverMode: Boolean,
        localPool: List<String>,
        defaultServer: String?,
        fetchPublished: suspend () -> List<String>,
        shuffle: (List<String>) -> List<String> = { it.shuffled() },
    ): List<String> {
        val explicit = preferredServer?.trim()?.trimEnd('/')?.takeIf { it.isNotBlank() }
        if (explicit != null) {
            return orderedCandidates(
                pool = emptyList(),
                preferred = explicit,
                default = null,
                shuffle = shuffle,
            )
        }

        // Beaver Mode: the online (published) list is the authority, re-read on
        // every upload, so a change made from another client takes effect on the
        // very next attachment. A failed/empty fetch falls back to the local list.
        val (pool, useLocalDefault) = if (beaverMode) {
            val online = fetchPublished()
            if (online.isEmpty()) {
                localPool to false
            } else {
                online to false
            }
        } else {
            localPool to true
        }

        return orderedCandidates(
            pool = pool,
            preferred = null,
            default = defaultServer.takeIf { useLocalDefault },
            shuffle = shuffle,
        )
    }
}
