package com.mojentic.llm

import com.mojentic.llm.recovery.RecoveryCapabilities
import com.mojentic.llm.tools.LlmTool
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject

/**
 * Provider-agnostic LLM gateway.
 *
 * One interface per provider implementation lives in its own Gradle module
 * (e.g. `mojentic-ollama`). Gateways are thin Ktor-Client wrappers — they
 * translate between provider HTTP APIs and Mojentic's neutral types. No
 * business logic lives in a gateway.
 *
 * All methods are `suspend` or return a `Flow`. Cancellation of the calling
 * coroutine propagates to the underlying HTTP request.
 *
 * Recovery configuration is validated when [com.mojentic.llm.recovery.RecoveryPolicy]
 * is constructed. Invalid values throw [com.mojentic.errors.InvalidRecoveryPolicyException]
 * before any completion, callback or tool execution; these APIs accept only validated policies.
 */
public interface LlmGateway {
    /**
     * Endpoint-scoped recovery facilities with inspected documentation and evidence limitations.
     * Custom gateways default to unknown. This does not describe model features or certify
     * remote termination when the caller cancels local HTTP work.
     */
    public val recoveryCapabilities: RecoveryCapabilities
        get() = RecoveryCapabilities()

    /**
     * The provider API that completions use, for a gateway that supports more than one. The broker
     * records it in trace metadata under `api`. Null records nothing.
     */
    public val completionApi: String?
        get() = null

    /**
     * Single-shot completion.
     *
     * @param model Provider-side model identifier (e.g. `qwen2.5:7b` for Ollama).
     * @param messages Conversation history.
     * @param tools Tools to expose to the LLM. Empty / null means no tools.
     * @param config Shared completion knobs.
     * @return Aggregated gateway response. The broker — not the gateway —
     *         decides what to do with tool calls.
     */
    public suspend fun complete(
        model: String,
        messages: List<LlmMessage>,
        tools: List<LlmTool>? = null,
        config: CompletionConfig = CompletionConfig(),
    ): LlmGatewayResponse

    /**
     * Structured-output completion. The provider is instructed to return a
     * JSON object matching [schema].
     *
     * @return The parsed JSON element. The broker / `completeJson<T>` deserialises into `T`.
     */
    public suspend fun completeJson(
        model: String,
        messages: List<LlmMessage>,
        schema: JsonObject,
        config: CompletionConfig = CompletionConfig(),
    ): JsonObject

    /**
     * Structured-output completion that also returns provider evidence.
     *
     * The parsed object is in [LlmGatewayResponse.structuredJson]; usage,
     * provider model, finish reason and metadata are filled where the provider
     * reports them. The default wraps [completeJson] and reports no evidence.
     */
    public suspend fun completeJsonResponse(
        model: String,
        messages: List<LlmMessage>,
        schema: JsonObject,
        config: CompletionConfig = CompletionConfig(),
    ): LlmGatewayResponse = LlmGatewayResponse(structuredJson = completeJson(model, messages, schema, config))

    /**
     * Streaming completion. Returns a cold `Flow` that emits one
     * [GatewayStreamEvent] per chunk. Cancellation tears down the HTTP request.
     */
    public fun stream(
        model: String,
        messages: List<LlmMessage>,
        tools: List<LlmTool>? = null,
        config: CompletionConfig = CompletionConfig(),
    ): Flow<GatewayStreamEvent>

    /**
     * Returns advertised capacity for the exact [model], or null when not advertised.
     * Lookup never changes subsequent completion configuration or requests.
     * Existing custom gateways inherit the request-free null default.
     * @throws com.mojentic.errors.LlmGatewayException On transport, HTTP or malformed metadata responses.
     */
    public suspend fun modelContextWindow(model: String): ModelContextWindow? = null

    /**
     * List models the provider currently advertises.
     *
     * Some providers (e.g. OpenAI) only return models the API key is licensed
     * for; others (Ollama) return the locally pulled set.
     */
    public suspend fun availableModels(): List<String>
}
