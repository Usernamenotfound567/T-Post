package social.tbone.bridge

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import social.tbone.Tunables
import social.tbone.account.Account
import social.tbone.account.AccountRepository
import social.tbone.account.SignerType
import social.tbone.account.signer.LocalKeySigner
import social.tbone.account.signer.NostrSigner
import social.tbone.account.signer.NostrSignerFactory
import social.tbone.db.BlossomBlobDao
import social.tbone.db.BlossomBlobEntity
import social.tbone.db.FacebookBridgeDao
import social.tbone.db.FacebookBridgeEntity
import social.tbone.db.FacebookBridgedPostEntity
import social.tbone.media.AndroidDownloadedMedia
import social.tbone.media.LinkedMediaDownloadRequest
import social.tbone.media.LinkedMediaDownloader
import social.tbone.media.MediaProcessor
import social.tbone.media.VideoUploadPolicy
import social.tbone.media.blossom.BlossomClient
import social.tbone.media.blossom.BlossomServerUrl
import social.tbone.media.blossom.BlossomUploader
import social.tbone.nostr.EventKind
import social.tbone.nostr.NostrJson
import social.tbone.nostr.ProfileContent
import social.tbone.nostr.UnsignedEvent
import social.tbone.nostr.hexToBytes
import social.tbone.nostr.toHex
import social.tbone.profile.ProfileRepository
import social.tbone.settings.AppSettings
import timber.log.Timber
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * End-to-end manager for Facebook-to-Nostr bridges.
 *
 * Responsibilities:
 *  - Creating a bridge: scrapes the Facebook profile, generates a dedicated
 *    local-key Nostr account (without switching away from the user's current
 *    account), downloads & uploads the profile picture (+ cover banner) via
 *    Blossom, publishes kind-0 profile metadata to Nostr relays, records the
 *    initial baseline (or optionally backfills recent posts), and schedules the
 *    periodic [android.app.AlarmManager] wakeup.
 *  - Syncing a bridge: serializes per bridge via a [Mutex], fetches latest
 *    posts, diffs against `fb_bridged_posts`, downloads each post's images,
 *    strips EXIF / compresses via [MediaProcessor], uploads to Blossom,
 *    publishes kind-1 notes with NIP-92 `imeta` tags via [BridgeRelayPublisher],
 *    and schedules the next wakeup alarm.
 *
 * Every mirrored account and every bridged post is labelled "Bridged from
 * &lt;platform&gt; by T-Post" (see [BridgeAttribution]).
 *
 * ### Not all at once
 * Bridges used to publish in a burst: every bridge ran on the same schedule,
 * so a device with several of them downloaded, transcoded and uploaded for all
 * of them in the same few seconds and every bridged account posted at once.
 * Wakeups are now staggered per bridge ([BridgeSyncStagger]) and bridged posts
 * go through one device-wide gate that keeps them [MIN_BRIDGE_PUBLISH_GAP_MS]
 * apart, however many bridges happen to be syncing.
 */
