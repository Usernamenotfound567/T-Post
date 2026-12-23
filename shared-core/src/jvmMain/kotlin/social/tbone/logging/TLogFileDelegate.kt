package social.tbone.logging

import social.tbone.platform.desktop.DesktopLogKey
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * File-backed [TLog.Delegate] for the desktop app.
 *
 * Appends timestamped lines to a log file (e.g. `~/.local/share/tpost/tpost.log`)
 * so behavior stays inspectable even when the app is launched from a GUI
 * shortcut where stderr is discarded. DEBUG lines are written too (the stderr
 * fallback drops them), and every line is mirrored to stderr by default.
 *
 * ## Why the file is encrypted
 *
 * This log can contain real user activity — URLs downloaded, absolute paths
 * of uploaded files, ffmpeg command lines. T-Post's threat model is built
 * around protecting that kind of thing from someone with access to the
 * device (PIN lock, encrypted key vault, Tor kill switch); a plain-text
 * activity journal sitting next to those protections would undermine them.
 * So the file itself is AES-256-GCM, one independently-decryptable record per
 * log call, with a per-install random key ([DesktopLogKey]) that is **not**
 * the key-vault passphrase — the log and the vault have separate lifecycles.
 *
 * stderr mirroring (when [mirrorToStderr] is on) is still plain text: it is
 * ephemeral, goes only to whoever already has a terminal attached to this
 * process, and existed before this delegate — only the *persisted* copy is
 * sensitive enough to encrypt.
 *
 * ## On-disk format
 *
 * Each record is `[4-byte big-endian length][12-byte GCM nonce][ciphertext]`,
 * appended to the file. This makes a single log call an O(1) append — no
 * read-modify-write of the whole file — and keeps every record independently
 * authenticated: a truncated/corrupt tail from a crash mid-write stops
 * decoding cleanly rather than throwing partway through unrelated records.
 */
class TLogFileDelegate(
    private val logFile: File,
    /** Directory holding the encryption key ([DesktopLogKey]); defaults to the log file's own directory. */
    keyDir: File = logFile.parentFile ?: File("."),
    private val mirrorToStderr: Boolean = true,
    private val maxBytes: Long = 10L * 1024 * 1024,
) : TLog.Delegate {

    private val timestampFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS")
    private val writeLock = Any()
    private val rng = SecureRandom()
    private val key = DesktopLogKey.readOrCreateKey(keyDir)

    init {
        runCatching {
            logFile.parentFile?.mkdirs()
            // Keep unbounded growth in check: rotate once, then overwrite.
            if (logFile.length() > maxBytes) {
                logFile.renameTo(File(logFile.parentFile, logFile.name + ".1"))
            }
            if (!logFile.exists()) logFile.createNewFile()
            runCatching { Files.setPosixFilePermissions(logFile.toPath(), PosixFilePermissions.fromString("rw-------")) }
        }
    }

    override fun d(message: String, vararg args: Any?) = log("DEBUG", message, args, null)
    override fun i(message: String, vararg args: Any?) = log("INFO", message, args, null)
    override fun w(message: String, vararg args: Any?) = log("WARN", message, args, null)
    override fun w(t: Throwable?, message: String, vararg args: Any?) = log("WARN", message, args, t)
    override fun e(t: Throwable?, message: String, vararg args: Any?) = log("ERROR", message, args, t)

    private fun log(level: String, message: String, args: Array<out Any?>, t: Throwable?) {
        val text = if (args.isEmpty()) {
            message
        } else {
            runCatching { String.format(message, *args) }.getOrDefault(message)
        }
        val stack = t?.let { stackTraceOf(it) }
        val line: String
        synchronized(writeLock) {
            // SimpleDateFormat is not thread-safe; format inside the write lock.
            line = buildString {
                append(timestampFormat.format(Date()))
                append(" [").append(level).append("] ")
                append(text)
                if (t != null) {
                    append(" (").append(t::class.java.simpleName).append(": ").append(t.message).append(")")
                }
                if (stack != null) {
                    append(System.lineSeparator())
                    append(stack)
                }
            }
            runCatching {
                logFile.parentFile?.mkdirs()
                appendEncryptedRecord(line)
            }
        }
        if (mirrorToStderr) System.err.println(line)
    }

    private fun appendEncryptedRecord(plaintext: String) {
        val nonce = ByteArray(NONCE_BYTES).also { rng.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val record = ByteBuffer.allocate(4 + NONCE_BYTES + ciphertext.size)
            .putInt(NONCE_BYTES + ciphertext.size)
            .put(nonce)
            .put(ciphertext)
            .array()
        logFile.appendBytes(record)
    }

    private fun stackTraceOf(t: Throwable): String {
        val sw = StringWriter()
        PrintWriter(sw).use { t.printStackTrace(it) }
        return sw.toString().trimEnd()
    }

    companion object {
        private const val NONCE_BYTES = 12
        private const val GCM_TAG_BITS = 128

        /**
         * Decrypts every record in [logFile] (support/debugging use — there is
         * no in-app viewer). Stops at the first record that fails to decode
         * (e.g. a crash mid-write truncated the last one) rather than throwing,
         * so a partially-written tail never hides the rest of the log.
         */
        fun decrypt(logFile: File, keyDir: File = logFile.parentFile ?: File(".")): List<String> {
            if (!logFile.isFile) return emptyList()
            val key = DesktopLogKey.readOrCreateKey(keyDir)
            val bytes = logFile.readBytes()
            val out = mutableListOf<String>()
            var pos = 0
            while (pos + 4 <= bytes.size) {
                val recordLen = ByteBuffer.wrap(bytes, pos, 4).int
                pos += 4
                if (recordLen < NONCE_BYTES || pos + recordLen > bytes.size) break
                val nonce = bytes.copyOfRange(pos, pos + NONCE_BYTES)
                val ciphertext = bytes.copyOfRange(pos + NONCE_BYTES, pos + recordLen)
                pos += recordLen
                val plaintext = runCatching {
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
                    String(cipher.doFinal(ciphertext), Charsets.UTF_8)
                }.getOrNull() ?: break
                out += plaintext
            }
            return out
        }
    }
}
