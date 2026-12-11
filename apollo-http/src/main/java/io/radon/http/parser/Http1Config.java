package io.radon.http.parser;

import java.time.Duration;
import java.util.Objects;

/**
 * Settings of the HTTP/1.1 connection handler.
 *
 * @param limits                   request parsing limits, including the largest accepted body
 * @param headerReadTimeout        maximum time from the first byte of a request head to its end
 *                                 (slowloris defense); {@link Duration#ZERO} disables it
 * @param bodyReadTimeout          maximum time from the end of the head until the whole body has arrived. It is
 *                                 a total deadline, not an inactivity timer: a client sending one byte every few
 *                                 seconds would never trip an inactivity timer. Raise it together with the body
 *                                 limit for large uploads. {@link Duration#ZERO} disables it
 * @param maxRequestsPerConnection close the connection after this many requests
 */
public record Http1Config(
        HttpLimits limits, Duration headerReadTimeout, Duration bodyReadTimeout, int maxRequestsPerConnection) {

    public static final Http1Config DEFAULT =
            new Http1Config(HttpLimits.DEFAULT, Duration.ofSeconds(10), Duration.ofSeconds(30), 10_000);

    public Http1Config {
        Objects.requireNonNull(limits, "limits");
        Objects.requireNonNull(headerReadTimeout, "headerReadTimeout");
        Objects.requireNonNull(bodyReadTimeout, "bodyReadTimeout");
        if (headerReadTimeout.isNegative() || bodyReadTimeout.isNegative()) {
            throw new IllegalArgumentException("timeouts must not be negative");
        }
        if (maxRequestsPerConnection < 1) {
            throw new IllegalArgumentException("maxRequestsPerConnection must be at least 1");
        }
    }
}
