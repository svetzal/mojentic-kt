# OpenAI

OpenAI has two APIs for completions. `OpenAIGateway` uses one of them, and you select it
with the `api` argument.

| `api` | Endpoint | Use it for |
|---|---|---|
| `OpenAIApi.Responses` (default) | `/responses` | OpenAI |
| `OpenAIApi.ChatCompletions` | `/chat/completions` | Another server that has only Chat Completions |

OpenAI's newer reasoning models accept function tools only on the Responses API.

## Select the API

```kotlin
import com.mojentic.openai.OpenAIApi
import com.mojentic.openai.OpenAIGateway

val openai = OpenAIGateway(apiKey = key)

val compatible = OpenAIGateway(
    apiKey = key,
    host = "https://compatible.example/v1",
    api = OpenAIApi.ChatCompletions,
)
```

Select `ChatCompletions` when `host` is an OpenAI-compatible server without `/responses`.
The host and the model name never select the API. A request that fails is never sent to the
other API. For oMLX, use [its own gateway](omlx.md).

Model listing and context-window lookup are the same for both.

## What each API receives

| `CompletionConfig` | Responses | Chat Completions |
|---|---|---|
| `maxTokens` | `max_output_tokens`, which includes reasoning tokens | `max_tokens`, or `max_completion_tokens` for a registered reasoning model |
| `temperature` | sent | sent, except for registered models with a fixed temperature |
| `reasoningEffort` | `reasoning.effort` | `reasoning_effort` |
| `responseFormat` | `text.format` | `response_format` |
| `preserveReasoning` | accepted | rejected before the request |
| `numCtx` | not sent | not sent |

On Responses, the gateway sends each control for every model and does not use the model
registry. A model can reject a control. For example, `gpt-6.2-sol` rejects `temperature`.
The provider's HTTP 400 is then the error.

On both APIs, `DISABLED` sends the effort `none`, and `LOW`, `MEDIUM`, `HIGH` and `XHIGH`
send their own names. `ENABLED` has no OpenAI equivalent, so it fails before the request
with `LlmGatewayException`. So do a reasoning profile and messages with `reasoningContent`.

Requests to Responses always set `store: false`. Mojentic also sends `strict: false` for
tools and response schemas, because the API changes or rejects ordinary schemas when
`strict` is absent.

## Reasoning between requests

A Responses answer contains the model's reasoning in encrypted form. The model can use it
in the next request only if that request repeats the answer's items, unchanged and in
order. If an item is missing, the API continues without the reasoning, and usually does not
report it.

Mojentic keeps the items in the `nativeItems` property of `LlmGatewayResponse` and
`LlmMessage`:

- `LlmBroker` always sends them back inside a tool loop. There is no setting.
- `ChatSession` keeps them between user turns when its configuration has
  `preserveReasoning = true`. It then keeps the whole turn, with the tool calls and their
  results. Without the setting it keeps only the question and the answer.
- Every other gateway ignores them, and uses `content` and `toolCalls`.

If you keep the history yourself, copy the property to the assistant message:

```kotlin
val response = broker.generateResponse(model, messages, tools)

val assistant = LlmMessage(
    role = MessageRole.Assistant,
    content = response.content,
    toolCalls = response.toolCalls,
    nativeItems = response.nativeItems,
)
```

Native items take the place of `content` and `toolCalls` in the request. **If you edit an
assistant message, set its `nativeItems` to `null`.** Otherwise the API receives the
original text.

Reasoning is tied to everything before it. If you remove or change an earlier message, or
change the system prompt, the API discards the reasoning that follows. It also discards
reasoning from another model. The answer is still successful. When the API reports the
loss, the response metadata has the reasons under `input_transformations`, and the gateway
logs a warning.

A `reasoning` item that has no `encrypted_content` fails before the request with
`LlmGatewayException`.

The items are private. `toString`, logs, traces and errors show none of their content.
Serialization of a message keeps them whole. `RecoveryPolicy.capture`, `inspectBytes` and the
other explicit inspection functions give complete requests and responses, so they do
contain the items.

## Finish reasons

The Responses API has no finish reason. The gateway derives one:

| Response | `finishReason` |
|---|---|
| completed | `stop` |
| completed, with a function call | `tool_calls` |
| completed, with a refusal | `refusal`. The text is in `metadata` under `refusal` |
| incomplete, output limit reached | `length` |
| incomplete, any other reason | that reason |

Tool calls are present only with `tool_calls`, so a truncated call never runs.

- `LlmBroker.complete` and `ChatSession.send` return a refused or cut-off response. Check
  its `finishReason`: only `stop` is a finished answer.
- `completeJson`, `stream` and `generateStreamEvents` have no finished answer to give, so
  they fail. The `reason` of the `LlmGatewayException` is
  `StreamErrorReason.IncompleteCompletion`, with the finish reason in its evidence.
- A failed response is an `LlmGatewayException` whose `reason` is
  `StreamErrorReason.ProviderError`.

With a recovery policy, failures are a `RecoveryException`. See
[Completion recovery](completion-recovery.md).

`metadata` also holds the response's `id`, its `status` and, for an incomplete response,
`incomplete_details`. `usage` is the provider's own object, with `input_tokens` and
`output_tokens`. Traced calls and responses name the API under `api`, as `responses` or
`chat_completions`.

## Example

[`examples/openai-responses-tools`](https://github.com/svetzal/mojentic-kt/tree/main/examples/openai-responses-tools)
runs a tool call in two rounds, with an ordinary call and with a stream. It uses tokens on
your account:

```bash
./gradlew :examples:openai-responses-tools:run --args="gpt-6.2-sol"
```
