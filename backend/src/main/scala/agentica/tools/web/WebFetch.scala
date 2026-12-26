package agentica.tools.web

import agentica.permissions.PermissionTargetKind
import agentica.shell.{Presentation, ScratchEntry, ScratchProvenance}
import agentica.tools.{ArgError, ArgSpec, CommandSchema, ErrorCode, ExecutionContext, PermissionTarget, Tool, ToolBody, ToolResult, ToolStatus, UntrustedContent}

import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Paths
import java.security.MessageDigest
import scala.collection.immutable.ListMap
import scala.collection.mutable.ListBuffer
import scala.util.Try

/**
 *  Validated input for [[WebFetch]].
 *  @param url       Public HTTP or HTTPS URL.
 *  @param maxChars  Maximum characters returned inline.
 */
case class WebFetchInput(url: String, maxChars: Int)

/**
 *  Raw output of [[WebFetch.execute]].
 *  @param requestedUrl  Original URL.
 *  @param finalUrl      URL after redirects.
 *  @param title         Page or document title.
 *  @param content       Readable content, truncated to `maxChars`.
 *  @param fullContent   Full readable content stored in the scratchpad.
 *  @param contentType   Response media type.
 *  @param pageCount     Page or slide count when applicable.
 *  @param citationPath  Cached filename used for page citations.
 *  @param conversion    Document conversion mode when applicable.
 *  @param truncated     Whether `content` was truncated.
 *  @param error         Safe failure message, when extraction did not complete.
 *  @param detectedType  Effective image type for image transcription.
 *  @param maxDimension  Longest-side pixel cap used for image transcription.
 */
case class WebFetchOutput(
    requestedUrl: String,
    finalUrl: String,
    title: String,
    content: String,
    fullContent: String,
    contentType: String,
    pageCount: Option[Int],
    citationPath: Option[String],
    conversion: Option[String],
    truncated: Boolean,
    error: Option[String] = None,
    detectedType: Option[String] = None,
    maxDimension: Option[Int] = None
)

/**
 *  Implements `web_fetch` as a bounded public-page reader.
 *  Fetches static HTML, text, JSON, XML, document, or image content, strips boilerplate, and stores
 *  the full extracted text in the session scratchpad.
 *  @param client  Bounded HTTP client, injectable for tests.
 */
class WebFetch(client: WebFetchClient = new HttpWebFetchClient()) extends Tool[WebFetchInput, WebFetchOutput]
{
    /** Canonical tool name. */
    val name: String = "web_fetch"

    /** Maximum accepted URL length in characters. */
    private val MaxUrlLength = 4096

    /** Default number of readable characters returned inline. */
    private val DefaultMaxChars = 20000

    /** Hard upper bound for inline readable characters. */
    private val MaxCharsLimit = 100000

    /** Argument schema for help generation and native tool schemas. */
    val schema: CommandSchema = CommandSchema(
        fullName = name,
        summary  = "Fetch a public web page and return readable text with a scratchpad reference",
        args     = List(
            ArgSpec("url",       "Public http or https URL to fetch", required = true),
            ArgSpec("max_chars", s"Maximum readable characters returned inline (default $DefaultMaxChars, range 1000-$MaxCharsLimit)", required = false)
        ),
        example  = "web_fetch url=\"https://www.sec.gov/Archives/edgar/data/...\" max_chars=20000"
    )

    /**
     *  Validates web-fetch arguments without network I/O.
     *  @param args  Raw native-call arguments.
     *  @return      Validated input or a structured argument error.
     */
    def validate(args: Map[String, String]): Either[ArgError, WebFetchInput] =
    {
        val rawUrl = args.get("url").map(_.trim).filter(_.nonEmpty)
        if (rawUrl.isEmpty) Left(ArgError("Missing required argument: url", Some("url")))
        else if (rawUrl.get.length > MaxUrlLength) {
            Left(ArgError(s"URL exceeds $MaxUrlLength characters", Some("url")))
        }
        else
        {
            WebFetchClient.canonicalTarget(rawUrl.get) match
            {
                case Left(failure) => Left(ArgError(failure.message, Some("url")))
                case Right(uri) =>
                    args.get("max_chars") match
                    {
                        case None => Right(WebFetchInput(uri.toString, DefaultMaxChars))
                        case Some(raw) =>
                            raw.trim.toIntOption match
                            {
                                case Some(value) => Right(WebFetchInput(uri.toString, value.max(1000).min(MaxCharsLimit)))
                                case None        => Left(ArgError("max_chars must be an integer between 1000 and 100000", Some("max_chars")))
                            }
                    }
            }
        }
    }

