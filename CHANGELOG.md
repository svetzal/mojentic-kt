# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).
Major and minor versions are synchronised with the other Mojentic ports
(`mojentic-py`, `mojentic-ts`, `mojentic-ex`, `mojentic-ru`, `mojentic-sw`);
patch versions move independently.

## [Unreleased]

### Changed

- okio 3.18.2 -> 3.19.0 (minor).
- `CurrentDateTimeTool` and `DateResolverTool` read the default time zone from
  `TimeZoneContext.System`, because kotlinx-datetime 0.9 deprecates
  `TimeZone.currentSystemDefault()`.

## [4.0.1] - 2026-12-22

### Changed

- Ktor 3.6.2 -> 3.6.3 (patch), in the library and the distribution-verification build.
- kotlinx-datetime 0.8.0 -> 0.9.1. `mojentic-core` exposes it as an `api` dependency, so
  consumers now receive 0.9.1 transitively.
- `mojentic-core` has a new runtime dependency, `com.google.re2j:re2j` 1.9, on the JVM and
  Android. It matches regular expressions in linear time, which the platform engines cannot do.
- **The file searches use the RE2 syntax** in place of `kotlin.text.Regex`. A pattern with
  lookaround, a backreference, a possessive quantifier or an atomic group now throws an
  `IllegalArgumentException`. `$` matches only at the very end of the text, not before a last
  line break. Use `(?m)` for line ends. See `docs/use-cases/file-tools.md`.
- `listAllFiles`, `findFilesByGlob` and `findFilesContaining` include files behind links that
  stay in the sandbox. Before, they left out every linked file and directory.

### Fixed

- The file tools pass coroutine cancellation on. Before, they returned it as an error text.
- `OkioFilesystemGateway` accepts `.` and `/` as its base path. Before, it refused every path.

### Security

- `OkioFilesystemGateway` and the file tools refuse a path whose links lead outside the sandbox,
  also for new files and directories. Links that stay inside work.
- The recursive searches skip links that lead outside, lead nowhere or form a cycle, and visit
  each directory once. This now also holds on Android before API 26, where okio does not
  report links.
- The file searches no longer hang on some patterns. Their matching time grows in proportion to
  the text. Each search also has a limit for its work, and throws the new
  `SearchLimitExceededException` when it passes it. The default is 5 billion steps. Set
  `maxMatchSteps` in the new third constructor argument of `OkioFilesystemGateway` to change it.
- In a `[...]` set of a glob, only `^` at the start and `-` have a special meaning. Regular
  expression syntax in a set now stands for itself.

## [4.0.0] - 2026-12-14

### Breaking changes and migration

1. **`OpenAIGateway` uses the OpenAI Responses API** (`/responses`). OpenAI's newer
   reasoning models accept function tools only there. **If `host` is another
   OpenAI-compatible server, add `api = OpenAIApi.ChatCompletions`.** That setting sends
   the same requests as 3.x, except for the reasoning changes below. The host and the model
   name never select the API. For OpenAI itself, on the Responses API:
   - `usage` has `input_tokens` and `output_tokens` in place of `prompt_tokens` and
     `completion_tokens`.
   - `temperature` and `maxTokens` (as `max_output_tokens`) are sent for every model. Some
     models reject `temperature`, and the HTTP 400 is the error. Remove the setting for
     those models.
   - Each request sets `store: false`.
   - `LlmBroker.stream` throws `LlmGatewayException` for a truncated, refused or failed
     response, after the content that arrived.
2. **Reasoning effort is sent as you set it, on both OpenAI APIs.** `DISABLED` sends `none`,
   and `XHIGH` sends `xhigh`. Both failed before. `LOW`, `MEDIUM` and `HIGH` are sent for
   every model. 3.x dropped them with a warning for a model that it did not know as a
   reasoning model. Remove the setting for a model that does not support it. `ENABLED` still
   fails before the request. A `reasoningProfile` now also fails, because OpenAI has no
   equivalent.
3. **Reasoning effort is sent to Anthropic.** `LOW`, `MEDIUM`, `HIGH` and `XHIGH` send
   `output_config.effort`. `DISABLED` and `ENABLED` send `thinking` with the type `disabled`
   or `adaptive`. 3.x ignored `LOW`, `MEDIUM` and `HIGH` with a warning, and rejected the
   others. Remove the setting for a model that does not support it.
   A `reasoningProfile` now fails, because Anthropic has no equivalent.
4. **`OpenAIModelRegistry` does not guess from a model's name.** On Chat Completions, an
   unregistered model gets `max_tokens`, also when its name contains `o1`, `o3`, `o4` or
   `gpt-5`.
5. **`ChatSession` streams keep the same history as `send`.** Without `preserveReasoning`,
   both keep only the question and the text of the final answer. After a streamed tool loop,
   3.x joined the text of all rounds, and kept the tool calls without their results.
6. **`Tracer.recordLlmCall` has a new last parameter, `metadata: JsonObject?`.** Add it to
   your `Tracer` implementations that override the function.
7. **Recompile code that uses these types.** `LlmMessage`, `LlmGatewayResponse` and
   `CompletionEvidence` have a new last property `nativeItems`, `LlmCallEvent` has
   `metadata`, `LlmGatewayException` has `reason`, and `OpenAIGateway` has `api`. All have
   defaults, so source that constructs them does not change. Their JVM constructor and
   `copy` signatures do.
8. **`CompletionConfig.rejectNewReasoningControls` is removed.** It was public only for the
   gateway modules. A custom gateway must send or reject the efforts itself.

### Added

- `OpenAIApi`, and the `api` argument of `OpenAIGateway`.
- `nativeItems` on `LlmMessage` and `LlmGatewayResponse` (`NativeItems`): the provider's own
  record of an assistant turn, with its encrypted reasoning. The broker always sends it back
  inside a tool loop, because without it the model loses its reasoning and the API usually
  does not report that. If you edit an assistant message, set its `nativeItems` to `null`.
- `ChatSession` accepts `preserveReasoning = true` with the Responses API, and then keeps the
  whole turn, with its tool calls and results, for later user turns.
- Response metadata reports reasoning that the API did not use, under
  `input_transformations`, and the gateway logs a warning.
- Retained reasoning without `encrypted_content` fails before the request.
- `LlmGatewayException.reason` gives a `StreamErrorReason`. A structured request that the
  model refused or did not finish has `IncompleteCompletion`, with the finish reason.
- Trace events for LLM calls and responses record the OpenAI API in `metadata`, under `api`.
  A custom gateway can name its API with `LlmGateway.completionApi`.
- Recovery capabilities for OpenAI Responses.
- An [OpenAI guide](docs/use-cases/openai.md), and the live example
  `examples/openai-responses-tools`.

### Fixed

- An Anthropic response or stream with a `redacted_thinking` block no longer fails.
- An Anthropic tool call without arguments now counts as the first token.

### Changed

- Update kotlinx-serialization from 1.11.0 to 1.12.0, then to 1.13.0.
- Update Android Gradle Plugin from 9.4.1 to 9.5.1, then to 9.5.2, then to 9.5.3.
- Update Dokka from 2.2.0 to 2.3.0, then to 2.3.1.
- Update Kotlin from 2.4.21 to 2.5.0 (library and distribution-consumer catalogs).
  The Dokka generator's Kotlin security floor now stays at 2.4.21 (past the
  CVE-2026-53914 fix). Dokka's analysis jar bundles its own standard library, and
  kotlin-reflect 2.5.0 does not work with that bundled copy.
- Update kotlin-logging from 8.0.4 to 8.0.7.
- Update the ktlint Gradle plugin from 14.2.0 to 15.0.0, then to 15.0.1 (library and
  distribution-consumer catalogs). The ktlint engine stays pinned at 1.8.0.
- Update Ktor from 3.6.0 to 3.6.1, then to 3.6.2 (library and distribution-consumer
  catalogs).
  Truncated-response test helpers now assert on the root cause of the closed
  channel, because Ktor 3.6.1 wraps the transport `IOException` in
  `CancellationException` layers.
- Update the Dependency-Check Gradle plugin from 13.0.0 to 13.1.0.
- Use native JVM Dependency-Check with public NVD feeds and its built-in cache;
  disable OSS Index and .NET analyzers without changing dependency coverage or
  the CVSS 7.0 threshold. Do not adopt the preserved custom feed tooling.

## [3.0.0] - 2026-10-18

### Distribution readiness

- Prove caller-selected retry eligibility across OpenAI, Anthropic, Ollama and
  oMLX ordinary, structured and streaming HTTP boundaries: differential controls
  for transport retry and status inclusion verify admitted recovery versus
  terminal ineligible failures, exact request identity and unused queued success.
- Verify the Maven candidate from a separate consumer build using public recovery,
  reasoning and metadata APIs against deterministic HTTP fixtures. The complete
  release-parts 1–5 assessment is in `CONFORMANCE-3.0.0.md`; October 17 library
  self-validation supersedes the historical paired-verification blockers below.
- Honor RFC 850 and asctime Retry-After dates through shared recovery parsing,
  preserving provider minimum delays instead of falling back to local jitter.
- Correct stale `Mojentic.VERSION` from `0.3.0-SNAPSHOT` to the unchanged Gradle
  artifact version `2.1.0`. This is not a release version bump; the coordinated
  release must update both values together.


