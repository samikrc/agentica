package agentica.eval

import agentica.llm.{LLMProvider, LLMResponse, ToolSpec, VisionResult}
import agentica.session.{Message, MessageRole}
import agentica.settings.{APIMode, AppSettings, GeneralSettings, LLMSettings, VLMSettings}
import agentica.testutil.{ScriptedLLMProvider, ScriptedResponse}
import org.apache.pdfbox.pdmodel.{PDDocument, PDPage, PDPageContentStream}
import org.apache.pdfbox.pdmodel.font.{PDType1Font, Standard14Fonts}
import org.scalatest.funsuite.AnyFunSuite

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*

/**
 *  Fast, network-free smoke test for the evaluation harness.
 *
 *  Generates a one-page PDF, stubs out the LLM/VLM/judge with scripted responses,
 *  and runs all three session types with very short timeouts.  This catches
 *  regressions in the harness itself (session logic, tool counting, scoring,
 *  file output) without requiring a live model server.
 */
class EvalHarnessSmokeTest extends AnyFunSuite
{
    /** Stubs the vision call used during PDF-to-Markdown conversion. */
    private class StubVisionProvider(markdown: String) extends LLMProvider
    {
        val modelName: String = "stub-vision"
        override def supportsVision: Boolean = true
        override def completeVision(base64Image: String, prompt: String): VisionResult =
            VisionResult(markdown, None, None, 0L)

        /** Returns an empty chat completion for tests that do not exercise chat content. */
        def streamChatCompletions(messages: List[Message], onToken: String => Unit,
                                  tools: List[ToolSpec] = Nil): LLMResponse =
            LLMResponse(modelName, 0, 0, 0L)

        override def streamResponses(
            input:              List[Message],
            onToken:            String => Unit,
            previousResponseId: Option[String],
            tools:              List[ToolSpec]
        ): LLMResponse = streamChatCompletions(input, onToken, tools)
    }

    /** Builds the scripted LLM responses for the QA phase. */
    private def qaResponses(mdRelPath: String, questions: List[EvalQuestion]): List[ScriptedResponse] =
    {
        questions.flatMap { _ =>
            val args: ujson.Obj = ujson.Obj("path" -> mdRelPath)
            List(
                ScriptedResponse.toolCall("files_list", ujson.write(ujson.Obj("path" -> "."))),
                ScriptedResponse.toolCall("files_search", ujson.write(ujson.Obj(
                    "query" -> "answer", "path" -> "smoke.pdf"))),
                ScriptedResponse.toolCall("files_search", ujson.write(ujson.Obj(
                    "query" -> "answer", "mode" -> "exact"))),
                ScriptedResponse.toolCall("files_read", ujson.write(args)),
                ScriptedResponse("The answer is 42 (smoke.pdf, page 1).")
            )
        }
    }

