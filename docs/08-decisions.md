# 08. Architecture decisions

Short records of decisions that shape Apollo. Each has a status. Change a decision by adding
a new record that supersedes the old one, not by silently editing history.

Statuses: **Proposed**, **Accepted**, **Superseded**.

---

## ADR-001: Language and Java baseline

**Status**: Proposed

**Context**: Apollo must be Java-based so it can be used inside the JVM ecosystem (Spring
Boot and others). We want virtual threads and modern APIs.

**Decision**: Write Apollo in Java. Baseline Java 21 (LTS); also run CI on the newest LTS.
Other JVM languages (Kotlin, Scala) are fine for *users* of Apollo, but the codebase stays Java
so that the public API and bytecode are simple and predictable.

**Consequences**: We can use virtual threads, records, sealed types, and pattern matching.
Users on older Java versions are not supported.

---

## ADR-002: Build our own event loop on JDK NIO, do not depend on Netty

**Status**: Proposed

**Context**: Apollo is meant to be an alternative to Netty and Tomcat, and building the
transport is the main learning goal. Depending on Netty would defeat both purposes.

**Decision**: Implement the transport on `java.nio` (`Selector`, `SocketChannel`) with zero
third-party runtime dependencies in `apollo-core`. A native transport may follow later.

**Consequences**: More code to write and test ourselves. Full control over buffers, threading,
and hot-path allocation. Netty remains our comparison baseline in benchmarks.

---

## ADR-003: Handler execution model

**Status**: Proposed

**Context**: Blocking code on an event loop destroys latency for every connection on that
loop. But forcing everyone to write non-blocking code makes Apollo hard to adopt, and the
Servlet API is blocking by contract.

**Decision**: Three execution modes per handler: `INLINE` (on the loop), `VIRTUAL` (virtual
thread, **default**), and `EXECUTOR` (user pool). Responses return to the owning loop via its
task queue.

**Consequences**: Safe by default, fast when opted in. The Servlet adapter works naturally on
virtual threads. We must watch for virtual thread pinning in synchronized blocks and native
calls, and document it.

---

## ADR-004: One connection belongs to one event loop for life

**Status**: Proposed

**Decision**: A connection is assigned to one loop at accept time and never migrates. Only
that loop touches connection state. Other threads communicate via the task queue.

**Consequences**: No locks on connection state, good cache locality, simple reasoning about
bugs. A very busy connection cannot be rebalanced; we mitigate with fair accept distribution.

---

## ADR-005: Modular library with adapters, not a container

**Status**: Proposed

**Context**: The requirement is that anyone can embed Apollo in an application like Tomcat
inside Spring Boot, or use it with any other framework.

**Decision**: Split into `apollo-core`, `apollo-http`, `apollo-server`, and separate adapter
modules (`apollo-servlet`, `apollo-reactive`, `apollo-spring-boot-starter`). Public API lives in
`apollo-server` and adapters; everything else is internal.

**Consequences**: Frameworks integrate through adapters without changing Apollo's core. We
must keep the native API small and stable.

---

## ADR-006: Secure by default

**Status**: Proposed

**Decision**: Strict parsing, hard size limits, timeouts, connection caps, and safe TLS
defaults are enabled by default. Relaxing any of them is explicit configuration.

**Consequences**: Some legitimate unusual clients may be rejected until configured. We prefer
that to silent exposure.

---

## ADR-007: Logging and metrics without dependencies

**Status**: Proposed

**Decision**: The core logs through `System.Logger` and exposes metrics through a small
`MetricsSink` SPI. Adapters bridge to SLF4J and Micrometer.

**Consequences**: Zero logging or metrics dependency in the core. Integrations are thin and optional.

---

## ADR-008: Memory management for buffers

**Status**: Proposed

**Decision**: Start with pooled direct `ByteBuffer` slabs per loop, with explicit release and
leak detection. Evaluate `MemorySegment` once benchmarks show whether it helps.

**Consequences**: Simple, well-understood starting point. Explicit ownership rules must be
enforced by tests.

---

## ADR-009: Strict request parsing, stricter than the RFC requires

**Status**: Proposed

**Context**: RFC 9112 lets servers be lenient in several places. Most real-world request-smuggling
and cache-poisoning attacks exploit exactly that leniency, especially when a proxy and a server
disagree about where a request ends.

**Decision**: Apollo rejects, with a 4xx and a closed connection, what the RFC allows it to tolerate:
- bare CR or LF line endings, and leading blank lines before the request line
- both Content-Length and Transfer-Encoding on one request, and conflicting or comma-listed Content-Lengths
- more than one Host or Transfer-Encoding header, and Transfer-Encoding on HTTP/1.0
- any Transfer-Encoding other than a lone `chunked` (a non-final or repeated chunked is 400, other codings 501)
- obsolete line folding, whitespace before the header colon, and control characters in header values
- userinfo (`user@`) in Host or absolute-form targets, fragments, non-ASCII bytes, and bad or NUL percent-encodings in the target

**Consequences**: A few odd but legitimate clients may be rejected. Loosening any rule must be a
deliberate, documented configuration change. Every rule has a test, and the tests are mutation-checked
(each rule was deliberately broken once to prove a test fails).

---

## Open decisions

- Final project package and group id (placeholder: `io.apollo`)
- Build tool (proposal: Maven, for the widest Spring Boot ecosystem fit)
- License (proposal: Apache 2.0)
- Minimum Servlet API version for the adapter