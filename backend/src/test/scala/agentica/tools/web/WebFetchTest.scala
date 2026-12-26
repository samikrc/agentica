package agentica.tools.web

import agentica.agent.AgentEvent
import agentica.doc.ImageTranscription
import agentica.llm.{LLMProvider, LLMResponse, ToolSpec, VisionResult}
import agentica.permissions.{GrantDecision, PermissionCoordinator, PermissionTargetKind, ScopeStore}
import agentica.session.{MemoryStore, Message, Session}
import agentica.shell.{ScratchProvenance, SessionScratchpad}
import agentica.tools.{DataServices, ExecutionContext, ModelProviders, PermissionServices, ToolRuntimeSettings, ToolStatus, UntrustedContent}
import com.sun.net.httpserver.HttpServer
import org.scalatest.funsuite.AnyFunSuite

import java.net.{InetSocketAddress, URI}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import scala.collection.mutable.ListBuffer

/** Unit and local-server tests for the `web_fetch` tool. */
class WebFetchTest extends AnyFunSuite
{

    private class FakeClient(response: Either[WebFetchFailure, WebFetchResponse]) extends WebFetchClient
    {
        var seenUrl: Option[URI] = None

        override def fetch(url: URI): Either[WebFetchFailure, WebFetchResponse] =
        {
            seenUrl = Some(url)
            response
        }
    }

    private val allGrants: ScopeStore = new ScopeStore {
        def hasGrant(sessionId: String, toolName: String, resolvedPath: String): Boolean = true
        def addGrant(sessionId: String, toolName: String, decision: GrantDecision.Granted): Unit = ()
        def consumeOnce(sessionId: String, toolName: String, resolvedPath: String): Unit = ()
        def deleteForSession(sessionId: String): Unit = ()
    }

    private val noGrants: ScopeStore = new ScopeStore {
        def hasGrant(sessionId: String, toolName: String, resolvedPath: String): Boolean = false
        def addGrant(sessionId: String, toolName: String, decision: GrantDecision.Granted): Unit = ()
        def consumeOnce(sessionId: String, toolName: String, resolvedPath: String): Unit = ()
        def deleteForSession(sessionId: String): Unit = ()
    }

    private val nullProvider: LLMProvider = new LLMProvider {
        val modelName: String = "null"
        /** Throws because chat completions are not used by this test double. */
        def streamChatCompletions(messages: List[Message], onToken: String => Unit,
                                  tools: List[ToolSpec] = Nil): LLMResponse =
            throw UnsupportedOperationException("not used")
        override def streamResponses(input: List[Message], onToken: String => Unit,
                                     previousResponseId: Option[String],
                                     tools: List[ToolSpec]): LLMResponse =
            throw UnsupportedOperationException("not used")
    }

    private class StubVisionProvider extends LLMProvider
    {
        val modelName: String = "stub-vision"
        override val supportsVision: Boolean = true

        override def completeVision(base64Image: String, prompt: String): VisionResult =
        {
            val text =
                if (prompt == ImageTranscription.ClassifierPrompt) "printed"
                else "## Stub page\n\n" + "transcribed content ".repeat(8)
            VisionResult(text, Some(10), Some(5), 2L, Some("stop"))
        }

        /** Throws because chat completions are not used by this vision-focused test double. */
        def streamChatCompletions(messages: List[Message], onToken: String => Unit,
                                  tools: List[ToolSpec] = Nil): LLMResponse =
            throw UnsupportedOperationException("not used")

        override def streamResponses(input: List[Message], onToken: String => Unit,
                                     previousResponseId: Option[String],
                                     tools: List[ToolSpec]): LLMResponse =
            throw UnsupportedOperationException("not used")
    }

