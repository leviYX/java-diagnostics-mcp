# Verification — 2026-11-30

Environment: macOS arm64, Microsoft OpenJDK 21.0.8, Maven Wrapper 3.9.16, official MCP Java SDK 2.2.0, Reactor 3.9.0, async-profiler 4.6.

## Build and tests

`JAVA_HOME=$(/usr/libexec/java_home -v 21) ./mvnw -B clean verify`

BUILD SUCCESS. JUnit: 9 tests, 0 failures, 0 errors, 0 skipped. Includes real independent JVM capture, unrelated JFR recording preservation, automatic completion, explicit stop, immediate close during start, global concurrency, output path validation, command timeout/output draining and resource inline size limit.

## Actual MCP stdio integration

`python3 -u scripts/smoke.py --async-profiler`

- JFR profile: 4910 events analyzed.
- async-profiler CPU: 796 events analyzed; HTML produced.
- async-profiler wall: 757 events analyzed; wall samples kept separate from CPU; HTML produced.
- async-profiler alloc: 755 events analyzed; positive allocation byte aggregate; HTML produced.
- Passed initialization, tool discovery, resource template discovery, process discovery, JVM info, invalid-input handling, artifact/resource reads, explicit stop and EOF cleanup.
- Passed SIGKILL test: async-profiler native timeout stopped profiling and produced JFR after the MCP process was killed.

## Installer and static checks

`./scripts/install-async-profiler.sh` passed against SHA-256 verified local cached upstream archive and converter; version output: Async-profiler 4.6. The original assets were downloaded successfully; a later network re-download hit an HTTP/2 transport error, so the installer now uses HTTP/1.1 and verified archive caching.

`sh -n scripts/run.sh scripts/install-async-profiler.sh`, Python compilation and `git diff --check` passed.

## Review and limits

Self-review covered argv execution, PID start-time identity, JFR names, per-task synchronization, native duration/timeout, bounded artifacts and metric units. Independent reviewer could not receive its task payload due to gateway message omission and did not complete a review.

Only macOS arm64 / JDK 21 was exercised. Linux installation selection is implemented but not executed here. Limits and external async-profiler session ownership caveats are documented in README. The server does not configure any MCP client automatically.
