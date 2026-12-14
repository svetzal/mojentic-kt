package com.mojentic.openai

import com.mojentic.llm.ChatSession
import com.mojentic.llm.CompletionConfig
import com.mojentic.llm.LlmBroker
import com.mojentic.llm.LlmMessage
import com.mojentic.llm.ReasoningEffort
import com.mojentic.llm.StreamEvent
import com.mojentic.llm.recovery.RecoveryPolicy
import com.mojentic.omlx.RecoveryScriptedTransport
import com.mojentic.openai.OpenAIResponsesFixtures.LookupBalance
import com.mojentic.openai.OpenAIResponsesFixtures.MODEL
import com.mojentic.openai.OpenAIResponsesFixtures.bodies
import com.mojentic.openai.OpenAIResponsesFixtures.inputs
import com.mojentic.openai.OpenAIResponsesFixtures.json
import com.mojentic.openai.OpenAIResponsesFixtures.ok
import com.mojentic.openai.OpenAIResponsesFixtures.output
import com.mojentic.openai.OpenAIResponsesFixtures.prompt
import com.mojentic.openai.OpenAIResponsesFixtures.request
import com.mojentic.openai.OpenAIResponsesFixtures.response
import com.mojentic.openai.OpenAIResponsesFixtures.scripted
import com.mojentic.openai.OpenAIResponsesFixtures.sse
import com.mojentic.openai.OpenAIResponsesFixtures.terminal
import com.mojentic.openai.OpenAIResponsesFixtures.textDelta
import com.mojentic.openai.OpenAIResponsesFixtures.toolRounds
import com.mojentic.openai.OpenAIResponsesFixtures.with
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The provider's items in the requests of a tool loop and a chat session. */
class OpenAIResponsesToolLoopTest {
    private val question = listOf(LlmMessage.user(prompt))
    private val captured = toolRounds.map { request(it) }
    private val capturedInputs = captured.map { it.getValue("input").jsonArray }
    private val ordinary = toolRounds.map { ok(response(it)) }.toTypedArray()
    private val answer = response("tool_round_3").output().last().jsonObject.getValue("content").jsonArray.first().jsonObject.string("text")

    /** The captured rounds as streams. Each terminal event repeats the captured response object. */
    private val streamed = toolRounds.map { name ->
        sse(if (name == "tool_round_3") textDelta(answer.orEmpty()) else "", terminal(response(name)))
    }.toTypedArray()

    private fun user(text: String): JsonElement = json("""{"role":"user"}""").with("content" to JsonPrimitive(text))

    private fun assistant(text: String?): JsonElement = json("""{"role":"assistant"}""").with("content" to JsonPrimitive(text))

    @Test
    fun anOrdinaryLoopSendsTheCapturedRequestsAndRunsEachToolOnce() = runTest {
        val tool = LookupBalance()
        for (recovery in listOf(null, RecoveryPolicy())) {
            val config = CompletionConfig(maxTokens = 6000, reasoningEffort = ReasoningEffort.HIGH, recovery = recovery)
            val server = scripted(*ordinary) { gateway ->
                assertContains(LlmBroker(gateway).complete(MODEL, question, listOf(tool), config).content.orEmpty(), "48,211 cents")
            }
            // The captured requests also ask for a reasoning summary, which the library does not send.
            assertEquals(captured.map { JsonObject(it - "reasoning") }, server.bodies().map { JsonObject(it - "reasoning") })
            assertTrue(server.bodies().all { it["reasoning"] == json("""{"effort":"high"}""") })
            assertEquals(listOf(1153, 857), tool.accounts)
            tool.accounts.clear()
        }
    }

    @Test
    fun aStreamedLoopSendsTheCapturedItemsAndRunsEachToolOnce() = runTest {
        for (recovery in listOf(null, RecoveryPolicy())) {
            val tool = LookupBalance()
            val server = scripted(*streamed) { gateway ->
                val events = LlmBroker(gateway).stream(MODEL, question, listOf(tool), CompletionConfig(recovery = recovery)).toList()
                assertEquals(listOf(answer), events.filterIsInstance<StreamEvent.TextChunk>().map { it.text })
            }
            assertEquals(capturedInputs, server.inputs())
            assertEquals(listOf(1153, 857), tool.accounts)
        }
    }

    @Test
    fun theComparisonDetectsEachItemThatIsLostMovedOrChanged() = runTest {
        val server = scripted(*ordinary) { gateway -> LlmBroker(gateway).complete(MODEL, question, listOf(LookupBalance())) }
        val actual = server.inputs().last().toList()
        val expected = capturedInputs.last().toList()
        assertEquals(expected, actual)

        val native = expected.withIndex().filter { "id" in it.value.jsonObject }
        assertEquals(4, native.size)
        for ((index, item) in native) {
            val without = expected.take(index) + expected.drop(index + 1)
            assertNotEquals(without, actual)
            assertNotEquals(without + item, actual)
            for (field in item.jsonObject.keys) {
                val lost = JsonObject(item.jsonObject - field)
                val altered = item.jsonObject.with(field to JsonPrimitive("altered"))
                for (damaged in listOf(lost, altered)) assertNotEquals(expected.take(index) + damaged + expected.drop(index + 1), actual)
            }
        }
    }

    /** Runs the captured tool turn and one more turn, and returns the input of the last request. */
    private suspend fun secondTurnInput(preserve: Boolean, streaming: Boolean): List<JsonElement> {
        val next = if (streaming) sse(terminal(response("tool_round_3"))) else ok(response("tool_round_3"))
        val server: RecoveryScriptedTransport = scripted(*(if (streaming) streamed else ordinary), next) { gateway ->
            val session = ChatSession(
                LlmBroker(gateway),
                MODEL,
                tools = listOf(LookupBalance()),
                config = CompletionConfig(preserveReasoning = preserve),
            )
            for (text in listOf(prompt, "Thanks")) if (streaming) session.stream(text).toList() else session.send(text)
            if (!preserve) assertTrue(session.messages().all { it.nativeItems == null && it.toolCalls == null })
        }
        return server.inputs().last()
    }

    @Test
    fun aSessionThatPreservesReasoningKeepsTheWholeTurnWithItsItems() = runTest {
        val expected = capturedInputs.last() + response("tool_round_3").output() + user("Thanks")
        for (streaming in listOf(false, true)) assertEquals(expected, secondTurnInput(preserve = true, streaming = streaming))
    }

    @Test
    fun aSessionKeepsOnlyTheQuestionAndTheAnswerByDefault() = runTest {
        val expected = listOf(user(prompt), assistant(answer), user("Thanks"))
        for (streaming in listOf(false, true)) assertEquals(expected, secondTurnInput(preserve = false, streaming = streaming))
    }

    @Test
    fun itemsThatTheLibraryDoesNotKnowComeBackUnchanged() = runTest {
        val round = response("tool_round_1")
        val output = JsonArray(listOf(json("""{"type":"hologram","depth":[1,null]}""")) + round.output())
        val server = scripted(ok(round.with("output" to output)), ok(response("tool_round_3"))) { gateway ->
            LlmBroker(gateway).complete(MODEL, question, listOf(LookupBalance()))
        }
        assertEquals(output, JsonArray(server.inputs().last().drop(1).dropLast(1)))
    }
}
