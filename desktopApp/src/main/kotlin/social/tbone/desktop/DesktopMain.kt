package social.tbone.desktop

import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import social.tbone.logging.TLogFileDelegate
import social.tbone.logging.TLog
import social.tbone.platform.desktop.DesktopStoragePaths
import java.io.File

fun main(args: Array<String>) {
    // File logging first so everything below (and the whole app lifetime) is
    // recorded under the app's data directory — GUI launches discard stderr.
    // Same XDG/macOS/Windows resolution as the key vault, so the log sits next
    // to vault.enc rather than a Linux-only hardcoded path.
    val dataDir = File(DesktopStoragePaths().dataDir)
    val logFile = File(dataDir, "tpost.log")
    TLog.delegate = TLogFileDelegate(logFile, keyDir = dataDir)
    TLog.i(
        "desktop: T-Post starting — log file: %s (java %s, %s %s)",
        logFile.absolutePath,
        System.getProperty("java.version"),
        System.getProperty("os.name"),
        System.getProperty("os.arch"),
    )

    val version = DesktopAppController::class.java.`package`?.implementationVersion ?: "0.8.19"
    TLog.i("desktop: version=%s args=%s", version, args.contentToString())
    if (args.contains("--version") || args.contains("-v")) {
        println("tpost-desktop $version")
        return
    }

    val controller = DesktopAppController()
    controller.startBackgroundLoops()
    TLog.i("desktop: controller ready, background loops started")

    application {
        Window(
            onCloseRequest = {
                TLog.i("desktop: window closing")
                controller.close()
                exitApplication()
            },
            title = "T-Post v$version",
            state = rememberWindowState(width = 1120.dp, height = 780.dp),
        ) {
            TPostDesktopApp(controller = controller, appVersion = version)
        }
    }
}