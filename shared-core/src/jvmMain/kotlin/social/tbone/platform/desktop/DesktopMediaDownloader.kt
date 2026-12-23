package social.tbone.platform.desktop

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.OkHttpClient
import okhttp3.Request
import social.tbone.logging.TLog
import social.tbone.media.LinkedMediaCommandBuilder
import social.tbone.media.LinkedMediaDownloadRequest
import social.tbone.media.LinkedMediaDownloadStage
import social.tbone.media.LinkedMediaInfo
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.URI
import java.util.UUID
import java.util.concurrent.TimeUnit

@Serializable
data class DesktopDownloaderAvailability(
    val ytDlpPath: String? = null,
    val ffmpegPath: String? = null,
    val ytDlpVersion: String? = null,
) {
    val hasYtDlp: Boolean get() = !ytDlpPath.isNullOrBlank()
    val hasFfmpeg: Boolean get() = !ffmpegPath.isNullOrBlank()
    val installHint: String
        get() = "Install yt-dlp & ffmpeg for 1,750+ sites: " +
            "Debian/Ubuntu: sudo apt install yt-dlp ffmpeg | " +
            "Fedora: sudo dnf install yt-dlp ffmpeg | " +
            "Alpine: apk add yt-dlp ffmpeg"
}

data class DesktopDownloadedFile(
    val file: File,
    val displayName: String,
    val mime: String,
    val extension: String,
    val workDir: File,
)

/**
 * Pure-JVM linked-media downloader for Linux Desktop and pure-musl Alpine Linux.
 *
 * Uses system `yt-dlp` + `ffmpeg` (same architecture as DBase Downloader on
 * Linux) for 1,750+ sites (YouTube, X/Twitter, TikTok, Instagram, Reddit,
 * SoundCloud, Vimeo, Twitch, etc.), and falls back to direct Tor-aware HTTP
 * downloads when the URL points straight to a media file.
 */
