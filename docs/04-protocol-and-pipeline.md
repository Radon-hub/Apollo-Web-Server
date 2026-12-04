# 04. Protocol and pipeline

Modules: `apollo-http` (wire formats, TLS) and `apollo-server` (pipeline, router).

## Protocol layer

The protocol layer turns bytes into HTTP messages and back. It sits directly on top of the
network core and is driven by the connection's event loop.

```mermaid
flowchart LR
    B[Bytes from core] --> T[TLS engine]
    T --> D{Protocol}
    D -->|HTTP/1.1| H1[HTTP/1.1 codec]
    D -->|h2 via ALPN| H2[HTTP/2 codec]
    H1 --> X[Exchange]
    H2 --> X
```

### HTTP/1.1 codec (first milestone)

- **Incremental, in-place parser**: a state machine over the read buffer; it can stop
  mid-header and resume when more bytes arrive. No per-request `String` for known headers.
- **Strict by default**: rejects malformed request lines, bare LF line endings, obsolete
  header folding, invalid header characters, and conflicting `Content-Length` / `Transfer-Encoding`.
- **Features**: keep-alive, pipelining (responses in request order), chunked request and
  response bodies, `Expect: 100-continue`, `HEAD`, connection upgrade hooks.
- **Encoder**: precomputed status lines, cached `Date` header refreshed once per second,
  gathering writes (headers and body in one syscall where possible).
- **Static content**: `FileChannel.transferTo` for zero-copy file responses, with range
  request support and conditional requests (`ETag`, `If-Modified-Since`).

### TLS

- Built on the JDK `SSLEngine`, driven by the loop (non-blocking handshake).
- Defaults: TLS 1.2 minimum, TLS 1.3 preferred, modern cipher suites only, ALPN enabled.
- Certificate reload without restart through the `TlsConfigProvider` SPI.
- Handshake timeout and handshake rate limit to blunt handshake-flood attacks.

### HTTP/2 (later milestone)

- Frame codec, stream state machine, flow control windows, and HPACK header compression.
- Hardened against known abuse patterns: rapid reset, continuation floods, settings floods,
  and excessive stream creation (see 05-security.md).
- Streams multiplex over one connection and one event loop, so stream state needs no locks.

## Handler pipeline

After the protocol layer produces an `Exchange`, it passes through an ordered chain.

```mermaid
flowchart LR
    X[Exchange] --> F1[Security filter<br/>limits, headers]
    F1 --> F2[Access log]
    F2 --> F3[User filters]
    F3 --> R[Router]
    R --> H[Handler]
    H --> E[Error mapper]
```

| Stage | Responsibility |
|---|---|
| Security filter | Host and path validation, request size checks, security response headers |
| Access log | Timing and status recorded without allocating on the hot path |
| User filters | Application-supplied cross-cutting behavior (auth, CORS, compression) |
| Router | Maps method and path to a handler; static routes first, then parameterized |
| Handler | Application code |
| Error mapper | Turns exceptions and protocol errors into safe, consistent error responses |

### Router design

- Radix tree for path matching: lookup cost depends on path length, not route count.
- Path parameters (`/users/{id}`) extracted lazily as views into the request buffer.
- The router is deliberately minimal. Frameworks bring their own routing through adapters.

### Execution modes

Each handler runs in exactly one mode (ADR-003):

| Mode | Runs on | Use when |
|---|---|---|
| `INLINE` | The event loop | Handler is non-blocking and very fast (cached data, tiny computations) |
| `VIRTUAL` (default) | A virtual thread | Handler may block (JDBC, files, remote calls) |
| `EXECUTOR` | A user-provided pool | CPU-heavy work that should be isolated and bounded |

When a handler finishes off-loop, the response is handed back to the owning loop through
its task queue before any bytes are written.

### Error handling rules

- Protocol errors (bad syntax, limits exceeded) produce the correct 4xx status and close
  the connection when the stream state is no longer trustworthy.
- Handler exceptions produce a generic 500 with no stack trace or internal detail in the body;
  full detail goes to logs only.
- Every error path releases its buffers; tests assert zero leaks after error injection.
