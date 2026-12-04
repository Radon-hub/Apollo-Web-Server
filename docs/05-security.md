# 05. Security

Security is a design constraint, not a later feature. Defaults must be safe; making Apollo
less strict is always an explicit, visible configuration choice.

## Threat model

| Threat | Example | Primary defense |
|---|---|---|
| Resource exhaustion | Connection floods, huge headers or bodies | Connection caps, size limits, global memory budget |
| Slow-client attacks | Slowloris, slow body, slow reads | Timeouts, minimum data rate, write-stall detection |
| Request smuggling | Conflicting `Content-Length` and `Transfer-Encoding` | Strict parser that rejects ambiguity |
| Header and response injection | CR or LF inside header values | Reject invalid characters on input and output |
| Path attacks | `../` traversal, encoded slashes, null bytes | Normalize once, reject escapes, never trust raw paths |
| TLS weaknesses | Old protocols, weak ciphers | TLS 1.2+ only, modern suites, ALPN |
| HTTP/2 abuse | Rapid reset, continuation flood, settings flood | Per-connection stream, frame, and rate limits |
| Information leakage | Stack traces, version banners | Generic errors, `Server` header off by default |

Out of scope: application-level vulnerabilities (SQL injection, XSS, authorization bugs).
Apollo provides safe plumbing; applications remain responsible for their own logic.

## Default limits (draft values, all configurable)

| Limit | Default |
|---|---|
| Max request line length | 8 KB |
| Max total header size | 16 KB |
| Max header count | 100 |
| Max request body size | 1 MB (raised explicitly per route) |
| Header read timeout | 10 s |
| Body read inactivity timeout | 30 s |
| Idle keep-alive timeout | 60 s |
| Write stall timeout | 30 s |
| TLS handshake timeout | 10 s |
| Max connections (global) | 10,000 |
| Max connections per IP | 256 |
| Max requests per connection | 10,000 |
| HTTP/2 max concurrent streams | 100 |

## Parser strictness rules

1. Only `\r\n` line endings are accepted.
2. Reject requests that contain both `Content-Length` and `Transfer-Encoding`, or duplicate
   conflicting `Content-Length` values.
3. Reject header names with spaces before the colon and header values with control characters.
4. Reject obsolete line folding.
5. Validate the `Host` header and request target form; reject malformed absolute-form and
   authority-form targets.
6. Normalize paths exactly once, in one place, before routing.
7. Cap chunk sizes and total decoded size to defeat decompression and chunk bombs.

## Secure response defaults

- No `Server` version banner unless enabled.
- Error bodies never include stack traces, file paths, or class names.
- Optional security header filter (`X-Content-Type-Options`, `Strict-Transport-Security`,
  `Content-Security-Policy` hooks) available as a ready-made filter.

## Process and supply-chain hygiene

- Zero runtime dependencies in the core: nothing to patch except Apollo itself.
- Fuzz testing of the HTTP parser and HTTP/2 frame codec from the first milestone (a
  Jazzer-style harness in `apollo-testkit`).
- Dependency and static analysis checks in CI.
- A `SECURITY.md` with a private reporting channel before any public release.
- Reproducible builds and signed releases as a release-readiness item.

## Security test plan

| Test type | Covers |
|---|---|
| Unit tests | Every parser rule above, with accept and reject cases |
| Fuzzing | Parser, chunked decoder, HPACK, frame codec |
| Abuse simulation | Slowloris, connection floods, oversized inputs, rapid reset |
| Leak tests | Buffers and connections released on every error path |
| Interop checks | Behavior against well-known HTTP test suites and clients |
