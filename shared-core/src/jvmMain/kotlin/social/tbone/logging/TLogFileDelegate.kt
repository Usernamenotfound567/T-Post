package social.tbone.logging

import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date

/**
 * File-backed [TLog.Delegate] for the desktop app.
 *
 * Appends timestamped lines to a log file (e.g. `~/.local/share/tpost/tpost.log`)
 * so behavior stays inspectable even when the app is launched from a GUI
 * shortcut where stderr is discarded. DEBUG lines are written too (the stderr
 * fallback drops them), and every line is mirrored to stderr by default.
 */
class TLogFileDelegate(
    private val logFile: File,
    private val mirrorToStderr: Boolean = true,
    private val maxBytes: Long = 10L * 1024 * 1024,
) : TLog.Delegate {

    private val timestampFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS")
    private val writeLock = Any()

    init {
        runCatching {
            logFile.parentFile?.mkdirs()
            // Keep unbounded growth in check: rotate once, then overwrite.
            if (logFile.length() > maxBytes) {
                logFile.renameTo(File(logFile.parentFile, logFile.name + ".1"))
            }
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
            }
            runCatching {
                logFile.parentFile?.mkdirs()
                logFile.appendText(line + System.lineSeparator())
                if (stack != null) logFile.appendText(stack)
            }
        }
        if (mirrorToStderr) System.err.println(line)
    }

    private fun stackTraceOf(t: Throwable): String {
        val sw = StringWriter()
        PrintWriter(sw).use { t.printStackTrace(it) }
        return sw.toString()
    }
}