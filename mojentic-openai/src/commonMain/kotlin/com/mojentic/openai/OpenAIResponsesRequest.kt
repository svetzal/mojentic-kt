package com.mojentic.openai

import com.mojentic.errors.LlmGatewayException
import com.mojentic.llm.CompletionConfig
import com.mojentic.llm.ImageContent
import com.mojentic.llm.LlmMessage
import com.mojentic.llm.LlmToolCall
import com.mojentic.llm.MessageContent
import com.mojentic.llm.MessageRole
import com.mojentic.llm.ResponseFormat
import com.mojentic.llm.TextContent
import com.mojentic.llm.messageText
import com.mojentic.llm.tools.LlmTool
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

// Request bodies for the Responses API, without I/O. Every control that the caller set is
// sent as it is, whatever the model: the provider decides what the model accepts.

/** Names the format of the native items that this API returns and accepts. */
internal const val RESPONSES_ITEMS: String = "openai_responses"

internal fun responsesRequest(
    model: String,
    messages: List<LlmMessage>,
    tools: List<LlmTool>?,
    config: CompletionConfig,
    stream: Boolean,
): JsonObject {
    config.rejectUnsupportedReasoning(messages)
    messages.rejectUnsealedReasoning()
    return buildJsonObject {
        put("model", model)
        put("input", JsonArray(messages.flatMap { it.toInputItems() }))
        put("store", false)
        config.maxTokens?.let { put("max_output_tokens", it) }
        config.temperature?.let { put("temperature", it) }
        config.reasoningEffort?.let { effort -> put("reasoning", buildJsonObject { put("effort", effort.openAIValue) }) }
        config.responseFormat?.let { format -> put("text", buildJsonObject { put("format", format.toTextFormat()) }) }
        if (!tools.isNullOrEmpty()) put("tools", JsonArray(tools.map { it.toFunctionTool() }))
        if (stream) put("stream", true)
    }
}

/** The API ignores a reasoning item without its encrypted content and does not report it. */
private fun List<LlmMessage>.rejectUnsealedReasoning() {
    val unsealed = flatMap { it.responsesItems.orEmpty() }.any { item ->
        item is JsonObject && item.string("type") == "reasoning" && item.string("encrypted_content").isNullOrEmpty()
    }
    if (unsealed) throw LlmGatewayException("A retained OpenAI reasoning item has no encrypted_content")
}

private val LlmMessage.responsesItems: JsonArray?
    get() = nativeItems?.takeIf { role == MessageRole.Assistant && it.api == RESPONSES_ITEMS }?.items

private fun LlmMessage.toInputItems(): List<JsonElement> = when (role) {
    MessageRole.System -> listOf(textItem())

    MessageRole.User -> listOf(contentParts?.takeIf { parts -> parts.any { it is ImageContent } }?.let(::imageItem) ?: textItem())

    MessageRole.Assistant -> responsesItems ?: (
        listOfNotNull(textItem().takeUnless { messageText().isNullOrEmpty() }) + toolCalls.orEmpty().map { it.toFunctionCall() }
        )

    MessageRole.Tool -> listOf(
        buildJsonObject {
            put("type", "function_call_output")
            put("call_id", toolCalls?.firstOrNull()?.id.orEmpty())
            put("output", messageText().orEmpty())
        },
    )
}

private fun LlmMessage.textItem(): JsonObject = buildJsonObject {
    put("role", role.wireValue)
    put("content", messageText().orEmpty())
}

private fun imageItem(parts: List<MessageContent>): JsonObject = buildJsonObject {
    put("role", MessageRole.User.wireValue)
    put(
        "content",
        buildJsonArray {
            for (part in parts) {
                add(
                    buildJsonObject {
                        when (part) {
                            is TextContent -> putPart("input_text", "text", part.text)
                            is ImageContent -> putPart("input_image", "image_url", "data:${part.mimeType};base64,${part.data}")
                        }
                    },
                )
            }
        },
    )
}

private fun JsonObjectBuilder.putPart(type: String, field: String, value: String) {
    put("type", type)
    put(field, value)
}

private fun LlmToolCall.toFunctionCall(): JsonObject = buildJsonObject {
    put("type", "function_call")
    put("call_id", id.orEmpty())
    put("name", name)
    put("arguments", arguments.toString())
}

/** Without `strict`, the API changes the schema: it makes optional parameters required. */
private fun LlmTool.toFunctionTool(): JsonObject = buildJsonObject {
    put("type", "function")
    put("name", descriptor.name)
    put("description", descriptor.description)
    put("parameters", descriptor.parameters)
    put("strict", false)
}

/** Without `strict`, the API treats a schema as strict and rejects ordinary ones. */
private fun ResponseFormat.toTextFormat(): JsonObject = buildJsonObject {
    val schema = (this@toTextFormat as? ResponseFormat.Json)?.schema
    when {
        this@toTextFormat is ResponseFormat.Text -> put("type", "text")

        schema == null -> put("type", "json_object")

        else -> {
            put("type", "json_schema")
            put("name", "response")
            put("schema", schema)
            put("strict", false)
        }
    }
}

/** The value of a string field, or null when it is absent or not a string. */
internal fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
