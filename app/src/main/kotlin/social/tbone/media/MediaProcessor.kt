@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package social.tbone.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import androidx.media3.common.Format
import com.yausername.ffmpeg.FFmpeg
import androidx.media3.common.MediaItem
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Codec
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * A file that has been prepared for upload, together with the MIME type and
 * extension that **describe the bytes on disk**.
 *
 * The MIME type is not cosmetic: Blossom servers validate it against the body
 * (`Content-Type header does not match the file content`) and store it as the
 * blob's `Content-Type`, which is what every client uses to render the media
 * afterwards. Reporting the *original* picker MIME while sending re-encoded
 * JPEG bytes — as the previous implementation did — is what made some servers
 * refuse uploads outright.
 */
data class PreparedMedia(
    val file: File,
    val mime: String,
    val extension: String,
) {
    val sizeBytes: Long get() = file.length()
}

/**
 * Prepares media before upload:
 *  - IMAGES: re-encoded as JPEG (which strips all EXIF/embedded metadata),
 *    orientation applied, optionally compressed — with a quality loop that
 *    keeps the file under an optional byte cap (used for the 800 KB
 *    avatar/banner limit).
 *  - VIDEOS: optionally transcoded with Media3 Transformer (re-encode also
 *    drops embedded metadata); unsupported sources fall back to a raw copy
 *    with their original MIME type and extension.
 *  - AUDIO: copied unchanged by default; opt-in AAC/M4A compression is kept only
 *    when smaller, otherwise the original bytes, MIME type and extension win.
 *
 * Every entry point returns a [PreparedMedia] so callers always know the true
 * MIME type and extension of the prepared file.
 */
object MediaProcessor {

    /** The profile-picture / banner cap: 800 KB. */
    const val AVATAR_MAX_BYTES = 800L * 1024L

    private const val MAX_IMAGE_DIMENSION = 2048

    /** MIME + extension of the re-encoded image pipeline (always JPEG). */
    private const val IMAGE_MIME = "image/jpeg"
    private const val IMAGE_EXT = "jpg"

    /** MIME + extension of the Media3 transcode output (always MP4). */
    private const val VIDEO_MIME = "video/mp4"
    private const val VIDEO_EXT = "mp4"
    /**
     * Safety ceiling for a video picked for upload — **not** a product limit.
     *
     * v0.4.1 introduced a 10 MB ceiling and rejected anything larger before the
     * transcoder ran, which is smaller than a 20-second phone clip: virtually
     * every video failed with "video is too big". The server already enforces
     * its own size limit (Blossom answers 413 `file too large`), so the client
     * only guards against absurd files, and everything under this ceiling is
     * uploaded (transcoded when that genuinely makes it smaller).
     */
    const val VIDEO_MAX_BYTES = VideoUploadPolicy.MAX_BYTES

    /** Videos taller than this are downscaled before upload; smaller ones are sent as-is. */
    private const val VIDEO_TARGET_HEIGHT = VideoUploadPolicy.TARGET_HEIGHT

    private val VIDEO_TOO_BIG_MESSAGE: String
        get() = "video is larger than ${VIDEO_MAX_BYTES / (1024L * 1024L)} MB"
    private const val AUDIO_COMPRESSED_MIME = "audio/mp4"
    private const val AUDIO_COMPRESSED_EXT = "m4a"

    /** Re-encodes an image URI to a clean JPEG and reports it as such. */
    suspend fun prepareImageMedia(
        context: Context,
        uri: Uri,
        maxBytes: Long? = null,
        compress: Boolean = true,
    ): PreparedMedia? {
        // HEIC/HEIF never goes through the JPEG pipeline (BitmapFactory cannot
        // decode it below API 31): metadata is stripped and the HEIC bytes are
        // uploaded as-is. A failed strip blocks the upload — never send the
        // original bytes.
        val (sourceMime, sourceName) = withContext(Dispatchers.IO) {
            sourceMimeOf(context, uri) to sourceNameOf(context, uri)
        }
        if (HeicMetadataStripper.isHeic(sourceMime, sourceName)) {
            return prepareHeicImage(context, uri, maxBytes)
        }
        return prepareImageFile(context, uri, maxBytes, compress)
            ?.let { PreparedMedia(it, IMAGE_MIME, IMAGE_EXT) }
    }