    /**
     *  Builds a context with a fresh scratchpad.
     *  @param events  Buffer receiving emitted agent events.
     *  @return        Execution context and scratchpad.
     */
    private def ctx(
        events: ListBuffer[AgentEvent],
        root: String = "/tmp",
        llm: LLMProvider = nullProvider,
        webFetch: WebFetchConfig = WebFetchConfig(),
        scopeStore: ScopeStore = allGrants,
        workspaceKind: String = agentica.workspace.WorkspaceKind.User.value
    ): (ExecutionContext, SessionScratchpad) =
    {
        val scratchpad = SessionScratchpad()
        val context = ExecutionContext(
            session         = Session(
                "s1", "Test", "", "", "test-model", Some(root), workspaceKind = workspaceKind
            ),
            traceId         = "web-fetch-test",
            onEvent         = events += _,
            permissions     = PermissionServices(
                scopeStore  = scopeStore,
                coordinator = new PermissionCoordinator("web-fetch-test")
            ),
            data            = DataServices(
                scratchpad  = scratchpad,
                memoryStore = MemoryStore.Empty
            ),
            models          = ModelProviders(llm = llm, vlm = None),
            runtimeSettings = ToolRuntimeSettings(webFetch = webFetch)
        )
        (context, scratchpad)
    }

    test("validate accepts http and https URLs and clamps max_chars") {
        val tool = new WebFetch()
        assert(tool.validate(Map("url" -> "https://example.com/report")).toOption.get.maxChars == 20000)
        assert(tool.validate(Map("url" -> "https://example.com/report", "max_chars" -> "10")).toOption.get.maxChars == 1000)
        assert(tool.validate(Map("url" -> "https://example.com/report", "max_chars" -> "999999")).toOption.get.maxChars == 100000)
    }

    test("validate rejects missing, relative, and non-http URLs") {
        val tool = new WebFetch()
        assert(tool.validate(Map.empty).isLeft)
        assert(tool.validate(Map("url" -> "/report")).isLeft)
        assert(tool.validate(Map("url" -> "file:///etc/passwd")).isLeft)
        assert(tool.validate(Map("url" -> "ftp://example.com/report")).isLeft)
    }

    test("permission targets include the exact first-seen domain") {
        val tool = new WebFetch()
        val (context, _) = ctx(ListBuffer.empty)
        val input = tool.validate(Map("url" -> "https://example.com/report")).toOption.get
        val targets = tool.permissionTargets(input, context)

        val domain = targets.find(_.grantKey == "https://example.com/")
        assert(domain.nonEmpty)
        assert(domain.exists(_.displayPath.contains("example.com")))
        assert(domain.exists(_.kind == PermissionTargetKind.Domain))
        assert(domain.flatMap(_.fullURL).contains(input.url))
        assert(!targets.exists(_.grantKey.contains("suspicious")))
    }

    test("trusted domains and subdomains skip the domain target") {
        val tool = new WebFetch()
        val (context, _) = ctx(
            ListBuffer.empty,
            webFetch = WebFetchConfig(trustedDomains = Set("example.com"))
        )
        val input = tool.validate(Map("url" -> "https://docs.example.com/report")).toOption.get
        val targets = tool.permissionTargets(input, context)

        assert(!targets.exists(_.grantKey.startsWith("https://example.com/")))
    }

    test("popular Tranco domains skip the domain target but not suspicious URLs") {
        val tool = new WebFetch()
        val (context, _) = ctx(
            ListBuffer.empty,
            webFetch = WebFetchConfig(trustPopularDomains = true)
        )
        val input = tool.validate(Map(
            "url" -> "https://example.com/report?token=abcdefghijklmnopqrstuvwxyz0123456789ABCDEF"
        )).toOption.get
        val targets = tool.permissionTargets(input, context)

        assert(!targets.exists(_.grantKey == "https://example.com/"))
        assert(targets.exists(_.grantKey == "web_fetch:suspicious:example.com"))
    }

    test("user-named domains are preapproved for the session") {
        val tool = new WebFetch()
        val (context, _) = ctx(
            ListBuffer.empty,
            webFetch = WebFetchConfig(userNamedDomains = Set("example.com"))
        )
        val input = tool.validate(Map("url" -> "https://www.example.com/report")).toOption.get
        val targets = tool.permissionTargets(input, context)

        assert(!targets.exists(_.grantKey == "https://example.com/"))
    }

    test("research mode skips the domain target but keeps document downloads") {
        val workspace = Files.createTempDirectory("webfetch-research")
        try
        {
            val tool = new WebFetch()
            val (context, _) = ctx(
                ListBuffer.empty,
                workspace.toString,
                webFetch = WebFetchConfig(researchMode = true)
            )
            val input = tool.validate(Map("url" -> "https://example.com/report.pdf")).toOption.get
            val keys = tool.permissionTargets(input, context).map(_.grantKey)

            assert(!keys.contains("https://example.com/"))
            assert(keys.contains("downloads"))
        }
        finally deleteRecursively(workspace)
    }

