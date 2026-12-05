package io.radon.http;

import java.nio.charset.StandardCharsets;
import java.util.Map;

public final class UserService implements HttpService {

    @Override
    public HttpResponse handle(HttpRequest request) {

        if (request.method().equals("GET")
                && request.target().equals("/users")) {

            byte[] body = """
                    {"users":["John","Alice"]}
                    """.getBytes(StandardCharsets.UTF_8);

            return new HttpResponse(
                    200,
                    Map.of("Content-Type", "application/json"),
                    body
            );
        }

        return new HttpResponse(
                404,
                Map.of("Content-Type", "text/plain"),
                "Not Found".getBytes(StandardCharsets.UTF_8)
        );
    }
}