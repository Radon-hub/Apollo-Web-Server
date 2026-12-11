import io.radon.core.eventloop.EventLoopGroup;
import io.radon.http.parser.Http1ChannelHandler;
import io.radon.http.parser.Http1Config;
import io.radon.http.parser.HttpHandler;
import io.radon.http.parser.HttpLimits;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real sockets against a real server: what a client actually sees on the wire. */
@Timeout(120)
class Http1ChannelHandlerTest {

    private static final byte[] BIG = new byte[100 * 1024];

    private final List<String> seen = new CopyOnWriteArrayList<>();
    private EventLoopGroup group;

    @AfterEach
    void stop() {
        if (group != null) {
            group.shutdown();
        }
    }

    private static final Http1Config SMALL_BODIES = new Http1Config(
            new HttpLimits(8 * 1024, 16 * 1024, 100, 1_000), Duration.ofSeconds(10), Duration.ofSeconds(30), 100);

    private InetSocketAddress start() throws Exception {
        return start(Http1Config.DEFAULT);
    }

    // ---------------------------------------------------------------- client side

    private record Response(String statusLine, Map<String, String> headers, byte[] body) {
        int status() {
            return Integer.parseInt(statusLine.split(" ")[1]);
        }

        String bodyText() {
            return new String(body, StandardCharsets.ISO_8859_1);
        }
    }

    private static Socket connect(InetSocketAddress address) throws IOException {
        Socket socket = new Socket(address.getAddress(), address.getPort());
        socket.setSoTimeout(5_000);
        return socket;
    }

    private static void send(Socket socket, String text) throws IOException {
        socket.getOutputStream().write(text.getBytes(StandardCharsets.ISO_8859_1));
        socket.getOutputStream().flush();
    }

    private static String get(String path) {
        return "GET " + path + " HTTP/1.1\r\nHost: a\r\n\r\n";
    }

