package io.radon.http;


import java.nio.charset.StandardCharsets;
import java.util.Map;

public final class HelloService implements HttpService {

    @Override
    public HttpResponse handle(HttpRequest request) {

        if (request.method().equals("GET")
                && request.target().equals("/hello")) {

            return new HttpResponse(
                    200,
                    Map.of("Content-Type", "text/plain; charset=utf-8"),
                    "Hello from Apollo!"
                            .getBytes(StandardCharsets.UTF_8)
            );
        }

        return new HttpResponse(
                404,
                Map.of("Content-Type", "text/plain; charset=utf-8"),
                "Not Found".getBytes(StandardCharsets.UTF_8)
        );
    }
}
