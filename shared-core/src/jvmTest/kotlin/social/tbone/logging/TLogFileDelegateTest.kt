package social.tbone.logging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import social.tbone.platform.desktop.DesktopLogKey
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission

/**
 * The desktop activity log records real user activity (download URLs, upload
 * paths, ffmpeg command lines), so it must never sit on disk in plain text —
 * these tests pin that down the same way [social.tbone.platform.desktop.DesktopVaultSecurityTest]
 * pins down the key vault.
 */
class TLogFileDelegateTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun loggedSecretNeverAppearsInThePlaintextFile() {
        val dir = tmp.newFolder("data")
        val logFile = File(dir, "tpost.log")
        val delegate = TLogFileDelegate(logFile, keyDir = dir, mirrorToStderr = false)

        val secretUrl = "https://example.com/very-specific-watched-video-id-should-not-leak"
        delegate.i("downloader: download start url=%s", secretUrl)

        assertTrue(logFile.isFile)
        val raw = logFile.readBytes()
        val rawAsLatin1 = String(raw, Charsets.ISO_8859_1)
        assertFalse("the URL must not appear in the raw file bytes", rawAsLatin1.contains(secretUrl))
        assertFalse("the raw bytes should not even look like text", rawAsLatin1.contains("downloader:"))
    }

    @Test
    fun decryptRoundTripsTheOriginalMessage() {
        val dir = tmp.newFolder("data")
        val logFile = File(dir, "tpost.log")
        val delegate = TLogFileDelegate(logFile, keyDir = dir, mirrorToStderr = false)

        delegate.i("engine: uploading %s (%d bytes) to %s", "/home/alex/Videos/secret.mp4", 12345, "blossom.example")
        delegate.w("downloader: yt-dlp exited %d; last line: %s", 1, "network unreachable")

        val lines = TLogFileDelegate.decrypt(logFile, dir)
        assertEquals(2, lines.size)
        assertTrue(lines[0].contains("[INFO]"))
        assertTrue(lines[0].contains("/home/alex/Videos/secret.mp4"))
        assertTrue(lines[0].contains("12345 bytes"))
        assertTrue(lines[1].contains("[WARN]"))
        assertTrue(lines[1].contains("network unreachable"))
    }

    @Test
    fun throwableStackTraceIsEncryptedTooAndRecoverableOnDecrypt() {
        val dir = tmp.newFolder("data")
        val logFile = File(dir, "tpost.log")
        val delegate = TLogFileDelegate(logFile, keyDir = dir, mirrorToStderr = false)

        delegate.e(IllegalStateException("boom-marker"), "engine: transcode threw for %s", "/tmp/input.mp4")

        val raw = String(logFile.readBytes(), Charsets.ISO_8859_1)
        assertFalse(raw.contains("boom-marker"))
        assertFalse(raw.contains("IllegalStateException"))

        val lines = TLogFileDelegate.decrypt(logFile, dir)
        assertEquals(1, lines.size)
        assertTrue(lines[0].contains("boom-marker"))
        assertTrue(lines[0].contains("IllegalStateException"))
        assertTrue("decrypted record should include the stack trace", lines[0].contains("at "))
    }

    @Test
    fun logAndVaultKeysAreIndependent() {
        val dir = tmp.newFolder("data")
        File(dir, "tpost.log").let { TLogFileDelegate(it, keyDir = dir, mirrorToStderr = false) }
        val logKey = DesktopLogKey.readOrCreateKey(dir)

        // The log key must be its own file, not derived from or equal to a
        // vault-style passphrase for the same directory.
        val keyFile = File(dir, DesktopLogKey.KEY_FILE_NAME)
        assertTrue(keyFile.isFile)
        assertNotEquals("vault.key", keyFile.name)
        assertEquals(32, logKey.size)
    }

    @Test
    fun logKeyIsStableAndWrittenOwnerOnly() {
        val dir = tmp.newFolder("data")
        val first = DesktopLogKey.readOrCreateKey(dir)
        val second = DesktopLogKey.readOrCreateKey(dir)
        assertTrue(first.contentEquals(second))

        val keyFile = File(dir, DesktopLogKey.KEY_FILE_NAME)
        val perms = runCatching { Files.getPosixFilePermissions(keyFile.toPath()) }.getOrNull()
        if (perms != null) {
            assertFalse("log.key must not be group/world readable", perms.contains(PosixFilePermission.GROUP_READ))
            assertFalse("log.key must not be group/world readable", perms.contains(PosixFilePermission.OTHERS_READ))
        }
    }

    @Test
    fun twoInstallsGetDifferentLogKeys() {
        val a = DesktopLogKey.readOrCreateKey(tmp.newFolder("a"))
        val b = DesktopLogKey.readOrCreateKey(tmp.newFolder("b"))
        assertFalse(a.contentEquals(b))
    }

    @Test
    fun rotatesOnceWhenOverTheSizeCap() {
        val dir = tmp.newFolder("data")
        val logFile = File(dir, "tpost.log")
        // Tiny cap so a handful of records trip it.
        val delegate = TLogFileDelegate(logFile, keyDir = dir, mirrorToStderr = false, maxBytes = 200)
        repeat(20) { delegate.i("engine: filler record number %d with some extra padding text", it) }

        val rotated = File(dir, "tpost.log.1")
        // Re-create the delegate (as the real app does on every launch) so the
        // startup rotation check runs against the now-oversized file.
        TLogFileDelegate(logFile, keyDir = dir, mirrorToStderr = false, maxBytes = 200)
        assertTrue("oversized log should have been rotated to .1", rotated.isFile)
    }

    @Test
    fun corruptTailStopsDecodingInsteadOfThrowing() {
        val dir = tmp.newFolder("data")
        val logFile = File(dir, "tpost.log")
        val delegate = TLogFileDelegate(logFile, keyDir = dir, mirrorToStderr = false)
        delegate.i("engine: first record, must survive")

        // Simulate a crash mid-write: a dangling, truncated record appended after a good one.
        logFile.appendBytes(byteArrayOf(0, 0, 0, 50, 1, 2, 3))

        val lines = TLogFileDelegate.decrypt(logFile, dir)
        assertEquals(1, lines.size)
        assertTrue(lines[0].contains("first record, must survive"))
    }
}
