package agentica.misctests

import agentica.misctests.VLMCompareTest.{aggregateUsage, saveResults, CompareOptions}
import org.scalatest.funsuite.AnyFunSuite
import java.nio.file.Files

/**
 *  Unit tests for the usage aggregation and `results.json` serialization of the
 *  VLM comparison sweep. No model calls are made.
 */
class VLMCompareResultsTest extends AnyFunSuite
{
    /** Builds a minimal completed result carrying the supplied per-page usage. */
    private def result(usages: List[PageUsage]): SweepResult =
        SweepResult("doc", "model-a", 150, 1650, timedOut = false,
            totalChars = 100, totalWords = 20, totalTimeMs = 1000L, avgTimePerPageMs = 250L,
            wordCountRatio = 0.9, tokenOverlap = 0.8, headingCount = 2, tableRowCount = 3,
            nonEmptyRatio = 1.0, notes = "", status = "completed", model = "model-a")
            .withUsage(usages, usages.size)

    /** Runs `f` with a fresh temp directory that is deleted afterwards. */
    private def withDir[A](f: java.nio.file.Path => A): A =
    {
        val dir = Files.createTempDirectory("vlm-results-test")
        try f(dir)
        finally
            if (Files.exists(dir))
                Files.walk(dir).sorted(java.util.Comparator.reverseOrder())
                    .forEach(p => Files.deleteIfExists(p))
    }

    test("aggregateUsage sums reported counts and averages per page") {
        val usages = List(PageUsage(1, Some(100), Some(10), 5L, Some("stop")),
                          PageUsage(2, Some(200), Some(20), 7L, Some("stop")))
        val (prompt, completion, perPage, truncated) = aggregateUsage(usages, 2)
        assert(prompt == Some(300))
        assert(completion == Some(30))
        assert(perPage.contains(165.0))
        assert(truncated == 0)
    }

    test("aggregateUsage keeps unreported counts absent instead of zero") {
        val usages = List(PageUsage(1, None, None, 5L, None), PageUsage(2, None, None, 7L, None))
        val (prompt, completion, perPage, truncated) = aggregateUsage(usages, 2)
        assert(prompt.isEmpty)
        assert(completion.isEmpty)
        assert(perPage.isEmpty)
        assert(truncated == 0)
    }

    test("aggregateUsage counts truncated pages") {
        val usages = List(PageUsage(1, Some(10), Some(1), 5L, Some("length")),
                          PageUsage(2, Some(10), Some(1), 5L, Some("stop")))
        assert(aggregateUsage(usages, 2)._4 == 1)
    }

    test("saveResults writes per-page usage and nulls for unreported counts") {
        withDir { dir =>
            val reported = result(List(PageUsage(1, Some(100), Some(10), 5L, Some("stop"))))
            val unknown  = result(List(PageUsage(1, None, None, 5L, None)))
            saveResults(dir, CompareOptions(sweep = false, List(150), List(1650),
                providerLabels = List("model-a"), pdfNames = List("doc.pdf")), List(reported, unknown))

            val json = ujson.read(Files.readString(dir.resolve("results.json")))
            val rows = json("results").arr
            assert(rows.size == 2)

            val usage = rows(0)("usage")
            assert(usage("promptTokens").num == 100.0)
            assert(usage("completionTokens").num == 10.0)
            assert(usage("tokensPerPage").num == 110.0)
            assert(usage("truncatedPages").num == 0.0)
            assert(usage("pages").arr.head("page").num == 1.0)
            assert(usage("pages").arr.head("finishReason").str == "stop")

            val unknownUsage = rows(1)("usage")
            assert(unknownUsage("promptTokens") == ujson.Null)
            assert(unknownUsage("completionTokens") == ujson.Null)
            assert(unknownUsage("tokensPerPage") == ujson.Null)
            assert(unknownUsage("pages").arr.head("promptTokens") == ujson.Null)
        }
    }

    test("saveResults omits the usage block for rows with no transcription data") {
        withDir { dir =>
            val skipped = SweepResult("doc", "model-a", 150, 1650, timedOut = false,
                totalChars = NotApplicable, totalWords = NotApplicable, totalTimeMs = NotApplicable,
                avgTimePerPageMs = NotApplicable, wordCountRatio = NotApplicable, tokenOverlap = NotApplicable,
                headingCount = NotApplicable, tableRowCount = NotApplicable, nonEmptyRatio = NotApplicable,
                "no vision support")
            saveResults(dir, CompareOptions(sweep = false, List(150), List(1650),
                providerLabels = List("model-a"), pdfNames = List("doc.pdf")), List(skipped))

            val json = ujson.read(Files.readString(dir.resolve("results.json")))
            assert(json("results").arr.head("usage") == ujson.Null)
        }
    }
}
