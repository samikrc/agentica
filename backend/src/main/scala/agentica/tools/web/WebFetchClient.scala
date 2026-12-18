package agentica.tools.web

import java.net.{InetAddress, URI}
import scala.util.control.NonFatal

/**
 *  Classified web-fetch failure safe to return to the agent.
 *  @param message  Short human-readable diagnostic.
 */
case class WebFetchFailure(message: String)

/**
 *  One bounded HTTP response returned by a [[WebFetchClient]].
 *  @param finalUrl     URL after redirects.
 *  @param statusCode   Final HTTP status.
 *  @param contentType  Response media type without parameters.
 *  @param body         Response bytes, bounded by the client.
 */
case class WebFetchResponse(
    finalUrl: URI,
    statusCode: Int,
    contentType: String,
    body: Array[Byte]
)

/** Contract for a bounded HTTP GET client used by [[WebFetch]]. */
trait WebFetchClient
{
    /**
     *  Fetches one public HTTP or HTTPS resource.
     *  @param url  Requested URL.
     *  @return     Bounded response or a classified failure.
     */
    def fetch(url: URI): Either[WebFetchFailure, WebFetchResponse]
}

/**
 *  Rejects URLs that could reach loopback, private, link-local, or metadata services.
 *  @param allowPrivateAddresses  Test-only escape hatch for local servers.
 */
case class UrlGuard(allowPrivateAddresses: Boolean = false)
{
    private val BlockedHostSuffixes = List(".local", ".internal", ".localhost")
    private val BlockedHosts = Set("localhost", "metadata.google.internal")

    /**
     *  Validates one URL before a request or redirect.
     *  @param uri  Candidate URL.
     *  @return     The URL when safe, otherwise a safe failure.
     */
    def validate(uri: URI): Either[WebFetchFailure, URI] =
    {
        try
        {
            val scheme = Option(uri.getScheme).map(_.toLowerCase).getOrElse("")
            val host = Option(uri.getHost).map(_.stripPrefix("[").stripSuffix("]")).getOrElse("")
            if (scheme != "http" && scheme != "https") {
                Left(WebFetchFailure("Only http and https URLs are supported"))
            }
            else if (host.isEmpty) {
                Left(WebFetchFailure("URL must include a hostname"))
            }
            else if (uri.getUserInfo != null) {
                Left(WebFetchFailure("URLs with embedded credentials are not supported"))
            }
            else if (BlockedHosts.contains(host.toLowerCase) || BlockedHostSuffixes.exists(host.toLowerCase.endsWith)) {
                Left(WebFetchFailure("URL host is not a public web address"))
            }
            else if (!allowPrivateAddresses)
            {
                val addresses = InetAddress.getAllByName(host).toList
                if (addresses.isEmpty || addresses.exists(isPrivate)) {
                    Left(WebFetchFailure("URL host resolves to a private or local address"))
                }
                else Right(uri)
            }
            else Right(uri)
        }
        catch
        {
            case NonFatal(_) => Left(WebFetchFailure("URL host could not be resolved"))
        }
    }

    /**
     *  Reports whether an address is loopback, private, link-local, multicast, or unspecified.
     *  @param address  Resolved address.
     *  @return         `true` when the address must not be fetched.
     */
    private def isPrivate(address: InetAddress): Boolean =
    {
        val bytes = address.getAddress
        val uniqueLocalV6 = bytes.length == 16 && (bytes(0) & 0xfe) == 0xfc
        address.isAnyLocalAddress ||
            address.isLoopbackAddress ||
            address.isLinkLocalAddress ||
            address.isSiteLocalAddress ||
            address.isMulticastAddress ||
            uniqueLocalV6
    }
}

/**
 *  HTTP client with manual redirect validation, response-size limits, and content-type filtering.
 *  @param guard  URL safety guard applied to the initial URL and every redirect.
 */