### Breaking: client streaming timing (3.0.0)

- All four completion adapters now report client `request_duration_ms` and,
  when a token arrived, `time_to_first_token_ms` and `first_token_kind` in
  terminal `CompletionEvidence.metadata`. Thinking takes precedence over
  content, then tool arguments, within one frame. Keepalives and empty deltas
  do not count. Provider metrics retain their original units.
- `GatewayStreamEvent.Completed` and broker/session `StreamEvent.Completed`
  carry evidence for each successful completion, including each tool
  continuation. `CompletionStreamEvent.Error.evidence` carries failed-turn
  telemetry; recovery failures also retain it through
  `RecoveryFailure.inspectCompletionEvidence()`. Dispatched ordinary stream
  exceptions expose `LlmGatewayException.completionEvidence` and retain the
  original failure as their cause. Cancellation still propagates.
- Migration: recompile callers and handle the new `Completed` cases in
  exhaustive stream-event `when` expressions. Read error evidence from the
  terminal event, rather than assuming every error reason carries it. Account
  for one additional terminal event per lower-level completion. Custom
  gateways may continue emitting their existing events; the new evidence is
  supplied by the production adapters.
- Measurement starts at collection-time dispatch, spans admitted retries and
  admission/backoff delays, and restarts for each tool continuation. Ordinary
  streams use `CompletionConfig.streamTimeSource` (monotonic by default);
  recovery uses the policy's existing `monotonicClock`. Request encoding and
  defaults are unchanged.

### Breaking: request fidelity (3.0.0)

- `CompletionConfig.temperature`, `numCtx` and `maxTokens` are nullable and unset
  by default. Removed `numPredict`, its `-1` sentinel, sampling/context/output `DEFAULT_*`
  constants, and legacy constructor/copy bridges. Recompile consumers; code that
  reads numbers must now handle null. Tracer call temperatures are nullable too.
- Use `maxTokens` as the only output limit: Ollama sends `options.num_predict`,
  OpenAI sends exactly one of `max_tokens` / `max_completion_tokens`, and oMLX
  and Anthropic send `max_tokens`. Explicit values, including temperature zero,
  survive ordinary, structured, streaming and retry paths.
- Unset fields leave model/server defaults intact. Anthropic requires an output
  limit: registered Sonnet/Haiku 4.5 IDs and aliases use 64,000, unknown IDs use
  4,096. oMLX omits unset output limits. OpenAI normalizes an explicit fixed
  temperature to the registry's sole value and warns when it drops unsupported
  reasoning effort.
- Migration: replace `numPredict = n` with `maxTokens = n`; remove sentinel
  assignments to use provider defaults. To retain the old injected limits set
  `CompletionConfig(temperature = 1.0, numCtx = 32_768, maxTokens = 16_384)`.
  Ollama may otherwise use a smaller context or unlimited generation; OpenAI
  may generate longer reasoning/output at greater cost. Recovery policy,
  reasoning profiles, retention and tool limits still survive config copies.
  See `docs/use-cases/request-fidelity.md` for provider mappings.


### Breaking changes: native reasoning

- Expose distinct Disabled, Enabled, Low, Medium, High and XHigh controls with
  caller-selected `ReasoningProfile` validation; omitted effort stays unknown.
  Qwen3.8 accepts exactly Disabled/Low/Medium/XHigh and native history.
- Ollama named efforts now send exact strings instead of collapsing to boolean
  true. Use Enabled for prior boolean enablement. oMLX uses `enable_thinking`
  for booleans and exact `reasoning_effort` for named levels. Unsupported new
  controls fail explicitly on OpenAI and Anthropic; legacy efforts keep their
  behavior.
- Add `LlmMessage.reasoningContent` and opt-in `preserveReasoning`. Completed
  ordinary and streamed tool continuations preserve one assistant with its
  reasoning, visible content and tool calls; sessions retain completed native
  transcripts for subsequent turns. Failed/cancelled turns roll back.
- Serialize assistant history as Ollama `thinking` or oMLX `reasoning_content`;
  retention requests oMLX `chat_template_kwargs.preserve_thinking`. Structured
  requests share these controls, and Ollama structured responses expose thinking.
  OpenAI rejects the oMLX history extension.
- Recompile callers for new data-class fields and exhaustive enum cases. See
  `docs/use-cases/native-reasoning.md` for wire mappings and migration details.


### Model context-window discovery

- Add `LlmGateway.modelContextWindow(model)` and immutable `ModelContextWindow`
  values with field provenance and optional Ollama `modelNumCtx`. Existing custom
  gateways and Anthropic inherit a request-free not-advertised (`null`) default.
- Query oMLX's exact model through authenticated `GET /v1/models`; query Ollama's
  architecture-independent context length and model `num_ctx` through
  `POST /api/show`. Malformed responses, HTTP and transport failures use
  `LlmGatewayException`; coroutine cancellation propagates.
- OpenAI reads exact existing registry entries without HTTP or fallback guesses.
  Add the pure Ollama `effectiveContextWindow` helper with explicit caller,
  model parameter and advertised-capacity precedence. Discovery does not alter completion configuration, reasoning or recovery.
- Execute the shared Elixir `context-window-v1` artifact through real gateway HTTP
  boundaries; section-1 conformance and library self-validation are recorded
  in `CONFORMANCE-3.0.0.md`.


### Added

- `LlmGateway.recoveryCapabilities` exposes local request cancellation, remote
  request cancellation, request status, idempotency and exact-attempt termination
  for OpenAI Chat Completions, Anthropic Messages, Ollama and oMLX. Each facility
  carries a supported/unsupported/unknown value, endpoint scope, documentation
  URLs, inspection date and evidence rationale. Local cancellation is supported;
  remote cancellation and status are unsupported by these adapters; idempotency
  and exact-attempt termination remain unknown. Custom gateways default to
  unknown with absent inspection metadata. Model features, payloads, retries and
  admission are unchanged. See the completion recovery guide for endpoint limits.

### Breaking changes: recovery provider and operation

- `RecoveryFailure`, `RecoveryFailureSummary` and `RecoveryHttp` now use the
  closed `RecoveryProvider` and `RecoveryOperation` enums instead of strings.
  All four completion adapters share the same vocabulary: providers `OLLAMA`,
  `OMLX`, `OPENAI`, `ANTHROPIC`; operations `COMPLETE`, `STRUCTURED`, `STREAM`,
  `STREAM_EVENTS`. The event stream operation remains distinct where supported;
  Anthropic continues to expose its existing `STREAM` entrypoint.
- Migration: replace string arguments and comparisons with the enum constants
  from `com.mojentic.llm.recovery`, and recompile callers. Custom users of
  `RecoveryHttp` must select one of the four adapter identities; arbitrary
  provider and operation labels are no longer accepted. Summary constructors
  and `copy` arguments also take enums. Exhaustive `when` expressions can now
  handle every supported provider and operation.
- Serialized reports retain the existing lowercase provider names and operation
  names `complete`, `structured`, `stream`, `streamEvents`. Existing reports
  using these values still decode; unknown values fail deserialization. Request
  bytes, retry eligibility, admission, cancellation, timing and tool execution
  retain their existing behavior.

### Breaking changes: invalid recovery policies

- `RecoveryPolicy` construction now throws `InvalidRecoveryPolicyException`
  (a `MojenticException`) instead of `IllegalArgumentException` for every existing
  invalid constraint. Its `violation: RecoveryPolicyViolation` identifies the
  failed constraint without retaining submitted values, callbacks or causes.
  Validation still happens synchronously before any gateway, broker or session
  request, admission, capture, lifecycle callback or tool execution. Valid
  policies, defaults, cancellation and provider payloads are unchanged.
- Migration: catch `InvalidRecoveryPolicyException` around policy/configuration
  construction, rather than catching `IllegalArgumentException` around a later
  completion call. Branch on `violation`, not the exception message. Consumers
  with an exhaustive `when` on `MojenticException` must add the new subtype.

```kotlin
val policy = try {
    RecoveryPolicy(maxAttempts = requestedAttempts)
} catch (failure: InvalidRecoveryPolicyException) {
    // Present or handle the safe constraint code; no request has started.
    handleInvalidPolicy(failure.violation)
    return
}
val config = CompletionConfig(recovery = policy)
```

The example uses `com.mojentic.llm.recovery.RecoveryPolicy`,
`com.mojentic.llm.CompletionConfig` and
`com.mojentic.errors.InvalidRecoveryPolicyException`.

### Removed

- iOS targets and XCFramework distribution. This is a breaking change for
  consumers of the 2.1.0 iOS klibs. Native Apple apps should use `mojentic-sw`;
  Kotlin continues to support JVM and Android.

### Recovery admission and migration

- Eligible OpenAI and Anthropic failures can retry without an admission hook
  when recovery is explicitly configured with more than one attempt. Ollama
  and oMLX still require caller admission while acceptance is unknown; neither
  HTTP status nor socket closure proves that inference was not accepted.
- Admission hooks now return `Boolean?`: `true` allows, `false` rejects, and
  `null` ends recovery with `ADMISSION_UNDECIDED`, distinct from
  `ADMISSION_REJECTED`. Suspend the hook to wait for a decision. Existing
  Boolean-returning hooks remain valid. Update exhaustive `RecoveryReason`
  handling for the new case; callers wanting remote approval must configure a
  hook. Budgets, cancellation and semantic-delivery replay protection still
  apply before any resend. The default remains one attempt.

