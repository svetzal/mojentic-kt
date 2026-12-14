package com.mojentic.openai

import com.mojentic.errors.LlmGatewayException
import com.mojentic.llm.CompletionConfig
import com.mojentic.llm.CompletionEvidence
import com.mojentic.llm.CompletionStreamEvent
import com.mojentic.llm.GatewayStreamEvent
import com.mojentic.llm.LlmBroker
import com.mojentic.llm.LlmGatewayResponse
import com.mojentic.llm.LlmMessage
import com.mojentic.llm.StreamErrorReason
import com.mojentic.llm.recovery.RecoveryCancellationException
import com.mojentic.llm.recovery.RecoveryCategory
import com.mojentic.llm.recovery.RecoveryException
import com.mojentic.llm.recovery.RecoveryFailure
import com.mojentic.llm.recovery.RecoveryPolicy
import com.mojentic.llm.recovery.RecoveryProvider
import com.mojentic.omlx.ScriptedReply
import com.mojentic.openai.OpenAIResponsesFixtures.LookupBalance
import com.mojentic.openai.OpenAIResponsesFixtures.MODEL
import com.mojentic.openai.OpenAIResponsesFixtures.argumentsDelta
import com.mojentic.openai.OpenAIResponsesFixtures.constructedFailure
import com.mojentic.openai.OpenAIResponsesFixtures.event
import com.mojentic.openai.OpenAIResponsesFixtures.hello
import com.mojentic.openai.OpenAIResponsesFixtures.json
import com.mojentic.openai.OpenAIResponsesFixtures.native
import com.mojentic.openai.OpenAIResponsesFixtures.ok
import com.mojentic.openai.OpenAIResponsesFixtures.output
import com.mojentic.openai.OpenAIResponsesFixtures.read
import com.mojentic.openai.OpenAIResponsesFixtures.response
import com.mojentic.openai.OpenAIResponsesFixtures.scripted
import com.mojentic.openai.OpenAIResponsesFixtures.sse
import com.mojentic.openai.OpenAIResponsesFixtures.terminal
import com.mojentic.openai.OpenAIResponsesFixtures.textDelta
import com.mojentic.openai.OpenAIResponsesFixtures.with
import com.mojentic.tracer.TracerSystem
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Recovery evidence, and the privacy of native items in everything that the library formats. */
class OpenAIResponsesRecoveryTest {
    private val admitAll get() = CompletionConfig(recovery = RecoveryPolicy(maxAttempts = 2, admission = { true }, sleep = {}))
    private val busy = ScriptedReply(503, """{"error":{"code":"server_error","message":"busy"}}""")
    private val retained = listOf(LlmMessage.assistant("x").copy(nativeItems = native(response("tool_round_1").output())))

    /** Each operation, reduced to whether it succeeded. A streamed failure is thrown in both streaming APIs. */
    private val ordinary: suspend (OpenAIGateway, List<LlmMessage>, CompletionConfig) -> Unit = { gateway, messages, config ->
        gateway.complete(MODEL, messages, config = config)
    }
    private val streams = listOf<suspend (OpenAIGateway, List<LlmMessage>, CompletionConfig) -> Unit>(
        { gateway, messages, config ->
            assertIs<GatewayStreamEvent.Completed>(gateway.stream(MODEL, messages, config = config).toList().last())
        },
        { gateway, messages, config ->
            val last = gateway.streamEvents(MODEL, messages, config).toList().last()
            (last as? CompletionStreamEvent.Error)?.let { throw assertIs<StreamErrorReason.RequestFailed>(it.reason).cause }
        },
    )

    private suspend fun failure(
        reply: ScriptedReply,
        config: CompletionConfig = admitAll,
        operation: suspend (OpenAIGateway, List<LlmMessage>, CompletionConfig) -> Unit = ordinary,
    ): RecoveryFailure {
        lateinit var failure: RecoveryFailure
        val server = scripted(reply) { gateway ->
            failure = assertFailsWith<RecoveryException> { operation(gateway, hello, config) }.failures.single()
        }
        assertEquals(listOf("POST /v1/responses HTTP/1.1"), server.requestLines)
        return failure
    }

