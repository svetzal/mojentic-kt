package com.mojentic.openai

import com.mojentic.errors.LlmGatewayException
import com.mojentic.llm.CompletionConfig
import com.mojentic.llm.CompletionEvidence
import com.mojentic.llm.CompletionStreamEvent
import com.mojentic.llm.GatewayStreamEvent
import com.mojentic.llm.LlmBroker
import com.mojentic.llm.LlmToolCall
import com.mojentic.llm.StreamErrorReason
import com.mojentic.llm.StreamEvent
import com.mojentic.llm.recovery.RecoveryException
import com.mojentic.llm.recovery.RecoveryFailure
import com.mojentic.llm.recovery.RecoveryPolicy
import com.mojentic.llm.recovery.RecoveryProviderResponseException
import com.mojentic.llm.recovery.RecoveryStreamClosedException
import com.mojentic.llm.recovery.RecoveryStreamException
import com.mojentic.omlx.RecoveryScriptedTransport
import com.mojentic.omlx.ScriptedReply
import com.mojentic.openai.OpenAIResponsesFixtures.LookupBalance
import com.mojentic.openai.OpenAIResponsesFixtures.MODEL
import com.mojentic.openai.OpenAIResponsesFixtures.argumentsDelta
import com.mojentic.openai.OpenAIResponsesFixtures.bodies
import com.mojentic.openai.OpenAIResponsesFixtures.constructedFailure
import com.mojentic.openai.OpenAIResponsesFixtures.constructedIncompleteToolCall
import com.mojentic.openai.OpenAIResponsesFixtures.constructedRefusal
import com.mojentic.openai.OpenAIResponsesFixtures.event
import com.mojentic.openai.OpenAIResponsesFixtures.hello
import com.mojentic.openai.OpenAIResponsesFixtures.json
import com.mojentic.openai.OpenAIResponsesFixtures.output
import com.mojentic.openai.OpenAIResponsesFixtures.read
import com.mojentic.openai.OpenAIResponsesFixtures.response
import com.mojentic.openai.OpenAIResponsesFixtures.scripted
import com.mojentic.openai.OpenAIResponsesFixtures.sse
import com.mojentic.openai.OpenAIResponsesFixtures.terminal
import com.mojentic.openai.OpenAIResponsesFixtures.textDelta
import com.mojentic.openai.OpenAIResponsesFixtures.with
import com.mojentic.tracer.LlmCallEvent
import com.mojentic.tracer.LlmResponseEvent
import com.mojentic.tracer.TracerSystem
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Streams through both streaming APIs, with and without recovery. */
class OpenAIResponsesStreamTest {
    private enum class Mode { GATEWAY, EVENTS }

    /** What a stream delivered, and how it ended. [failure] is null after success. */
    private class Outcome(
        val text: List<String>,
        val calls: List<LlmToolCall>,
        val evidence: CompletionEvidence?,
        val failure: StreamErrorReason?,
        val server: RecoveryScriptedTransport,
    )

    private val modes = Mode.entries.flatMap { mode -> listOf(mode to false, mode to true) }

