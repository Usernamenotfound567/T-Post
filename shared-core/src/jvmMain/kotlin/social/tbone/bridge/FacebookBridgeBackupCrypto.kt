package social.tbone.bridge

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Serializable snapshot of an entire Facebook bridge — including its dedicated
 * Nostr account's secp256k1 private key, relay list, mirrored profile metadata,
 * sync settings, and full bridged-post deduplication log — so the bridge can be
 * moved seamlessly to T-Post on another phone without re-posting old posts or
 * losing its Nostr identity.
 */
@Serializable
data class FacebookBridgeBackupPayload(
    val formatVersion: Int = CURRENT_FORMAT_VERSION,
    val exportedAt: Long,
    val account: ExportedBridgeAccount,
    val bridge: ExportedBridgeConfig,
    val bridgedPosts: List<ExportedBridgedPost> = emptyList(),
) {
    companion object {
        const val CURRENT_FORMAT_VERSION = 1
    }
}

@Serializable
data class ExportedBridgeAccount(
    val pubkey: String,
    /** 64-char lowercase hex encoding of the 32-byte secp256k1 private key. */
    val privkeyHex: String,
    val displayName: String? = null,
    val pictureUrl: String? = null,
    val relays: List<String> = emptyList(),
    val relayListConfigured: Boolean = true,
)

@Serializable
data class ExportedBridgeConfig(
    val platform: String = BridgePlatform.FACEBOOK.id,
    val fbUrl: String,
    val fbPageId: String? = null,
    val fbName: String,
    val fbBio: String = "",
    val fbAvatarUrl: String? = null,
    val nostrPubkey: String,
    val nostrAvatarUrl: String? = null,
    val nostrBannerUrl: String? = null,
    val syncIntervalMinutes: Int = 60,
    val enabled: Boolean = true,
    val includeSourceLink: Boolean = false,
    val bridgePinnedComments: Boolean = true,
    /** When true, posts that carry a video are never bridged. */
    val skipVideos: Boolean = false,
    /** [BridgeTimestampMode.id] — how bridged notes are timestamped ("bridged" default). */
    val timestampMode: String = BridgeTimestampMode.BRIDGED_TIME.id,
    val createdAt: Long,
    val lastSyncAt: Long? = null,
    val lastStatus: String? = null,
    val syncedPostCount: Int = 0,
)

@Serializable
data class ExportedBridgedPost(
    val postFingerprint: String,
    val fbCreatedAt: Long,
    val nostrEventId: String,
    val textPreview: String,
    val mediaCount: Int = 0,
    val syncedAt: Long,
    val permalinkUrl: String? = null,
    val pinnedCommentFingerprint: String? = null,
    val pinnedCommentEventId: String? = null,
)

/**
 * On-disk encrypted envelope written to `.tpost-bridge` files.
 *
 * Uses PBKDF2WithHmacSHA256 (310,000 iterations, 16-byte random salt) +
 * AES-256-GCM (12-byte random IV, 128-bit authentication tag) with AAD binding
 * the envelope magic and format version. Pure Kotlin/JVM (no android.* imports)
 * so round-trip encryption, wrong-passphrase rejection, and tamper detection
 * are fully unit-tested on the JVM.
 */
@Serializable
data class EncryptedBridgeEnvelope(
    val magic: String = MAGIC,
    val version: Int = ENVELOPE_VERSION,
    val kdf: String = KDF_ALGORITHM,
    val iterations: Int = DEFAULT_ITERATIONS,
    val salt: String,
    val iv: String,
    val ciphertext: String,
) {
    companion object {
        const val MAGIC = "TPOST_FB_BRIDGE_BACKUP"
        const val ENVELOPE_VERSION = 1
        const val KDF_ALGORITHM = "PBKDF2WithHmacSHA256"
        const val DEFAULT_ITERATIONS = 310_000
    }
}

object FacebookBridgeBackupCrypto {

