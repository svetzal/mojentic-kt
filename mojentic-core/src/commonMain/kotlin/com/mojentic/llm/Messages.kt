package com.mojentic.llm

import com.mojentic.errors.LlmGatewayException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Role of a message in an LLM conversation.
 *
 * Wire values are lowercase strings matching the OpenAI / Ollama conventions.
 */
@Serializable
public enum class MessageRole {
    System,
    User,
    Assistant,
    Tool,
    ;

    public val wireValue: String
        get() = name.lowercase()
}

/**
 * A typed content part of a message. `LlmMessage` carries either plain text
 * via [LlmMessage.content], or — when richer payloads are needed — a list of
 * [MessageContent] parts via [LlmMessage.contentParts].
 */
@Serializable
public sealed interface MessageContent

@Serializable
public data class TextContent(val text: String) : MessageContent

/**
 * Base64-encoded image content. [mimeType] follows IANA naming, e.g.
 * `image/png`, `image/jpeg`.
 */
@Serializable
public data class ImageContent(val data: String, val mimeType: String) : MessageContent

/**
 * A single tool-call request emitted by the LLM.
 *
 * @property id Provider-supplied call identifier, when present.
 * @property name Tool name as the LLM addressed it.
 * @property arguments Parsed JSON arguments object. Use the kotlinx.serialization
 *           `JsonObject` directly to avoid imposing a fixed value type.
 */
@Serializable
public data class LlmToolCall(val id: String? = null, val name: String, val arguments: JsonObject)

/**
 * A message in an LLM conversation. Accumulates during a chat session.
 *
 * Use the companion factories ([system], [user], [assistant], [tool]) for the
 * common shapes; construct directly for advanced cases.
 *
 * @property reasoningContent Native assistant reasoning, separate from visible text and tool results.
 * @property role Speaker role.
 * @property content Plain text content, when the message is a single text part.
 * @property contentParts Rich content parts (text + images), when present.
 * @property toolCalls Tool-call requests issued by an assistant message, or
 *           the call to which a tool message is responding.
 * @property nativeItems The provider's own record of an assistant turn. The broker adds it during a tool loop.
 *           It takes the place of [content] and [toolCalls] on the API that returned it, so set it to null
 *           when you edit the message.
 */
@Serializable
public data class LlmMessage(
    val role: MessageRole = MessageRole.User,
    val content: String? = null,
    val contentParts: List<MessageContent>? = null,
    val toolCalls: List<LlmToolCall>? = null,
    val reasoningContent: String? = null,
    val nativeItems: NativeItems? = null,
) {
    public companion object {
        public fun system(content: String): LlmMessage = LlmMessage(role = MessageRole.System, content = content)

        public fun user(content: String): LlmMessage = LlmMessage(role = MessageRole.User, content = content)

        public fun user(parts: List<MessageContent>): LlmMessage = LlmMessage(role = MessageRole.User, contentParts = parts)

        public fun assistant(content: String? = null, toolCalls: List<LlmToolCall>? = null): LlmMessage =
            LlmMessage(role = MessageRole.Assistant, content = content, toolCalls = toolCalls)

        public fun tool(content: String, toolCall: LlmToolCall): LlmMessage =
            LlmMessage(role = MessageRole.Tool, content = content, toolCalls = listOf(toolCall))
    }
}

/**
 * Plain message text for provider roles that accept text only.
 *
 * Explicit [LlmMessage.content], including an empty string, takes precedence.
 * Otherwise text parts are joined with newlines and image parts are omitted.
 */
public fun LlmMessage.messageText(): String? = content ?: contentParts
    ?.filterIsInstance<TextContent>()
    ?.joinToString("\n") { it.text }

/**
 * A non-streaming response from an [com.mojentic.llm.gateway.LlmGateway].
 *
 * @property content Assistant text response, when present.
 * @property toolCalls Tool calls requested by the LLM. Empty when no tools were called.
 * @property thinking Reasoning trace surfaced by the provider, when available.
 * @property structuredJson Structured JSON object, when a structured-output request was made.
 * @property usage Token usage exactly as the provider reported it, or null when it reported none.
 *           Never estimated.
 * @property providerModel Model name the provider reported, which can differ from the requested model.
 * @property finishReason Provider finish reason (for example `stop`, `length`, `tool_calls`).
 * @property metadata Other provider-reported response metadata (for example Ollama durations).
 * @property nativeItems The provider's own record of the turn, for an API that needs it sent back. Copy it to
 *           the assistant message if you run your own tool loop.
 */
public data class LlmGatewayResponse(
    val content: String? = null,
    val toolCalls: List<LlmToolCall> = emptyList(),
    val thinking: String? = null,
    val structuredJson: JsonElement? = null,
    val usage: JsonObject? = null,
    val providerModel: String? = null,
    val finishReason: String? = null,
    val metadata: JsonObject? = null,
    val nativeItems: NativeItems? = null,
)

/**
 * The structured object of a [LlmGateway.completeJsonResponse] result.
 *
 * @throws LlmGatewayException If there is none. For a response that was refused or cut off, the
 * [reason][LlmGatewayException.reason] is [StreamErrorReason.IncompleteCompletion] with the finish reason.
 */
public fun LlmGatewayResponse.requireStructuredJson(): JsonObject = structuredJson as? JsonObject ?: throw when (finishReason) {
    null, "stop" -> LlmGatewayException("Structured-output response carried no JSON object")

    else -> {
        val evidence = CompletionEvidence(finishReason, usage, providerModel, metadata)
        LlmGatewayException(
            "Structured output is incomplete: the response finished with $finishReason",
            completionEvidence = evidence,
            reason = StreamErrorReason.IncompleteCompletion(evidence),
        )
    }
}
