package com.mojentic.openai

/**
 * The OpenAI API that [OpenAIGateway] uses for completions.
 *
 * @property id The name of the API in trace metadata, under `api`.
 */
public enum class OpenAIApi(public val id: String) {
    /** `POST /responses`, the default. OpenAI's newer reasoning models accept function tools only here. */
    Responses("responses"),

    /** `POST /chat/completions`, the legacy API. Many OpenAI-compatible servers have only this one. */
    ChatCompletions("chat_completions"),
}