    private static Response read(InputStream in, boolean expectBody) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int matched = 0; // progress through \r\n\r\n
        while (matched < 4) {
            int b = in.read();
            if (b < 0) {
                throw new IOException("connection closed while reading a response head: " + head);
            }
            head.write(b);
            matched = (b == (matched % 2 == 0 ? '\r' : '\n')) ? matched + 1 : (b == '\r' ? 1 : 0);
        }
        String[] lines = head.toString(StandardCharsets.ISO_8859_1).split("\r\n");
        if (!lines[0].startsWith("HTTP/1.1 ")) { // stray bytes before a response mean the server mis-framed something
            throw new IOException("garbled response, unexpected bytes before the status line: " + head);
        }
        Map<String, String> headers = new HashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            headers.put(lines[i].substring(0, colon).toLowerCase(), lines[i].substring(colon + 1).trim());
        }
        byte[] body = new byte[0];
        if (expectBody && headers.containsKey("content-length")) {
            body = in.readNBytes(Integer.parseInt(headers.get("content-length")));
        }
        return new Response(lines[0], headers, body);
    }

    private static Response read(InputStream in) throws IOException {
        return read(in, true);
    }

    private static void assertClosedByServer(InputStream in) throws IOException {
        assertEquals(-1, in.read(), "server should have closed the connection");
    }

    // ------------------------------------------------------------------- basics

    @Test
    void answersAGetRequest() throws Exception {
        InetSocketAddress address = start();
        try (Socket socket = connect(address)) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            send(socket, get("/"));

            Response response = read(in);

            assertEquals("HTTP/1.1 200 OK", response.statusLine());
            assertEquals("hello\n", response.bodyText());
            assertEquals("6", response.headers().get("content-length"));
            assertEquals("text/plain; charset=utf-8", response.headers().get("content-type"));
            assertTrue(response.headers().containsKey("date"));
            assertTrue(!response.headers().containsKey("server"), "no server banner");
            assertTrue(!response.headers().containsKey("connection"), "keep-alive needs no header on HTTP/1.1");
        }
    }

    @Test
    void keepsTheConnectionOpenForSeveralRequests() throws Exception {
        InetSocketAddress address = start();
        try (Socket socket = connect(address)) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            for (int i = 0; i < 5; i++) {
                send(socket, get("/r" + i));
                assertEquals("/r" + i, read(in).bodyText());
            }
        }
    }

    @Test
    void answersPipelinedRequestsInOrder() throws Exception {
        InetSocketAddress address = start();
        try (Socket socket = connect(address)) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            send(socket, get("/a") + get("/b") + get("/c"));

            assertEquals("/a", read(in).bodyText());
            assertEquals("/b", read(in).bodyText());
            assertEquals("/c", read(in).bodyText());
        }
    }

    @Test
    void requestsSplitAcrossManyPacketsStillWork() throws Exception {
        InetSocketAddress address = start();
        try (Socket socket = connect(address)) {
            socket.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(socket.getInputStream());
            String request = get("/dribble");
            for (int i = 0; i < request.length(); i++) {
                send(socket, request.substring(i, i + 1));
            }
            assertEquals("/dribble", read(in).bodyText());
        }
    }

    @Test
    void http10ClosesByDefaultButHonoursKeepAlive() throws Exception {
        InetSocketAddress address = start();
        try (Socket socket = connect(address)) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            send(socket, "GET /one HTTP/1.0\r\n\r\n");
            Response response = read(in);
            assertEquals("/one", response.bodyText());
            assertEquals("close", response.headers().get("connection"));
            assertClosedByServer(in);
        }
        try (Socket socket = connect(address)) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            send(socket, "GET /one HTTP/1.0\r\nConnection: keep-alive\r\n\r\n");
            assertEquals("keep-alive", read(in).headers().get("connection"));
            send(socket, "GET /two HTTP/1.0\r\nConnection: keep-alive\r\n\r\n");
            assertEquals("/two", read(in).bodyText());
        }
    }

    @Test
    void connectionCloseIsRespected() throws Exception {
        InetSocketAddress address = start();
        try (Socket socket = connect(address)) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            send(socket, "GET /x HTTP/1.1\r\nHost: a\r\nConnection: close\r\n\r\n");
            Response response = read(in);
            assertEquals("/x", response.bodyText());
            assertEquals("close", response.headers().get("connection"));
            assertClosedByServer(in);
        }
    }

    @Test
    void headRequestsGetHeadersWithoutABodyAndStayInSync() throws Exception {
        InetSocketAddress address = start();
        try (Socket socket = connect(address)) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            send(socket, "HEAD / HTTP/1.1\r\nHost: a\r\n\r\n");
            Response head = read(in, false);
            assertEquals("6", head.headers().get("content-length"));

            send(socket, get("/next")); // would be misread if a body had been sent for HEAD
            assertEquals("/next", read(in).bodyText());
        }
    }
    private static final Http1Config QUICK_BODY_TIMEOUT =
            new Http1Config(HttpLimits.DEFAULT, Duration.ofSeconds(10), Duration.ofMillis(500), 100);

    // ------------------------------------------------------------------- errors

    @Test
    void answersMalformedRequestsWithTheRightStatusAndThenCloses() throws Exception {
        InetSocketAddress address = start();
        String manyHeaders = "GET / HTTP/1.1\r\nHost: a\r\n" + "X: y\r\n".repeat(101) + "\r\n";
        String[][] cases = {
                {"GET / HTTP/1.1\nHost: a\r\n\r\n", "400 Bad Request"},
                {"GET / HTTP/2.0\r\nHost: a\r\n\r\n", "505 HTTP Version Not Supported"},
                {"POST / HTTP/1.1\r\nHost: a\r\nContent-Length: 5\r\nTransfer-Encoding: chunked\r\n\r\n", "400 Bad Request"},
                {"GET /" + "a".repeat(9_000) + " HTTP/1.1\r\nHost: a\r\n\r\n", "414 URI Too Long"},
                {manyHeaders, "431 Request Header Fields Too Large"},
                {"POST / HTTP/1.1\r\nHost: a\r\nContent-Length: 99999999\r\n\r\n", "413 Content Too Large"},
        };
        for (String[] c : cases) {
            try (Socket socket = connect(address)) {
                InputStream in = new BufferedInputStream(socket.getInputStream());
                send(socket, c[0]);

                Response response = read(in);

                assertEquals("HTTP/1.1 " + c[1], response.statusLine(), "for input starting " + c[0].substring(0, 20));
                assertEquals("close", response.headers().get("connection"));
                assertEquals("0", response.headers().get("content-length"));
                assertEquals(0, response.body().length, "error responses must not echo anything");
                assertClosedByServer(in);
            }
        }
        assertEquals(List.of(), seen, "malformed requests must never reach the handler");
    }

    @Test
    void aFailingHandlerGivesAGenericErrorAndCloses() throws Exception {
        InetSocketAddress address = start();
        try (Socket socket = connect(address)) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            send(socket, get("/boom"));

            Response response = read(in);

            assertEquals(500, response.status());
            assertEquals(0, response.body().length, "must not leak the exception message");
            assertClosedByServer(in);
        }
    }

    // ---------------------------------------------------------- request smuggling

    // ------------------------------------------------------------------ slowloris

    private static String post(String path, String body) {
        return "POST " + path + " HTTP/1.1\r\nHost: a\r\nContent-Length: "
                + body.getBytes(StandardCharsets.ISO_8859_1).length + "\r\n\r\n" + body;
    }

    private static String chunkedHead(String path) {
        return "POST " + path + " HTTP/1.1\r\nHost: a\r\nTransfer-Encoding: chunked\r\n\r\n";
    }

    private static String chunk(String data) {
        return Integer.toHexString(data.length()) + "\r\n" + data + "\r\n";
    }

    private InetSocketAddress start(Http1Config config) throws Exception {
        group = new EventLoopGroup(2);
        group.start();
        HttpHandler handler = (request, response) -> {
            String target = request.target();
            seen.add(target);
            if (target.equals("/boom")) {
                throw new IllegalStateException("handler failure with secret details");
            }
            if (target.equals("/echo")) {
                response.body(request.bodyBytes());
                return;
            }
            if (target.startsWith("/big")) {
                int at = target.indexOf("n=");
                if (at >= 0) {
                    response.header("X-Index", target.substring(at + 2));
                }
                response.body(BIG);
            } else {
                response.text(target.equals("/") ? "hello\n" : target);
            }
        };
        return group.listen(new InetSocketAddress("127.0.0.1", 0), new Http1ChannelHandler(handler, config));
    }

    // ---------------------------------------------------- pipelining and backpressure

    private static Socket connectWithTinyReceiveWindow(InetSocketAddress address) throws IOException {
        Socket socket = new Socket();
        socket.setReceiveBufferSize(4096);
        socket.connect(new InetSocketAddress(address.getAddress(), address.getPort()));
        socket.setSoTimeout(20_000);
        return socket;
    }

    @Test
    void pipelinedRequestsForBigResponsesAreHeldBackWhileTheClientDoesNotRead() throws Exception {
        InetSocketAddress address = start();
        int requests = 3_000; // 3,000 x 100 KB would be 300 MB if the server answered them all
        StringBuilder flood = new StringBuilder();
        for (int i = 0; i < requests; i++) {
            flood.append(get("/big?n=" + i));
        }
        try (Socket socket = connectWithTinyReceiveWindow(address)) {
            Thread uploader = new Thread(() -> {
                try {
                    send(socket, flood.toString());
                } catch (IOException ignored) {
                    // the test closes the socket at the end
                }
            });
            uploader.setDaemon(true);
            uploader.start();
            Thread.sleep(700); // the client never reads

            int outstanding = group.outstandingBuffers();
            assertTrue(outstanding > 0, "scenario did not create pending output");
            assertTrue(outstanding <= 64, "server buffered " + outstanding + " slabs for a client that is not reading");
            assertTrue(seen.size() < 200, "server answered " + seen.size() + " of " + requests + " requests for a stalled client");
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (group.outstandingBuffers() != 0 && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertEquals(0, group.outstandingBuffers(), "buffers leaked after the client disconnected");
    }

    @Test
    void heldBackPipelinedRequestsAreAllAnsweredInOrderOnceTheClientReads() throws Exception {
        InetSocketAddress address = start();
        int requests = 100; // 10 MB of responses: more than the kernel buffers can absorb
        StringBuilder pipeline = new StringBuilder();
        for (int i = 0; i < requests; i++) {
            pipeline.append(get("/big?n=" + i));
        }
        try (Socket socket = connectWithTinyReceiveWindow(address)) {
            send(socket, pipeline.toString());
            Thread.sleep(400); // let backpressure engage before reading anything
            assertTrue(group.outstandingBuffers() > 0, "backpressure never engaged: the test proves nothing");

            InputStream in = new BufferedInputStream(socket.getInputStream());
            for (int i = 0; i < requests; i++) {
                Response response = read(in);
                assertEquals(200, response.status());
                assertEquals(String.valueOf(i), response.headers().get("x-index"), "responses out of order");
                assertEquals(BIG.length, response.body().length);
            }
        }
        assertEquals(requests, seen.size());
    }

    // ------------------------------------------------------------- request bodies

    @Test
    void closesAfterTheConfiguredNumberOfRequests() throws Exception {
        InetSocketAddress address = start(new Http1Config(HttpLimits.DEFAULT, Duration.ofSeconds(10), Duration.ofSeconds(30), 3));
        try (Socket socket = connect(address)) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            send(socket, get("/1"));
            assertTrue(!read(in).headers().containsKey("connection"));
            send(socket, get("/2"));
            assertTrue(!read(in).headers().containsKey("connection"));
            send(socket, get("/3"));
            assertEquals("close", read(in).headers().get("connection"));
            assertClosedByServer(in);
        }
    }

    @Test
    void aHeadThatNeverFinishesGets408() throws Exception {
        InetSocketAddress address = start(new Http1Config(HttpLimits.DEFAULT, Duration.ofMillis(400), Duration.ofSeconds(30), 100));
        try (Socket socket = connect(address)) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            long start = System.nanoTime();
            send(socket, "GET / HTTP/1.1\r\nHo"); // and then silence

            Response response = read(in);

            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertEquals("HTTP/1.1 408 Request Timeout", response.statusLine());
            assertTrue(elapsedMillis >= 350, "timed out too early: " + elapsedMillis);
            assertTrue(elapsedMillis < 3_000, "timed out too late: " + elapsedMillis);
            assertClosedByServer(in);
        }
    }

    @Test
    void dribblingBytesDoesNotKeepAnUnfinishedHeadAlive() throws Exception {
        // The core's idle timeout never fires here because bytes keep arriving: only the
        // header-read timeout stops this attack.
        InetSocketAddress address = start(new Http1Config(HttpLimits.DEFAULT, Duration.ofMillis(500), Duration.ofSeconds(30), 100));
        try (Socket socket = connect(address)) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            Thread dribbler = new Thread(() -> {
                try {
                    send(socket, "GET / HTTP/1.1\r\nHost: a\r\nX-Slow: ");
                    for (int i = 0; i < 50; i++) {
                        Thread.sleep(100);
                        send(socket, "a");
                    }
                } catch (IOException | InterruptedException ignored) {
                    // the server closed on us: expected
                }
            });
            dribbler.setDaemon(true);
            dribbler.start();

            assertEquals(408, read(in).status());
        }
    }

    @Test
    void aSlowButCompleteRequestWithinTheTimeoutIsServed() throws Exception {
        InetSocketAddress address = start(new Http1Config(HttpLimits.DEFAULT, Duration.ofSeconds(2), Duration.ofSeconds(30), 100));
        try (Socket socket = connect(address)) {
            socket.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(socket.getInputStream());
            send(socket, "GET /slow HTTP/1.1\r\n");
            Thread.sleep(300);
            send(socket, "Host: a\r\n\r\n");
            assertEquals("/slow", read(in).bodyText());
        }
    }

    @Test
    void theHeaderTimerIsCancelledWhenTheHeadCompletes() throws Exception {
        InetSocketAddress address = start(new Http1Config(HttpLimits.DEFAULT, Duration.ofMillis(300), Duration.ofSeconds(30), 100));
        try (Socket socket = connect(address)) {
            socket.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(socket.getInputStream());
            send(socket, "GET /a HTTP/1.1\r\n");
            Thread.sleep(50);
            send(socket, "Host: a\r\n\r\n");
            assertEquals("/a", read(in).bodyText());

            Thread.sleep(600); // well past the header timeout: an idle keep-alive connection is not a slow head
            send(socket, get("/b"));
            assertEquals("/b", read(in).bodyText());
        }
    }

    @Test
    void deliversAContentLengthBodyToTheHandler() throws Exception {
        InetSocketAddress address = start();
        try (Socket socket = connect(address)) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            send(socket, post("/echo", "hello world"));
            assertEquals("hello world", read(in).bodyText());
        }
    }

    @Test
    void anEmptyBodyIsDelivered() throws Exception {
        InetSocketAddress address = start();
        try (Socket socket = connect(address)) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            send(socket, post("/echo", ""));
            Response response = read(in);
            assertEquals(200, response.status());
            assertEquals(0, response.body().length);
        }
    }

    @Test
    void deliversABodyThatArrivesInSeveralPackets() throws Exception {
        InetSocketAddress address = start();
        String body = "The quick brown fox jumps over the lazy dog";
        String request = post("/echo", body);
        int headLength = request.length() - body.length();
        try (Socket socket = connect(address)) {
            socket.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(socket.getInputStream());
            send(socket, request.substring(0, headLength));
            Thread.sleep(80);
            send(socket, request.substring(headLength, headLength + 10));
            Thread.sleep(80);
            send(socket, request.substring(headLength + 10));
            assertEquals(body, read(in).bodyText());
        }
    }

    @Test
    void deliversALargeBodyIntact() throws Exception {
        InetSocketAddress address = start();
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < 400_000; i++) {
            body.append((char) ('a' + i % 26));
        }
        try (Socket socket = connect(address)) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            Thread writer = new Thread(() -> {
                try {
                    send(socket, post("/echo", body.toString()));
                } catch (IOException ignored) {
                    // the assertion below reports the failure
                }
            });
            writer.start();
            assertEquals(body.toString(), read(in).bodyText());
            writer.join(10_000);
        }
    }

    @Test
    void deliversAChunkedBodyWithTheChunkingRemoved() throws Exception {
        InetSocketAddress address = start();
        try (Socket socket = connect(address)) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            send(socket, chunkedHead("/echo") + chunk("hello") + chunk(" chunked ") + chunk("world") + "0\r\n\r\n");
            assertEquals("hello chunked world", read(in).bodyText());
        }
    }

    @Test
    void deliversAChunkedBodySentOneByteAtATime() throws Exception {
        InetSocketAddress address = start();
        String request = chunkedHead("/echo") + chunk("slow") + chunk("ly") + "0\r\n\r\n";
        try (Socket socket = connect(address)) {
            socket.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(socket.getInputStream());
            for (int i = 0; i < request.length(); i++) {
                send(socket, request.substring(i, i + 1));
            }
            assertEquals("slowly", read(in).bodyText());
        }
    }

    @Test
    void aRequestAfterABodyIsParsedNormallyWhetherTheBodyWasChunkedOrNot() throws Exception {
        InetSocketAddress address = start();
        try (Socket socket = connect(address)) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            send(socket, chunkedHead("/echo") + chunk("one") + "0\r\n\r\n" + post("/echo", "two") + get("/after"));
            assertEquals("one", read(in).bodyText());
            assertEquals("two", read(in).bodyText());
            assertEquals("/after", read(in).bodyText());
        }
    }

    @Test
    void aRequestHiddenInsideABodyIsNeverRun() throws Exception {
        InetSocketAddress address = start();
        String hidden = get("/evil");
        try (Socket socket = connect(address)) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            send(socket, post("/echo", hidden) + get("/after"));

            assertEquals(hidden, read(in).bodyText(), "the body must reach the handler as data");
            assertEquals("/after", read(in).bodyText());
        }
        assertEquals(List.of("/echo", "/after"), seen, "the request hidden in the body must never run");
    }

    @Test
    void aRequestHiddenInsideAChunkedBodyIsNeverRun() throws Exception {
        InetSocketAddress address = start();
        String hidden = get("/evil");
        try (Socket socket = connect(address)) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            send(socket, chunkedHead("/echo") + chunk(hidden) + "0\r\n\r\n" + get("/after"));

            assertEquals(hidden, read(in).bodyText());
            assertEquals("/after", read(in).bodyText());
        }
        assertEquals(List.of("/echo", "/after"), seen);
    }

    // ---------------------------------------------------------------- body limits

    @Test
    void malformedChunkedBodiesGetAnErrorAndNeverReachTheHandler() throws Exception {
        InetSocketAddress address = start();
        String[][] cases = {
                {"zz\r\nhello\r\n0\r\n\r\n", "400 Bad Request"},
                {"5;ext=1\r\nhello\r\n0\r\n\r\n", "400 Bad Request"},
                {"5\r\nhelloXX0\r\n\r\n", "400 Bad Request"},
                {"0\r\nX-Trailer: y\r\n\r\n", "400 Bad Request"},
                {"ffffffffffffffff\r\n", "413 Content Too Large"},
        };
        for (String[] c : cases) {
            try (Socket socket = connect(address)) {
                InputStream in = new BufferedInputStream(socket.getInputStream());
                send(socket, chunkedHead("/echo") + c[0]);

                Response response = read(in);

                assertEquals("HTTP/1.1 " + c[1], response.statusLine(), "for body " + c[0].replace("\r\n", "|"));
                assertEquals("close", response.headers().get("connection"));
                assertClosedByServer(in);
            }
        }
        assertEquals(List.of(), seen, "a malformed body must never reach the handler");
    }

    @Test
    void aChunkedBodyOverTheLimitGets413() throws Exception {
        InetSocketAddress address = start(SMALL_BODIES);
        try (Socket socket = connect(address)) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            send(socket, chunkedHead("/echo") + chunk("x".repeat(600)) + chunk("x".repeat(600)) + "0\r\n\r\n");

            assertEquals("HTTP/1.1 413 Content Too Large", read(in).statusLine());
            assertClosedByServer(in);
        }
        assertEquals(List.of(), seen);
    }

    @Test
    void aBodyExactlyAtTheLimitIsAccepted() throws Exception {
        InetSocketAddress address = start(SMALL_BODIES);
        try (Socket socket = connect(address)) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            send(socket, post("/echo", "y".repeat(1_000)));
            assertEquals(1_000, read(in).body().length);
        }
    }

    // -------------------------------------------------------------- Expect: 100-continue

    @Test
    void aDeclaredBodyOverTheLimitIsRefusedWithoutReadingIt() throws Exception {
        InetSocketAddress address = start(SMALL_BODIES);
        try (Socket socket = connect(address)) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            send(socket, "POST /echo HTTP/1.1\r\nHost: a\r\nContent-Length: 1001\r\n\r\n"); // no body follows

            assertEquals("HTTP/1.1 413 Content Too Large", read(in).statusLine());
            assertClosedByServer(in);
        }
    }

    @Test
    void answers100ContinueAndThenReadsTheBody() throws Exception {
        InetSocketAddress address = start();
        try (Socket socket = connect(address)) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            send(socket, "POST /echo HTTP/1.1\r\nHost: a\r\nContent-Length: 5\r\nExpect: 100-continue\r\n\r\n");

            Response interim = read(in, false);
            assertEquals("HTTP/1.1 100 Continue", interim.statusLine());

            send(socket, "hello");
            Response response = read(in);
            assertEquals(200, response.status());
            assertEquals("hello", response.bodyText());
        }
    }

    @Test
    void answers100ContinueForChunkedBodiesToo() throws Exception {
        InetSocketAddress address = start();
        try (Socket socket = connect(address)) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            send(socket, "POST /echo HTTP/1.1\r\nHost: a\r\nTransfer-Encoding: chunked\r\nExpect: 100-continue\r\n\r\n");
            assertEquals("HTTP/1.1 100 Continue", read(in, false).statusLine());
            send(socket, chunk("data") + "0\r\n\r\n");
            assertEquals("data", read(in).bodyText());
        }
    }

    @Test
    void doesNotSend100ContinueWhenTheBodyHasAlreadyArrived() throws Exception {
        InetSocketAddress address = start();
        try (Socket socket = connect(address)) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            send(socket, "POST /echo HTTP/1.1\r\nHost: a\r\nContent-Length: 5\r\nExpect: 100-continue\r\n\r\nhello");

            Response response = read(in);

            assertEquals("HTTP/1.1 200 OK", response.statusLine(), "the first thing sent must be the final response");
            assertEquals("hello", response.bodyText());
        }
    }

    @Test
    void doesNotSend100ContinueWhenPartOfTheBodyHasAlreadyArrived() throws Exception {
        InetSocketAddress address = start();
        try (Socket socket = connect(address)) {
            socket.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(socket.getInputStream());
            send(socket, "POST /echo HTTP/1.1\r\nHost: a\r\nContent-Length: 5\r\nExpect: 100-continue\r\n\r\nhe");
            Thread.sleep(100);
            send(socket, "llo");

            Response response = read(in);

            assertEquals("HTTP/1.1 200 OK", response.statusLine(), "the client is already sending: no interim response");
            assertEquals("hello", response.bodyText());
        }
    }

    @Test
    void anUnknownExpectationGets417() throws Exception {
        InetSocketAddress address = start();
        try (Socket socket = connect(address)) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            send(socket, "POST /echo HTTP/1.1\r\nHost: a\r\nContent-Length: 0\r\nExpect: 200-ok\r\n\r\n");
            assertEquals("HTTP/1.1 417 Expectation Failed", read(in).statusLine());
            assertClosedByServer(in);
        }
    }

    // ----------------------------------------------------------- body-read timeout

    @Test
    void anOversizedBodyIsRefusedInsteadOfInvitedWith100Continue() throws Exception {
        InetSocketAddress address = start(SMALL_BODIES);
        try (Socket socket = connect(address)) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            send(socket, "POST /echo HTTP/1.1\r\nHost: a\r\nContent-Length: 999999\r\nExpect: 100-continue\r\n\r\n");

            Response response = read(in);

            assertEquals("HTTP/1.1 413 Content Too Large", response.statusLine(), "the client must never be told to send it");
        }
    }

    @Test
    void aBodyThatStopsArrivingGets408() throws Exception {
        InetSocketAddress address = start(QUICK_BODY_TIMEOUT);
        try (Socket socket = connect(address)) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            long start = System.nanoTime();
            send(socket, "POST /echo HTTP/1.1\r\nHost: a\r\nContent-Length: 10\r\n\r\nabc"); // 7 bytes never come

            Response response = read(in);

            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertEquals("HTTP/1.1 408 Request Timeout", response.statusLine());
            assertTrue(elapsedMillis >= 450 && elapsedMillis < 3_000, "timed out after " + elapsedMillis + " ms");
            assertClosedByServer(in);
        }
        assertEquals(List.of(), seen, "an incomplete request must never reach the handler");
    }

    @Test
    void aBodyDribbledInSlowlyStillTimesOut() throws Exception {
        // Each byte arrives well inside any "inactivity" window, so only a total deadline stops this.
        InetSocketAddress address = start(QUICK_BODY_TIMEOUT);
        try (Socket socket = connect(address)) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            Thread dribbler = new Thread(() -> {
                try {
                    send(socket, "POST /echo HTTP/1.1\r\nHost: a\r\nContent-Length: 100\r\n\r\n");
                    for (int i = 0; i < 50; i++) {
                        Thread.sleep(100);
                        send(socket, "a");
                    }
                } catch (IOException | InterruptedException ignored) {
                    // the server closed on us: expected
                }
            });
            dribbler.setDaemon(true);
            dribbler.start();

            assertEquals(408, read(in).status());
        }
    }

    @Test
    void aBodyThatCompletesInTimeIsServedAndTheTimerDoesNotLingerOnTheConnection() throws Exception {
        InetSocketAddress address = start(QUICK_BODY_TIMEOUT);
        try (Socket socket = connect(address)) {
            socket.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(socket.getInputStream());
            send(socket, "POST /echo HTTP/1.1\r\nHost: a\r\nContent-Length: 6\r\n\r\nabc");
            Thread.sleep(150);
            send(socket, "def");
            assertEquals("abcdef", read(in).bodyText());

            Thread.sleep(800); // well past the body timeout: an idle connection is not a slow body
            send(socket, get("/later"));
            assertEquals("/later", read(in).bodyText());
        }
    }
}