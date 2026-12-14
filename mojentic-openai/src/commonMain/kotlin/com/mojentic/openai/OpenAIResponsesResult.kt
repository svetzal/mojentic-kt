package com.mojentic.openai

import com.mojentic.llm.LlmGatewayResponse
import com.mojentic.llm.LlmToolCall
import com.mojentic.llm.NativeItems
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Response objects of the Responses API, without I/O.

private val logger = KotlinLogging.logger {}

private val REPORTED = listOf("id", "status", "incomplete_details", "input_transformations")

/** What one response object says. */
internal sealed interface ResponsesResult {
    /** A finished, refused or cut-off response. Its finish reason tells which. [output] is the provider's item list. */
    class Parsed(val response: LlmGatewayResponse, private val output: List<JsonObject>) : ResponsesResult {
        /** Structured output is the text of the last message only. */
        val lastMessage: String? get() = output.lastOrNull { it.isMessage }?.let { listOf(it).text() }
    }

    /** The provider reported `failed`, with its error document. */
    class ProviderFailure(val error: JsonElement) : ResponsesResult

    /** The object breaks the API's contract. It is not kept, because it can contain native items. */
    data object Invalid : ResponsesResult
}

/**
 * Converts a response object. [model] is the model that the request named.
 *
 * Tool calls come only with the finish reason `tool_calls`, so a caller cannot run one from
 * an unfinished response.
 */
internal fun Json.parseResponse(response: JsonObject, model: String): ResponsesResult = when (response.string("status")) {
    "failed" -> ResponsesResult.ProviderFailure(response["error"] ?: JsonNull)
    else -> parseOutput(response, model) ?: ResponsesResult.Invalid
}

private fun Json.parseOutput(response: JsonObject, model: String): ResponsesResult.Parsed? {
    val items = response["output"] as? JsonArray ?: return null
    val output = items.filterIsInstance<JsonObject>()
    val finishReason = finishReason(response, output) ?: return null
    val calls = if (finishReason == "tool_calls") output.filter { it.isFunctionCall }.map { functionCall(it) } else emptyList()
    if (null in calls) return null
    warnOfRemovedReasoning(response["input_transformations"])
    val messages = output.filter { it.isMessage }
    return ResponsesResult.Parsed(
        LlmGatewayResponse(
            content = if (messages.isEmpty()) null else messages.text(),
            toolCalls = calls.filterNotNull(),
            usage = response["usage"] as? JsonObject,
            providerModel = response.string("model"),
            finishReason = finishReason,
            metadata = metadata(response, output.refusals().takeIf { finishReason == "refusal" }),
            nativeItems = NativeItems(RESPONSES_ITEMS, model, items),
        ),
        output,
    )
}

/** The API has no finish reason, so this derives the one that the broker knows. Null means an invalid response. */
private fun finishReason(response: JsonObject, output: List<JsonObject>): String? = when (response.string("status")) {
    "completed" -> when {
        output.refusals().isNotEmpty() -> "refusal"
        output.any { it.isFunctionCall } -> "tool_calls"
        else -> "stop"
    }

    "incomplete" -> (response["incomplete_details"] as? JsonObject)?.string("reason")
        ?.let { if (it == "max_output_tokens") "length" else it }

    else -> null
}

/** The complete call that a `function_call` item holds, or null when it is not one. */
internal fun Json.functionCall(item: JsonObject): LlmToolCall? {
    val id = item.string("call_id") ?: return null
    val name = item.string("name") ?: return null
    val arguments = item.string("arguments")?.let { runCatching { parseToJsonElement(it) as? JsonObject }.getOrNull() } ?: return null
    return LlmToolCall(id, name, arguments)
}

private fun metadata(response: JsonObject, refusals: List<String>?): JsonObject? {
    val reported = REPORTED.mapNotNull { key ->
        response[key]?.takeUnless { it is JsonNull || (it is JsonArray && it.isEmpty()) }?.let { key to it }
    }.toMap()
    val refusal = refusals?.let { mapOf("refusal" to JsonPrimitive(it.joinToString(""))) }.orEmpty()
    return JsonObject(reported + refusal).takeIf { it.isNotEmpty() }
}

private fun warnOfRemovedReasoning(transformations: JsonElement?) {
    val removed = (transformations as? JsonArray).orEmpty().size
    if (removed > 0) {
        logger.warn {
            "OpenAI did not use $removed reasoning item(s) from this request. " +
                "The response metadata gives the reasons under input_transformations."
        }
    }
}

internal val JsonObject.isFunctionCall: Boolean get() = string("type") == "function_call"

private val JsonObject.isMessage: Boolean get() = string("type") == "message"

private fun List<JsonObject>.parts(type: String, field: String): List<String> = filter { it.isMessage }
    .flatMap { (it["content"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>() }
    .filter { it.string("type") == type }
    .mapNotNull { it.string(field) }

private fun List<JsonObject>.text(): String = parts("output_text", "text").joinToString("")

private fun List<JsonObject>.refusals(): List<String> = parts("refusal", "refusal")
