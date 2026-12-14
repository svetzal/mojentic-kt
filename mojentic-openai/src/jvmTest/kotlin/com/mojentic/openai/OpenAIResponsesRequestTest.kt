package com.mojentic.openai

import com.mojentic.errors.LlmGatewayException
import com.mojentic.llm.CompletionConfig
import com.mojentic.llm.ImageContent
import com.mojentic.llm.LlmGateway
import com.mojentic.llm.LlmMessage
import com.mojentic.llm.LlmToolCall
import com.mojentic.llm.MessageRole
import com.mojentic.llm.ReasoningEffort
import com.mojentic.llm.ResponseFormat
import com.mojentic.llm.TextContent
import com.mojentic.ollama.OllamaGateway
import com.mojentic.omlx.OmlxGateway
import com.mojentic.omlx.RecoveryScriptedTransport
import com.mojentic.omlx.ScriptedReply
import com.mojentic.openai.OpenAIResponsesFixtures.LookupBalance
import com.mojentic.openai.OpenAIResponsesFixtures.MODEL
import com.mojentic.openai.OpenAIResponsesFixtures.bodies
import com.mojentic.openai.OpenAIResponsesFixtures.hello
import com.mojentic.openai.OpenAIResponsesFixtures.inputs
import com.mojentic.openai.OpenAIResponsesFixtures.json
import com.mojentic.openai.OpenAIResponsesFixtures.native
import com.mojentic.openai.OpenAIResponsesFixtures.ok
import com.mojentic.openai.OpenAIResponsesFixtures.output
import com.mojentic.openai.OpenAIResponsesFixtures.request
import com.mojentic.openai.OpenAIResponsesFixtures.response
import com.mojentic.openai.OpenAIResponsesFixtures.scripted
import com.mojentic.openai.OpenAIResponsesFixtures.with
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What the gateway sends to each API. */
class OpenAIResponsesRequestTest {
    private val answer get() = ok(response("tool_round_3"))

    /** The input that one ordinary request sends for [messages]. */
    private suspend fun input(vararg messages: LlmMessage): JsonArray =
        scripted(answer) { it.complete(MODEL, messages.toList()) }.inputs().single()

    private suspend fun body(config: CompletionConfig, model: String = MODEL): JsonObject =
        scripted(answer) { it.complete(model, hello, config = config) }.bodies().single()

    private fun items(text: String): JsonArray = Json.parseToJsonElement(text).jsonArray

    @Test
    fun theDefaultGatewaySendsToResponsesUnderTheBaseUrl() = runTest {
        val server = scripted(answer) { gateway ->
            gateway.complete(MODEL, hello)
            assertEquals("responses", gateway.completionApi)
        }

        assertEquals(listOf("POST /v1/responses HTTP/1.1"), server.requestLines)
        assertEquals("Bearer credential-secret", server.requestHeaders.single()["authorization"])
        assertEquals(
            json("""{"model":"$MODEL","input":[{"role":"user","content":"hello"}],"store":false}"""),
            server.bodies().single(),
        )
    }

    @Test
    fun chatCompletionsWhenSelectedSendsItsOwnBodyToItsOwnPath() = runTest {
        val reply = ScriptedReply(200, """{"choices":[{"message":{"role":"assistant","content":"hi"},"finish_reason":"stop"}]}""")
        val server = scripted(reply, api = OpenAIApi.ChatCompletions) { gateway ->
            assertEquals("hi", gateway.complete(MODEL, hello).content)
            assertEquals("chat_completions", gateway.completionApi)
        }

        assertEquals(listOf("POST /v1/chat/completions HTTP/1.1"), server.requestLines)
        assertEquals(
            json("""{"model":"$MODEL","messages":[{"role":"user","content":[{"type":"text","text":"hello"}]}]}"""),
            server.bodies().single(),
        )
    }

