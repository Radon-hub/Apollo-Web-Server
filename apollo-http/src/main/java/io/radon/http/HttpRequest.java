package io.radon.http;

import org.apache.http.HttpVersion;

import java.util.List;
import java.util.Map;

public record HttpRequest(
        String method,
        String target,
        HttpVersion version,
        Map<String, List<String>> headers,
        byte[] body
) {}
