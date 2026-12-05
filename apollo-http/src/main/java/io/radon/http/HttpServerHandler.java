package io.radon.http;


import io.radon.core.ChannelHandler;
import io.radon.core.connection.CloseReason;
import io.radon.core.connection.Connection;
import io.radon.http.parser.HttpRequestParser;
import org.apache.http.HttpVersion;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;

public final class HttpServerHandler implements ChannelHandler {

    private final HttpService service;

    // State is per connection, never shared between clients.
    private final Map<Connection, RequestState> states =
            new IdentityHashMap<>();

    public HttpServerHandler(HttpService service) {
        this.service = Objects.requireNonNull(service);
    }

    @Override
    public void onOpen(Connection connection) {
        states.put(connection, new RequestState());
    }

    @Override
    public void onRead(Connection connection, ByteBuffer data) {
        RequestState state = states.get(connection);

        if (state == null) {
            connection.close(CloseReason.HANDLER_ERROR);
            return;
        }

        while (data.hasRemaining()) {

            // 1. Read HTTP headers.
            if (state.body == null) {
                HttpRequestParser.Result result =
                        state.parser.parse(data);

                if (result == HttpRequestParser.Result.NEED_MORE) {
                    return;
                }

                if (result == HttpRequestParser.Result.ERROR) {
                    writeError(connection, state.parser.errorStatus());
                    return;
                }

                // 2. Check body framing.
                if (state.parser.bodyKind() == BodyKind.CHUNKED) {
                    writeError(connection, 501);
                    return;
                }

                long contentLength = state.parser.contentLength();

                if (contentLength > Integer.MAX_VALUE) {
                    writeError(connection, 413);
                    return;
                }

                state.body = new byte[(int) contentLength];
                state.bodyPosition = 0;
            }

            // 3. Read the request body.
            int remaining = state.body.length - state.bodyPosition;
            int available = Math.min(remaining, data.remaining());

            if (available > 0) {
                data.get(
                        state.body,
                        state.bodyPosition,
                        available
                );

                state.bodyPosition += available;
            }

            // 4. Wait for more body bytes.
            if (state.bodyPosition < state.body.length) {
                return;
            }

            // 5. The complete request is ready.
            HttpRequest request = createRequest(state);

            // Reset before dispatch, so the next pipelined request
            // can be parsed independently.
            state.reset();

            // 6. Dispatch and write the response.
            dispatch(connection, request);

            // Continue: data may contain another pipelined request.
        }
    }

    private HttpRequest createRequest(RequestState state) {
        HttpRequestParser parser = state.parser;

        Map<String, List<String>> headers = new LinkedHashMap<>();

        for (int i = 0; i < parser.headerCount(); i++) {
            String name = parser.headerName(i)
                    .toLowerCase(Locale.ROOT);

            String value = parser.headerValue(i);

            headers.computeIfAbsent(
                    name,
                    ignored -> new ArrayList<>()
            ).add(value);
        }

        return new HttpRequest(
                parser.method(),
                parser.target(),
                parser.version(),
                headers,
                state.body
        );
    }

    private void dispatch(
            Connection connection,
            HttpRequest request
    ) {
        HttpResponse response;

        try {
            response = service.handle(request);

            if (response == null) {
                response = errorResponse(500);
            }

        } catch (RuntimeException e) {
            response = errorResponse(500);
        }

        connection.write(serialize(response, request.version()));
    }

    private void writeError(Connection connection, int status) {
        connection.write(serialize(
                errorResponse(status),
                HttpVersion.HTTP_1_1
        ));

        // The parser cannot safely continue after a malformed request.
        // This needs a close-after-write mechanism in Connection.
        connection.close(CloseReason.HANDLER_ERROR);
    }

    @Override
    public void onClose(Connection connection) {
        states.remove(connection);
    }

    private static final class RequestState {

        private final HttpRequestParser parser =
                new HttpRequestParser();

        private byte[] body;
        private int bodyPosition;

        void reset() {
            parser.reset();
            body = null;
            bodyPosition = 0;
        }
    }

    private static HttpResponse errorResponse(int status) {
        String message = switch (status) {
            case 400 -> "Bad Request";
            case 413 -> "Content Too Large";
            case 414 -> "URI Too Long";
            case 431 -> "Request Header Fields Too Large";
            case 501 -> "Not Implemented";
            case 505 -> "HTTP Version Not Supported";
            default -> "Internal Server Error";
        };

        return new HttpResponse(
                status,
                Map.of("Content-Type", "text/plain; charset=utf-8"),
                message.getBytes(StandardCharsets.UTF_8)
        );
    }

    private static ByteBuffer serialize(
            HttpResponse response,
            HttpVersion version
    ) {
        String httpVersion =
                version == HttpVersion.HTTP_1_0
                        ? "HTTP/1.0"
                        : "HTTP/1.1";

        byte[] body = response.body() == null
                ? new byte[0]
                : response.body();

        StringBuilder head = new StringBuilder();

        head.append(httpVersion)
                .append(' ')
                .append(response.status())
                .append(' ')
                .append(reason(response.status()))
                .append("\r\n");

        response.headers().forEach((name, value) -> {
            if (name.equalsIgnoreCase("content-length")
                    || name.equalsIgnoreCase("transfer-encoding")
                    || name.equalsIgnoreCase("connection")) {
                throw new IllegalArgumentException(
                        "HTTP framing headers are managed by the server"
                );
            }

            validateHeader(name, value);

            head.append(name)
                    .append(": ")
                    .append(value)
                    .append("\r\n");
        });

        head.append("Content-Length: ")
                .append(body.length)
                .append("\r\n");

        head.append("Connection: keep-alive\r\n");
        head.append("\r\n");

        byte[] headerBytes = head.toString()
                .getBytes(StandardCharsets.ISO_8859_1);

        ByteBuffer result = ByteBuffer.allocate(
                headerBytes.length + body.length
        );

        result.put(headerBytes);
        result.put(body);
        result.flip();

        return result;
    }

    private static void validateHeader(String name, String value) {
        if (name == null || name.isBlank()
                || value == null
                || name.indexOf('\r') >= 0
                || name.indexOf('\n') >= 0
                || value.indexOf('\r') >= 0
                || value.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("Invalid HTTP header");
        }
    }

    private static String reason(int status) {
        return switch (status) {
            case 200 -> "OK";
            case 201 -> "Created";
            case 204 -> "No Content";
            case 400 -> "Bad Request";
            case 404 -> "Not Found";
            case 413 -> "Content Too Large";
            case 414 -> "URI Too Long";
            case 431 -> "Request Header Fields Too Large";
            case 500 -> "Internal Server Error";
            case 501 -> "Not Implemented";
            case 505 -> "HTTP Version Not Supported";
            default -> "Unknown";
        };
    }
}