    const val FILE_EXTENSION = "tpost-bridge"
    const val MIN_PASSPHRASE_LENGTH = 8

    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val KEY_BITS = 256
    private const val GCM_TAG_BITS = 128
    private const val MIN_ITERATIONS = 100_000
    private const val MAX_ITERATIONS = 2_000_000

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    /**
     * Encrypts [payload] with [passphrase] and returns the UTF-8 JSON bytes of
     * an [EncryptedBridgeEnvelope] ready to write to a `.tpost-bridge` file.
     */
    fun encrypt(
        payload: FacebookBridgeBackupPayload,
        passphrase: String,
        iterations: Int = EncryptedBridgeEnvelope.DEFAULT_ITERATIONS,
    ): ByteArray {
        require(passphrase.length >= MIN_PASSPHRASE_LENGTH) {
            "Passphrase must be at least $MIN_PASSPHRASE_LENGTH characters."
        }
        require(iterations in MIN_ITERATIONS..MAX_ITERATIONS) {
            "Invalid KDF iteration count."
        }

        val rng = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also { rng.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { rng.nextBytes(it) }

        val plaintext = json.encodeToString(payload).toByteArray(Charsets.UTF_8)
        val keyBytes = deriveKey(passphrase.toCharArray(), salt, iterations)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(keyBytes, "AES"),
                GCMParameterSpec(GCM_TAG_BITS, iv),
            )
            cipher.updateAAD(aadFor(EncryptedBridgeEnvelope.MAGIC, EncryptedBridgeEnvelope.ENVELOPE_VERSION))
            val ciphertext = cipher.doFinal(plaintext)
            val b64 = Base64.getEncoder()
            val envelope = EncryptedBridgeEnvelope(
                magic = EncryptedBridgeEnvelope.MAGIC,
                version = EncryptedBridgeEnvelope.ENVELOPE_VERSION,
                kdf = EncryptedBridgeEnvelope.KDF_ALGORITHM,
                iterations = iterations,
                salt = b64.encodeToString(salt),
                iv = b64.encodeToString(iv),
                ciphertext = b64.encodeToString(ciphertext),
            )
            json.encodeToString(envelope).toByteArray(Charsets.UTF_8)
        } finally {
            plaintext.fill(0)
            keyBytes.fill(0)
        }
    }

    /**
     * Decrypts and authenticates an encrypted `.tpost-bridge` file using
     * [passphrase]. Throws [IllegalArgumentException] for invalid file format
     * or wrong passphrase / tampered ciphertext.
     */
    fun decrypt(
        encryptedBytes: ByteArray,
        passphrase: String,
    ): FacebookBridgeBackupPayload {
        if (passphrase.isEmpty()) {
            throw IllegalArgumentException("Enter the backup passphrase.")
        }
        val envelope = runCatching {
            json.decodeFromString<EncryptedBridgeEnvelope>(encryptedBytes.toString(Charsets.UTF_8))
        }.getOrElse {
            throw IllegalArgumentException("This file is not a valid T-Post bridge backup.")
        }

        if (envelope.magic != EncryptedBridgeEnvelope.MAGIC) {
            throw IllegalArgumentException("This file is not a valid T-Post bridge backup.")
        }
        if (envelope.version != EncryptedBridgeEnvelope.ENVELOPE_VERSION) {
            throw IllegalArgumentException("Unsupported backup version (${envelope.version}). Update T-Post and try again.")
        }
        if (envelope.kdf != EncryptedBridgeEnvelope.KDF_ALGORITHM ||
            envelope.iterations !in MIN_ITERATIONS..MAX_ITERATIONS
        ) {
            throw IllegalArgumentException("Backup encryption parameters are invalid or unsupported.")
        }

        val b64 = Base64.getDecoder()
        val salt = runCatching { b64.decode(envelope.salt) }.getOrNull()
        val iv = runCatching { b64.decode(envelope.iv) }.getOrNull()
        val ciphertext = runCatching { b64.decode(envelope.ciphertext) }.getOrNull()
        if (salt == null || salt.size != SALT_BYTES ||
            iv == null || iv.size != IV_BYTES ||
            ciphertext == null || ciphertext.size < 17
        ) {
            throw IllegalArgumentException("Bridge backup file is corrupted.")
        }

        val keyBytes = deriveKey(passphrase.toCharArray(), salt, envelope.iterations)
        var plaintext: ByteArray? = null
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(keyBytes, "AES"),
                GCMParameterSpec(GCM_TAG_BITS, iv),
            )
            cipher.updateAAD(aadFor(envelope.magic, envelope.version))
            plaintext = cipher.doFinal(ciphertext)
            val payload = json.decodeFromString<FacebookBridgeBackupPayload>(
                plaintext.toString(Charsets.UTF_8),
            )
            validatePayload(payload)
            payload
        } catch (_: AEADBadTagException) {
            throw IllegalArgumentException("Wrong passphrase or corrupted backup file.")
        } catch (_: GeneralSecurityException) {
            throw IllegalArgumentException("Wrong passphrase or corrupted backup file.")
        } finally {
            keyBytes.fill(0)
            plaintext?.fill(0)
        }
    }

    /** Builds a clean default filename for Android's SAF save picker. */
    fun suggestedFileName(name: String, platform: BridgePlatform = BridgePlatform.FACEBOOK): String {
        val slug = name.lowercase()
            .replace(Regex("""[^a-z0-9]+"""), "-")
            .trim('-')
            .take(28)
            .ifBlank { "account" }
        return if (platform == BridgePlatform.FACEBOOK) {
            "tpost-bridge-$slug.$FILE_EXTENSION"
        } else {
            "tpost-bridge-${platform.shortTag.lowercase()}-$slug.$FILE_EXTENSION"
        }
    }

    private fun validatePayload(payload: FacebookBridgeBackupPayload) {
        require(payload.formatVersion == FacebookBridgeBackupPayload.CURRENT_FORMAT_VERSION) {
            "Unsupported bridge payload version (${payload.formatVersion})."
        }
        require(payload.account.pubkey.length == 64 && payload.account.pubkey.all { it in '0'..'9' || it in 'a'..'f' }) {
            "Backup contains an invalid Nostr public key."
        }
        require(payload.account.privkeyHex.length == 64 && payload.account.privkeyHex.all { it in '0'..'9' || it in 'a'..'f' }) {
            "Backup contains an invalid Nostr private key."
        }
        require(payload.bridge.nostrPubkey.equals(payload.account.pubkey, ignoreCase = true)) {
            "Backup bridge key does not match account key."
        }
        require(payload.bridge.fbUrl.isNotBlank() && payload.bridge.fbName.isNotBlank()) {
            "Backup is missing Facebook profile metadata."
        }
    }

    private fun deriveKey(passphrase: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(passphrase, salt, iterations, KEY_BITS)
        return try {
            SecretKeyFactory.getInstance(EncryptedBridgeEnvelope.KDF_ALGORITHM)
                .generateSecret(spec)
                .encoded
        } finally {
            spec.clearPassword()
            passphrase.fill('\u0000')
        }
    }

    private fun aadFor(magic: String, version: Int): ByteArray =
        "$magic:v$version".toByteArray(Charsets.UTF_8)
}