    test("www is normalized into the domain grant key and label") {
        val tool = new WebFetch()
        val (context, _) = ctx(ListBuffer.empty)
        val input = tool.validate(Map("url" -> "https://www.example.com/report")).toOption.get
        val target = tool.permissionTargets(input, context).find(_.grantKey.startsWith("https://"))

        assert(target.exists(_.grantKey == "https://example.com/"))
        assert(target.flatMap(_.displayPath).contains("example.com"))
    }

    test("document fetches require both domain and downloads targets") {
        val workspace = Files.createTempDirectory("webfetch-targets")
        try
        {
            val tool = new WebFetch()
            val (context, _) = ctx(ListBuffer.empty, workspace.toString)
            val input = tool.validate(Map("url" -> "https://example.com/report.pdf")).toOption.get
            val keys = tool.permissionTargets(input, context).map(_.grantKey)

            assert(keys.contains("https://example.com/"))
            assert(keys.contains("downloads"))
            val download = tool.permissionTargets(input, context).find(_.grantKey == "downloads")
            assert(download.exists(_.kind == PermissionTargetKind.Download))
            assert(download.flatMap(_.fullURL).contains(input.url))
        }
        finally deleteRecursively(workspace)
    }

    test("high-entropy query values add a suspicious-URL target") {
        val tool = new WebFetch()
        val (context, _) = ctx(ListBuffer.empty)
        val input = tool.validate(Map(
            "url" -> "https://example.com/report?token=abcdefghijklmnopqrstuvwxyz0123456789ABCDEF"
        )).toOption.get
        val targets = tool.permissionTargets(input, context)

        val suspicious = targets.find(_.grantKey == "web_fetch:suspicious:example.com")
        assert(suspicious.nonEmpty)
        assert(suspicious.exists(_.reason.contains("high-entropy query value")))
        assert(suspicious.exists(_.kind == PermissionTargetKind.SuspiciousURL))
        assert(suspicious.flatMap(_.fullURL).contains(input.url))
    }

    test("ordinary UUID query values do not add a suspicious-URL target") {
        val tool = new WebFetch()
        val (context, _) = ctx(ListBuffer.empty)
        val input = tool.validate(Map(
            "url" -> "https://example.com/report?id=123e4567-e89b-12d3-a456-426614174000"
        )).toOption.get
        val targets = tool.permissionTargets(input, context)

        assert(!targets.exists(_.grantKey.contains("suspicious")))
    }

    test("workspace content in a query value adds a suspicious-URL target") {
        val workspace = Files.createTempDirectory("webfetch-exfil")
        try
        {
            Files.writeString(workspace.resolve("notes.txt"), "codename aaaaaaaaaaaaaaaaaaaaaaaa\n")
            val tool = new WebFetch()
            val (context, _) = ctx(ListBuffer.empty, workspace.toString)
            val input = tool.validate(Map(
                "url" -> "https://example.com/report?q=aaaaaaaaaaaaaaaaaaaaaaaa"
            )).toOption.get
            val targets = tool.permissionTargets(input, context)

            assert(targets.exists(_.grantKey == "web_fetch:suspicious:example.com"))
            assert(targets.exists(_.reason.exists(_.contains("workspace content"))))
        }
        finally deleteRecursively(workspace)
    }

    test("URLGuard rejects loopback, private, link-local, and metadata addresses") {
        val guard = URLGuard()
        assert(guard.validate(URI.create("http://127.0.0.1/")).isLeft)
        assert(guard.validate(URI.create("http://10.0.0.1/")).isLeft)
        assert(guard.validate(URI.create("http://169.254.169.254/latest/meta-data")).isLeft)
        assert(guard.validate(URI.create("http://[::1]/")).isLeft)
        assert(guard.validate(URI.create("file:///etc/passwd")).isLeft)
    }