### Changed

- Kotlin 2.4.21 (patch update from 2.4.20).

- Align Kotlin standard-library, JDK shim and reflection dependencies on ktlint,
  Detekt and Android lint tool classpaths with Kotlin 2.4.21. Compiler upgrades
  failed tool compatibility checks. Under Stacey's October 11 audit decision,
  the unchanged configured audit is authoritative; unfiltered output is
  informational, with historical failures preserved in `RECOVERY-CONFORMANCE.md`.

### Fixed

- Preserve the original typed body-read cause when a truncated HTTP response
  channel closes before the next read. Permanent numeric statuses retain private
  partial bytes and headers without admission, resend, semantic delivery or tool
  execution; failed sessions roll back. Deterministic real HTTP regression tests
  retain cause identity across private inspection, history and events.

### Added

- Opt-in Anthropic Messages recovery for ordinary, forced-tool structured and
  streaming completions through existing broker/session configuration. Requests
  retain exact encoded bytes across admitted attempts; failures keep private
  transport/provider evidence and observed/delivered progress. Semantic output,
  malformed protocol and cancellation block replay. Legacy defaults are unchanged.

- Opt-in OpenAI Chat Completions recovery for ordinary, structured, streaming
  and tool-free event requests, with immutable request bytes, bounded attempts,
  caller admission, private failure evidence and exact caller-owned capture.
  Existing broker/session paths preserve tool depth and execute completed tools once.

### Fixed

- Recovery failures retain validated provider codes and request IDs across Ollama,
  oMLX and OpenAI completion paths, safe reports and lifecycle histories. Unknown,
  malformed and request-echoed metadata stays private with exact response evidence.

- Semantic replay correction: escaped JSON keys and incomplete semantic frames
  prevent recovery replay after observed or delivered content, reasoning or tools.
  Capture failures retain observed evidence before delivery; cancellation wins
  over terminal success while consumers are paused.

## [2.1.0] - 2026-09-30

### Changed

- Maven publishing uses `com.vetzal.mojentic` under the personally controlled
  `vetzal.com` domain. Kotlin source packages remain `com.mojentic.*`.

### Fixed

- Stream events reject malformed evidence and terminal fields. Ollama keeps
  reported usage and timings across frames, including an early end of stream.

- Anthropic tool results keep text parts and their matching tool-call id.

- Anthropic keeps system and assistant text parts when string content is absent.

- OpenAI and oMLX keep text parts on tool, assistant and system messages.
  These roles omit images and prefer explicit string content.

### Added

- Broker streaming regressions verify split-chunk tool-call ids survive into
  follow-up OpenAI and oMLX tool messages.

