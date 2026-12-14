package com.mojentic.examples

import com.mojentic.llm.CompletionConfig
import com.mojentic.llm.LlmBroker
import com.mojentic.llm.LlmMessage
import com.mojentic.llm.ReasoningEffort
import com.mojentic.llm.StreamEvent
import com.mojentic.llm.tools.LlmTool
import com.mojentic.llm.tools.ToolDescriptor
import com.mojentic.openai.OpenAIGateway
import com.mojentic.tracer.LlmResponseEvent
import com.mojentic.tracer.TracerSystem
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.system.exitProcess

private const val QUESTION =
    "Account numbers are primes. Look up the account whose number is the third prime after 1000. " +
        "Then look up the account whose number is the next prime after that balance. " +
        "Make one lookup at a time, and report both balances in one sentence."

private object LookupBalance : LlmTool {
    override val descriptor = ToolDescriptor(
        name = "lookup_balance",
        description = "Return the balance in cents for an account number",
        parameters = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") { putJsonObject("account") { put("type", "integer") } }
            putJsonArray("required") { add(JsonPrimitive("account")) }
        },
    )

    override suspend fun execute(arguments: JsonObject): String {
        val account = arguments.getValue("account").jsonPrimitive.int
        val balance = account * 7919 % 1000
        println("  tool: lookup_balance($account) = $balance")
        return balance.toString()
    }
}

/** Prints one request's finish reason and tokens, and any reasoning that the API did not use. */
private fun report(finishReason: String?, usage: JsonObject?, metadata: JsonObject?) {
    val reasoning = (usage?.get("output_tokens_details") as? JsonObject)?.get("reasoning_tokens")
    println("  $finishReason: ${usage?.get("input_tokens")} input, ${usage?.get("output_tokens")} output ($reasoning reasoning)")
    (metadata?.get("input_transformations") as? JsonArray)?.let { println("  reasoning not used: $it") }
}

/**
 * OpenAI Responses API: a tool call in two rounds.
 *
 * The second lookup needs the result of the first, so the model calls the tool in two
 * rounds and then answers. The example does this twice: first with an ordinary call, then
 * with a stream. It prints the token usage of every request. When the model reasons, its
 * reasoning goes back to the API in each later round, and the example prints a line if the
 * API did not use it.
 *
 * This example calls the live API and uses tokens. Set `OPENAI_API_KEY`, then run:
 * `./gradlew :examples:openai-responses-tools:run --args="gpt-6.2-sol"`
 */
fun main(args: Array<String>) {
    val model = args.singleOrNull() ?: fail("Usage: openai-responses-tools <model>")
    val apiKey = System.getenv("OPENAI_API_KEY") ?: fail("Set OPENAI_API_KEY to run this example.")
    val gateway = OpenAIGateway(apiKey)
    val config = CompletionConfig(maxTokens = 2000, reasoningEffort = ReasoningEffort.MEDIUM)
    val messages = listOf(LlmMessage.user(QUESTION))
    try {
        runBlocking {
            println("Ordinary call with $model")
            val tracer = TracerSystem()
            val answer = LlmBroker(gateway, tracer).complete(model, messages, listOf(LookupBalance), config)
            tracer.eventStore.getEvents().filterIsInstance<LlmResponseEvent>().forEach { report(it.finishReason, it.usage, it.metadata) }
            println("  answer: ${answer.content}")

            println("Stream with $model")
            LlmBroker(gateway).stream(model, messages, listOf(LookupBalance), config).collect { event ->
                when (event) {
                    is StreamEvent.TextChunk -> print(event.text)

                    is StreamEvent.Completed -> with(event.evidence) {
                        if (finishReason == "stop") println()
                        report(finishReason, usage, metadata)
                    }

                    else -> Unit
                }
            }
        }
    } finally {
        gateway.close()
    }
}

private fun fail(message: String): Nothing {
    System.err.println(message)
    exitProcess(1)
}
