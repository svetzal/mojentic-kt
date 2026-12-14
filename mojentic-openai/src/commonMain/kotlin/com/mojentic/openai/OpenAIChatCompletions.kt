package com.mojentic.openai

import com.mojentic.errors.LlmGatewayException
import com.mojentic.llm.CompletionConfig
import com.mojentic.llm.CompletionStreamEvent
import com.mojentic.llm.GatewayStreamEvent
import com.mojentic.llm.LlmGatewayResponse
import com.mojentic.llm.LlmMessage
import com.mojentic.llm.StreamErrorReason
import com.mojentic.llm.StreamTiming
import com.mojentic.llm.executeTimed
import com.mojentic.llm.readTimedLine
import com.mojentic.llm.recovery.RecoveryCapabilities
import com.mojentic.llm.recovery.RecoveryOperation
import com.mojentic.llm.recovery.RecoveryPolicy
import com.mojentic.llm.rejectNewReasoningControls
import com.mojentic.llm.timedCompletionStream
import com.mojentic.llm.timedGatewayStream
import com.mojentic.llm.tools.LlmTool
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** Completions through `POST /chat/completions`. */
internal class OpenAIChatCompletions(private val transport: OpenAITransport, private val json: Json) {
    val recoveryCapabilities: RecoveryCapabilities get() = openAIRecoveryCapabilities

    suspend fun complete(
        model: String,
        messages: List<LlmMessage>,
        tools: List<LlmTool>?,
        config: CompletionConfig,
    ): LlmGatewayResponse {
        val request = buildChatRequest(
            model = model,
            messages = messages,
            tools = tools,
            config = config,
            stream = false,
            responseFormat = config.responseFormat?.toOpenAIResponseFormat(),
        )
        val response = postChat(request, config.recovery, structured = false)
        val choice = response.choices.firstOrNull()
            ?: throw LlmGatewayException("OpenAI returned no choices in response")
        val message = choice.message ?: throw LlmGatewayException("OpenAI choice missing message")
        return LlmGatewayResponse(
            content = message.content,
            toolCalls = message.toolCalls.orEmpty().map { it.toLlmToolCall(json) },
            thinking = message.reasoningContent,
            usage = response.usage,
            providerModel = response.model,
            finishReason = choice.finishReason,
        )
    }

    suspend fun completeJsonResponse(
        model: String,
        messages: List<LlmMessage>,
        schema: JsonObject,
        config: CompletionConfig,
    ): LlmGatewayResponse {
        val request = buildChatRequest(
            model = model,
            messages = messages,
            tools = null,
            config = config,
            stream = false,
            responseFormat = OpenAIResponseFormat(
                type = "json_schema",
                jsonSchema = OpenAIJsonSchema(name = "structured_response", schema = schema, strict = false),
            ),
        )
        val response = postChat(request, config.recovery, structured = true)
        val choice = response.choices.firstOrNull()
        val raw = choice?.message?.content
            ?: throw LlmGatewayException("OpenAI returned no content for structured-output request")
        return LlmGatewayResponse(
            content = raw,
            structuredJson = json.structuredObject(raw),
            thinking = if (config.recovery != null) choice.message.reasoningContent else null,
            usage = response.usage,
            providerModel = response.model,
            finishReason = choice.finishReason,
        )
    }

    fun stream(
        model: String,
        messages: List<LlmMessage>,
        tools: List<LlmTool>?,
        config: CompletionConfig,
    ): Flow<GatewayStreamEvent> = timedGatewayStream(config) { timing ->
        if (config.recovery != null) {
            recoveryStream(model, messages, tools, config, timing)
        } else {
            legacyStream(model, messages, tools, config, timing)
        }
    }