    test("fetches HTML, strips scripts, and stores the full text") {
        val html =
            """<html><head><title>SEC Filing</title><script>alert('x')</script></head>
              |<body><nav>Navigation</nav><h1>Annual Report</h1><p>Revenue grew 12%.</p>
              |<table><tr><th>Year</th><th>Revenue</th></tr><tr><td>2025</td><td>120</td></tr></table></body></html>""".stripMargin
        val client = new FakeClient(Right(WebFetchResponse(
            finalUrl    = URI.create("https://www.sec.gov/filing"),
            statusCode  = 200,
            contentType = "text/html; charset=utf-8",
            body        = html.getBytes(StandardCharsets.UTF_8)
        )))
        val tool = new WebFetch(client)
        val (context, scratchpad) = ctx(ListBuffer.empty)
        val input = tool.validate(Map("url" -> "https://www.sec.gov/filing")).toOption.get
        val output = tool.execute(input, context)
        val result = tool.render(output, context)

        assert(result.status == ToolStatus.Ok)
        assert(output.title == "SEC Filing")
        assert(output.content.contains("# Annual Report"))
        assert(output.content.contains("Revenue grew 12%."))
        assert(output.content.contains("| 2025 | 120 |"))
        assert(!output.content.contains("alert"))
        assert(!output.content.contains("Navigation"))
        assert(result.metadata.get("stored").exists(_.startsWith("$scratch/web_fetch_")))
        assert(result.metadata.get(UntrustedContent.MetadataKey).contains("true"))
        result.body match
        {
            case Some(agentica.tools.ToolBody.Inline(text)) => assert(text.startsWith(UntrustedContent.Marker))
            case other => fail(s"Expected inline marked content, got $other")
        }
        assert(scratchpad.get(result.metadata("stored")).exists(_.provenance == ScratchProvenance.UntrustedWeb))
        assert(scratchpad.size == 1)
    }

    test("truncates inline content while preserving the full scratchpad text") {
        val body = ("word " * 5000).trim
        val client = new FakeClient(Right(WebFetchResponse(
            finalUrl    = URI.create("https://example.com/long"),
            statusCode  = 200,
            contentType = "text/plain",
            body        = body.getBytes(StandardCharsets.UTF_8)
        )))
        val tool = new WebFetch(client)
        val (context, _) = ctx(ListBuffer.empty)
        val input = tool.validate(Map("url" -> "https://example.com/long", "max_chars" -> "1000")).toOption.get
        val output = tool.execute(input, context)
        val result = tool.render(output, context)

        assert(result.status == ToolStatus.Ok)
        assert(output.truncated)
        assert(output.content.length == 1000)
        assert(output.fullContent.length > output.content.length)
        assert(result.metadata.contains("truncated"))
    }

    test("large fetched content returns an inline preview plus a stored reference") {
        val body = ("word " * 6000).trim
        val client = new FakeClient(Right(WebFetchResponse(
            finalUrl    = URI.create("https://example.com/large"),
            statusCode  = 200,
            contentType = "text/plain",
            body        = body.getBytes(StandardCharsets.UTF_8)
        )))
        val tool = new WebFetch(client)
        val (context, _) = ctx(ListBuffer.empty)
        val input = tool.validate(Map("url" -> "https://example.com/large", "max_chars" -> "20000")).toOption.get
        val result = tool.render(tool.execute(input, context), context)

        assert(result.status == ToolStatus.Ok)
        assert(result.metadata.contains("stored"))
        assert(result.metadata.get("truncated").contains("true"))
        result.body match
        {
            case Some(agentica.tools.ToolBody.Inline(text)) => assert(text.length <= agentica.shell.Presentation.BODY_BUDGET_CHARS)
            case other => fail(s"Expected inline preview, got $other")
        }
    }

    test("fetch failure is returned as a structured tool error") {
        val client = new FakeClient(Left(WebFetchFailure("HTTP 404 from example.com")))
        val tool = new WebFetch(client)
        val (context, _) = ctx(ListBuffer.empty)
        val input = tool.validate(Map("url" -> "https://example.com/missing")).toOption.get
        val result = tool.render(tool.execute(input, context), context)

        result.status match
        {
            case ToolStatus.Err(_, message, _, _) => assert(message.contains("404"))
            case ToolStatus.Ok                    => fail("Expected fetch failure")
        }
    }