    /**
     * HEIC/HEIF images stay HEIC: all metadata items (EXIF, XMP, sefd, …) are
     * removed with [HeicMetadataStripper] while the image data is untouched.
     * Any strip failure throws so callers surface a clear error instead of
     * uploading the original bytes.
     */
    private suspend fun prepareHeicImage(
        context: Context,
        uri: Uri,
        maxBytes: Long?,
    ): PreparedMedia {
        val src = withContext(Dispatchers.IO) {
            context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        } ?: throw IllegalArgumentException("could not read this file")
        val stripped = HeicMetadataStripper.stripMetadata(src)
            ?: throw IllegalArgumentException(
                "Could not clear metadata from this HEIC image — upload blocked for privacy",
            )
        if (maxBytes != null && stripped.size > maxBytes) {
            throw IllegalArgumentException(
                "HEIC image (${stripped.size / 1024} KB) is over the ${maxBytes / 1024} KB limit",
            )
        }
        val ext = if (sourceNameOf(context, uri)?.endsWith(".heif", ignoreCase = true) == true) "heif" else "heic"
        val out = File(context.cacheDir, "tbone_media_${System.currentTimeMillis()}.$ext")
        withContext(Dispatchers.IO) { out.writeBytes(stripped) }
        return PreparedMedia(out, "image/$ext", ext)
    }

    /**
     * Prepares a video for upload. Media3 Transformer is tried first when
     * compression is enabled **and** the source is bigger than the 1280p
     * profile. If the source codec/container is not supported, or the transcode
     * does not actually shrink the file, the original bytes are uploaded with
     * their detected MIME type and extension rather than rejecting a file the
     * user's Blossom server may accept.
     */
    suspend fun prepareVideoMedia(
        context: Context,
        uri: Uri,
        compress: Boolean = true,
        quality: VideoUploadQuality? = null,
    ): PreparedMedia? {
        val (sourceMime, sourceExtension, sourceSize) = withContext(Dispatchers.IO) {
            val (mime, extension) = videoSourceType(context, uri)
            Triple(mime, extension, sourceSizeOf(context, uri))
        }
        if (!VideoUploadPolicy.isWithinCeiling(sourceSize)) throw IllegalArgumentException(VIDEO_TOO_BIG_MESSAGE)

        // Some content providers omit SIZE or return zero. Copy those sources
        // once with a hard byte cap before invoking Media3, both to measure them
        // accurately and to avoid feeding an unexpectedly huge stream to a codec.
        val sourceCopy = if (sourceSize <= 0L) {
            copyVideoToCache(context, uri, sourceExtension) ?: return null
        } else null
        val sourceUri = sourceCopy?.let { Uri.fromFile(it) } ?: uri

        // User-chosen quality: two-pass 720p transcode with the bundled yt-dlp
        // FFmpeg library (full build with libx264). Any failure falls through
        // to the existing Media3/original pipeline so uploads never break.
        if (quality != null) {
            val ffmpegSource = sourceCopy
                ?: if (uri.scheme == "file") {
                    uri.path?.let(::File)?.takeIf { it.exists() }
                } else {
                    copyVideoToCache(context, uri, sourceExtension)
                }
            if (ffmpegSource != null) {
                val transcoded = transcodeVideoWithBundledFfmpeg(context, ffmpegSource, quality)
                if (transcoded != null && transcoded.length() > 0L &&
                    VideoUploadPolicy.isWithinCeiling(transcoded.length())
                ) {
                    sourceCopy?.delete()
                    return PreparedMedia(transcoded, VIDEO_MIME, VIDEO_EXT)
                }
                transcoded?.delete()
            }
        }

        if (!compress) {
            val original = sourceCopy ?: copyVideoToCache(context, uri, sourceExtension) ?: return null
            return PreparedMedia(original, sourceMime, sourceExtension)
        }

        // Re-encoding a clip that is already at or under 1280p costs quality and
        // time and can even make it larger, so only taller sources are
        // transcoded (an unknown height is given the benefit of the doubt).
        val sourceHeight = withContext(Dispatchers.IO) { videoHeightOf(context, sourceUri) }
        val transcoded = if (VideoUploadPolicy.needsTranscode(sourceHeight)) {
            try {
                transcodeVideo(context, sourceUri, VideoUploadPolicy.PROFILE_MANUAL)
            } catch (cancelled: CancellationException) {
                sourceCopy?.delete()
                throw cancelled
            } catch (error: Exception) {
                Timber.w(error, "video transcode unavailable; uploading original file")
                null
            }
        } else null

        if (transcoded != null && transcoded.exists() && transcoded.length() > 0L) {
            val originalBytes = sourceSize.takeIf { it > 0L } ?: sourceCopy?.length() ?: -1L
            // Never throw away a finished transcode because it is "too big" for
            // an arbitrary client cap — only prefer the original when it is
            // genuinely smaller, and keep the safety ceiling for both.
            if (VideoUploadPolicy.preferTranscoded(transcoded.length(), originalBytes) &&
                VideoUploadPolicy.isWithinCeiling(transcoded.length())
            ) {
                sourceCopy?.delete()
                return PreparedMedia(transcoded, VIDEO_MIME, VIDEO_EXT)
            }
            transcoded.delete()
        }
        transcoded?.delete()

        val original = sourceCopy ?: copyVideoToCache(context, uri, sourceExtension) ?: return null
        if (original.length() > VIDEO_MAX_BYTES) {
            original.delete()
            throw IllegalArgumentException(VIDEO_TOO_BIG_MESSAGE)
        }
        return PreparedMedia(original, sourceMime, sourceExtension)
    }

