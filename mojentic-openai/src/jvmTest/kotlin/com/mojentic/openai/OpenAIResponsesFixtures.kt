package com.mojentic.openai

import com.mojentic.llm.LlmMessage
import com.mojentic.llm.NativeItems
import com.mojentic.llm.tools.LlmTool
import com.mojentic.llm.tools.ToolDescriptor
import com.mojentic.omlx.RecoveryScriptedTransport
import com.mojentic.omlx.ScriptedReply
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Captured Responses exchanges, copied unchanged from `fixtures/openai_responses` in the monorepo.
 * Responses that the capture does not have are built here, and their names start with `constructed`.
 */
internal object OpenAIResponsesFixtures {
    const val MODEL = "gpt-6.2-sol"
    val hello = listOf(LlmMessage.user("hello"))
    val toolRounds = listOf("tool_round_1", "tool_round_2", "tool_round_3")

    fun read(file: String): String =
        checkNotNull(javaClass.getResourceAsStream("/openai_responses/$file")) {
            "No fixture $file"
        }.use { it.readBytes().decodeToString() }

    fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    fun response(name: String): JsonObject = json(read("$name.json"))

    fun request(name: String): JsonObject = json(read("$name.request.json"))

    /** The user prompt that started the captured tool conversation. */
    val prompt: String = request("tool_round_1").getValue("input").jsonArray.first().jsonObject.getValue("content").jsonPrimitive.content

    fun JsonObject.with(vararg changes: Pair<String, JsonElement>): JsonObject = JsonObject(this + changes)

    fun JsonObject.output(): JsonArray = getValue("output").jsonArray

    fun native(items: JsonArray, api: String = "openai_responses"): NativeItems = NativeItems(api, MODEL, items)

    fun textMessage(vararg parts: String): JsonObject = buildJsonObject {
        put("type", "message")
        putJsonArray("content") {
            parts.forEach { text ->
                add(
                    buildJsonObject {
                        put("type", "output_text")
                        put("text", text)
                    },
                )
            }
        }
    }

    /** Constructed from OpenAI's documentation. No capture exists. */
    fun constructedRefusal(): JsonObject {
        val part = buildJsonObject {
            put("type", "refusal")
            put("refusal", "I cannot help with that.")
        }
        val message = JsonObject(textMessage() + ("content" to buildJsonArray { add(part) }))
        return response("structured").with("output" to buildJsonArray { add(message) })
    }

    /** Constructed from OpenAI's documentation. No capture exists. */
    fun constructedFailure(): JsonObject = response("truncated").with(
        "status" to JsonPrimitive("failed"),
        "incomplete_details" to JsonNull,
        "output" to JsonArray(emptyList()),
        "error" to buildJsonObject {
            put("code", "server_error")
            put("message", "The model failed to respond.")
        },
    )

    /** Constructed: the first tool round, stopped by the output limit. */
    fun constructedIncompleteToolCall(): JsonObject = response("tool_round_1").with(
        "status" to JsonPrimitive("incomplete"),
        "incomplete_details" to buildJsonObject { put("reason", "max_output_tokens") },
    )

    fun ok(response: JsonObject): ScriptedReply = ScriptedReply(200, response.toString())

    fun sse(vararg events: String): ScriptedReply = ScriptedReply(200, events.joinToString(""))

    fun event(type: String, fields: Map<String, JsonElement> = emptyMap()): String =
        "event: $type\ndata: ${JsonObject(mapOf("type" to JsonPrimitive(type)) + fields)}\n\n"

    fun textDelta(text: String): String = event("response.output_text.delta", mapOf("delta" to JsonPrimitive(text)))

    fun argumentsDelta(text: String): String = event("response.function_call_arguments.delta", mapOf("delta" to JsonPrimitive(text)))

    /** The terminal event that carries a response object. */
    fun terminal(response: JsonObject): String =
        event("response.${response.getValue("status").jsonPrimitive.content}", mapOf("response" to response))

    fun RecoveryScriptedTransport.bodies(): List<JsonObject> = requests.map { json(it.decodeToString()) }

    fun RecoveryScriptedTransport.inputs(): List<JsonArray> = bodies().map { it.getValue("input").jsonArray }

    /** Runs [block] with the default gateway and a scripted provider, and returns the scripted provider. */
    suspend fun scripted(
        vararg replies: ScriptedReply,
        api: OpenAIApi = OpenAIApi.Responses,
        block: suspend (OpenAIGateway) -> Unit,
    ): RecoveryScriptedTransport = RecoveryScriptedTransport(replies.toList()).also { server ->
        server.use {
            val gateway = OpenAIGateway("credential-secret", "${server.url}/v1", engine = server.engine, api = api)
            try {
                block(gateway)
            } finally {
                gateway.close()
            }
        }
    }

    /** Answers the captured conversation's lookups and records each account. */
    class LookupBalance : LlmTool {
        val accounts = mutableListOf<Int>()

        override val descriptor = ToolDescriptor(
            name = "lookup_balance",
            description = "Return the balance in cents for an account number",
            parameters = buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("account") { put("type", "integer") }
                    putJsonObject("currency") { put("type", "string") }
                }
                putJsonArray("required") { add(JsonPrimitive("account")) }
            },
        )

        override suspend fun execute(arguments: JsonObject): String {
            val account = arguments.getValue("account").jsonPrimitive.int
            accounts += account
            return mapOf(1153 to "48211", 857 to "90017").getValue(account)
        }
    }
}
