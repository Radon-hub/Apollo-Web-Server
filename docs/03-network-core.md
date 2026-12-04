# 03. Network core

Module: `apollo-core`. JDK only. Knows nothing about HTTP.

```mermaid
flowchart TD
    L[ServerSocketChannel] --> AC[Acceptor]
    AC --> G[EventLoopGroup]
    G --> E1[EventLoop 1]
    G --> E2[EventLoop 2]
    G --> EN[EventLoop N]
    subgraph Loop[Inside one event loop]
        S[Selector] --- CT[Connection table]
        TQ[Task queue] --- TW[Timer wheel]
        BP[Buffer pool]
    end
    E1 -.-> Loop
```

## Components

### Acceptor

- Owns the listening socket(s); accepts connections and assigns each to an event loop.
- Starts with round-robin assignment; later strategies: least connections.
- Enforces the global connection cap and a per-IP cap *before* any allocation for the connection.
- Sets socket options: `TCP_NODELAY` on, configurable backlog, `SO_REUSEPORT` where available.

### EventLoopGroup and EventLoop

- Default size: one loop per CPU core. Each loop is one platform thread, named `apollo-loop-N`.
- Each pass of the loop, in this order: (1) select ready channels, (2) read, (3) dispatch to
  the protocol layer, (4) flush pending writes, (5) run queued tasks, (6) advance timers.
- A loop pass has a time budget; if a pass exceeds it we log a "loop blocked" warning with
  a stack trace. This is the main tool for finding code that blocks the loop.
- Uses the JDK `Selector`, which is epoll on Linux, kqueue on macOS, IOCP-based on Windows.
  A native transport (epoll or io_uring through the Foreign Function API) is a later,
  optional module, only if benchmarks justify it.

### Connection state machine

```mermaid
stateDiagram-v2
    [*] --> Accepted
    Accepted --> Handshaking: TLS enabled
    Accepted --> Active: plaintext
    Handshaking --> Active: handshake ok
    Handshaking --> Closed: failed or timeout
    Active --> Closing: close requested or protocol error
    Active --> Closed: peer reset
    Closing --> Closed: flushed or timeout
    Closed --> [*]
```

A connection object holds: its channel, read and write buffers, state, protocol handler
reference, last-activity time, and its owning loop. **Only the owning loop reads or writes
this object.** Other threads submit tasks to the loop instead.

### Task queue (cross-thread hand-off)

- A multi-producer, single-consumer queue per loop.
- Anything finishing on another thread (a virtual thread, a database callback) schedules a
  task: "write this response to connection X".
- Wake-up: submitting a task from outside the loop wakes the selector.

### Buffer pool

- Per-loop pool of fixed-size direct `ByteBuffer` slabs (starting size 16 KB, configurable).
- Ownership rule: whoever holds a buffer must release it exactly once; leak detection runs in
  tests and can be enabled in production at low sampling.
- Large bodies use chained slabs or spill to disk; they are never one giant allocation.
- Per-loop pools mean no cross-thread contention. Buffers return to the pool of the loop that
  issued them.

### Timer wheel

- Hashed timing wheel with 100 ms ticks (draft): scheduling and cancelling are O(1).
- Timers: idle connection, header-read, body-read, write stall, TLS handshake.
- One wheel per loop, driven by that loop's pass; no extra timer thread.

## Backpressure

Backpressure keeps one slow peer from consuming all memory.

| Direction | Rule |
|---|---|
| Outbound | If a connection's pending write bytes exceed the **high watermark**, mark it unwritable; protocol and handlers must stop producing until it drops below the **low watermark** |
| Inbound | If the application cannot consume fast enough, stop registering read interest for that connection; TCP flow control then slows the sender |
| Global | A global in-flight byte budget; when exceeded, new connections are refused with a fast close |

Defaults (draft, to be tuned by benchmarks): high watermark 64 KB, low watermark 32 KB.

## Graceful shutdown

1. Close the listening socket (stop accepting).
2. Mark loops as draining: finish in-flight exchanges, send `Connection: close` on responses.
3. Close idle connections immediately; wait for busy ones up to the timeout.
4. Force-close the rest, release all buffers, stop loops, and verify nothing leaked.

## Observability hooks

Each loop exposes counters and gauges through the metrics SPI: connections open, accepted,
closed by reason, bytes in and out, loop pass duration histogram, task queue depth, buffer
pool in-use and misses, timeouts fired by type.

## Open questions

- Platform threads vs virtual threads for the loops themselves (current answer: platform
  threads, since loops must never be descheduled unpredictably; revisit with measurements)
- Whether to use `MemorySegment` (Foreign Memory API) instead of `ByteBuffer` for slabs
- Optimal default slab size and loop count under TLS load
