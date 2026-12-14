package com.mojentic.anthropic

import com.mojentic.errors.LlmGatewayException
import com.mojentic.llm.CompletionConfig
import com.mojentic.llm.GatewayStreamEvent
import com.mojentic.llm.LlmMessage
import com.mojentic.llm.MessageRole
import com.mojentic.llm.ReasoningEffort
import com.mojentic.llm.ReasoningProfile
import com.mojentic.llm.recovery.RecoveryPolicy
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AnthropicReasoningTest {
    private val question = listOf(LlmMessage.user("question"))

    private fun modes(gateway: AnthropicGateway, messages: List<LlmMessage>, config: CompletionConfig): List<suspend () -> Unit> = listOf(
        { gateway.complete("claude-any", messages, config = config) },
        { gateway.completeJson("claude-any", messages, JsonObject(emptyMap()), config) },
        { gateway.stream("claude-any", messages, config = config).toList() },
    )

    @Test
    fun everyEffortIsSentAsTheNativeControlInEveryMode() = runTest {
        val controls = mapOf(
            null to "{}",
            ReasoningEffort.DISABLED to """{"thinking":{"type":"disabled"}}""",
            ReasoningEffort.ENABLED to """{"thinking":{"type":"adaptive"}}""",
            ReasoningEffort.LOW to """{"output_config":{"effort":"low"}}""",
            ReasoningEffort.MEDIUM to """{"output_config":{"effort":"medium"}}""",
            ReasoningEffort.HIGH to """{"output_config":{"effort":"high"}}""",
            ReasoningEffort.XHIGH to """{"output_config":{"effort":"xhigh"}}""",
        )
        for ((effort, expected) in controls) {
            for (recovery in listOf(null, RecoveryPolicy())) {
                val sent = mutableListOf<JsonObject>()
                val gateway = AnthropicGateway(
                    "key",
                    engine = MockEngine { request ->
                        sent += Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                        respond("""{"error":{"type":"invalid_request_error","message":"not on this model"}}""", HttpStatusCode.BadRequest)
                    },
                )
                val calls = modes(gateway, question, CompletionConfig(reasoningEffort = effort, recovery = recovery))
                // The provider's rejection is the error. Nothing is sent a second time without the control.
                calls.forEach { call -> assertFailsWith<Exception> { call() } }
                gateway.close()
                val fields = sent.map { body ->
                    JsonObject(body.filterKeys { it in setOf("thinking", "output_config", "reasoning_effort") })
                }
                assertEquals(List(calls.size) { Json.parseToJsonElement(expected) }, fields, "$effort")
            }
        }
    }

    @Test
    fun aRejectedEffortReportsTheProvidersMessage() = runTest {
        val gateway = AnthropicGateway(
            "key",
            engine = MockEngine { respond("""{"error":{"message":"thinking cannot be disabled"}}""", HttpStatusCode.BadRequest) },
        )
        val config = CompletionConfig(reasoningEffort = ReasoningEffort.DISABLED)
        val failure = assertFailsWith<LlmGatewayException> { gateway.complete("claude-any", question, config = config) }
        gateway.close()
        assertContains(failure.message.orEmpty(), "400")
        assertContains(failure.message.orEmpty(), "thinking cannot be disabled")
    }

    @Test
    fun reasoningHistoryAndAnyProfileFailBeforeHttp() = runTest {
        val history = question + LlmMessage(MessageRole.Assistant, reasoningContent = "native")
        val cases = listOf(
            question to CompletionConfig(preserveReasoning = true),
            question to CompletionConfig(reasoningProfile = ReasoningProfile.qwen38()),
            question to CompletionConfig(reasoningProfile = ReasoningProfile.qwen38(), reasoningEffort = ReasoningEffort.XHIGH),
            history to CompletionConfig(),
        )
        for ((messages, config) in cases) {
            val gateway = AnthropicGateway("key", engine = MockEngine { error("Unexpected HTTP") })
            modes(gateway, messages, config).forEach { call -> assertFailsWith<LlmGatewayException> { call() } }
            gateway.close()
        }
    }

    @Test
    fun redactedThinkingIsNotAnErrorInAResponseOrAStream() = runTest {
        val block = """{"type":"redacted_thinking","data":"opaque"}"""
        val body = """{"content":[$block,{"type":"text","text":"answer"}],"stop_reason":"end_turn"}"""
        val stream = listOf(
            """{"type":"message_start","message":{"model":"m","content":[]}}""",
            """{"type":"content_block_start","index":0,"content_block":$block}""",
            """{"type":"content_block_stop","index":0}""",
            """{"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}""",
            """{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"answer"}}""",
            """{"type":"content_block_stop","index":1}""",
            """{"type":"message_delta","delta":{"stop_reason":"end_turn"}}""",
            """{"type":"message_stop"}""",
        ).joinToString("") { "data: $it\n\n" }
        for (recovery in listOf(null, RecoveryPolicy())) {
            val config = CompletionConfig(recovery = recovery)
            val ordinary = AnthropicGateway("key", engine = MockEngine { respond(body) })
            val response = ordinary.complete("m", question, config = config)
            assertEquals("answer" to null, response.content to response.thinking)
            ordinary.close()
            val streaming = AnthropicGateway("key", engine = MockEngine { respond(stream) })
            val events = streaming.stream("m", question, config = config).toList()
            assertEquals(listOf(GatewayStreamEvent.Content("answer")), events.filterNot { it is GatewayStreamEvent.Completed })
            streaming.close()
        }
    }
}
