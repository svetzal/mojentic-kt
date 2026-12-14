package com.mojentic.openai

import com.mojentic.errors.LlmGatewayException
import com.mojentic.llm.CompletionConfig
import com.mojentic.llm.LlmMessage
import com.mojentic.llm.MessageRole
import com.mojentic.llm.ReasoningEffort
import com.mojentic.llm.ReasoningProfile
import com.mojentic.llm.recovery.RecoveryPolicy
import com.mojentic.omlx.RecoveryScriptedTransport
import com.mojentic.omlx.ScriptedReply
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class OpenAIReasoningControlsTest {
    private val question = listOf(LlmMessage.user("question"))

    /** Runs each entry point once and ignores the outcome: the request or its absence is the result. */
    private suspend fun everyMode(gateway: OpenAIGateway, model: String, messages: List<LlmMessage>, config: CompletionConfig) {
        listOf<suspend () -> Unit>(
            { gateway.complete(model, messages, config = config) },
            { gateway.completeJson(model, messages, JsonObject(emptyMap()), config) },
            { gateway.stream(model, messages, config = config).toList() },
            { gateway.streamEvents(model, messages, config).toList() },
        ).forEach { call -> runCatching { call() } }
    }

    @Test
    fun everyNativeEffortIsSentForEveryModelOnChatCompletions() = runTest {
        val efforts = mapOf(
            null to null,
            ReasoningEffort.DISABLED to "none",
            ReasoningEffort.LOW to "low",
            ReasoningEffort.MEDIUM to "medium",
            ReasoningEffort.HIGH to "high",
            ReasoningEffort.XHIGH to "xhigh",
        )
        for (model in listOf("o3", "gpt-4o", "model-nobody-registered")) {
            for ((effort, sent) in efforts) {
                for (recovery in listOf(null, RecoveryPolicy())) {
                    RecoveryScriptedTransport(List(MODES) { ScriptedReply(400, "{}") }).use { server ->
                        val gateway = OpenAIGateway("key", server.url, engine = server.engine)
                        everyMode(gateway, model, question, CompletionConfig(reasoningEffort = effort, recovery = recovery))
                        gateway.close()
                        val bodies = server.requests.map { Json.parseToJsonElement(it.decodeToString()).jsonObject }
                        assertEquals(List(MODES) { sent?.let(::JsonPrimitive) }, bodies.map { it["reasoning_effort"] }, "$model $effort")
                    }
                }
            }
        }
    }

    @Test
    fun anUnregisteredModelUsesMaxTokensOnChatCompletions() = runTest {
        for (model in listOf("gpt-9-next", "o3-next")) {
            RecoveryScriptedTransport(listOf(ScriptedReply(400, "{}"))).use { server ->
                val gateway = OpenAIGateway("key", server.url, engine = server.engine)
                assertFailsWith<LlmGatewayException> { gateway.complete(model, question, config = CompletionConfig(maxTokens = 9)) }
                gateway.close()
                val body = Json.parseToJsonElement(server.requests.single().decodeToString()).jsonObject
                assertEquals(JsonPrimitive(9), body["max_tokens"])
                assertTrue("max_completion_tokens" !in body)
            }
        }
    }

    @Test
    fun unsupportedReasoningFailsBeforeAnyRequest() = runTest {
        val history = question + LlmMessage(MessageRole.Assistant, content = "visible", reasoningContent = "native")
        val cases = listOf(
            question to CompletionConfig(reasoningEffort = ReasoningEffort.ENABLED),
            question to CompletionConfig(reasoningProfile = ReasoningProfile.qwen38()),
            question to CompletionConfig(preserveReasoning = true),
            history to CompletionConfig(),
        )
        for ((messages, config) in cases) {
            RecoveryScriptedTransport(emptyList()).use { server ->
                val gateway = OpenAIGateway("key", server.url, engine = server.engine)
                assertFailsWith<LlmGatewayException> { gateway.complete("o3", messages, config = config) }
                assertFailsWith<LlmGatewayException> { gateway.completeJson("o3", messages, JsonObject(emptyMap()), config) }
                assertFailsWith<LlmGatewayException> { gateway.stream("o3", messages, config = config).toList() }
                everyMode(gateway, "o3", messages, config)
                everyMode(gateway, "o3", messages, config.copy(recovery = RecoveryPolicy()))
                gateway.close()
                assertTrue(server.requests.isEmpty(), "$config")
            }
        }
    }

    private companion object {
        const val MODES = 4
    }
}
