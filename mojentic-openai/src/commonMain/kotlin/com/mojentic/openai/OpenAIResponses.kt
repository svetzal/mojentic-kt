package com.mojentic.openai

import com.mojentic.errors.LlmGatewayException
import com.mojentic.llm.CompletionConfig
import com.mojentic.llm.CompletionStreamEvent
import com.mojentic.llm.GatewayStreamEvent
import com.mojentic.llm.LlmGatewayResponse
import com.mojentic.llm.LlmMessage
import com.mojentic.llm.ResponseFormat
import com.mojentic.llm.StreamErrorReason
import com.mojentic.llm.StreamTiming
import com.mojentic.llm.executeTimed
import com.mojentic.llm.readTimedTerminatedLine
import com.mojentic.llm.recovery.RecoveryCapabilities
import com.mojentic.llm.recovery.RecoveryOperation
import com.mojentic.llm.recovery.RecoveryProviderResponseException
import com.mojentic.llm.recovery.RecoveryStream
import com.mojentic.llm.recovery.RecoveryStreamClosedException
import com.mojentic.llm.recovery.RecoveryStreamException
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
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Completions through `POST /responses`. The model registry is not consulted here. */
internal class OpenAIResponses(private val transport: OpenAITransport, private val json: Json) : OpenAICompletions {
    override val recoveryCapabilities: RecoveryCapabilities get() = openAIResponsesRecoveryCapabilities

    override suspend fun complete(
        model: String,
        messages: List<LlmMessage>,
        tools: List<LlmTool>?,
        config: CompletionConfig,
    ): LlmGatewayResponse =
        send(responsesRequest(model, messages, tools, config, stream = false), model, config, RecoveryOperation.COMPLETE) { it.response }

    override suspend fun completeJsonResponse(
        model: String,
        messages: List<LlmMessage>,
        schema: JsonObject,
        config: CompletionConfig,
    ): LlmGatewayResponse {
        val structured = config.copy(responseFormat = ResponseFormat.Json(schema))
        val request = responsesRequest(model, messages, tools = null, config = structured, stream = false)
        return send(request, model, config, RecoveryOperation.STRUCTURED) { parsed ->
            val response = parsed.response
            // A refused or cut-off response has no object. Its finish reason says why.
            if (response.finishReason != "stop") return@send response
            val raw = parsed.lastMessage ?: throw LlmGatewayException("OpenAI returned no content for structured-output request")
            response.copy(structuredJson = json.structuredObject(raw))
        }
    }

    private suspend fun send(
        request: JsonObject,
        model: String,
        config: CompletionConfig,
        operation: RecoveryOperation,
        convert: (ResponsesResult.Parsed) -> LlmGatewayResponse,
    ): LlmGatewayResponse {
        val payload = encode(request)
        config.recovery?.let { policy ->
            // Conversion is inside the boundary, so that a bad response is a typed recovery failure.
            return transport.recovery(PATH).execute(payload, operation, policy) { body, _ ->
                convert(decode(body, model) { throw RecoveryProviderResponseException(it) })
            }
        }
        return convert(
            decode(transport.post(PATH, payload), model) { error ->
                throw LlmGatewayException(
                    "OpenAI reported a failed response: $error",
                    reason = StreamErrorReason.ProviderError(error.toString()),
                )
            },
        )
    }

    /** The messages never quote the body, because it can contain native items. */
    private fun decode(body: String, model: String, providerFailed: (JsonElement) -> Nothing): ResponsesResult.Parsed {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            ?: throw LlmGatewayException("OpenAI returned a response that is not a JSON object")
        return when (val result = json.parseResponse(root, model)) {
            is ResponsesResult.Parsed -> result
            is ResponsesResult.ProviderFailure -> providerFailed(result.error)
            ResponsesResult.Invalid -> throw LlmGatewayException("OpenAI returned an invalid response object")
        }
    }

    override fun stream(
        model: String,
        messages: List<LlmMessage>,
        tools: List<LlmTool>?,
        config: CompletionConfig,
    ): Flow<GatewayStreamEvent> = timedGatewayStream(config) { timing ->
        val start = { encode(responsesRequest(model, messages, tools, config, stream = true)) }
        val reader = OpenAIResponsesStream(model, json, allowTools = true)
        if (config.recovery != null) {
            flow { emitRecovered(start(), config, timing, reader, RecoveryOperation.STREAM) { emit(it) } }
        } else {
            flow {
                var failure: StreamErrorReason? = null
                val events = channelFlow {
                    transport.prepare(PATH, start()).executeTimed(timing) { response ->
                        transport.ensureSuccess(response)
                        val channel = response.bodyAsChannel()
                        when (val end = reader.read({ channel.readTimedTerminatedLine(timing) }) { send(GatewayStreamEvent.Content(it)) }) {
                            is ResponsesStreamEnd.Completed -> {
                                if (end.toolCalls.isNotEmpty()) send(GatewayStreamEvent.ToolCalls(end.toolCalls))
                                send(GatewayStreamEvent.Completed(end.evidence))
                            }

                            is ResponsesStreamEnd.Failed -> failure = end.reason
                        }
                    }
                }
                emitAll(events.buffer(Channel.RENDEZVOUS))
                // Thrown here and not in the channel, which would discard text that the collector has not received.
                failure?.let { throw it.toException() }
            }
        }
    }

