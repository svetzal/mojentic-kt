package com.mojentic.anthropic

import com.mojentic.llm.CompletionConfig
import com.mojentic.llm.GatewayStreamEvent
import com.mojentic.llm.LlmMessage
import com.mojentic.llm.recovery.RecoveryPolicy
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.close
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.AbstractLongTimeSource
import kotlin.time.DurationUnit

@OptIn(ExperimentalCoroutinesApi::class)
class AnthropicToolCallTimingTest {
    private val start = """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"t","name":"now","input":{}}}"""

    /** Each event arrives 10 ms after the one before it. */
    private fun firstToken(vararg events: String, expected: Int) = runTest {
        val before = listOf("""{"type":"message_start","message":{"model":"m","content":[]}}""", start)
        val after = listOf(
            """{"type":"content_block_stop","index":0}""",
            """{"type":"message_delta","delta":{"stop_reason":"tool_use"}}""",
            """{"type":"message_stop"}""",
        )
        for (recovery in listOf(false, true)) {
            val body = ByteChannel(autoFlush = true)
            val dispatched = CompletableDeferred<Unit>()
            val engine = MockEngine(
                MockEngineConfig().apply {
                    dispatcher = StandardTestDispatcher(testScheduler)
                    addHandler {
                        dispatched.complete(Unit)
                        respond(body)
                    }
                },
            )
            val gateway = AnthropicGateway("key", engine = engine)
            val writer = launch {
                dispatched.await()
                for (event in before + events + after) {
                    delay(10)
                    body.writeStringUtf8("data: $event\n\n")
                }
                body.close()
            }
            val clock = object : AbstractLongTimeSource(DurationUnit.MILLISECONDS) {
                override fun read(): Long = testScheduler.currentTime
            }
            val policy = if (recovery) RecoveryPolicy(monotonicClock = { testScheduler.currentTime }) else null
            val config = CompletionConfig(recovery = policy, streamTimeSource = clock)
            val received = gateway.stream("m", listOf(LlmMessage.user("time?")), config = config).toList()
            writer.join()
            gateway.close()
            assertEquals("now", received.filterIsInstance<GatewayStreamEvent.ToolCalls>().single().calls.single().name)
            val metadata = assertIs<GatewayStreamEvent.Completed>(received.last()).evidence.metadata.orEmpty()
            assertEquals(JsonPrimitive(expected), metadata["time_to_first_token_ms"], "recovery $recovery")
            assertEquals(JsonPrimitive("tool_call"), metadata["first_token_kind"])
        }
    }

    private fun arguments(json: String) =
        """{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"$json"}}"""

    @Test
    fun aCallWithoutArgumentsIsTheFirstTokenWhenItsBlockCompletes() = firstToken(arguments(""), expected = 40)

    @Test
    fun aCallWithArgumentsIsTheFirstTokenAtItsFirstFragment() = firstToken(arguments(""), arguments("{"), arguments("}"), expected = 40)
}
