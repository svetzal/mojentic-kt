package com.mojentic.openai

import com.mojentic.errors.LlmGatewayException
import com.mojentic.llm.CompletionConfig
import com.mojentic.llm.LlmMessage
import com.mojentic.llm.ReasoningEffort

/**
 * Checks what both OpenAI APIs reject before a request. The provider decides which
 * effort a model accepts, so no check here depends on the model name.
 */
internal fun CompletionConfig.rejectUnsupportedReasoning(messages: List<LlmMessage>) {
    val unsupported = when {
        reasoningEffort == ReasoningEffort.ENABLED -> "the effort ENABLED, because it has no native equivalent"
        reasoningProfile != null -> "a reasoning profile"
        messages.any { it.reasoningContent != null } -> "reasoningContent in messages"
        else -> return
    }
    throw LlmGatewayException("OpenAI does not support $unsupported")
}

/** OpenAI's own name for the effort. */
internal val ReasoningEffort.openAIValue: String
    get() = if (this == ReasoningEffort.DISABLED) "none" else wireValue