    /**
     * Prepares audio for upload. Compression is opt-in: when disabled, source
     * bytes (including MP3) are copied unchanged. When enabled, Media3 creates
     * a compact AAC/M4A rendition; unsupported inputs fall back to the original.
     */
    suspend fun prepareAudioMedia(
        context: Context,
        uri: Uri,
        compress: Boolean = false,
    ): PreparedMedia? {
        val (declaredMime, nameExtension, sourceSize) = withContext(Dispatchers.IO) {
            Triple(
                sourceMimeOf(context, uri)?.takeIf { MimeTypes.isAudio(it) },
                MimeTypes.extensionFromFileName(sourceNameOf(context, uri)),
                sourceSizeOf(context, uri),
            )
        }
        val inferredMime = MimeTypes.mimeForExtension(nameExtension)?.takeIf { MimeTypes.isAudio(it) }
        val sourceMime = inferredMime ?: declaredMime ?: return null
        val sourceExtension = nameExtension.takeIf { inferredMime != null }
            ?: MimeTypes.extensionFor(sourceMime).ifBlank { return null }

        // A few document providers omit OpenableColumns.SIZE. Copy those sources
        // once so the comparison uses their real byte count and a failed or
        // unhelpful transcode can still fall back to the exact original bytes.
        val comparisonCopy = if (compress && sourceSize <= 0L) {
            copyToCache(context, uri, sourceExtension, "tbone_audio")
        } else null
        val comparisonSize = comparisonCopy?.length()?.takeIf { it > 0L } ?: sourceSize
        val transcodeUri = comparisonCopy?.let { Uri.fromFile(it) } ?: uri

        if (compress) {
            val transcoded = try {
                transcodeAudio(context, transcodeUri)
            } catch (cancelled: CancellationException) {
                comparisonCopy?.delete()
                throw cancelled
            } catch (error: Exception) {
                Timber.w(error, "audio transcode unavailable; uploading original file")
                null
            }
            if (transcoded != null && transcoded.exists() && transcoded.length() > 0L) {
                // Never make a file larger just because compression was requested.
                if (comparisonSize <= 0L || transcoded.length() < comparisonSize) {
                    comparisonCopy?.delete()
                    return PreparedMedia(transcoded, AUDIO_COMPRESSED_MIME, AUDIO_COMPRESSED_EXT)
                }
                transcoded.delete()
            }
            comparisonCopy?.let { return PreparedMedia(it, sourceMime, sourceExtension) }
        }

        val original = if (uri.scheme == "file") {
            uri.path?.let(::File)?.takeIf { it.exists() && it.length() > 0L }
        } else {
            copyToCache(context, uri, sourceExtension, "tbone_audio")
        } ?: return null
        return PreparedMedia(original, sourceMime, sourceExtension)
    }

    /** The MIME type the content resolver reports for [uri] (may be null). */
    private fun sourceMimeOf(context: Context, uri: Uri): String? =
        runCatching { context.contentResolver.getType(uri) }.getOrNull()
            ?.substringBefore(';')
            ?.trim()
            ?.takeIf { it.isNotBlank() && !it.equals("application/octet-stream", ignoreCase = true) }

    private fun sourceNameOf(context: Context, uri: Uri): String? {
        if (uri.scheme == "file") return uri.lastPathSegment?.substringAfterLast('/')
        val name = runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
        return name ?: uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun sourceSizeOf(context: Context, uri: Uri): Long = runCatching {
        if (uri.scheme == "file") {
            uri.path?.let(::File)?.takeIf { it.exists() }?.length() ?: -1L
        } else {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else -1L
            } ?: -1L
        }
    }.getOrDefault(-1L)

