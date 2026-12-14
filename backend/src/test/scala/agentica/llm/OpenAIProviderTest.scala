package agentica.llm

import org.scalatest.funsuite.AnyFunSuite
import ujson.*

class OpenAIProviderTest extends AnyFunSuite
{
    private val provider = OpenAIProvider(modelName = "test-model")

    /** Builds a provider response containing the supplied usage fields. */
    private def usage(fields: (String, Int)*): ujson.Obj =
    {
        val inner = ujson.Obj()
        fields.foreach { case (k, v) => inner(k) = ujson.Num(v) }
        ujson.Obj("usage" -> inner)
    }

    /** Returns a provider response with no usage object. */
    private def noUsage: ujson.Obj = ujson.Obj()

    // ── Chat Completions field names ──────────────────────────────────────────

    test("extractUsage reads prompt_tokens and completion_tokens (Chat Completions)") {
        val json = usage("prompt_tokens" -> 100, "completion_tokens" -> 50)
        assert(OpenAIProvider.extractUsage(json) == (100, 50))
    }

    // ── Responses API field names ─────────────────────────────────────────────

    test("extractUsage reads input_tokens and output_tokens (Responses API)") {
        val json = usage("input_tokens" -> 14397, "output_tokens" -> 568)
        assert(OpenAIProvider.extractUsage(json) == (14397, 568))
    }

    // ── Fallback precedence ───────────────────────────────────────────────────

    test("extractUsage prefers prompt_tokens over input_tokens when both present") {
        val json = usage("prompt_tokens" -> 200, "input_tokens" -> 999,
                         "completion_tokens" -> 40, "output_tokens" -> 999)
        assert(OpenAIProvider.extractUsage(json) == (200, 40))
    }

    // ── Missing / empty ───────────────────────────────────────────────────────

    test("extractUsage returns (0, 0) when usage object is absent") {
        assert(OpenAIProvider.extractUsage(noUsage) == (0, 0))
    }

    test("extractUsage returns (0, 0) when usage object has no known fields") {
        val json = usage("total_tokens" -> 500)
        assert(OpenAIProvider.extractUsage(json) == (0, 0))
    }

    test("extractUsage returns partial counts when only one field is present") {
        val json = usage("input_tokens" -> 300)
        assert(OpenAIProvider.extractUsage(json) == (300, 0))
    }

    // ── Vision usage: absence preserved, not collapsed to zero ────────────────

    test("optionalUsage returns None for both counts when the usage object is absent") {
        assert(OpenAIProvider.optionalUsage(noUsage) == (None, None))
    }

    test("optionalUsage reads Chat Completions and Responses API field names") {
        assert(OpenAIProvider.optionalUsage(usage("prompt_tokens" -> 120, "completion_tokens" -> 30)) ==
            (Some(120), Some(30)))
        assert(OpenAIProvider.optionalUsage(usage("input_tokens" -> 120, "output_tokens" -> 30)) ==
            (Some(120), Some(30)))
    }

    test("optionalUsage keeps a reported zero distinct from an absent field") {
        assert(OpenAIProvider.optionalUsage(usage("prompt_tokens" -> 0, "completion_tokens" -> 0)) ==
            (Some(0), Some(0)))
        assert(OpenAIProvider.optionalUsage(usage("prompt_tokens" -> 0)) == (Some(0), None))
    }

    test("optionalUsage returns None when only unknown usage fields are present") {
        assert(OpenAIProvider.optionalUsage(usage("total_tokens" -> 500)) == (None, None))
    }

    // ── Vision call end to end ────────────────────────────────────────────────

    test("completeVision captures usage and finish_reason from the response") {
        val result = visionCall(
            """{"choices":[{"message":{"role":"assistant","content":"# Page"},"finish_reason":"length"}],
              | "usage":{"prompt_tokens":900,"completion_tokens":40}}""".stripMargin)
        assert(result.markdown == "# Page")
        assert(result.promptTokens == Some(900))
        assert(result.completionTokens == Some(40))
        assert(result.finishReason == Some("length"))
        assert(result.latencyMs >= 0L)
    }

    test("completeVision leaves token counts unknown when the provider omits usage") {
        val result = visionCall(
            """{"choices":[{"message":{"role":"assistant","content":"# Page"},"finish_reason":"stop"}]}""")
        assert(result.markdown == "# Page")
        assert(result.promptTokens.isEmpty)
        assert(result.completionTokens.isEmpty)
        assert(result.finishReason == Some("stop"))
    }

    test("Chat Completions tool schemas use the native function wrapper") {
        val spec = ToolSpec("files_read", "Read a file", ujson.Obj(
            "type" -> "object",
            "properties" -> ujson.Obj("path" -> ujson.Obj("type" -> "string")),
            "required" -> ujson.Arr("path")
        ))
        val json = provider.toCCFunctionSpecs(List(spec)).arr.head
        assert(json("type").str == "function")
        assert(json("function")("name").str == "files_read")
        assert(json("function")("parameters")("required").arr.head.str == "path")
    }

    test("Chat Completions parser treats null tool_calls as no calls") {
        val message = ujson.Obj("content" -> "Final answer", "tool_calls" -> ujson.Null)
        assert(provider.extractToolCalls(Some(message)).isEmpty)
    }