    private fun legacyStream(
        model: String,
        messages: List<LlmMessage>,
        tools: List<LlmTool>?,
        config: CompletionConfig,
        timing: StreamTiming,
    ): Flow<GatewayStreamEvent> = channelFlow {
        val request = buildChatRequest(
            model = model,
            messages = messages,
            tools = tools,
            config = config,
            stream = true,
            responseFormat = config.responseFormat?.toOpenAIResponseFormat(),
        )
        val statement = transport.prepare(PATH, encode(request))
        statement.executeTimed(timing) { httpResponse ->
            transport.ensureSuccess(httpResponse)
            val parser = OpenAILegacyStreamParser(json)
            val channel = httpResponse.bodyAsChannel()
            while (!parser.isDone) {
                val line = channel.readTimedLine(timing) ?: break
                parser.accept(line).forEach { send(it) }
            }
            parser.finish().forEach { send(it) }
        }
    }.buffer(Channel.RENDEZVOUS)

    fun streamEvents(
        model: String,
        messages: List<LlmMessage>,
        config: CompletionConfig,
    ): Flow<CompletionStreamEvent> = timedCompletionStream(config) { timing ->
        if (config.recovery != null) {
            recoveryStreamEvents(model, messages, config, timing)
        } else {
            legacyStreamEvents(model, messages, config, timing)
        }
    }

    private fun legacyStreamEvents(
        model: String,
        messages: List<LlmMessage>,
        config: CompletionConfig,
        timing: StreamTiming,
    ): Flow<CompletionStreamEvent> = channelFlow {
        val request = buildChatRequest(
            model = model,
            messages = messages,
            tools = null,
            config = config,
            stream = true,
            responseFormat = config.responseFormat?.toOpenAIResponseFormat(),
        ).copy(streamOptions = OpenAIStreamOptions(includeUsage = true))
        val statement = transport.prepare(PATH, encode(request))
        statement.executeTimed(timing) { response ->
            if (!response.status.isSuccess()) {
                val detail = response.bodyAsText()
                send(CompletionStreamEvent.Error(StreamErrorReason.ProviderError(detail, response.status.value)))
                return@executeTimed
            }
            val parser = OpenAIStreamEventParser(json)
            val channel = response.bodyAsChannel()
            while (!parser.isTerminal) {
                val line = channel.readTimedLine(timing) ?: break
                parser.accept(line).forEach { send(it) }
            }
            if (!parser.isTerminal) send(parser.endOfStream())
        }
    }.buffer(Channel.RENDEZVOUS)
        .catch { failure -> emit(CompletionStreamEvent.Error(StreamErrorReason.RequestFailed(failure))) }

    private fun recoveryRequest(
        model: String,
        messages: List<LlmMessage>,
        tools: List<LlmTool>?,
        config: CompletionConfig,
    ): String {
        val request = buildChatRequest(
            model,
            messages,
            tools,
            config,
            stream = true,
            responseFormat = config.responseFormat?.toOpenAIResponseFormat(),
        ).copy(streamOptions = OpenAIStreamOptions(includeUsage = true))
        return encode(request)
    }

    private fun recoveryStream(
        model: String,
        messages: List<LlmMessage>,
        tools: List<LlmTool>?,
        config: CompletionConfig,
        timing: StreamTiming,
    ): Flow<GatewayStreamEvent> = flow {
        val payload = recoveryRequest(model, messages, tools, config)
        transport.recovery(PATH).executeStream(payload, RecoveryOperation.STREAM, requireNotNull(config.recovery), timing) { stream ->
            OpenAIRecoveryStreamParser(json, retainCompletionEvidence = true).consume(stream, allowTools = true) { emit(it) }
        }
    }

