package com.mojentic.llm

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject

/**
 * Provider evidence and client measurements about how a streamed turn ended.
 *
 * Provider fields are null when absent. Usage is never estimated; metadata
 * also carries client-measured streaming timing.
 *
 * @property finishReason Provider finish reason, for example `stop` or `length`.
 * @property usage Token usage as the provider reported it.
 * @property providerModel Model name the provider reported.
 * @property metadata Provider metadata in original units, plus client `request_duration_ms`,
 * `time_to_first_token_ms` and `first_token_kind` (thinking, content or tool_call).
 * The first-token pair is absent when no token arrived. Client clocks start at dispatch,
 * span admitted retries, and restart for each tool continuation.
 * @property nativeItems The provider's own record of a completed turn. See [LlmGatewayResponse.nativeItems].
 */
public data class CompletionEvidence(
    val finishReason: String? = null,
    val usage: JsonObject? = null,
    val providerModel: String? = null,
    val metadata: JsonObject? = null,
    val nativeItems: NativeItems? = null,
)

/**
 * Event emitted by [LlmBroker.generateStreamEvents] for a single turn.
 *
 * Zero or more [Content] events arrive in order, then exactly one terminal
 * event: [Completed] or [Error]. Nothing follows the terminal event.
 *
 * Content that arrived before an [Error] is evidence of what the provider
 * sent, not a result. Treat the turn as failed.
 */
public sealed interface CompletionStreamEvent {
    /** Visible assistant content, in arrival order. */
    public data class Content(val text: String) : CompletionStreamEvent

    /** Terminal success: the provider reported a normal stop and ended the stream. */
    public data class Completed(val evidence: CompletionEvidence) : CompletionStreamEvent

    /** Terminal failure with available provider evidence and client timing. See [StreamErrorReason] for causes. */
    public data class Error(val reason: StreamErrorReason, val evidence: CompletionEvidence? = null) : CompletionStreamEvent
}

/**
 * Why a completion failed. [LlmBroker.generateStreamEvents] reports it in [CompletionStreamEvent.Error],
 * and the other entry points in [com.mojentic.errors.LlmGatewayException.reason].
 */
public sealed interface StreamErrorReason {
    /**
     * The provider ended the turn with a finish reason other than `stop`
     * (for example `length`), or without one.
     */
    public data class IncompleteCompletion(val evidence: CompletionEvidence) : StreamErrorReason

    /**
     * The stream ended without a terminal marker. [evidence] holds whatever
     * arrived before the end, or is null when nothing did.
     */
    public data class IncompleteStream(val evidence: CompletionEvidence?) : StreamErrorReason

    /**
     * The provider sent an error frame, or answered with a non-2xx HTTP
     * [status]. [detail] is the provider's error payload or response body.
     */
    public data class ProviderError(val detail: String, val status: Int? = null) : StreamErrorReason

    /** The provider streamed a native tool call. [LlmBroker.generateStreamEvents] supplies no tools and executes none. */
    public data object UnexpectedToolCalls : StreamErrorReason

    /**
     * A stream frame could not be parsed or had an unexpected shape. [payload] is the frame. For the OpenAI
     * Responses API it only names the event, because a frame can contain native items.
     */
    public data class InvalidStreamEvent(val payload: String) : StreamErrorReason

    /** The gateway does not implement [StreamEventsGateway]. No request was sent. */
    public data object StreamEventsUnsupported : StreamErrorReason

    /** The connection or the body read failed. */
    public data class RequestFailed(val cause: Throwable) : StreamErrorReason
}

/**
 * Optional gateway capability behind [LlmBroker.generateStreamEvents].
 *
 * An implementation sends one request per wire attempt (one by default),
 * supplies no tools, and emits [CompletionStreamEvent.Content] events followed
 * by exactly one terminal event. It reports failures as
 * [CompletionStreamEvent.Error] rather than by throwing. Cancelling the
 * collector cancels the request.
 */
public interface StreamEventsGateway {
    /**
     * Stream one turn as [CompletionStreamEvent]s.
     *
     * @param model Provider-side model identifier.
     * @param messages Conversation history.
     * @param config Completion knobs, including [CompletionConfig.responseFormat].
     */
    public fun streamEvents(
        model: String,
        messages: List<LlmMessage>,
        config: CompletionConfig = CompletionConfig(),
    ): Flow<CompletionStreamEvent>
}

/** Collect the terminal event without aborting the gateway's owned recovery attempt. */
internal suspend fun collectRecoveryStreamEvents(
    events: Flow<CompletionStreamEvent>,
    content: StringBuilder,
    emit: suspend (CompletionStreamEvent) -> Unit,
): CompletionStreamEvent {
    var terminal: CompletionStreamEvent? = null
    events.collect { event ->
        check(terminal == null) { "Event after terminal completion" }
        if (event is CompletionStreamEvent.Content) {
            content.append(event.text)
            emit(event)
        } else {
            terminal = event
        }
    }
    return terminal ?: CompletionStreamEvent.Error(StreamErrorReason.IncompleteStream(null))
}
