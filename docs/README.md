# Apollo

**Apollo is an embeddable, high-performance HTTP server library for the JVM.**

Think of it as the part of Tomcat or Netty that listens on a port and speaks HTTP, but
built to be dropped into *any* application: a plain `main()` method, Spring Boot MVC,
Spring WebFlux, or another framework.

Apollo is a learning project and a real project at the same time. We build it step by
step, and every step must leave a working, tested, benchmarked server behind.

## Goals

| Goal | What it means for Apollo |
|---|---|
| Fast | Steady-state request handling allocates almost nothing; parse in place; reuse buffers |
| High throughput | Few threads, many connections: event loops, not thread-per-connection |
| Low latency | Never block an event loop; track p99 and p99.9, not just averages |
| Secure by default | Strict parsing, hard limits, timeouts, and safe TLS defaults are on from day one |
| Embeddable | A small public API, no framework required, optional adapters (Servlet, reactive, Spring Boot) |
| Understandable | Small modules, clear ownership rules, every decision written down |

## Non-goals (for now)

- Being a full Jakarta EE application server (no JSP, no EJB, no deployment of WAR files)
- Being a framework: Apollo serves HTTP, it does not do dependency injection or MVC
- Supporting HTTP/3 (QUIC); we revisit after HTTP/2 is solid
- Supporting Java versions older than our baseline (see ADR-001)

## Design principles

1. **One connection, one event loop, for its whole life.** No locks on the hot path.
2. **The event loop never blocks.** Slow work moves off the loop.
3. **The core knows nothing about HTTP.** Layers depend downward only.
4. **Zero runtime dependencies in the core.** JDK only. Adapters bring their own.
5. **Limits and timeouts are not optional.** Defaults are safe; loosening is explicit.
6. **Measure before and after.** No performance claim without a benchmark.

## Documents

| # | Document | Purpose |
|---|---|---|
| 01 | [Architecture overview](01-architecture-overview.md) | Layers, modules, request lifecycle |
| 02 | [Embedding and integration](02-embedding-and-integration.md) | Public API, Servlet adapter, Spring Boot starter |
| 03 | [Network core](03-network-core.md) | Acceptor, event loops, connections, buffers, timers |
| 04 | [Protocol and pipeline](04-protocol-and-pipeline.md) | HTTP/1.1, HTTP/2, TLS, handler pipeline |
| 05 | [Security](05-security.md) | Threat model, limits, hardening |
| 06 | [Performance](06-performance.md) | Hot-path rules, benchmark method, targets |
| 07 | [Roadmap](07-roadmap.md) | Build order, milestones, definition of done |
| 08 | [Decisions](08-decisions.md) | Architecture decision records (ADRs) |

## Status

Design phase. No code yet. Package name `io.apollo` is a placeholder until we pick a real one.
