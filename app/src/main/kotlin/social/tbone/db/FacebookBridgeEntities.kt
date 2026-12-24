package social.tbone.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/**
 * A configured Facebook-to-Nostr bridge.
 *
 * Each bridge owns a dedicated local-key Nostr account (stored in
 * [social.tbone.account.AccountRepository]) whose profile metadata mirrors the
 * source Facebook profile's name, bio, avatar, and banner. An [android.app.AlarmManager]
 * wakeup fires every [syncIntervalMinutes] to check for new posts and publish
 * them to Nostr with images re-hosted on Blossom.
 */
@Entity(
    tableName = "fb_bridges",
    indices = [
        Index(value = ["fbUrl"], unique = true),
        Index(value = ["nostrPubkey"], unique = true),
    ],
)
data class FacebookBridgeEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** Platform identifier matching [social.tbone.bridge.BridgePlatform.id]. */
    val platform: String = "FACEBOOK",
    /** Normalized canonical source profile/channel URL. */
    val fbUrl: String,
    /** Numeric Facebook page/profile ID when discovered. */
    val fbPageId: String? = null,
    /** Mirrored display name from Facebook. */
    val fbName: String,
    /** Mirrored bio/about text from Facebook. */
    val fbBio: String = "",
    /** Original Facebook profile picture URL (for change detection). */
    val fbAvatarUrl: String? = null,
    /** Dedicated local Nostr account hex pubkey for this bridge. */
    val nostrPubkey: String,
    /** Blossom URL of the uploaded profile picture. */
    val nostrAvatarUrl: String? = null,
    /** Blossom URL of the uploaded cover banner. */
    val nostrBannerUrl: String? = null,
    /** Wakeup sync interval in minutes (minimum 15 minutes). */
    val syncIntervalMinutes: Int = 60,
    /** Whether periodic alarm wakeups are active. */
    val enabled: Boolean = true,
    /** Whether to append the original Facebook link to bridged notes. */
    val includeSourceLink: Boolean = false,
    /** Whether to also bridge pinned comments authored by the same Facebook account. */
    val bridgePinnedComments: Boolean = true,
    /**
     * When true, posts that carry a video are never bridged — the source post is
     * left unpublished so the bridge only carries text and photo posts.
     */
    @ColumnInfo(defaultValue = "0")
    val skipVideos: Boolean = false,
    /**
     * How bridged notes are timestamped — [social.tbone.bridge.BridgeTimestampMode.id]:
     * `"bridged"` (default) stamps the time the note was bridged, `"matched"`
     * stamps the original post time reported by the source platform.
     */
    @ColumnInfo(defaultValue = "'bridged'")
    val timestampMode: String = "bridged",
    /** Epoch ms when the bridge was created. */
    val createdAt: Long,
    /** Epoch ms of the most recent completed sync attempt. */
    val lastSyncAt: Long? = null,
    /** Epoch ms when the next AlarmManager wakeup is scheduled to fire. */
    val nextSyncAt: Long? = null,
    /** Short human-readable summary of the last sync outcome. */
    val lastStatus: String? = null,
    /** Last sync error message, or null when healthy. */
    val lastError: String? = null,
    /** Cumulative count of posts published to Nostr by this bridge. */
    val syncedPostCount: Int = 0,
    /**
     * Which version of the "Bridged from <platform> by T-Post" profile line the
     * mirrored account's published metadata was last written with. Rows behind
     * `BridgeAttribution.CURRENT_VERSION` are re-published on the next start
     * or sync — that is how bridges created by older versions are updated.
     */
    @ColumnInfo(defaultValue = "0")
    val attributionVersion: Int = 0,
)

/**
 * Tracks Facebook posts that a bridge has already processed (either published
 * to Nostr or recorded as part of the initial baseline so they are not re-posted).
 */
