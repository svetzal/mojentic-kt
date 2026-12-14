package com.mojentic.openai

import com.mojentic.errors.LlmGatewayException
import com.mojentic.llm.LlmBroker
import com.mojentic.llm.LlmGatewayResponse
import com.mojentic.llm.LlmToolCall
import com.mojentic.llm.StreamErrorReason
import com.mojentic.omlx.ScriptedReply
import com.mojentic.openai.OpenAIResponsesFixtures.LookupBalance
import com.mojentic.openai.OpenAIResponsesFixtures.MODEL
import com.mojentic.openai.OpenAIResponsesFixtures.bodies
import com.mojentic.openai.OpenAIResponsesFixtures.constructedFailure
import com.mojentic.openai.OpenAIResponsesFixtures.constructedIncompleteToolCall
import com.mojentic.openai.OpenAIResponsesFixtures.constructedRefusal
import com.mojentic.openai.OpenAIResponsesFixtures.hello
import com.mojentic.openai.OpenAIResponsesFixtures.json
import com.mojentic.openai.OpenAIResponsesFixtures.native
import com.mojentic.openai.OpenAIResponsesFixtures.ok
import com.mojentic.openai.OpenAIResponsesFixtures.output
import com.mojentic.openai.OpenAIResponsesFixtures.request
import com.mojentic.openai.OpenAIResponsesFixtures.response
import com.mojentic.openai.OpenAIResponsesFixtures.scripted
import com.mojentic.openai.OpenAIResponsesFixtures.textMessage
import com.mojentic.openai.OpenAIResponsesFixtures.with
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

/** How ordinary responses become the library's result. */
class OpenAIResponsesResultTest {
    @Serializable
    private data class City(val city: String)

    private suspend fun complete(response: JsonObject): LlmGatewayResponse {
        lateinit var result: LlmGatewayResponse
        scripted(ok(response)) { result = it.complete(MODEL, hello) }
        return result
    }

    private suspend fun rejected(response: JsonObject): LlmGatewayException = assertFailsWith { complete(response) }

    @Test
    fun aToolRoundHasCallsNativeItemsUsageAndMetadata() = runTest {
        val fixture = response("tool_round_1")
        val callId = fixture.output().last().jsonObject.string("call_id")

        assertEquals(
            LlmGatewayResponse(
                content = null,
                toolCalls = listOf(LlmToolCall(callId, "lookup_balance", buildJsonObject { put("account", 1153) })),
                usage = fixture.getValue("usage").jsonObject,
                providerModel = fixture.string("model"),
                finishReason = "tool_calls",
                metadata = JsonObject(mapOf("id" to fixture.getValue("id"), "status" to JsonPrimitive("completed"))),
                nativeItems = native(fixture.output()),
            ),
            complete(fixture),
        )
    }

    @Test
    fun textFromEveryMessageItemIsJoinedInOrder() = runTest {
        val output = JsonArray(listOf(textMessage("a", "b"), json("""{"type":"hologram","text":"ghost"}"""), textMessage("c")))
        val result = complete(response("tool_round_3").with("output" to output))
        assertEquals("abc" to "stop", result.content to result.finishReason)
        assertNull(result.thinking)
        assertEquals(output, result.nativeItems?.items)
    }

    @Test
    fun aTruncatedResponseFinishesWithLengthAndHasNoContent() = runTest {
        val fixture = response("truncated")
        val result = complete(fixture)
        assertNull(result.content)
        assertEquals("length", result.finishReason)
        assertEquals(fixture["usage"], result.usage)
        assertEquals(json("""{"reason":"max_output_tokens"}"""), result.metadata?.get("incomplete_details"))
        assertEquals(JsonPrimitive("incomplete"), result.metadata?.get("status"))
    }

    @Test
    fun anotherIncompleteReasonIsTheFinishReason() = runTest {
        val filtered = response("truncated").with("incomplete_details" to json("""{"reason":"content_filter"}"""))
        assertEquals("content_filter", complete(filtered).finishReason)
    }

    @Test
    fun aConstructedRefusalIsAFinishReasonWithItsTextInMetadata() = runTest {
        val refusal = constructedRefusal()
        val withCall = refusal.with("output" to JsonArray(refusal.output() + response("tool_round_1").output()))
        for (response in listOf(refusal, withCall)) {
            val result = complete(response)
            assertEquals("refusal", result.finishReason)
            assertEquals(JsonPrimitive("I cannot help with that."), result.metadata?.get("refusal"))
            assertEquals("", result.content)
            assertEquals(emptyList(), result.toolCalls)
        }
    }

    @Test
    fun aConstructedFailureIsAProviderErrorWithItsCode() = runTest {
        val reason = assertIs<StreamErrorReason.ProviderError>(rejected(constructedFailure()).reason)
        assertEquals("server_error", json(reason.detail).string("code"))
    }

