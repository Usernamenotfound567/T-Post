package social.tbone.platform.desktop

import social.tbone.logging.TLog
import social.tbone.media.LinkedVideoQuality
import social.tbone.platform.PlatformMediaTranscoder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Run-2 two-pass H.264/AAC transcoder for downloaded videos.
 *
 * The ffmpeg binary is resolved like the downloader resolves its tools:
 * `TPOST_FFMPEG_BIN` env override first, then PATH plus the usual bin
 * directories. A candidate only counts as available when it actually lists
 * `libx264` in its encoder table, so distro builds without libx264 are
 * skipped (and the caller falls back to the original download) instead of
 * failing mid-encode.
 */
class DesktopMediaTranscoder(
    ffmpegBinary: String? = null,
) : PlatformMediaTranscoder {

    /** Explicit override, then PATH-style search (same dirs as the downloader). */
    private val candidates: List<String> = buildList {
        val seen = mutableSetOf<String>()
        fun addIfExecutable(path: String) {
            val abs = File(path).absolutePath
            if (isExecutableFile(abs) && seen.add(abs)) add(abs)
        }
        ffmpegBinary?.let(::addIfExecutable)
        System.getenv("TPOST_FFMPEG_BIN")?.takeIf { it.isNotBlank() }?.let(::addIfExecutable)
        // "ffmpeg from yt-dlp": when yt-dlp is installed, prefer an ffmpeg sitting
        // next to it (pipx/vene layouts), then fall back to any local ffmpeg.
        ytDlpDirectory()?.let { dir -> addIfExecutable(File(dir, "ffmpeg").path) }
        val pathDirs = System.getenv("PATH").orEmpty().split(File.pathSeparator)
            .filter { it.isNotBlank() } +
            listOf("/usr/local/bin", "/usr/bin", "/bin", "${System.getProperty("user.home")}/.local/bin")
        for (dir in pathDirs) addIfExecutable(File(dir, "ffmpeg").path)
    }

    /** Directory of the installed yt-dlp (env override, then PATH-style search), if any. */
    private fun ytDlpDirectory(): String? {
        val override = System.getenv("TPOST_YTDLP_BIN")
        if (!override.isNullOrBlank()) {
            val f = File(override)
            if (f.isFile && f.canExecute()) return f.parentFile?.absolutePath
        }
        val dirs = System.getenv("PATH").orEmpty().split(File.pathSeparator)
            .filter { it.isNotBlank() } +
            listOf("/usr/local/bin", "/usr/bin", "/bin", "${System.getProperty("user.home")}/.local/bin")
        for (dir in dirs) {
            for (name in listOf("yt-dlp", "yt-dlp_linux")) {
                val c = File(dir, name)
                if (c.isFile && c.canExecute()) return c.parentFile?.absolutePath
            }
        }
        return null
    }

    override fun isFfmpegAvailable(): Boolean {
        val binary = libx264Binary()
        TLog.i("transcoder: isFfmpegAvailable=%s (binary=%s) candidates=%s", binary != null, binary, candidates)
        return binary != null
    }

    override fun buildTranscodeCommand(input: File, output: File, maxHeight: Int, crf: Int): List<String> {
        val bin = libx264Binary() ?: candidates.firstOrNull() ?: "ffmpeg"
        return listOf(
            bin,
            "-y",
            "-i", input.path,
            "-vf", "scale=-2:min(ih\\,$maxHeight)",
            "-c:v", "libx264",
            "-preset", "medium",
            "-crf", crf.toString(),
            "-c:a", "aac",
            "-b:a", "128k",
            "-movflags", "+faststart",
            "-map_metadata", "-1",
            output.path,
        )
    }

    // ── Run-2 two-pass transcode (High/Mid/Low tiers) ────────────────────────

    /**
     * Pass 1 of the two-pass encode: analysis only (null muxer). Audio is
     * encoded here too so the encoder stats match pass 2 exactly; both passes
     * must share the same [passLogBase].
     */
    fun buildRun2Pass1Command(binary: String, input: File, quality: LinkedVideoQuality, passLogBase: String): List<String> = listOf(
        binary,
        "-hide_banner", "-y",
        "-i", input.path,
        "-vf", "scale=-2:floor(min(${quality.maxHeight}\\,ih)/2)*2",
        "-c:v", "libx264",
        "-preset", quality.preset,
        "-b:v", "${quality.videoKbps}k",
        "-pass", "1",
        "-passlogfile", passLogBase,
        "-c:a", "aac",
        "-b:a", "${quality.audioKbps}k",
        "-f", "null", "-",
    )

    /**
     * Pass 2 of the two-pass encode: the real MP4. Same bitrates/preset and
     * passlogfile as pass 1, metadata and chapters stripped, faststart.
     */
    fun buildRun2Pass2Command(
        binary: String,
        input: File,
        output: File,
        quality: LinkedVideoQuality,
        passLogBase: String,
    ): List<String> = listOf(
        binary,
        "-hide_banner", "-y",
        "-i", input.path,
        "-vf", "scale=-2:floor(min(${quality.maxHeight}\\,ih)/2)*2",
        "-c:v", "libx264",
        "-preset", quality.preset,
        "-b:v", "${quality.videoKbps}k",
        "-pass", "2",
        "-passlogfile", passLogBase,
        "-c:a", "aac",
        "-b:a", "${quality.audioKbps}k",
        "-map_metadata", "-1",
        "-map_chapters", "-1",
        "-movflags", "+faststart",
        output.path,
    )

    /**
     * Runs both passes and returns true only when the output file exists and
     * is non-empty. Any failure (no libx264-capable ffmpeg, encoder problems,
     * timeout) returns false so callers can fall back to the original download.
     */
    fun transcodeTwoPass(input: File, output: File, quality: LinkedVideoQuality, workDir: File): Boolean {
        TLog.i(
            "transcoder: two-pass start input=%s (%d bytes) quality=%s preset=%s videoKbps=%d audioKbps=%d maxHeight=%d",
            input.path, input.length(), quality.label, quality.preset, quality.videoKbps, quality.audioKbps, quality.maxHeight,
        )
        val binary = libx264Binary()
        if (binary == null) {
            TLog.w("transcoder: no ffmpeg with libx264 found; candidates=%s; skipping transcode", candidates)
            return false
        }
        TLog.i("transcoder: using ffmpeg binary=%s", binary)
        val passLogBase = File(workDir, "ff2pass").absolutePath

        val pass1Cmd = buildRun2Pass1Command(binary, input, quality, passLogBase)
        TLog.i("transcoder: pass1 cmd: %s", pass1Cmd.joinToString(" "))
        val pass1 = runFfmpeg(pass1Cmd, "pass1")
        if (!pass1.ok) {
            TLog.w("transcoder: pass1 failed exit=%d tail=%s", pass1.exitCode, pass1.tail.takeLast(2000))
            return false
        }
        TLog.i("transcoder: pass1 ok (%d ms)", pass1.elapsedMs)

        val pass2Cmd = buildRun2Pass2Command(binary, input, output, quality, passLogBase)
        TLog.i("transcoder: pass2 cmd: %s", pass2Cmd.joinToString(" "))
        val pass2 = runFfmpeg(pass2Cmd, "pass2")
        if (!pass2.ok) {
            TLog.w("transcoder: pass2 failed exit=%d tail=%s", pass2.exitCode, pass2.tail.takeLast(2000))
            return false
        }
        TLog.i("transcoder: pass2 ok (%d ms)", pass2.elapsedMs)

        if (!output.exists() || output.length() == 0L) {
            TLog.w("transcoder: output missing/empty after pass2: %s", output.path)
            return false
        }
        TLog.i("transcoder: two-pass done output=%s (%d bytes)", output.path, output.length())
        return true
    }

    /** Result of one ffmpeg invocation: success flag, exit code, captured output. */
    private data class FfmpegRun(val ok: Boolean, val exitCode: Int, val tail: String, val elapsedMs: Long)

    /** First candidate binary whose encoder table lists libx264, else null. */
    private fun libx264Binary(): String? {
        for (candidate in candidates) {
            val has = hasLibx264(candidate)
            TLog.i("transcoder: codec check %s libx264=%s", candidate, has)
            if (has) return candidate
        }
        TLog.w(
            "transcoder: no libx264-capable ffmpeg found (candidates=%s). " +
                "Distro ffmpeg-free builds lack the codec — install a libx264 build " +
                "(e.g. static ffmpeg in ~/.local/bin) or one next to yt-dlp; uploading original instead",
            candidates,
        )
        return null
    }

    private fun hasLibx264(binary: String): Boolean = runCatching {
        val proc = ProcessBuilder(binary, "-hide_banner", "-encoders").redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().readText()
        proc.waitFor(10, TimeUnit.SECONDS) && proc.exitValue() == 0 && out.contains("libx264")
    }.getOrDefault(false)

    /** Runs one ffmpeg invocation, capturing merged output (tail-kept) for diagnostics. */
    private fun runFfmpeg(args: List<String>, label: String): FfmpegRun {
        val start = System.nanoTime()
        return try {
            val proc = ProcessBuilder(args).redirectErrorStream(true).start()
            val sb = StringBuilder()
            proc.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    sb.append(line).append('\n')
                    // Keep a moving tail so long progress output cannot bloat memory.
                    if (sb.length > 262_144) sb.delete(0, sb.length - 131_072)
                }
            }
            val finished = proc.waitFor(30, TimeUnit.MINUTES)
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            if (!finished) {
                proc.destroyForcibly()
                FfmpegRun(false, -1, "timeout after 30 min", elapsedMs)
            } else {
                val code = proc.exitValue()
                FfmpegRun(code == 0, code, sb.toString(), elapsedMs)
            }
        } catch (t: Throwable) {
            TLog.e(t, "transcoder: %s run failed to start: %s", label, args.joinToString(" "))
            FfmpegRun(false, -1, "exception: ${t.message}", (System.nanoTime() - start) / 1_000_000)
        }
    }

    private fun isExecutableFile(path: String): Boolean {
        val f = File(path)
        return f.isFile && f.canExecute()
    }
}