    private fun recoveryStreamEvents(
        model: String,
        messages: List<LlmMessage>,
        config: CompletionConfig,
        timing: StreamTiming,
    ): Flow<CompletionStreamEvent> = flow {
        val payload = recoveryRequest(model, messages, tools = null, config)
        var completed: CompletionStreamEvent.Completed? = null
        val boundary = transport.recovery(PATH)
        boundary.executeStream(payload, RecoveryOperation.STREAM_EVENTS, requireNotNull(config.recovery), timing) { stream ->
            val evidence = OpenAIRecoveryStreamParser(json, retainCompletionEvidence = true).consume(stream, allowTools = false) { event ->
                if (event is GatewayStreamEvent.Content) emit(CompletionStreamEvent.Content(event.text))
            }
            completed = CompletionStreamEvent.Completed(evidence)
        }
        emit(checkNotNull(completed))
    }.catch { failure ->
        if (failure is CancellationException) throw failure
        emit(CompletionStreamEvent.Error(StreamErrorReason.RequestFailed(failure)))
    }

    private fun buildChatRequest(
        model: String,
        messages: List<LlmMessage>,
        tools: List<LlmTool>?,
        config: CompletionConfig,
        stream: Boolean,
        responseFormat: OpenAIResponseFormat?,
    ): OpenAIChatRequest {
        config.rejectNewReasoningControls("OpenAI")
        val reasoning = OpenAIModelRegistry.supportsReasoningEffort(model)
        return OpenAIChatRequest(
            model = model,
            messages = messages.toOpenAIMessages(),
            temperature = temperatureFor(config, model),
            maxTokens = if (reasoning) null else config.maxTokens,
            maxCompletionTokens = if (reasoning) config.maxTokens else null,
            stream = stream,
            tools = tools?.toOpenAITools(),
            responseFormat = responseFormat,
            reasoningEffort = reasoningEffortFor(config, model),
        )
    }

    private suspend fun postChat(
        request: OpenAIChatRequest,
        policy: RecoveryPolicy?,
        structured: Boolean,
    ): OpenAIChatResponse {
        if (policy != null) {
            val payload = encode(request)
            val operation = if (structured) RecoveryOperation.STRUCTURED else RecoveryOperation.COMPLETE
            return transport.recovery(PATH).execute(payload, operation, policy) { body, _ ->
                val parsed = json.decodeFromString(OpenAIChatResponse.serializer(), body)
                val message = requireNotNull(parsed.choices.firstOrNull()?.message)
                // Structured JSON is validated inside the boundary to retain private decoding evidence.
                message.toolCalls.orEmpty().forEach { it.toLlmToolCall(json) }
                if (structured) require(json.parseToJsonElement(requireNotNull(message.content)) is JsonObject)
                parsed
            }
        }
        val body = transport.post(PATH, encode(request))
        return runCatching { json.decodeFromString(OpenAIChatResponse.serializer(), body) }
            .getOrElse { throw LlmGatewayException("Failed to parse OpenAI chat response: $body", it) }
    }

    private fun temperatureFor(config: CompletionConfig, model: String): Double? {
        val temperature = config.temperature ?: return null
        val allowed = OpenAIModelRegistry.capabilitiesFor(model).supportedTemperatures
        return when {
            allowed == null -> temperature
            allowed.isEmpty() -> null
            allowed.size == 1 -> allowed.single()
            else -> temperature
        }
    }

    private fun reasoningEffortFor(config: CompletionConfig, model: String): String? {
        if (!OpenAIModelRegistry.supportsReasoningEffort(model)) {
            if (config.reasoningEffort != null) println("[WARN] OpenAIGateway: dropping unsupported reasoning effort for $model")
            return null
        }
        return config.reasoningEffort?.wireValue
    }

    private fun encode(request: OpenAIChatRequest): String = json.encodeToString(OpenAIChatRequest.serializer(), request)

    private companion object {
        const val PATH = "/chat/completions"
    }
}

/** Decodes structured output text, which must be one JSON object. */
internal fun Json.structuredObject(raw: String): JsonObject {
    val parsed = runCatching { parseToJsonElement(raw) }
        .getOrElse { throw LlmGatewayException("OpenAI structured response was not valid JSON: $raw", it) }
    return parsed as? JsonObject ?: throw LlmGatewayException("OpenAI structured response was not a JSON object: $raw")
}