    test("Chat Completions parser extracts native tool calls") {
        val message = ujson.Obj(
            "content" -> ujson.Null,
            "tool_calls" -> ujson.Arr(ujson.Obj(
                "id" -> "call-123",
                "type" -> "function",
                "function" -> ujson.Obj("name" -> "files_read", "arguments" -> "{\"path\":\"a.txt\"}")
            ))
        )
        assert(provider.extractToolCalls(Some(message)) ==
            List(NativeToolCall("call-123", "files_read", "{\"path\":\"a.txt\"}")))
    }

    test("message serialization correlates assistant calls and tool results") {
        val calls = """[{"id":"call-1","type":"function","function":{"name":"files_read","arguments":"{}"}}]"""
        val messages = List(
            agentica.session.Message("a", "s", agentica.session.MessageRole.Assistant, "", "", toolCallsJson = Some(calls)),
            agentica.session.Message("t", "s", agentica.session.MessageRole.Tool, "result", "", toolCallId = Some("call-1"))
        )
        val json = provider.toMessagesJSON(messages)
        assert(json(0)("tool_calls")(0)("id").str == "call-1")
        assert(json(1)("role").str == "tool")
        assert(json(1)("tool_call_id").str == "call-1")
    }

    /**
     *  Runs one vision call against a stub Chat Completions server returning `reply`.
     *  @param reply  Raw JSON response body the stub server returns.
     *  @return       Parsed [[VisionResult]] produced by the provider.
     */
    private def visionCall(reply: String): VisionResult =
    {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions", exchange =>
        {
            exchange.getRequestBody.readAllBytes()
            val bytes = reply.getBytes("UTF-8")
            exchange.sendResponseHeaders(200, bytes.length)
            exchange.getResponseBody.write(bytes)
            exchange.close()
        })
        server.start()
        try
        {
            OpenAIProvider(baseURL = s"http://127.0.0.1:${server.getAddress.getPort}", modelName = "m")
                .completeVision("data:image/png;base64,AA==", "prompt")
        }
        finally server.stop(0)
    }

    /**
     *  Runs a request against a local stub Chat Completions server and returns the request bodies it received.
     *  @param call  Function issuing requests to the supplied base URL.
     *  @return      Parsed JSON request bodies in arrival order.
     */
    private def captureRequests(call: String => Unit): List[ujson.Value] =
    {
        val bodies = java.util.concurrent.ConcurrentLinkedQueue[String]()
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions", exchange =>
        {
            bodies.add(String(exchange.getRequestBody.readAllBytes(), "UTF-8"))
            val reply = """{"choices":[{"message":{"role":"assistant","content":"ok"}}]}""".getBytes("UTF-8")
            exchange.sendResponseHeaders(200, reply.length)
            exchange.getResponseBody.write(reply)
            exchange.close()
        })
        server.start()
        try
        {
            call(s"http://127.0.0.1:${server.getAddress.getPort}")
            import scala.jdk.CollectionConverters.*
            bodies.asScala.toList.map(ujson.read(_))
        }
        finally server.stop(0)
    }

    test("reasoning_effort is sent only when configured, and enable_thinking only when none") {
        val bodies = captureRequests { url =>
            assert(OpenAIProvider(baseURL = url, modelName = "m", reasoningEffort = Some("none"))
                .completeVision("data:image/png;base64,AA==", "prompt").markdown == "ok")
            OpenAIProvider(baseURL = url, modelName = "m").completeVision("data:image/png;base64,AA==", "prompt")
            OpenAIProvider(baseURL = url, modelName = "m", reasoningEffort = Some("none"))
                .streamChatCompletions(List(agentica.session.Message("u", "s", agentica.session.MessageRole.User, "hi", "")), _ => ())
            OpenAIProvider(baseURL = url, modelName = "m", reasoningEffort = Some("low"))
                .streamChatCompletions(List(agentica.session.Message("u", "s", agentica.session.MessageRole.User, "hi", "")), _ => ())
            OpenAIProvider(baseURL = url, modelName = "m", reasoningEffort = Some("low"))
                .streamChatCompletionsWithOptions(
                    List(agentica.session.Message("u", "s", agentica.session.MessageRole.User, "hi", "")),
                    _ => (),
                    Nil,
                    LLMRequestOptions(reasoningEffort = Some("none"))
                )
        }
        assert(bodies.size == 5)
        assert(bodies(0)("reasoning_effort").str == "none")
        assert(bodies(0)("chat_template_kwargs")("enable_thinking").bool == false)
        assert(!bodies(1).obj.contains("reasoning_effort"))
        assert(!bodies(1).obj.contains("chat_template_kwargs"))
        assert(bodies(2)("reasoning_effort").str == "none")
        assert(bodies(2)("chat_template_kwargs")("enable_thinking").bool == false)
        assert(bodies(3)("reasoning_effort").str == "low")
        assert(!bodies(3).obj.contains("chat_template_kwargs"))
        assert(bodies(4)("reasoning_effort").str == "none",
            "per-request reasoning override must win over the provider default")
        assert(bodies(4)("chat_template_kwargs")("enable_thinking").bool == false)
    }
}
