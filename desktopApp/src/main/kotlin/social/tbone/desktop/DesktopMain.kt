package social.tbone.desktop

import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState

fun main(args: Array<String>) {
    val version = DesktopAppController::class.java.`package`?.implementationVersion ?: "0.8.15"
    if (args.contains("--version") || args.contains("-v")) {
        println("tpost-desktop $version")
        return
    }

    val controller = DesktopAppController()
    controller.startBackgroundLoops()

    application {
        Window(
            onCloseRequest = {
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