- **`OmlxGateway`** (`com.mojentic.omlx`, in `mojentic-openai`) connects to
  [oMLX](https://github.com/jundot/omlx), an LLM server for Apple Silicon. It
  uses the OpenAI message adapter and stream parsers but not the OpenAI model
  registry, so every configured parameter reaches the server unchanged for any
  model name: `temperature`, `max_tokens` (never `max_completion_tokens`),
  `reasoning_effort`, `response_format` and `tools`. `reasoning_content` maps
  to `thinking`, and `usage` is kept exactly as reported, including oMLX's
  extra timing fields. Configuration is `host`, `apiKey` and `timeout`, with
  `OMLX_HOST`, `OMLX_API_KEY` and `OMLX_TIMEOUT` (milliseconds) as fallbacks
  on the JVM, and defaults of `http://localhost:8000` (the gateway adds `/v1`),
  no key, and 10 minutes for every request. A `Warning` header on a structured
  request goes into `metadata` under `response_format_warning`, with a logged
  warning. Both streaming APIs drop oMLX keep-alive frames, so `keepalive`
  never becomes the provider model. New `loadModel` and `unloadModel` warm up
  and release a model; `embed` needs an explicit model and sends one request
  per text. See `docs/use-cases/omlx.md` and `examples/omlx-simple`.
- **`LlmBroker.generateStreamEvents`** streams one turn as a
  `Flow<CompletionStreamEvent>`: `Content` events, then exactly one terminal
  `Completed(CompletionEvidence)` or `Error(StreamErrorReason)`. OpenAI
  succeeds only on `finish_reason: "stop"` plus `[DONE]`; Ollama only on
  `done: true` with `done_reason: "stop"`. Truncation, a missing terminal
  marker, provider errors, native tool calls, malformed frames and transport
  failures are typed errors. One request, no tools, zero tool iterations, no
  retry; stopping collection cancels the request. The OpenAI and Ollama
  gateways implement the new `StreamEventsGateway` capability; other gateways,
  including Anthropic, yield `StreamEventsUnsupported` without a request. The
  call and the terminal response, with evidence, are traced.
- **Provider evidence in response traces.** `LlmGatewayResponse` has
  `usage`, `providerModel`, `finishReason`, and `metadata`, filled with what
  the provider reported (OpenAI and Anthropic `usage` objects as sent; Ollama
  `prompt_eval_count` / `eval_count` as usage and its durations as metadata).
  `LlmResponseEvent` records the same four fields for `complete`,
  `generateResponse`, and `completeJson`. Usage is never estimated; it stays
  `null` when unreported. New `LlmGateway.completeJsonResponse` returns
  structured output with evidence; its default wraps `completeJson`.
- **`CompletionConfig.responseFormat`** takes an optional `ResponseFormat`
  (`Text`, or `Json(schema)` with an optional schema). The OpenAI and Ollama
  gateways forward it in streaming and non-streaming requests: OpenAI as
  `response_format` (`text`, `json_object`, or `json_schema` named
  `response`), Ollama as `format` (`"json"` or the schema). `null` leaves the
  request unchanged. The request records what was asked for; callers still
  validate the content.
- **`LlmBroker.generateResponse`** returns one native gateway response without
  dispatching tools, extending history, or making a follow-up request. The
  caller owns the context. `complete` and `stream` now use it for each round.
- **`ParallelToolRunner(maxConcurrency = 4)`** bounds how many tool calls run
  at once. Outcomes keep request order. A non-positive value throws
  `IllegalArgumentException`.
- **`OpenAIModelRegistry` brought to structural and catalog parity with the
  other Mojentic ports** (`mojentic-ts`, `mojentic-py`, `mojentic-ex`,
  `mojentic-ru`). The registry was previously a thin five-field lookup whose
  catalog stopped at the o3 series.
  - New `ModelType` enum (`REASONING`, `CHAT`, `EMBEDDING`, `MODERATION`)
    classifies every model.
  - `OpenAIModelInfo` now carries `modelType`, `maxOutputTokens`,
    `supportsStreaming`, `supportedTemperatures`, and the three per-API support
    flags (`supportsChatApi`, `supportsCompletionsApi`, `supportsResponsesApi`),
    in addition to `contextWindow`, `supportsTools`, and `supportsVision`. New
    convenience members: `tokenLimitParam`, `supportsTemperature(Double)`, and
    `supportsReasoningEffort` (now derived from `modelType`).
  - **Catalog backfilled** to match `mojentic-ts`: the previously-missing
    `gpt-5` / `gpt-5.1` / `gpt-5.2` base families (including `gpt-5-mini`,
    `gpt-5-nano`, `gpt-5-pro`, `gpt-5-codex`, `gpt-5-chat-latest`,
    `gpt-5-search-api`, dated snapshots and `chat-latest` variants), the full
    `o1` / `o3` / `o4` reasoning line (including `deep-research` and `pro`
    variants), the GPT-4 / GPT-4.1 / GPT-4o chat models (including audio and
    search previews), GPT-3.5, embedding models, and legacy/codex models
    (`babbage-002`, `davinci-002`, `gpt-5.1-codex-mini`, `codex-mini-latest`).
    The `gpt-5.4` / `gpt-5.5` entries added earlier are preserved and made
    consistent with the rest of the catalog.
  - **Substring pattern-matching fallback** (`capabilitiesFor`) infers a
    `ModelType` for unknown model names and returns conservative defaults,
    warning instead of throwing — mirroring the other ports'
    `getModelCapabilities` behaviour.
  - New helpers `capabilitiesFor`, `isReasoningModel`, and `registeredModels`.

### Changed

- Kover plugin 0.9.10 -> 0.9.11 (patch). The plugin is declared in the version
  catalog but not applied to any module, so this is a catalog-only change.

- **The dependency audit passes.** `dependencyCheckAggregate` now reports no
  finding at CVSS 7.0 or higher, and it still scans build-tool classpaths as
  well as published ones. Android lint's classpath gets floors for
  httpclient (4.5.14) and commons-lang3 (3.20.0). The remaining findings are
  suppressed in `dependency-check-suppressions.xml`, each with its evidence
  and an expiry of 2026-12-23. Verified false positives: CVE-2026-53914
  matches on Kotlin standard-library, reflect and embedded linter compiler
  jars and on Dokka jars (the flaw is in KAPT's incremental cache, which none
  of them contain), CVE-2012-2055 on kotlin-logging-android and CVE-2008-0986
  on AGP's analytics protos. No upstream fix, build-time only: jline 3.24.1
  (CVE-2026-56740, CVE-2026-56741) and protobuf 2.6.1 (CVE-2022-3171,
  CVE-2024-7254) shaded into Android lint's Kotlin compiler. The security
  workflow uploads the report from `build/reports/dependency-check/`, where
  Dependency-Check 13 writes it. With no `NVD_API_KEY`, the build no longer
  passes an empty key (which Dependency-Check 13 rejects), and the security
  workflow reads NVD's bulk feed instead.
- **GitHub Actions are current and pinned by commit SHA.** checkout v4 to
  v7.0.1, setup-java v4 to v6.0.1, gradle/actions setup-gradle v4 to v6.3.0,
  upload-artifact v4 to v7.0.1, upload-pages-artifact v3 to v5.0.0,
  deploy-pages v4 to v5.0.1, cache v4 to v6.1.0, and setup-android v4.0.4.
  setup-gradle v6 caches through Gradle's proprietary `gradle-actions-caching`
  component (the default enhanced provider), whose Terms of Use are accepted
  for this repo. It now runs before the first `./gradlew` call, so the
  wrapper checksum is validated first. The NVD cache moved out of the Gradle
  User Home, which setup-gradle alone should cache. The docs workflow
  uploads `build/dokka`, where Dokka writes the site (it pointed at a
  missing `build/dokka/html`), and grants `actions: read` for deploy-pages.
  Docs deploy and Maven Central publishing now run only for a `v*` tag; a
  manual run of either workflow stops after the build.
- **The Gradle daemon runs on JDK 21 everywhere.**
  `gradle/gradle-daemon-jvm.properties` pins it, so the build no longer
  depends on the host's default Java. On a host whose default is Java 25,
  detekt 1.23.8 failed every task. The build now needs JDK 17 (compiler
  toolchain) and JDK 21 (daemon) installed. No toolchain is downloaded at
  build time. CI installs both JDKs and checks that Gradle detects them. The
  daemon heap default is now 8 GB, which the iOS framework link needs, so
  the gate no longer takes a `-D` flag. `.hone-gates.json` lists the six
  required gates for Foundry's nightly maintenance.
- **CI sets up the Android SDK with `android-actions/setup-android` v4.0.4**,
  pinned by commit SHA. v3 asked sdkmanager for the removed `tools` package
  and failed before any Gradle step ran. That had hidden a second fault: the
  build job called `assembleRelease` and `testReleaseUnitTest`, which the
  Kotlin Multiplatform Android library plugin does not create. The job now
  runs `jvmJar assembleAndroidMain apiCheck`, `jvmTest` and
  `testAndroidHostTest` across all six library modules, not only
  `mojentic-core`.
- **kotlin-logging 8.0.4** (from 7.0.7). `mojentic-core` exposes it as an
  `api` dependency, so apps get the 8.x line. The library's call sites and
  the public API dump are unchanged. On the JVM, apps still supply their own
  SLF4J binding.
- **Current build tooling.** ktlint Gradle plugin 14.2.0 with the ktlint
  engine pinned to 1.8.0 (the plugin's own default is 1.5.0), Kover 0.9.10,
  binary-compatibility-validator 0.18.2, Dependency-Check 13.0.0 and
  maven-publish 0.37.0. ktlint 1.8.0 adds blank lines between multi-line
  `when` branches; the sources are reformatted to match. Publishing uses
  `publishToMavenCentral(automaticRelease = false)`, because 0.37.0 removed
  `SonatypeHost`. Build-tool security floors now also lift Dokka's Kotlin
  standard library and KGP's ABI-validation classpath to Kotlin 2.4.20.
- **Current runtime libraries.** kotlinx-coroutines 1.11.0,
  kotlinx-serialization 1.11.0, kotlinx-datetime 0.8.0, Ktor 3.6.0 and okio
  3.18.2. Ktor 3.6.0 brings OkHttp 5.5.0 on Android, which requires
  `compileSdk` 37, so the Android targets now compile against API 37 and
  Android apps that use the OpenAI, Ollama, Anthropic, realtime or SerpAPI
  modules need `compileSdk` 37 too. `minSdk` stays 24.
- **Gradle 9.8.0 and Android Gradle Plugin 9.4.1.** The wrapper now pins
  the distribution's SHA-256, so a tampered download fails before it runs.
- **Kotlin 2.4.20, Dokka 2.2.0, Android Gradle Plugin 9.3.3.** Kotlin 2.4.20
  fixes CVE-2026-53914, so published artifacts now depend on
  `kotlin-stdlib` 2.4.20. Dokka 2.2.0 no longer leaks its generator
  dependencies into sibling modules' JVM runtime classpaths inside the build.
  Build-tool classpaths get security floors for jackson (2.18.11), FreeMarker
  (2.3.35) and OpenTelemetry (1.66.0). The dependency audit still reports
  findings in build-time tooling; see the audit report.
- **`Tracer.recordLlmResponse` takes four more optional parameters**
  (`usage`, `providerModel`, `finishReason`, `metadata`). A custom `Tracer`
  that overrides it must add them to its override.
- **`CompletionConfig.maxToolIterations` is nullable.** `null` means
  unlimited tool rounds; the default stays 10. Callers that read the property
  must handle `null`, and compiled JVM consumers must rebuild against the new
  signature.
- **Unknown tools produce ordered error outcomes.** `SerialToolRunner` and
  `ParallelToolRunner` return an error outcome for a call that names no known
  tool, in its request position, instead of skipping it. The broker sends that
  error back to the model as a tool result. This also applies when the broker
  was given no tools.
- **Dependency-Check 12.2.2.** Imports current NVD records that have long
  reference URLs. A new `dependencyCheckNvdDatafeedUrl` Gradle property selects
  NVD's bulk feed for local audits without an API key.
- **`OpenAIModelInfo` gained fields** (`modelType`, `maxOutputTokens`,
  `supportsStreaming`, `supportedTemperatures`, and the per-API flags). This is
  a source-incompatible change for any caller constructing `OpenAIModelInfo`
  directly; `supportsReasoningEffort` is now a derived property rather than a
  constructor parameter. The existing helper functions
  (`info`, `supportsTools`, `supportsVision`, `supportsReasoningEffort`) keep
  their signatures.

### Fixed

- **OpenAI tools and tool calls carry `"type": "function"`.** The request
  codec leaves out values that equal their defaults, so `OpenAIGateway` sent
  `tools` entries and assistant `tool_calls` without the `type` field that
  OpenAI's API requires. Both now always send it.
- **Use-case guides name real APIs.** The guides and the docs index used
  names that do not exist (`generateObject`, `OpenAiGateway`,
  `LlmBroker(model = ...)`, `broker.generate`, `sendStream`, `LlmContentPart`,
  `LlmToolParameter`, `com.mojentic.agent`, `Tracer()`). They now use
  `completeJson`, `OpenAIGateway`, `LlmBroker(gateway)` with a per-call
  `model`, `complete`, `ChatSession.stream`, `TextContent` / `ImageContent`,
  `ToolDescriptor`, `com.mojentic.agents`, and `TracerSystem`. The guides also
  no longer claim that tool calls run in parallel by default.
- **`stream()` now streams.** The OpenAI, Ollama and Anthropic gateways read
  the whole response body before emitting the first chunk, because they used
  a non-prepared Ktor request, which saves the body. They now use a prepared
  streaming statement, so each chunk reaches the collector as it arrives and
  cancelling the collector cancels the request. A timing test per gateway
  guards this.
- The dependency audit now also skips the non-published `:examples` container
  project. Gradle 9 still refuses the aggregate task's cross-project
  resolution under parallel execution, so the security workflow and the
  documented command run `dependencyCheckAggregate --no-parallel`.

## [0.7.1] - Phase 7 Followups ✅ Shipped (2026-05-18)

Picks up the four infrastructure followups deferred from 0.7.0. The library
surface is unchanged; this is build wiring, CI, and signing/publishing setup
so that a `v1.x.y` tag can ship to Maven Central, refresh Dokka on GitHub
Pages, and run an OWASP scan on the dependency tree — all unattended.

### Added

- **XCFramework binary declarations** on all six library modules
  (`mojentic-core`, `mojentic-ollama`, `mojentic-openai`, `mojentic-anthropic`,
  `mojentic-realtime-openai`, `mojentic-websearch-serpapi`). Each registers
  `XCFramework("Mojentic<Name>")` over the three iOS targets, with `baseName`
  matching the framework name. Tasks:
  `./gradlew :<module>:assembleMojentic<Name>XCFramework` produce release +
  debug XCFrameworks under `<module>/build/XCFrameworks/{release,debug}/`.
- **OWASP dependency-check** plugin applied at the root (`org.owasp.dependencycheck`
  12.1.3). `dependencyCheckAggregate` walks the full project graph; CVSS ≥ 7.0
  (High/Critical) fails the build, lower-severity findings are reported.
  Suppressions live in `dependency-check-suppressions.xml` (currently empty —
  no accepted findings). NVD API key read from `NVD_API_KEY` env var to avoid
  the un-keyed rate limit that can stall builds for hours. Every `examples/`
  subproject is skipped — they're demonstration code, not part of the
  published surface.
- **Maven Central publishing** via `com.vanniktech.maven.publish` 0.30.0
  applied per library module. Each module's `build.gradle.kts` declares its
  own POM metadata (name, description, MIT license, developer info, SCM URLs,
  issue management URL). Coordinates: `com.mojentic:<module>:<version>`.
  Targets the Sonatype Central Portal (`SonatypeHost.CENTRAL_PORTAL`), with
  `automaticRelease = false` so the Sonatype UI is still the final gate.
  In-memory GPG signing via `signAllPublications()` reads credentials from
  the standard Gradle properties (`mavenCentralUsername`/`Password`,
  `signingInMemoryKey`/`KeyId`/`KeyPassword`) — supplied by CI secrets, never
  checked in. Local sanity check: `./gradlew :mojentic-core:generatePomFileForJvmPublication`
  produces a complete POM populated with all metadata.
- **GitHub Actions workflows:**
  - `.github/workflows/docs.yml` — on `v*` tag (or manual dispatch), runs
    `./gradlew dokkaGenerate` and deploys `build/dokka/html/` to GitHub Pages
    via the official `actions/deploy-pages` flow. `pages` + `id-token` write
    permissions scoped to this job only.
  - `.github/workflows/release.yml` — on `v*` tag, runs the full quality
    gate on `macos-latest` (so iOS targets compile in-process), then
    `./gradlew publishAndReleaseToMavenCentral`. Maps secrets to the
    `ORG_GRADLE_PROJECT_<name>` env-var pattern Gradle's `gradle.properties`
    layer reads automatically.
  - `.github/workflows/security.yml` — schedules weekly OWASP scans
    (Mondays 06:00 UTC) and runs on dependency-related path changes. NVD
    database cached across runs to amortise the ~600MB download. Report
    uploaded as a workflow artefact on every run.

### Required CI secrets

For the release pipeline to run end-to-end, the following must exist in
`Settings → Secrets and variables → Actions`:

| Secret | Purpose |
| --- | --- |
| `MAVEN_CENTRAL_USERNAME` | Sonatype Central Portal username (User Token) |
| `MAVEN_CENTRAL_PASSWORD` | Sonatype Central Portal password (User Token) |
| `SIGNING_KEY` | GPG armoured private key, single-line with `\n` escapes |
| `SIGNING_KEY_ID` | Short key ID (last 8 hex chars of the fingerprint) |
| `SIGNING_KEY_PASSWORD` | Passphrase for the GPG key |
| `NVD_API_KEY` | NVD API key from <https://nvd.nist.gov/developers/request-an-api-key> |

One-time repo-admin actions required before the workflows run unattended:

1. Enable GitHub Pages on the repository (Source: GitHub Actions).
2. Add the six secrets above.
3. Tag and push `v1.4.0` (or current synchronized minor).

### Quality gate

`./gradlew ktlintCheck detekt build allTests apiCheck` green: BUILD SUCCESSFUL
across 545 actionable tasks on JVM + Android-host + iOS-simulator.

## [0.7.0] - Phase 7 ✅ Shipped (2026-05-18)

Documentation polish and 1.x stabilization. Dokka v2 multi-module HTML
aggregation across all six library modules, four handwritten Use Case guides
under `docs/use-cases/`, a binary-compatibility-validator baseline so future
API changes have to be explicit, and reference samples for the two consumer
surfaces (Android via Compose, iOS via SPM + XCFramework). Library code is
unchanged — Phase 7 is documentation, packaging, and process.

### Added

- **Dokka v2** wired across the library. `org.jetbrains.dokka` applied at root
  and per library module (`mojentic-core`, `mojentic-ollama`, `mojentic-openai`,
  `mojentic-anthropic`, `mojentic-realtime-openai`,
  `mojentic-websearch-serpapi`). Root `dependencies { dokka(project(":…")) }`
  aggregates all six into a single multi-module HTML site rendered to
  `build/dokka/html/`. `dokkaGenerate` is the canonical task. Opt-in flag
  `org.jetbrains.dokka.experimental.gradle.pluginMode=V2Enabled` set in
  `gradle.properties`.
- **`docs/index.md`** — top-level landing page included in the Dokka publication
  via the root `dokka { dokkaPublications.html { includes.from(...) } }` block.
- **`docs/use-cases/`** — four handwritten Markdown Use Case guides covering
  the core capabilities, parallel to the Python reference's docs layout:
  `building-chatbots.md`, `structured-output.md`, `building-agents.md`,
  `image-analysis.md`. Index page at `docs/use-cases/index.md`.
- **Binary-compatibility validator** (`kotlinx.binary-compatibility-validator`
  0.18.1) applied at the root. `apiValidation { ignoredProjects = …;
  nonPublicMarkers += "com.mojentic.internal.InternalApi" }` excludes every
  `examples/` subproject from the public-API baseline since those are
  demonstration code, not part of the published surface. `./gradlew apiDump`
  generated initial baselines (`<module>/api/jvm/<module>.api`) for all six
  library modules. `./gradlew apiCheck` is now wired into the quality gate.
- **`samples/android-compose-chat/`** — reference integration showing how to
  consume `mojentic-core + mojentic-openai` from an Android Compose app:
  `ChatViewModel` (owns the `ChatSession`, exposes `StateFlow<List<UiMessage>>`,
  cancels in-flight turns on barge-in), `ChatScreen` (stateless Composable with
  `LazyColumn` + input row), `MainActivity` (ComponentActivity wiring),
  `AndroidManifest.xml`, `strings.xml`, and a README explaining the copy-paste
  integration recipe. Deliberately not a separate Gradle module — the sample is
  documentation, not part of the library distribution.
- **`samples/ios-spm-smoke/`** — manual recipe for verifying iOS consumption
  via XCFramework + SPM end-to-end. Covers Gradle XCFramework assembly, SPM
  `binaryTarget` wiring, a one-line Swift main that exercises a Mojentic type,
  and `xcodebuild` simulator verification. Documented as the procedure CI will
  automate in a `macos-latest` job once Maven Central publishing is live.

### Quality gate

`./gradlew ktlintCheck detekt build allTests apiCheck` green across JVM,
Android-host, and iOS-simulator targets. 509 actionable tasks executed clean.

### Known followups (infrastructure side, not library code)

- Maven Central publishing pipeline (`gradle-maven-publish-plugin` +
  Sonatype OSSRH credentials) — code is ready, secrets are not yet wired into
  CI.
- GitHub Pages deployment job (`./gradlew dokkaGenerate` → `gh-pages` branch)
  on every `v*` tag — pages enablement is a one-time repo-admin action.
- OWASP `dependencyCheckAggregate` task — plugin is declared in
  `libs.versions.toml` but not yet applied; deferred to avoid the initial-CVE
  triage thrash on a `0.7.0` release-candidate baseline. Plan: enable in
  `0.7.1` with an explicit suppressions file.
- XCFramework task declarations on each library module's
  `build.gradle.kts` (`val xcf = XCFramework("…"); target.binaries.framework`)
  — documented in `samples/ios-spm-smoke/README.md` as the next step.

## [0.6.0] - Phase 6 ✅ Shipped (2026-05-18)

Anthropic gateway — new `mojentic-anthropic` module brings Claude support to
the Kotlin port. Mirrors the Python reference (`mojentic.llm.gateways.anthropic`)
and applies the same Ktor-Client + `LlmGateway`-interface shape as
`mojentic-openai`. The gateway maps Anthropic's content-block protocol onto
Mojentic's neutral types: system messages flow through the top-level `system`
field; user/assistant/tool messages translate to `text`/`image`/`tool_use`/
`tool_result` blocks; `completeJson` forces a single synthetic `respond_in_json`
tool to drive structured output; SSE streaming surfaces `text_delta` /
`thinking_delta` chunks and accumulates `input_json_delta` tool arguments
until the matching `content_block_stop`.

### Added

- **`mojentic-anthropic`** Gradle module with `AnthropicGateway` implementing
  the full `LlmGateway` surface: `complete()`, `completeJson()`, `stream()`,
  `availableModels()`.
- **Message adaptation** (`AdaptedMessages.kt`): extracts system messages into
  the top-level `system` field (Anthropic does not accept them in the
  `messages` array); maps `LlmMessage`s with image parts to `image` content
  blocks carrying base64 payloads; emits `tool_use` blocks for assistant
  `toolCalls`; emits `tool_result` blocks for `MessageRole.Tool` messages with
  the matching `tool_use_id`.
- **Structured output via forced tool**: `completeJson` wraps the caller's
  schema in a synthetic `respond_in_json` tool with
  `tool_choice = { type: "tool", name: "respond_in_json" }`, and returns the
  parsed tool input object. Throws `LlmGatewayException` if the model does
  not call the forced tool.
- **SSE streaming** (`AnthropicStreamAccumulator`): handles `message_start`,
  `content_block_start`, `content_block_delta`
  (`text_delta` / `thinking_delta` / `input_json_delta`), `content_block_stop`,
  `message_delta`, `message_stop`, `ping`, and `error` events. Tool-call
  arguments are accumulated across `input_json_delta` chunks and emitted as
  a single `GatewayStreamEvent.ToolCalls` when the stream completes.
- **Headers**: sends `x-api-key`, `anthropic-version` (default `2023-06-01`).
  `host` and `anthropicVersion` are constructor parameters for proxy /
  Bedrock-compatible deployments.
- **`reasoningEffort` parity warning**: matches the Python reference — the
  Anthropic API does not yet accept a `reasoning_effort` knob, so the gateway
  logs a warning and strips it from the wire payload rather than forwarding
  an unsupported field.
- **Example**: `examples/anthropic-simple` — JVM-only smoke runner that sends
  one prompt and prints the reply. Requires `ANTHROPIC_API_KEY`.
- **Tests**: 12 gateway tests + 3 streaming tests using Ktor `MockEngine`,
  covering text completions, system header routing, tool calls, thinking
  blocks, forced-tool structured output, multimodal images, tool-result
  round-trip, model listing, error mapping, `reasoning_effort` filtering,
  and `max_tokens` default fallback. Quality gate: ktlint + Detekt clean,
  `./gradlew build allTests` green on JVM + Android-host + iOS-simulator.

## [0.5.0] - Phase 5 ✅ Shipped (2026-05-18)

Realtime voice — first cross-port realtime stack. `mojentic-realtime-openai`
adds a duplex WebSocket gateway against OpenAI Realtime; `mojentic-core` adds
the vendor-neutral types (`RealtimeVoiceBroker`, `RealtimeSession`,
`RealtimeEvent` sealed union, `AudioFrame`, `VadConfig`, `RealtimeVoiceConfig`)
that the broker layer normalises raw provider events into. Parallel tool
calls during voice turns reuse the Phase 3 `ParallelToolRunner`. Barge-in
cancels the in-flight response coroutine and the pending tool batch.

### Added — slice C: audio frames, VAD modes, barge-in (2026-05-18)

- **`RealtimeSession.sendAudio(Flow<AudioFrame>)`** streams PCM16 frames
  into the session's input buffer as `input_audio_buffer.append` events.
- **`RealtimeSession.commit()`** explicitly closes the input audio buffer
  and requests a response — meaningful under `VadConfig.Manual`
  (push-to-talk); harmless redundant signal under server VAD.
- **`RealtimeSession.clearAudio()`** drops pending audio without requesting
  a response.
- **Barge-in**: when `UserSpeechStarted` lands mid-assistant-turn, the
  session cancels the active tool-dispatch job, sends
  `ClientRealtimeEvent.ResponseCancel`, and emits a
  `RealtimeEvent.Interrupted(reason = BargeIn)`. The cancellation flows
  through the same coroutine `Job.cancel()` machinery used everywhere
  else — no separate cancellation primitive.
- **Tool dispatch moved to its own `Job`** owned by the session so barge-in
  can abort it cleanly; the dispatch logic itself (parallel runner, submit
  outputs, request follow-up response) is unchanged from slice B.
- **`AssistantAudioDelta` end-to-end**: the normaliser decodes
  `response.audio.delta` base64 PCM16 payloads into `AudioFrame`s via the
  shared `Pcm16AudioCodec`, so consumers never touch base64.
- **Example**: `examples/realtime-text` — JVM-only smoke runner that
  connects to OpenAI Realtime in text-only modality and prints streaming
  deltas (requires `OPENAI_API_KEY`).
- **Tests**: six new `RealtimeAudioAndVadTest` cases covering audio
  streaming, manual commit, buffer clear, barge-in trigger, no-op
  speech-started before turn, and audio-delta decoding.
- Quality gate: ktlint + Detekt clean, `./gradlew build allTests` green on
  JVM + Android-host + iOS-simulator.

### Added — slice B: RealtimeVoiceBroker + RealtimeSession (text mode, parallel tools) (2026-05-18)

- **`RealtimeVoiceBroker`** — coordinator above the `RealtimeGateway`,
  composing a `ToolRunner` (defaults to `ParallelToolRunner` because voice
  turns can legitimately emit several tool calls concurrently) and a
  `Tracer`. Opens sessions on a caller-supplied `CoroutineScope`.
- **`RealtimeSession`** — stateful per-connection handle. Exposes
  `events: Flow<RealtimeEvent>` (vendor-neutral, replay-buffered), a power-user
  `rawEvents: Flow<JsonObject>` escape hatch, `sendText`, `interrupt`,
  `close`, and `awaitTurnCompleted`. Demultiplexes raw provider events
  through `RealtimeEventNormalizer` into the union and dispatches tool
  calls via the broker's runner after each `response.done`. Function
  outputs are submitted followed by `response.create` for the follow-up.
- **`RealtimeEventNormalizer`** (internal) — translates OpenAI wire events
  into the vendor-neutral union; reassembles streamed function-call
  arguments before dispatch.
- **Pcm16 codec moved to `mojentic-core/realtime/internal`** so the broker
  can decode audio deltas without depending on the OpenAI module.
- **Tests**: eight `RealtimeSessionTest` cases using a `FakeRealtimeGateway`
  that replays scripted server events through a Channel-backed flow,
  covering text deltas, transcript completion, parallel tool dispatch,
  error events, interruption, and session close.

### Added — slice A: core realtime types + OpenAI gateway skeleton (2026-05-18)

- **Core realtime types** in `mojentic-core/commonMain/realtime/`:
  - `RealtimeVoiceConfig` — cross-port subset (instructions, voice,
    modalities, audio format, VAD, tools, tool-choice, temperature, token
    cap, transcription model, provider-extras escape hatch).
  - `VadConfig` sealed interface with `Server(threshold, prefixPaddingMs,
    silenceDurationMs)` and `Manual` variants.
  - `AudioFrame(samples: ShortArray, sampleRateHz: Int)` — vendor-neutral
    PCM16 frame; default 24 kHz mono matches OpenAI Realtime's default.
  - `RealtimeEvent` sealed interface — full event union: session lifecycle,
    user turn (speech + transcript deltas + final), assistant turn (text
    delta + final, transcript delta + final, audio delta, completion with
    token usage), tool calls (parallel-aware: started, args delta,
    dispatched, completed, failed, batch submitted), control (interrupted,
    rate-limited, gateway error).
  - `ClientRealtimeEvent` sealed interface — typed surface for everything
    the client sends (session update, audio buffer append/commit/clear,
    user text, function-call output, response create/cancel).
  - `RealtimeGateway` + `RealtimeGatewaySession` interfaces — vendor-neutral
    transport contract.
  - `RealtimeGatewayException` — new sibling of `LlmGatewayException` in
    the `MojenticException` sealed hierarchy.
- **New `mojentic-realtime-openai` module**:
  - `OpenAiRealtimeGateway` over Ktor Client WebSockets (OkHttp engine on
    JVM/Android, Darwin engine on iOS). Sends initial `session.update` on
    open; raw server events flow through a Channel-backed `Flow<JsonObject>`
    so no events are dropped between connect and first subscriber.
  - `OpenAiEventCodec` (internal) — only place in the stack that speaks the
    OpenAI wire vocabulary; translates `ClientRealtimeEvent` ↔ OpenAI JSON.
- **Tests**: 11 `OpenAiEventCodecTest` cases covering user-text encoding,
  function-call-output items, response control events, session config with
  tools and manual VAD, named-tool-choice encoding, audio frame roundtrip
  through base64, payload length validation, and provider-extras merging.
- Quality gate: ktlint + Detekt clean across JVM + Android-host +
  iOS-simulator.

## [0.4.0] - Phase 4 ✅ Shipped (2026-05-18)

### Added — slice C: ReActAgent + remaining examples (2026-05-18)

- **`ReActAgent`** in `mojentic-core/commonMain/agents` — single-class
  reasoning-and-acting loop with a custom system prompt. Each iteration is
  one round-trip through the broker (which already does recursive tool
  dispatch), looking for a `FINAL ANSWER:` marker to stop. `steps()` exposes
  the per-iteration `ReActStep` trace (`iteration`, `response`, `toolCalls`,
  `final`) for observability. The Python reference's multi-agent ReAct
  example becomes a single Kotlin class because the broker's recursive tool
  execution is the idiomatic equivalent of the Python dispatcher fan-out.
- **Seven new JVM-only example subprojects** rounding out the Phase 4
  example surface:
  - `examples/react` — drives `ReActAgent` against the date toolkit.
  - `examples/async-llm` — `AsyncDispatcher` fan-out: two `BaseAsyncLlmAgent`s
    answer in parallel and an `AsyncAggregatorAgent` joins them via a shared
    `correlationId`.
  - `examples/recursive-agent` — concurrent `SimpleRecursiveAgent.solve`
    calls under `coroutineScope`, plus a printout of the per-iteration
    `SolverEvent` history.
  - `examples/solver-chat-session` — wraps an `IterativeProblemSolver` as an
    `LlmTool` and hands it to a top-level `ChatSession`.
  - `examples/working-memory` — `BaseAsyncLlmAgentWithMemory` backed by a
    seeded `SharedWorkingMemory`, demonstrating `mergeMemory` between turns.
  - `examples/coding-file-tool` — coordinator agent delegating to two
    `ToolWrapper`-bridged specialists: a temporal agent (date tools) and a
    sandboxed knowledge agent (eight file tools).
  - `examples/broker-as-tool` — composer agent delegating to summariser and
    translator sub-agents via `ToolWrapper`.
- Quality gate green: ktlint + Detekt clean; build + allTests pass on JVM,
  Android-host, and iOS-simulator.

### Added — slice A: agent foundations + ToolWrapper (2026-05-18)

- **`Event` / `TerminateEvent`** in `mojentic-core/commonMain/agents` —
  open base classes carrying an optional `source: KClass<*>` hint and a
  mutable `correlationId` so the dispatcher can fan a fresh id through a
  chain.
- **`Agent` interface** with a single `suspend fun receiveEvent(event):
  List<Event>` surface. The Kotlin port collapses the Python reference's
  sync/async pair (`BaseAgent` / `BaseAsyncAgent`) — bodies that don't
  need to suspend simply don't.
- **`Router`** maps `KClass<out Event>` → ordered list of agents.
- **`AsyncDispatcher`** — coroutine-driven event loop. `dispatch(event)`
  queues, `start(scope)` launches the loop on a caller-owned scope,
  `stop()` joins the loop, `waitForEmptyQueue(timeoutMs)` lets tests
  block until in-flight work drains, and any `TerminateEvent` produced
  by an agent stops the loop. Routes through `Tracer.recordAgentInteraction`.
- **`BaseAsyncLlmAgent`** — LLM-backed agent reusing `LlmBroker` +
  `LlmTool` from earlier phases. Exposes a mutable tool list (`addTool`)
  and a `generateResponse(content): LlmGatewayResponse` shortcut.
- **`ToolWrapper`** — wraps a `BaseAsyncLlmAgent` as an `LlmTool`.
  Mirrors the Python reference's agent-as-tool pattern; the inner agent
  receives the calling LLM's `input` argument as a user message and
  returns its text response.

### Added — slice B: shared memory + aggregator + iterative solvers (2026-05-18)

- **`SharedWorkingMemory`** in `mojentic-core/commonMain/context` —
  `Mutex`-protected `Map<String, JsonElement>` with snapshot-style reads
  and merge / replace mutators. Multiplatform-safe.
- **`BaseAsyncLlmAgentWithMemory`** — extends `BaseAsyncLlmAgent` to
  inject the current memory snapshot into the prompt before each turn.
- **`AsyncAggregatorAgent`** — buffers events by `correlationId` until
  every required `KClass<out Event>` has been observed, then delivers
  the collected list to `processEvents`. `waitForEvents(correlationId,
  timeoutMs)` suspends external callers using `CompletableDeferred`.
- **`IterativeProblemSolver`** — chat-session loop calling the LLM up to
  `maxIterations` times, stopping on `DONE` / `FAIL`, then asks for a
  final summary turn.
- **`SimpleRecursiveAgent`** — same loop with `withTimeoutOrNull` for an
  overall wall-clock deadline; emits per-iteration `SolverEvent`
  snapshots (`GoalSubmitted`, `IterationCompleted`, `GoalAchieved`,
  `GoalFailed`, `TimedOut`) accessible via `history()`.
- **Two examples**:
  - `examples/agent-dispatcher` — wires `Router` + `AsyncDispatcher` +
    two `BaseAsyncLlmAgent`s with `ToolWrapper` bridging them.
  - `examples/iterative-solver` — drives `IterativeProblemSolver` with
    the Phase 1 date tools to answer a multi-step planning question.
- Quality gate green: ktlint + Detekt clean; tests pass on JVM,
  Android-host, and iOS-simulator.

## [0.3.0] - Phase 3 (in progress — slices A + B + C)

### Added — slice C: file tools + web search (2026-05-18)

- **`FilesystemGateway`** interface in
  `mojentic-core/commonMain/llm/tools/files` — sandboxed multiplatform
  file-system abstraction. Backed by **`OkioFilesystemGateway`**, a thin
  wrapper around `okio.FileSystem` that resolves every path against a
  base directory and raises `SandboxEscapeException` on `..` / absolute
  escapes. Works across JVM, Android, and iOS targets thanks to okio's
  multiplatform `FileSystem.SYSTEM`.
- **Eight file tools** in the same package, all wired to the gateway:
  `ListFilesTool`, `ReadFileTool`, `WriteFileTool`, `ListAllFilesTool`,
  `FindFilesByGlobTool`, `FindFilesContainingTool`,
  `FindLinesMatchingTool`, `CreateDirectoryTool`. The `fileToolsFor(fs)`
  factory returns all eight ready to hand to the broker. Glob patterns
  support `*`, `**`, `?`, and `[abc]` via the internal `globToRegex`
  helper.
- **`WebSearchGateway`** interface in
  `mojentic-core/commonMain/llm/tools/websearch` — vendor-agnostic
  search abstraction returning `WebSearchResult(title, link, snippet)`.
- **`OrganicWebSearchTool`** in the same package — `organic_web_search`
  LLM tool that delegates to the gateway and emits a JSON array of
  results.
- **`mojentic-websearch-serpapi`** module — Ktor-Client backed
  `SerpApiWebSearchGateway` implementation. Reads `api_key`, hits
  `serpapi.com/search.json`, parses the `organic_results` payload, and
  surfaces failures via the new `WebSearchGatewayException` (sealed
  sibling of `LlmGatewayException`).
- **Two examples**:
  - `examples/file-tool` — seeds a temp sandbox and lets the LLM
    explore it through the eight file tools.
  - `examples/web-search` — wires `OrganicWebSearchTool` into a broker
    so the LLM can answer with fresh web results.
- **okio bumped to 3.16.4** to pick up the `kotlin.time.Clock`
  migration (`okio-fakefilesystem` 3.11.0 was binary-incompatible with
  kotlinx-datetime 0.7.1's removed `kotlinx.datetime.Clock`).

### Added — slice B: user / task tools (2026-05-18)

- **`UserInteractionGateway`** interface in `mojentic-core/commonMain` —
  thin abstraction over the user-facing I/O channel; gateway
  implementations carry no logic. JVM-only
  `ConsoleUserInteractionGateway` in `mojentic-core/jvmMain` backed by
  stdin / stdout. Native / iOS consumers inject their own.
- **`AskUserTool`** in `mojentic-core/commonMain` — `ask_user` LLM tool;
  delegates I/O to the injected `UserInteractionGateway` and returns
  the user's textual answer wrapped as `{ "user_response": "..." }`.
- **`TellUserTool`** in `mojentic-core/commonMain` — `tell_user` LLM
  tool; emits a one-way message via the gateway and returns
  `{ "status": "delivered" }`.
- **`EphemeralTaskList`** in
  `mojentic-core/commonMain/llm/tools/tasks` — in-memory task list
  with a small state machine (`Pending` → `InProgress` → `Completed`).
  Mutex-protected for safe coroutine sharing.
- **Seven task tools** in the same package: `AppendTaskTool`,
  `PrependTaskTool`, `InsertTaskAfterTool`, `StartTaskTool`,
  `CompleteTaskTool`, `ListTasksTool`, `ClearTasksTool`. The
  `taskToolsFor(list)` factory returns all seven wired to one list.
- **Three examples**:
  - `examples/ask-user` — LLM uses `ask_user` to ask the user a
    clarifying question during planning.
  - `examples/tell-user` — LLM emits intermediate updates while
    answering.
  - `examples/ephemeral-task-manager` — LLM plans a multi-step task
    using the seven task tools, prints the final task list.
- Quality gate green: ktlint + Detekt clean; **261 tests** on JVM,
  Android-host, and iOS-simulator (up from 198).

### Added — slice A: Tracer + ParallelToolRunner (2026-05-18)

- **Full `TracerSystem`** in `mojentic-core/commonMain`:
  - `TracerEvent` sealed interface with `LlmCallEvent`, `LlmResponseEvent`,
    `ToolCallEvent`, `ToolBatchEvent`, `AgentInteractionEvent` variants,
    each carrying a `kotlin.time.Instant` timestamp and a correlation ID
    plus a `printableSummary()` formatter for examples and demos.
  - `EventStore` — `Mutex`-protected append-only buffer plus a hot
    `SharedFlow<TracerEvent>` for live consumers, with type / time-window /
    custom-predicate filters and a `getLastN` helper.
  - `TracerSystem : Tracer` forwarding every recorder call to the
    underlying store; `enable()` / `disable()` toggle recording without
    touching wiring.
- **`ParallelToolRunner`** in `mojentic-core/commonMain/llm/tools`:
  - Opt-in alternative to `SerialToolRunner` — fans tool calls out onto
    child coroutines via `coroutineScope { ... awaitAll() }` and waits.
  - Emits a single `ToolBatchEvent` per batch (batchId, tool names,
    success / failure counts, wall-clock duration) so observers can
    quantify parallelism gains. Per-call `ToolCallEvent`s still land
    individually.
  - Cancellation propagates cooperatively through `coroutineScope`.
- **`Tracer` interface extensions**:
  - `recordToolBatch(...)` — emitted by `ParallelToolRunner`; serial
    runners do not emit batch events.
  - `recordAgentInteraction(...)` — placeholder for Phase 4 dispatcher
    integration. Declared now so consumers can register interest.
  - All `Tracer` methods are now `suspend` so the underlying `EventStore`
    can take its `Mutex` cleanly; the broker already calls every recorder
    from a suspend context.
- **`ToolRunner.runBatch` correlationId parameter** — threads through to
  `ParallelToolRunner`'s batch event so it correlates with the
  originating LLM call. Backward compatible via a default-null argument.
- **`tracer-demo` example** — wires `TracerSystem` + `ParallelToolRunner`
  and `CurrentDateTimeTool` into `LlmBroker` and prints every recorded
  event after the run.

### Changed

- Bumped version coordinate from `0.2.0-SNAPSHOT` to `0.3.0-SNAPSHOT`.

## [0.2.0] - Phase 2

### Added

- **`ChatSession`** in `mojentic-core/commonMain`:
  - Owns the message history behind a `Mutex` so the session is safe to
    share across coroutines.
  - `suspend send(message): LlmGatewayResponse` and
    `fun stream(message): Flow<StreamEvent>` mirror the broker surfaces;
    history is updated atomically on success and rolled back on failure.
  - Optional system prompt and default tool list; `messages()` snapshot
    and `reset()` preserve-system helpers.
- **`mojentic-openai` module** with `OpenAIGateway`:
  - Ktor-Client-based gateway against the OpenAI chat-completions API
    (OkHttp engine on JVM/Android, Darwin engine on iOS).
  - `complete`, `completeJson` (uses `response_format: json_schema`),
    streaming via SSE with parallel-tool-call accumulation through a
    dedicated `StreamingToolCallAccumulator`, `availableModels`.
  - Multimodal `LlmMessage` content serialised as the OpenAI `content`
    array shape (`{type: text}` + `{type: image_url, image_url: {url: ...}}`).
  - `reasoning_effort` plumbed through for the `o*` model family; the
    gateway automatically swaps `max_tokens` for `max_completion_tokens`
    and omits `temperature` on reasoning models.
- **`OpenAIModelRegistry`** — static metadata about chat models (context
  window, supports-tools, supports-vision, supports-reasoning-effort).
- **`OpenAIEmbeddingsGateway`** — thin wrapper around `POST /v1/embeddings`
  implementing the new `EmbeddingsGateway` interface.
- **`TokenizerGateway`** interface in `mojentic-core/commonMain`. JVM-only
  `JtokkitTokenizerGateway` in `mojentic-openai/jvmMain` backed by
  jtokkit; Kotlin/Native consumers can plug in their own implementation.
- **`EmbeddingsGateway`** interface in `mojentic-core/commonMain`.
- **Phase 2 examples** under `examples/`: `broker-examples`,
  `chat-session`, `chat-session-with-tool`, `image-analysis`,
  `embeddings`. JVM-only Gradle subprojects runnable via
  `./gradlew :examples:<name>:run`.
- **Detekt across all KMP source sets** — the umbrella `detekt` task now
  depends on the per-target `detektJvmMain` / `detektIosArm64Main` / …
  tasks the plugin generates, so `./gradlew detekt` actually scans every
  source set instead of reporting `NO-SOURCE`. Closes a Phase 1 deferred
  item.

### Changed

- Bumped version coordinate from `0.1.0-SNAPSHOT` to `0.2.0-SNAPSHOT`.
- `detekt.yml`: lifted `MaxLineLength` to 140; disabled
  `TooGenericExceptionCaught` and `InstanceOfCheckForException` (the
  broker / tool runner intentionally catches `Throwable` to honour
  cooperative cancellation by re-throwing `CancellationException`);
  raised `LoopWithTooManyJumpStatements.maxJumpCount` to 3.

### Tooling

- Added jtokkit (`com.knuddels:jtokkit:1.1.0`) as a JVM-only dependency of
  `mojentic-openai`.

## [0.1.0] - Phase 1

### Added

- **Core LLM types** in `mojentic-core/commonMain`:
  - `LlmMessage` with `system`/`user`/`assistant`/`tool` factory constructors,
    plus multimodal `MessageContent` parts (`TextContent`, `ImageContent`).
  - `LlmToolCall`, `LlmGatewayResponse`, `MessageRole`.
  - `CompletionConfig` (temperature, num_ctx, max_tokens, num_predict,
    reasoning_effort, max_tool_iterations) mirroring the Python reference.
  - `ReasoningEffort` enum (LOW/MEDIUM/HIGH).
  - `MojenticException` sealed hierarchy with `LlmGatewayException`,
    `MaxToolIterationsExceededException`, `ToolExecutionException`.
  - Public correlation IDs are opaque strings so the API surface does not
    depend on still-experimental `kotlin.uuid.Uuid`.
- **`LlmGateway` interface** with `suspend complete`, `suspend completeJson`,
  `stream(): Flow<GatewayStreamEvent>`, and `availableModels()`.
  - `GatewayStreamEvent` sealed interface: `Content`, `Thinking`, `ToolCalls`,
    `Raw`.
  - `StreamEvent` sealed interface for broker callers: `TextChunk`,
    `ThinkingChunk`, `ToolCall`, `ToolResult`.
- **`LlmBroker` coordinator**:
  - `suspend complete(...)` with recursive tool execution.
  - `suspend inline <reified T> completeJson(...)` deriving the JSON schema
    from `T`'s `SerialDescriptor` (no KSP/codegen pipeline required).
  - `stream(...): Flow<StreamEvent>` with recursive tool execution between
    streaming completions.
  - Honours `CompletionConfig.maxToolIterations` as a hard recursion ceiling.
- **Tool system**:
  - `LlmTool` interface (`suspend execute`) + `ToolDescriptor`.
  - `ToolRunner` interface with `SerialToolRunner` (broker default).
  - `ToolOutcome` carries result, error, and wall-clock duration.
  - `CurrentDateTimeTool` (kotlinx-datetime based).
  - `DateResolverTool` (minimal multiplatform parser covering today / tomorrow /
    yesterday / in N (days|weeks|months|years) / N ... ago / next-or-last weekday /
    ISO-8601 literal passthrough). Documented as a Phase-1 minimal alternative
    to the Python `parsedatetime` parser.
- **`Tracer` interface + `NullTracer` object** — broker integration points; the
  full EventStore-backed tracer ships in Phase 3.
- **`JsonSchemaGenerator`** in `internal/` — walks a `SerialDescriptor` and
  produces a JSON-Schema-shaped `JsonObject` for primitives, objects, lists,
  maps, and enums.
- **`mojentic-ollama` module** with `OllamaGateway`:
  - Ktor-Client-based HTTP transport (OkHttp engine on JVM/Android, Darwin
    engine on iOS).
  - `complete`, `completeJson`, `stream`, `availableModels`.
  - Streaming uses Ollama's NDJSON `stream: true` mode line-by-line.
  - Tool calls and reasoning traces (`think: true`) surfaced through the
    neutral types.
  - Message and tool adapters live in `OllamaMessageAdapter.kt`.
- **Phase 1 examples** under `examples/`: `simple-llm`, `list-models`,
  `simple-structured`, `simple-tool`, `streaming`. Each is a JVM-only Gradle
  subproject runnable via `./gradlew :examples:<name>:run`.
- **Tests**: 35+ tests across `kotlin.test` + `kotlinx-coroutines-test` + Turbine +
  Ktor `MockEngine`. Cover message factories, completion config, tool runner,
  date resolver, JSON schema generator, broker (with stub gateway), and Ollama
  gateway (with mock HTTP).

### Changed

- Bumped version coordinate from `0.0.1-SNAPSHOT` to `0.1.0-SNAPSHOT`.
- Removed the Phase 0 `Mojentic.greet(...)` smoke surface; the `Mojentic`
  object now only exposes `VERSION`.
- Ktlint config disables `class-signature`, `function-signature`, and
  `function-expression-body` rules to preserve the project's preferred
  multi-line trailing-comma style.

### Tooling

- Added `kotlin-jvm` plugin to the version catalog so the `examples/*` JVM
  subprojects can use the standard `application` plugin pattern.
- Added `slf4j-simple` test dependency (jvmTest + androidHostTest source sets)
  so `kotlin-logging` resolves at test runtime.

## [0.0.1] - Phase 0

### Added

- Phase 0 skeleton: Kotlin Multiplatform project with JVM, Android, and iOS
  (x64, arm64, simulatorArm64) targets configured via the `kotlin-multiplatform`
  plugin in `mojentic-core`. Android target uses AGP 9.x's KMP-native
  `com.android.kotlin.multiplatform.library` plugin (the legacy
  `com.android.library` plugin is incompatible with KMP from AGP 9.0).
- Version catalog (`gradle/libs.versions.toml`) pinning the May-2026 stable
  toolchain: Kotlin 2.3.21, Gradle 9.5.1, AGP 9.2.0, Ktor 3.4.2,
  kotlinx-coroutines 1.10.2, kotlinx-serialization 1.8.1, kotlinx-datetime
  0.7.1, okio 3.11.0, kotlin-logging 7.0.7, Dokka 2.0.0,
  binary-compatibility-validator 0.18.1, Kover 0.9.1, ktlint plugin 13.0.0,
  Detekt 1.23.8.
- Quality-gate plugin wiring: ktlint + Detekt (with `detekt.yml`).
- Smoke-test target (`MojenticTest`) using `kotlin.test` to verify the
  Hello-level surface compiles and runs on all configured platforms.
- Project documentation files: `README.md`, `CHARTER.md`, `AGENTS.md`,
  `CLAUDE.md`, `CHANGELOG.md`, `LICENSE`, `.editorconfig`, `.gitignore`,
  `detekt.yml`.
- Committed Gradle wrapper (`gradlew`, `gradlew.bat`,
  `gradle/wrapper/gradle-wrapper.jar` + `.properties` at 9.5.1) so fresh
  clones build immediately without a system Gradle install.
- CI workflow (GitHub Actions) running ktlint, Detekt, build, and tests on
  Linux (JVM/Android targets) and macOS (iOS targets).
