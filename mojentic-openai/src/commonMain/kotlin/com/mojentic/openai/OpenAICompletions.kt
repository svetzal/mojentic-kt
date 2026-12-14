package com.mojentic.openai

import com.mojentic.llm.CompletionConfig
import com.mojentic.llm.CompletionStreamEvent
import com.mojentic.llm.GatewayStreamEvent
import com.mojentic.llm.LlmGatewayResponse
import com.mojentic.llm.LlmMessage
import com.mojentic.llm.recovery.RecoveryCapabilities
import com.mojentic.llm.tools.LlmTool
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject

/** The completions of one OpenAI API. [OpenAIGateway] documents the operations. */
internal interface OpenAICompletions {
    val recoveryCapabilities: RecoveryCapabilities

    suspend fun complete(
        model: String,
        messages: List<LlmMessage>,
        tools: List<LlmTool>?,
        config: CompletionConfig,
    ): LlmGatewayResponse

    suspend fun completeJsonResponse(
        model: String,
        messages: List<LlmMessage>,
        schema: JsonObject,
        config: CompletionConfig,
    ): LlmGatewayResponse

    fun stream(
        model: String,
        messages: List<LlmMessage>,
        tools: List<LlmTool>?,
        config: CompletionConfig,
    ): Flow<GatewayStreamEvent>

    fun streamEvents(model: String, messages: List<LlmMessage>, config: CompletionConfig): Flow<CompletionStreamEvent>
}
