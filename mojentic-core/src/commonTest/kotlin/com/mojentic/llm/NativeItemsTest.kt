package com.mojentic.llm

import com.mojentic.errors.LlmGatewayException
import com.mojentic.llm.tools.LlmTool
import com.mojentic.llm.tools.ToolDescriptor
import com.mojentic.llm.tools.ToolOutcome
import com.mojentic.llm.tools.ToolRunner
import com.mojentic.tracer.TracerSystem
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull

/** Plays [replies] in order, as ordinary responses or as streams, and records what it was sent. */
private class ScriptedGateway(private vararg val replies: LlmGatewayResponse, override val completionApi: String? = null) : LlmGateway {
    val sent = mutableListOf<List<LlmMessage>>()

    private fun next(messages: List<LlmMessage>): LlmGatewayResponse {
        sent += messages
        return replies[sent.lastIndex]
    }

    override suspend fun complete(
        model: String,
        messages: List<LlmMessage>,
        tools: List<LlmTool>?,
        config: CompletionConfig,
    ): LlmGatewayResponse = next(messages)

    override suspend fun completeJson(
        model: String,
        messages: List<LlmMessage>,
        schema: JsonObject,
        config: CompletionConfig,
    ): JsonObject = next(messages).requireStructuredJson()

    override fun stream(
        model: String,
        messages: List<LlmMessage>,
        tools: List<LlmTool>?,
        config: CompletionConfig,
    ): Flow<GatewayStreamEvent> {
        val reply = next(messages)
        return listOfNotNull(
            reply.content?.let { GatewayStreamEvent.Content(it) },
            reply.toolCalls.takeIf { it.isNotEmpty() }?.let { GatewayStreamEvent.ToolCalls(it) },
            GatewayStreamEvent.Completed(CompletionEvidence(nativeItems = reply.nativeItems)),
        ).asFlow()
    }

    override suspend fun availableModels(): List<String> = emptyList()
}

private object Echo : LlmTool {
    override val descriptor = ToolDescriptor("echo", "echo", buildJsonObject { put("type", "object") })
    override suspend fun execute(arguments: JsonObject): String = "echoed"
}

/** A runner that has nothing to run. */
private object NoTools : ToolRunner {
    override suspend fun runBatch(calls: List<LlmToolCall>, tools: List<LlmTool>, correlationId: String?): List<ToolOutcome> = emptyList()
}

class NativeItemsTest {
    private val items = NativeItems("some_api", "m", Json.parseToJsonElement("""[{"type":"reasoning","secret":"SENTINEL"}]""").jsonArray)
    private val calls = listOf("a", "b").map { LlmToolCall(it, "echo", JsonObject(emptyMap())) }
    private val round = LlmGatewayResponse(content = "checking", toolCalls = calls, finishReason = "tool_calls", nativeItems = items)
    private val answer = LlmGatewayResponse(content = "done", finishReason = "stop", nativeItems = items.copy(model = "m2"))
    private val hello = listOf(LlmMessage.user("hello"))
    private val toolTurn = listOf(
        LlmMessage(MessageRole.Assistant, content = "checking", toolCalls = calls, nativeItems = items),
        LlmMessage.tool("echoed", calls[0]),
        LlmMessage.tool("echoed", calls[1]),
    )

    @Test
    fun formattingShowsTheApiAndTheCountOnly() {
        assertEquals("NativeItems(some_api, 1 item(s))", items.toString())
        for (holder in listOf(
            toolTurn.first(),
            round,
            CompletionEvidence(nativeItems = items),
        )) {
            assertFalse("SENTINEL" in holder.toString())
        }
    }

    @Test
    fun aMessageKeepsItsItemsThroughSerialization() {
        val encoded = Json.encodeToString(LlmMessage.serializer(), toolTurn.first())
        assertEquals(toolTurn.first(), Json.decodeFromString(LlmMessage.serializer(), encoded))
    }

    @Test
    fun theBrokerSendsTheItemsBackWithoutBeingAsked() = runTest {
        val ordinary = ScriptedGateway(round, answer)
        LlmBroker(ordinary).complete("m", hello, listOf(Echo))
        assertEquals(hello + toolTurn, ordinary.sent.last())

        val streamed = ScriptedGateway(round, answer)
        LlmBroker(streamed).stream("m", hello, listOf(Echo)).toList()
        assertEquals(hello + toolTurn, streamed.sent.last())
    }

    private suspend fun ChatSession.ask(streaming: Boolean) {
        if (streaming) stream("hello").toList() else send("hello")
    }

    @Test
    fun aSessionKeepsTheWholeTurnOnlyWhenItPreservesReasoning() = runTest {
        for (streaming in listOf(false, true)) {
            for (preserve in listOf(false, true)) {
                val session = ChatSession(
                    LlmBroker(ScriptedGateway(round, answer)),
                    "m",
                    tools = listOf(Echo),
                    config = CompletionConfig(preserveReasoning = preserve),
                )
                session.ask(streaming)
                val kept = if (preserve) {
                    toolTurn + LlmMessage.assistant(
                        "done",
                    ).copy(nativeItems = answer.nativeItems)
                } else {
                    listOf(LlmMessage.assistant("done"))
                }
                assertEquals(hello + kept, session.messages(), "streaming=$streaming preserve=$preserve")
            }
        }
    }

    @Test
    fun aPreservedSessionKeepsOnlyTheTextOfAnUnfinishedAnswerOrOfCallsThatDidNotRun() = runTest {
        val cutOff = answer.copy(content = "par", finishReason = "length")
        for ((reply, text) in listOf(cutOff to "par", round to "checking")) {
            val broker = LlmBroker(ScriptedGateway(reply), toolRunner = NoTools)
            val session = ChatSession(broker, "m", config = CompletionConfig(preserveReasoning = true))
            session.send("hello")
            assertEquals(hello + LlmMessage.assistant(text), session.messages())
        }
        val streamed =
            ChatSession(LlmBroker(ScriptedGateway(round), toolRunner = NoTools), "m", config = CompletionConfig(preserveReasoning = true))
        streamed.ask(streaming = true)
        assertEquals(hello + LlmMessage.assistant("checking"), streamed.messages())
    }

    @Test
    fun tracesNameTheGatewaysApiAndHoldNoItems() = runTest {
        for (api in listOf(null, "some_api")) {
            for (streaming in listOf(false, true)) {
                val tracer = TracerSystem()
                val broker = LlmBroker(ScriptedGateway(round, answer, completionApi = api), tracer)
                if (streaming) broker.stream("m", hello, listOf(Echo)).toList() else broker.complete("m", hello, listOf(Echo))
                val events = tracer.eventStore.getEvents()
                assertFalse("SENTINEL" in events.toString() || "NativeItems" in events.toString())
                assertEquals(if (api == null) 0 else 4, events.count { "\"api\":\"some_api\"" in it.toString() })
            }
        }
    }

    @Test
    fun aStructuredResponseWithoutAnObjectIsAnErrorWithItsReason() {
        val value = buildJsonObject { put("a", 1) }
        assertEquals(value, LlmGatewayResponse(structuredJson = value, finishReason = "stop").requireStructuredJson())

        val refused = assertFailsWith<LlmGatewayException> { LlmGatewayResponse(finishReason = "refusal").requireStructuredJson() }
        assertEquals("refusal", assertIs<StreamErrorReason.IncompleteCompletion>(refused.reason).evidence.finishReason)
        assertNull(assertFailsWith<LlmGatewayException> { LlmGatewayResponse(finishReason = "stop").requireStructuredJson() }.reason)
    }
}