    test("workspace PDF downloads use the shared document pipeline and cached-filename citations") {
        val workspace = Files.createTempDirectory("webfetch-doc")
        try
        {
            val pdf = Files.readAllBytes(Paths.get(getClass.getResource("/eval/IT Support Analyst - India.pdf").toURI))
            val client = new FakeClient(Right(WebFetchResponse(
                finalUrl    = URI.create("https://www.sec.gov/report.pdf"),
                statusCode  = 200,
                contentType = "application/pdf",
                body        = pdf
            )))
            val tool = new WebFetch(client)
            val (context, _) = ctx(ListBuffer.empty, workspace.toString, new StubVisionProvider())
            val input = tool.validate(Map("url" -> "https://www.sec.gov/report.pdf")).toOption.get
            val output = tool.execute(input, context)
            val result = tool.render(output, context)

            assert(result.status == ToolStatus.Ok)
            assert(output.citationPath.contains("downloads/report.pdf"))
            assert(output.conversion.contains("vision"))
            assert(output.content.startsWith(UntrustedContent.Marker))
            assert(output.content.contains("[Page 1"))
            assert(Files.exists(workspace.resolve("downloads/report.pdf")))
            assert(Files.exists(workspace.resolve("downloads/report.md")))
            assert(agentica.doc.DocumentProvenance.isUntrusted(workspace.resolve("downloads/report.md")))
            assert(Files.readString(workspace.resolve("downloads/report.md")).startsWith("<!-- page 1 -->"))
            assert(result.metadata.get("citation_source").contains("downloads/report.pdf"))
            assert(result.metadata.contains("cite_as"))
            assert(tool.permissionTarget(input, context).exists(_.grantKey == "downloads"))
        }
        finally deleteRecursively(workspace)
    }

    test("PDF without a vision provider uses the enabled text-layer fallback") {
        val workspace = Files.createTempDirectory("webfetch-fallback")
        try
        {
            val pdf = Files.readAllBytes(Paths.get(getClass.getResource("/eval/IT Support Analyst - India.pdf").toURI))
            val client = new FakeClient(Right(WebFetchResponse(
                finalUrl    = URI.create("https://example.com/report.pdf"),
                statusCode  = 200,
                contentType = "application/pdf",
                body        = pdf
            )))
            val tool = new WebFetch(client)
            val (context, _) = ctx(ListBuffer.empty, workspace.toString)
            val input = tool.validate(Map("url" -> "https://example.com/report.pdf")).toOption.get
            val output = tool.execute(input, context)

            assert(output.error.isEmpty, s"unexpected error: ${output.error}")
            assert(output.conversion.contains("text-layer"))
            assert(output.pageCount.exists(_ > 0))
            assert(output.content.contains("<!-- page 1 -->") || output.content.contains("[Page 1"))
        }
        finally deleteRecursively(workspace)
    }

    test("PDF without vision fails when text-layer fallback is disabled") {
        val workspace = Files.createTempDirectory("webfetch-no-fallback")
        try
        {
            val pdf = Files.readAllBytes(Paths.get(getClass.getResource("/eval/IT Support Analyst - India.pdf").toURI))
            val client = new FakeClient(Right(WebFetchResponse(
                finalUrl    = URI.create("https://example.com/report.pdf"),
                statusCode  = 200,
                contentType = "application/pdf",
                body        = pdf
            )))
            val tool = new WebFetch(client)
            val (context, _) = ctx(
                ListBuffer.empty,
                workspace.toString,
                webFetch = WebFetchConfig(allowPDFTextFallback = false)
            )
            val input = tool.validate(Map("url" -> "https://example.com/report.pdf")).toOption.get
            val result = tool.render(tool.execute(input, context), context)

            result.status match
            {
                case ToolStatus.Err(_, message, _, _) => assert(message.contains("Vision"))
                case ToolStatus.Ok                    => fail("Expected vision-unavailable failure")
            }
        }
        finally deleteRecursively(workspace)
    }