    private fun videoSourceType(context: Context, uri: Uri): Pair<String, String> {
        val declaredMime = sourceMimeOf(context, uri)
        val nameExtension = MimeTypes.extensionFromFileName(sourceNameOf(context, uri))
        val inferredMime = MimeTypes.mimeForExtension(nameExtension)?.takeIf { MimeTypes.isVideo(it) }
        // Prefer a known file extension over a generic provider MIME; several
        // document providers mislabel Matroska/AVI files as video/mp4.
        val mime = inferredMime
            ?: declaredMime?.takeIf { MimeTypes.isVideo(it) }
            ?: declaredMime
            ?: VIDEO_MIME
        val extension = nameExtension.ifBlank {
            MimeTypes.extensionFor(mime).ifBlank { VIDEO_EXT }
        }
        return mime to extension
    }

    private suspend fun copyToCache(
        context: Context,
        uri: Uri,
        extension: String,
        prefix: String,
    ): File? = withContext(Dispatchers.IO) {
        runCatching {
            val suffix = extension.ifBlank { "bin" }
            val out = File(context.cacheDir, "${prefix}_${System.currentTimeMillis()}.$suffix")
            val input = if (uri.scheme == "file") {
                uri.path?.let(::File)?.takeIf { it.exists() }?.inputStream()
            } else {
                context.contentResolver.openInputStream(uri)
            } ?: return@runCatching null
            input.use { source -> out.outputStream().use { output -> source.copyTo(output) } }
            out.takeIf { it.exists() && it.length() > 0L }
        }.getOrNull()
    }

