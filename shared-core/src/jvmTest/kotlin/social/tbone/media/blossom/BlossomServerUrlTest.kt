package social.tbone.media.blossom

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [BlossomServerUrl.withExtension] keeps HEIC uploads labelled `.heic` even
 * when a server sniffs the ISO-BMFF container and answers with a `.mp4` URL.
 * BUD-01 servers MUST accept both suffixed and extension-less blob URLs, so
 * the rewrite is display-only.
 */
class BlossomServerUrlTest {

    @Test
    fun withExtensionReplacesServerChosenSuffix() {
        assertEquals(
            "https://blossom.example/abc123.heic",
            BlossomServerUrl.withExtension("https://blossom.example/abc123.mp4", "heic"),
        )
    }

    @Test
    fun withExtensionAppendsWhenUrlHasNoSuffix() {
        assertEquals(
            "https://blossom.example/abc123.heic",
            BlossomServerUrl.withExtension("https://blossom.example/abc123", "heic"),
        )
    }

    @Test
    fun withExtensionStripsLeadingDotFromExtension() {
        assertEquals(
            "https://b.example/dir/abc.heif",
            BlossomServerUrl.withExtension("https://b.example/dir/abc.mp4", ".heif"),
        )
    }

    @Test
    fun withExtensionBlankIsNoOp() {
        assertEquals(
            "https://b.example/abc.mp4",
            BlossomServerUrl.withExtension("https://b.example/abc.mp4", ""),
        )
    }

    @Test
    fun blobUrlStillCarriesChosenExtension() {
        assertEquals(
            "https://blossom.example/abc123.heic",
            BlossomServerUrl.blob("https://blossom.example", "ABC123", "heic"),
        )
    }
}