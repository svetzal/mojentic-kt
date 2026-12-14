package com.mojentic.openai

import com.mojentic.llm.LlmGateway
import com.mojentic.llm.recovery.RecoveryCapabilities
import com.mojentic.llm.recovery.RecoveryCapability
import com.mojentic.llm.recovery.RecoverySupport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RecoveryCapabilitiesTest {
    @Test
    fun localRequestCancellationIsSupportedWithoutRemoteTermination() {
        withCapabilities { capabilities ->
            assertFacility(capabilities.localRequestCancellation, RecoverySupport.SUPPORTED, "coroutine cancellation")
        }
    }

    @Test
    fun remoteRequestCancellationIsUnsupported() {
        withCapabilities { capabilities ->
            assertFacility(capabilities.remoteRequestCancellation, RecoverySupport.UNSUPPORTED, "Responses cancellation")
        }
    }

    @Test
    fun requestStatusIsUnsupported() {
        withCapabilities { capabilities ->
            assertFacility(capabilities.requestStatus, RecoverySupport.UNSUPPORTED, "store=true")
        }
    }

    @Test
    fun idempotencyIsUnknownWithoutDeduplicationGuarantee() {
        withCapabilities { capabilities ->
            assertFacility(capabilities.idempotency, RecoverySupport.UNKNOWN, "correlation IDs are not idempotency keys")
        }
    }

    @Test
    fun exactAttemptTerminationIsUnknownWithoutAttemptEvidence() {
        withCapabilities { capabilities ->
            assertFacility(
                capabilities.exactAttemptTermination,
                RecoverySupport.UNKNOWN,
                "HTTP closure and model-level aggregate activity are insufficient",
            )
        }
    }

    @Test
    fun responsesHasItsOwnDeclarations() {
        val expected = listOf(
            Triple(RecoverySupport.SUPPORTED, "docs/guides/background", "close the connection to cancel a synchronous response"),
            Triple(RecoverySupport.UNSUPPORTED, "reference/resources/responses/methods/cancel", "only responses created with background"),
            Triple(RecoverySupport.UNSUPPORTED, "reference/resources/responses/methods/retrieve", "nothing to retrieve"),
            Triple(RecoverySupport.UNSUPPORTED, "reference/resources/responses/methods/create", "no idempotency key"),
            Triple(RecoverySupport.UNKNOWN, "reference/resources/responses/methods/create", "does not prove termination"),
        )
        withCapabilities(OpenAIApi.Responses) { capabilities ->
            val facilities = with(capabilities) {
                listOf(localRequestCancellation, remoteRequestCancellation, requestStatus, idempotency, exactAttemptTermination)
            }
            for ((facility, declaration) in facilities.zip(expected)) {
                val (status, page, evidence) = declaration
                assertEquals(status, facility.status)
                assertEquals("OpenAI Responses POST /v1/responses", facility.endpointScope)
                assertEquals("2026-12-14", facility.inspectedOn)
                assertEquals(listOf("https://developers.openai.com/api/$page"), facility.documentation)
                assertTrue(facility.rationale.contains(evidence), facility.rationale)
            }
        }
    }

    private fun withCapabilities(api: OpenAIApi = OpenAIApi.ChatCompletions, assertions: (RecoveryCapabilities) -> Unit) {
        val adapter = OpenAIGateway("unused", api = api)
        try {
            val gateway: LlmGateway = adapter
            assertions(gateway.recoveryCapabilities)
        } finally {
            adapter.close()
        }
    }

    private fun assertFacility(facility: RecoveryCapability, expected: RecoverySupport, evidence: String) {
        assertEquals(expected, facility.status)
        assertEquals("OpenAI Chat Completions POST /v1/chat/completions", facility.endpointScope)
        assertEquals("2026-10-17", facility.inspectedOn)
        assertEquals(
            listOf(
                "https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/create",
                "https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/retrieve",
                "https://ktor.io/docs/client-requests.html#cancel-request",
            ),
            facility.documentation,
        )
        assertTrue(facility.rationale.contains(evidence), facility.rationale)
    }
}