    @Test
    fun aRetrySendsAnIdenticalBodyWithTheNativeItems() = runTest {
        val cases = streams.map { it to sse(read("stream_text.sse")) } + (ordinary to ok(response("tool_round_3")))
        for ((operation, reply) in cases) {
            val server = scripted(busy, reply) { operation(it, retained, admitAll) }
            assertEquals(2, server.requests.size)
            assertContentEquals(server.requests.first(), server.requests.last())
            assertContains(server.requests.last().decodeToString(), "encrypted-placeholder-01")
        }
    }

    @Test
    fun aRejectionIsASafeErrorWithoutAnUnlistedCode() = runTest {
        for (operation in streams + ordinary) {
            val failure = failure(ScriptedReply(400, response("error_orphan_tool_output").toString()), operation = operation)
            assertEquals(RecoveryCategory.HTTP, failure.category)
            assertEquals(400, failure.status)
            assertEquals(RecoveryProvider.OPENAI, failure.provider)
            assertNull(failure.providerCode)
        }
    }

    @Test
    fun aRejectedReasoningItemKeepsItsCauseForInspectionOnly() = runTest {
        val body = response("error_reasoning_altered").toString()
        val failure = failure(ScriptedReply(400, body))
        assertEquals(null, failure.providerCode)
        assertContains(failure.inspectBytes().decodeToString(), "invalid_encrypted_content")
    }

    @Test
    fun failedAndInvalidResponsesAreTypedFailuresAndAreNotSentAgain() = runTest {
        val failed = failure(ok(constructedFailure()))
        assertEquals(RecoveryCategory.PROVIDER_RESPONSE to "server_error", failed.category to failed.providerCode)
        for (operation in streams) {
            val streamed = failure(sse(terminal(constructedFailure())), operation = operation)
            assertEquals(RecoveryCategory.PROVIDER_RESPONSE to "server_error", streamed.category to streamed.providerCode)
        }
        val invalid = failure(ok(response("tool_round_3").with("status" to JsonPrimitive("queued"))))
        assertEquals(RecoveryCategory.PROTOCOL, invalid.category)
    }

    @Test
    fun theBrokerReturnsTheSameTruncatedResponseWithRecovery() = runTest {
        scripted(ok(response("truncated")), ok(response("truncated"))) { gateway ->
            for (recovery in listOf(null, RecoveryPolicy())) {
                val result = LlmBroker(gateway).complete(MODEL, hello, config = CompletionConfig(recovery = recovery))
                assertEquals("length", result.finishReason)
            }
        }
    }

    @Test
    fun reasoningAndUnknownEventsDoNotPreventARetry() = runTest {
        val cut = event("response.reasoning_summary_text.delta", mapOf("delta" to JsonPrimitive("ghost"))) +
            event("response.hologram.delta", mapOf("delta" to JsonPrimitive("ghost")))
        for (operation in streams) {
            val server = scripted(sse(cut), sse(read("stream_text.sse"))) { operation(it, hello, admitAll) }
            assertEquals(2, server.requests.size)
        }
    }

    @Test
    fun aRequestIsNeverSentAgainAfterTextOrAToolFragment() = runTest {
        for ((body, observed) in listOf(textDelta("partial") to (7L to 0L), argumentsDelta("{") to (0L to 1L))) {
            for (operation in streams) {
                val progress = failure(sse(body), operation = operation).progress
                assertEquals(observed, progress.observed.contentBytes to progress.observed.toolFragments)
                assertEquals(observed.first, progress.delivered.contentBytes)
            }
        }
    }

    @Test
    fun aCompleteCallThatWasReceivedIsObservedButNotDelivered() = runTest {
        val cut = read("stream_tool_call.sse").substringBefore("event: response.completed")
        val progress = failure(sse(cut), operation = streams.first()).progress
        assertEquals(1L to 6L, progress.observed.completedToolCalls to progress.observed.toolFragments)
        assertEquals(0L to 0L, progress.delivered.completedToolCalls to progress.delivered.toolFragments)
    }

    /** Cancels the caller when the response bytes are captured, and returns the recorded failure. */
    private suspend fun TestScope.cancelledOnCapture(
        reply: ScriptedReply,
        operation: suspend (OpenAIGateway, List<LlmMessage>, CompletionConfig) -> Unit,
    ): RecoveryFailure {
        var cancellation: RecoveryCancellationException? = null
        scripted(reply) { gateway ->
            lateinit var caller: Job
            val policy = RecoveryPolicy(capture = { if (it.inspectResponse() != null) caller.cancel() })
            caller = launch {
                try {
                    operation(gateway, hello, CompletionConfig(recovery = policy))
                } catch (cancelled: RecoveryCancellationException) {
                    cancellation = cancelled
                    throw cancelled
                }
            }
            caller.join()
        }
        return assertNotNull(cancellation).failures.single()
    }

