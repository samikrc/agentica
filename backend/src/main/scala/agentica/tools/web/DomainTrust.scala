package agentica.tools.web

/**
 *  Normalizes and matches web domain names used for permission suppression.
 *  Popularity is not a security signal; callers still enforce SSRF, redirect,
 *  suspicious-URL, and document-download checks.
 */
object DomainTrust
{
    private val UrlPattern = """(?i)\bhttps?://[^\s<>"']+""".r
    private val BareHostPattern =
        """(?i)(?<![\w@.-])(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}(?::\d{1,5})?(?![\w-])""".r
    private val FileExtensions = Set(
        "pdf", "doc", "docx", "ppt", "pptx", "xls", "xlsx", "txt", "md", "csv",
        "json", "html", "htm", "xml", "zip", "gz", "png", "jpg", "jpeg", "gif",
        "svg", "webp", "mp3", "mp4", "mov", "avi"
    )

    /**
     *  Canonicalizes a host for grant keys and trust matching.
     *  Lowercases, strips a trailing dot, and folds a leading `www.`.
     *  @param host  Raw host name.
     *  @return      Canonical host, or an empty string when no host remains.
     */
    def canonicalHost(host: String): String =
    {
        val lower = Option(host).getOrElse("").trim.toLowerCase.stripSuffix(".")
        if (lower.startsWith("www.")) lower.drop(4) else lower
    }

    /**
     *  Normalizes a user entry or URL to a canonical host.
     *  @param raw  Domain, host:port, or absolute URL.
     *  @return     Canonical host when the input contains a plausible domain.
     */
    def normalizeEntry(raw: String): Option[String] =
    {
        val trimmed = Option(raw).getOrElse("").trim.stripSuffix(".")
        if (trimmed.isEmpty) None
        else
        {
            val afterScheme =
                val marker = trimmed.indexOf("://")
                if (marker >= 0) trimmed.substring(marker + 3) else trimmed
            val authority = afterScheme.takeWhile(char => char != '/' && char != '?' && char != '#')
            val hostPort  = authority.split("@").lastOption.getOrElse(authority)
            val host      = if (hostPort.startsWith("[")) "" else hostPort.takeWhile(_ != ':')
            val canonical = canonicalHost(host)
            if (canonical.contains(".") && canonical.matches("[a-z0-9.-]+")) Some(canonical) else None
        }
    }

    /**
     *  Matches a host against user-configured trusted domains.
     *  An entry covers itself and its subdomains; `evil-example.com` does not
     *  match `example.com`.
     *  @param host     Canonical host.
     *  @param entries  Canonical trusted-domain entries.
     *  @return         `true` when an entry covers the host.
     */
    def matchesConfigured(host: String, entries: Set[String]): Boolean =
    {
        val canonical = canonicalHost(host)
        canonical.nonEmpty && entries.exists { entry =>
            entry.nonEmpty && (canonical == entry || canonical.endsWith("." + entry))
        }
    }

    /**
     *  Extracts domains explicitly named in user text.
     *  Absolute URLs and bare host names are accepted; file names such as
     *  `report.pdf` are ignored.
     *  @param text  User message text.
     *  @return      Canonical domains named in the text.
     */
    def domainsInText(text: String): Set[String] =
    {
        val raw = Option(text).getOrElse("")
        val fromUrls = UrlPattern.findAllIn(raw).flatMap(normalizeEntry).toSet
        val fromBare = BareHostPattern.findAllIn(raw).flatMap(normalizeEntry)
            .filterNot(isFileLike).toSet
        fromUrls ++ fromBare
    }

    /**
     *  Reports whether a host's final label is a common file extension.
     *  @param host  Canonical host.
     *  @return      `true` for file-like names.
     */
    private def isFileLike(host: String): Boolean =
        host.split("\\.").lastOption.exists(FileExtensions.contains)
}