    /** Streams an original video into cache and aborts if it passes [VIDEO_MAX_BYTES]. */
    private suspend fun copyVideoToCache(
        context: Context,
        uri: Uri,
        extension: String,
    ): File? = withContext(Dispatchers.IO) {
        val suffix = extension.ifBlank { VIDEO_EXT }
        val out = File(context.cacheDir, "tbone_video_${System.currentTimeMillis()}.$suffix")
        val input = if (uri.scheme == "file") {
            uri.path?.let(::File)?.takeIf { it.exists() }?.inputStream()
        } else {
            context.contentResolver.openInputStream(uri)
        } ?: return@withContext null

        try {
            input.use { source ->
                out.outputStream().use { output ->
                    val buffer = ByteArray(8 * 1024)
                    var total = 0L
                    while (true) {
                        val count = source.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > VIDEO_MAX_BYTES) {
                            throw IllegalArgumentException(VIDEO_TOO_BIG_MESSAGE)
                        }
                        output.write(buffer, 0, count)
                    }
                }
            }
            out.takeIf { it.exists() && it.length() > 0L }
        } catch (error: Throwable) {
            out.delete()
            throw error
        }
    }

    private suspend fun prepareImageFile(
        context: Context,
        uri: Uri,
        maxBytes: Long?,
        compress: Boolean,
    ): File? = withContext(Dispatchers.IO) {
        runCatching {
            val src = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: return@runCatching null
            val orientation = readExifOrientation(context, uri)

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(src, 0, src.size, bounds)

            var sample = 1
            while (bounds.outWidth / sample > MAX_IMAGE_DIMENSION ||
                bounds.outHeight / sample > MAX_IMAGE_DIMENSION
            ) sample *= 2

            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            var bmp = BitmapFactory.decodeByteArray(src, 0, src.size, opts) ?: return@runCatching null
            bmp = applyOrientation(bmp, orientation)

            val out = File(context.cacheDir, "tbone_media_${System.currentTimeMillis()}.jpg")
            var quality = if (compress) 88 else 100
            val targetBytes: Long? = maxBytes

            // Compress loop: lower quality until under the cap (or min quality).
            while (true) {
                FileOutputStream(out).use { fos ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, quality, fos)
                }
                val size = out.length()
                if (targetBytes == null || size <= targetBytes || quality <= 55) break
                quality -= 8
            }
            if (out.length() > (maxBytes ?: Long.MAX_VALUE)) {
                // Still too big at min quality — downscale and retry.
                var maxDim = 1600
                while (maxDim >= 400) {
                    val scale = maxDim.toFloat() / maxOf(bmp.width, bmp.height)
                    val scaled = Bitmap.createScaledBitmap(
                        bmp, (bmp.width * scale).toInt().coerceAtLeast(1),
                        (bmp.height * scale).toInt().coerceAtLeast(1), true,
                    )
                    FileOutputStream(out).use { fos ->
                        scaled.compress(Bitmap.CompressFormat.JPEG, 70, fos)
                    }
                    if (out.length() <= (maxBytes ?: Long.MAX_VALUE)) break
                    maxDim -= 300
                }
            }
            bmp.recycle()
            out
        }.getOrNull()
    }

    @OptIn(androidx.media3.common.util.UnstableApi::class)
    private suspend fun transcodeAudio(context: Context, uri: Uri): File? {
        val out = File(context.cacheDir, "tbone_audio_comp_${System.currentTimeMillis()}.m4a")
        val edited = EditedMediaItem.Builder(MediaItem.fromUri(uri))
            .setRemoveVideo(true)
            .setRemoveAudio(false)
            .build()
        val composition = Composition.Builder(EditedMediaItemSequence(edited)).build()
        val defaultEncoderFactory = DefaultEncoderFactory.Builder(context).build()
        // Media3 1.4 exposes bitrate on the requested audio Format, while the
        // newer AudioEncoderSettings convenience API is not in this version.
        // Wrap its factory so AAC is encoded at a modest voice-note bitrate.
        val encoderFactory = object : Codec.EncoderFactory {
            override fun createForAudioEncoding(inputFormat: Format): Codec =
                defaultEncoderFactory.createForAudioEncoding(
                    inputFormat.buildUpon().setAverageBitrate(64_000).build(),
                )

            override fun createForVideoEncoding(inputFormat: Format): Codec =
                defaultEncoderFactory.createForVideoEncoding(inputFormat)

            override fun audioNeedsEncoding(): Boolean = true

            override fun videoNeedsEncoding(): Boolean = defaultEncoderFactory.videoNeedsEncoding()
        }

        return suspendCancellableCoroutine { cont ->
            val transformer = Transformer.Builder(context)
                .setAudioMimeType(androidx.media3.common.MimeTypes.AUDIO_AAC)
                .setEncoderFactory(encoderFactory)
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        if (cont.isActive) cont.resume(out) else out.delete()
                    }

                    override fun onError(
                        composition: Composition,
                        exportResult: ExportResult,
                        exportException: ExportException,
                    ) {
                        Timber.w(exportException, "audio transcode failed")
                        out.delete()
                        if (cont.isActive) cont.resumeWithException(exportException)
                    }
                })
                .build()
            runCatching {
                transformer.start(composition, out.absolutePath)
            }.onFailure {
                out.delete()
                if (cont.isActive) cont.resumeWithException(it)
            }
            cont.invokeOnCancellation {
                transformer.cancel()
                out.delete()
            }
        }
    }

    /** Height (as displayed, i.e. after rotation) of the source video, or 0 if unknown. */
    private fun videoHeightOf(context: Context, uri: Uri): Int = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            if (uri.scheme == "file") {
                uri.path?.let { path -> retriever.setDataSource(path) }
            } else {
                retriever.setDataSource(context, uri)
            }
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
            // A portrait clip is stored landscape plus a 90° rotation flag; the
            // height that decides whether to downscale is the displayed one.
            if (rotation == 90 || rotation == 270) width else height
        } finally {
            runCatching { retriever.release() }
        }
    }.getOrDefault(0)

    /**
     * Two-pass 720p transcode with the FFmpeg binary bundled inside the
     * yt-dlp Android library. `FFmpeg.init(context)` extracts a full FFmpeg
     * build (including libx264) under
     * `noBackupFilesDir/youtubedl-android/packages/ffmpeg/usr/lib`; the actual
     * executable is `nativeLibraryDir/libffmpeg.so`, launched with that lib
     * directory on `LD_LIBRARY_PATH` (same arrangement the yt-dlp wrapper uses).
     *
     * Both passes share one passlogfile and pass 1 encodes audio too, so the
     * encoder stats match between passes. Metadata and chapters are stripped
     * and the result is faststart-ready. Returns null on any failure — callers
     * fall back to the original bytes.
     */
    private suspend fun transcodeVideoWithBundledFfmpeg(
        context: Context,
        source: File,
        quality: VideoUploadQuality,
    ): File? = withContext(Dispatchers.IO) {
        runCatching {
            FFmpeg.getInstance().init(context)
            val binary = File(context.applicationInfo.nativeLibraryDir, "libffmpeg.so")
            if (!binary.exists()) return@runCatching null
            val libDir = File(context.noBackupFilesDir, "youtubedl-android/packages/ffmpeg/usr/lib")
            if (!libDir.isDirectory) return@runCatching null

            val passLog = File(context.cacheDir, "tbone_ff2pass_${System.currentTimeMillis()}")
            val out = File(context.cacheDir, "tbone_video_${quality.id}_${System.currentTimeMillis()}.$VIDEO_EXT")
            // min() keeps sources below 720p from being upscaled; floor() keeps
            // the height even for libx264; the comma inside min() must be
            // backslash-escaped or libavfilter's graph parser splits the filter.
            val scale = "scale=-2:floor(min(${VideoUploadQuality.TARGET_HEIGHT}\\,ih)/2)*2"
            val common = listOf(
                binary.absolutePath, "-hide_banner", "-y", "-i", source.absolutePath,
                "-vf", scale,
                "-c:v", "libx264", "-preset", quality.preset,
                "-b:v", "${quality.videoKbps}k",
                "-passlogfile", passLog.absolutePath,
                "-c:a", "aac", "-b:a", "${quality.audioKbps}k",
            )
            // Pass 1: analysis only (null muxer), audio included so pass 2 stats match.
            val pass1 = common + listOf("-pass", "1", "-f", "null", "/dev/null")
            if (!runFfmpegProcess(context, libDir, pass1)) return@runCatching null
            // Pass 2: real encode; strip metadata/chapters, faststart.
            val pass2 = common + listOf(
                "-pass", "2",
                "-map_metadata", "-1", "-map_chapters", "-1", "-movflags", "+faststart",
                out.absolutePath,
            )
            if (!runFfmpegProcess(context, libDir, pass2)) {
                out.delete()
                return@runCatching null
            }
            passLog.parentFile?.listFiles()
                ?.filter { it.name.startsWith(passLog.name) }
                ?.forEach { it.delete() }
            out.takeIf { it.exists() && it.length() > 0L }
        }.onFailure { Timber.w(it, "bundled ffmpeg transcode failed; falling back to original video") }
            .getOrNull()
    }

    /**
     * Runs one ffmpeg invocation with the bundled library dir on
     * LD_LIBRARY_PATH, draining merged stdout/stderr until EOF (otherwise the
     * progress output fills the pipe buffer and the process deadlocks).
     */
    private fun runFfmpegProcess(context: Context, libDir: File, args: List<String>): Boolean {
        val process = ProcessBuilder(args)
            .apply {
                environment()["LD_LIBRARY_PATH"] = libDir.absolutePath
                environment()["TMPDIR"] = context.cacheDir.absolutePath
                redirectErrorStream(true)
            }
            .start()
        val buffer = ByteArray(8 * 1024)
        process.inputStream.use { input ->
            while (input.read(buffer) >= 0) { /* drain */ }
        }
        if (!process.waitFor(30, TimeUnit.MINUTES)) {
            process.destroy()
            return false
        }
        return process.exitValue() == 0
    }

    private suspend fun transcodeVideo(
        context: Context,
        uri: Uri,
        profile: VideoCompressionProfile = VideoUploadPolicy.PROFILE_MANUAL,
        durationSeconds: Long = 0L,
    ): File? {
        val out = File(context.cacheDir, "tbone_video_comp_${System.currentTimeMillis()}.mp4")
        val presentation = Presentation.createForHeight(profile.maxHeight)
        val effects = Effects(emptyList(), listOf(presentation))
        val edited = EditedMediaItem.Builder(MediaItem.fromUri(uri))
            .setEffects(effects)
            .setRemoveAudio(false)
            .build()
        val sequence = EditedMediaItemSequence(edited)
        val composition = Composition.Builder(sequence).build()

        // A bitrate derived from the byte budget is what makes a 50 MB cap a
        // promise rather than a hope: the encoder is told how many bits per
        // second it may spend, instead of Media3's default guess.
        val targetBitrate = profile.targetBitrateKbps(durationSeconds) * 1000
        val defaultEncoderFactory = DefaultEncoderFactory.Builder(context)
            .setRequestedVideoEncoderSettings(
                VideoEncoderSettings.Builder()
                    .setBitrate(targetBitrate)
                    .build(),
            )
            .build()
        val encoderFactory = object : Codec.EncoderFactory {
            override fun createForVideoEncoding(inputFormat: Format): Codec =
                defaultEncoderFactory.createForVideoEncoding(inputFormat)

            override fun createForAudioEncoding(inputFormat: Format): Codec =
                defaultEncoderFactory.createForAudioEncoding(
                    inputFormat.buildUpon().setAverageBitrate(VideoUploadPolicy.AUDIO_KBPS * 1000).build(),
                )

            override fun audioNeedsEncoding(): Boolean = true

            override fun videoNeedsEncoding(): Boolean = true
        }

        return suspendCancellableCoroutine { cont ->
            val transformer = Transformer.Builder(context)
                .setVideoMimeType(androidx.media3.common.MimeTypes.VIDEO_H264)
                .setAudioMimeType(androidx.media3.common.MimeTypes.AUDIO_AAC)
                .setEncoderFactory(encoderFactory)
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        if (cont.isActive) cont.resume(out) else out.delete()
                    }

                    override fun onError(
                        composition: Composition,
                        exportResult: ExportResult,
                        exportException: ExportException,
                    ) {
                        Timber.w(exportException, "video transcode failed")
                        out.delete()
                        if (cont.isActive) cont.resumeWithException(exportException)
                    }
                })
                .build()
            runCatching {
                transformer.start(composition, out.absolutePath)
            }.onFailure {
                out.delete()
                if (cont.isActive) cont.resumeWithException(it)
            }
            cont.invokeOnCancellation {
                transformer.cancel()
                out.delete()
            }
        }
    }

    /**
     * Prepares a bridged video: 360p, and a **hard 50 MB** ceiling on the bytes
     * that actually get uploaded.
     *
     * Bridges run unattended on a schedule, so unlike a hand-picked upload there
     * is nobody to answer "this file is too big?". The pipeline therefore always
     * tries to produce something legal:
     *  1. re-encode at 360p with a bitrate derived from the 50 MB budget;
     *  2. if that is still over budget, re-encode again at a lower bitrate;
     *  3. if the source is already small and short enough, ship it untouched.
     *
     * Returns `null` only when nothing usable could be produced — the caller then
     * skips the video and still publishes the post's text.
     *
     * @param durationSeconds source length, used to size the bitrate. Pass 0 when
     *   unknown; the profile's fallback bitrate is used instead.
     */
    suspend fun prepareBridgedVideo(
        context: Context,
        uri: Uri,
        durationSeconds: Long = 0L,
        profile: VideoCompressionProfile = VideoUploadPolicy.PROFILE_BRIDGE,
    ): PreparedMedia? = withContext(Dispatchers.IO) {
        val sourceSize = sourceSizeOf(context, uri)
        val (sourceMime, sourceExtension) = videoSourceType(context, uri)
        val sourceHeight = videoHeightOf(context, uri)
        val effectiveDuration = durationSeconds.takeIf { it > 0L }
            ?: videoDurationSecondsOf(context, uri)

        // Re-encoding drops the source's EXIF/metadata and is required whenever
        // the clip is tall or too large. A small, already-360p file is uploaded
        // as-is — re-encoding it would only add generation loss.
        val needsWork = needsBridgeTranscode(sourceHeight, sourceSize, profile)
        if (!needsWork) {
            val copy = copyVideoToCache(context, uri, sourceExtension) ?: return@withContext null
            return@withContext PreparedMedia(copy, sourceMime, sourceExtension)
        }

        var best: File? = null
        val bitrateLadder = buildList {
            add(profile.targetBitrateKbps(effectiveDuration))
            add(profile.targetBitrateKbps(effectiveDuration) / 2)
            add(VideoUploadPolicy.MIN_VIDEO_KBPS)
        }.distinct()
        for (kbps in bitrateLadder) {
            val encoded = try {
                transcodeVideoWithBitrate(context, uri, profile, effectiveDuration, kbps)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Timber.w(error, "bridged video transcode failed at %d kbps", kbps)
                null
            } ?: continue
            if (encoded.length() > 0L && (best == null || encoded.length() < best!!.length())) {
                best?.delete()
                best = encoded
            } else {
                encoded.delete()
            }
            if (best != null && best!!.length() <= profile.maxBytes) break
        }

        val winner = best
        if (winner != null && winner.length() <= profile.maxBytes) {
            return@withContext PreparedMedia(winner, VIDEO_MIME, VIDEO_EXT)
        }
        winner?.delete()

        // Nothing fit. A source that is already small enough is still better
        // than no video at all.
        if (sourceSize in 1..profile.maxBytes) {
            val copy = copyVideoToCache(context, uri, sourceExtension) ?: return@withContext null
            if (copy.length() <= profile.maxBytes) return@withContext PreparedMedia(copy, sourceMime, sourceExtension)
            copy.delete()
        }
        Timber.w(
            "bridged video exceeds the %d MB budget after compression; skipping it",
            profile.maxMegabytes,
        )
        null
    }

    /** True when a bridged source must be re-encoded before it can be uploaded. */
    private fun needsBridgeTranscode(
        sourceHeight: Int,
        sourceSize: Long,
        profile: VideoCompressionProfile,
    ): Boolean = sourceHeight <= 0 ||
        sourceHeight > profile.maxHeight ||
        sourceSize <= 0L ||
        sourceSize > profile.maxBytes

    /** [transcodeVideo] with an explicit video bitrate, used by the bridge budget ladder. */
    private suspend fun transcodeVideoWithBitrate(
        context: Context,
        uri: Uri,
        profile: VideoCompressionProfile,
        durationSeconds: Long,
        videoBitrateKbps: Int,
    ): File? {
        val out = File(context.cacheDir, "tbone_bridge_video_${System.currentTimeMillis()}.mp4")
        val effects = Effects(emptyList(), listOf(Presentation.createForHeight(profile.maxHeight)))
        val edited = EditedMediaItem.Builder(MediaItem.fromUri(uri))
            .setEffects(effects)
            .setRemoveAudio(false)
            .build()
        val composition = Composition.Builder(EditedMediaItemSequence(edited)).build()

        val defaultEncoderFactory = DefaultEncoderFactory.Builder(context)
            .setRequestedVideoEncoderSettings(
                VideoEncoderSettings.Builder().setBitrate(videoBitrateKbps * 1000).build(),
            )
            .build()
        val encoderFactory = object : Codec.EncoderFactory {
            override fun createForVideoEncoding(inputFormat: Format): Codec =
                defaultEncoderFactory.createForVideoEncoding(inputFormat)

            // Media3 1.4 has no AudioEncoderSettings; the bitrate is set on the
            // requested audio Format instead.
            override fun createForAudioEncoding(inputFormat: Format): Codec =
                defaultEncoderFactory.createForAudioEncoding(
                    inputFormat.buildUpon()
                        .setAverageBitrate(VideoUploadPolicy.AUDIO_KBPS * 1000)
                        .build(),
                )

            override fun audioNeedsEncoding(): Boolean = true

            override fun videoNeedsEncoding(): Boolean = true
        }

        return suspendCancellableCoroutine { cont ->
            val transformer = Transformer.Builder(context)
                .setVideoMimeType(androidx.media3.common.MimeTypes.VIDEO_H264)
                .setAudioMimeType(androidx.media3.common.MimeTypes.AUDIO_AAC)
                .setEncoderFactory(encoderFactory)
                .addListener(
                    object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            if (cont.isActive) cont.resume(out) else out.delete()
                        }

                        override fun onError(
                            composition: Composition,
                            exportResult: ExportResult,
                            exportException: ExportException,
                        ) {
                            out.delete()
                            if (cont.isActive) cont.resumeWithException(exportException)
                        }
                    },
                )
                .build()
            runCatching { transformer.start(composition, out.absolutePath) }
                .onFailure {
                    out.delete()
                    if (cont.isActive) cont.resumeWithException(it)
                }
            cont.invokeOnCancellation {
                transformer.cancel()
                out.delete()
            }
        }
    }

    /** Duration of a local video in whole seconds, or 0 when it cannot be read. */
    private fun videoDurationSecondsOf(context: Context, uri: Uri): Long = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            if (uri.scheme == "file") {
                uri.path?.let { retriever.setDataSource(it) }
            } else {
                retriever.setDataSource(context, uri)
            }
            (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L) / 1000L
        } finally {
            runCatching { retriever.release() }
        }
    }.getOrDefault(0L)

    private fun readExifOrientation(context: Context, uri: Uri): Int = runCatching {
        context.contentResolver.openInputStream(uri)?.use { stream ->
            ExifInterface(stream).getAttributeInt(
                ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL,
            )
        } ?: ExifInterface.ORIENTATION_NORMAL
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

    private fun applyOrientation(bmp: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.postRotate(90f); matrix.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.postRotate(-90f); matrix.postScale(-1f, 1f) }
            else -> return bmp
        }
        val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, true)
        if (rotated != bmp) bmp.recycle()
        return rotated
    }
}
