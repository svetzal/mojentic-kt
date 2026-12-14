package com.mojentic.llm.recovery

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Semantic output in the OpenAI Responses formats. Only text and tool-call arguments count.
// Every other event and item is raw progress.

private val RESPONSES_EVENT = Regex("\"type\"\\s*:\\s*\"response\\.")
private val PARTIAL_TEXT = Regex("\"type\"\\s*:\\s*\"response\\.output_text\\.delta\".*\"delta\"\\s*:\\s*\"[^\"]")
private val PARTIAL_ARGUMENTS = Regex("\"type\"\\s*:\\s*\"response\\.function_call_arguments\\.delta\".*\"delta\"\\s*:\\s*\"[^\"]")

/** Whether a stream line, complete or cut off, is a Responses event. */
internal fun isResponsesEvent(line: String): Boolean {
    val root = parseObject(line.removePrefix("data:")) ?: return RESPONSES_EVENT.containsMatchIn(line)
    return root.string("type")?.startsWith("response.") == true
}

/** Counts the output in one Responses event. An event that was cut off counts when any of its text arrived. */
internal fun responsesEventProgress(line: String): RecoverySemanticProgress {
    val root = parseObject(line.removePrefix("data:")) ?: return RecoverySemanticProgress(
        contentBytes = if (PARTIAL_TEXT.containsMatchIn(line)) 1 else 0,
        toolFragments = if (PARTIAL_ARGUMENTS.containsMatchIn(line)) 1 else 0,
    )
    val delta = root.string("delta").orEmpty()
    return when (root.string("type")) {
        "response.output_text.delta" -> RecoverySemanticProgress(contentBytes = delta.encodeToByteArray().size.toLong())
        "response.function_call_arguments.delta" -> RecoverySemanticProgress(toolFragments = if (delta.isEmpty()) 0 else 1)
        else -> RecoverySemanticProgress()
    }
}

/** Progress in a complete, ordinary response body. Null when the body is not a response object. */
internal fun responsesBodyProgress(bytes: ByteArray): RecoveryProgress? {
    val root = parseObject(bytes.decodeToString())?.takeIf { it.string("object") == "response" } ?: return null
    val items = (root["output"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    val text = items.filter { it.string("type") == "message" }
        .flatMap { (it["content"] as? JsonArray).orEmpty() }
        .sumOf { (it as? JsonObject)?.string("text").orEmpty().encodeToByteArray().size.toLong() }
    val calls = items.count { it.string("type") == "function_call" }
    return RecoveryProgress(
        headersReceived = true,
        rawBytes = bytes.size.toLong(),
        semanticObserved = text > 0 || calls > 0,
        contentObserved = text > 0,
        toolFragmentsObserved = calls > 0,
        completedToolCallsObserved = calls,
        replayUnsafe = true,
        observed = RecoverySemanticProgress(contentBytes = text, toolFragments = calls.toLong(), completedToolCalls = calls.toLong()),
    )
}

private fun parseObject(text: String): JsonObject? = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()

private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
