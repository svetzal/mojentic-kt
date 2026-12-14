package com.mojentic.llm.recovery

import com.mojentic.llm.StreamTiming
import com.mojentic.llm.readTimedTerminatedLine
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What counts as output in the OpenAI Responses formats. */
class ResponsesProgressTest {
    private fun stream(vararg lines: String): RecoveryProgress = streamingProgress(lines.joinToString("\n\n").encodeToByteArray())

    @Test
    fun textAndArgumentsPreventAReplay() {
        val text = stream("""data: {"type":"response.output_text.delta","delta":"hé"}""")
        assertEquals(3L to 0L, text.observed.contentBytes to text.observed.toolFragments)
        val arguments = stream("""data: {"type":"response.function_call_arguments.delta","delta":"{"}""")
        assertEquals(0L to 1L, arguments.observed.contentBytes to arguments.observed.toolFragments)
        assertTrue(text.replayUnsafe && arguments.replayUnsafe)
    }

    @Test
    fun anEventThatWasCutOffInsideItsTextPreventsAReplay() {
        for (type in listOf("output_text", "function_call_arguments")) {
            assertTrue(stream("""data: {"type":"response.$type.delta","delta":"par""").replayUnsafe, type)
            assertFalse(stream("""data: {"type":"response.$type.delta","del""").replayUnsafe, type)
        }
    }

    @Test
    fun reasoningEmptyTextAndUnknownEventsAllowAReplay() {
        val progress = stream(
            """data: {"type":"response.output_item.added","item":{"type":"reasoning","content":[{"text":"x"}]}}""",
            """data: {"type":"response.reasoning_summary_text.delta","delta":"thinking"}""",
            """data: {"type":"response.output_text.delta","delta":""}""",
            """data: {"type":"response.hologram.delta","text":"ghost"}""",
        )
        assertFalse(progress.semanticObserved || progress.replayUnsafe)
        assertTrue(progress.rawBytes > 0)
    }

    @Test
    fun aWholeBodyReportsItsTextAndItsCalls() {
        val body = """{"object":"response","output":[{"type":"reasoning","summary":[{"text":"no"}]},
            {"type":"message","content":[{"type":"output_text","text":"four"}]},{"type":"function_call","name":"n"}]}"""
        val progress = observedProgress(200, body.encodeToByteArray())
        assertEquals(4L to 1, progress.observed.contentBytes to progress.completedToolCallsObserved)
    }

    @Test
    fun providerCodesAreReadFromEveryPlaceThatTheStreamCanPutThem() {
        fun code(body: String, payload: String = "{}") = RecoveryMetadata.code(body.encodeToByteArray(), payload, apiKey = null)
        val failed = """data: {"type":"response.failed","response":{"error":{"code":"server_error"}}}"""
        assertEquals("server_error", code(failed))
        assertEquals("server_error", code("""data: {"type":"error","code":"server_error"}"""))
        assertNull(code("""data: {"type":"response.created","code":"server_error"}"""))
        assertNull(code("""data: {"type":"error","code":"secret_words"}"""))
        assertNull(code(failed, payload = """{"input":"server_error"}"""))
    }

    @Test
    fun aLineCountsOnlyWhenItsEndArrives() = runTest {
        val channel = ByteReadChannel("one\r\ntwo\nrest")
        val timing = StreamTiming { 0 }
        assertEquals(listOf("one", "two", null), List(3) { channel.readTimedTerminatedLine(timing) })
    }
}
