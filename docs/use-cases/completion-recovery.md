# Opt-in completion recovery

Ordinary, structured and streaming OpenAI/Ollama/oMLX/Anthropic completions can recover one provider request.
Configure the existing `CompletionConfig`; `LlmBroker` and `ChatSession` pass it
through. Embeddings and realtime do not use this policy.

```kotlin
val gateway = OllamaGateway()
val policy = RecoveryPolicy(
    maxAttempts = 3,
    budgetMillis = 60_000,
    admission = { failure ->
        // Your own suspending ownership/termination check, or an explicit decision.
        // Returning true authorizes another inference; socket closure does not.
        controller.mayResend(failure.identity.logicalId, failure.nextAttemptNumber)
    },
    observer = { event -> safeLifecycleStore.append(event) },
)
val config = CompletionConfig(recovery = policy)
val broker = LlmBroker(gateway)
val session = ChatSession(broker, model = "your-model", config = config)
try {
    session.send("Your prompt")
} catch (failure: RecoveryException) {
    println(failure) // Stable reason and actual wire count; no response/cause text.
    // Explicit inspection is sensitive and belongs only in caller-owned storage.
    controller.inspect(failure.failures.last().inspectCause())
} finally {
    gateway.close()
}
```

Use `OpenAIGateway(apiKey = yourApiKey)` for OpenAI, or
`OmlxGateway(host = "http://localhost:8000")` for oMLX. For structured calls,
pass the same config to `broker.completeJson<MyResult>(model, messages, config)`
or `gateway.completeJsonResponse(model, messages, schema, config)`. Request
encoding happens once per logical completion, preserving existing history,
controls, tools and schema for every admitted attempt. A broker tool call starts
another logical completion; recovery never executes a tool or resets its depth.
IDs identify library attempts and provide no server idempotency guarantee.

Leaving `recovery = null` preserves legacy success/error handling. Setting
`RecoveryPolicy()` opts into safe reports while still allowing only one attempt.
Opt-in failures use `RecoveryException`, independently of the legacy
`LlmGatewayException`. An opt-in cancelled operation throws
`RecoveryCancellationException`, a coroutine `CancellationException`, with the
failed actual attempts available through `failures`. Cancellation must propagate;
do not catch it to restart a session.

Without a hook, eligible OpenAI and Anthropic failures can retry when the policy
allows more than one attempt. Ollama and oMLX require admission unless exact-attempt
evidence establishes acceptance `NO`; current adapters conservatively report
`UNKNOWN`, including socket closure and HTTP errors. A suspending hook remains
pending until it returns: `true` allows, `false` rejects, and `null` ends recovery
with `ADMISSION_UNDECIDED`, distinct from `ADMISSION_REJECTED`. Returning `null`
does not keep the hook pending. Existing Boolean-returning hooks remain valid;
update exhaustive `RecoveryReason` handling and configure a hook if remote retries
must also require approval. Cancellation interrupts
active requests, admission and backoff. Policy duration budgets start at the first
failure and use a monotonic clock. Absolute deadlines use wall time. Both constrain
admission, delay and retry start, and do not impose a timeout on healthy generation.
Admission waiting is bounded when a budget or deadline is supplied.

Full jitter samples from zero through the exponential ceiling, capped without
overflow. Numeric and HTTP-date Retry-After are minimum delays; invalid values use
policy backoff. A minimum outside the delay ceiling or remaining budget refuses
recovery instead of shortening that minimum. A known 400/401/403 stays permanent
when reading its body fails. Malformed responses and every partial successful non-streaming body
are terminal, even with explicit admission. Observed reasoning, content and tool
fields are tracked before capture. Raw bytes, including whitespace, are separate
from semantic evidence; no output is delivered until non-streaming decoding succeeds.

Raw capture is a separate opt-in:

```kotlin
val policy = RecoveryPolicy(
    maxAttempts = 2,
    admission = { controller.mayResend(it.identity.logicalId, it.nextAttemptNumber) },
    capture = { wire ->
        // Sensitive bytes: caller owns retention, encryption and access controls.
        wireStore.append(
            wire.identity,
            wire.inspectRequest(),
            wire.inspectResponse(),
            wire.inspectHeaders(),
            wire.complete,
        )
    },
)
```

