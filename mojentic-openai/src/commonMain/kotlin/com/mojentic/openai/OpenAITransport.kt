package com.mojentic.openai

import com.mojentic.errors.LlmGatewayException
import com.mojentic.llm.StreamErrorReason
import com.mojentic.llm.recovery.RecoveryHttp
import com.mojentic.llm.recovery.RecoveryProvider
import com.mojentic.llm.recovery.recoveryHttpClient
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.HttpStatement
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json

/** Authenticated requests under one OpenAI base URL. Paths start with `/`. */
internal class OpenAITransport(
    private val apiKey: String,
    private val host: String,
    engine: HttpClientEngine?,
    json: Json,
) {
    private val httpClient: HttpClient = buildHttpClient(engine, json)
    private val recoveryClientDelegate = lazy { recoveryHttpClient(engine) }
    private val recoveryClient: HttpClient by recoveryClientDelegate

    fun close() {
        httpClient.close()
        if (recoveryClientDelegate.isInitialized()) recoveryClient.close()
    }

    /** Returns the body of a successful response. */
    suspend fun get(path: String): String {
        val response = httpClient.get("$host$path") { header(HttpHeaders.Authorization, "Bearer $apiKey") }
        ensureSuccess(response)
        return response.bodyAsText()
    }

    /** Sends [payload] and returns the body of a successful response. */
    suspend fun post(path: String, payload: String): String {
        val response = httpClient.post("$host$path") {
            header(HttpHeaders.Authorization, "Bearer $apiKey")
            contentType(ContentType.Application.Json)
            setBody(payload)
        }
        ensureSuccess(response)
        return response.bodyAsText()
    }

    /** Prepares a streaming request; the caller checks the response status. */
    suspend fun prepare(path: String, payload: String): HttpStatement = httpClient.preparePost("$host$path") {
        header(HttpHeaders.Authorization, "Bearer $apiKey")
        contentType(ContentType.Application.Json)
        setBody(payload)
    }

    fun recovery(path: String): RecoveryHttp = RecoveryHttp(recoveryClient, RecoveryProvider.OPENAI, "$host$path", apiKey)

    suspend fun ensureSuccess(response: HttpResponse) {
        if (response.status == HttpStatusCode.OK) return
        val body = runCatching { response.bodyAsText() }.getOrDefault("")
        throw LlmGatewayException(
            "OpenAI returned ${response.status}: $body",
            reason = StreamErrorReason.ProviderError(body, response.status.value),
        )
    }

    private fun buildHttpClient(engine: HttpClientEngine?, json: Json): HttpClient {
        val configure: HttpClientConfig<*>.() -> Unit = {
            install(ContentNegotiation) { json(json) }
            expectSuccess = false
        }
        return if (engine != null) HttpClient(engine, configure) else HttpClient(configure)
    }
}
