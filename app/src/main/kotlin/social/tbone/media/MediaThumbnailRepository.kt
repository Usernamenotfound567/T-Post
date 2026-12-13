package social.tbone.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.util.LruCache
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import social.tbone.db.BlossomBlobEntity
import social.tbone.di.ImageClientProvider
import timber.log.Timber
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Gallery thumbnails for the MEDIA tab, generated locally from the remote
 * Blossom bytes:
 *
 *  - **images** — decoded with heavy subsampling and re-encoded as a tiny
 *    JPEG (≤ [IMAGE_THUMB_DIM] px, quality [IMAGE_THUMB_QUALITY]) so a grid
 *    cell costs a few KB of memory and no repeated full-image downloads;
 *  - **videos** — the **first frame**, pulled with [MediaMetadataRetriever]
 *    from a bounded temporary download, re-encoded to the same tiny size. Only
 *    the first [VIDEO_PROBE_BYTES] of the file are fetched to begin with —
 *    enough for most MP4s — and the whole file is fetched only when the
 *    player index lives at the end.
 *
 * Everything is keyed by the blob's SHA-256 (content-addressed, so a copy in
 * another folder reuses the same thumbnail) and cached on disk under
 * `cacheDir/media-thumbs` — which the duress wipe already clears — plus a
 * small in-memory LRU.
 *
 * All network and decode work runs on [Dispatchers.IO]: this used to run on
 * the caller's (main) thread, where Android refuses network access, so every
 * thumbnail failed before it started and video tiles sat on a spinner forever.
 * Downloads use a client with real timeouts, at most
 * [MAX_CONCURRENT_GENERATIONS] run at once, and generation is single-flight
 * per blob, so scrolling a grid never stacks duplicate downloads.
 *
 * Data-use guardrails: downloads are capped ([MAX_IMAGE_BYTES],
 * [MAX_VIDEO_BYTES]); anything larger keeps the file glyph instead of burning
 * mobile data for a 160 px picture.
 */