    override fun streamEvents(
        model: String,
        messages: List<LlmMessage>,
        config: CompletionConfig,
    ): Flow<CompletionStreamEvent> = timedCompletionStream(config) { timing ->
        val start = { encode(responsesRequest(model, messages, tools = null, config = config, stream = true)) }
        val reader = OpenAIResponsesStream(model, json, allowTools = false)
        val events = if (config.recovery != null) {
            flow {
                emitRecovered(start(), config, timing, reader, RecoveryOperation.STREAM_EVENTS) { event ->
                    when (event) {
                        is GatewayStreamEvent.Content -> emit(CompletionStreamEvent.Content(event.text))
                        is GatewayStreamEvent.Completed -> emit(CompletionStreamEvent.Completed(event.evidence))
                        else -> Unit
                    }
                }
            }
        } else {
            channelFlow {
                transport.prepare(PATH, start()).executeTimed(timing) { response ->
                    if (!response.status.isSuccess()) {
                        send(CompletionStreamEvent.Error(StreamErrorReason.ProviderError(response.bodyAsText(), response.status.value)))
                        return@executeTimed
                    }
                    val channel = response.bodyAsChannel()
                    val end = reader.read({ channel.readTimedTerminatedLine(timing) }) { send(CompletionStreamEvent.Content(it)) }
                    send(
                        when (end) {
                            is ResponsesStreamEnd.Completed -> CompletionStreamEvent.Completed(end.evidence)
                            is ResponsesStreamEnd.Failed -> CompletionStreamEvent.Error(end.reason)
                        },
                    )
                }
            }.buffer(Channel.RENDEZVOUS)
        }
        events.catch { failure ->
            if (failure is CancellationException) throw failure
            emit(CompletionStreamEvent.Error(StreamErrorReason.RequestFailed(failure)))
        }
    }

    /** Emits the events of the attempt that succeeds. Completion is validated and captured before tool calls are emitted. */
    private suspend fun emitRecovered(
        payload: String,
        config: CompletionConfig,
        timing: StreamTiming,
        reader: OpenAIResponsesStream,
        operation: RecoveryOperation,
        emit: suspend (GatewayStreamEvent) -> Unit,
    ) {
        var evidence: GatewayStreamEvent.Completed? = null
        transport.recovery(PATH).executeStream(payload, operation, requireNotNull(config.recovery), timing) { stream ->
            val end = reader.read({ stream.readTerminatedLine() }, onEvent = { stream.progress(it) }) { text ->
                stream.delivered(content = text)
                emit(GatewayStreamEvent.Content(text))
            }
            when (end) {
                is ResponsesStreamEnd.Completed -> {
                    stream.completionEvidence(end.evidence)
                    stream.metrics(end.evidence.usage, null)
                    stream.completedTools(end.toolCalls.size)
                    stream.finish()
                    if (end.toolCalls.isNotEmpty()) {
                        stream.delivered(toolCalls = end.toolCalls.size)
                        emit(GatewayStreamEvent.ToolCalls(end.toolCalls))
                    }
                    evidence = GatewayStreamEvent.Completed(end.evidence)
                }

                is ResponsesStreamEnd.Failed -> stream.fail(end.reason)
            }
        }
        emit(checkNotNull(evidence))
    }

    private fun RecoveryStream.fail(reason: StreamErrorReason): Nothing = when (reason) {
        is StreamErrorReason.IncompleteStream -> throw RecoveryStreamClosedException()

        is StreamErrorReason.ProviderError -> throw RecoveryProviderResponseException(reason.detail)

        is StreamErrorReason.IncompleteCompletion -> {
            completionEvidence(reason.evidence)
            throw RecoveryStreamException(reason.evidence)
        }

        else -> throw RecoveryStreamException(reason)
    }

    private fun StreamErrorReason.toException(): LlmGatewayException {
        val evidence = (this as? StreamErrorReason.IncompleteCompletion)?.evidence
        val message = when (this) {
            is StreamErrorReason.IncompleteCompletion -> "OpenAI response is incomplete: it finished with ${evidence?.finishReason}"
            is StreamErrorReason.IncompleteStream -> "OpenAI stream ended before its terminal event"
            is StreamErrorReason.ProviderError -> "OpenAI reported a failed response: $detail"
            is StreamErrorReason.InvalidStreamEvent -> "OpenAI sent an invalid stream event: $payload"
            else -> "OpenAI stream failed"
        }
        return LlmGatewayException(message, completionEvidence = evidence, reason = this)
    }

    private fun encode(request: JsonObject): String = json.encodeToString(JsonObject.serializer(), request)

    private companion object {
        const val PATH = "/responses"
    }
}