    /** Plays [reply] and reduces both APIs, and both failure shapes, to one outcome. */
    private suspend fun play(mode: Pair<Mode, Boolean>, reply: ScriptedReply, policy: RecoveryPolicy = RecoveryPolicy()): Outcome {
        val config = CompletionConfig(recovery = policy.takeIf { mode.second })
        val text = mutableListOf<String>()
        val calls = mutableListOf<LlmToolCall>()
        var evidence: CompletionEvidence? = null
        var failure: StreamErrorReason? = null
        val server = scripted(reply) { gateway ->
            when (mode.first) {
                Mode.GATEWAY -> try {
                    gateway.stream(MODEL, hello, config = config).collect { event ->
                        assertNull(evidence, "nothing follows the terminal event")
                        when (event) {
                            is GatewayStreamEvent.Content -> text += event.text
                            is GatewayStreamEvent.ToolCalls -> calls += event.calls
                            is GatewayStreamEvent.Completed -> evidence = event.evidence
                            else -> error("unexpected $event")
                        }
                    }
                } catch (thrown: LlmGatewayException) {
                    failure = assertNotNull(thrown.reason, thrown.message)
                    evidence = thrown.completionEvidence
                } catch (thrown: RecoveryException) {
                    failure = thrown.failures.last().streamReason()
                    evidence = thrown.failures.last().inspectCompletionEvidence()
                }

                Mode.EVENTS -> gateway.streamEvents(MODEL, hello, config).collect { event ->
                    assertNull(evidence, "nothing follows the terminal event")
                    when (event) {
                        is CompletionStreamEvent.Content -> text += event.text

                        is CompletionStreamEvent.Completed -> evidence = event.evidence

                        is CompletionStreamEvent.Error -> {
                            val recovered = (event.reason as? StreamErrorReason.RequestFailed)?.cause as? RecoveryException
                            failure = recovered?.failures?.last()?.streamReason() ?: event.reason
                            evidence = event.evidence
                        }
                    }
                }
            }
        }
        assertEquals(listOf("POST /v1/responses HTTP/1.1"), server.requestLines)
        return Outcome(text, calls, evidence, failure, server)
    }

    /** The reason that a recovery failure keeps as private evidence. */
    private fun RecoveryFailure.streamReason(): StreamErrorReason = when (val cause = inspectCause()) {
        is RecoveryStreamClosedException -> StreamErrorReason.IncompleteStream(null)

        is RecoveryProviderResponseException -> StreamErrorReason.ProviderError(cause.inspectEvidence().toString())

        is RecoveryStreamException -> when (val evidence = cause.inspectEvidence()) {
            is CompletionEvidence -> StreamErrorReason.IncompleteCompletion(evidence)
            else -> evidence as StreamErrorReason
        }

        else -> error("unexpected cause $cause")
    }

    private fun events(name: String): List<JsonObject> =
        read("$name.sse").lines().filter { it.startsWith("data:") }.map { json(it.removePrefix("data:")) }

    private fun terminalResponse(name: String): JsonObject = events(name).last().getValue("response").jsonObject

    @Test
    fun aTextStreamEndsWithTheCompletedEventInAnyChunkSize() = runTest {
        val expected = terminalResponse("stream_text")
        for (mode in modes) {
            for (fragmented in listOf(false, true)) {
                val outcome = play(mode, ScriptedReply(200, read("stream_text.sse"), fragmented = fragmented))

                assertEquals(
                    json("""{"model":"$MODEL","input":[{"role":"user","content":"hello"}],"store":false,"stream":true}"""),
                    outcome.server.bodies().single(),
                )
                assertNull(outcome.failure)
                val evidence = assertNotNull(outcome.evidence)
                val message = expected.output().last().jsonObject.getValue("content").jsonArray.single().jsonObject
                assertEquals(message.string("text"), outcome.text.joinToString(""))
                assertEquals("stop" to MODEL, evidence.finishReason to evidence.providerModel)
                assertEquals(expected["usage"], evidence.usage)
                assertEquals(expected["id"], evidence.metadata?.get("id"))
                assertEquals(expected.output(), evidence.nativeItems?.items)
            }
        }
    }

    @Test
    fun unknownEventsCommentsReasoningAndEmptyTextAreIgnored() = runTest {
        val ghost = mapOf("delta" to JsonPrimitive("ghost"))
        val noise = ": comment\n" + event("response.hologram.delta", ghost) +
            event("response.reasoning_summary_text.delta", ghost) + textDelta("")
        for (mode in modes) {
            val outcome = play(mode, sse(noise, textDelta("hi"), noise, terminal(response("tool_round_3"))))
            assertEquals(listOf("hi"), outcome.text)
            assertNull(outcome.failure)
        }
    }