@Singleton
class MediaThumbnailRepository @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    private val thumbsDir: File = File(context.cacheDir, "media-thumbs").apply { mkdirs() }
    private val tmpDir: File = File(context.cacheDir, "media-thumb-tmp").apply { mkdirs() }

    private val memCache = object : LruCache<String, File>(96) {
        override fun sizeOf(key: String, value: File): Int = 1
    }

    private val mutexes = ConcurrentHashMap<String, Mutex>()

    /** Bounds how many thumbnails download and decode at the same time. */
    private val generationSlots = Semaphore(MAX_CONCURRENT_GENERATIONS)

    /** Cached derived client; rebuilt whenever the shared media client changes (Tor toggle). */
    @Volatile private var derivedFrom: OkHttpClient? = null
    @Volatile private var derived: OkHttpClient? = null

    /** True for the categories this repository can thumbnail (image + video). */
    fun isThumbSource(mime: String?, name: String?): Boolean =
        when (FileKinds.categoryOf(mime, name)) {
            FileCategory.IMAGE -> FileKinds.isThumbnailable(mime, name)
            FileCategory.VIDEO -> true
            else -> false
        }

    /** The cached thumbnail file, or null when not generated (yet). */
    fun cachedThumbnail(blob: BlossomBlobEntity): File? {
        val key = cacheKey(blob)
        memCache.get(key)?.takeIf { it.exists() && it.length() > 0 }?.let { return it }
        val onDisk = thumbFile(key)
        return if (onDisk.exists() && onDisk.length() > 0) {
            memCache.put(key, onDisk)
            onDisk
        } else {
            null
        }
    }

    /**
     * Returns the thumbnail for [blob], generating (and disk-caching) it on
     * first use. Null when the category cannot be thumbnailed, the download is
     * too large/offline, or the bytes cannot be decoded — callers fall back to
     * the file glyph.
     *
     * Never throws for a failed thumbnail and never blocks the caller's
     * thread on network or decoding work.
     */
    suspend fun getOrGenerate(blob: BlossomBlobEntity): File? {
        if (!isThumbSource(blob.mime, blob.name)) return null
        val key = cacheKey(blob)
        cachedThumbnail(blob)?.let { return it }
        val mutex = mutexes.getOrPut(key) { Mutex() }
        return mutex.withLock {
            cachedThumbnail(blob)?.let { return@withLock it }
            generationSlots.withPermit {
                withContext(Dispatchers.IO) {
                    runCatching {
                        when (FileKinds.categoryOf(blob.mime, blob.name)) {
                            FileCategory.IMAGE -> generateImageThumbnail(blob, key)
                            FileCategory.VIDEO -> generateVideoThumbnail(blob, key)
                            else -> null
                        }
                    }.onFailure {
                        Timber.w(it, "media-thumbs: thumbnail generation failed for %s", blob.name)
                    }.getOrNull()
                }
            }?.also { memCache.put(key, it) }
        }
    }

    // ── Generation ───────────────────────────────────────────────────────────

    private fun generateImageThumbnail(blob: BlossomBlobEntity, key: String): File? {
        val stage = File(tmpDir, "$key.img")
        try {
            if (fetch(blob.url, stage, MAX_IMAGE_BYTES, headBytes = null) == Fetch.FAILED) return null
            // Bounds first, then subsample so even a 50 MP photo decodes to
            // roughly thumbnail size in one pass.
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(stage.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (maxOf(bounds.outWidth / (sample * 2), bounds.outHeight / (sample * 2)) >= IMAGE_THUMB_DIM) {
                sample *= 2
            }
            val decoded = BitmapFactory.decodeFile(
                stage.absolutePath,
                BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                },
            ) ?: return null
            val thumb = scaleToFit(decoded, IMAGE_THUMB_DIM)
            decoded.recycle()
            return writeJpegAtomic(thumb, thumbFile(key), IMAGE_THUMB_QUALITY).also { thumb.recycle() }
        } finally {
            stage.delete()
        }
    }

    /**
     * First frame of a video. The cheap path fetches only the head of the
     * file; when that partial file has no playable index (the `moov` atom is
     * at the end of many MP4s) the full file — still capped at
     * [MAX_VIDEO_BYTES] — is fetched and read instead.
     */
    private fun generateVideoThumbnail(blob: BlossomBlobEntity, key: String): File? {
        val stage = File(tmpDir, "$key.vid")
        try {
            var fetched = fetch(blob.url, stage, MAX_VIDEO_BYTES, headBytes = VIDEO_PROBE_BYTES)
            // A server that rejects the byte range (416) still serves the file.
            if (fetched == Fetch.FAILED) {
                fetched = fetch(blob.url, stage, MAX_VIDEO_BYTES, headBytes = null)
            }
            if (fetched == Fetch.FAILED) return null

            extractVideoFrame(stage)?.let { frame ->
                return writeJpegAtomic(scaleToFit(frame, VIDEO_THUMB_DIM), thumbFile(key), VIDEO_THUMB_QUALITY)
                    .also { frame.recycle() }
            }

            if (fetched == Fetch.PARTIAL) {
                stage.delete()
                if (fetch(blob.url, stage, MAX_VIDEO_BYTES, headBytes = null) == Fetch.FAILED) return null
                extractVideoFrame(stage)?.let { frame ->
                    return writeJpegAtomic(scaleToFit(frame, VIDEO_THUMB_DIM), thumbFile(key), VIDEO_THUMB_QUALITY)
                        .also { frame.recycle() }
                }
            }
            return null
        } finally {
            stage.delete()
        }
    }

    /**
     * The first frame of [file], or null when it cannot be read (a truncated
     * file without its index, or a codec this device cannot decode). Both the
     * retriever and the caller own nothing after this returns.
     */
    private fun extractVideoFrame(file: File): Bitmap? = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } finally {
            runCatching { retriever.release() }
        }
    }.getOrNull()

    private fun scaleToFit(source: Bitmap, maxDim: Int): Bitmap {
        val longest = maxOf(source.width, source.height)
        if (longest <= maxDim) return source.copy(Bitmap.Config.ARGB_8888, false) ?: source
        val ratio = maxDim.toFloat() / longest
        val w = (source.width * ratio).toInt().coerceAtLeast(1)
        val h = (source.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(source, w, h, true)
    }

    /** Writes to `<target>.tmp` then renames, so readers never see partial files. */
    private fun writeJpegAtomic(bitmap: Bitmap, target: File, quality: Int): File? {
        val tmp = File(thumbsDir, "${target.name}.tmp")
        val written = runCatching {
            tmp.outputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
                out.flush()
            }
            tmp.exists() && tmp.length() > 0
        }.getOrDefault(false)
        if (!written) {
            tmp.delete()
            return null
        }
        if (target.exists()) target.delete()
        return if (tmp.renameTo(target)) target else runCatching { tmp.delete() }.let { null }
    }

    private enum class Fetch { FULL, PARTIAL, FAILED }

    /**
     * Streams [url] to [dest] via the app's shared (Tor-aware) client, refusing
     * to store more than [maxBytes]. With [headBytes] set only the first bytes
     * of the file are requested; the result says whether the server honoured
     * that. [Fetch.FAILED] when unreachable, too large, timed out or empty.
     */
    private fun fetch(url: String, dest: File, maxBytes: Long, headBytes: Long?): Fetch = runCatching {
        if (url.isBlank()) return@runCatching Fetch.FAILED
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .apply { if (headBytes != null) header("Range", "bytes=0-${headBytes - 1}") }
            .get()
            .build()
        thumbClient().newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@runCatching Fetch.FAILED
            val body = response.body ?: return@runCatching Fetch.FAILED
            val partial = response.code == 206
            // A partial body has no useful declared length; the byte cap below still applies.
            if (!partial && body.contentLength() > maxBytes) return@runCatching Fetch.FAILED
            var total = 0L
            var overLimit = false
            dest.outputStream().use { out ->
                body.byteStream().use { input ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n == -1) break
                        total += n
                        if (total > maxBytes) {
                            overLimit = true
                            break
                        }
                        out.write(buf, 0, n)
                    }
                }
            }
            when {
                overLimit || total <= 0L -> Fetch.FAILED
                partial -> Fetch.PARTIAL
                else -> Fetch.FULL
            }
        }
    }.getOrElse {
        Timber.w(it, "media-thumbs: download failed for %s", url.take(80))
        Fetch.FAILED
    }.also { if (it == Fetch.FAILED) dest.delete() }

    /**
     * The shared media client is built for WebSockets and never times out on
     * a read; a server that accepts a connection and then stalls would keep a
     * tile spinning forever. This copy keeps the same proxy (so Tor still
     * applies) but gives every thumbnail download a deadline.
     */
    private fun thumbClient(): OkHttpClient {
        val base = ImageClientProvider.client
        derived?.let { if (derivedFrom === base) return it }
        val built = base.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .callTimeout(90, TimeUnit.SECONDS)
            .build()
        derived = built
        derivedFrom = base
        return built
    }

    // ── Cache plumbing ───────────────────────────────────────────────────────

    private fun cacheKey(blob: BlossomBlobEntity): String =
        blob.sha256.takeIf { it.isNotBlank() } ?: "url-${blob.url.hashCode()}"

    private fun thumbFile(key: String): File = File(thumbsDir, "$key.jpg")

    private companion object {
        /** Longest edge of a generated thumbnail, in pixels. */
        const val IMAGE_THUMB_DIM = 160
        const val VIDEO_THUMB_DIM = 192

        /** Ultra-compressed on purpose: "tiny, see what it is". */
        const val IMAGE_THUMB_QUALITY = 30
        const val VIDEO_THUMB_QUALITY = 38

        /** Data-use caps — above these the glyph fallback wins. */
        const val MAX_IMAGE_BYTES = 30L * 1024L * 1024L
        const val MAX_VIDEO_BYTES = 25L * 1024L * 1024L

        /** How much of a video is fetched before resorting to the whole file. */
        const val VIDEO_PROBE_BYTES = 3L * 1024L * 1024L

        /** Thumbnails downloading/decoding at the same time. */
        const val MAX_CONCURRENT_GENERATIONS = 3

        const val USER_AGENT = "T-Post (media thumbnails)"
    }
}
