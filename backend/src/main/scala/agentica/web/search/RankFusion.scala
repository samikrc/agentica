package agentica.web.search

import scala.collection.mutable

/** Reciprocal-rank fusion for ranked result lists returned by independent engines. */
object RankFusion
{
    /** Standard RRF constant that dampens the influence of very high ranks. */
    val RankConstant = 60.0

    private case class Accumulator(
        result: SearchResult,
        score: Double,
        bestPosition: Int,
        firstIndex: Int
    )

    /**
     *  Chooses the better representative for duplicate canonical URLs.
     *  @param candidate  New duplicate occurrence.
     *  @param current    Current representative occurrence.
     *  @return           `true` when the candidate has better rank or a richer tied snippet.
     */
    private def prefer(candidate: SearchResult, current: SearchResult): Boolean =
    {
        if (candidate.position < current.position) true
        else if (candidate.position == current.position && candidate.snippet.length > current.snippet.length) true
        else false
    }

    /**
     *  Fuses ranked engine result lists, canonicalizing and deduplicating URLs.
     *  Every occurrence contributes RRF score, while the representative title, snippet,
     *  engine, and position come from the best-ranked occurrence. Final positions are
     *  renumbered one-based in fused rank order.
     *  @param resultLists  Ranked result lists in deterministic engine order.
     *  @param maxResults   Maximum number of fused results to return.
     *  @return             Deduplicated results ordered by descending fused score.
     */
    def fuse(resultLists: List[List[SearchResult]], maxResults: Int): List[SearchResult] =
    {
        if (maxResults <= 0) Nil
        else
        {
            val grouped = mutable.LinkedHashMap.empty[String, Accumulator]
            var inputIndex = 0
            resultLists.foreach { results =>
                results.foreach { result =>
                    val canonical = URLCanonicalizer.canonicalize(result.url)
                    canonical.foreach { url =>
                        val position = math.max(1, result.position)
                        val contribution = 1.0 / (RankConstant + position)
                        val normalizedResult = result.copy(url = url)
                        grouped.updateWith(url) {
                            case None =>
                                Some(Accumulator(normalizedResult, contribution, position, inputIndex))
                            case Some(existing) =>
                                val representative =
                                    if (prefer(normalizedResult, existing.result)) normalizedResult
                                    else existing.result
                                Some(existing.copy(
                                    result       = representative,
                                    score        = existing.score + contribution,
                                    bestPosition = math.min(existing.bestPosition, position)
                                ))
                        }
                    }
                    inputIndex += 1
                }
            }

            grouped.values.toList
                .sortBy(acc => (-acc.score, acc.bestPosition, acc.firstIndex, acc.result.url))
                .take(maxResults)
                .zipWithIndex
                .map { case (acc, index) => acc.result.copy(position = index + 1) }
        }
    }
}