@Entity(
    tableName = "fb_bridged_posts",
    foreignKeys = [
        ForeignKey(
            entity = FacebookBridgeEntity::class,
            parentColumns = ["id"],
            childColumns = ["bridgeId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["bridgeId", "postFingerprint"], unique = true),
        Index(value = ["bridgeId", "syncedAt"]),
    ],
)
data class FacebookBridgedPostEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val bridgeId: Long,
    /** Stable deduplication key (Facebook post_id or deterministic content/time hash). */
    val postFingerprint: String,
    /** Post creation timestamp reported by Facebook (Unix seconds). */
    val fbCreatedAt: Long,
    /** Published Nostr kind-1 event ID, or empty string for baseline-skipped posts. */
    val nostrEventId: String,
    /** Short preview of the post text for bridge history UI. */
    val textPreview: String,
    /** Number of images uploaded to Blossom for this post. */
    val mediaCount: Int = 0,
    /** Epoch ms when this post was recorded. */
    val syncedAt: Long,
    /** Permalink URL to the Facebook post (used to check for pinned author comments). */
    val permalinkUrl: String? = null,
    /** Stable fingerprint of the author's pinned comment once bridged, if any. */
    val pinnedCommentFingerprint: String? = null,
    /** Published Nostr NIP-10 reply event ID for the author's pinned comment, if bridged. */
    val pinnedCommentEventId: String? = null,
)

@Dao
interface FacebookBridgeDao {

    @Query("SELECT * FROM fb_bridges ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<FacebookBridgeEntity>>

    @Query("SELECT * FROM fb_bridges ORDER BY createdAt DESC")
    suspend fun getAll(): List<FacebookBridgeEntity>

    @Query("SELECT * FROM fb_bridges WHERE enabled = 1 ORDER BY createdAt DESC")
    suspend fun getAllEnabled(): List<FacebookBridgeEntity>

    @Query("SELECT * FROM fb_bridges WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): FacebookBridgeEntity?

    @Query("SELECT * FROM fb_bridges WHERE fbUrl = :fbUrl LIMIT 1")
    suspend fun getByFbUrl(fbUrl: String): FacebookBridgeEntity?

    @Query("SELECT * FROM fb_bridges WHERE nostrPubkey = :pubkey LIMIT 1")
    suspend fun getByNostrPubkey(pubkey: String): FacebookBridgeEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(bridge: FacebookBridgeEntity): Long

    @Update
    suspend fun update(bridge: FacebookBridgeEntity)

    @Query("DELETE FROM fb_bridges WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("SELECT EXISTS(SELECT 1 FROM fb_bridged_posts WHERE bridgeId = :bridgeId AND postFingerprint = :fingerprint)")
    suspend fun isPostProcessed(bridgeId: Long, fingerprint: String): Boolean

    @Query("SELECT postFingerprint FROM fb_bridged_posts WHERE bridgeId = :bridgeId")
    suspend fun getProcessedFingerprints(bridgeId: Long): List<String>

    @Query("SELECT * FROM fb_bridged_posts WHERE bridgeId = :bridgeId ORDER BY syncedAt DESC")
    suspend fun getAllPostsForBridge(bridgeId: Long): List<FacebookBridgedPostEntity>

    @Query(
        "SELECT * FROM fb_bridged_posts " +
            "WHERE bridgeId = :bridgeId AND nostrEventId != '' " +
            "AND (pinnedCommentEventId IS NULL OR pinnedCommentEventId = '') " +
            "ORDER BY syncedAt DESC LIMIT :limit",
    )
    suspend fun getRecentPostsWithoutPinnedComment(
        bridgeId: Long,
        limit: Int = 3,
    ): List<FacebookBridgedPostEntity>

    @Query(
        "UPDATE fb_bridged_posts " +
            "SET pinnedCommentFingerprint = :fingerprint, pinnedCommentEventId = :eventId " +
            "WHERE id = :postRowId",
    )
    suspend fun markPinnedCommentBridged(
        postRowId: Long,
        fingerprint: String,
        eventId: String,
    )

    @Query("UPDATE fb_bridged_posts SET permalinkUrl = :permalinkUrl WHERE id = :postRowId")
    suspend fun updatePostPermalink(postRowId: Long, permalinkUrl: String)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertPost(post: FacebookBridgedPostEntity): Long

    @Query("SELECT * FROM fb_bridged_posts WHERE bridgeId = :bridgeId AND nostrEventId != '' ORDER BY syncedAt DESC LIMIT :limit")
    fun observePublishedPosts(bridgeId: Long, limit: Int = 20): Flow<List<FacebookBridgedPostEntity>>

    @Query("SELECT COUNT(*) FROM fb_bridged_posts WHERE bridgeId = :bridgeId AND nostrEventId != ''")
    suspend fun countPublishedPosts(bridgeId: Long): Int
}