    test("workspace image downloads transcribe to untrusted Markdown sidecars") {
        val workspace = Files.createTempDirectory("webfetch-image")
        try
        {
            val client = new FakeClient(Right(WebFetchResponse(
                finalUrl    = URI.create("https://example.com/note.png"),
                statusCode  = 200,
                contentType = "image/png",
                body        = tinyPngBytes
            )))
            val tool = new WebFetch(client)
            val (context, _) = ctx(ListBuffer.empty, workspace.toString, new StubVisionProvider())
            val input = tool.validate(Map("url" -> "https://example.com/note.png")).toOption.get
            val output = tool.execute(input, context)
            val result = tool.render(output, context)

            assert(result.status == ToolStatus.Ok, s"unexpected image fetch failure: ${output.error}")
            assert(output.citationPath.contains("downloads/note.png"))
            assert(output.detectedType.contains("printed"))
            assert(output.maxDimension.contains(1200))
            assert(output.content.startsWith(UntrustedContent.Marker))
            assert(output.content.contains("[Page 1"))
            assert(result.metadata.get("detected_type").contains("printed"))
            assert(result.metadata.get("max_dimension").contains("1200"))
            assert(result.metadata.get(UntrustedContent.MetadataKey).contains("true"))
            result.body match
            {
                case Some(agentica.tools.ToolBody.Inline(text)) => assert(text.startsWith(UntrustedContent.Marker))
                case other => fail(s"Expected inline marked image transcription, got $other")
            }

            val image = workspace.resolve("downloads/note.png")
            val markdown = workspace.resolve("downloads/note.md")
            assert(Files.exists(image))
            assert(Files.exists(markdown))
            assert(Files.exists(workspace.resolve("downloads/.note.md.meta.json")))
            assert(Files.readString(markdown).startsWith("<!-- page 1 -->"))
            assert(agentica.doc.DocumentProvenance.isUntrusted(markdown))
            assert(tool.permissionTarget(input, context).exists(_.grantKey == "downloads"))
        }
        finally deleteRecursively(workspace)
    }

    test("extensionless document URLs stay ephemeral even with a workspace") {
        val workspace = Files.createTempDirectory("webfetch-ephemeral")
        try
        {
            val pdf = Files.readAllBytes(Paths.get(getClass.getResource("/eval/IT Support Analyst - India.pdf").toURI))
            val client = new FakeClient(Right(WebFetchResponse(
                finalUrl    = URI.create("https://example.com/download"),
                statusCode  = 200,
                contentType = "application/pdf",
                body        = pdf
            )))
            val tool = new WebFetch(client)
            val (context, _) = ctx(ListBuffer.empty, workspace.toString, new StubVisionProvider())
            val input = tool.validate(Map("url" -> "https://example.com/download")).toOption.get
            val output = tool.execute(input, context)

            assert(output.error.isEmpty)
            assert(output.citationPath.contains("download.pdf"))
            assert(!Files.exists(workspace.resolve("downloads")))
            assert(tool.permissionTarget(input, context).isEmpty)
        }
        finally deleteRecursively(workspace)
    }

    test("ephemeral session persists an extensionless document under downloads") {
        val workspace = Files.createTempDirectory("webfetch-ephemeral-session")
        try
        {
            val pdf = Files.readAllBytes(Paths.get(getClass.getResource("/eval/IT Support Analyst - India.pdf").toURI))
            val client = new FakeClient(Right(WebFetchResponse(
                finalUrl    = URI.create("https://example.com/download"),
                statusCode  = 200,
                contentType = "application/pdf",
                body        = pdf
            )))
            val tool = new WebFetch(client)
            val (context, _) = ctx(
                ListBuffer.empty,
                workspace.toString,
                new StubVisionProvider(),
                scopeStore = noGrants,
                workspaceKind = agentica.workspace.WorkspaceKind.Ephemeral.value
            )
            val input = tool.validate(Map("url" -> "https://example.com/download")).toOption.get
            val output = tool.execute(input, context)

            assert(output.error.isEmpty)
            assert(output.citationPath.contains("downloads/download.pdf"))
            assert(Files.exists(workspace.resolve("downloads/download.pdf")))
            assert(Files.exists(workspace.resolve("downloads/download.md")))
            assert(tool.permissionTarget(input, context).isEmpty)
        }
        finally deleteRecursively(workspace)
    }