    @Test
    fun aToolCallStreamGivesOneCallAndTheCompleteItems() = runTest {
        val items = terminalResponse("stream_tool_call").output()
        // The earlier event has a different, incomplete value.
        val added = events("stream_tool_call").first { "item" in it }.getValue("item").jsonObject
        assertNotEquals(added["encrypted_content"], items.first().jsonObject["encrypted_content"])

        for (recovers in listOf(false, true)) {
            val outcome = play(Mode.GATEWAY to recovers, sse(read("stream_tool_call.sse")))
            val call = outcome.calls.single()
            assertEquals("lookup_balance" to 1153, call.name to call.arguments.getValue("account").jsonPrimitive.int)
            assertEquals("tool_calls", outcome.evidence?.finishReason)
            assertEquals("openai_responses", outcome.evidence?.nativeItems?.api)
            assertEquals(items, outcome.evidence?.nativeItems?.items)
        }
    }

    @Test
    fun aToolCallIsAnErrorInTheSingleTurnEventsApi() = runTest {
        val itemDone = event("response.output_item.done", mapOf("item" to response("tool_round_1").output().last()))
        for (body in listOf(read("stream_tool_call.sse"), itemDone, terminal(response("tool_round_1")))) {
            for (recovers in listOf(false, true)) {
                assertEquals(StreamErrorReason.UnexpectedToolCalls, play(Mode.EVENTS to recovers, sse(body)).failure)
            }
        }
    }

    @Test
    fun aTruncatedStreamReportsLengthWithItsEvidence() = runTest {
        for (mode in modes) {
            val outcome = play(mode, sse(textDelta("partial"), read("stream_truncated.sse")))
            assertEquals(listOf("partial"), outcome.text)
            assertEquals("length", assertIs<StreamErrorReason.IncompleteCompletion>(outcome.failure).evidence.finishReason)
            val evidence = assertNotNull(outcome.evidence)
            assertEquals("length", evidence.finishReason)
            assertEquals(JsonPrimitive(0), evidence.usage?.get("total_tokens"))
            assertEquals(json("""{"reason":"max_output_tokens"}"""), evidence.metadata?.get("incomplete_details"))
        }
    }

    @Test
    fun aConstructedRefusalIsNotASuccessfulStream() = runTest {
        for (mode in modes) {
            val outcome = play(mode, sse(terminal(constructedRefusal())))
            val reason = assertIs<StreamErrorReason.IncompleteCompletion>(outcome.failure)
            assertEquals("refusal", reason.evidence.finishReason)
            assertEquals(JsonPrimitive("I cannot help with that."), reason.evidence.metadata?.get("refusal"))
        }
    }

    @Test
    fun aStreamWithoutItsWholeTerminalEventIsIncomplete() = runTest {
        val whole = read("stream_text.sse")
        val beforeTerminal = whole.substringBefore("event: response.completed")
        // The second cut leaves the whole terminal object, without the end of its line.
        for (cut in listOf(beforeTerminal, whole.trimEnd(), "")) {
            for (mode in modes) {
                val outcome = play(mode, sse(cut))
                assertIs<StreamErrorReason.IncompleteStream>(outcome.failure)
                assertEquals(cut.isEmpty(), outcome.text.isEmpty())
            }
        }
    }

    @Test
    fun providerFailuresKeepTheirCode() = runTest {
        val error = mapOf("code" to JsonPrimitive("server_error"), "message" to JsonPrimitive("Failed."), "param" to JsonNull)
        // Both are constructed from OpenAI's documentation.
        for (body in listOf(terminal(constructedFailure()), event("error", error))) {
            for (mode in modes) {
                val reason = assertIs<StreamErrorReason.ProviderError>(play(mode, sse(body)).failure)
                assertEquals("server_error", json(reason.detail).string("code"))
            }
        }
    }

    @Test
    fun eventsThatCannotBeReadAreInvalidAndAreNotQuoted() = runTest {
        val badCall = json("""{"type":"function_call","call_id":"c","name":"n"}""")
        val cases = mapOf(
            "data: {broken\n\n" to "not a JSON event",
            "data: [DONE]\n\n" to "not a JSON event",
            "data: {\"no\":\"type\"}\n\n" to "not a JSON event",
            terminal(response("tool_round_1").with("output" to JsonArray(listOf(badCall)))) to "response.completed",
            event("response.completed") to "response.completed",
            event("response.output_text.delta", mapOf("delta" to json("""{"not":"text"}"""))) to "response.output_text.delta",
        )
        for ((body, name) in cases) {
            for (mode in modes) assertEquals(StreamErrorReason.InvalidStreamEvent(name), play(mode, sse(body)).failure)
        }
    }