@Singleton
class FacebookBridgeManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dao: FacebookBridgeDao,
    private val blossomBlobDao: BlossomBlobDao,
    private val accountRepository: AccountRepository,
    private val signerFactory: NostrSignerFactory,
    private val blossomUploader: BlossomUploader,
    private val profileRepository: ProfileRepository,
    private val fetcher: SocialBridgeFetcher,
    private val relayPublisher: BridgeRelayPublisher,
    private val alarmScheduler: FacebookBridgeAlarmScheduler,
    private val appSettings: AppSettings,
    private val linkedMediaDownloader: LinkedMediaDownloader,
) {

    private val syncLocks = ConcurrentHashMap<Long, Mutex>()

    /**
     * One device-wide gate for bridged posts. Held for the whole pipeline of a
     * post — media download, re-encode, Blossom upload and the relay publish —
     * so two bridges never do that heavy work at the same time, and the next
     * bridged post always waits until the previous one is at least
     * [MIN_BRIDGE_PUBLISH_GAP_MS] old. That is what keeps a feed full of
     * bridged accounts from showing them as one block.
     */
    private val publishGate = Mutex()

    @Volatile private var lastBridgePublishAtMs = 0L

    fun observeBridges(): Flow<List<FacebookBridgeEntity>> = dao.observeAll()

    fun observePublishedPosts(bridgeId: Long, limit: Int = 20): Flow<List<FacebookBridgedPostEntity>> =
        dao.observePublishedPosts(bridgeId, limit)

    fun canScheduleExactAlarms(): Boolean = alarmScheduler.canScheduleExactAlarms()

    /**
     * Creates a new Facebook bridge, generates its dedicated mirrored Nostr
     * account, uploads avatar/banner to Blossom, publishes kind-0 metadata,
     * handles the initial post backfill/baseline, and starts the alarm schedule.
     */
    suspend fun createBridge(
        platform: BridgePlatform = BridgePlatform.FACEBOOK,
        rawProfileInput: String,
        syncIntervalMinutes: Int,
        initialBackfill: BridgeInitialBackfill = BridgeInitialBackfill.FUTURE_ONLY,
        includeSourceLink: Boolean = false,
        bridgePinnedComments: Boolean = true,
        timestampMode: BridgeTimestampMode = BridgeTimestampMode.BRIDGED_TIME,
        skipVideos: Boolean = false,
        onStep: (BridgeCreationStep) -> Unit = {},
    ): FacebookBridgeEntity = withContext(Dispatchers.IO) {
        val canonicalUrl = SocialBridgeUrlNormalizer.normalize(platform, rawProfileInput)
            ?: throw IllegalArgumentException(
                if (platform == BridgePlatform.HARBOR) {
                    "Enter a valid Harbor server URL and 64-hex identity key " +
                        "(e.g. https://harbor.example.com|${"0".repeat(64)})."
                } else {
                    "Enter a valid ${platform.displayName} handle or URL (${platform.inputPlaceholder})."
                },
            )

        val existing = dao.getByFbUrl(canonicalUrl)
        if (existing != null) {
            throw IllegalStateException("A bridge for ${existing.fbName} already exists.")
        }

        val interval = syncIntervalMinutes.coerceAtLeast(FacebookBridgeAlarmScheduler.MIN_INTERVAL_MINUTES)

        // 1. Fetch profile metadata + initial timeline posts from the source platform.
        onStep(BridgeCreationStep.FETCHING_PROFILE)
        val profile = fetcher.fetch(
            platform = platform,
            canonicalUrl = canonicalUrl,
            enrichProfile = true,
            includeDesktopForComments = bridgePinnedComments,
        )

        // 2. Generate a dedicated local secp256k1 account for this bridge.
        val (localSigner, encryptedPrivkey) = LocalKeySigner.generate()
        val relays = resolveRelaysForNewBridge()

        // 3. Download and upload profile picture (and cover banner) to Blossom.
        onStep(BridgeCreationStep.UPLOADING_AVATAR)
        val nostrAvatarUrl = profile.avatarUrl?.let { url ->
            runCatching {
                uploadRemoteImageToBlossom(
                    imageUrl = url,
                    signer = localSigner,
                    maxBytes = MediaProcessor.AVATAR_MAX_BYTES,
                    alt = "Profile picture for ${profile.name}",
                    prefix = "fb-avatar",
                ).url
            }.onFailure {
                Timber.w(it, "fb-bridge: avatar Blossom upload failed for %s", profile.name)
            }.getOrNull()
        }

        val nostrBannerUrl = profile.bannerUrl?.let { url ->
            runCatching {
                uploadRemoteImageToBlossom(
                    imageUrl = url,
                    signer = localSigner,
                    maxBytes = MediaProcessor.AVATAR_MAX_BYTES,
                    alt = "Profile banner for ${profile.name}",
                    prefix = "fb-banner",
                ).url
            }.onFailure {
                Timber.w(it, "fb-bridge: banner Blossom upload failed for %s", profile.name)
            }.getOrNull()
        }

        // 4. Register the new account in AccountRepository (keep current active account!)
        //    and publish kind-0 profile metadata to Nostr relays.
        onStep(BridgeCreationStep.CREATING_ACCOUNT)
        val account = Account(
            pubkey = localSigner.pubkey,
            displayName = profile.name,
            pictureUrl = nostrAvatarUrl,
            signerType = SignerType.LOCAL_KEY,
            relays = relays,
            relayListConfigured = true,
        )
        accountRepository.addAccount(
            account = account,
            encryptedPrivkey = encryptedPrivkey,
            makeActive = false,
        )

        val signer = signerFactory.forPubkey(localSigner.pubkey) ?: localSigner
        val metadataReport = publishProfileMetadata(
            signer = signer,
            platformId = platform.id,
            name = profile.name,
            sourceBio = profile.bio,
            pictureUrl = nostrAvatarUrl,
            bannerUrl = nostrBannerUrl,
            // Harbor canonical URLs carry "|identity" — the kind-0 website must stay a plain URL.
            website = profile.canonicalUrl.substringBefore('|'),
            relays = relays,
        )

        // 5. Persist the bridge entity.
        onStep(BridgeCreationStep.INITIAL_SYNC)
        val now = System.currentTimeMillis()
        val initialEntity = FacebookBridgeEntity(
            platform = platform.id,
            fbUrl = profile.canonicalUrl,
            fbPageId = profile.pageId,
            fbName = profile.name,
            fbBio = profile.bio,
            fbAvatarUrl = profile.avatarUrl,
            nostrPubkey = localSigner.pubkey,
            nostrAvatarUrl = nostrAvatarUrl,
            nostrBannerUrl = nostrBannerUrl,
            syncIntervalMinutes = interval,
            enabled = true,
            includeSourceLink = includeSourceLink,
            bridgePinnedComments = bridgePinnedComments,
            skipVideos = skipVideos,
            timestampMode = timestampMode.id,
            createdAt = now,
            lastSyncAt = now,
            lastStatus = if (metadataReport.succeeded) "profile created" else "profile saved locally (relay retry pending)",
            attributionVersion = if (metadataReport.succeeded) {
                BridgeAttribution.CURRENT_VERSION
            } else {
                0
            },
        )
        val bridgeId = dao.insert(initialEntity)
        var bridge = initialEntity.copy(id = bridgeId)

        // 6. Handle initial posts: either backfill N newest posts or mark baseline seen.
        // Posts carrying a video are skipped entirely when skipVideos is on — they
        // are neither published nor baselined, so flipping the flag off re-surfaces
        // them on the next sync.
        val sortedNewestFirst = profile.posts.sortedByDescending { it.createdAtSec }
        val publishable = if (skipVideos) {
            sortedNewestFirst.filter { it.videos.isEmpty() }
        } else {
            sortedNewestFirst
        }
        val toPublish = publishable.take(initialBackfill.limit).sortedBy { it.createdAtSec }
        val toBaseline = publishable.drop(initialBackfill.limit)

        for (post in toBaseline) {
            dao.insertPost(
                FacebookBridgedPostEntity(
                    bridgeId = bridgeId,
                    postFingerprint = post.fingerprint,
                    fbCreatedAt = post.createdAtSec,
                    nostrEventId = "",
                    textPreview = previewOf(post),
                    mediaCount = post.imageUrls.size,
                    syncedAt = now,
                    permalinkUrl = post.permalinkUrl,
                ),
            )
        }

        var publishedCount = 0
        var uploadedImages = 0
        var publishError: String? = null
        var permalinkFetchesRemaining = MAX_PERMALINK_FETCHES_PER_SYNC
        for (post in toPublish) {
            runCatching {
                val (eventId, parentCreatedAt, mediaCount) = paced {
                    publishPostToNostr(
                        bridge = bridge,
                        post = post,
                        signer = signer,
                        relays = relays,
                    )
                }
                var pinnedFp: String? = null
                var pinnedEventId: String? = null
                if (bridge.bridgePinnedComments) {
                    val pinned = resolvePinnedComment(
                        bridge = bridge,
                        post = post,
                        canFetchPermalink = permalinkFetchesRemaining > 0,
                        onPermalinkFetched = { permalinkFetchesRemaining-- },
                    )
                    if (pinned != null) {
                        runCatching {
                            val (replyId, replyMediaCount) = paced {
                                publishPinnedCommentReply(
                                    bridge = bridge,
                                    parentEventId = eventId,
                                    parentCreatedAtSec = parentCreatedAt,
                                    parentPermalinkUrl = post.permalinkUrl,
                                    comment = pinned,
                                    signer = signer,
                                    relays = relays,
                                )
                            }
                            pinnedFp = pinned.fingerprint
                            pinnedEventId = replyId
                            uploadedImages += replyMediaCount
                        }.onFailure { ce ->
                            Timber.w(ce, "fb-bridge: initial pinned comment failed for bridge=%d", bridgeId)
                        }
                    }
                }
                dao.insertPost(
                    FacebookBridgedPostEntity(
                        bridgeId = bridgeId,
                        postFingerprint = post.fingerprint,
                        fbCreatedAt = post.createdAtSec,
                        nostrEventId = eventId,
                        textPreview = previewOf(post),
                        mediaCount = mediaCount,
                        syncedAt = System.currentTimeMillis(),
                        permalinkUrl = post.permalinkUrl,
                        pinnedCommentFingerprint = pinnedFp,
                        pinnedCommentEventId = pinnedEventId,
                    ),
                )
                publishedCount++
                uploadedImages += mediaCount
            }.onFailure { e ->
                Timber.w(e, "fb-bridge: initial backfill post failed for bridge=%d", bridgeId)
                publishError = e.message ?: "initial post publish failed"
            }
        }

        // 7. Schedule AlarmManager wakeup. Adding this bridge re-balances the
        // whole enabled set: every bridge (including the new one) shifts onto its
        // own distinct minute-mark of the hour.
        val scheduled = alarmScheduler.rescheduleAll(dao.getAll())
        val nextSyncAt = scheduled[bridge.id] ?: alarmScheduler.schedule(bridge, enabledBridgeSet())
        val statusSummary = when {
            publishError != null && publishedCount == 0 -> "created · initial post failed"
            publishedCount > 0 -> "created · $publishedCount post${if (publishedCount == 1) "" else "s"} bridged"
            else -> "ready · watching for new posts"
        }

        bridge = bridge.copy(
            nextSyncAt = nextSyncAt,
            syncedPostCount = publishedCount,
            lastStatus = statusSummary,
            lastError = publishError,
        )
        dao.update(bridge)
        Timber.i(
            "fb-bridge: created bridge=%d (%s) pubkey=%s interval=%dm backfill=%d/%d",
            bridge.id,
            bridge.fbName,
            bridge.nostrPubkey.take(10),
            interval,
            publishedCount,
            toPublish.size,
        )
        bridge
    }

    /**
     * Checks one bridge for new Facebook posts, downloads & uploads post images
     * to Blossom, publishes new kind-1 notes to Nostr, and schedules the next
     * wakeup alarm.
     */
    suspend fun syncBridge(
        bridgeId: Long,
        rescheduleAfter: Boolean = true,
    ): BridgeSyncResult = withContext(Dispatchers.IO) {
        val lock = syncLocks.computeIfAbsent(bridgeId) { Mutex() }
        lock.withLock {
            var bridge = dao.getById(bridgeId)
                ?: return@withLock BridgeSyncResult(bridgeId = bridgeId, error = "Bridge no longer exists")

            var updated = bridge
            // A bridge created by an older version can name a platform this build no
            // longer offers. Report it instead of falling back to Facebook, which would
            // quietly scrape a Fediverse URL through the wrong parser.
            if (BridgePlatform.isRetired(bridge.platform)) {
                val message =
                    "The ${BridgePlatform.displayNameForId(bridge.platform)} platform was removed. " +
                        "Delete this bridge and create a new one for a supported platform."
                dao.update(bridge.copy(lastError = message))
                return@withLock BridgeSyncResult(bridgeId = bridgeId, error = message)
            }
            try {
                val platform = BridgePlatform.fromId(bridge.platform)
                val signer = signerFactory.forPubkey(bridge.nostrPubkey)
                    ?: error("Bridge Nostr key missing — recreate the bridge")
                // A bridge created before the "Bridged from <platform> by
                // T-Post" line existed gets its profile re-published first.
                bridge = ensureAttributionCurrent(bridge)
                val account = accountRepository.getAccount(bridge.nostrPubkey)
                val relays = account?.effectiveRelays()?.ifEmpty { Tunables.NEW_INSTALL_RELAYS }
                    ?: Tunables.NEW_INSTALL_RELAYS

                val fetched = fetcher.fetch(
                    platform = platform,
                    canonicalUrl = bridge.fbUrl,
                    enrichProfile = false,
                    includeDesktopForComments = bridge.bridgePinnedComments,
                )
                val effectiveBridge = if (fetched.pageId != null && bridge.fbPageId == null) {
                    bridge.copy(fbPageId = fetched.pageId)
                } else {
                    bridge
                }
                val processed = dao.getProcessedFingerprints(bridge.id).toHashSet()

                val newPosts = fetched.posts
                    .filter { it.hasPublishableContent && it.fingerprint !in processed }
                    .filter { post -> !effectiveBridge.skipVideos || post.videos.isEmpty() }
                    .sortedBy { it.createdAtSec } // oldest first so feed chronology stays natural
                if (effectiveBridge.skipVideos) {
                    val skippedByFlag = fetched.posts.count { post -> post.videos.isNotEmpty() && post.fingerprint !in processed }
                    if (skippedByFlag > 0) {
                        Timber.i("fb-bridge: skipping %d video post(s) for bridge=%d (skipVideos)", skippedByFlag, bridge.id)
                    }
                }

                var publishedCount = 0
                var pinnedCommentsPublished = 0
                var mediaUploaded = 0
                var firstFailure: String? = null
                var permalinkFetchesRemaining = MAX_PERMALINK_FETCHES_PER_SYNC

                for (post in newPosts) {
                    try {
                        val (eventId, parentCreatedAt, mediaCount) = paced {
                            publishPostToNostr(
                                bridge = effectiveBridge,
                                post = post,
                                signer = signer,
                                relays = relays,
                            )
                        }
                        var pinnedFp: String? = null
                        var pinnedEventId: String? = null
                        if (effectiveBridge.bridgePinnedComments) {
                            val pinned = resolvePinnedComment(
                                bridge = effectiveBridge,
                                post = post,
                                canFetchPermalink = permalinkFetchesRemaining > 0,
                                onPermalinkFetched = { permalinkFetchesRemaining-- },
                            )
                            if (pinned != null) {
                                runCatching {
                                    val (replyId, replyMediaCount) = paced {
                                        publishPinnedCommentReply(
                                            bridge = effectiveBridge,
                                            parentEventId = eventId,
                                            parentCreatedAtSec = parentCreatedAt,
                                            parentPermalinkUrl = post.permalinkUrl,
                                            comment = pinned,
                                            signer = signer,
                                            relays = relays,
                                        )
                                    }
                                    pinnedFp = pinned.fingerprint
                                    pinnedEventId = replyId
                                    pinnedCommentsPublished++
                                    mediaUploaded += replyMediaCount
                                }.onFailure { ce ->
                                    Timber.w(ce, "fb-bridge: failed publishing pinned comment for post %s", post.fingerprint)
                                }
                            }
                        }
                        dao.insertPost(
                            FacebookBridgedPostEntity(
                                bridgeId = bridge.id,
                                postFingerprint = post.fingerprint,
                                fbCreatedAt = post.createdAtSec,
                                nostrEventId = eventId,
                                textPreview = previewOf(post),
                                mediaCount = mediaCount,
                                syncedAt = System.currentTimeMillis(),
                                permalinkUrl = post.permalinkUrl,
                                pinnedCommentFingerprint = pinnedFp,
                                pinnedCommentEventId = pinnedEventId,
                            ),
                        )
                        publishedCount++
                        mediaUploaded += mediaCount
                    } catch (e: Exception) {
                        Timber.w(e, "fb-bridge: failed publishing post %s for bridge=%d", post.fingerprint, bridge.id)
                        if (firstFailure == null) firstFailure = e.message ?: "Publish failed"
                    }
                }

                // Also check recently bridged posts for newly pinned author comments
                // (common when a page posts first and drops/pins a link comment minutes later).
                if (effectiveBridge.bridgePinnedComments) {
                    val fetchedByFingerprint = fetched.posts.associateBy { it.fingerprint }
                    val recentNeedingCheck = dao.getRecentPostsWithoutPinnedComment(bridge.id, limit = 5)
                    for (row in recentNeedingCheck) {
                        val freshPost = fetchedByFingerprint[row.postFingerprint]
                        val permalink = freshPost?.permalinkUrl
                            ?.takeIf { FacebookHtmlParser.isPostPermalink(it, effectiveBridge.fbUrl) }
                            ?: row.permalinkUrl?.takeIf { FacebookHtmlParser.isPostPermalink(it, effectiveBridge.fbUrl) }

                        if (permalink != null && row.permalinkUrl != permalink) {
                            dao.updatePostPermalink(row.id, permalink)
                        }

                        val pinned = freshPost?.pinnedComment ?: if (permalink != null && permalinkFetchesRemaining > 0) {
                            permalinkFetchesRemaining--
                            runCatching {
                                fetcher.fetchPinnedCommentForPost(
                                    platform = platform,
                                    permalinkUrl = permalink,
                                    pageId = effectiveBridge.fbPageId,
                                    pageName = effectiveBridge.fbName,
                                    canonicalUrl = effectiveBridge.fbUrl,
                                )
                            }.onFailure { ce ->
                                Timber.w(ce, "fb-bridge: permalink comment check failed for %s", permalink)
                            }.getOrNull()
                        } else {
                            null
                        }

                        if (pinned != null && pinned.fingerprint != row.pinnedCommentFingerprint) {
                            runCatching {
                                val (replyId, replyMediaCount) = paced {
                                    publishPinnedCommentReply(
                                        bridge = effectiveBridge,
                                        parentEventId = row.nostrEventId,
                                        parentCreatedAtSec = row.fbCreatedAt,
                                        parentPermalinkUrl = permalink,
                                        comment = pinned,
                                        signer = signer,
                                        relays = relays,
                                    )
                                }
                                dao.markPinnedCommentBridged(row.id, pinned.fingerprint, replyId)
                                pinnedCommentsPublished++
                                mediaUploaded += replyMediaCount
                            }.onFailure { ce ->
                                Timber.w(ce, "fb-bridge: follow-up pinned comment publish failed for post=%d", row.id)
                            }
                        }
                    }
                }

                val now = System.currentTimeMillis()
                val totalSynced = dao.countPublishedPosts(bridge.id)
                val nextSyncAt = if (rescheduleAfter && bridge.enabled) {
                    alarmScheduler.schedule(bridge, enabledBridgeSet())
                } else {
                    bridge.nextSyncAt
                }

                val statusText = when {
                    publishedCount > 0 && firstFailure == null -> buildString {
                        append("synced $publishedCount new post${if (publishedCount == 1) "" else "s"}")
                        if (pinnedCommentsPublished > 0) {
                            append(" + $pinnedCommentsPublished pinned comment${if (pinnedCommentsPublished == 1) "" else "s"}")
                        }
                        if (mediaUploaded > 0) {
                            append(" ($mediaUploaded media item${if (mediaUploaded == 1) "" else "s"})")
                        }
                    }
                    pinnedCommentsPublished > 0 && firstFailure == null ->
                        "synced $pinnedCommentsPublished pinned comment${if (pinnedCommentsPublished == 1) "" else "s"}"
                    publishedCount > 0 && firstFailure != null ->
                        "synced $publishedCount, some failed"
                    firstFailure != null -> "sync failed"
                    else -> "up to date"
                }

                updated = bridge.copy(
                    fbPageId = fetched.pageId ?: bridge.fbPageId,
                    lastSyncAt = now,
                    nextSyncAt = nextSyncAt,
                    lastStatus = statusText,
                    lastError = firstFailure,
                    syncedPostCount = totalSynced,
                )
                dao.update(updated)

                BridgeSyncResult(
                    bridgeId = bridge.id,
                    postsPublished = publishedCount,
                    pinnedCommentsPublished = pinnedCommentsPublished,
                    mediaUploaded = mediaUploaded,
                    totalFetched = fetched.posts.size,
                    error = firstFailure,
                )
            } catch (e: Exception) {
                Timber.w(e, "fb-bridge: sync failed for bridge=%d", bridgeId)
                val now = System.currentTimeMillis()
                val nextSyncAt = if (rescheduleAfter && bridge.enabled) {
                    alarmScheduler.schedule(bridge, enabledBridgeSet())
                } else {
                    bridge.nextSyncAt
                }
                val errMsg = e.message?.take(160) ?: "Sync failed"
                updated = bridge.copy(
                    lastSyncAt = now,
                    nextSyncAt = nextSyncAt,
                    lastStatus = "sync failed",
                    lastError = errMsg,
                )
                dao.update(updated)
                BridgeSyncResult(bridgeId = bridgeId, error = errMsg)
            }
        }
    }

    private suspend fun enabledBridgeSet() = dao.getAllEnabled().sortedBy { it.id }

    /**
     * Re-fetches the Facebook profile's name, bio, avatar, and banner, uploads
     * fresh images to Blossom, and publishes an updated kind-0 metadata event.
     */
    suspend fun refreshBridgeProfile(bridgeId: Long): FacebookBridgeEntity = withContext(Dispatchers.IO) {
        val bridge = dao.getById(bridgeId) ?: error("Bridge not found")
        val platform = BridgePlatform.fromId(bridge.platform)
        val signer = signerFactory.forPubkey(bridge.nostrPubkey)
            ?: error("Bridge Nostr key missing")
        val account = accountRepository.getAccount(bridge.nostrPubkey)
        val relays = account?.effectiveRelays()?.ifEmpty { Tunables.NEW_INSTALL_RELAYS }
            ?: Tunables.NEW_INSTALL_RELAYS

        val profile = fetcher.fetch(platform = platform, canonicalUrl = bridge.fbUrl, enrichProfile = true)

        val avatarUrl = profile.avatarUrl?.let { url ->
            runCatching {
                uploadRemoteImageToBlossom(
                    imageUrl = url,
                    signer = signer,
                    maxBytes = MediaProcessor.AVATAR_MAX_BYTES,
                    alt = "Profile picture for ${profile.name}",
                    prefix = "fb-avatar",
                ).url
            }.getOrNull()
        } ?: bridge.nostrAvatarUrl

        val bannerUrl = profile.bannerUrl?.let { url ->
            runCatching {
                uploadRemoteImageToBlossom(
                    imageUrl = url,
                    signer = signer,
                    maxBytes = MediaProcessor.AVATAR_MAX_BYTES,
                    alt = "Profile banner for ${profile.name}",
                    prefix = "fb-banner",
                ).url
            }.getOrNull()
        } ?: bridge.nostrBannerUrl

        val report = publishProfileMetadata(
            signer = signer,
            platformId = bridge.platform,
            name = profile.name,
            sourceBio = profile.bio,
            pictureUrl = avatarUrl,
            bannerUrl = bannerUrl,
            // Harbor canonical URLs carry "|identity" — the kind-0 website must stay a plain URL.
            website = profile.canonicalUrl.substringBefore('|'),
            relays = relays,
        )

        accountRepository.updateAccount(bridge.nostrPubkey) { acc ->
            acc.copy(displayName = profile.name, pictureUrl = avatarUrl)
        }

        val updated = bridge.copy(
            fbPageId = profile.pageId ?: bridge.fbPageId,
            fbName = profile.name,
            fbBio = profile.bio,
            fbAvatarUrl = profile.avatarUrl ?: bridge.fbAvatarUrl,
            nostrAvatarUrl = avatarUrl,
            nostrBannerUrl = bannerUrl,
            lastStatus = if (report.succeeded) "profile refreshed" else "profile updated locally",
            lastError = if (report.succeeded) null else "No relay accepted profile update",
            attributionVersion = if (report.succeeded) BridgeAttribution.CURRENT_VERSION else bridge.attributionVersion,
        )
        dao.update(updated)
        updated
    }

    /**
     * Re-publishes the mirrored profile of every bridge whose published
     * metadata predates the "Bridged from &lt;platform&gt; by T-Post" line.
     *
     * Bridges created by older versions already exist on Nostr with the bare
     * source bio. Kind 0 is replaceable, so re-signing it with the attribution
     * line updates those accounts in place — no new account, no reposting. The
     * stored `attributionVersion` records the success; a bridge whose relays
     * are unreachable is simply retried on the next start or sync.
     *
     * @return how many bridge profiles were brought up to date.
     */
    suspend fun upgradeAttributionForAllBridges(): Int = withContext(Dispatchers.IO) {
        if (!appSettings.initialized.value) return@withContext 0
        var upgraded = 0
        for (bridge in dao.getAll()) {
            if (BridgePlatform.isRetired(bridge.platform)) continue
            val result = runCatching { ensureAttributionCurrent(bridge) }
                .onFailure { Timber.w(it, "fb-bridge: attribution upgrade failed for bridge=%d", bridge.id) }
            if (result.getOrNull()?.attributionVersion == BridgeAttribution.CURRENT_VERSION) upgraded++
        }
        if (upgraded > 0) {
            Timber.i("fb-bridge: updated %d bridge profile(s) with the Bridged-from attribution", upgraded)
        }
        upgraded
    }

    /** Publishes the current attribution for [bridge] if its profile is behind; returns the stored row. */
    private suspend fun ensureAttributionCurrent(bridge: FacebookBridgeEntity): FacebookBridgeEntity {
        if (bridge.attributionVersion >= BridgeAttribution.CURRENT_VERSION) return bridge
        val signer = signerFactory.forPubkey(bridge.nostrPubkey) ?: return bridge
        val relays = accountRepository.getAccount(bridge.nostrPubkey)?.effectiveRelays().orEmpty()
            .ifEmpty { Tunables.NEW_INSTALL_RELAYS }
        val report = runCatching {
            publishProfileMetadata(
                signer = signer,
                platformId = bridge.platform,
                name = bridge.fbName,
                sourceBio = bridge.fbBio,
                pictureUrl = bridge.nostrAvatarUrl,
                bannerUrl = bridge.nostrBannerUrl,
                // Harbor canonical URLs carry "|identity" — the kind-0 website must stay a plain URL.
                website = bridge.fbUrl.substringBefore('|'),
                relays = relays,
            )
        }.onFailure { Timber.w(it, "fb-bridge: could not re-publish profile for bridge=%d", bridge.id) }
            .getOrNull() ?: return bridge
        if (!report.succeeded) return bridge
        val updated = bridge.copy(attributionVersion = BridgeAttribution.CURRENT_VERSION)
        dao.update(updated)
        return updated
    }

    /** Updates the sync interval and immediately re-schedules the wakeup alarm. */
    suspend fun updateSyncInterval(bridgeId: Long, intervalMinutes: Int) = withContext(Dispatchers.IO) {
        val bridge = dao.getById(bridgeId) ?: return@withContext
        val clamped = intervalMinutes.coerceAtLeast(FacebookBridgeAlarmScheduler.MIN_INTERVAL_MINUTES)
        val updated = bridge.copy(syncIntervalMinutes = clamped)
        val scheduled = alarmScheduler.rescheduleAll(dao.getAll())
        val nextSyncAt = scheduled[updated.id]
        dao.update(updated.copy(nextSyncAt = nextSyncAt))
    }

    /** Enables or pauses automatic alarm wakeups for a bridge. */
    suspend fun setBridgeEnabled(bridgeId: Long, enabled: Boolean) = withContext(Dispatchers.IO) {
        val bridge = dao.getById(bridgeId) ?: return@withContext
        val nextSyncAt = if (enabled) {
            // Persist first so the whole-set reschedule sees the new membership.
            dao.update(bridge.copy(enabled = true))
            alarmScheduler.rescheduleAll(dao.getAll())[bridge.id]
        } else {
            alarmScheduler.cancel(bridge.id)
            null
        }
        dao.update(
            bridge.copy(
                enabled = enabled,
                nextSyncAt = nextSyncAt,
                lastStatus = if (enabled) "auto-sync enabled" else "paused",
            ),
        )
    }

    /** Toggles whether bridged notes append the original Facebook link. */
    suspend fun setIncludeSourceLink(bridgeId: Long, include: Boolean) = withContext(Dispatchers.IO) {
        val bridge = dao.getById(bridgeId) ?: return@withContext
        dao.update(bridge.copy(includeSourceLink = include))
    }

    /**
     * Switches how this bridge timestamps bridged notes: "bridged" stamps the
     * bridge time (default), "matched" stamps the original post time reported
     * by the source platform.
     */
    suspend fun setTimestampMode(bridgeId: Long, mode: BridgeTimestampMode) = withContext(Dispatchers.IO) {
        val bridge = dao.getById(bridgeId) ?: return@withContext
        dao.update(bridge.copy(timestampMode = mode.id))
    }

    /** Toggles whether pinned comments by the same Facebook account are bridged as NIP-10 replies. */
    suspend fun setBridgePinnedComments(bridgeId: Long, enabled: Boolean) = withContext(Dispatchers.IO) {
        val bridge = dao.getById(bridgeId) ?: return@withContext
        dao.update(bridge.copy(bridgePinnedComments = enabled))
    }

    /** Toggles whether posts that carry a video are skipped instead of bridged. */
    suspend fun setBridgeSkipVideos(bridgeId: Long, skip: Boolean) = withContext(Dispatchers.IO) {
        val bridge = dao.getById(bridgeId) ?: return@withContext
        dao.update(bridge.copy(skipVideos = skip))
    }

    /**
     * Exports a complete bridge — its Nostr account private key, relay list,
     * bridge configuration, and full deduplication history — as a passphrase-
     * encrypted `.tpost-bridge` byte array ready to save and move to another phone.
     *
     * Returns `(suggestedFileName, encryptedBytes)`.
     */
    suspend fun exportBridge(
        bridgeId: Long,
        passphrase: String,
    ): Pair<String, ByteArray> = withContext(Dispatchers.IO) {
        val bridge = dao.getById(bridgeId)
            ?: throw IllegalStateException("Bridge not found.")
        val account = accountRepository.getAccount(bridge.nostrPubkey)
            ?: throw IllegalStateException("Bridge Nostr account not found.")
        val encryptedPrivkey = accountRepository.getEncryptedPrivkey(bridge.nostrPubkey).first()
            ?: throw IllegalStateException("Bridge local private key is not available on this device.")

        val rawPrivkey = LocalKeySigner(bridge.nostrPubkey, encryptedPrivkey).exportRawPrivkey()
        val payload = try {
            val posts = dao.getAllPostsForBridge(bridge.id)
            FacebookBridgeBackupPayload(
                formatVersion = FacebookBridgeBackupPayload.CURRENT_FORMAT_VERSION,
                exportedAt = System.currentTimeMillis(),
                account = ExportedBridgeAccount(
                    pubkey = account.pubkey,
                    privkeyHex = rawPrivkey.toHex(),
                    displayName = account.displayName,
                    pictureUrl = account.pictureUrl,
                    relays = account.relays,
                    relayListConfigured = account.relayListConfigured,
                ),
                bridge = ExportedBridgeConfig(
                    platform = bridge.platform,
                    fbUrl = bridge.fbUrl,
                    fbPageId = bridge.fbPageId,
                    fbName = bridge.fbName,
                    fbBio = bridge.fbBio,
                    fbAvatarUrl = bridge.fbAvatarUrl,
                    nostrPubkey = bridge.nostrPubkey,
                    nostrAvatarUrl = bridge.nostrAvatarUrl,
                    nostrBannerUrl = bridge.nostrBannerUrl,
                    syncIntervalMinutes = bridge.syncIntervalMinutes,
                    enabled = bridge.enabled,
                    includeSourceLink = bridge.includeSourceLink,
                    bridgePinnedComments = bridge.bridgePinnedComments,
                    skipVideos = bridge.skipVideos,
                    timestampMode = bridge.timestampMode,
                    createdAt = bridge.createdAt,
                    lastSyncAt = bridge.lastSyncAt,
                    lastStatus = bridge.lastStatus,
                    syncedPostCount = bridge.syncedPostCount,
                ),
                bridgedPosts = posts.map { row ->
                    ExportedBridgedPost(
                        postFingerprint = row.postFingerprint,
                        fbCreatedAt = row.fbCreatedAt,
                        nostrEventId = row.nostrEventId,
                        textPreview = row.textPreview,
                        mediaCount = row.mediaCount,
                        syncedAt = row.syncedAt,
                        permalinkUrl = row.permalinkUrl,
                        pinnedCommentFingerprint = row.pinnedCommentFingerprint,
                        pinnedCommentEventId = row.pinnedCommentEventId,
                    )
                },
            )
        } finally {
            rawPrivkey.fill(0)
        }

        val encryptedBytes = FacebookBridgeBackupCrypto.encrypt(payload, passphrase)
        val fileName = FacebookBridgeBackupCrypto.suggestedFileName(
            name = bridge.fbName,
            platform = BridgePlatform.fromId(bridge.platform),
        )
        Timber.i(
            "fb-bridge: exported bridge=%d (%s) with %d post records",
            bridge.id,
            bridge.fbName,
            payload.bridgedPosts.size,
        )
        fileName to encryptedBytes
    }

    /**
     * Decrypts a `.tpost-bridge` backup file, imports its Nostr private key into
     * this phone's Android Keystore, restores the bridge account, configuration,
     * and bridged-post deduplication log, and schedules its wakeup alarm if enabled.
     */
    suspend fun importBridge(
        encryptedBytes: ByteArray,
        passphrase: String,
    ): FacebookBridgeEntity = withContext(Dispatchers.IO) {
        val payload = FacebookBridgeBackupCrypto.decrypt(encryptedBytes, passphrase)

        val rawPrivkey = payload.account.privkeyHex.hexToBytes()
        val (localSigner, reEncryptedPrivkey) = try {
            LocalKeySigner.fromRawPrivkey(rawPrivkey)
        } finally {
            rawPrivkey.fill(0)
        }

        if (!localSigner.pubkey.equals(payload.account.pubkey, ignoreCase = true)) {
            throw IllegalArgumentException("Backup private key does not match its public key.")
        }

        val platform = BridgePlatform.fromId(payload.bridge.platform)
        val normalizedFbUrl = SocialBridgeUrlNormalizer.normalize(platform, payload.bridge.fbUrl)
            ?: payload.bridge.fbUrl

        val existingByUrl = dao.getByFbUrl(normalizedFbUrl)
        val existingByKey = dao.getByNostrPubkey(localSigner.pubkey)

        if (existingByUrl != null && existingByUrl.nostrPubkey != localSigner.pubkey) {
            throw IllegalStateException(
                "A bridge for ${existingByUrl.fbName} already exists with a different Nostr account. Delete it first to import this backup.",
            )
        }
        if (existingByKey != null && existingByKey.fbUrl != normalizedFbUrl) {
            throw IllegalStateException(
                "This bridge's Nostr key is already assigned to ${existingByKey.fbName}.",
            )
        }

        // Restore or update the dedicated local Nostr account without changing the active account.
        val restoredRelays = payload.account.relays.filter { it.startsWith("wss://") }
            .ifEmpty { resolveRelaysForNewBridge() }
        val restoredAccount = Account(
            pubkey = localSigner.pubkey,
            displayName = payload.account.displayName ?: payload.bridge.fbName,
            pictureUrl = payload.account.pictureUrl ?: payload.bridge.nostrAvatarUrl,
            signerType = SignerType.LOCAL_KEY,
            relays = restoredRelays,
            relayListConfigured = payload.account.relayListConfigured,
        )
        val existingAccount = accountRepository.getAccount(localSigner.pubkey)
        accountRepository.addAccount(
            account = restoredAccount,
            encryptedPrivkey = reEncryptedPrivkey,
            makeActive = false,
        )
        if (existingAccount != null) {
            accountRepository.updateAccount(restoredAccount)
        }

        val interval = payload.bridge.syncIntervalMinutes
            .coerceAtLeast(FacebookBridgeAlarmScheduler.MIN_INTERVAL_MINUTES)
        val now = System.currentTimeMillis()

        val bridgeId: Long
        var savedBridge: FacebookBridgeEntity
        val existing = existingByKey ?: existingByUrl
        if (existing != null) {
            bridgeId = existing.id
            savedBridge = existing.copy(
                platform = platform.id,
                fbUrl = normalizedFbUrl,
                fbPageId = payload.bridge.fbPageId ?: existing.fbPageId,
                fbName = payload.bridge.fbName,
                fbBio = payload.bridge.fbBio,
                fbAvatarUrl = payload.bridge.fbAvatarUrl ?: existing.fbAvatarUrl,
                nostrAvatarUrl = payload.bridge.nostrAvatarUrl ?: existing.nostrAvatarUrl,
                nostrBannerUrl = payload.bridge.nostrBannerUrl ?: existing.nostrBannerUrl,
                syncIntervalMinutes = interval,
                enabled = payload.bridge.enabled,
                includeSourceLink = payload.bridge.includeSourceLink,
                bridgePinnedComments = payload.bridge.bridgePinnedComments,
                skipVideos = payload.bridge.skipVideos,
                timestampMode = BridgeTimestampMode.fromId(payload.bridge.timestampMode).id,
                lastStatus = "imported backup",
                lastError = null,
            )
            dao.update(savedBridge)
        } else {
            val newEntity = FacebookBridgeEntity(
                platform = platform.id,
                fbUrl = normalizedFbUrl,
                fbPageId = payload.bridge.fbPageId,
                fbName = payload.bridge.fbName,
                fbBio = payload.bridge.fbBio,
                fbAvatarUrl = payload.bridge.fbAvatarUrl,
                nostrPubkey = localSigner.pubkey,
                nostrAvatarUrl = payload.bridge.nostrAvatarUrl,
                nostrBannerUrl = payload.bridge.nostrBannerUrl,
                syncIntervalMinutes = interval,
                enabled = payload.bridge.enabled,
                includeSourceLink = payload.bridge.includeSourceLink,
                bridgePinnedComments = payload.bridge.bridgePinnedComments,
                skipVideos = payload.bridge.skipVideos,
                timestampMode = BridgeTimestampMode.fromId(payload.bridge.timestampMode).id,
                createdAt = payload.bridge.createdAt.takeIf { it > 0L } ?: now,
                lastSyncAt = payload.bridge.lastSyncAt,
                lastStatus = "imported backup",
                lastError = null,
                syncedPostCount = payload.bridge.syncedPostCount,
            )
            bridgeId = dao.insert(newEntity)
            savedBridge = newEntity.copy(id = bridgeId)
        }

        // Restore full bridged-post deduplication log so old posts are never re-published.
        for (post in payload.bridgedPosts) {
            dao.insertPost(
                FacebookBridgedPostEntity(
                    bridgeId = bridgeId,
                    postFingerprint = post.postFingerprint,
                    fbCreatedAt = post.fbCreatedAt,
                    nostrEventId = post.nostrEventId,
                    textPreview = post.textPreview,
                    mediaCount = post.mediaCount,
                    syncedAt = post.syncedAt,
                    permalinkUrl = post.permalinkUrl,
                    pinnedCommentFingerprint = post.pinnedCommentFingerprint,
                    pinnedCommentEventId = post.pinnedCommentEventId,
                ),
            )
        }

        val totalSynced = dao.countPublishedPosts(bridgeId).coerceAtLeast(payload.bridge.syncedPostCount)
        val nextSyncAt = if (savedBridge.enabled) {
            val scheduled = alarmScheduler.rescheduleAll(dao.getAll())
            scheduled[savedBridge.id]
        } else {
            alarmScheduler.cancel(bridgeId)
            null
        }
        savedBridge = savedBridge.copy(
            nextSyncAt = nextSyncAt,
            syncedPostCount = totalSynced,
            lastStatus = "imported · ${payload.bridgedPosts.size} posts preserved",
        )
        dao.update(savedBridge)
        Timber.i(
            "fb-bridge: imported bridge=%d (%s) pubkey=%s posts=%d",
            savedBridge.id,
            savedBridge.fbName,
            savedBridge.nostrPubkey.take(10),
            payload.bridgedPosts.size,
        )
        savedBridge
    }

    /**
     * Removes a bridge, cancels its alarm, and optionally deletes the generated
     * Nostr account from [AccountRepository].
     */
    suspend fun deleteBridge(bridgeId: Long, deleteNostrAccount: Boolean) = withContext(Dispatchers.IO) {
        val bridge = dao.getById(bridgeId) ?: return@withContext
        alarmScheduler.cancel(bridge.id)
        dao.deleteById(bridge.id)
        if (deleteNostrAccount) {
            runCatching { accountRepository.removeAccount(bridge.nostrPubkey) }
                .onFailure { Timber.w(it, "fb-bridge: failed removing bridge account %s", bridge.nostrPubkey) }
        }
        syncLocks.remove(bridgeId)
    }

    /**
     * Re-schedules all enabled bridges (called on boot, update, permission change,
     * cold start). Bridges on a retired platform are skipped — re-arming their alarm
     * would only produce a sync error on every wakeup.
     */
    suspend fun rescheduleAllEnabledBridges() = withContext(Dispatchers.IO) {
        val bridges = dao.getAll().filterNot { BridgePlatform.isRetired(it.platform) }
        val scheduled = alarmScheduler.rescheduleAll(bridges)
        for (bridge in bridges) {
            val newNext = scheduled[bridge.id]
            if (newNext != null && newNext != bridge.nextSyncAt) {
                dao.update(bridge.copy(nextSyncAt = newNext))
            }
        }
    }

    /** Cancels all pending bridge alarms (called before duress data wipe). */
    suspend fun cancelAllAlarms() = withContext(Dispatchers.IO) {
        val bridges = runCatching { dao.getAll() }.getOrDefault(emptyList())
        alarmScheduler.cancelAll(bridges)
    }

    /** Syncs every currently enabled bridge sequentially. */
    suspend fun syncAllEnabledBridges(): List<BridgeSyncResult> = withContext(Dispatchers.IO) {
        dao.getAllEnabled().map { bridge -> syncBridge(bridge.id, rescheduleAfter = true) }
    }

    // ── Internals ────────────────────────────────────────────────────────────

    private suspend fun publishPostToNostr(
        bridge: FacebookBridgeEntity,
        post: FacebookPostData,
        signer: NostrSigner,
        relays: List<String>,
    ): Triple<String, Long, Int> {
        val uploadedMedia = mutableListOf<UploadedBridgeMedia>()
        val compress = appSettings.blossomCompress.value

        // Videos are downloaded and re-hosted as real `video/mp4` files. Before
        // this, only the poster frame was uploaded, so every bridged clip showed
        // up on Nostr as a still picture.
        for ((idx, video) in post.videos.withIndex()) {
            runCatching {
                uploadBridgeVideoToBlossom(
                    video = video,
                    signer = signer,
                    alt = "Video ${idx + 1} from ${bridge.fbName}",
                    prefix = "bridge-video",
                )
            }.onSuccess { uploaded -> uploadedMedia += uploaded }
                .onFailure { e ->
                    Timber.w(e, "fb-bridge: video upload failed for post %s", post.fingerprint)
                }
        }

        for ((idx, imageUrl) in post.imageUrls.withIndex()) {
            try {
                val uploaded = uploadRemoteImageToBlossom(
                    imageUrl = imageUrl,
                    signer = signer,
                    maxBytes = null,
                    compress = compress,
                    alt = "Photo ${idx + 1} from ${bridge.fbName}",
                    prefix = "fb-post",
                )
                uploadedMedia += uploaded
            } catch (e: Exception) {
                Timber.w(e, "fb-bridge: failed Blossom upload for image %d of post %s", idx, post.fingerprint)
                // If this was a photo-only post and every image failed, abort so we retry later.
                if (post.text.isBlank() && post.sharedText.isNullOrBlank() &&
                    post.videos.isEmpty() && idx == post.imageUrls.lastIndex && uploadedMedia.isEmpty()
                ) {
                    throw e
                }
            }
        }

        // Long-form sources (Substack) publish NIP-23 `kind 30023` articles; every
        // other platform keeps publishing `kind 1` notes. The decision is made from
        // the *payload* as well as the platform, so an imported backup or a future
        // long-form source routes correctly without another branch here.
        val timestampMode = BridgeTimestampMode.fromId(bridge.timestampMode)
        val unsigned = if (post.isLongForm || BridgePlatform.fromId(bridge.platform).isLongForm) {
            FacebookBridgeNoteBuilder.buildLongFormNote(
                pubkey = signer.pubkey,
                post = post,
                uploadedMedia = uploadedMedia,
                includeSourceLink = bridge.includeSourceLink,
                timestampMode = timestampMode,
                platformId = bridge.platform,
            )
        } else {
            FacebookBridgeNoteBuilder.buildNote(
                pubkey = signer.pubkey,
                post = post,
                uploadedMedia = uploadedMedia,
                includeSourceLink = bridge.includeSourceLink,
                timestampMode = timestampMode,
                platformId = bridge.platform,
            )
        }
        if (unsigned.content.isBlank()) {
            error("Post had no publishable content after media upload")
        }

        val signed = signer.signEvent(unsigned).getOrThrow()
        val report = relayPublisher.publish(signed, relays)
        if (!report.succeeded) {
            error("No Nostr relay accepted the note (tried ${relays.size} relays)")
        }
        return Triple(signed.id, signed.createdAt, uploadedMedia.size)
    }

    private suspend fun resolvePinnedComment(
        bridge: FacebookBridgeEntity,
        post: FacebookPostData,
        canFetchPermalink: Boolean,
        onPermalinkFetched: () -> Unit,
    ): FacebookPinnedCommentData? {
        post.pinnedComment?.takeIf { it.hasPublishableContent }?.let { return it }
        if (!canFetchPermalink) return null
        val permalink = post.permalinkUrl
            ?.takeIf { FacebookHtmlParser.isPostPermalink(it, bridge.fbUrl) }
            ?: return null
        onPermalinkFetched()
        val platform = BridgePlatform.fromId(bridge.platform)
        return runCatching {
            fetcher.fetchPinnedCommentForPost(
                platform = platform,
                permalinkUrl = permalink,
                pageId = bridge.fbPageId,
                pageName = bridge.fbName,
                canonicalUrl = bridge.fbUrl,
            )
        }.onFailure { e ->
            Timber.w(e, "fb-bridge: permalink comment fetch failed for %s", permalink)
        }.getOrNull()
    }

    private suspend fun publishPinnedCommentReply(
        bridge: FacebookBridgeEntity,
        parentEventId: String,
        parentCreatedAtSec: Long,
        parentPermalinkUrl: String?,
        comment: FacebookPinnedCommentData,
        signer: NostrSigner,
        relays: List<String>,
    ): Pair<String, Int> {
        val uploadedMedia = mutableListOf<UploadedBridgeMedia>()
        val compress = appSettings.blossomCompress.value

        for ((idx, video) in comment.videos.withIndex()) {
            runCatching {
                uploadBridgeVideoToBlossom(
                    video = video,
                    signer = signer,
                    alt = "Video ${idx + 1} in a comment from ${bridge.fbName}",
                    prefix = "bridge-comment-video",
                )
            }.onSuccess { uploaded -> uploadedMedia += uploaded }
                .onFailure { e ->
                    Timber.w(e, "fb-bridge: comment video upload failed")
                }
        }

        for ((idx, imageUrl) in comment.imageUrls.withIndex()) {
            runCatching {
                uploadRemoteImageToBlossom(
                    imageUrl = imageUrl,
                    signer = signer,
                    maxBytes = null,
                    compress = compress,
                    alt = "Comment photo ${idx + 1} from ${bridge.fbName}",
                    prefix = "fb-comment",
                )
            }.onSuccess { uploadedMedia += it }
                .onFailure { e ->
                    Timber.w(e, "fb-bridge: comment image Blossom upload failed for %s", comment.fingerprint)
                }
        }

        val relayHint = relays.firstOrNull().orEmpty()
        val unsigned = FacebookBridgeNoteBuilder.buildPinnedCommentReply(
            pubkey = signer.pubkey,
            parentEventId = parentEventId,
            parentCreatedAtSec = parentCreatedAtSec,
            comment = comment,
            uploadedMedia = uploadedMedia,
            relayHint = relayHint,
            timestampMode = BridgeTimestampMode.fromId(bridge.timestampMode),
            platformId = bridge.platform,
            parentPermalinkUrl = parentPermalinkUrl,
        )
        if (unsigned.content.isBlank()) {
            error("Pinned comment had no publishable content")
        }

        val signed = signer.signEvent(unsigned).getOrThrow()
        val report = relayPublisher.publish(signed, relays)
        if (!report.succeeded) {
            error("No Nostr relay accepted the pinned comment reply")
        }
        return signed.id to uploadedMedia.size
    }

    private suspend fun publishProfileMetadata(
        signer: NostrSigner,
        platformId: String,
        name: String,
        sourceBio: String,
        pictureUrl: String?,
        bannerUrl: String?,
        website: String,
        relays: List<String>,
    ): BridgePublishReport {
        val profileContent = ProfileContent(
            name = name,
            displayName = name,
            // "Bridged from <platform> by T-Post", then the source account's own bio.
            about = BridgeAttribution.profileAbout(platformId, sourceBio),
            picture = pictureUrl,
            banner = bannerUrl,
            website = website,
        )
        val json = NostrJson.encodeToString(ProfileContent.serializer(), profileContent)
        val unsigned = UnsignedEvent(
            pubkey = signer.pubkey,
            kind = EventKind.METADATA,
            content = json,
        )
        val signed = signer.signEvent(unsigned).getOrThrow()
        profileRepository.processEvent(signed)
        return relayPublisher.publish(signed, relays)
    }

    /**
     * Downloads a bridged video at 360p, compresses it to the 50 MB bridge
     * budget and uploads it to Blossom as a real `video/mp4`.
     *
     * The poster frame, when the source exposes one, is uploaded separately and
     * referenced from the video's `imeta` tag as `image` — never as a second
     * attachment, which is what used to make a clip look like a photo.
     */
    private suspend fun uploadBridgeVideoToBlossom(
        video: BridgeVideoAttachment,
        signer: NostrSigner,
        alt: String,
        prefix: String,
    ): UploadedBridgeMedia {
        val sourceUrl = video.downloadUrl
            ?: throw IllegalArgumentException("bridge video has no playable URL")

        // 360p from the source: small before compression even starts.
        val request = LinkedMediaDownloadRequest.forBridge(sourceUrl)
        val downloaded = linkedMediaDownloader.download(
            request = request,
            knownTitle = null,
            onProgress = { percent, _, detail ->
                Timber.v("fb-bridge: video %s %s (%.0f%%)", prefix, detail, percent)
            },
        )

        var staged: File? = null
        try {
            val prepared = MediaProcessor.prepareBridgedVideo(
                context = context,
                uri = Uri.fromFile(downloaded.file),
                durationSeconds = video.durationSeconds ?: 0L,
            )
            val fileToUpload = prepared?.file ?: downloaded.file
            staged = prepared?.file
            val mime = prepared?.mime ?: downloaded.mime.ifBlank { "video/mp4" }
            val ext = prepared?.extension ?: downloaded.extension.ifBlank { "mp4" }

            val sizeBytes = fileToUpload.length()
            if (sizeBytes > VideoUploadPolicy.BRIDGE_MAX_BYTES) {
                throw IllegalStateException(
                    "video is ${sizeBytes / (1024 * 1024)} MB, over the " +
                        "${VideoUploadPolicy.BRIDGE_MAX_BYTES / (1024 * 1024)} MB bridge limit",
                )
            }

            val sha256 = BlossomClient.sha256Hex(fileToUpload)
            val (width, height) = readVideoDimensions(fileToUpload)
            val durationSec = video.durationSeconds?.toDouble()
                ?: readVideoDurationSeconds(fileToUpload)

            val blossomUrl = blossomUploader.upload(
                file = fileToUpload,
                mime = mime,
                preferredServer = null,
                signer = signer,
                alt = alt,
                extension = ext,
            )

            runCatching {
                blossomBlobDao.insert(
                    BlossomBlobEntity(
                        accountPubkey = signer.pubkey,
                        url = blossomUrl,
                        server = serverOf(blossomUrl),
                        sha256 = sha256,
                        name = "${prefix}-${System.currentTimeMillis()}.$ext",
                        mime = mime,
                        size = sizeBytes,
                        extension = ext,
                        createdAt = System.currentTimeMillis(),
                    ),
                )
            }

            // Poster frame is best-effort: a missing thumbnail must not lose the video.
            val posterUrl = video.thumbnailUrl
                ?.takeIf { it.startsWith("http") }
                ?.let { poster ->
                    runCatching {
                        uploadRemoteImageToBlossom(
                            imageUrl = poster,
                            signer = signer,
                            maxBytes = null,
                            compress = true,
                            alt = "$alt (poster)",
                            prefix = "$prefix-poster",
                        )
                    }.onFailure { e ->
                        Timber.w(e, "fb-bridge: video poster upload failed")
                    }.getOrNull()
                }
                ?.url

            return UploadedBridgeMedia(
                url = blossomUrl,
                mime = mime,
                sha256 = sha256,
                sizeBytes = sizeBytes,
                width = width,
                height = height,
                kind = BridgeMediaKind.VIDEO,
                durationSeconds = durationSec?.takeIf { it > 0.0 },
                thumbnailUrl = posterUrl,
            )
        } finally {
            runCatching { staged?.delete() }
            runCatching { downloaded.file.delete() }
            runCatching { downloaded.workDir.deleteRecursively() }
        }
    }

    /** Displayed (rotation-corrected) dimensions of a local video file. */
    private fun readVideoDimensions(file: File): Pair<Int?, Int?> = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull()
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull()
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
            if (rotation == 90 || rotation == 270) height to width else width to height
        } finally {
            runCatching { retriever.release() }
        }
    }.getOrDefault(null to null)

    private fun readVideoDurationSeconds(file: File): Double? = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L).let { if (it > 0L) it / 1000.0 else null }
        } finally {
            runCatching { retriever.release() }
        }
    }.getOrNull()

    private suspend fun uploadRemoteImageToBlossom(
        imageUrl: String,
        signer: NostrSigner,
        maxBytes: Long?,
        compress: Boolean = true,
        alt: String,
        prefix: String,
    ): UploadedBridgeMedia {
        val stagingDir = File(context.cacheDir, "fb-bridge-staging")
        val downloaded = fetcher.downloadImageToFile(imageUrl, stagingDir, prefix)
        var preparedFile: File? = null
        try {
            val prepared = MediaProcessor.prepareImageMedia(
                context = context,
                uri = Uri.fromFile(downloaded),
                maxBytes = maxBytes,
                compress = compress,
            )
            val fileToUpload = prepared?.file?.also { preparedFile = it } ?: downloaded
            val mime = prepared?.mime ?: "image/jpeg"
            val ext = prepared?.extension ?: downloaded.extension.ifBlank { "jpg" }

            val dims = readImageDimensions(fileToUpload)
            val sha256 = BlossomClient.sha256Hex(fileToUpload)
            val sizeBytes = fileToUpload.length()

            val blossomUrl = blossomUploader.upload(
                file = fileToUpload,
                mime = mime,
                preferredServer = null,
                signer = signer,
                alt = alt,
                extension = ext,
            )

            // Record the uploaded media in T-Post's Blossom gallery index under the bridge account.
            val blob = BlossomBlobEntity(
                accountPubkey = signer.pubkey,
                url = blossomUrl,
                server = serverOf(blossomUrl),
                sha256 = sha256,
                name = "${prefix}-${System.currentTimeMillis()}.$ext",
                mime = mime,
                size = sizeBytes,
                extension = ext,
                createdAt = System.currentTimeMillis(),
            )
            runCatching { blossomBlobDao.insert(blob) }

            return UploadedBridgeMedia(
                url = blossomUrl,
                mime = mime,
                sha256 = sha256,
                sizeBytes = sizeBytes,
                width = dims?.first,
                height = dims?.second,
            )
        } finally {
            runCatching { downloaded.delete() }
            runCatching { preparedFile?.delete() }
        }
    }

    private suspend fun resolveRelaysForNewBridge(): List<String> {
        val activeRelays = accountRepository.activeAccount.first()
            ?.effectiveRelays()
            ?.filter { it.startsWith("wss://") }
            .orEmpty()
        return if (activeRelays.isNotEmpty()) activeRelays else Tunables.NEW_INSTALL_RELAYS
    }

    /**
     * Runs one bridged post through the device-wide [publishGate]: waits until
     * the previous bridged post is [MIN_BRIDGE_PUBLISH_GAP_MS] old, then runs
     * [block] on its own. Cancellation propagates normally.
     */
    private suspend fun <T> paced(block: suspend () -> T): T = publishGate.withLock {
        val waitMs = lastBridgePublishAtMs + MIN_BRIDGE_PUBLISH_GAP_MS - System.currentTimeMillis()
        if (waitMs > 0L) delay(waitMs)
        try {
            block()
        } finally {
            lastBridgePublishAtMs = System.currentTimeMillis()
        }
    }

    private fun readImageDimensions(file: File): Pair<Int, Int>? = runCatching {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        if (opts.outWidth > 0 && opts.outHeight > 0) opts.outWidth to opts.outHeight else null
    }.getOrNull()

    private fun serverOf(url: String): String {
        val schemeEnd = url.indexOf("://")
        if (schemeEnd <= 0) return ""
        val authority = url.substring(schemeEnd + 3).substringBefore('/')
        return BlossomServerUrl.normalize(authority) ?: "https://$authority"
    }

    private fun previewOf(post: FacebookPostData): String {
        val text = post.text.ifBlank { post.sharedText.orEmpty() }.ifBlank { post.linkTitle.orEmpty() }
        return if (text.isNotBlank()) {
            text.replace(Regex("""\s+"""), " ").trim().take(140)
        } else if (post.imageUrls.isNotEmpty() || post.videos.isNotEmpty()) {
            val photos = post.imageUrls.size
            val vids = post.videos.size
            buildList {
                if (vids > 0) add("$vids video${if (vids == 1) "" else "s"}")
                if (photos > 0) add("$photos photo${if (photos == 1) "" else "s"}")
            }.joinToString(" + ", prefix = "[", postfix = "]")
        } else {
            "[post]"
        }
    }

    companion object {
        private const val MAX_PERMALINK_FETCHES_PER_SYNC = 6

        /**
         * Minimum time between two bridged posts from this device, whatever
         * bridge they belong to.
         */
        const val MIN_BRIDGE_PUBLISH_GAP_MS = 3_000L
    }
}
