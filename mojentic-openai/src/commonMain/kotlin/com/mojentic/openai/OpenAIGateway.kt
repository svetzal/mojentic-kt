package com.mojentic.openai

import com.mojentic.errors.LlmGatewayException
import com.mojentic.llm.CompletionConfig
import com.mojentic.llm.CompletionStreamEvent
import com.mojentic.llm.GatewayStreamEvent
import com.mojentic.llm.LlmGateway
import com.mojentic.llm.LlmGatewayResponse
import com.mojentic.llm.LlmMessage
import com.mojentic.llm.ModelContextWindow
import com.mojentic.llm.StreamEventsGateway
import com.mojentic.llm.recovery.RecoveryCapabilities
import com.mojentic.llm.requireStructuredJson
import com.mojentic.llm.tools.LlmTool
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * Default OpenAI HTTP host.
 */
public const val DEFAULT_OPENAI_HOST: String = "https://api.openai.com/v1"

/**
 * Ktor-Client backed gateway to the OpenAI API.
 *
 * [api] selects the API for completions. The default is [OpenAIApi.Responses]. Set
 * [OpenAIApi.ChatCompletions] for a server that has only the legacy API. The gateway does not
 * choose the API from the model name, and it does not send a rejected request to the other API.
 *
 * Responses requests are not stored (`store: false`). Reasoning comes back as encrypted items in
 * `nativeItems`, and the broker sends those items back during a tool loop.
 *
 * [modelContextWindow] reads only exact existing registry entries without HTTP or fallback guesses.
 *
 * Completion recovery is opt-in through [CompletionConfig.recovery]. Requests are encoded once;
 * retries require caller admission and cannot replay observed or delivered semantic output.
 * Default JVM/Android recovery clients disable hidden retries and redirects. Supplied engines
 * require caller configuration; Apple transport validation remains pending.
 * Closing a socket does not establish provider cancellation or inference termination.
 *
 * @param apiKey Bearer token. Required for the public OpenAI endpoint.
 * @param host Base URL of the OpenAI HTTP API. Default is [DEFAULT_OPENAI_HOST].
 *             Override for Azure OpenAI or other compatible endpoints.
 * @param engine Optional Ktor engine override. Tests pass a `MockEngine` here.
 * @param json Json codec used for request / response (de)serialisation.
 * @param api The API for completions. Model listing and context windows are the same for both.
 */
public class OpenAIGateway(
    apiKey: String,
    host: String = DEFAULT_OPENAI_HOST,
    engine: HttpClientEngine? = null,
    private val json: Json = DEFAULT_JSON,
    private val api: OpenAIApi = OpenAIApi.Responses,
) : LlmGateway,
    StreamEventsGateway {
    private val transport = OpenAITransport(apiKey, host, engine, json)
    private val completions: OpenAICompletions = when (api) {
        OpenAIApi.Responses -> OpenAIResponses(transport, json)
        OpenAIApi.ChatCompletions -> OpenAIChatCompletions(transport, json)
    }

    /** [OpenAIApi.id] of the API in use. The broker records it in trace metadata under `api`. */
    override val completionApi: String get() = api.id

    /** Completion recovery facilities; local cancellation never proves remote termination. */
    override val recoveryCapabilities: RecoveryCapabilities
        get() = completions.recoveryCapabilities

    /**
     * Closes the underlying Ktor client.
     */
    public fun close() {
        transport.close()
    }

    override suspend fun complete(
        model: String,
        messages: List<LlmMessage>,
        tools: List<LlmTool>?,
        config: CompletionConfig,
    ): LlmGatewayResponse = completions.complete(model, messages, tools, config)

    override suspend fun completeJson(
        model: String,
        messages: List<LlmMessage>,
        schema: JsonObject,
        config: CompletionConfig,
    ): JsonObject = completeJsonResponse(model, messages, schema, config).requireStructuredJson()

    override suspend fun completeJsonResponse(
        model: String,
        messages: List<LlmMessage>,
        schema: JsonObject,
        config: CompletionConfig,
    ): LlmGatewayResponse = completions.completeJsonResponse(model, messages, schema, config)

    override fun stream(
        model: String,
        messages: List<LlmMessage>,
        tools: List<LlmTool>?,
        config: CompletionConfig,
    ): Flow<GatewayStreamEvent> = completions.stream(model, messages, tools, config)

    /**
     * Streams one turn as [CompletionStreamEvent]s for [com.mojentic.llm.LlmBroker.generateStreamEvents].
     *
     * Sends one request without tools. With [OpenAIApi.Responses], success needs a
     * `response.completed` event that has no refusal and no tool call. With
     * [OpenAIApi.ChatCompletions], the request sets `stream_options.include_usage`, and success
     * needs `finish_reason: "stop"` and the `[DONE]` marker. Cancelling the collector cancels
     * the request.
     *
     * Uses `channelFlow` because Ktor runs the streaming response block on
     * another dispatcher on Native targets; a rendezvous buffer keeps reads in
     * step with consumption.
     */
    override fun streamEvents(
        model: String,
        messages: List<LlmMessage>,
        config: CompletionConfig,
    ): Flow<CompletionStreamEvent> = completions.streamEvents(model, messages, config)

    override suspend fun modelContextWindow(model: String): ModelContextWindow? =
        OpenAIModelRegistry.info(model)?.contextWindow?.let { ModelContextWindow(it, "registry") }

    override suspend fun availableModels(): List<String> {
        val body = transport.get("/models")
        val parsed = runCatching { json.decodeFromString(OpenAIListResponse.serializer(), body) }
            .getOrElse { throw LlmGatewayException("Failed to parse OpenAI model list response: $body", it) }
        return parsed.data.map { it.id }.sorted()
    }

    public companion object {
        public val DEFAULT_JSON: Json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = false
            explicitNulls = false
        }
    }
}