    @Test
    fun anUnfinishedStreamRunsNoToolInTheBroker() = runTest {
        val bodies = listOf(
            read("stream_tool_call.sse").substringBefore("event: response.completed"),
            terminal(constructedIncompleteToolCall()),
            terminal(constructedFailure()),
        )
        for (body in bodies) {
            for (recovery in listOf(null, RecoveryPolicy())) {
                val tool = LookupBalance()
                val server = scripted(sse(body)) { gateway ->
                    val events = mutableListOf<StreamEvent>()
                    assertFailsWith<RuntimeException> {
                        LlmBroker(gateway).stream(MODEL, hello, listOf(tool), CompletionConfig(recovery = recovery)).collect {
                            events += it
                        }
                    }
                    assertEquals(emptyList(), events)
                }
                assertEquals(1, server.requests.size)
                assertEquals(emptyList(), tool.accounts)
            }
        }
    }

    @Test
    fun anHttpErrorIsTheProviderErrorInBothApis() = runTest {
        val body = response("error_orphan_tool_output").toString()
        for (mode in Mode.entries) {
            assertEquals(StreamErrorReason.ProviderError(body, 400), play(mode to false, ScriptedReply(400, body)).failure)
        }
    }

    @Test
    fun theFirstTokenIsTheFirstTextOrArgumentsDelta() = runTest {
        for ((first, kind) in listOf(textDelta("a") to "content", argumentsDelta("{") to "tool_call")) {
            val noise = event("response.output_item.added", mapOf("item" to json("""{"type":"reasoning"}"""))) +
                event("response.reasoning_summary_text.delta", mapOf("delta" to JsonPrimitive("thinking"))) +
                textDelta("") + argumentsDelta("")
            val reply = sse(noise, first, terminal(response("tool_round_3")))
            for (mode in Mode.entries) {
                // The clock is read at dispatch, at the first delta and at the end.
                val times = ArrayDeque(listOf(100L, 125L, 180L))
                val clock = RecoveryPolicy(monotonicClock = { if (times.size > 1) times.removeFirst() else times.first() })
                val metadata = play(mode to true, reply, clock).evidence?.metadata
                assertEquals(
                    buildJsonObject {
                        put("time_to_first_token_ms", 25)
                        put("first_token_kind", kind)
                        put("request_duration_ms", 80)
                    },
                    JsonObject(metadata.orEmpty().filterKeys { it.endsWith("_ms") || it == "first_token_kind" }),
                )
                val plain = play(mode to false, reply).evidence?.metadata
                assertEquals(JsonPrimitive(kind), plain?.get("first_token_kind"))
            }
        }
    }

    @Test
    fun aStreamWithoutTextOrArgumentsHasNoFirstToken() = runTest {
        for (mode in modes) {
            val metadata = assertNotNull(play(mode, sse(read("stream_truncated.sse"))).evidence?.metadata)
            assertTrue("request_duration_ms" in metadata)
            assertTrue("time_to_first_token_ms" !in metadata)
        }
    }

    @Test
    fun theEventsApiIsTracedWithTheApiAndWithoutNativeItems() = runTest {
        val tracer = TracerSystem()
        scripted(sse(read("stream_text.sse"))) { gateway -> LlmBroker(gateway, tracer).generateStreamEvents(MODEL, hello).toList() }

        val events = tracer.eventStore.getEvents()
        val call = events.filterIsInstance<LlmCallEvent>().single()
        val result = events.filterIsInstance<LlmResponseEvent>().single()
        assertEquals(buildJsonObject { put("api", "responses") }, call.metadata)
        assertEquals(JsonPrimitive("responses"), result.metadata?.get("api"))
        assertEquals(JsonPrimitive("completed"), result.metadata?.get("status"))
        assertTrue("encrypted" !in events.toString())
    }
}
