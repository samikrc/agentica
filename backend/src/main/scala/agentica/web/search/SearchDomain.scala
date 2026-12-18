package agentica.web.search

import java.net.{IDN, URI}
import scala.util.control.NonFatal

/**
 *  Validation and matching helpers for domain-restricted web searches.
 */
object SearchDomain
{
    private val SitePattern = "(?i)(?:^|\\s)site:([^\\s]+)".r
    private val LabelPattern = "[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?".r

    /**
     *  Extracts the first `site:` restriction from a query.
     *  @param query  Search query.
     *  @return       Raw domain following `site:`, when present.
     */
    def siteInQuery(query: String): Option[String] =
        SitePattern.findFirstMatchIn(Option(query).getOrElse("")).map(_.group(1))

    /**
     *  Normalizes a domain or URL into a lower-case ASCII hostname.
     *  @param raw  User-supplied domain, hostname, or URL.
     *  @return     Normalized hostname, or `None` when the input is not a valid domain.
     */
    def normalize(raw: String): Option[String] =
    {
        val trimmed = Option(raw).getOrElse("").trim
        if (trimmed.isEmpty || trimmed.contains("*")) None
        else
        {
            val host =
                try
                {
                    if (trimmed.contains("://")) Option(URI.create(trimmed).getHost).getOrElse("")
                    else trimmed.takeWhile(character => character != '/' && character != '?' && character != '#')
                        .stripPrefix("[")
                        .stripSuffix("]")
                        .takeWhile(_ != ':')
                }
                catch case NonFatal(_) => ""
            val ascii =
                try Option(IDN.toASCII(host.stripSuffix("."))).getOrElse("")
                catch case NonFatal(_) => ""
            val lowered = ascii.toLowerCase(java.util.Locale.ROOT)
            val labels = lowered.split("\\.", -1).toList
            if (lowered.nonEmpty && lowered.length <= 253 &&
                lowered.forall(character => character.isLetterOrDigit || character == '-' || character == '.') &&
                labels.forall(label => label.nonEmpty && label.length <= 63 &&
                    LabelPattern.pattern.matcher(label).matches()))
            {
                Some(lowered)
            }
            else None
        }
    }

    /**
     *  Reports whether a result host is the requested domain or one of its subdomains.
     *  @param url     Result URL.
     *  @param domain  Normalized requested domain.
     *  @return        `true` when the URL host belongs to the domain.
     */
    def matches(url: String, domain: String): Boolean =
    {
        val host =
            try Option(URI.create(url).getHost).getOrElse("")
            catch case NonFatal(_) => ""
        val normalized = host.stripSuffix(".").toLowerCase(java.util.Locale.ROOT)
        normalized == domain || normalized.endsWith("." + domain)
    }

    /**
     *  Adds a `site:` restriction to a query when it does not already contain one.
     *  @param query   Search query.
     *  @param domain  Normalized domain restriction.
     *  @return        Query carrying the restriction.
     */
    def restrictQuery(query: String, domain: String): String =
        if (siteInQuery(query).nonEmpty) query else s"$query site:$domain"
}
