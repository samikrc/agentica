package agentica.tools.web

import java.net.{InetAddress, URI, URL}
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

/**
 *  Canonicalizes fetch targets so the host vetted by [[URLGuard]] is the host
 *  dialed by `requests-scala`.
 */
object WebFetchClient
{
    /**
     *  Parses `raw` with both [[java.net.URI]] and [[java.net.URL]], requires
     *  them to agree on the host, and returns a canonical URI for dispatch.
     *  @param raw  Raw absolute URL supplied by the agent or a redirect.
     *  @return     Canonical URI, or a fail-closed parser-agreement failure.
     */
    def canonicalTarget(raw: String): Either[WebFetchFailure, URI] =
    {
        if (Option(raw).exists(_.contains('\\'))) Left(WebFetchFailure("URL contains a backslash"))
        else agree(raw).flatMap { case (uri, host) =>
            if (isNonCanonicalNumericHost(host))
                Left(WebFetchFailure("URL host uses a non-canonical numeric form"))
            else
                rebuild(uri, host).flatMap { canonical =>
                    agree(canonical.toString) match
                    {
                        case Right((_, reparsedHost)) if reparsedHost == host => Right(canonical)
                        case Right(_) => Left(WebFetchFailure("URL host is not stable after canonicalization"))
                        case Left(failure) => Left(failure)
                    }
                }
        }
    }

    /**
     *  Parses one URL with both parsers and checks their host agreement.
     *  @param raw  Raw URL.
     *  @return     Original URI plus its canonical host, or a safe failure.
     */
    private def agree(raw: String): Either[WebFetchFailure, (URI, String)] =
        try
        {
            val uri = URI.create(raw)
            val url = new URL(raw)
            val uriScheme = Option(uri.getScheme).map(_.toLowerCase).getOrElse("")
            val urlScheme = Option(url.getProtocol).map(_.toLowerCase).getOrElse("")
            val uriHost = parserHost(uri.getHost)
            val urlHost = parserHost(url.getHost)
            if (uriScheme != "http" && uriScheme != "https")
                Left(WebFetchFailure("Only http and https URLs are supported"))
            else if (uriScheme != urlScheme)
                Left(WebFetchFailure("URL scheme is ambiguous between URI and URL parsers"))
            else if (uri.getUserInfo != null || url.getUserInfo != null)
                Left(WebFetchFailure("URLs with embedded credentials are not supported"))
            else if (uriHost.isEmpty || urlHost.isEmpty)
                Left(WebFetchFailure("URL must include a hostname"))
            else if (uriHost != urlHost)
                Left(WebFetchFailure("URL host is ambiguous between URI and URL parsers"))
            else Right((uri, uriHost))
        }
        catch case NonFatal(_) => Left(WebFetchFailure("URL is not a valid absolute URL"))

    /**
     *  Rebuilds a URI with a lowercased, trailing-dot-free host while preserving
     *  raw path, query, and fragment encoding.
     *  @param uri   Parsed URI.
     *  @param host  Canonical host.
     *  @return      Canonical URI, or a safe failure when reconstruction fails.
     */
    private def rebuild(uri: URI, host: String): Either[WebFetchFailure, URI] =
        try
        {
            val scheme = Option(uri.getScheme).map(_.toLowerCase).getOrElse("")
            val uriHost = if (host.contains(":")) s"[$host]" else host
            val port = if (uri.getPort >= 0) s":${uri.getPort}" else ""
            val path = Option(uri.getRawPath).getOrElse("")
            val query = Option(uri.getRawQuery).map("?" + _).getOrElse("")
            val fragment = Option(uri.getRawFragment).map("#" + _).getOrElse("")
            Right(URI.create(s"$scheme://$uriHost$port$path$query$fragment"))
        }
        catch case NonFatal(_) => Left(WebFetchFailure("URL could not be canonicalized"))

    /**
     *  Normalizes one parser's host for comparison.
     *  @param host  Raw host from `URI` or `URL`.
     *  @return      Lowercase host without IPv6 brackets or a trailing dot.
     */
    private def parserHost(host: String): String =
        Option(host).getOrElse("").trim
            .stripPrefix("[").stripSuffix("]")
            .toLowerCase
            .stripSuffix(".")

