package com.mojentic.openai

import com.mojentic.llm.CompletionEvidence
import com.mojentic.llm.LlmGatewayResponse
import com.mojentic.llm.LlmToolCall
import com.mojentic.llm.StreamErrorReason
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** How a Responses stream ended. */
internal sealed interface ResponsesStreamEnd {
    class Completed(val evidence: CompletionEvidence, val toolCalls: List<LlmToolCall>) : ResponsesStreamEnd

    class Failed(val reason: StreamErrorReason) : ResponsesStreamEnd
}

/**
 * Reads the server-sent events of one Responses stream.
 *
 * The stream has no `[DONE]` marker: only a terminal event ends it. Tool calls and native items
 * come from the terminal event, because an earlier event can hold an incomplete item. Unknown
 * events are ignored. Single-use.
 *
 * @param allowTools False for the single-turn events API, where a tool call is an error.
 */
internal class OpenAIResponsesStream(private val model: String, private val json: Json, private val allowTools: Boolean) {
    private var completedCalls = 0

    /**
     * Reads lines until the stream ends.
     *
     * @param readLine Returns the next complete line, or null at the end of the body.
     * @param onEvent Receives the number of complete tool calls seen so far, after each readable event.
     * @param onText Receives each non-empty text delta.
     */
    suspend fun read(
        readLine: suspend () -> String?,
        onEvent: (Int) -> Unit = {},
        onText: suspend (String) -> Unit,
    ): ResponsesStreamEnd {
        while (true) {
            val line = readLine() ?: return ResponsesStreamEnd.Failed(StreamErrorReason.IncompleteStream(evidence = null))
            if (!line.startsWith(DATA_PREFIX)) continue
            val event = runCatching { json.parseToJsonElement(line.removePrefix(DATA_PREFIX).trim()) as? JsonObject }.getOrNull()
            val type = event?.string("type") ?: return invalid("not a JSON event")
            val end = end(type, event)
            if ((end as? ResponsesStreamEnd.Failed)?.reason !is StreamErrorReason.InvalidStreamEvent) onEvent(completedCalls)
            if (end != null) return end
            if (type == TEXT_DELTA) event.string("delta")?.takeIf { it.isNotEmpty() }?.let { onText(it) }
        }
    }

    private fun end(type: String, event: JsonObject): ResponsesStreamEnd? = when (type) {
        TEXT_DELTA -> if (event.string("delta") == null) invalid(type) else null
        "response.output_item.done" -> itemDone(event["item"] as? JsonObject)
        "response.completed", "response.incomplete", "response.failed" -> terminal(type, event["response"] as? JsonObject)
        "error" -> providerFailure(JsonObject(event.filterKeys { it in setOf("code", "message", "param") }))
        else -> null
    }

    private fun itemDone(item: JsonObject?): ResponsesStreamEnd? {
        if (item?.isFunctionCall != true) return null
        if (!allowTools) return ResponsesStreamEnd.Failed(StreamErrorReason.UnexpectedToolCalls)
        if (json.functionCall(item) != null) completedCalls++
        return null
    }

    private fun terminal(type: String, response: JsonObject?): ResponsesStreamEnd =
        when (val result = response?.let { json.parseResponse(it, model) } ?: ResponsesResult.Invalid) {
            is ResponsesResult.Parsed -> finished(result.response)
            is ResponsesResult.ProviderFailure -> providerFailure(result.error)
            ResponsesResult.Invalid -> invalid(type)
        }

    private fun finished(response: LlmGatewayResponse): ResponsesStreamEnd {
        val evidence = CompletionEvidence(response.finishReason, response.usage, response.providerModel, response.metadata)
        return when (response.finishReason) {
            "stop" -> ResponsesStreamEnd.Completed(evidence.copy(nativeItems = response.nativeItems), emptyList())

            "tool_calls" -> if (allowTools) {
                ResponsesStreamEnd.Completed(evidence.copy(nativeItems = response.nativeItems), response.toolCalls)
            } else {
                ResponsesStreamEnd.Failed(StreamErrorReason.UnexpectedToolCalls)
            }

            else -> ResponsesStreamEnd.Failed(StreamErrorReason.IncompleteCompletion(evidence))
        }
    }

    private fun providerFailure(error: JsonElement) =
        ResponsesStreamEnd.Failed(StreamErrorReason.ProviderError(detail = error.toString()))

    /** Names the event only: its data can contain native items. */
    private fun invalid(event: String) = ResponsesStreamEnd.Failed(StreamErrorReason.InvalidStreamEvent(event))

    private companion object {
        const val DATA_PREFIX = "data:"
        const val TEXT_DELTA = "response.output_text.delta"
    }
}