    @Test
    fun cancellationAfterOutputArrivedReportsWhatItContained() = runTest {
        val body = response("tool_round_1").toString()
        val received = cancelledOnCapture(ScriptedReply(200, body), ordinary).progress
        assertEquals(body.encodeToByteArray().size.toLong(), received.rawBytes)
        assertEquals(0L to 1L, received.observed.contentBytes to received.observed.completedToolCalls)

        for (operation in streams) {
            val streamed = cancelledOnCapture(sse(textDelta("partial"), argumentsDelta("{")), operation).progress
            assertEquals(7L to 1L, streamed.observed.contentBytes to streamed.observed.toolFragments)
            assertEquals(0L to 0L, streamed.delivered.contentBytes to streamed.delivered.toolFragments)
        }
    }

    @Test
    fun tracesNameTheApiAndHoldNoNativeItems() = runTest {
        val chat = ScriptedReply(200, """{"choices":[{"message":{"role":"assistant","content":"a"},"finish_reason":"stop"}]}""")
        for ((api, reply) in mapOf(OpenAIApi.Responses to ok(response("tool_round_1")), OpenAIApi.ChatCompletions to chat)) {
            val tracer = TracerSystem()
            scripted(reply, api = api) { gateway -> LlmBroker(gateway, tracer).generateResponse(MODEL, retained) }
            val events = tracer.eventStore.getEvents()
            assertEquals(2, events.size)
            for (event in events) assertContains(event.toString(), "\"api\":\"${api.id}\"")
            assertFalse("encrypted-placeholder" in events.toString())
        }
    }

    @Test
    fun formattingErrorsAndLogsOmitNativeItems() = runTest {
        val (reasoning, call) = response("tool_round_1").output().map { it.jsonObject }
        val sealed = reasoning.with("encrypted_content" to JsonPrimitive(SENTINEL))
        val items = JsonArray(listOf(sealed, call))
        val first = response("tool_round_1").with("output" to items)
        val cutOff = terminal(response("truncated").with("output" to JsonArray(listOf(sealed))))
        val invalid = first.with("status" to JsonPrimitive("queued"))
        val itemOnly = event("response.output_item.done", mapOf("item" to sealed))
        val formatted = mutableListOf<String>()

        val previous = System.err to System.out
        val log = ByteArrayOutputStream()
        try {
            System.setErr(PrintStream(log))
            System.setOut(PrintStream(log))
            for (recovery in listOf(null, RecoveryPolicy())) {
                val config = CompletionConfig(recovery = recovery)
                // Two ordinary requests, then each stream that fails, in both streaming APIs.
                scripted(ok(first), ok(invalid)) { gateway ->
                    formatted += assertFailsWith<RuntimeException> {
                        LlmBroker(gateway).complete(MODEL, hello, listOf(LookupBalance()), config)
                    }.stackTraceToString()
                }
                for (body in listOf(
                    cutOff,
                    itemOnly,
                    terminal(
                        invalid.with(
                            "status" to JsonPrimitive("completed"),
                            "output" to JsonPrimitive(1),
                        ),
                    ),
                )) {
                    scripted(sse(body), sse(body)) { gateway ->
                        val thrown = assertFailsWith<RuntimeException> { gateway.stream(MODEL, hello, config = config).toList() }
                        formatted += thrown.stackTraceToString()
                        formatted += (thrown as? LlmGatewayException)?.let { "${it.reason} ${it.completionEvidence}" }.orEmpty()
                        formatted += gateway.streamEvents(MODEL, hello, config).toList().toString()
                    }
                }
            }
        } finally {
            System.setErr(previous.first)
            System.setOut(previous.second)
        }

        val native = native(items)
        formatted += listOf(
            native,
            LlmMessage.assistant("x").copy(nativeItems = native),
            LlmGatewayResponse(nativeItems = native),
            CompletionEvidence(nativeItems = native),
        ).map { it.toString() }
        formatted += log.toString()
        for (text in formatted) assertFalse(SENTINEL in text, text)
        assertEquals("NativeItems(openai_responses, 2 item(s))", native.toString())
    }

    private companion object {
        const val SENTINEL = "SENTINEL-ENCRYPTED"
    }
}