    /**
     *  Rejects resolver-dependent numeric host spellings.
     *  Standard dotted IPv4 remains valid and is classified by [[URLGuard]].
     *  @param host  Canonical host.
     *  @return      `true` for decimal, hex, octal, or short dotted numeric forms.
     */
    private def isNonCanonicalNumericHost(host: String): Boolean =
    {
        val lower = host.toLowerCase
        val parts = lower.split("\\.", -1).toList
        val allNumeric = parts.nonEmpty && parts.forall(_.matches("[0-9]+"))
        val hexPart = parts.exists(_.matches("0x[0-9a-f]+"))
        val leadingZero = parts.exists(part => part.length > 1 && part.startsWith("0"))
        lower.matches("[0-9]+") ||
            lower.matches("0x[0-9a-f]+") ||
            hexPart ||
            (allNumeric && parts.length != 4) ||
            (allNumeric && leadingZero)
    }
}

/** Contract for a bounded HTTP GET client used by [[WebFetch]]. */
trait WebFetchClient
{
    /**
     *  Fetches one public HTTP or HTTPS resource.
     *  @param url  Requested URL.
     *  @return     Bounded response or a classified failure.
     */
    def fetch(url: URI): Either[WebFetchFailure, WebFetchResponse]

    /**
     *  Fetches one public HTTP or HTTPS resource while constraining redirects.
     *  The default delegates to [[fetch]] so simple test clients remain valid.
     *  @param url          Requested URL.
     *  @param allowedHost  Optional exact host allowed after redirects.
     *  @return             Bounded response or a classified failure.
     */
    def fetch(url: URI, allowedHost: Option[String]): Either[WebFetchFailure, WebFetchResponse] =
        fetch(url)

    /**
     *  Fetches one resource while constraining redirect scheme and host.
     *  @param url            Requested URL.
     *  @param allowedHost    Optional exact host allowed after redirects.
     *  @param allowedScheme  Optional exact scheme allowed after redirects.
     *  @return               Bounded response or a classified failure.
     */
    def fetch(
        url:           URI,
        allowedHost:   Option[String],
        allowedScheme: Option[String]
    ): Either[WebFetchFailure, WebFetchResponse] =
        fetch(url, allowedHost)
}

/**
 *  Rejects URLs that could reach loopback, private, link-local, or metadata services.
 *  @param allowPrivateAddresses  Test-only escape hatch for local servers.
 */
