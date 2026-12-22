# Dependency audit

The [audit policy and standard command](../AGENTS.md#dependency-audit) use
Dependency-Check 13.1.0 with its native public NVD feed updater and database
cache. There is no project downloader, feed mirror, custom cache or audit
harness. OSS Index and .NET analyzers are disabled; Java JAR/POM and archive
analysis remain enabled. NVD does not provide equivalent coverage to OSS Index.

## Latest audit: 2026-12-22, Dependency-Check 13.1.0

`./gradlew dependencyCheckAggregate --no-parallel` ran after `com.google.re2j:re2j` 1.9
and its annotation library `org.jspecify:jspecify` 1.0.1 became runtime dependencies of
`mojentic-core`. It scanned 319 dependencies and passed, with no unsuppressed finding and
no change to the suppressions.

## Review of the suppressed findings: 2026-12-14, Dependency-Check 13.1.0

`./gradlew dependencyCheckAggregate --no-parallel` refreshed its NVD data,
scanned 318 dependencies and **failed** the CVSS 7.0 threshold. Unsuppressed
findings:

| Artifact | Classpath | CVEs |
|---|---|---|
| Dokka 2.3.1 jars | Dokka tooling | CVE-2026-53914 |
| Android lint `kotlin-compiler` 32.5.3 (shaded jline 3.24.1) | `androidLintTool` | CVE-2026-56740, CVE-2026-56741, CVE-2023-50572 |
| Android lint `kotlin-compiler` 32.5.3 (shaded protobuf 2.6.1) | Android lint and Dokka tooling | CVE-2024-7254, CVE-2022-3171, CVE-2021-22569 |
| Android lint `protos` 32.5.3 | `androidLintTool` | CVE-2008-0986 |
| `kotlin-logging-android` 8.0.7 | Library Android classpaths | CVE-2012-2055 |

Stacey reviewed these findings on 2026-12-14. None has an upstream fix: every
tool above is at its newest stable release. The suppression file now matches the
versions in the table, and every entry expires on 2027-03-14. The audit then
passed, with 313 dependencies scanned and no unsuppressed finding. The review
also removed the unused OpenTelemetry entry and narrowed two Kotlin entries to
the artifacts that the audit matches.

## Correction and scope (2026-10-23, Dependency-Check 13.0.0)

Reviewed trunk `596af352031ccd670a952677e659fa56a0d89b51` and preserved work
`418c0b3be9a39409b8a13ee0d166e82e6db899e7`
(`wi_5357230d1037c6d271c7d9a5`). Local and remote main matched the trunk commit
before editing. Only bounded native configuration was recovered. The preserved
`tools/NvdFeedCache.java`, `tests/audit/NvdFeedCacheTest.java`, feed preparation,
marker handling, inventory task and gate wiring were not adopted.

Library behavior, dependencies and public APIs are unchanged. Aggregate scanning
retains the six JVM/Android library modules and root build-tool configurations,
with no configuration allowlist or new exclusions. Transitives remain included;
test groups are explicitly included. Existing demonstration-project exclusions
are unchanged. The CVSS failure threshold is still 7.0 and scanner errors fail
the task. Suppressions were not edited; their SHA-256 remains
`7cee0a8efe513e2b45d3d01e723c4c93355b7e6e9c020e0a8f9adfae59106db1`.

## Verification

On 2026-10-23, on the trunk commit above plus this uncommitted correction:

```text
./gradlew ktlintCheck detekt build allTests apiCheck dokkaGenerate
exit 0 — BUILD SUCCESSFUL in 29s
422 actionable tasks: 256 executed, 166 from cache
```

All six required native gates passed. Gradle reported deprecated features
that will be incompatible with Gradle 10; this correction does not resolve them.
No application or repository boundary changed, so no new executable contract set
or counterpart verification is required by this configuration correction.

The standard audit was run exactly once:

```text
./gradlew dependencyCheckAggregate --no-parallel
exit 1 — BUILD FAILED in 1m 30s
Execution failed for task ':dependencyCheckAggregate'.
Analysis failed.
```

Dependency-Check's download of
`https://nvd.nist.gov/feeds/json/cve/2.0/nvdcve-2.0-modified.json.gz`
failed with `Premature end of Content-Length delimited message body
(expected: 12137484; received: 424443)`. It then warned:

```text
Unable to update 1 or more Cached Web DataSource, using local data instead. Results may not include recent vulnerabilities.
```

The report directory contains no new HTML or JSON vulnerability report. A fresh
audit is **unavailable, not passed or clean**. This run does not establish that
dependencies are free of known vulnerabilities. No retry, alternate scanner,
custom feed recovery or stale-data success claim was used. The security workflow
uses the same native configuration with its ordinary database cache and report
upload; hosted CI was not run as part of this task.
