# 01. Architecture overview

## Layers

A request travels down through four layers; the response travels back up.
Cross-cutting services (config, metrics, logging, limits) are available to all layers.

```mermaid
flowchart TD
    C[Clients] --> N
    subgraph Apollo
        N[1. Network core<br/>acceptor, event loops, buffers, timers]
        P[2. Protocol layer<br/>TLS, HTTP/1.1, HTTP/2 codecs]
        H[3. Handler pipeline<br/>security filters, router, middleware]
        A[4. Application layer<br/>user handlers, adapters]
        N --> P --> H --> A
        X[Cross-cutting: config, metrics, logging, limits]
    end
```

| Layer | Owns | Must not know about |
|---|---|---|
| Network core | Sockets, threads, buffers, timers, backpressure | HTTP, TLS, routing |
| Protocol layer | Bytes to and from HTTP messages, TLS | Routing, application code |
| Handler pipeline | Ordering of filters, routing, error mapping | Sockets, wire format |
| Application layer | Business logic, framework adapters | Anything below the `Exchange` API |

## Modules

Dependencies point downward only. The core has no runtime dependencies (JDK only).

```mermaid
flowchart BT
    core[apollo-core<br/>transport, buffers, timers]
    http[apollo-http<br/>HTTP/1.1, HTTP/2, TLS]
    server[apollo-server<br/>public API, pipeline, router]
    servlet[apollo-servlet<br/>Jakarta Servlet adapter]
    reactive[apollo-reactive<br/>Reactive Streams adapter]
    boot[apollo-spring-boot-starter]
    http --> core
    server --> http
    servlet --> server
    reactive --> server
    boot --> servlet
    boot --> reactive
```

| Module | Purpose | Depends on |
|---|---|---|
| `apollo-core` | Event loops, connection state machine, buffer pool, timer wheel | JDK |
| `apollo-http` | HTTP/1.1 parser and encoder, later HTTP/2 and TLS handling | core |
| `apollo-server` | `ApolloServer` builder, `Exchange`, pipeline, lightweight router | http |
| `apollo-servlet` | Lets Servlet-based apps (Spring MVC) run on Apollo | server, Jakarta Servlet API |
| `apollo-reactive` | Lets reactive apps (Spring WebFlux) run on Apollo | server, Reactive Streams |
| `apollo-spring-boot-starter` | Auto-configuration replacing Tomcat or Netty in Spring Boot | servlet, reactive |
| `apollo-testkit` | Test client, fake clock, fuzz inputs | core, http |
| `apollo-benchmarks` | JMH and load-test harnesses | all |

## Request lifecycle

```mermaid
sequenceDiagram
    participant Cl as Client
    participant Ac as Acceptor
    participant EL as Event loop
    participant Pr as Protocol (TLS + HTTP)
    participant Pi as Pipeline
    participant Hd as Handler

    Cl->>Ac: TCP connect
    Ac->>EL: register connection (round-robin)
    Cl->>EL: bytes arrive (readiness event)
    EL->>Pr: decrypt and parse in place
    Pr->>Pi: Exchange (request view)
    Pi->>Hd: filters then handler
    Note over Hd: inline on loop, or on a virtual thread
    Hd-->>Pi: response
    Pi-->>Pr: encode headers and body
    Pr-->>EL: write buffers
    EL-->>Cl: bytes out (with backpressure)
```

## Threading model in one paragraph

One acceptor hands connections to `N` event loops (default: one per CPU core). Each
connection belongs to exactly one loop for its whole life, so connection state needs no
locks. Handlers run in one of three modes (see ADR-003): **inline** on the loop
(non-blocking code only), on a **virtual thread** (the safe default, blocking is fine), or
on a configured **executor**. Work that finishes on another thread returns to the owning
loop through its task queue before touching the connection.

## Glossary

- **Event loop**: a thread that repeatedly waits for socket readiness and processes it
- **Exchange**: Apollo's per-request object holding the request view and response writer
- **Backpressure**: slowing or pausing reads when the peer or a downstream is too slow
- **Slab**: a fixed-size block of memory handed out by the buffer pool
- **Timer wheel**: a data structure for cheap timeouts at very large connection counts
