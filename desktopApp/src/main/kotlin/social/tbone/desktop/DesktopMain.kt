package social.tbone.desktop

import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import social.tbone.logging.TLogFileDelegate
import social.tbone.logging.TLog
import java.io.File

fun main(args: Array<String>) {
    // File logging first so everything below (and the whole app lifetime) is
    // recorded in ~/.local/share/tpost/tpost.log — GUI launches discard stderr.
    val logFile = File(System.getProperty("user.home"), ".local/share/tpost/tpost.log")
    TLog.delegate = TLogFileDelegate(logFile)
    TLog.i(
        "desktop: T-Post starting — log file: %s (java %s, %s %s)",
        logFile.absolutePath,
        System.getProperty("java.version"),
        System.getProperty("os.name"),
        System.getProperty("os.arch"),
    )

    val version = DesktopAppController::class.java.`package`?.implementationVersion ?: "0.8.18"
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