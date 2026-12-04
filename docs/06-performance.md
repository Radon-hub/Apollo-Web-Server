# 06. Performance

Targets: **high throughput** (requests per second per core) and **low latency** (especially
the tail: p99 and p99.9). Every optimization must be justified by a measurement.

## Hot-path rules

The hot path is: read bytes, parse, route, handle, encode, write.

1. **No allocation per request in steady state.** Reuse buffers, parser state, and exchange objects.
2. **Parse in place.** Headers and paths are views (offset and length) into the read buffer;
   materialize a `String` only when the application asks for it.
3. **Known headers are interned.** Common header names are matched by length and first bytes,
   not by building strings.
4. **Avoid boxing, streams, and capturing lambdas** in per-request code.
5. **Batch syscalls.** Gathering writes, one flush per loop pass per connection.
6. **Zero-copy files.** `transferTo` for static content.
7. **Cache what is constant per second.** The `Date` header bytes, for example.
8. **Keep data local.** A connection and its buffers stay on one loop, so they stay hot in one core's cache.
9. **No locks on the hot path.** Cross-thread communication goes through the task queue only.
10. **Never block a loop.** Enforced by the loop-pass warning (see 03-network-core.md).

## What we measure

| Metric | Why |
|---|---|
| Requests per second | Throughput, at saturation |
| Latency p50, p99, p99.9, max | Tail latency matters more than the mean |
| CPU per request | Efficiency, not just speed |
| Allocation rate (bytes per request) | Should approach zero in steady state |
| GC pause and frequency | Latency spikes |
| Memory per connection | Capacity at 10k, 100k connections |
| Connection setup rate | Matters for short-lived connections and TLS |

## Benchmark scenarios

| Scenario | Purpose |
|---|---|
| Plaintext hello world, keep-alive | Pure framework overhead |
| Plaintext with pipelining | Parser and write batching efficiency |
| JSON response (small) | Typical API response |
| Static file (small and large) | Zero-copy path |
| Many idle connections (10k to 100k) | Memory per connection, timer wheel cost |
| Slow clients mixed with fast ones | Backpressure and fairness |
| TLS 1.3 keep-alive and new handshakes | Cost of encryption |
| Blocking handler (simulated 50 ms wait) | Virtual thread mode behavior |

## Method

- **Microbenchmarks**: JMH for parser, router, timer wheel, and buffer pool.
- **Load tests**: an external load generator (for example wrk, oha, or k6) on a separate
  machine or isolated cores; fixed duration, warm-up discarded, multiple runs.
- **Profiling**: async-profiler for CPU and allocation flame graphs; JFR for GC and lock analysis.
- **Comparison baselines**: the same scenarios against Netty-based and Tomcat-based servers
  on identical hardware and JVM settings. We publish setup, flags, and raw results.
- **Regression guard**: a small benchmark suite runs in CI, and large regressions fail the build.

## Proposed targets (to be confirmed after the first baseline)

| Target | Proposal |
|---|---|
| Plaintext throughput | Within 10% of a tuned Netty baseline by the end of Phase 4 |
| p99 latency at 70% load | Not worse than the Netty baseline |
| Allocation per request (plaintext) | Near zero, verified by allocation profiling |
| Memory per idle connection | Documented and tracked; budget set after the first measurement |

These are proposals, not promises. We set the real numbers once we have measured our own
baseline and the comparison servers on the actual test hardware.

## JVM and runtime notes

- Baseline Java 21 (virtual threads available); test on the newest LTS as well.
- Recommended GC for latency: ZGC or Shenandoah; we measure G1 as well and document results.
- Run loops on platform threads; consider CPU pinning as an optional tuning step.
- Keep object layouts simple (small, flat, final classes) so the JIT can optimize them.