case class URLGuard(allowPrivateAddresses: Boolean = false)
{
    private val BlockedHostSuffixes = List(".local", ".internal", ".localhost")
    private val BlockedHosts = Set(
        "localhost",
        "metadata.google.internal",
        "metadata.google.com",
        "metadata.azure.com",
        "169.254.169.254",
        "100.100.100.200"
    )

    /**
     *  Validates one URL before a request or redirect.
     *  @param uri  Candidate URL.
     *  @return     The canonical URL when safe, otherwise a safe failure.
     */
    def validate(uri: URI): Either[WebFetchFailure, URI] =
        WebFetchClient.canonicalTarget(uri.toString) match
        {
            case Left(failure) => Left(failure)
            case Right(canonical) =>
                try
                {
                    val host = Option(canonical.getHost).getOrElse("")
                        .stripPrefix("[").stripSuffix("]").toLowerCase
                    if (BlockedHosts.contains(host) || BlockedHostSuffixes.exists(host.endsWith)) {
                        Left(WebFetchFailure("URL host is not a public web address"))
                    }
                    else if (!allowPrivateAddresses)
                    {
                        val addresses = InetAddress.getAllByName(host).toList
                        if (addresses.isEmpty || addresses.exists(isPrivate)) {
                            Left(WebFetchFailure("URL host resolves to a private or local address"))
                        }
                        else Right(canonical)
                    }
                    else Right(canonical)
                }
                catch
                {
                    case NonFatal(_) => Left(WebFetchFailure("URL host could not be resolved"))
                }
        }

    /**
     *  Reports whether a resolved address is outside the publicly routable space.
     *  @param address  Resolved address.
     *  @return         `true` when the address must not be fetched.
     */
    private def isPrivate(address: InetAddress): Boolean =
    {
        val bytes = address.getAddress
        if (bytes.length == 4) isBlockedIPv4(bytes)
        else if (bytes.length == 16)
            embeddedIPv4(bytes) match
            {
                case Some(mapped) => isBlockedIPv4(mapped)
                case None         => BlockedIPv6.exists(_.matches(bytes))
            }
        else true
    }

    /**
     *  Reports whether an IPv4 address falls in a non-public range.
     *  @param bytes  Four address bytes.
     *  @return       `true` when the address must not be fetched.
     */
    private def isBlockedIPv4(bytes: Array[Byte]): Boolean =
    {
        val value = ipv4Value(bytes)
        if (value == CIDR4Anycast9 || value == CIDR4Anycast10) false
        else BlockedIPv4.exists(range => (value & range.mask) == range.network)
    }

    /**
     *  Extracts an embedded IPv4 address from a transition or mapped IPv6 form.
     *  @param bytes  Sixteen address bytes.
     *  @return       Embedded IPv4 bytes, when present.
     */
    private def embeddedIPv4(bytes: Array[Byte]): Option[Array[Byte]] =
    {
        if (bytes.length != 16) None
        else if (isMappedIPv4(bytes) || isNat64(bytes) || isIPv4Compatible(bytes))
            Some(bytes.slice(12, 16))
        else if (is6to4(bytes)) Some(bytes.slice(2, 6))
        else None
    }

    /**
     *  Reports whether the address uses the IPv4-mapped `::ffff:0:0/96` prefix.
     *  @param bytes  Sixteen address bytes.
     *  @return       `true` for an IPv4-mapped address.
     */
    private def isMappedIPv4(bytes: Array[Byte]): Boolean =
        bytes.take(10).forall(byte => (byte & 0xff) == 0) &&
            (bytes(10) & 0xff) == 0xff &&
            (bytes(11) & 0xff) == 0xff

    /**
     *  Reports whether the address uses the NAT64 `64:ff9b::/96` prefix.
     *  @param bytes  Sixteen address bytes.
     *  @return       `true` for a NAT64 address.
     */
    private def isNat64(bytes: Array[Byte]): Boolean =
        (bytes(0) & 0xff) == 0x00 &&
            (bytes(1) & 0xff) == 0x64 &&
            (bytes(2) & 0xff) == 0xff &&
            (bytes(3) & 0xff) == 0x9b &&
            bytes.slice(4, 12).forall(byte => (byte & 0xff) == 0)

    /**
     *  Reports whether the address uses the 6to4 `2002::/16` prefix.
     *  @param bytes  Sixteen address bytes.
     *  @return       `true` for a 6to4 address.
     */
    private def is6to4(bytes: Array[Byte]): Boolean =
        (bytes(0) & 0xff) == 0x20 && (bytes(1) & 0xff) == 0x02

    /**
     *  Reports whether the address uses the IPv4-compatible `::/96` form.
     *  @param bytes  Sixteen address bytes.
     *  @return       `true` for an IPv4-compatible address.
     */
    private def isIPv4Compatible(bytes: Array[Byte]): Boolean =
        bytes.take(12).forall(byte => (byte & 0xff) == 0)

    /**
     *  Converts four bytes to an unsigned IPv4 integer.
     *  @param bytes  Four address bytes.
     *  @return       Unsigned 32-bit value in a `Long`.
     */
    private def ipv4Value(bytes: Array[Byte]): Long =
        bytes.take(4).foldLeft(0L)((value, byte) => (value << 8) | (byte & 0xffL))

    /**
     *  Builds an IPv4 CIDR matcher.
     *  @param address  Network address.
     *  @param prefix   Prefix length.
     *  @return         Matching range.
     */
    private def parseCIDR4(address: String, prefix: Int): CIDR4 =
    {
        val network = InetAddress.ofLiteral(address).getAddress
        require(network.length == 4, s"not an IPv4 network: $address")
        val mask = if (prefix == 0) 0L else (0xffffffffL << (32 - prefix)) & 0xffffffffL
        CIDR4(ipv4Value(network) & mask, mask)
    }

    /**
     *  Builds an IPv6 CIDR matcher.
     *  @param address  Network address.
     *  @param prefix   Prefix length.
     *  @return         Matching range.
     */
    private def parseCIDR6(address: String, prefix: Int): CIDR6 =
    {
        val network = InetAddress.ofLiteral(address).getAddress
        require(network.length == 16, s"not an IPv6 network: $address")
        val masked = network.clone()
        var index = 0
        while (index < 16)
        {
            val bits = math.max(0, math.min(8, prefix - index * 8))
            if (bits < 8) masked(index) = (masked(index) & ((0xff << (8 - bits)) & 0xff)).toByte
            index += 1
        }
        CIDR6(masked, prefix)
    }

    private case class CIDR4(network: Long, mask: Long)
    private case class CIDR6(network: Array[Byte], prefix: Int)
    {
        /** Tests whether sixteen IPv6 address bytes fall inside this CIDR range. */
        def matches(bytes: Array[Byte]): Boolean =
        {
            val full = prefix / 8
            val remainder = prefix % 8
            if (bytes.length != 16 || full > 16) false
            else if (!bytes.take(full).sameElements(network.take(full))) false
            else if (remainder == 0) true
            else
            {
                val mask = (0xff << (8 - remainder)) & 0xff
                (bytes(full) & mask) == (network(full) & mask)
            }
        }
    }

    private val CIDR4Anycast9 = ipv4Value(Array[Byte](192.toByte, 0, 0, 9))
    private val CIDR4Anycast10 = ipv4Value(Array[Byte](192.toByte, 0, 0, 10))
    private val BlockedIPv4 = List(
        parseCIDR4("0.0.0.0", 8),
        parseCIDR4("10.0.0.0", 8),
        parseCIDR4("100.64.0.0", 10),
        parseCIDR4("127.0.0.0", 8),
        parseCIDR4("169.254.0.0", 16),
        parseCIDR4("172.16.0.0", 12),
        parseCIDR4("192.0.0.0", 24),
        parseCIDR4("192.0.2.0", 24),
        parseCIDR4("192.88.99.0", 24),
        parseCIDR4("192.168.0.0", 16),
        parseCIDR4("198.18.0.0", 15),
        parseCIDR4("198.51.100.0", 24),
        parseCIDR4("203.0.113.0", 24),
        parseCIDR4("224.0.0.0", 4),
        parseCIDR4("240.0.0.0", 4)
    )
    private val BlockedIPv6 = List(
        parseCIDR6("::", 128),
        parseCIDR6("::1", 128),
        parseCIDR6("64:ff9b:1::", 48),
        parseCIDR6("100::", 64),
        parseCIDR6("2001::", 32),
        parseCIDR6("2001:2::", 48),
        parseCIDR6("2001:10::", 28),
        parseCIDR6("2001:20::", 28),
        parseCIDR6("2001:db8::", 32),
        parseCIDR6("3fff::", 20),
        parseCIDR6("5f00::", 16),
        parseCIDR6("fc00::", 7),
        parseCIDR6("fe80::", 10),
        parseCIDR6("fec0::", 10),
        parseCIDR6("ff00::", 8)
    )
}