Capture snapshots include the encoded request, progressive response bytes and one
terminal response snapshot. A null response denotes pre-send request capture.
`complete` marks the terminal snapshot, including partial failed reads. Request
headers deliberately omit the bearer credential. Response headers and bytes may
contain secrets. Capture failures are terminal and never trigger another request;
request-capture failure has zero wire attempts. `inspectBoundaryCause` preserves an
original request failure when terminal capture also fails. Default formatting and
lifecycle records contain no body text, arbitrary provider metadata or cause chain.
Safe `failure.providerCode` and `failure.providerRequestId` also appear in
`failure.summary()`, `exception.summary()` and `event.summary()` histories.
For example, a received `server_error` with
`X-Request-ID: req_123e4567-e89b-12d3-a456-426614174000` survives unchanged
when neither value occurs in the request or bearer credential. Use the summary
for ordinary logging; use `inspectBytes()`, `inspectHeaders()` and `inspectCause()`
only in an explicitly authorized private evidence store.

Codes are restricted to `rate_limit_exceeded`, `server_error`,
`invalid_request_error`, `invalid_api_key`, `model_not_found`, `insufficient_quota`
and `overloaded_error`, from a JSON error object's string `code`. Request IDs
come only from an unambiguous `X-Request-ID` UUID, optionally prefixed by `req_`.
Unknown strings, malformed values and echoed request/credential values are omitted,
even when the echoed ID has valid UUID syntax. The projection also checks decoded
JSON request strings, so escaping does not make a payload echo safe. No ID is
inferred from a response message; Ollama responses without this header have no ID.
Validation does not prove that the server is trusted or that inference ended.
Do not serialize explicit inspection results into ordinary application logs.

Default JVM/Android recovery clients disable OkHttp connection retries and all
redirects. Caller-supplied engines own their internal retry/redirect settings and
must meet the same contract; see
[RECOVERY-CONFORMANCE.md](../../RECOVERY-CONFORMANCE.md).
The legacy oMLX timeout still applies outside the dedicated recovery client.
Capability declarations below describe facilities; they do not establish request ownership or termination.

## Streaming migration

Pass the same config to `gateway.stream`, `broker.stream` or `session.stream`.
These APIs throw `RecoveryException` on opt-in interruption or exhaustion. A
failure after observed reasoning, content or tool fragments is terminal even
when capture prevented delivery. Check `failure.failures.last().progress` and
`failure.reason`; never append a new attempt to an interrupted response.

```kotlin
try {
    session.stream("Your prompt").collect { event -> render(event) }
} catch (failure: RecoveryException) {
    safeFailureStore.append(failure.summary())
    renderInterrupted() // Already-rendered text is partial evidence.
}
```

For tool-free terminal evidence use `broker.generateStreamEvents(model,
messages, config)`. Its terminal `Error(RequestFailed(...))` contains the safe
`RecoveryException`; inspect its cause explicitly to obtain bounded attempt
history. It never executes tools. `Completed` requires Ollama `done: true` with
`done_reason: "stop"`, an OpenAI `response.completed` event, or an OpenAI Chat
Completions/oMLX normal finish plus `[DONE]`. EOF, a keepalive or
local socket closure never proves completion or remote inference termination.

A keepalive-only transport failure can recover subject to the provider admission rules above.
The encoded request is identical across admitted attempts, including all history
supported by the existing message model. Native reasoning-history fields remain
unsupported. The broker collects gateway tools before dispatching them; recovery
cannot replay tools. The session commits history only on success and restores
its pre-turn snapshot after failure.

Recovery-enabled flows emit directly, without an internal producer buffer.
A consumer suspended on content or reasoning pauses completion finalization.
Cancellation during the attempt closes the
owned response, records the actual failed attempt and one terminal `CANCELLED`,
and cannot produce `SUCCEEDED` afterward. Tool-free `Completed` is delivered
only after recovery finalizes and closes the response; cancellation of its
collector afterward adds no attempt lifecycle. Caller-added buffering has the normal
Kotlin Flow semantics and can allow upstream completion before downstream work.

