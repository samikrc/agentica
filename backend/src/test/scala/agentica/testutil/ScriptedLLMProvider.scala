package agentica.testutil

import agentica.llm.{LLMProvider, LLMRequestOptions, LLMResponse, NativeToolCall, ToolSpec}
import agentica.session.Message

/** One deterministic provider response used by [[ScriptedLLMProvider]]. */
case class ScriptedResponse(content: String = "", toolCalls: List[NativeToolCall] = Nil)

object ScriptedResponse
{
    /**
     *  Creates a scripted response containing one native tool call.
     *  @param name           Canonical tool name for the call.
     *  @param argumentsJson  JSON argument object encoded as a string.
     *  @param id             Provider-style tool-call identifier.
     *  @param content        Optional assistant content accompanying the call.
     *  @return               Scripted response containing the tool call.
     */
    def toolCall(name: String, argumentsJson: String, id: String = "call-1", content: String = ""): ScriptedResponse =
        ScriptedResponse(content, List(NativeToolCall(id, name, argumentsJson)))
}

/**
 *  Test double for [[LLMProvider]]. Returns one pre-scripted response per call in
 *  order and supports both text-only and native function-call responses.
 */
class ScriptedLLMProvider(responses: Seq[ScriptedResponse]) extends LLMProvider
{
    /**
     *  Creates a scripted provider from plain content-only responses.
     *  @param responses  Assistant text responses emitted in order.
     */
    def this(responses: List[String]) = this(responses.map(ScriptedResponse(_)))

    private val queue = scala.collection.mutable.Queue(responses*)

    /** Inputs received by each call in order, for assertions on what was sent. */
    val recordedInputs: scala.collection.mutable.ListBuffer[List[Message]] =
        scala.collection.mutable.ListBuffer.empty

    /** Tool lists advertised on each call in order, for assertions on tool-free calls. */
    val recordedTools: scala.collection.mutable.ListBuffer[List[ToolSpec]] =
        scala.collection.mutable.ListBuffer.empty

    /** Per-request options received by each call in order. */
    val recordedOptions: scala.collection.mutable.ListBuffer[LLMRequestOptions] =
        scala.collection.mutable.ListBuffer.empty

    /** `previousResponseId` values received by [[streamResponses]], in call order. */
    val recordedPrevIds: scala.collection.mutable.ListBuffer[Option[String]] =
        scala.collection.mutable.ListBuffer.empty

    /** Response ID returned on every call; set to simulate a stateful Responses server. */
    var responseIdToReturn: Option[String] = None

    val modelName: String = "scripted-test-model"

    /**
     *  Emits the next scripted Chat Completions response.
     *  @param messages  Conversation messages sent by the caller.
     *  @param onToken   Callback receiving scripted content fragments.
     *  @param tools     Tool definitions advertised for the call.
     *  @return          Synthetic response metadata for the scripted call.
     */
    def streamChatCompletions(
        messages: List[Message],
        onToken: String => Unit,
        tools: List[ToolSpec] = Nil
    ): LLMResponse =
    {
        if (queue.isEmpty)
        {
            throw IllegalStateException("ScriptedLLMProvider: no more scripted responses")
        }
        recordedInputs.append(messages)
        recordedTools.append(tools)
        val response = queue.dequeue()
        response.content.split("(?<=\\n)|(?=\\n)").filter(_.nonEmpty).foreach(onToken)
        LLMResponse(
            model = modelName,
            promptTokens = 0,
            completionTokens = response.content.length / 4,
            latencyMs = 0,
            responseId = responseIdToReturn,
            toolCalls = response.toolCalls
        )
    }

    override def streamChatCompletionsWithOptions(
        messages: List[Message],
        onToken:  String => Unit,
        tools:    List[ToolSpec],
        options:  LLMRequestOptions
    ): LLMResponse =
    {
        recordedOptions.append(options)
        streamChatCompletions(messages, onToken, tools)
    }

    override def streamResponses(
        input: List[Message],
        onToken: String => Unit,
        previousResponseId: Option[String],
        tools: List[ToolSpec]
    ): LLMResponse =
    {
        // Delegates to the chat path with the real input, which records it.
        recordedPrevIds.append(previousResponseId)
        streamChatCompletions(input, onToken, tools)
    }

    /**
     *  Returns the number of scripted responses not yet emitted.
     *  @return  Remaining response count.
     */
    def remainingResponses: Int = queue.size
}