    /**
     *  Fetches and extracts one page.
     *  @param input  Validated fetch input.
     *  @param ctx    Runtime execution context; unused by this tool.
     *  @return       Extracted content or a safe failure.
     */
    def execute(input: WebFetchInput, ctx: ExecutionContext): WebFetchOutput =
    {
        val parsed = URI.create(input.url)
        val allowedHost   = Option(parsed.getHost).map(DomainTrust.canonicalHost)
        val allowedScheme = Option(parsed.getScheme).map(_.toLowerCase)
        client.fetch(parsed, allowedHost, allowedScheme) match
        {
            case Left(failure) => emptyOutput(input.url, input.url, "", Some(failure.message))
            case Right(response) =>
                consumeFetchGrants(input, ctx)
                RemoteDocumentIngestion.detect(response.finalUrl, response.contentType) match
                {
                    case Some(format) =>
                        RemoteDocumentIngestion.ingest(response, format, ctx) match
                        {
                            case Left(failure) =>
                                emptyOutput(input.url, response.finalUrl.toString, response.contentType, Some(failure.message))
                            case Right(document) =>
                                WebFetchOutput(
                                    requestedUrl = input.url,
                                    finalUrl     = response.finalUrl.toString,
                                    title        = document.citationPath.split('/').lastOption.getOrElse(document.citationPath),
                                    content      = document.content.take(input.maxChars),
                                    fullContent  = document.content,
                                    contentType  = response.contentType,
                                    pageCount    = Some(document.pageCount),
                                    citationPath = Some(document.citationPath),
                                    conversion   = Some(document.conversion),
                                    truncated    = document.content.length > input.maxChars,
                                    detectedType = document.detectedType,
                                    maxDimension = document.maxDimension
                                )
                        }
                    case None =>
                        WebContentExtractor.extract(response) match
                        {
                            case Left(failure) =>
                                emptyOutput(input.url, response.finalUrl.toString, response.contentType, Some(failure.message))
                            case Right(extracted) =>
                                WebFetchOutput(
                                    requestedUrl = input.url,
                                    finalUrl     = response.finalUrl.toString,
                                    title        = extracted.title,
                                    content      = extracted.text.take(input.maxChars),
                                    fullContent  = extracted.text,
                                    contentType  = response.contentType,
                                    pageCount    = None,
                                    citationPath = None,
                                    conversion   = None,
                                    truncated    = extracted.text.length > input.maxChars
                                )
                        }
                }
        }
    }

    /**
     *  Builds a failed fetch output.
     *  @param requestedUrl  Original URL.
     *  @param finalUrl      Final URL.
     *  @param contentType   Response content type.
     *  @param error         Safe failure message.
     *  @return              Empty failed output.
     */
    private def emptyOutput(
        requestedUrl: String,
        finalUrl: String,
        contentType: String,
        error: Option[String]
    ): WebFetchOutput =
        WebFetchOutput(
            requestedUrl = requestedUrl,
            finalUrl     = finalUrl,
            title        = "",
            content      = "",
            fullContent  = "",
            contentType  = contentType,
            pageCount    = None,
            citationPath = None,
            conversion   = None,
            truncated    = false,
            error        = error
        )

    /**
     *  Declares the workspace downloads target for recognized document URLs.
     *  @param input  Validated fetch input.
     *  @param ctx    Runtime execution context.
     *  @return       `downloads` target when applicable.
     */
    override def permissionTarget(input: WebFetchInput, ctx: ExecutionContext): Option[PermissionTarget] =
        Try(URI.create(input.url)).toOption
            .flatMap(uri => RemoteDocumentIngestion.workspacePermissionTarget(uri, ctx))

    /**
     *  Declares domain, downloads, and suspicious-URL targets for a fetch.
     *  @param input  Validated fetch input.
     *  @param ctx    Runtime execution context.
     *  @return       Ordered permission targets.
     */
    override def permissionTargets(input: WebFetchInput, ctx: ExecutionContext): List[PermissionTarget] =
        Try(URI.create(input.url)).toOption.toList.flatMap { uri =>
            val targets = ListBuffer.empty[PermissionTarget]
            if (!isDomainTrusted(uri, ctx)) targets += domainTarget(uri)
            permissionTarget(input, ctx).foreach(targets += _)
            URLRisk.assess(uri, workspaceRoot(ctx)).foreach { risk =>
                val host = DomainTrust.canonicalHost(Option(uri.getHost).getOrElse("unknown"))
                val key  = s"web_fetch:suspicious:$host"
                targets += PermissionTarget(
                    grantKey      = key,
                    displayPath   = Some(s"Suspicious outbound URL: $host"),
                    defaultPrefix = Some(key),
                    kind          = PermissionTargetKind.SuspiciousURL,
                    fullURL       = Some(uri.toString),
                    reason        = Some(risk.reason)
                )
            }
            targets.toList
        }

    /**
     *  Resolves the workspace root used for exfiltration checks.
     *  @param ctx  Runtime execution context.
     *  @return     Workspace root when the session has one.
     */
    private def workspaceRoot(ctx: ExecutionContext): Option[java.nio.file.Path] =
        ctx.session.rootPath.filter(_.nonEmpty).map(Paths.get(_))