Safe `PROGRESS` and `METRICS` lifecycle events contain the wire identity,
one-based validated frame index, cumulative UTF-8 semantic byte counts and
numeric provider counts/durations only. Valid Ollama length termination reports
progress then metrics before failure. Missing metrics remain absent. Malformed
frames produce no fabricated telemetry. Explicit capture retains exact body
bytes, including line separators; capture observes semantic evidence before
calling the hook and any hook failure is terminal.

Escaped JSON keys count as semantic evidence, including when received across
multiple HTTP reads. Either observed semantics or delivered semantics independently
blocks resend after interruption. Observed raw bytes retain their exact wire
length; semantic byte counts use decoded UTF-8 from complete JSON frames.
Incomplete semantic prefixes conservatively block replay without estimating
content or reasoning byte counts. A capture hook that fails before delivery
retains observed progress and its original private cause, with zero delivered
progress. Completed-tool evidence survives later wire reads. Consult
[the conformance packet](../../RECOVERY-CONFORMANCE.md#semantic-replay-correction)
for scripted boundary assertions.

## Completion adapter capabilities

Read the public `LlmGateway.recoveryCapabilities` property without making a
request. This is separate from model capabilities and does not change retry or
admission decisions. The declarations cover ordinary, structured and streaming
completion at the named endpoint; OpenAI, Ollama and oMLX also expose tool-free
`streamEvents`. Anthropic has no separate `streamEvents` API.

| Adapter / endpoint scope | Local request cancellation | Remote request cancellation | Request status | Idempotency | Exact-attempt termination |
| --- | --- | --- | --- | --- | --- |
| OpenAI Responses `POST /v1/responses` | supported | unsupported | unsupported | unsupported | unknown |
| OpenAI Chat Completions `POST /v1/chat/completions` | supported | unsupported | unsupported | unknown | unknown |
| Anthropic Messages `POST /v1/messages` | supported | unsupported | unsupported | unknown | unknown |
| Ollama `POST /api/chat` | supported | unsupported | unsupported | unknown | unknown |
| oMLX `POST /v1/chat/completions` | supported | unsupported | unsupported | unknown | unknown |

Every facility contains `status`, `endpointScope`, `inspectedOn`, `documentation`
and `rationale`. Inspection date: **2026-10-17**, and
**2026-12-14** for OpenAI Responses. Supported means implemented in
this adapter's declared scope. Unsupported means the adapter exposes no such
operation; it is not a claim about every API a provider offers. Unknown means
inspected evidence cannot establish the guarantee. Custom `LlmGateway`
implementations inherit unknown values, null inspection dates and empty source
lists until they provide declarations.

```kotlin
// gateway: LlmGateway (any completion adapter)
val facilities = gateway.recoveryCapabilities
val cancellation = facilities.localRequestCancellation
println(cancellation.status)
println(cancellation.endpointScope)
println(cancellation.inspectedOn)
println(cancellation.documentation)
println(cancellation.rationale)
// Never infer termination of an attempt from local cancellation support.
```

Evidence inspected for these declarations:

- [Ktor request cancellation](https://ktor.io/docs/client-requests.html#cancel-request)
  documents cancellation through the calling coroutine. Default clients support
  local cancellation; custom engines own transport cleanup. Neither establishes
  that remote inference stopped.
- OpenAI [background mode](https://developers.openai.com/api/docs/guides/background),
  [cancel](https://developers.openai.com/api/reference/resources/responses/methods/cancel),
  [retrieve](https://developers.openai.com/api/reference/resources/responses/methods/retrieve)
  and [create](https://developers.openai.com/api/reference/resources/responses/methods/create)
  describe Responses. The guide says to close the connection to cancel a synchronous
  response, which is the only kind this adapter creates. Cancel and retrieve need a
  background or stored response, and this adapter sends `store: false`. The create
  reference describes no idempotency key.
- OpenAI [create](https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/create)
  and [retrieve](https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/retrieve)
  describe Chat Completions. Retrieval requires `store=true` and a completed
  chat ID, so it cannot resolve an ambiguous in-flight attempt. This adapter
  exposes no remote cancel/status operation.
- Anthropic [Messages](https://platform.claude.com/docs/en/api/http/messages)
  describes the synchronous/streaming Messages endpoint. This adapter exposes
  no individual-request cancel/status operation; Message Batches facilities
  are outside this scope.
- Ollama [chat](https://docs.ollama.com/api/chat) and
  [running models](https://docs.ollama.com/api/ps) expose no request-scoped
  cancellation/status facility used by this adapter. Model unload and loaded
  model lists cannot establish termination of an individual request.
- oMLX [API compatibility and endpoint table](https://github.com/jundot/omlx/blob/main/README.md#api-compatibility)
  describes Chat Completions and model operations. This adapter exposes no
  request-scoped cancel/status operation. Aggregate model activity cannot
  establish that an exact attempt ended.

None of these inspected endpoint references establishes a resend deduplication
contract used here. Idempotency is unknown, or unsupported for OpenAI Responses. All adapters lack an
exact-attempt termination evidence source, so termination remains unknown even
when HTTP closes. Embeddings, realtime, batch and model management
are outside this declaration. A custom host's provider guarantees remain
unverified; these values describe this adapter's facilities, not that server.

[The OpenAI guide](openai.md#what-each-api-receives) lists the controls that each API
receives. Recovery does not change them. The semantic request bytes, schema, adapted
messages and native items are frozen before the first attempt. Recovery streams on Chat
Completions request `stream_options.include_usage`; validated terminal usage,
provider model and finish reason survive into tool-free completion evidence.
Opt-in structured responses also retain the provider's available reasoning text;
legacy structured responses keep their existing behavior.

On Responses, text and tool-call arguments veto resending. Reasoning events and
events that the library does not know are raw progress only. A complete call in
`response.output_item.done` counts as observed, but tool calls are delivered only
after `response.completed`.

OpenAI and Anthropic adapters use remote-provider no-hook admission behavior even
with a custom host. If that host serves local inference, configure an explicit
admission hook to enforce ownership checks. A local client ID is not an
idempotency key. This implementation neither sends a provider idempotency key
nor calls a provider cancellation/status API. Socket cancellation
closes client-owned resources; the caller must decide whether another request is
safe. No inference status or remote termination claim follows from a 503, 504 or EOF.
Exact capture refers to bytes Ktor receives after the engine's normal HTTP decoding,
not compressed transport frames. Caller-supplied codecs and engines must preserve
these request, capture and retry guarantees.

Interrupted OpenAI event streams retain their last validated completion telemetry
in `failure.failures.last().inspectCompletionEvidence()`. This explicit inspection
can contain provider values; safe failure summaries and lifecycle events continue
to exclude arbitrary provider text. Broker tracing retains reported usage/model/
finish reason even on EOF or length termination, while the terminal Error keeps
the original `RecoveryException` and attempt history. Opt-in cancellation propagates
as coroutine cancellation through both gateway and broker event paths.

Validated metadata uses the shared transport for all three completion adapters.
Provider codes in JSON, NDJSON and SSE error objects are projected conservatively;
missing, ambiguous or unknown values remain absent. Realtime and embeddings are
outside this completion metadata correction.

Validated metadata uses the shared transport for all three completion adapters.
Provider codes in JSON, NDJSON and SSE error objects are projected conservatively;
missing, ambiguous or unknown values remain absent. Realtime and embeddings are
outside this completion metadata correction.

## Anthropic migration

Use `AnthropicGateway(apiKey = yourApiKey)` with the same `CompletionConfig`
shown above. `gateway.complete`, `broker.complete` and `session.send` continue
using ordinary Messages HTTP requests. `completeJson` retains the synthetic
`respond_in_json` tool and schema; it does not introduce `response_format`.
`gateway.stream`, `broker.stream` and `session.stream` retain their existing
content, thinking and completed-tool events. The provider's existing message
adaptation, max tokens, temperature and [reasoning controls](native-reasoning.md)
are the same with and without recovery.

With `recovery = null`, Anthropic keeps its legacy errors and permissive stream
handling. With a recovery policy, malformed frames, missing terminal evidence
and semantic interruption fail explicitly. Content-block starts and deltas are
observed before caller capture. Reasoning, text, tool fragments and completed
calls veto resending even if nothing reached the consumer. Keepalive-only EOF
can recover under the provider admission rules above. Completed tools are delivered only after
valid `message_delta` / `message_stop` evidence and run in the existing broker.
Cancellation while the consumer is paused prevents attempt success.

The Anthropic transport sends `x-api-key` and `anthropic-version`; it sends no
invented idempotency header. Safe metadata accepts only validated provider
codes/request IDs and withholds payload or credential echoes. Inspecting raw
headers (including echoed `x-api-key`), bytes or causes is explicitly sensitive.
Anthropic documents `request-id` and `error.type` in its
[API errors reference](https://platform.claude.com/docs/en/api/errors).
Provider-declared streaming errors use category `PROVIDER_RESPONSE` and remain
ineligible; malformed protocol is also ineligible. Ordinary telemetry is returned
unchanged. Validated stream model, usage and finish reason are available privately
through `inspectCompletionEvidence()` on failure; missing telemetry stays absent.
No new progress/metrics stream events are invented for Anthropic.

In-process transport tests establish public gateway, broker and session behavior.
Tests inject clocks and sleepers and observe response disposal without sockets
or wall-clock thresholds. Supplied engines must disable hidden retries and
redirects. Remote inference termination remains unknown.

## Typed provider and operation migration

Recovery evidence uses `RecoveryProvider` and `RecoveryOperation` from
`com.mojentic.llm.recovery`. The same types appear on `RecoveryFailure`,
`RecoveryFailureSummary`, report histories and lifecycle summary histories.
`RecoveryHttp` accepts these types at its public request boundary too.

| Adapter | Provider |
| --- | --- |
| Ollama | `RecoveryProvider.OLLAMA` |
| oMLX | `RecoveryProvider.OMLX` |
| OpenAI, both APIs | `RecoveryProvider.OPENAI` |
| Anthropic Messages | `RecoveryProvider.ANTHROPIC` |

Ordinary gateway, broker and session completions report `COMPLETE`. Structured
calls (including `completeJsonResponse` and broker structured calls) report
`STRUCTURED`. Gateway, broker and session streams report `STREAM`.
The separate `StreamEventsGateway` entrypoint and broker event stream report
`STREAM_EVENTS` on OpenAI, Ollama and oMLX. Anthropic has no separate gateway
event API. These values describe the completion request that failed, including
follow-up completions after tool execution; they do not describe tool execution.

Replace comparisons such as `failure.operation == "stream"` with
`failure.operation == RecoveryOperation.STREAM`, and use enum constants in
summary constructors, `copy` calls and direct `RecoveryHttp` calls. Recompile
callers because the Kotlin and JVM signatures have changed. Arbitrary strings
are no longer valid provider or operation arguments.

`@SerialName` preserves existing JSON: providers are `ollama`, `omlx`, `openai`,
`anthropic`; operations are `complete`, `structured`, `stream`, `streamEvents`.
Old reports with this vocabulary remain readable, and newly encoded reports
retain it. Unknown provider/operation values fail decoding rather than enter
the closed model. Absent optional provider metadata remains absent. Lifecycle
and terminal report serialization excludes raw requests, responses and causes.

This type migration does not change payload encoding or recovery decisions.
The in-process transport tests cover public gateway, broker and session failures
and serialized projections. An independent consumer verifies fresh local Maven
artifacts against the same versioned contracts, offline and without source
substitution. `CONFORMANCE-3.0.0.md` records both verification sides and concrete
assertions; these tests do not certify live upstream providers.
