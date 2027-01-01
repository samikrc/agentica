package agentica

import agentica.desktop.{DesktopBackend, DesktopLaunchConfig}
import agentica.observability.TraceLogger
import javafx.application.Application
import javafx.beans.value.ChangeListener
import javafx.beans.value.ObservableValue
import javafx.concurrent.Worker
import javafx.geometry.Insets
import javafx.scene.Scene
import javafx.scene.control.Alert
import javafx.scene.control.ButtonType
import javafx.scene.control.Label
import javafx.scene.layout.BorderPane
import javafx.scene.web.PopupFeatures
import javafx.scene.web.WebEngine
import javafx.scene.web.WebEvent
import javafx.scene.web.WebView
import javafx.stage.Stage
import javafx.util.Callback
import java.nio.file.{Path, Paths}
import scala.util.control.NonFatal

/** 
 *  Minimal JavaFX desktop shell for Agentica.
 *  It embeds the existing web UI in a [[javafx.scene.web.WebView]] and loads the
 *  backend URL prepared by [[DesktopLauncher]].
 */
class DesktopLauncherApp extends Application
{
    /** 
     *  Creates the WebView window, wires JavaScript dialog handlers, and loads the target URL.
     *  @param stage  Primary JavaFX application window.
     */
    override def start(stage: Stage): Unit =
    {
        DesktopLauncher.startupError match
        {
            case Some(error) =>
                val label = new Label(error)
                label.setWrapText(true)
                val root = new BorderPane(label)
                BorderPane.setMargin(label, new Insets(20))
                stage.setTitle("Agentica — Startup Error")
                stage.setScene(new Scene(root, 760, 320))
                stage.show()
            case None =>
                startWebView(stage)
        }
    }

    /**
     *  Builds and shows the main WebView window.
     *
     *  @param stage  Primary JavaFX application window.
     */
    private def startWebView(stage: Stage): Unit =
    {
        val url = sys.props.get("agentica.desktop.url")
            .orElse(sys.env.get("AGENTICA_DESKTOP_URL"))
            .getOrElse {
                val port = sys.env.getOrElse("AGENTICA_PORT", "11211")
                val host = sys.env.getOrElse("AGENTICA_HOST", "127.0.0.1") match
                {
                    case "0.0.0.0" | "::" => "127.0.0.1"
                    case h => h
                }
                val token = sys.env.get("AGENTICA_TOKEN").filter(_.nonEmpty).getOrElse("")
                s"http://$host:$port/#token=$token"
            }

        val webView = WebView()
        val root    = BorderPane(webView)

        webView.getEngine.setCreatePopupHandler(new Callback[PopupFeatures, WebEngine]
        {
            override def call(features: PopupFeatures): WebEngine =
            {
                val popupView   = WebView()
                val popupRoot   = BorderPane(popupView)
                val popupStage  = Stage()
                popupStage.setTitle("Agentica — Debug Log")
                popupStage.setScene(Scene(popupRoot, 1200, 800))
                popupStage.show()
                popupView.getEngine
            }
        })

        webView.getEngine.setOnAlert((event: WebEvent[String]) => {
            val alert = Alert(Alert.AlertType.INFORMATION, event.getData, ButtonType.OK)
            alert.initOwner(stage)
            alert.showAndWait()
        })

        webView.getEngine.setConfirmHandler(new Callback[String, java.lang.Boolean]
        {
            override def call(message: String): java.lang.Boolean =
            {
                val alert = Alert(Alert.AlertType.CONFIRMATION, message, ButtonType.OK, ButtonType.CANCEL)
                alert.initOwner(stage)
                alert.showAndWait().orElse(ButtonType.CANCEL) == ButtonType.OK
            }
        })

        stage.setTitle("Agentica")
        stage.setScene(Scene(root, 1200, 800))
        stage.show()
        webView.getEngine.load(url)
    }

    /** Stops the backend child process when the JavaFX application exits. */
    override def stop(): Unit = DesktopLauncher.stopBackend()
}

/** 
 *  Command-line entry point for the JavaFX desktop shell.
 *  With no URL argument it starts the backend child process before opening JavaFX.
 *  @param args  Optional first argument containing the backend UI URL.
 */
object DesktopLauncher
{
    private var backend: DesktopBackend = null

    /** Startup failure message shown by the JavaFX error screen, if any. */
    private[agentica] var startupError: Option[String] = None

    /**
     *  Starts JavaFX, optionally using the first argument as the URL to load.
     *  With no URL argument, starts the backend child process and loads its UI.
     *  @param args  Command-line arguments; the optional first value overrides the backend UI URL.
     */
    def main(args: Array[String]): Unit =
    {
        args.headOption match
        {
            case Some(url) => System.setProperty("agentica.desktop.url", url)
            case None =>
                val config = DesktopLaunchConfig.fromEnvironment(codeSource = codeSource())
                val candidate = new DesktopBackend(config)
                try
                {
                    candidate.start()
                    candidate.waitForReady() match
                    {
                        case Right(_) =>
                            backend = candidate
                            System.setProperty("agentica.desktop.url", config.url)
                            System.out.println(s"Agentica backend ready: ${config.url}")
                        case Left(error) =>
                            candidate.stop()
                            startupError = Some(error)
                            System.err.println(s"Agentica backend startup failed: $error")
                    }
                }
                catch
                {
                    case NonFatal(t) =>
                        candidate.stop()
                        val message = s"Agentica backend startup failed: ${Option(t.getMessage).getOrElse(t.getClass.getSimpleName)}"
                        startupError = Some(message)
                        System.err.println(message)
                }
                Runtime.getRuntime.addShutdownHook(new Thread(() => stopBackend()))
        }
        Application.launch(classOf[DesktopLauncherApp], args*)
        if (startupError.nonEmpty) System.exit(1)
    }

    /**
     *  Resolves the jar or classes directory containing the launcher.
     *
     *  @return File path to the current code source, or `None`.
     */
    private def codeSource(): Option[Path] =
    {
        try Option(classOf[DesktopLauncherApp].getProtectionDomain)
            .flatMap(domain => Option(domain.getCodeSource))
            .map(_.getLocation)
            .filter(_.getProtocol == "file")
            .map(uri => Paths.get(uri.toURI).toAbsolutePath.normalize())
        catch
        {
            case NonFatal(_) => None
        }
    }

    /** Stops the active backend child process, if any. */
    private[agentica] def stopBackend(): Unit =
    {
        val current = backend
        backend = null
        if (current != null)
        {
            TraceLogger.infoToStdErr("-", "desktop_backend_stopping",
                Map("message" -> "Stopping Agentica backend..."))
            if (current.stop())
                TraceLogger.infoToStdErr("-", "desktop_backend_stopped",
                    Map("message" -> "Agentica backend stopped."))
            else
                TraceLogger.warnToStdErr("-", "desktop_backend_stop_failed",
                    Map("message" -> "Agentica backend did not stop."))
        }
    }
}
