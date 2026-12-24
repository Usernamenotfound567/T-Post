package social.tbone.db

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        EventEntity::class,
        ProfileEntity::class,
        NotificationEntity::class,
        NoteEntity::class,
        CalendarEventEntity::class,
        NoteFolderEntity::class,
        NoteAttachmentEntity::class,
        GeohashMessageEntity::class,
        BookmarkFolderEntity::class,
        BookmarkEntity::class,
        DecoyNoteEntity::class,
        DecoyNoteFolderEntity::class,
        DecoyNoteAttachmentEntity::class,
        BlossomBlobEntity::class,
        MediaFolderEntity::class,
        FacebookBridgeEntity::class,
        FacebookBridgedPostEntity::class,
        ScheduledNoteEntity::class,
        OutboxPostEntity::class,
        OutboxAttachmentEntity::class,
    ],
    version = 26,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun eventDao(): EventDao
    abstract fun geohashMessageDao(): GeohashMessageDao
    abstract fun profileDao(): ProfileDao
    abstract fun notificationDao(): NotificationDao
    abstract fun noteDao(): NoteDao
    abstract fun calendarEventDao(): CalendarEventDao
    abstract fun noteFolderDao(): NoteFolderDao
    abstract fun noteAttachmentDao(): NoteAttachmentDao
    abstract fun outboxDao(): OutboxDao
    abstract fun bookmarkDao(): BookmarkDao
    abstract fun decoyNoteDao(): DecoyNoteDao
    abstract fun decoyNoteFolderDao(): DecoyNoteFolderDao
    abstract fun decoyNoteAttachmentDao(): DecoyNoteAttachmentDao
    abstract fun blossomBlobDao(): BlossomBlobDao
    abstract fun mediaFolderDao(): MediaFolderDao
    abstract fun facebookBridgeDao(): FacebookBridgeDao
    abstract fun scheduledNoteDao(): ScheduledNoteDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `profiles` " +
                        "(`pubkey` TEXT NOT NULL, `contentJson` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL, PRIMARY KEY(`pubkey`))"
                )
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE events ADD COLUMN accountPubkey TEXT NOT NULL DEFAULT ''")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS index_events_kind_accountPubkey ON events (kind, accountPubkey)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_events_createdAt ON events (createdAt)")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `notifications` (" +
                        "`id` TEXT NOT NULL, `pubkey` TEXT NOT NULL, `type` TEXT NOT NULL, " +
                        "`json` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_notifications_pubkey_createdAt " +
                        "ON notifications (pubkey, createdAt)"
                )
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `notes` (" +
                        "`id` TEXT NOT NULL, `ciphertext` BLOB NOT NULL, `iv` BLOB NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Checklists share the same encrypted storage; existing rows are notes.
                db.execSQL("ALTER TABLE notes ADD COLUMN kind TEXT NOT NULL DEFAULT 'note'")
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Pin + manual ordering for the notes list.
                db.execSQL("ALTER TABLE notes ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE notes ADD COLUMN sortOrder REAL NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Repeating events — recurrence columns (defaults keep old rows).
                db.execSQL("ALTER TABLE calendar_events ADD COLUMN repeatUnit TEXT NOT NULL DEFAULT 'NONE'")
                db.execSQL("ALTER TABLE calendar_events ADD COLUMN repeatInterval INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Notes: folders, titles, and inline attachments.
                db.execSQL("ALTER TABLE notes ADD COLUMN folderId TEXT")
                db.execSQL("ALTER TABLE notes ADD COLUMN titleCiphertext BLOB")
                db.execSQL("ALTER TABLE notes ADD COLUMN titleIv BLOB")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `note_folders` (" +
                        "`id` TEXT NOT NULL, `name` TEXT NOT NULL, " +
                        "`pinned` INTEGER NOT NULL DEFAULT 0, `sortOrder` REAL NOT NULL DEFAULT 0, " +
                        "`createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `note_attachments` (" +
                        "`id` TEXT NOT NULL, `noteId` TEXT NOT NULL, `kind` TEXT NOT NULL, " +
                        "`mime` TEXT NOT NULL, `ciphertext` BLOB NOT NULL, `iv` BLOB NOT NULL, " +
                        "`size` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_note_attachments_noteId " +
                        "ON note_attachments (noteId)"
                )
            }
        }

        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Repeating events can end on a chosen date (null = never ends).
                db.execSQL("ALTER TABLE calendar_events ADD COLUMN repeatEndMillis INTEGER")
            }
        }

        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `geohash_messages` (" +
                        "`id` TEXT NOT NULL, `channel_code` TEXT NOT NULL, `pubkey` TEXT NOT NULL, " +
                        "`created_at` INTEGER NOT NULL, `content` TEXT NOT NULL, " +
                        "`nickname` TEXT, `own` INTEGER NOT NULL DEFAULT 0, `cached_at` INTEGER NOT NULL DEFAULT 0, " +
                        "PRIMARY KEY(`id`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_geohash_messages_channel_created ON geohash_messages (channel_code, created_at)")
            }
        }

        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Folder pins are independent from global Notes-list pins.
                db.execSQL("ALTER TABLE notes ADD COLUMN folderPinned INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Locally stored bookmarks. Folder names and event payloads are encrypted by the repository.
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `bookmark_folders` (" +
                        "`id` TEXT NOT NULL, `encryptedName` BLOB NOT NULL, `iv` BLOB NOT NULL, " +
                        "`sortOrder` REAL NOT NULL DEFAULT 0, `createdAt` INTEGER NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `bookmarks` (" +
                        "`id` TEXT NOT NULL, `folderId` TEXT NOT NULL, `ciphertext` BLOB NOT NULL, " +
                        "`iv` BLOB NOT NULL, `sortOrder` REAL NOT NULL DEFAULT 0, `createdAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`), FOREIGN KEY(`folderId`) REFERENCES `bookmark_folders`(`id`) " +
                        "ON UPDATE NO ACTION ON DELETE CASCADE)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_bookmarks_folderId_sortOrder` " +
                        "ON `bookmarks` (`folderId`, `sortOrder`)"
                )
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Calendar events — encrypted title/description.
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `calendar_events` (" +
                        "`id` TEXT NOT NULL, `titleCiphertext` BLOB NOT NULL, `titleIv` BLOB NOT NULL, " +
                        "`descriptionCiphertext` BLOB, `descriptionIv` BLOB, " +
                        "`startMillis` INTEGER NOT NULL, `endMillis` INTEGER NOT NULL, " +
                        "`allDay` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_calendar_events_startMillis " +
                        "ON calendar_events (startMillis)"
                )
            }
        }

        val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `geohash_messages_new` (`id` TEXT NOT NULL, `channel_code` TEXT NOT NULL, `pubkey` TEXT NOT NULL, `created_at` INTEGER NOT NULL, `content` TEXT NOT NULL, `nickname` TEXT, `own` INTEGER NOT NULL, `cached_at` INTEGER NOT NULL, PRIMARY KEY(`id`, `channel_code`))")
                db.execSQL("INSERT OR IGNORE INTO geohash_messages_new SELECT id, channel_code, pubkey, created_at, content, nickname, own, cached_at FROM geohash_messages")
                db.execSQL("DROP TABLE geohash_messages")
                db.execSQL("ALTER TABLE geohash_messages_new RENAME TO geohash_messages")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_geohash_messages_channel_code_cached_at` ON `geohash_messages` (`channel_code`, `cached_at`)")
            }
        }

        val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Decoy Notepad front — fully isolated storage so the decoy
                // never leaks real notes and vice-versa.
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `decoy_notes` (" +
                        "`id` TEXT NOT NULL, `ciphertext` BLOB NOT NULL, `iv` BLOB NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, " +
                        "`kind` TEXT NOT NULL DEFAULT 'note', `pinned` INTEGER NOT NULL DEFAULT 0, " +
                        "`folderPinned` INTEGER NOT NULL DEFAULT 0, `sortOrder` REAL NOT NULL DEFAULT 0, " +
                        "`folderId` TEXT, `titleCiphertext` BLOB, `titleIv` BLOB, PRIMARY KEY(`id`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `decoy_note_folders` (" +
                        "`id` TEXT NOT NULL, `name` TEXT NOT NULL, " +
                        "`pinned` INTEGER NOT NULL DEFAULT 0, `sortOrder` REAL NOT NULL DEFAULT 0, " +
                        "`createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `decoy_note_attachments` (" +
                        "`id` TEXT NOT NULL, `noteId` TEXT NOT NULL, `kind` TEXT NOT NULL, " +
                        "`mime` TEXT NOT NULL, `ciphertext` BLOB NOT NULL, `iv` BLOB NOT NULL, " +
                        "`size` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_decoy_note_attachments_noteId " +
                        "ON decoy_note_attachments (noteId)"
                )
            }
        }

        /**
         * v18 — the MEDIA tab's Blossom index.
         *
         * T-Post's only output is a Blossom blob, so the gallery needs a local
         * record of what was uploaded where: URL, hash, size, name and MIME.
         * The bytes never live in the database.
         */
        val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `blossom_blobs` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`accountPubkey` TEXT NOT NULL, `url` TEXT NOT NULL, " +
                        "`server` TEXT NOT NULL, `sha256` TEXT NOT NULL, " +
                        "`name` TEXT NOT NULL, `mime` TEXT NOT NULL, " +
                        "`size` INTEGER NOT NULL, `extension` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_blossom_blobs_accountPubkey " +
                        "ON blossom_blobs (accountPubkey)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_blossom_blobs_sha256 " +
                        "ON blossom_blobs (sha256)"
                )
            }
        }

        /**
         * v19 — Facebook bridge configurations and processed-post deduplication log.
         */
        val MIGRATION_18_19 = object : Migration(18, 19) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `fb_bridges` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`fbUrl` TEXT NOT NULL, `fbPageId` TEXT, " +
                        "`fbName` TEXT NOT NULL, `fbBio` TEXT NOT NULL, " +
                        "`fbAvatarUrl` TEXT, `nostrPubkey` TEXT NOT NULL, " +
                        "`nostrAvatarUrl` TEXT, `nostrBannerUrl` TEXT, " +
                        "`syncIntervalMinutes` INTEGER NOT NULL, " +
                        "`enabled` INTEGER NOT NULL, " +
                        "`includeSourceLink` INTEGER NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL, `lastSyncAt` INTEGER, " +
                        "`nextSyncAt` INTEGER, `lastStatus` TEXT, `lastError` TEXT, " +
                        "`syncedPostCount` INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_fb_bridges_fbUrl` " +
                        "ON `fb_bridges` (`fbUrl`)"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_fb_bridges_nostrPubkey` " +
                        "ON `fb_bridges` (`nostrPubkey`)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `fb_bridged_posts` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`bridgeId` INTEGER NOT NULL, `postFingerprint` TEXT NOT NULL, " +
                        "`fbCreatedAt` INTEGER NOT NULL, `nostrEventId` TEXT NOT NULL, " +
                        "`textPreview` TEXT NOT NULL, `mediaCount` INTEGER NOT NULL, " +
                        "`syncedAt` INTEGER NOT NULL, " +
                        "FOREIGN KEY(`bridgeId`) REFERENCES `fb_bridges`(`id`) " +
                        "ON UPDATE NO ACTION ON DELETE CASCADE)"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_fb_bridged_posts_bridgeId_postFingerprint` " +
                        "ON `fb_bridged_posts` (`bridgeId`, `postFingerprint`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_fb_bridged_posts_bridgeId_syncedAt` " +
                        "ON `fb_bridged_posts` (`bridgeId`, `syncedAt`)"
                )
            }
        }

        /**
         * v20 — Pinned author-comment bridging toggle and per-post permalink /
         * pinned-comment deduplication columns.
         */
        val MIGRATION_19_20 = object : Migration(19, 20) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE fb_bridges ADD COLUMN bridgePinnedComments INTEGER NOT NULL DEFAULT 1"
                )
                db.execSQL(
                    "ALTER TABLE fb_bridged_posts ADD COLUMN permalinkUrl TEXT"
                )
                db.execSQL(
                    "ALTER TABLE fb_bridged_posts ADD COLUMN pinnedCommentFingerprint TEXT"
                )
                db.execSQL(
                    "ALTER TABLE fb_bridged_posts ADD COLUMN pinnedCommentEventId TEXT"
                )
            }
        }

        /**
         * v21 — Multi-platform Social Bridges support (Facebook, Bluesky,
         * Mastodon/Fediverse, Telegram). Existing bridges default to FACEBOOK.
         */
        val MIGRATION_20_21 = object : Migration(20, 21) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE fb_bridges ADD COLUMN platform TEXT NOT NULL DEFAULT 'FACEBOOK'"
                )
            }
        }

        /**
         * v22 — Scheduled Notes & Dead Man's Switch shared queue table.
         */
        val MIGRATION_22_23 = object : Migration(22, 23) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `outbox_posts` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`accountNpub` TEXT NOT NULL, " +
                        "`content` TEXT NOT NULL, " +
                        "`contentWarning` TEXT, " +
                        "`blossomServersJson` TEXT, " +
                        "`requireUnmetered` INTEGER NOT NULL, " +
                        "`expiresAtEpochMs` INTEGER, " +
                        "`notifyOnSent` INTEGER NOT NULL, " +
                        "`status` TEXT NOT NULL, " +
                        "`lastError` TEXT, " +
                        "`retryCount` INTEGER NOT NULL, " +
                        "`createdAtEpochMs` INTEGER NOT NULL, " +
                        "`sentAtEpochMs` INTEGER)",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `outbox_attachments` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`postId` INTEGER NOT NULL, " +
                        "`localFilePath` TEXT NOT NULL, " +
                        "`mimeType` TEXT NOT NULL, " +
                        "`sizeBytes` INTEGER NOT NULL, " +
                        "`uploadedUrl` TEXT, " +
                        "`uploadedSha256` TEXT, " +
                        "`sortOrder` INTEGER NOT NULL, " +
                        "FOREIGN KEY(`postId`) REFERENCES `outbox_posts`(`id`) ON DELETE CASCADE)",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_outbox_attachments_postId` ON `outbox_attachments` (`postId`)")
            }
        }

        val MIGRATION_21_22 = object : Migration(21, 22) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `scheduled_notes` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`mode` TEXT NOT NULL, " +
                        "`accountPubkey` TEXT NOT NULL, " +
                        "`content` TEXT NOT NULL, " +
                        "`tagsJson` TEXT NOT NULL, " +
                        "`eventKind` INTEGER NOT NULL, " +
                        "`blossomServer` TEXT, " +
                        "`scheduledAtMillis` INTEGER NOT NULL, " +
                        "`status` TEXT NOT NULL, " +
                        "`publishedEventId` TEXT, " +
                        "`publishedAtMillis` INTEGER, " +
                        "`lastError` TEXT, " +
                        "`createdAtMillis` INTEGER NOT NULL, " +
                        "`updatedAtMillis` INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_scheduled_notes_mode_status_scheduledAtMillis` " +
                        "ON `scheduled_notes` (`mode`, `status`, `scheduledAtMillis`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_scheduled_notes_accountPubkey` " +
                        "ON `scheduled_notes` (`accountPubkey`)"
                )
            }
        }

        /**
         * v24 — per-bridge timestamp mode, media folders and gallery folders:
         *  - `fb_bridges.timestampMode`: how social bridges stamp bridged notes
         *    ('bridged' = time bridged, default; 'matched' = original post time)
         *  - `media_folders`: user-created gallery folders (local organising
         *    layer; bytes on Blossom servers never move)
         *  - `blossom_blobs.folderId`: which folder an index row is filed under
         *    (NULL = not filed, i.e. visible under "all files")
         */
        val MIGRATION_23_24 = object : Migration(23, 24) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `fb_bridges` ADD COLUMN `timestampMode` TEXT NOT NULL DEFAULT 'bridged'"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `media_folders` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`accountPubkey` TEXT NOT NULL, " +
                        "`name` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_media_folders_accountPubkey_name` " +
                        "ON `media_folders` (`accountPubkey`, `name`)"
                )
                db.execSQL("ALTER TABLE `blossom_blobs` ADD COLUMN `folderId` INTEGER")
            }
        }

        /**
         * v25 — `fb_bridges.attributionVersion`: which version of the
         * "Bridged from <platform> by T-Post" profile line a bridge's mirrored
         * Nostr account was last published with. Existing rows start at 0, so
         * every bridge created before this release has its kind-0 profile
         * re-published with the attribution line on the next start or sync.
         */
        val MIGRATION_25_26 = object : Migration(25, 26) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `fb_bridges` ADD COLUMN `skipVideos` INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        val MIGRATION_24_25 = object : Migration(24, 25) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `fb_bridges` ADD COLUMN `attributionVersion` INTEGER NOT NULL DEFAULT 0"
                )
            }
        }
    }
}