    @Test
    fun anHttpErrorKeepsItsStatusAndBody() = runTest {
        val body = response("error_orphan_tool_output").toString()
        val server = scripted(ScriptedReply(400, body)) { gateway ->
            val failure = assertFailsWith<LlmGatewayException> { gateway.complete(MODEL, hello) }
            assertEquals(StreamErrorReason.ProviderError(body, 400), failure.reason)
        }
        assertEquals(1, server.requests.size)
    }

    @Test
    fun aResponseThatBreaksTheContractIsInvalid() = runTest {
        fun call(fields: String) = "output" to JsonArray(listOf(json("""{"type":"function_call",$fields}""")))
        val changes = listOf(
            "status" to JsonPrimitive("queued"),
            "status" to JsonNull,
            "status" to JsonPrimitive("incomplete"),
            "output" to JsonNull,
            call(""""call_id":"c","name":"n","arguments":"{""""),
            call(""""call_id":"c","name":"n","arguments":"[]""""),
            call(""""call_id":"c","name":"n""""),
            call(""""name":"n","arguments":"{}""""),
            call(""""call_id":"c","arguments":"{}""""),
        )
        for (change in changes) {
            assertEquals("OpenAI returned an invalid response object", rejected(response("tool_round_3").with(change)).message, "$change")
        }
        for (body in listOf("<html>", "[]")) {
            scripted(ScriptedReply(200, body)) { gateway -> assertFailsWith<LlmGatewayException> { gateway.complete(MODEL, hello) } }
        }
    }

    @Test
    fun anIncompleteResponseWithAFunctionCallRunsNoTool() = runTest {
        val tool = LookupBalance()
        val server = scripted(ok(constructedIncompleteToolCall())) { gateway ->
            val result = LlmBroker(gateway).complete(MODEL, hello, listOf(tool))
            assertEquals("length" to emptyList(), result.finishReason to result.toolCalls)
        }
        assertEquals(1, server.requests.size)
        assertEquals(emptyList(), tool.accounts)
    }

    @Test
    fun removedReasoningIsReportedInMetadataAndAWarningWithoutARetry() = runTest {
        val fixture = response("reasoning_removed")
        val previous = System.err
        val log = ByteArrayOutputStream()
        try {
            System.setErr(PrintStream(log))
            val server = scripted(ok(fixture)) { gateway ->
                val result = gateway.complete(MODEL, hello)
                assertEquals("tool_calls", result.finishReason)
                assertEquals(fixture["input_transformations"], result.metadata?.get("input_transformations"))
            }
            assertEquals(1, server.requests.size)
            complete(response("tool_round_1"))
        } finally {
            System.setErr(previous)
        }
        assertEquals(1, log.toString().lines().count { "OpenAI did not use 1 reasoning item(s)" in it }, log.toString())
    }

    @Test
    fun structuredOutputReturnsTheObjectAndSendsTheSchemaWithoutStrict() = runTest {
        val text = request("structured").getValue("text").jsonObject
        val schema = text.getValue("format").jsonObject.getValue("schema").jsonObject
        val server = scripted(ok(response("structured"))) { gateway ->
            assertEquals("Ottawa", gateway.completeJson(MODEL, hello, schema).string("city"))
        }
        assertEquals(text, server.bodies().single()["text"])
    }

    @Test
    fun structuredOutputUsesTheLastMessageOnly() = runTest {
        val fixture = response("structured")
        val output = JsonArray(listOf(textMessage("{}")) + fixture.output())
        scripted(ok(fixture.with("output" to output))) { gateway ->
            assertEquals("Ottawa", gateway.completeJson(MODEL, hello, JsonObject(emptyMap())).string("city"))
        }
    }

    @Test
    fun structuredTextThatIsNotAnObjectAndAMissingMessageAreErrors() = runTest {
        for (output in listOf(listOf(textMessage("no")), listOf(textMessage("[]")), emptyList())) {
            scripted(ok(response("structured").with("output" to JsonArray(output)))) { gateway ->
                val failure = assertFailsWith<LlmGatewayException> { gateway.completeJson(MODEL, hello, JsonObject(emptyMap())) }
                assertNull(failure.reason)
            }
        }
    }

    @Test
    fun aRefusedOrTruncatedObjectIsAnIncompleteCompletionWithItsReason() = runTest {
        for ((fixture, finishReason) in listOf(constructedRefusal() to "refusal", response("truncated") to "length")) {
            scripted(ok(fixture), ok(fixture)) { gateway ->
                val failures = listOf(
                    assertFailsWith<LlmGatewayException> { gateway.completeJson(MODEL, hello, JsonObject(emptyMap())) },
                    assertFailsWith<LlmGatewayException> { LlmBroker(gateway).completeJson<City>(MODEL, hello) },
                )
                for (failure in failures) {
                    val evidence = assertIs<StreamErrorReason.IncompleteCompletion>(failure.reason).evidence
                    assertEquals(finishReason, evidence.finishReason)
                    assertEquals(fixture["usage"], evidence.usage)
                    assertContains(failure.message.orEmpty(), finishReason)
                }
            }
        }
    }
}