/**
 *  HTTP client with manual redirect validation, response-size limits, and content-type filtering.
 *  @param guard  URL safety guard applied to the initial URL and every redirect.
 */
class HttpWebFetchClient(guard: URLGuard = URLGuard()) extends WebFetchClient
{
    /**
     *  Fetches one URL while validating every redirect destination.
     *  @param url  Requested URL.
     *  @return     Bounded response or a classified failure.
     */
    override def fetch(url: URI): Either[WebFetchFailure, WebFetchResponse] =
        fetch(url, None, None)

    override def fetch(url: URI, allowedHost: Option[String]): Either[WebFetchFailure, WebFetchResponse] =
        fetch(url, allowedHost, None)

    override def fetch(
        url:           URI,
        allowedHost:   Option[String],
        allowedScheme: Option[String]
    ): Either[WebFetchFailure, WebFetchResponse] =
    {
        var current = url
        var redirects = 0
        while (redirects <= HttpWebFetchClient.MaxRedirects)
        {
            guard.validate(current) match
            {
                case Left(failure)   => return Left(failure)
                case Right(canonical) => current = canonical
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
                            WebFetchClient.canonicalTarget(current.toString) match
                            {
                                case Left(failure) => return Left(failure)
                                case Right(canonical) => current = canonical
                            }
                            val actualScheme = Option(current.getScheme).map(_.toLowerCase).getOrElse("")
                            if (allowedScheme.exists(_ != actualScheme)) {
                                return Left(WebFetchFailure(
                                    s"Redirected to an unapproved scheme: $actualScheme. Fetch the final URL explicitly to approve it."
                                ))
                            }
                            val actualHost = DomainTrust.canonicalHost(Option(current.getHost).getOrElse(""))
                            if (allowedHost.exists(_ != actualHost)) {
                                return Left(WebFetchFailure(
                                    s"Redirected to an unapproved domain: $actualHost. Fetch the final URL explicitly to approve it."
                                ))
                            }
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
