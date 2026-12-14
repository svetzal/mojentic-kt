package com.mojentic.openai

import com.mojentic.llm.recovery.RecoveryCapabilities
import com.mojentic.llm.recovery.RecoveryCapability
import com.mojentic.llm.recovery.RecoverySupport

/** Inspected Chat Completions declarations; never used to authorize retries. */
internal val openAIChatCompletionsRecoveryCapabilities: RecoveryCapabilities =
    RecoveryCapabilities(
        localRequestCancellation =
        capability(
            RecoverySupport.SUPPORTED,
            "Default Ktor HTTP work honours calling coroutine cancellation; custom engines own transport " +
                "cleanup. This does not confirm remote inference stopped.",
        ),
        remoteRequestCancellation =
        capability(
            RecoverySupport.UNSUPPORTED,
            "No remote request cancellation operation is exposed for Chat Completions; Responses cancellation is a different API.",
        ),
        requestStatus =
        capability(
            RecoverySupport.UNSUPPORTED,
            "No in-flight request status operation is exposed; retrieval requires store=true and a " +
                "completed chat ID, not an ambiguous attempt.",
        ),
        idempotency =
        capability(
            RecoverySupport.UNKNOWN,
            "Inspected endpoint documentation does not establish a deduplication guarantee for resending " +
                "this request; correlation IDs are not idempotency keys.",
        ),
        exactAttemptTermination =
        capability(
            RecoverySupport.UNKNOWN,
            "No evidence source confirms termination of this exact attempt; HTTP closure and model-level " +
                "aggregate activity are insufficient.",
        ),
    )

/** Inspected Responses declarations, for the synchronous, unstored requests that the gateway sends. */
internal val openAIResponsesRecoveryCapabilities: RecoveryCapabilities =
    RecoveryCapabilities(
        localRequestCancellation =
        responsesCapability(
            RecoverySupport.SUPPORTED,
            "docs/guides/background",
            "The background guide says to close the connection to cancel a synchronous response, which is the " +
                "only kind the gateway creates. It does not say when inference stops.",
        ),
        remoteRequestCancellation =
        responsesCapability(
            RecoverySupport.UNSUPPORTED,
            "reference/resources/responses/methods/cancel",
            "The cancel operation accepts only responses created with background set to true. The gateway never sets it.",
        ),
        requestStatus =
        responsesCapability(
            RecoverySupport.UNSUPPORTED,
            "reference/resources/responses/methods/retrieve",
            "Retrieval needs the ID of a stored or background response. The gateway sends store: false without " +
                "background, so a request with an unknown outcome has nothing to retrieve.",
        ),
        idempotency =
        responsesCapability(
            RecoverySupport.UNSUPPORTED,
            "reference/resources/responses/methods/create",
            "The create reference describes no idempotency key or other facility for replaying this POST.",
        ),
        exactAttemptTermination =
        responsesCapability(
            RecoverySupport.UNKNOWN,
            "reference/resources/responses/methods/create",
            "The documentation does not prove termination of one exact wire attempt. Closing the connection is not that evidence.",
        ),
    )

private fun responsesCapability(status: RecoverySupport, page: String, rationale: String): RecoveryCapability =
    RecoveryCapability(
        status = status,
        endpointScope = "OpenAI Responses POST /v1/responses",
        inspectedOn = "2026-12-14",
        documentation = listOf("https://developers.openai.com/api/$page"),
        rationale = rationale,
    )

private fun capability(
    status: RecoverySupport,
    rationale: String,
): RecoveryCapability =
    RecoveryCapability(
        status = status,
        endpointScope = "OpenAI Chat Completions POST /v1/chat/completions",
        inspectedOn = "2026-10-17",
        documentation =
        listOf(
            "https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/create",
            "https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/retrieve",
            "https://ktor.io/docs/client-requests.html#cancel-request",
        ),
        rationale = rationale,
    )