class DesktopMediaDownloader(
    private val cacheRootDir: File,
) {
    private val progressRegex = Regex("""\[download\]\s+(\d+(?:\.\d+)?)%.*?(?:ETA\s+([0-9:]+))?""")
    private val directMediaExts = setOf(
        "mp4", "webm", "mkv", "mov", "m4v",
        "mp3", "m4a", "opus", "ogg", "wav", "flac", "aac",
        "jpg", "jpeg", "png", "gif", "webp", "avif",
    )

    fun detectTools(): DesktopDownloaderAvailability {
        val ytDlp = findExecutable(System.getenv("TPOST_YTDLP_BIN"), "yt-dlp", "yt-dlp_linux")
        // Resolution order: explicit override, then "ffmpeg from yt-dlp" (next to
        // the installed yt-dlp), then any local ffmpeg on PATH.
        val ffmpeg = System.getenv("TPOST_FFMPEG_BIN")?.takeIf { it.isNotBlank() }?.let { findExecutable(it, "ffmpeg") }
            ?: ytDlp?.let { findAdjacentFfmpeg(it) }
            ?: findExecutable(null, "ffmpeg")
        val version = ytDlp?.let { bin ->
            runCatching {
                val p = ProcessBuilder(bin, "--version").redirectErrorStream(true).start()
                val out = p.inputStream.bufferedReader().readText().trim().lineSequence().firstOrNull()
                if (p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0) out else null
            }.getOrNull()
        }
        // Codec verification: distro "ffmpeg-free" builds lack libx264; check
        // whichever binary we picked so the log/banner can say so up front.
        val hasLibx264 = ffmpeg?.let(::ffmpegHasLibx264)
        if (ffmpeg != null && hasLibx264 == false) {
            TLog.w("downloader: ffmpeg %s lacks libx264 (ffmpeg-free build?); downloads work, but transcoding needs a libx264-capable build", ffmpeg)
        }
        TLog.i("downloader: tools detected yt-dlp=%s ffmpeg=%s ffmpegLibx264=%s version=%s", ytDlp, ffmpeg, hasLibx264, version)
        return DesktopDownloaderAvailability(ytDlpPath = ytDlp, ffmpegPath = ffmpeg, ytDlpVersion = version)
    }

    /** ffmpeg sitting next to the installed yt-dlp (pipx/venv layouts), if present. */
    private fun findAdjacentFfmpeg(ytDlp: String): String? {
        val f = File(File(ytDlp).parentFile, "ffmpeg")
        return if (f.isFile && f.canExecute()) f.absolutePath else null
    }

    private fun ffmpegHasLibx264(binary: String): Boolean = runCatching {
        val p = ProcessBuilder(binary, "-hide_banner", "-encoders").redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0 && out.contains("libx264")
    }.getOrDefault(false)

    suspend fun probe(
        rawUrl: String,
        proxyUrl: String? = null,
    ): LinkedMediaInfo = withContext(Dispatchers.IO) {
        val url = LinkedMediaCommandBuilder.extractFirstUrl(rawUrl)
            ?: throw IllegalArgumentException("Enter a valid http(s) media URL")

        val tools = detectTools()
        if (!tools.hasYtDlp) {
            if (isDirectMediaUrl(url)) {
                val name = URI(url).path.substringAfterLast('/').ifBlank { "media" }
                return@withContext LinkedMediaInfo(
                    url = url,
                    title = name.substringBeforeLast('.').ifBlank { name },
                    providerName = LinkedMediaCommandBuilder.friendlyProviderName(null, url),
                    webpageUrl = url,
                )
            }
            throw IllegalStateException("yt-dlp not found on PATH. ${tools.installHint}")
        }

        val cmd = mutableListOf(
            tools.ytDlpPath!!,
            "--dump-single-json",
            "--no-playlist",
            "--no-warnings",
            "--skip-download",
        )
        if (!proxyUrl.isNullOrBlank()) {
            cmd += listOf("--proxy", proxyUrl)
        }
        cmd += url

        val proc = ProcessBuilder(cmd).start()
        val stdout = StringBuilder()
        val stderr = StringBuilder()
        val errThread = Thread {
            proc.errorStream.bufferedReader().useLines { lines -> lines.forEach { stderr.appendLine(it) } }
        }.apply { isDaemon = true; start() }

        proc.inputStream.bufferedReader().useLines { lines -> lines.forEach { stdout.appendLine(it) } }
        val finished = proc.waitFor(90, TimeUnit.SECONDS)
        errThread.join(2000)

        if (!finished) {
            proc.destroyForcibly()
            throw IllegalStateException("Timed out while fetching media info")
        }
        if (proc.exitValue() != 0 || stdout.isBlank()) {
            val detail = stderr.toString().trim().lines().lastOrNull { it.isNotBlank() } ?: "yt-dlp failed"
            throw IllegalStateException(detail)
        }
        LinkedMediaCommandBuilder.parseYtDlpDumpJson(stdout.toString(), url)
    }

    suspend fun download(
        request: LinkedMediaDownloadRequest,
        httpClient: OkHttpClient,
        proxyUrl: String? = null,
        onStage: (LinkedMediaDownloadStage) -> Unit = {},
    ): DesktopDownloadedFile = withContext(Dispatchers.IO) {
        val cleanUrl = LinkedMediaCommandBuilder.extractFirstUrl(request.url)
            ?: throw IllegalArgumentException("Enter a valid http(s) media URL")
        val normalizedReq = request.copy(url = cleanUrl)

        TLog.i("downloader: download start url=%s mediaType=%s videoQuality=%s audioQuality=%s", cleanUrl, request.mediaType, request.videoQuality.label, request.audioQuality.label)
        val workDir = File(File(cacheRootDir, "linked-downloads"), UUID.randomUUID().toString()).apply { mkdirs() }
        val tools = detectTools()
        TLog.i("downloader: workDir=%s yt-dlp=%s ffmpeg=%s", workDir.path, tools.ytDlpPath, tools.ffmpegPath)

        if (!tools.hasYtDlp) {
            TLog.w("downloader: no yt-dlp found; direct-media fallback=%s", isDirectMediaUrl(cleanUrl))
            if (isDirectMediaUrl(cleanUrl)) {
                return@withContext downloadDirectHttp(cleanUrl, normalizedReq, workDir, httpClient, onStage)
            }
            workDir.deleteRecursively()
            throw IllegalStateException("yt-dlp not found on PATH. ${tools.installHint}")
        }

        val template = File(workDir, "%(title).100B.%(ext)s").absolutePath
        val args = LinkedMediaCommandBuilder.buildCliArgs(
            request = normalizedReq,
            outputTemplate = template,
            proxyUrl = proxyUrl,
            ffmpegLocation = tools.ffmpegPath,
        )
        val cmd = listOf(tools.ytDlpPath!!) + args
        onStage(LinkedMediaDownloadStage.Downloading(0f, -1L, "Starting yt-dlp…"))

        val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
        var lastLine = ""
        BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isNotBlank()) lastLine = line.trim()
                val m = progressRegex.find(line)
                if (m != null) {
                    val pct = m.groupValues[1].toFloatOrNull() ?: -1f
                    val etaSec = parseEtaSeconds(m.groupValues.getOrNull(2))
                    onStage(LinkedMediaDownloadStage.Downloading(pct, etaSec, line.trim()))
                } else if (line.contains("[ExtractAudio]") || line.contains("[Merger]") || line.contains("[VideoRemuxer]")) {
                    onStage(LinkedMediaDownloadStage.Downloading(99f, 0L, "Converting / merging with FFmpeg…"))
                }
            }
        }

        val finished = proc.waitFor(20, TimeUnit.MINUTES)
        if (!finished) {
            proc.destroyForcibly()
            workDir.deleteRecursively()
            throw IllegalStateException("Download timed out")
        }
        if (proc.exitValue() != 0) {
            TLog.w("downloader: yt-dlp exited %d; last line: %s", proc.exitValue(), lastLine)
            workDir.deleteRecursively()
            throw IllegalStateException(lastLine.ifBlank { "yt-dlp exited with status ${proc.exitValue()}" })
        }

        val outputFile = workDir.listFiles()
            ?.filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") && !it.name.endsWith(".temp") }
            ?.maxByOrNull { it.length() }
            ?: run {
                workDir.deleteRecursively()
                throw IllegalStateException("yt-dlp finished but produced no output file")
            }

        TLog.i("downloader: yt-dlp finished; selected output=%s (%d bytes)", outputFile.path, outputFile.length())
        val ext = outputFile.extension.lowercase()
        val mime = LinkedMediaCommandBuilder.mimeForDownloadedFile(outputFile.name, normalizedReq)
        DesktopDownloadedFile(
            file = outputFile,
            displayName = outputFile.name,
            mime = mime,
            extension = ext,
            workDir = workDir,
        )
    }

    private fun downloadDirectHttp(
        url: String,
        request: LinkedMediaDownloadRequest,
        workDir: File,
        httpClient: OkHttpClient,
        onStage: (LinkedMediaDownloadStage) -> Unit,
    ): DesktopDownloadedFile {
        onStage(LinkedMediaDownloadStage.Downloading(0f, -1L, "Downloading direct media…"))
        val rawName = URI(url).path.substringAfterLast('/').ifBlank { "media.bin" }
        val ext = rawName.substringAfterLast('.', "").lowercase()
        val safeName = LinkedMediaCommandBuilder.sanitizeDisplayFilename(rawName.substringBeforeLast('.'), ext)
        val out = File(workDir, safeName)

        httpClient.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                workDir.deleteRecursively()
                throw IllegalStateException("Direct download failed: HTTP ${resp.code}")
            }
            val body = resp.body ?: throw IllegalStateException("Empty response body")
            val total = body.contentLength()
            var copied = 0L
            body.byteStream().use { input ->
                out.outputStream().use { output ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        copied += n
                        if (total > 0L) {
                            val pct = ((copied * 100.0) / total).toFloat().coerceIn(0f, 100f)
                            onStage(LinkedMediaDownloadStage.Downloading(pct, -1L, "Downloading ${pct.toInt()}%…"))
                        }
                    }
                }
            }
            TLog.i("downloader: direct HTTP done out=%s (%d bytes) content-type=%s", out.path, out.length(), resp.header("Content-Type"))
            val headerMime = resp.header("Content-Type")?.substringBefore(';')?.trim()
            val mime = headerMime?.takeIf { it.isNotBlank() && it != "application/octet-stream" }
                ?: LinkedMediaCommandBuilder.mimeForDownloadedFile(out.name, request)
            return DesktopDownloadedFile(
                file = out,
                displayName = out.name,
                mime = mime,
                extension = ext,
                workDir = workDir,
            )
        }
    }

    private fun isDirectMediaUrl(url: String): Boolean {
        val ext = runCatching { URI(url).path.substringAfterLast('.', "").lowercase() }.getOrDefault("")
        return ext in directMediaExts
    }

    private fun findExecutable(overridePath: String?, vararg names: String): String? {
        if (!overridePath.isNullOrBlank()) {
            val f = File(overridePath)
            if (f.isFile && f.canExecute()) return f.absolutePath
        }
        val pathDirs = System.getenv("PATH").orEmpty().split(File.pathSeparator)
            .filter { it.isNotBlank() } + listOf("/usr/local/bin", "/usr/bin", "/bin", "${System.getProperty("user.home")}/.local/bin")
        for (name in names) {
            for (dir in pathDirs) {
                val candidate = File(dir, name)
                if (candidate.isFile && candidate.canExecute()) return candidate.absolutePath
            }
        }
        return null
    }

    private fun parseEtaSeconds(eta: String?): Long {
        if (eta.isNullOrBlank()) return -1L
        val parts = eta.split(":").mapNotNull { it.toLongOrNull() }
        return when (parts.size) {
            2 -> parts[0] * 60L + parts[1]
            3 -> parts[0] * 3600L + parts[1] * 60L + parts[2]
            else -> -1L
        }
    }
}
