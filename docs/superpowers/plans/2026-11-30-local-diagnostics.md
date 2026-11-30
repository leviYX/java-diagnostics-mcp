# Local Java Diagnostics Implementation Plan

**Goal:** Build and verify the approved local diagnostic MCP server.
**Architecture:** stdio MCP adapter → capture service → bounded process runner / JFR analyzer / local artifact store.
**Tech Stack:** Java 21, Maven Wrapper, MCP Java SDK 2.2.0, JUnit 5.

## Task 1: Build and executable contracts
- [x] Create pom.xml, Maven Wrapper and .gitignore.
- [x] Write DiagnosticsTest covering rejected input, real JFR aggregation, capture lifecycle and artifact boundaries; run tests to observe missing implementation.

## Task 2: Core diagnostics
- [x] Implement CommandRunner.java: argv execution, bounded output, timeout, no shell.
- [x] Implement JfrAnalyzer.java: streaming events, bounded top stacks and event types, metric units and truncation metadata.
- [x] Implement Diagnostics.java: target identity, owned recording names, async lifecycle and state locking, quota checks, resource validation.
- [x] Run ./mvnw test; inspect actual JFR recordings and failures.

## Task 3: MCP transport
- [x] Implement Main.java using official synchronous stdio server, strict tool input extraction and error responses.
- [x] Add MCP resources limited to known task artifacts; never accept arbitrary filesystem paths.
- [x] Add scripts/smoke.py with JSON-RPC initialization, tool listing, JVM discovery, real capture/status/stop/analysis and resource checks.

## Task 4: Delivery
- [x] Add examples/DiagnosticWorkload.java, scripts/run.sh, scripts/install-async-profiler.sh, README.md and client config.
- [x] Run ./mvnw clean verify using JDK 21.
- [x] Run scripts/smoke.py with a separate workload JVM for JFR and actual async-profiler modes.
- [x] Record verified versions, platform limits, commands and output summary; commit implementation locally.
