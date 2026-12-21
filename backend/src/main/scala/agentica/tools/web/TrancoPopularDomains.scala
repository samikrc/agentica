package agentica.tools.web

import java.nio.charset.StandardCharsets
import java.util.zip.ZipInputStream
import scala.io.Source
import scala.util.Using
import scala.util.control.NonFatal

/**
 *  Lazily loads the embedded Tranco top-10,000 domain seed.
 *  The resource is a zipped `rank,domain` CSV; it is inflated on the first
 *  lookup and retained for the process lifetime. Popularity only suppresses
 *  the first-seen-domain prompt; it does not bypass any other safety check.
 */
object TrancoPopularDomains
{
    private val Resource = "/web/tranco-top-10k.csv.zip"

    private lazy val domains: Set[String] = load()

    /**
     *  Reports whether a host is in the embedded popular-domain seed.
     *  Matching is exact after canonicalization, so a popular registrable
     *  domain does not automatically trust arbitrary subdomains.
     *  @param host  Raw host name.
     *  @return      `true` when the canonical host is in the seed.
     */
    def isPopular(host: String): Boolean =
        domains.contains(DomainTrust.canonicalHost(host))

    /**
     *  Inflates and parses the embedded CSV.
     *  @return  Canonical popular domains, or an empty set when the resource is
     *           unavailable or malformed.
     */
    private def load(): Set[String] =
    {
        try
        {
            Option(getClass.getResourceAsStream(Resource)) match
            {
                case None => Set.empty
                case Some(stream) =>
                    Using.resource(stream) { raw =>
                        Using.resource(new ZipInputStream(raw)) { zip =>
                            Option(zip.getNextEntry) match
                            {
                                case None => Set.empty
                                case Some(_) =>
                                    val source = Source.fromInputStream(zip, StandardCharsets.UTF_8.name)
                                    try
                                    {
                                        source.getLines()
                                            .flatMap(line => line.split(",", 2).lift(1))
                                            .flatMap(DomainTrust.normalizeEntry)
                                            .toSet
                                    }
                                    finally source.close()
                            }
                        }
                    }
            }
        }
        catch case NonFatal(_) => Set.empty
    }
}
