# 07. Roadmap

We build Apollo in small phases. Each phase ends with something that runs, has tests, and
has been measured. We do not start a phase until the previous one meets its definition of done.

```mermaid
flowchart LR
    P0[0. Setup] --> P1[1. Event loop]
    P1 --> P2[2. HTTP/1.1]
    P2 --> P3[3. Pipeline and API]
    P3 --> P4[4. Hardening and perf]
    P4 --> P5[5. TLS]
    P5 --> P6[6. Servlet and Spring Boot]
    P6 --> P7[7. HTTP/2]
    P7 --> P8[8. Reactive and 1.0]
```

## Phases

### Phase 0: Project setup
- Maven multi-module skeleton (`apollo-core` first), JPMS `module-info`, Java 21 toolchain
- CI with build, tests, and static checks; code style and formatting rules
- Test harness and JMH module wired up
- **Done when**: an empty build passes in CI

### Phase 1: One event loop
- Acceptor, one event loop, connection object, echo server over non-blocking sockets
- Then: loop group, round-robin assignment, task queue with wake-up
- Then: buffer pool and timer wheel (idle timeout first)
- **Done when**: echo server handles 10k concurrent connections, tests cover close, reset, and timeout paths, and there are no buffer leaks

### Phase 2: HTTP/1.1
- Incremental parser, response encoder, keep-alive, chunked bodies
- Strictness rules from 05-security.md with accept and reject tests
- Parser fuzzing harness
- **Done when**: `curl` and a browser can talk to a hello-world Apollo, and fuzzing runs clean for an agreed duration

### Phase 3: Pipeline and public API
- `ApolloServer` builder, `Exchange`, filters, lightweight router
- Execution modes: inline and virtual thread
- Graceful shutdown
- **Done when**: the native API example in 02-embedding-and-integration.md runs as written

### Phase 4: Hardening and first performance pass
- All default limits and timeouts, backpressure watermarks, connection caps
- Abuse simulation tests (slowloris, floods, oversized input)
- First benchmark suite and baseline comparison against Netty and Tomcat
- **Done when**: results are published in the repo, and targets in 06-performance.md are confirmed or revised

### Phase 5: TLS
- `SSLEngine` integration, ALPN, certificate reload, handshake limits
- **Done when**: TLS benchmarks exist and handshake abuse tests pass

### Phase 6: Servlet adapter and Spring Boot starter
- Minimal Servlet implementation sufficient for Spring MVC, running on virtual threads
- `ApolloServletWebServerFactory`, property mapping, graceful shutdown, metrics
- **Done when**: a sample Spring Boot MVC app switches from Tomcat to Apollo by changing dependencies only, and its test suite passes

### Phase 7: HTTP/2
- Frame codec, streams, flow control, HPACK, abuse protections
- **Done when**: interop with major clients, fuzzing of the frame codec and HPACK, rapid-reset style tests pass

### Phase 8: Reactive adapter and 1.0 readiness
- WebFlux adapter and starter support
- Documentation, `SECURITY.md`, API freeze review, signed releases
- **Done when**: release checklist complete

## Definition of done (every phase)

1. Code reviewed against the design docs; docs updated if the design changed
2. Unit and integration tests pass; new error paths tested for leaks
3. Benchmarks run and recorded for anything on the hot path
4. Security rules for the phase have tests
5. Any new decision recorded in 08-decisions.md

## Working style

We build interactively: for each step we agree what we are building, write it, run it, and
look at the result before moving on. Explanations are brief and attached to decisions, not
separate tutorials.