    @Test
    fun modelListingIsTheSameForBothApis() = runTest {
        for (api in OpenAIApi.entries) {
            val server = scripted(ScriptedReply(200, """{"data":[{"id":"gpt-4o"}]}"""), api = api) { gateway ->
                assertEquals(listOf("gpt-4o"), gateway.availableModels())
            }
            assertEquals(listOf("GET /v1/models HTTP/1.1"), server.requestLines)
        }
    }

    @Test
    fun aRejectionIsNotSentToTheOtherApi() = runTest {
        val server = scripted(ScriptedReply(404, """{"error":{"code":"model_not_found"}}""")) { gateway ->
            assertFailsWith<LlmGatewayException> { gateway.complete(MODEL, hello) }
        }
        assertEquals(listOf("POST /v1/responses HTTP/1.1"), server.requestLines)
    }

    @Test
    fun everyControlIsSentForAModelThatTheLibraryDoesNotKnow() = runTest {
        val controls = CompletionConfig(temperature = 0.3, maxTokens = 64, reasoningEffort = ReasoningEffort.XHIGH)
        for (model in listOf("model-nobody-registered", "o3", "gpt-4o")) {
            assertEquals(
                json(
                    """{"model":"$model","input":[{"role":"user","content":"hello"}],"store":false,
                        "max_output_tokens":64,"temperature":0.3,"reasoning":{"effort":"xhigh"}}""",
                ),
                body(controls, model),
            )
        }
    }

    @Test
    fun toolsAreFlatAndNotStrict() = runTest {
        val server = scripted(answer) { it.complete(MODEL, hello, listOf(LookupBalance())) }
        assertEquals(request("tool_round_1")["tools"], server.bodies().single()["tools"])
        val none = scripted(answer) { it.complete(MODEL, hello, emptyList()) }
        assertFalse("tools" in none.bodies().single())
    }

    @Test
    fun eachResponseFormatHasItsOwnTextFormat() = runTest {
        val schema = json("""{"type":"object"}""")
        val formats = mapOf(
            ResponseFormat.Text to """{"format":{"type":"text"}}""",
            ResponseFormat.Json() to """{"format":{"type":"json_object"}}""",
            ResponseFormat.Json(schema) to
                """{"format":{"type":"json_schema","name":"response","schema":{"type":"object"},"strict":false}}""",
        )
        for ((format, text) in formats) assertEquals(json(text), body(CompletionConfig(responseFormat = format))["text"])
        assertFalse("text" in body(CompletionConfig()))
    }

    @Test
    fun systemAndUserTextKeepTheirOrderAndRoles() = runTest {
        assertEquals(
            items("""[{"role":"system","content":"be brief"},{"role":"user","content":"one"},{"role":"user","content":"two"}]"""),
            input(
                LlmMessage.system("be brief"),
                LlmMessage.user("one"),
                LlmMessage(MessageRole.User, contentParts = listOf(TextContent("two"))),
            ),
        )
    }

    @Test
    fun anImageIsAnInputImageWithADataUrl() = runTest {
        val expected = request("image").getValue("input").jsonArray
        val parts = expected.single().jsonObject.getValue("content").jsonArray.map { it.jsonObject }
        val text = parts.first().string("text").orEmpty()
        val (mimeType, data) = parts.last().string("image_url").orEmpty().removePrefix("data:").split(";base64,")

        assertEquals(expected, input(LlmMessage(MessageRole.User, contentParts = listOf(TextContent(text), ImageContent(data, mimeType)))))
    }

    @Test
    fun anAssistantMessageWithoutNativeItemsIsItsTextAndThenItsCalls() = runTest {
        val call = LlmToolCall("call_1", "lookup_balance", buildJsonObject { put("account", 1153) })
        val callItem = """{"type":"function_call","call_id":"call_1","name":"lookup_balance","arguments":"{\"account\":1153}"}"""
        val output = """{"type":"function_call_output","call_id":"call_1","output":"48211"}"""

        assertEquals(
            items("""[{"role":"assistant","content":"Looking."},$callItem,$output]"""),
            input(LlmMessage.assistant("Looking.", toolCalls = listOf(call)), LlmMessage.tool("48211", call)),
        )
        for (empty in listOf(null, "")) {
            assertEquals(items("[$callItem]"), input(LlmMessage.assistant(empty, toolCalls = listOf(call))))
        }
    }