class HttpWebFetchClient(guard: UrlGuard = UrlGuard()) extends WebFetchClient
{
    /**
     *  Fetches one URL while validating every redirect destination.
     *  @param url  Requested URL.
     *  @return     Bounded response or a classified failure.
     */
    override def fetch(url: URI): Either[WebFetchFailure, WebFetchResponse] =
    {
        var current = url
        var redirects = 0
        while (redirects <= HttpWebFetchClient.MaxRedirects)
        {
            guard.validate(current) match
            {
                case Left(failure) => return Left(failure)
                case Right(_)      => ()
            }
            try
            {
                val response = requests.get(
                    url = current.toString,
                    headers = Map(
                        "Accept"          -> "text/html,application/xhtml+xml,application/pdf,text/plain,application/json,application/xml;q=0.9,*/*;q=0.5",
                        "Accept-Language" -> "en-US,en;q=0.9",
                        "User-Agent"      -> "Agentica/1.0"
                    ),
                    readTimeout = HttpWebFetchClient.ReadTimeoutMs,
                    connectTimeout = HttpWebFetchClient.ConnectTimeoutMs,
                    maxRedirects = 0,
                    check = false
                )
                if (HttpWebFetchClient.RedirectStatuses.contains(response.statusCode)) {
                    header(response.headers, "Location") match
                    {
                        case None => return Left(WebFetchFailure(s"HTTP ${response.statusCode} redirect had no Location header"))
                        case Some(location) =>
                            current = current.resolve(location)
                            redirects += 1
                    }
                }
                else if (response.statusCode < 200 || response.statusCode >= 300) {
                    return Left(WebFetchFailure(s"HTTP ${response.statusCode} from ${current.getHost}"))
                }
                else
                {
                    val contentType = header(response.headers, "Content-Type")
                        .map(_.split(";").headOption.getOrElse("").trim.toLowerCase)
                        .filter(_.nonEmpty)
                        .getOrElse("text/html")
                    val declaredLength = header(response.headers, "Content-Length").flatMap(_.toLongOption)
                    if (declaredLength.exists(_ > HttpWebFetchClient.MaxResponseBytes)) {
                        return Left(WebFetchFailure(s"Response exceeds ${HttpWebFetchClient.MaxResponseBytes} bytes"))
                    }
                    if (response.bytes.length > HttpWebFetchClient.MaxResponseBytes) {
                        return Left(WebFetchFailure(s"Response exceeds ${HttpWebFetchClient.MaxResponseBytes} bytes"))
                    }
                    val documentFallback =
                        contentType == "application/octet-stream" && RemoteDocumentIngestion.hasDocumentExtension(current)
                    if (!documentFallback && !HttpWebFetchClient.SupportedContentTypes.exists(mediaType =>
                        contentType == mediaType || contentType.endsWith("+" + mediaType.split("/").lastOption.getOrElse(""))))
                    {
                        return Left(WebFetchFailure(s"Unsupported content type '$contentType'"))
                    }
                    return Right(WebFetchResponse(current, response.statusCode, contentType, response.bytes))
                }
            }
            catch
            {
                case NonFatal(error) =>
                    val message = Option(error.getMessage).getOrElse(error.getClass.getSimpleName).take(180)
                    return Left(WebFetchFailure(s"Fetch failed: $message"))
            }
        }
        Left(WebFetchFailure(s"Too many redirects (maximum ${HttpWebFetchClient.MaxRedirects})"))
    }

    /**
     *  Looks up a response header case-insensitively.
     *  @param headers  Response headers.
     *  @param name     Header name.
     *  @return         First header value, when present.
     */
    private def header(headers: Map[String, Seq[String]], name: String): Option[String] =
        headers.collectFirst {
            case (key, values) if key.equalsIgnoreCase(name) && values.nonEmpty => values.head
        }
}

/** Constants for [[HttpWebFetchClient]]. */
object HttpWebFetchClient
{
    /** Per-request read timeout in milliseconds. */
    val ReadTimeoutMs = 8000
    /** Per-request connect timeout in milliseconds. */
    val ConnectTimeoutMs = 3000
    /** Maximum redirects followed after validation. */
    val MaxRedirects = 3
    /** Maximum response body retained. */
    val MaxResponseBytes = 2L * 1024L * 1024L
    /** Redirect status codes followed manually. */
    val RedirectStatuses = Set(301, 302, 303, 307, 308)
    /** Content types accepted by the extractor. */
    val SupportedContentTypes = Set(
        "text/html",
        "application/xhtml+xml",
        "text/plain",
        "application/json",
        "application/xml",
        "text/xml",
        "application/pdf",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation"
    )
}