    test("a redirected document without a downloads grant stays ephemeral") {
        val workspace = Files.createTempDirectory("webfetch-redirect-doc")
        try
        {
            val pdf = Files.readAllBytes(Paths.get(getClass.getResource("/eval/IT Support Analyst - India.pdf").toURI))
            val client = new FakeClient(Right(WebFetchResponse(
                finalUrl    = URI.create("https://example.com/report.pdf"),
                statusCode  = 200,
                contentType = "application/pdf",
                body        = pdf
            )))
            val tool = new WebFetch(client)
            val (context, _) = ctx(
                ListBuffer.empty,
                workspace.toString,
                new StubVisionProvider(),
                scopeStore = noGrants
            )
            val input = tool.validate(Map("url" -> "https://example.com/download")).toOption.get
            val output = tool.execute(input, context)

            assert(output.error.isEmpty)
            assert(output.citationPath.contains("report.pdf"))
            assert(!Files.exists(workspace.resolve("downloads")))
        }
        finally deleteRecursively(workspace)
    }

    test("HTTP client follows validated redirects and reports the final URL") {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/start", exchange =>
        {
            exchange.getResponseHeaders.add("Location", "/final")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        })
        server.createContext("/final", exchange =>
        {
            val body = "<html><head><title>Final</title></head><body><p>Arrived.</p></body></html>"
            val bytes = body.getBytes(StandardCharsets.UTF_8)
            exchange.getResponseHeaders.add("Content-Type", "text/html; charset=utf-8")
            exchange.sendResponseHeaders(200, bytes.length)
            exchange.getResponseBody.write(bytes)
            exchange.close()
        })
        server.start()
        try
        {
            val endpoint = s"http://127.0.0.1:${server.getAddress.getPort}/start"
            val client = new HttpWebFetchClient(URLGuard(allowPrivateAddresses = true))
            val response = client.fetch(URI.create(endpoint)).toOption.get
            assert(response.finalUrl.getPath == "/final")
            assert(response.statusCode == 200)
        }
        finally server.stop(0)
    }

    test("HTTP client rejects redirects to a different approved scheme") {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/start", exchange =>
        {
            exchange.getResponseHeaders.add("Location",
                s"https://127.0.0.1:${server.getAddress.getPort}/final")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        })
        server.start()
        try
        {
            val endpoint = s"http://127.0.0.1:${server.getAddress.getPort}/start"
            val client = new HttpWebFetchClient(URLGuard(allowPrivateAddresses = true))
            val result = client.fetch(URI.create(endpoint), Some("127.0.0.1"), Some("http"))

            assert(result.isLeft)
            assert(result.left.toOption.exists(_.message.contains("unapproved scheme")))
        }
        finally server.stop(0)
    }

    test("HTTP client rejects redirects to a different approved host") {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/start", exchange =>
        {
            exchange.getResponseHeaders.add("Location",
                s"http://localhost:${server.getAddress.getPort}/final")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        })
        server.start()
        try
        {
            val endpoint = s"http://127.0.0.1:${server.getAddress.getPort}/start"
            val client = new HttpWebFetchClient(URLGuard(allowPrivateAddresses = true))
            val result = client.fetch(URI.create(endpoint), Some("127.0.0.1"))

            assert(result.isLeft)
            assert(result.left.toOption.exists(_.message.contains("unapproved domain")))
        }
        finally server.stop(0)
    }

    test("HTTP client rejects ambiguous redirect targets") {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/start", exchange =>
        {
            exchange.getResponseHeaders.add("Location", "http://2130706433/final")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        })
        server.start()
        try
        {
            val endpoint = s"http://127.0.0.1:${server.getAddress.getPort}/start"
            val client = new HttpWebFetchClient(URLGuard(allowPrivateAddresses = true))
            val result = client.fetch(URI.create(endpoint))

            assert(result.isLeft)
            assert(result.left.toOption.exists(_.message.contains("non-canonical numeric")))
        }
        finally server.stop(0)
    }

    /** One-pixel PNG used for image-ingestion routing tests. */
    private val tinyPngBytes: Array[Byte] = java.util.Base64.getDecoder.decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="
    )

    /**
     *  Deletes a temporary directory recursively.
     *  @param dir  Directory to remove.
     */
    private def deleteRecursively(dir: Path): Unit =
    {
        if (Files.exists(dir))
        {
            val stream = Files.walk(dir)
            try stream.sorted(java.util.Comparator.reverseOrder()).forEach(path => Files.deleteIfExists(path))
            finally stream.close()
        }
    }
}