    /** Creates a one-page PDF with the answer text baked in. */
    private def createSmokePDF(dir: Path): Path =
    {
        val path = dir.resolve("smoke.pdf")
        val doc  = new PDDocument()
        val page = new PDPage()
        doc.addPage(page)
        val stream = new PDPageContentStream(doc, page)
        stream.beginText()
        stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12)
        stream.newLineAtOffset(100, 700)
        stream.showText("The answer is 42.")
        stream.endText()
        stream.close()
        doc.save(path.toFile)
        doc.close()
        path
    }

    test("Shared-session sweeps thread Responses ids and persist tool history") {
        val questions = List(
            EvalQuestion("What is the answer?", "42", "direct"),
            EvalQuestion("And again?", "42", "direct")
        )
        val markdown = "# Smoke Test Document\n\nThe answer is 42.\n"
        val workDir  = Files.createTempDirectory("eval-thread-")
        val docPath  = createSmokePDF(workDir)

        def bundle(label: String, llm: ScriptedLLMProvider) =
            EvalHarness.EvalProviderBundle(
                label                 = label,
                llm                   = llm,
                vlm                   = Some(new StubVisionProvider(markdown)),
                judge                 = new ScriptedLLMProvider(List("""{"verdict":"correct","rationale":"ok"}""")),
                judgeEnabled          = false,
                sessionTypes          = List(EvalSessionType.AllQuestionsPerSession),
                markdownCacheIdentity = "stub-vision"
            )

        // Chat Completions: the second question's context must carry the first turn's tool output.
        val chatLlm = new ScriptedLLMProvider(qaResponses("smoke.md", questions))
        EvalHarness.runEvalBundles(docPath, questions, List(bundle("chat", chatLlm)),
            AppSettings(general = GeneralSettings(maxAgentLoopIterations = 8), llm = LLMSettings(apiMode = APIMode.ChatCompletions), vlm = VLMSettings(parallelism = 1)),
            30000L, 30000L)
        assert(chatLlm.recordedInputs.size > 5,
            s"expected both questions to reach the provider, got ${chatLlm.recordedInputs.size} calls")
        assert(chatLlm.recordedInputs.drop(5).exists(_.exists(_.role == MessageRole.Tool)),
            "shared-session history must include the previous turn's tool messages")

        // Responses: the second question must continue the stored chain.
        val rspLlm = new ScriptedLLMProvider(qaResponses("smoke.md", questions))
        rspLlm.responseIdToReturn = Some("resp-smoke-1")
        EvalHarness.runEvalBundles(docPath, questions, List(bundle("rsp", rspLlm)),
            AppSettings(general = GeneralSettings(maxAgentLoopIterations = 8), llm = LLMSettings(apiMode = APIMode.Responses), vlm = VLMSettings(parallelism = 1)),
            30000L, 30000L)
        assert(rspLlm.recordedPrevIds.headOption.flatten.isEmpty,
            "first question must start with a cold chain")
        assert(rspLlm.recordedPrevIds.exists(_.contains("resp-smoke-1")),
            s"second question must continue the chain, got ${rspLlm.recordedPrevIds}")
    }

    test("Run config loads documents and preserves legacy provider-only loading") {
        val file = Files.createTempFile("eval-run-config-", ".json")
        val provider = ujson.Obj("label" -> "local", "llmBaseURL" -> "http://localhost:1234", "llmModel" -> "test")
        val providers = ujson.Arr(provider)
        Files.writeString(file, ujson.Obj("documents" -> ujson.Arr("first.pdf", "second.docx"), "providers" -> providers).render())
        val config = EvalConfig.loadRun(file)
        assert(config.documents == List("first.pdf", "second.docx"))
        assert(EvalConfig.load(file) == config.providers)
        Files.writeString(file, providers.render())
        val legacy = EvalConfig.loadRun(file)
        assert(legacy.documents.isEmpty)
        assert(legacy.providers == config.providers)
        assertThrows[IllegalArgumentException](legacy.documentInputs(file.getParent))
    }

    test("Run config validates every document and question set before evaluation") {
        val dir = Files.createTempDirectory("eval-inputs-")
        val provider = EvalProviderConfig("local", "http://localhost:1234", "test", "unused")
        val config = EvalRunConfig(List("first.pdf", "second.docx"), List(provider))
        Files.writeString(dir.resolve("first.pdf"), "placeholder")
        Files.writeString(dir.resolve("first.eval.json"), """{"qset":[{"question":"What?","answer":"42"}]}""")
        assertThrows[IllegalArgumentException](config.documentInputs(dir))
        Files.writeString(dir.resolve("second.docx"), "placeholder")
        assertThrows[IllegalArgumentException](config.documentInputs(dir))
        Files.writeString(dir.resolve("second.eval.json"), """{"qset":[]}""")
        assertThrows[IllegalArgumentException](config.documentInputs(dir))
        Files.writeString(dir.resolve("second.eval.json"), """{"qset":[{"question":"Why?","answer":"Because"}]}""")
        val inputs = config.documentInputs(dir)
        assert(inputs.map(_._1.getFileName.toString) == config.documents)
        assert(inputs.map(_._2.head.referenceAnswer) == List("42", "Because"))
        assertThrows[IllegalArgumentException](config.copy(documents = Nil).documentInputs(dir))
        assertThrows[IllegalArgumentException](config.copy(providers = Nil).documentInputs(dir))
        assertThrows[IllegalArgumentException](config.copy(documents = List("first.pdf", "first.pdf")).documentInputs(dir))
        List("../first.pdf", "/first.pdf", "C:\\first.pdf", "nested/first.pdf", "first.txt").foreach { name =>
            assertThrows[IllegalArgumentException](config.copy(documents = List(name)).documentInputs(dir))
        }
    }

    test("Judge parses complete and line-delimited JSON without altering rationale text") {
        val rationale = "Preserve {braces},  spacing, and \"quotes\"."
        val json = ujson.Obj("verdict" -> "correct", "rationale" -> rationale)
        val responses = List(
            json.render(),
            json.render(indent = 2),
            s"Explanation with {non-JSON braces}\n${json.render()}\nFinished.",
            s"```json\n${json.render()}\n```",
            s"{}\n${json.render()}"
        )
        responses.foreach { response =>
            val provider = new ScriptedLLMProvider(List(response))
            val outcome = EvalHarness.judgeAnswer("What number?", "42", "42", provider)
            assert(outcome.verdict.contains(JudgeVerdict.Correct))
            assert(outcome.rationale == rationale)
            assert(outcome.status == JudgeStatus.Judged)
            assert(outcome.attempts == 1)
        }
    }

    test("Search hit regex parses paths containing spaces") {
        val line = "[2] IT Support Analyst - India.md  lines 34-38  score 0.123  (exact+ranked)"
        line match
        {
            case EvalHarness.SearchHitRe(rank, path, startL, endL, score, origin) =>
                assert(rank == "2")
                assert(path == "IT Support Analyst - India.md",
                    s"spaced path must parse whole, got: $path")
                assert(startL == "34" && endL == "38")
                assert(score == "0.123")
                assert(origin == "exact+ranked")
            case _ => fail(s"hit header with spaced path must parse: $line")
        }

        val compact = "[1] plain.md  lines 1-2  score 1.000  (exact)"
        compact match
        {
            case EvalHarness.SearchHitRe(_, path, _, _, _, _) =>
                assert(path == "plain.md", "unspaced paths must still parse")
            case _ => fail(s"unspaced hit header must parse: $compact")
        }
    }

    test("Judge rejects malformed JSON after bounded attempts") {
        val provider = new ScriptedLLMProvider(List("{not JSON}", "{still not JSON}"))
        val outcome = EvalHarness.judgeAnswer("What number?", "42", "42", provider)
        assert(outcome.verdict.isEmpty)
        assert(outcome.status == JudgeStatus.JudgeError)
        assert(outcome.attempts == 2)
    }

    test("Judge parses citation verdict independently from factual verdict") {
        val response = ujson.Obj(
            "verdict" -> "correct",
            "rationale" -> "factual answer is correct",
            "citation_verdict" -> "wrong",
            "citation_rationale" -> "cited page 4 instead of page 2"
        ).render()
        val provider = new ScriptedLLMProvider(List(response))
        val outcome = EvalHarness.judgeAnswer(
            "What number?", "42 (doc.pdf, page 2)", "42 (doc.pdf, page 4)", provider,
            referenceCitations = List("(doc.pdf, page 2)"))
        assert(outcome.verdict.contains(JudgeVerdict.Correct))
        assert(outcome.citationVerdict.contains(JudgeVerdict.Wrong))
        assert(outcome.citationRationale.exists(_.contains("page 4")))
        assert(outcome.status == JudgeStatus.Judged)
    }

    test("Judge requires citation verdict when reference citations are supplied") {
        val missingCitation = """{"verdict": "correct", "rationale": "ok"}"""
        val provider = new ScriptedLLMProvider(List(missingCitation, missingCitation))
        val outcome = EvalHarness.judgeAnswer(
            "What number?", "42 (doc.pdf, page 2)", "42 (doc.pdf, page 2)", provider,
            referenceCitations = List("(doc.pdf, page 2)"))
        assert(outcome.citationVerdict.isEmpty)
        assert(outcome.status == JudgeStatus.JudgeError)
        assert(outcome.attempts == 2)
    }

    test("loadQuestions reads reference citations and validates inline match") {
        val valid = Files.createTempFile("eval-question-citations-", ".json")
        Files.writeString(valid, ujson.Obj(
            "qset" -> ujson.Arr(ujson.Obj(
                "id" -> "DOC-01",
                "question" -> "What?",
                "answer" -> "42 (doc.pdf, page 2)",
                "category" -> "direct",
                "referenceCitations" -> ujson.Arr("(doc.pdf, page 2)")
            ))
        ).render())
        val loaded = EvalHarness.loadQuestions(valid)
        assert(loaded.head.id == "DOC-01")
        assert(loaded.head.referenceCitations == List("(doc.pdf, page 2)"))

        val mismatch = Files.createTempFile("eval-question-citations-bad-", ".json")
        Files.writeString(mismatch, ujson.Obj(
            "qset" -> ujson.Arr(ujson.Obj(
                "question" -> "What?",
                "answer" -> "42",
                "referenceCitations" -> ujson.Arr("(doc.pdf, page 2)")
            ))
        ).render())
        assertThrows[IllegalArgumentException](EvalHarness.loadQuestions(mismatch))
    }

    test("extractAnswerCitations normalizes page and range citations") {
        val citations = EvalHarness.extractAnswerCitations(
            "A (doc.pdf, page 2). B (doc.pdf, pages 2-3). C (page 4, doc.pdf, page 4).")
        assert(citations == List("(doc.pdf, page 2)", "(doc.pdf, pages 2-3)", "(doc.pdf, page 4)"))
    }

    test("EvalHarness runs all session types end-to-end with stub providers") {
        val questions = List(
            EvalQuestion("What is the answer?", "42 (smoke.pdf, page 1)", "direct", List("(smoke.pdf, page 1)"), "SMOKE-01"),
            EvalQuestion("What number does the document mention?", "42 (smoke.pdf, page 1)", "rephrase", List("(smoke.pdf, page 1)"), "SMOKE-02")
        )

        val markdown =
            """# Smoke Test Document
              |
              |The answer is 42.
              |""".stripMargin

        val workDir = Files.createTempDirectory("eval-harness-smoke-")
        val docPath = createSmokePDF(workDir)

        def makeBundle(sessionTypes: List[EvalSessionType], label: String) =
            EvalHarness.EvalProviderBundle(
                label        = label,
                llm          = new ScriptedLLMProvider(qaResponses("smoke.md", questions)),
                vlm          = Some(new StubVisionProvider(markdown)),
                judge        = new ScriptedLLMProvider(
                    questions.map(_ => """{"verdict": "correct", "rationale": "ok", "citation_verdict": "correct", "citation_rationale": "cited page 1"}""")
                ),
                sessionTypes = sessionTypes,
                metadata     = Some(ProviderManifest(
                    providerLabel        = label,
                    llmBaseURL           = "http://stub.invalid",
                    llmModel             = "scripted-test-model",
                    vlmBaseURL           = Some("http://stub.invalid"),
                    vlmModel             = Some("stub-vision"),
                    judgeBaseURL         = Some("http://stub.invalid"),
                    judgeModel           = Some("scripted-judge"),
                    sessionTypes         = sessionTypes.map(_.label),
                    questionTimeoutMs    = 30000L,
                    conversionTimeoutMs  = 30000L,
                    reuseMarkdownCache   = true
                ))
            )

        val bundles = List(
            makeBundle(List(EvalSessionType.AllQuestionsPerSession),         "all-questions"),
            makeBundle(List(EvalSessionType.AllQuestionsPerSessionShuffled), "all-questions-shuffled"),
            makeBundle(List(EvalSessionType.OneQuestionPerSession),           "one-question")
        )

        val settings = AppSettings(
            general = GeneralSettings(maxAgentLoopIterations = 8),
            llm = LLMSettings(apiMode = APIMode.ChatCompletions),
            vlm = VLMSettings(parallelism = 1)
        )

        val (rootDir, results) = EvalHarness.runEvalBundles(
            docPath           = docPath,
            questions         = questions,
            bundles           = bundles,
            settings          = settings,
            conversionTimeoutMs      = 30000L,
            questionTimeoutMs = 30000L
        )

        assert(results.length == 3, s"expected 3 session-type results, got ${results.length}")

        results.foreach { r =>
            assert(Files.exists(r.markdownPath), s"expected Markdown inside sweep workspace: ${r.markdownPath}")
            val workspaceFiles = scala.util.Using.resource(Files.list(r.markdownPath.getParent)) { stream =>
                stream.iterator().asScala.map(_.getFileName.toString).toList.sorted
            }
            assert(workspaceFiles == List("smoke.md", "smoke.pdf"),
                s"${r.providerLabel}/${r.sessionType}: searchable workspace must contain only the document pair, got $workspaceFiles")

            val artifactDir = EvalHarness.evalLogsRoot(rootDir)
                .resolve("smoke").resolve(r.providerLabel).resolve(r.sessionType)
            assert(Files.isDirectory(artifactDir),
                s"${r.providerLabel}/${r.sessionType}: expected eval artifact directory $artifactDir")
            val manifestJson = ujson.read(Files.readString(
                r.markdownPath.getParent.getParent.resolve("manifest.json")))
            assert(manifestJson("evalArtifactsDir").str == artifactDir.getParent.toString,
                "provider manifest must link the state workspace to its artifact tree")

            // Regression guard: the harness must wire a live search index and warm it
            // per sweep — a disabled index previously slipped through silently.
            val summaryJson = ujson.read(Files.readString(artifactDir.resolve("summary.json")))
            val warmup      = summaryJson.obj.get("indexWarmup").filterNot(_ == ujson.Null)
            assert(warmup.isDefined,
                s"${r.providerLabel}/${r.sessionType}: summary.json must carry indexWarmup stats")
            val indexed = warmup.get("indexed").num.toInt
            assert(indexed >= 1,
                s"${r.providerLabel}/${r.sessionType}: warm-up must index the sweep workspace, got indexed=$indexed")
            assert(!warmup.get("partial").bool,
                s"${r.providerLabel}/${r.sessionType}: warm-up must converge within budget")
            assert(r.markdownPath.getParent.getFileName.toString == r.sessionType,
                s"Markdown parent must be the session-type workspace for ${r.providerLabel}/${r.sessionType}")
            assert(r.answers.length == questions.length,
                s"${r.providerLabel}/${r.sessionType}: expected ${questions.length} answers, got ${r.answers.length}")
            r.answers.foreach { a =>
                assert(a.judgeScore == 1.0,
                    s"${r.providerLabel}/${r.sessionType}: expected score 1.0, got ${a.judgeScore}")
                assert(a.judgeVerdict.contains(JudgeVerdict.Correct),
                    s"${r.providerLabel}/${r.sessionType}: expected verdict correct, got ${a.judgeVerdict}")
                assert(a.referenceCitations == List("(smoke.pdf, page 1)"),
                    s"${r.providerLabel}/${r.sessionType}: reference citations were not preserved")
                assert(a.citedCitations == List("(smoke.pdf, page 1)"),
                    s"${r.providerLabel}/${r.sessionType}: predicted citation extraction failed: ${a.citedCitations}")
                assert(a.citationVerdict.contains(JudgeVerdict.Correct),
                    s"${r.providerLabel}/${r.sessionType}: expected citation verdict correct, got ${a.citationVerdict}")
                assert(a.citationScore == 1.0,
                    s"${r.providerLabel}/${r.sessionType}: expected citation score 1.0, got ${a.citationScore}")
                assert(a.status == AnswerStatus.Answered,
                    s"${r.providerLabel}/${r.sessionType}: expected answered, got ${a.status}")
                assert(a.judgeStatus == JudgeStatus.Judged,
                    s"${r.providerLabel}/${r.sessionType}: expected judged, got ${a.judgeStatus}")
                assert(a.toolCounts.getOrElse("files_read", 0) >= 1,
                    s"${r.providerLabel}/${r.sessionType}: expected at least one files_read call")
                assert(!a.uncited,
                    s"${r.providerLabel}/${r.sessionType}: cited smoke answers must not be flagged uncited")
            }

            // Instrumentation regression guard: tool-trace.jsonl must record every
            // tool call with the model-visible output hash and structural fields.
            val tracePath = artifactDir.resolve("tool-trace.jsonl")
            assert(Files.exists(tracePath),
                s"${r.providerLabel}/${r.sessionType}: tool-trace.jsonl must exist in the non-searchable artifact directory")
            val questionsPath = artifactDir.resolve("questions.json")
            assert(Files.exists(questionsPath),
                s"${r.providerLabel}/${r.sessionType}: questions.json must exist in the artifact directory")
            val questionRecords = ujson.read(Files.readString(questionsPath)).arr
            assert(questionRecords.map(_("id").str) == List("SMOKE-01", "SMOKE-02"),
                s"${r.providerLabel}/${r.sessionType}: questions.json must persist question ids")
            assert(questionRecords.nonEmpty && questionRecords.forall(_("uncited").bool == false),
                s"${r.providerLabel}/${r.sessionType}: questions.json must expose uncited=false for cited answers")
            assert(questionRecords.forall(_("referenceCitations").arr.map(_.str).toList == List("(smoke.pdf, page 1)")),
                s"${r.providerLabel}/${r.sessionType}: questions.json must persist referenceCitations")
            assert(questionRecords.forall(_("citedCitations").arr.map(_.str).toList == List("(smoke.pdf, page 1)")),
                s"${r.providerLabel}/${r.sessionType}: questions.json must persist citedCitations")
            assert(questionRecords.forall(_("citationVerdict").str == "correct"),
                s"${r.providerLabel}/${r.sessionType}: questions.json must persist citationVerdict")
            assert(summaryJson("uncitedCount").num.toInt == 0,
                s"${r.providerLabel}/${r.sessionType}: summary must report zero uncited answers")
            assert(summaryJson("averageCitationScore").num == 1.0,
                s"${r.providerLabel}/${r.sessionType}: summary must report averageCitationScore=1.0")
            assert(summaryJson("citationVerdicts")("correct").num.toInt == questions.length,
                s"${r.providerLabel}/${r.sessionType}: summary must report citation verdict counts")
            assert(!Files.exists(r.markdownPath.getParent.resolve("tool-trace.jsonl")),
                "tool-trace.jsonl must not be searchable workspace content")
            assert(!Files.exists(r.markdownPath.getParent.resolve("questions.json")),
                "questions.json must not be searchable workspace content")
            assert(!Files.exists(r.markdownPath.getParent.resolve("summary.json")),
                "summary.json must not be searchable workspace content")
            val records = Files.readString(tracePath).split("\n").filter(_.nonEmpty).map(ujson.read(_)).toList
            val questionToolCalls = r.answers.map(_.toolCounts.values.sum).sum
            assert(records.length >= questionToolCalls,
                s"${r.providerLabel}/${r.sessionType}: trace has ${records.length} records but " +
                s"questions.json reports $questionToolCalls final-attempt calls — all attempts must be retained")
            records.foreach { rec =>
                assert(rec("outputSha256").str.matches("[0-9a-f]{64}"),
                    s"outputSha256 must be a hex digest, got ${rec("outputSha256").str}")
                val required = List("questionIndex", "attempt", "traceId",
                    "iteration", "callOrder", "tool", "input", "status", "durationMs",
                    "outputChars", "outputPreview", "scratchRef", "hits")
                assert(required.forall(rec.obj.keySet.contains),
                    s"trace record missing structural fields: ${rec.obj.keySet}")
            }
            val listRecords = records.filter(_("tool").str == "files_list")
            assert(listRecords.nonEmpty, "scripted files_list calls must appear in the trace")
            listRecords.foreach { rec =>
                val preview = rec("outputPreview").str
                assert(preview.contains("smoke.md") && preview.contains("smoke.pdf"),
                    s"files_list must show the document pair, got: $preview")
                assert(!preview.contains("tool-trace.jsonl") && !preview.contains("questions.json") && !preview.contains("summary.json"),
                    s"files_list must not expose eval artifacts, got: $preview")
            }

            val readRecords = records.filter(_("tool").str == "files_read")
            assert(readRecords.nonEmpty, "scripted files_read calls must appear in the trace")
            assert(readRecords.forall(!_("scratchRef").bool),
                "small scripted reads must be inline, not scratch references")

            // Scripted search coverage: hit metadata parsed from the rendered
            // output, execution-level fields merged from the event listener.
            val searchRecords = records.filter(_("tool").str == "files_search")
            assert(searchRecords.nonEmpty, "scripted files_search calls must appear in the trace")
            searchRecords.foreach { rec =>
                assert(rec.obj.contains("hits"), "search records must carry a hits array")
                rec("hits").arr.foreach { hit =>
                    List("rank", "path", "startLine", "endLine", "score", "origin", "snippet").foreach { k =>
                        assert(hit.obj.contains(k), s"hit missing $k")
                    }
                    assert(hit("path").str == "smoke.pdf",
                        s"PDF and workspace searches must use the canonical document citation target, got ${hit("path").str}")
                    assert(hit("pageStart").num.toInt == 1 && hit("pageEnd").num.toInt == 1,
                        s"converted smoke.pdf hits must carry page-one attribution, got $hit")
                }
            }
            assert(searchRecords.exists(_("hits").arr.nonEmpty),
                "scripted searches must expose at least one Markdown hit")
            assert(searchRecords.exists(_.obj.contains("displayed")),
                "at least one search record must join its search_executed event fields")
            // All-attempt accounting: totals can only be >= final-attempt totals.
            val aa = summaryJson.obj.get("allAttemptToolCounts")
            assert(aa.isDefined, "summary.json must carry allAttemptToolCounts")
            val finalReads    = summaryJson("totalToolCounts").obj.get("files_read").map(_.num.toInt).getOrElse(0)
            val allReads      = aa.get.obj.get("files_read").map(_.num.toInt).getOrElse(0)
            assert(allReads >= finalReads,
                s"all-attempt files_read ($allReads) must be >= final-attempt ($finalReads)")
        }

        EvalHarness.writeResultSummary("smoke.pdf", results, rootDir)
        val reportPath = EvalHarness.evalLogsRoot(rootDir).resolve("result_summary.txt")
        assert(Files.exists(reportPath), s"result_summary.txt must exist in the logs artifact root: $reportPath")
        assert(!Files.exists(rootDir.resolve("result_summary.txt")),
            "result_summary.txt must not be written into the state workspace root")
        assert(Files.readString(reportPath).contains("Artifacts directory:"),
            "result summary must identify the artifact tree")
    }

    test("EvalHarness propagates exhausted citation verification as uncited metadata") {
        val questions = List(EvalQuestion("What is the answer?", "42", "direct"))
        val markdown  = "# Smoke Test Document\n\nThe answer is 42.\n"
        val workDir   = Files.createTempDirectory("eval-harness-uncited-")
        val docPath   = createSmokePDF(workDir)
        val qaProvider = new ScriptedLLMProvider(List(
            ScriptedResponse.toolCall("files_search", ujson.write(ujson.Obj(
                "query" -> "answer", "path" -> "smoke.pdf"))),
            ScriptedResponse("The answer is 42."),
            ScriptedResponse("The answer remains 42."),
            ScriptedResponse("Final uncited answer: 42.")
        ))
        val bundle = EvalHarness.EvalProviderBundle(
            label        = "uncited",
            llm          = qaProvider,
            vlm          = Some(new StubVisionProvider(markdown)),
            judge        = new ScriptedLLMProvider(List("""{"verdict":"correct","rationale":"ok"}""")),
            sessionTypes = List(EvalSessionType.OneQuestionPerSession),
            metadata     = None
        )

        val (rootDir, results) = EvalHarness.runEvalBundles(
            docPath           = docPath,
            questions         = questions,
            bundles           = List(bundle),
            settings          = AppSettings(general = GeneralSettings(maxAgentLoopIterations = 5), llm = LLMSettings(apiMode = APIMode.ChatCompletions), vlm = VLMSettings(parallelism = 1)),
            conversionTimeoutMs = 30000L,
            questionTimeoutMs   = 30000L
        )

        assert(results.size == 1)
        val result = results.head
        assert(result.answers.size == 1)
        assert(result.answers.head.uncited, "fail-open answer must propagate uncited=true")
        val artifactDir = EvalHarness.evalLogsRoot(rootDir)
            .resolve("smoke").resolve("uncited").resolve(EvalSessionType.OneQuestionPerSession.label)
        val summaryJson   = ujson.read(Files.readString(artifactDir.resolve("summary.json")))
        val questionsJson = ujson.read(Files.readString(artifactDir.resolve("questions.json")))
        assert(summaryJson("uncitedCount").num.toInt == 1)
        assert(questionsJson.arr.head("uncited").bool)
    }

    /** Provider that blocks until the calling thread is interrupted — simulates a hung endpoint. */
    private class HangingLLMProvider extends LLMProvider
    {
        val modelName: String = "hanging-model"

        /** Blocks the caller to simulate a hung model endpoint. */
        def streamChatCompletions(messages: List[Message], onToken: String => Unit,
                                  tools: List[ToolSpec] = Nil): LLMResponse =
        {
            try
            {
                Thread.sleep(3600000L)
            }
            catch
            {
                case _: InterruptedException => Thread.currentThread().interrupt()
            }
            LLMResponse(modelName, 0, 0, 0L)
        }

        override def streamResponses(
            input:              List[Message],
            onToken:            String => Unit,
            previousResponseId: Option[String],
            tools:              List[ToolSpec]
        ): LLMResponse = streamChatCompletions(input, onToken, tools)
    }

    private val smokeSettings = AppSettings(
        general = GeneralSettings(maxAgentLoopIterations = 8),
        llm = LLMSettings(apiMode = APIMode.ChatCompletions),
        vlm = VLMSettings(parallelism = 1)
    )

    test("Timed-out agent turns are marked timeout and skipped by the judge") {
        val questions = List(EvalQuestion("What is the answer?", "42", "direct"))
        val workDir   = Files.createTempDirectory("eval-harness-timeout-")
        val docPath   = createSmokePDF(workDir)

        val judge  = new ScriptedLLMProvider(List("""{"verdict": "correct", "rationale": "ok"}"""))
        val bundle = EvalHarness.EvalProviderBundle(
            label        = "hanging",
            llm          = new HangingLLMProvider(),
            vlm          = Some(new StubVisionProvider("# Smoke\n\nThe answer is 42.\n")),
            judge        = judge,
            sessionTypes = List(EvalSessionType.OneQuestionPerSession)
        )

        val (rootDir, results) = EvalHarness.runEvalBundles(
            docPath           = docPath,
            questions         = questions,
            bundles           = List(bundle),
            settings          = smokeSettings,
            conversionTimeoutMs      = 30000L,
            questionTimeoutMs = 1000L,
            retryDelayMs      = Some(50L)
        )

        assert(results.length == 1)
        val r = results.head
        assert(r.status == SweepStatus.Ok, s"expected sweep ok, got ${r.status}")
        assert(r.answers.length == 1)
        assert(r.answers.head.status == AnswerStatus.Timeout,
            s"expected timeout, got ${r.answers.head.status}")
        assert(r.answers.head.attempts == 2,
            s"expected 2 attempts (original + retry), got ${r.answers.head.attempts}")
        assert(r.answers.head.judgeStatus == JudgeStatus.Skipped,
            s"expected skipped, got ${r.answers.head.judgeStatus}")
        assert(judge.remainingResponses == 1, "judge should not have been invoked for a timed-out answer")

        // The sweep summary on disk must record the timeout distinctly.
        val summaryPath = EvalHarness.evalLogsRoot(rootDir)
            .resolve("smoke").resolve("hanging").resolve("one-question-per-session").resolve("summary.json")
        val summary = ujson.read(Files.readString(summaryPath))
        assert(summary.obj("timeoutCount").num == 1.0, s"expected timeoutCount=1 in $summaryPath")
        assert(summary.obj("judgedCount").num == 0.0, s"expected judgedCount=0 in $summaryPath")
        assert(summary.obj("retryCount").num == 1.0, s"expected retryCount=1 in $summaryPath")
    }

    test("Judge timeouts are reported distinctly from answer failures") {
        val questions = List(EvalQuestion("What is the answer?", "42", "direct"))
        val workDir   = Files.createTempDirectory("eval-harness-jtimeout-")
        val docPath   = createSmokePDF(workDir)

        val bundle = EvalHarness.EvalProviderBundle(
            label        = "judge-hangs",
            llm          = new ScriptedLLMProvider(qaResponses("smoke.md", questions)),
            vlm          = Some(new StubVisionProvider("# Smoke\n\nThe answer is 42.\n")),
            judge        = new HangingLLMProvider(),
            sessionTypes = List(EvalSessionType.OneQuestionPerSession)
        )

        val (_, results) = EvalHarness.runEvalBundles(
            docPath           = docPath,
            questions         = questions,
            bundles           = List(bundle),
            settings          = smokeSettings,
            conversionTimeoutMs      = 30000L,
            questionTimeoutMs = 1000L,
            retryDelayMs      = Some(50L),
            judgeTimeoutMs    = 500L
        )

        assert(results.length == 1)
        val r = results.head
        assert(r.status == SweepStatus.Ok, s"expected sweep ok, got ${r.status}")
        assert(r.answers.length == 1)
        assert(r.answers.head.status == AnswerStatus.Answered,
            s"expected answered, got ${r.answers.head.status}")
        assert(r.answers.head.judgeStatus == JudgeStatus.JudgeTimeout,
            s"expected judge-timeout, got ${r.answers.head.judgeStatus}")
    }

    /** Judge that throws a transient engine error once, then serves scripted responses. */
    private class ThrowOnceLLMProvider(responses: List[ScriptedResponse]) extends ScriptedLLMProvider(responses)
    {
        private val firstCall = new java.util.concurrent.atomic.AtomicBoolean(true)

        override def streamChatCompletions(messages: List[Message], onToken: String => Unit,
                                           tools: List[ToolSpec] = Nil): LLMResponse =
        {
            if (firstCall.getAndSet(false))
                throw new IllegalStateException(
                    "OpenAI-compatible endpoint returned HTTP 400: peg-native format")
            else super.streamChatCompletions(messages, onToken, tools)
        }
    }

    /** Judge that throws on every call; counts invocations to prove bounded retry. */
    private class AlwaysThrowingLLMProvider extends LLMProvider
    {
        val modelName: String = "always-throwing"
        val calls = new java.util.concurrent.atomic.AtomicInteger(0)

        /** Always fails the judge call after recording an invocation. */
        def streamChatCompletions(messages: List[Message], onToken: String => Unit,
                                  tools: List[ToolSpec] = Nil): LLMResponse =
        {
            calls.incrementAndGet()
            throw new IllegalStateException("simulated judge engine failure")
        }

        override def streamResponses(
            input:              List[Message],
            onToken:            String => Unit,
            previousResponseId: Option[String],
            tools:              List[ToolSpec]
        ): LLMResponse = streamChatCompletions(input, onToken, tools)
    }

    test("Transient judge engine errors are retried once and recover") {
        val questions = List(EvalQuestion("What is the answer?", "42", "direct"))
        val workDir   = Files.createTempDirectory("eval-harness-jretry-")
        val docPath   = createSmokePDF(workDir)

        val bundle = EvalHarness.EvalProviderBundle(
            label        = "judge-flaky",
            llm          = new ScriptedLLMProvider(qaResponses("smoke.md", questions)),
            vlm          = Some(new StubVisionProvider("# Smoke\n\nThe answer is 42.\n")),
            judge        = new ThrowOnceLLMProvider(List(ScriptedResponse("""{"verdict": "correct", "rationale": "ok"}"""))),
            sessionTypes = List(EvalSessionType.OneQuestionPerSession)
        )

        val (_, results) = EvalHarness.runEvalBundles(
            docPath           = docPath,
            questions         = questions,
            bundles           = List(bundle),
            settings          = smokeSettings,
            conversionTimeoutMs      = 30000L,
            questionTimeoutMs = 30000L,
            retryDelayMs      = Some(50L)
        )

        assert(results.length == 1)
        val a = results.head.answers.head
        assert(a.status == AnswerStatus.Answered)
        assert(a.judgeStatus == JudgeStatus.Judged,
            s"expected judged after retry, got ${a.judgeStatus}: ${a.judgeRationale}")
        assert(a.judgeVerdict.contains(JudgeVerdict.Correct))
    }

    test("Persistent judge errors are marked judge-error after bounded attempts") {
        val questions = List(EvalQuestion("What is the answer?", "42", "direct"))
        val workDir   = Files.createTempDirectory("eval-harness-jfail-")
        val docPath   = createSmokePDF(workDir)
        val judge     = new AlwaysThrowingLLMProvider()

        val bundle = EvalHarness.EvalProviderBundle(
            label        = "judge-down",
            llm          = new ScriptedLLMProvider(qaResponses("smoke.md", questions)),
            vlm          = Some(new StubVisionProvider("# Smoke\n\nThe answer is 42.\n")),
            judge        = judge,
            sessionTypes = List(EvalSessionType.OneQuestionPerSession)
        )

        val (_, results) = EvalHarness.runEvalBundles(
            docPath           = docPath,
            questions         = questions,
            bundles           = List(bundle),
            settings          = smokeSettings,
            conversionTimeoutMs      = 30000L,
            questionTimeoutMs = 30000L,
            retryDelayMs      = Some(50L)
        )

        assert(results.length == 1)
        val a = results.head.answers.head
        assert(a.status == AnswerStatus.Answered)
        assert(a.judgeStatus == JudgeStatus.JudgeError,
            s"expected judge-error after retries exhausted, got ${a.judgeStatus}")
        assert(judge.calls.get() == 2,
            s"expected exactly 2 judge attempts, got ${judge.calls.get()}")
    }

    test("Empty post-tool response is an answer error and is not judged") {
        val questions = List(EvalQuestion("What is the answer?", "42", "direct"))
        val workDir   = Files.createTempDirectory("eval-harness-empty-final-")
        val docPath   = createSmokePDF(workDir)
        val judge = new ScriptedLLMProvider(List("""{"verdict": "correct", "rationale": "unused"}"""))
        val llm = new ScriptedLLMProvider(List(
            ScriptedResponse.toolCall("files_read", "{\"path\":\"smoke.md\"}"),
            // Two empties: the first triggers AgentLoop's single transparent
            // retry, the second surfaces empty_llm_response as the answer error.
            ScriptedResponse(""),
            ScriptedResponse("")
        ))
        val bundle = EvalHarness.EvalProviderBundle(
            label = "empty-final",
            llm = llm,
            vlm = Some(new StubVisionProvider("# Smoke\n\nThe answer is 42.\n")),
            judge = judge,
            sessionTypes = List(EvalSessionType.OneQuestionPerSession)
        )

        val (_, results) = EvalHarness.runEvalBundles(
            docPath = docPath,
            questions = questions,
            bundles = List(bundle),
            settings = smokeSettings,
            conversionTimeoutMs = 30000L,
            questionTimeoutMs = 30000L,
            retryDelayMs = Some(50L)
        )

        assert(results.head.answers.head.status == AnswerStatus.Error)
        assert(results.head.answers.head.judgeStatus == JudgeStatus.Skipped)
        assert(results.head.answers.head.actualAnswer.contains("empty_llm_response"))
        assert(judge.remainingResponses == 1)
    }

    test("Run config defaults judgeEnabled to true and honors false") {
        val file = Files.createTempFile("eval-config-judge-enabled-", ".json")
        val providers = ujson.Arr(
            ujson.Obj("label" -> "enabled", "llmBaseURL" -> "http://x", "llmModel" -> "m"),
            ujson.Obj("label" -> "disabled", "llmBaseURL" -> "http://x", "llmModel" -> "m",
                "judgeEnabled" -> false)
        )
        Files.writeString(file, providers.render())
        val config = EvalConfig.load(file)
        assert(config.head.judgeEnabled, "judgeEnabled must default to true")
        assert(!config(1).judgeEnabled, "judgeEnabled=false must disable judging")
    }

    test("Judging can be disabled without invoking the judge or pre-judge hook") {
        val questions = List(EvalQuestion("What is the answer?", "42", "direct"))
        val workDir   = Files.createTempDirectory("eval-harness-judge-disabled-")
        val docPath   = createSmokePDF(workDir)
        val judge     = new AlwaysThrowingLLMProvider()
        val hookRan   = new java.util.concurrent.atomic.AtomicBoolean(false)

        val bundle = EvalHarness.EvalProviderBundle(
            label        = "judge-disabled",
            llm          = new ScriptedLLMProvider(qaResponses("smoke.md", questions)),
            vlm          = Some(new StubVisionProvider("# Smoke\n\nThe answer is 42.\n")),
            judge        = judge,
            judgeEnabled = false,
            sessionTypes = List(EvalSessionType.OneQuestionPerSession),
            beforeJudge  = () => hookRan.set(true),
            metadata     = Some(ProviderManifest(
                providerLabel        = "judge-disabled",
                llmBaseURL           = "http://stub.invalid",
                llmModel             = "scripted-test-model",
                vlmBaseURL           = Some("http://stub.invalid"),
                vlmModel             = Some("stub-vision"),
                judgeBaseURL         = Some("http://stub.invalid"),
                judgeModel           = Some("unused-judge"),
                judgeEnabled         = false,
                sessionTypes         = List(EvalSessionType.OneQuestionPerSession.label),
                questionTimeoutMs    = 30000L,
                conversionTimeoutMs  = 30000L,
                reuseMarkdownCache   = true
            ))
        )

        val (rootDir, results) = EvalHarness.runEvalBundles(
            docPath           = docPath,
            questions         = questions,
            bundles           = List(bundle),
            settings          = smokeSettings,
            conversionTimeoutMs      = 30000L,
            questionTimeoutMs = 30000L
        )

        assert(results.length == 1)
        val result = results.head
        assert(!result.judgeEnabled, "EvalResult must expose disabled judging")
        assert(result.answers.head.status == AnswerStatus.Answered)
        assert(result.answers.head.judgeStatus == JudgeStatus.Disabled,
            s"expected disabled, got ${result.answers.head.judgeStatus}")
        assert(result.answers.head.judgeAttempts == 0)
        assert(judge.calls.get() == 0, "judge must not be invoked when judging is disabled")
        assert(!hookRan.get(), "pre-judge hook must not run when judging is disabled")

        val artifactDir = EvalHarness.evalLogsRoot(rootDir)
            .resolve("smoke").resolve("judge-disabled").resolve(EvalSessionType.OneQuestionPerSession.label)
        val summary = ujson.read(Files.readString(artifactDir.resolve("summary.json")))
        assert(!summary("judgeEnabled").bool)
        assert(summary("averageJudgeScore") == ujson.Null)
        assert(summary("judgedCount").num == 0.0)
        val questionsJson = ujson.read(Files.readString(artifactDir.resolve("questions.json")))
        assert(questionsJson.arr.head("judgeStatus").str == "disabled")

        val manifest = ujson.read(Files.readString(
            rootDir.resolve("smoke").resolve("judge-disabled").resolve("manifest.json")))
        assert(!manifest("judgeEnabled").bool)

        EvalHarness.writeResultSummary("smoke.pdf", results, rootDir)
        val report = Files.readString(EvalHarness.evalLogsRoot(rootDir).resolve("result_summary.txt"))
        assert(report.contains("judging disabled"), s"result summary must disclose disabled judging:\n$report")
    }

    test("EvalConfig.load resolves ${VAR} placeholders from the environment") {
        val cfg = Files.createTempFile("eval-config-interp-", ".json")
        Files.writeString(cfg,
            """[{"label":"p","llmBaseURL":"http://x","llmModel":"m",
               | "llmAPIKey":"${HOME}","judgeAPIKey":"${AGENTICA_TEST_UNSET_VAR_XYZZY}"}]"""
                .stripMargin)
        val parsed = EvalConfig.load(cfg).head
        assert(parsed.llmAPIKey == sys.env("HOME"))
        assert(parsed.judgeAPIKey.contains("${AGENTICA_TEST_UNSET_VAR_XYZZY}"),
            "unset variables must be left as the literal placeholder")
    }

    /** First call blocks until interrupted (times out); subsequent calls serve scripted responses. */
    private class FailOnceLLMProvider(responses: List[ScriptedResponse]) extends ScriptedLLMProvider(responses)
    {
        private val firstCall = new java.util.concurrent.atomic.AtomicBoolean(true)

        override def streamChatCompletions(messages: List[Message], onToken: String => Unit,
                                           tools: List[ToolSpec] = Nil): LLMResponse =
        {
            if (firstCall.getAndSet(false))
            {
                try
                {
                    Thread.sleep(3600000L)
                }
                catch
                {
                    case _: InterruptedException => Thread.currentThread().interrupt()
                }
                LLMResponse(modelName, 0, 0, 0L)
            }
            else super.streamChatCompletions(messages, onToken, tools)
        }
    }

    test("Timed-out questions are retried once and recover in place") {
        val questions = List(
            EvalQuestion("What is the answer?", "42", "direct"),
            EvalQuestion("What number does the document mention?", "42", "rephrase")
        )
        val workDir = Files.createTempDirectory("eval-harness-retry-")
        val docPath = createSmokePDF(workDir)

        val bundle = EvalHarness.EvalProviderBundle(
            label        = "fail-once",
            llm          = new FailOnceLLMProvider(qaResponses("smoke.md", questions)),
            vlm          = Some(new StubVisionProvider("# Smoke\n\nThe answer is 42.\n")),
            judge        = new ScriptedLLMProvider(questions.map(_ => """{"verdict": "correct", "rationale": "ok"}""")),
            sessionTypes = List(EvalSessionType.AllQuestionsPerSession)
        )

        val (_, results) = EvalHarness.runEvalBundles(
            docPath           = docPath,
            questions         = questions,
            bundles           = List(bundle),
            settings          = smokeSettings,
            conversionTimeoutMs      = 30000L,
            questionTimeoutMs = 1000L,
            retryDelayMs      = Some(50L)
        )

        assert(results.length == 1)
        val r = results.head
        assert(r.status == SweepStatus.Ok, s"expected sweep ok, got ${r.status}")
        assert(r.answers.length == questions.length)

        // Q1: first attempt timed out, retry recovered — shared-session order/context preserved.
        assert(r.answers(0).attempts == 2, s"expected 2 attempts for retried question, got ${r.answers(0).attempts}")
        assert(r.answers(0).status == AnswerStatus.Answered)
        assert(r.answers(0).judgeStatus == JudgeStatus.Judged)
        assert(r.answers(0).judgeVerdict.contains(JudgeVerdict.Correct))

        // Q2: single attempt, unaffected by the earlier retry.
        assert(r.answers(1).attempts == 1, s"expected 1 attempt for normal question, got ${r.answers(1).attempts}")
        assert(r.answers(1).status == AnswerStatus.Answered)
        assert(r.answers(1).judgeStatus == JudgeStatus.Judged)
    }
}