    /**
     *  Reports whether this session already trusts the fetch destination.
     *  @param uri  Requested URL.
     *  @param ctx  Runtime execution context.
     *  @return     `true` when the domain prompt may be skipped.
     */
    private def isDomainTrusted(uri: URI, ctx: ExecutionContext): Boolean =
    {
        val config = ctx.runtimeSettings.webFetch
        val host   = DomainTrust.canonicalHost(Option(uri.getHost).getOrElse(""))
        config.researchMode ||
            config.userNamedDomains.contains(host) ||
            DomainTrust.matchesConfigured(host, config.trustedDomains) ||
            (config.trustPopularDomains && TrancoPopularDomains.isPopular(host))
    }

    /**
     *  Builds the first-seen-domain permission target.
     *  @param uri  Requested URL.
     *  @return     Domain target with a scheme/host boundary.
     */
    private def domainTarget(uri: URI): PermissionTarget =
    {
        val scheme = Option(uri.getScheme).map(_.toLowerCase).getOrElse("https")
        val host   = DomainTrust.canonicalHost(Option(uri.getHost).getOrElse("unknown"))
        val key    = s"$scheme://$host/"
        PermissionTarget(
            grantKey      = key,
            displayPath   = Some(host),
            defaultPrefix = Some(key),
            kind          = PermissionTargetKind.Domain,
            fullURL       = Some(uri.toString)
        )
    }

    /**
     *  Consumes once-scoped fetch grants after a successful request.
     *  @param input  Validated fetch input.
     *  @param ctx    Runtime execution context.
     */
    private def consumeFetchGrants(input: WebFetchInput, ctx: ExecutionContext): Unit =
    {
        Try(URI.create(input.url)).toOption.foreach { uri =>
            val domain = domainTarget(uri).grantKey
            ctx.permissions.scopeStore.consumeOnce(ctx.session.id, name, domain)
            URLRisk.assess(uri, workspaceRoot(ctx)).foreach { _ =>
                val host = DomainTrust.canonicalHost(Option(uri.getHost).getOrElse("unknown"))
                ctx.permissions.scopeStore.consumeOnce(ctx.session.id, name, s"web_fetch:suspicious:$host")
            }
        }
    }

    /**
     *  Stores the full extracted text and renders the bounded inline body.
     *  @param output  Raw fetch output.
     *  @param ctx     Runtime execution context providing the scratchpad.
     *  @return        Tool result with metadata and content or a scratch reference.
     */
    def render(output: WebFetchOutput, ctx: ExecutionContext): ToolResult =
    {
        output.error match
        {
            case Some(message) => ToolResult(status = ToolStatus.Err(
                code = ErrorCode.InternalError,
                message = message,
                hints = List(
                    "Check that the URL is public and reachable.",
                    "Use web_search to find an alternate source if the page blocks automated access."
                )
            ))
            case None =>
                val timestampMs = System.currentTimeMillis()
                val hash = MessageDigest.getInstance("SHA-256")
                    .digest(s"${output.finalUrl}|$timestampMs|${System.nanoTime()}".getBytes(StandardCharsets.UTF_8))
                    .map("%02x".format(_)).mkString.take(16)
                val key = s"web_fetch_$hash.txt"
                val entry = ScratchEntry(
                    content      = output.fullContent,
                    sizeBytes    = output.fullContent.getBytes(StandardCharsets.UTF_8).length.toLong,
                    lineCount    = output.fullContent.count(_ == '\n') + 1,
                    sourcePath   = key,
                    lastModified = timestampMs,
                    storedAt     = timestampMs,
                    provenance   = ScratchProvenance.UntrustedWeb
                )
                val ref = ctx.data.scratchpad.store(key, entry)
                val bodyText =
                    if (output.content.isEmpty) "No readable text was extracted from this page."
                    else UntrustedContent.mark(output.content, output.finalUrl)
                val inlineTruncated = bodyText.length > Presentation.BODY_BUDGET_CHARS
                val body = ToolBody.Inline(
                    if (inlineTruncated) bodyText.take(Presentation.BODY_BUDGET_CHARS) else bodyText
                )
                val metadata = ListBuffer[(String, String)](
                    "url"         -> output.requestedUrl,
                    "finalUrl"    -> output.finalUrl,
                    "title"       -> output.title,
                    "contentType" -> output.contentType,
                    "chars"       -> output.fullContent.length.toString,
                    "stored"      -> ref,
                    UntrustedContent.MetadataKey -> "true"
                )
                output.pageCount.foreach(value => metadata += ("pages" -> value.toString))
                output.conversion.foreach(value => metadata += ("conversion" -> value))
                output.detectedType.foreach(value => metadata += ("detected_type" -> value))
                output.maxDimension.foreach(value => metadata += ("max_dimension" -> value.toString))
                output.citationPath.foreach { citation =>
                    metadata += ("citation_source" -> citation)
                    metadata ++= agentica.doc.PageAttribution.metadata(citation)
                }
                if (output.truncated || inlineTruncated) metadata += ("truncated" -> "true")
                ToolResult(
                    status   = ToolStatus.Ok,
                    metadata = ListMap(metadata.toSeq*),
                    body     = Some(body)
                )
        }
    }
}
