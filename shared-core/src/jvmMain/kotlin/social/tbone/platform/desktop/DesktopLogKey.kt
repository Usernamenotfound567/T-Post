package social.tbone.platform.desktop

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom

/**
 * Per-install random AES-256 key for [social.tbone.logging.TLogFileDelegate].
 *
 * The desktop activity log records real user activity — download URLs, upload
 * file paths, ffmpeg command lines — so it is encrypted at rest with its own
 * key, the same `0600`-permissioned, generate-once-per-install pattern as
 * [DesktopVaultPassphrase]'s machine key. It is a **separate** key from the
 * vault's: the log and the key vault have different lifecycles (wiping or
 * rotating one must not affect the other), and the key here is already 256
 * bits of randomness, not a human passphrase, so there is no PBKDF2 step —
 * the raw bytes are the AES key.
 */
object DesktopLogKey {

    /** File name of the per-install random key inside the data directory. */
    const val KEY_FILE_NAME = "log.key"

    private const val KEY_BYTES = 32

    /** Reads `<dataDir>/log.key`, generating it on first run. Returns the raw 32-byte key. */
    fun readOrCreateKey(dataDir: File): ByteArray {
        val keyFile = File(dataDir, KEY_FILE_NAME)
        keyFile.parentFile?.let { if (!it.exists()) it.mkdirs() }

        if (keyFile.isFile) {
            val existing = runCatching { keyFile.readText(Charsets.UTF_8).trim() }.getOrNull()
            if (existing != null && existing.length == KEY_BYTES * 2 && existing.matches(HEX_REGEX)) {
                return hexToBytes(existing)
            }
        }

        val rng = SecureRandom()
        val bytes = ByteArray(KEY_BYTES).also { rng.nextBytes(it) }
        val hex = bytes.joinToString("") { "%02x".format(it) }

        // Atomic create: another process may have won the race.
        val created = runCatching {
            Files.write(
                keyFile.toPath(),
                hex.toByteArray(Charsets.UTF_8),
                java.nio.file.StandardOpenOption.CREATE_NEW,
                java.nio.file.StandardOpenOption.WRITE,
            )
            runCatching {
                Files.setPosixFilePermissions(keyFile.toPath(), PosixFilePermissions.fromString("rw-------"))
            }
            true
        }.getOrDefault(false)

        if (created) return bytes

        // Lost the race (or a filesystem without POSIX perms): use whatever landed.
        val winner = runCatching { keyFile.readText(Charsets.UTF_8).trim() }.getOrNull()
        require(!winner.isNullOrBlank() && winner.length == KEY_BYTES * 2) {
            "could not create or read $KEY_FILE_NAME in ${dataDir.absolutePath}"
        }
        return hexToBytes(winner)
    }

    private fun hexToBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { i -> ((Character.digit(hex[i * 2], 16) shl 4) + Character.digit(hex[i * 2 + 1], 16)).toByte() }

    private val HEX_REGEX = Regex("[0-9a-f]{64}")
}
