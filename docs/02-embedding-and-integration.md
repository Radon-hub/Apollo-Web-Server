# 02. Embedding and integration

Apollo is a **library**, not a container you deploy into. An application starts Apollo
the same way it would start Tomcat in embedded mode. This document defines how.

All code here is a **draft API sketch** to guide design; names will change.

## Three ways to use Apollo

| Style | For whom | Module(s) |
|---|---|---|
| Native API | Plain Java apps, microservices, tools | `apollo-server` |
| Servlet adapter | Spring MVC and any Servlet-based framework | `apollo-servlet` |
| Reactive adapter | Spring WebFlux and Reactive Streams frameworks | `apollo-reactive` |
| Spring Boot starter | Swap Tomcat or Netty for Apollo with a dependency change | `apollo-spring-boot-starter` |

## 1. Native API

```java
ApolloServer server = ApolloServer.builder()
    .port(8080)
    .eventLoops(Runtime.getRuntime().availableProcessors())
    .route(GET, "/hello", ex -> ex.respond(200).text("Hello from Apollo"))
    .build();

server.start();          // non-blocking: returns once the port is bound
// ...
server.shutdownGracefully(Duration.ofSeconds(10)); // stop accepting, drain, then close
```

Core types (draft):

```java
public interface Handler {
    void handle(Exchange exchange) throws Exception;
}

public interface Exchange {          // one request/response pair
    Request request();               // read-only view over parsed bytes
    ResponseWriter respond(int status);
    Executor loop();                 // the owning event loop, for hand-back
}
```

Rules of the API:

- The public API exposes **no internal buffers** and no event-loop types except `Executor`.
- A `Request` is a *view*: it is valid only until the handler returns, unless the handler
  copies what it needs. This is what allows parsing without allocation.
- Handlers declare their execution mode (inline, virtual thread, executor). The default is
  the safe one (virtual thread); see ADR-003.

## 2. Servlet adapter (Spring MVC and friends)

Spring MVC is built on the Jakarta Servlet API, so to run Spring MVC on Apollo we must
provide a Servlet container layer on top of the native server.

```mermaid
flowchart LR
    A[Apollo event loop] --> B[apollo-servlet]
    B --> C[Virtual thread per request]
    C --> D[DispatcherServlet and filters]
```

- Servlet code is blocking by contract (`InputStream`, `OutputStream`). The adapter runs
  each request on a **virtual thread**, so blocking is cheap and the event loop is never stalled.
- The adapter implements the *subset* of the Servlet spec that Spring MVC needs first:
  `ServletContext`, `HttpServletRequest`, `HttpServletResponse`, filters, async basics.
  Anything unsupported fails loudly at startup, not silently at runtime.
- Sessions, cookies, multipart, and `AsyncContext` are added in later milestones.

## 3. Reactive adapter (Spring WebFlux)

WebFlux needs an adapter from Apollo's exchange to Spring's `HttpHandler`, using Reactive
Streams. Here the non-blocking path matters: body chunks flow as `Publisher<ByteBuffer>`
with demand signals mapped to Apollo's backpressure (see 03-network-core.md).

## 4. Spring Boot starter

Spring Boot lets you choose the embedded web server by providing a server factory bean.
The starter registers factories that return Apollo-backed `WebServer` instances.

| Spring Boot concept | Apollo implementation |
|---|---|
| Servlet web server factory | `ApolloServletWebServerFactory` |
| Reactive web server factory | `ApolloReactiveWebServerFactory` |
| `WebServer.start()/stop()/getPort()` | Wraps `ApolloServer` lifecycle |
| Graceful shutdown | Maps to `shutdownGracefully` |
| `server.port`, `server.ssl.*`, `server.compression.*` | Mapped onto `ApolloServer.builder()` |
| Actuator metrics | Exposed through Apollo's metrics SPI |

Usage for an application should look like this:

```xml
<dependency>
  <groupId>spring-boot-starter-web</groupId>
  <exclusions><!-- exclude spring-boot-starter-tomcat --></exclusions>
</dependency>
<dependency>
  <groupId>io.apollo</groupId>
  <artifactId>apollo-spring-boot-starter</artifactId>
</dependency>
```

No other application code changes. This is the acceptance test for "everyone can use it."

## Extension points (SPI)

Stable interfaces that integrators implement, kept small on purpose:

| SPI | Purpose |
|---|---|
| `Handler` / `Filter` | Add behavior to the pipeline |
| `MetricsSink` | Export metrics to Micrometer, Prometheus, or logs |
| `AccessLogger` | Custom access log destination and format |
| `TlsConfigProvider` | Supply certificates and reload them without restart |
| `Executor` choice | Plug in a custom thread pool for blocking handlers |

## Lifecycle contract

1. `build()` validates configuration and fails fast on bad values.
2. `start()` binds ports, starts loops, and returns; the server is then ready.
3. `shutdownGracefully(timeout)`: stop accepting, let in-flight requests finish, close idle
   keep-alive connections, then force-close what remains after the timeout.
4. `close()` is idempotent and always safe.

## Compatibility promises

- Public API lives in `apollo-server` and adapters only; everything else is internal
  (enforced with JPMS `module-info` and package naming).
- Semantic versioning from 1.0. Before 1.0 we say clearly that the API may break.
- The core has zero third-party runtime dependencies, so Apollo never causes dependency conflicts.
