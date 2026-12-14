package com.mojentic.llm

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray

/**
 * A provider's own record of one assistant turn, kept so that it can be sent back.
 *
 * The items are opaque. They can contain encrypted reasoning that only the provider
 * can read, so they are not for display: [toString] gives the API and the number of
 * items only. Serialization keeps them whole. Send them back unchanged and in order.
 *
 * Native items take the place of [LlmMessage.content] and [LlmMessage.toolCalls] in
 * the next request. If you edit an assistant message, set its
 * [LlmMessage.nativeItems] to null.
 *
 * @property api The API that returned the items, for example `openai_responses`. Only the gateway
 *           for that API sends them. Every other gateway uses the message's content and tool calls.
 * @property model The model that the request named.
 * @property items The items as the provider returned them.
 */
@Serializable
public data class NativeItems(val api: String, val model: String, val items: JsonArray) {
    override fun toString(): String = "NativeItems($api, ${items.size} item(s))"
}
