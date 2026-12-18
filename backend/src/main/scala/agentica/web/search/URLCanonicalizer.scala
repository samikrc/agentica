package agentica.web.search

import java.net.{URI, URLDecoder}
import java.nio.charset.StandardCharsets

/** Pure URL validation and normalization used before result deduplication. */
object URLCanonicalizer
{
    private val TrackingParameters = Set(
        "fbclid", "gclid", "dclid", "gbraid", "wbraid", "mc_cid", "mc_eid",
        "igshid", "msclkid", "yclid", "vero_id", "wickedid"
    )

    /**
     *  Decodes one percent-encoded query component.
     *  @param value  Raw query key or value.
     *  @return       UTF-8 decoded component.
     */
    private def decode(value: String): String =
        URLDecoder.decode(value, StandardCharsets.UTF_8)

    /**
     *  Percent-encodes one decoded query component while preserving RFC unreserved characters.
     *  Reserved characters such as `&` and `=` remain encoded, so a query value cannot
     *  change the parameter structure of the canonical URL.
     *  @param value  Decoded query key or value.
     *  @return       Percent-encoded query component.
     */
    private def encode(value: String): String =
    {
        val unreserved = ('a' to 'z').toSet ++ ('A' to 'Z').toSet ++ ('0' to '9').toSet ++ Set('-', '.', '_', '~')
        val out = new StringBuilder
        value.getBytes(StandardCharsets.UTF_8).foreach { byte =>
            val unsigned = byte & 0xff
            val asChar = unsigned.toChar
            if (unsigned < 128 && unreserved.contains(asChar)) out.append(asChar)
            else out.append(f"%%$unsigned%02X")
        }
        out.toString
    }

    /**
     *  Normalizes percent escapes in a raw URI path without decoding reserved characters.
     *  Encoded unreserved characters are decoded; all remaining escaped bytes use uppercase hex.
     *  @param rawPath  Raw URI path already validated by [[java.net.URI]].
     *  @return         Canonical raw path preserving structural separators and encoded reserved bytes.
     */
    private def normalizePathEscapes(rawPath: String): String =
    {
        val unreserved = ('a' to 'z').toSet ++ ('A' to 'Z').toSet ++ ('0' to '9').toSet ++ Set('-', '.', '_', '~')
        val out = new StringBuilder
        var index = 0
        while (index < rawPath.length)
        {
            if (rawPath.charAt(index) == '%' && index + 2 < rawPath.length)
            {
                val hex = rawPath.substring(index + 1, index + 3)
                val byte = Integer.parseInt(hex, 16)
                val asChar = byte.toChar
                if (unreserved.contains(asChar)) out.append(asChar)
                else out.append(f"%%$byte%02X")
                index += 3
            }
            else
            {
                val char = rawPath.charAt(index)
                val allowed = char < 128 && (unreserved.contains(char) || "!$&'()*+,;=:@/".contains(char))
                if (allowed) out.append(char)
                else
                {
                    char.toString.getBytes(StandardCharsets.UTF_8).foreach { byte =>
                        out.append(f"%%${byte & 0xff}%02X")
                    }
                }
                index += 1
            }
        }
        out.toString
    }

    /**
     *  Determines whether a query key is a known analytics/tracking parameter.
     *  @param key  Decoded query key.
     *  @return     `true` when the key should be removed from the canonical URL.
     */
    private def isTrackingParameter(key: String): Boolean =
    {
        val normalized = key.trim.toLowerCase
        normalized.startsWith("utm_") || TrackingParameters.contains(normalized)
    }

    /**
     *  Builds the percent-encoded canonical query string.
     *  Components are decoded once for tracking/blank checks and then encoded exactly
     *  once, preserving reserved characters inside values while sorting canonical pairs.
     *  @param rawQuery  Raw query component from the source URI.
     *  @return          Canonical encoded query string, or `null` when empty.
     */
    private def canonicalQuery(rawQuery: String): String =
    {
        if (rawQuery == null || rawQuery.isBlank) null
        else
        {
            val pairs = rawQuery.split("&").toList.flatMap { pair =>
                val separator = pair.indexOf('=')
                val rawKey   = if (separator >= 0) pair.substring(0, separator) else pair
                val rawValue = if (separator >= 0) pair.substring(separator + 1) else ""
                val key      = decode(rawKey)
                if (key.isBlank || isTrackingParameter(key)) None
                else Some(encode(key) + "=" + encode(decode(rawValue)))
            }
            val query = pairs.sorted.mkString("&")
            if (query.isEmpty) null else query
        }
    }

    /**
     *  Canonicalizes an HTTP(S) result URL for deduplication and display.
     *  The canonical form lowercases the scheme and host, strips `www.`, removes default
     *  ports, fragments, tracking parameters, redundant path segments, and trailing slashes.
     *  Query parameters are sorted so semantically equivalent URLs share one dedup key.
     *  @param raw  Raw URL returned by a search engine.
     *  @return     Canonical HTTP(S) URL, or `None` when the URL is absent, malformed,
     *              unsafe, or uses a non-web scheme.
     */
    def canonicalize(raw: String): Option[String] =
    {
        try
        {
            val trimmed = Option(raw).map(_.trim).getOrElse("")
            if (trimmed.isEmpty) None
            else
            {
                val input = if (trimmed.startsWith("//")) s"https:$trimmed" else trimmed
                val uri = new URI(input)
                val scheme = Option(uri.getScheme).map(_.toLowerCase).getOrElse("")
                if ((scheme != "http" && scheme != "https") || uri.getUserInfo != null) None
                else
                {
                    val rawHost = Option(uri.getHost).getOrElse("")
                    if (rawHost.isBlank) None
                    else
                    {
                        val host = rawHost.toLowerCase.stripPrefix("www.")
                        if (host.isBlank) None
                        else
                        {
                            val port = uri.getPort match
                            {
                                case -1                              => -1
                                case 80 if scheme == "http"          => -1
                                case 443 if scheme == "https"        => -1
                                case other                           => other
                            }
                            val rawPath = Option(uri.normalize().getRawPath).filter(_.nonEmpty).getOrElse("/")
                            val pathWithoutTrailing = normalizePathEscapes(rawPath).replaceAll("/+$", "") match
                            {
                                case ""    => "/"
                                case path  => path
                            }
                            val root = new URI(scheme, null, host, port, null, null, null).toASCIIString
                            val base = root + pathWithoutTrailing
                            val query = canonicalQuery(uri.getRawQuery)
                            Some(if (query == null) base else s"$base?$query")
                        }
                    }
                }
            }
        }
        catch case _: Exception => None
    }
}