    @Test
    fun nativeItemsReplaceContentAndCallsWithUnknownTypesAndFieldsIncluded() = runTest {
        val native = items(
            """[{"type":"hologram","data":[1,null,{"x":true}]},
                {"type":"reasoning","encrypted_content":"e","future":{"a":1}},{"type":"message","content":[]}]""",
        )
        val call = LlmToolCall("other", "other", JsonObject(emptyMap()))
        assertEquals(native, input(LlmMessage.assistant("other", toolCalls = listOf(call)).copy(nativeItems = native(native))))
    }

    @Test
    fun nativeItemsAreSentWhenTheModelHasChanged() = runTest {
        val items = response("tool_round_1").output()
        val message = LlmMessage.assistant("x").copy(nativeItems = native(items).copy(model = "another-model"))
        assertEquals(items, input(message))
    }

    @Test
    fun nativeItemsOfAnotherApiAreIgnored() = runTest {
        val message = LlmMessage.assistant("visible").copy(nativeItems = native(response("tool_round_1").output(), api = "another_api"))
        assertEquals(items("""[{"role":"assistant","content":"visible"}]"""), input(message))
    }

    @Test
    fun retainedReasoningWithoutItsEncryptedContentFailsBeforeAnyRequest() = runTest {
        val (reasoning, call) = response("tool_round_1").output().map { it.jsonObject }
        val damaged = listOf<JsonElement>(JsonNull, JsonPrimitive(""), JsonPrimitive(1)).map { reasoning.with("encrypted_content" to it) } +
            JsonObject(reasoning - "encrypted_content")
        for (item in damaged) {
            val messages = listOf(LlmMessage.assistant("x").copy(nativeItems = native(JsonArray(listOf(item, call)))))
            val server = scripted { gateway ->
                assertFailsWith<LlmGatewayException> { gateway.complete(MODEL, messages) }
                assertFailsWith<LlmGatewayException> { gateway.completeJson(MODEL, messages, JsonObject(emptyMap())) }
                assertFailsWith<LlmGatewayException> { gateway.stream(MODEL, messages).toList() }
                gateway.streamEvents(MODEL, messages).toList()
            }
            assertTrue(server.requests.isEmpty(), "$item")
        }
    }

    @Test
    fun otherGatewaysUseContentAndCallsAndSendNoNativeItems() = runTest {
        val openAiReply = """{"choices":[{"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}"""
        val gateways = listOf<Pair<(RecoveryScriptedTransport) -> LlmGateway, String>>(
            { server: RecoveryScriptedTransport ->
                OpenAIGateway("key", server.url, engine = server.engine, api = OpenAIApi.ChatCompletions)
            } to openAiReply,
            { server: RecoveryScriptedTransport -> OmlxGateway(server.url, engine = server.engine) } to openAiReply,
            { server: RecoveryScriptedTransport -> OllamaGateway(server.url, engine = server.engine) } to
                """{"message":{"role":"assistant","content":"ok"},"done":true}""",
        )
        val call = LlmToolCall("call_1", "lookup_balance", buildJsonObject { put("account", 1153) })
        val messages = hello + LlmMessage.assistant("visible", toolCalls = listOf(call))
            .copy(nativeItems = native(response("tool_round_1").output())) + LlmMessage.tool("48211", call)

        for ((gateway, reply) in gateways) {
            RecoveryScriptedTransport(listOf(ScriptedReply(200, reply))).use { server ->
                assertEquals("ok", gateway(server).complete("m", messages).content)
                val sent = server.requests.single().decodeToString()
                assertFalse("encrypted-placeholder" in sent || "native" in sent, sent)
                val assistant = json(sent).getValue("messages").jsonArray[1].jsonObject
                assertEquals("visible", assistant.string("content"))
                assertTrue("lookup_balance" in assistant.getValue("tool_calls").toString())
            }
        }
    }
}
