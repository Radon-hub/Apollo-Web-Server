package io.radon.http.parser;

import java.time.Duration;
import java.util.Objects;

/**
 * Settings of the HTTP/1.1 connection handler.
 *
 * @param limits                  request parsing limits
 * @param headerReadTimeout       maximum time from the first byte of a request head to its end
 *                                (slowloris defense); {@link Duration#ZERO} disables it
 * @param maxRequestsPerConnection close the connection after this many requests
 */
public record Http1Config(HttpLimits limits, Duration headerReadTimeout, int maxRequestsPerConnection) {

    public static final Http1Config DEFAULT = new Http1Config(HttpLimits.DEFAULT, Duration.ofSeconds(10), 10_000);

    public Http1Config {
        Objects.requireNonNull(limits, "limits");
        Objects.requireNonNull(headerReadTimeout, "headerReadTimeout");
        if (headerReadTimeout.isNegative()) {
            throw new IllegalArgumentException("headerReadTimeout must not be negative");
        }
        if (maxRequestsPerConnection < 1) {
            throw new IllegalArgumentException("maxRequestsPerConnection must be at least 1");
        }
    }
}