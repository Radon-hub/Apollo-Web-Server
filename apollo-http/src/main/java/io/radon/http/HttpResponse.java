package io.radon.http;

import java.util.Map;

public record HttpResponse(
        int status,
        Map<String, String> headers,
        byte[] body
) {}
