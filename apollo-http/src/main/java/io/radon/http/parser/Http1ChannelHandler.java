package io.radon.http.parser;

import io.radon.core.ChannelHandler;
import io.radon.core.connection.Connection;
import io.radon.core.timer.TimerHandle;
import io.radon.http.domain.HttpResponse;
import io.radon.http.domain.HttpVersion;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Speaks HTTP/1.1 on connections accepted by an {@code EventLoopGroup}: parses requests, calls an
 * {@link HttpHandler}, and writes the responses. Supports keep-alive, pipelining, Content-Length and
 * chunked request bodies, and {@code Expect: 100-continue}.
 *
 * <p>The handler is called once the whole request, body included, has arrived (up to the configured
 * body limit). Streaming bodies arrive with the execution modes of ADR-003.
 *
 * <p>Safety properties enforced here:
 * <ul>
 *   <li>a head that takes longer than the header-read timeout, or a body that takes longer than the
 *       body-read timeout, gets 408 and is closed (slowloris);
 *   <li>a body is consumed exactly as framed, so its content can never be mistaken for the next request;
 *   <li>the body buffer grows with the bytes that arrive, not with the size the client declared;
 *   <li>pipelined requests are only processed while the client is reading its responses, so a client
 *       that pipelines many requests for big responses cannot make the server buffer them all;
 *   <li>every error response is followed by closing the connection, after the response has been sent.
 * </ul>
 *
 * <p>One handler instance serves all connections; per-connection state lives in the connection's
 * {@code userData}. Everything runs on the connection's event loop.
 */
public final class Http1ChannelHandler implements ChannelHandler {

    private static final System.Logger LOG = System.getLogger(Http1ChannelHandler.class.getName());
    private static final int SCRATCH_SIZE = 16 * 1024; // the response head (at most 8 KB of headers) always fits
    // One scratch buffer per event loop thread; responses are encoded here and copied into pooled slabs.
    private static final ThreadLocal<ByteBuffer> SCRATCH =
            ThreadLocal.withInitial(() -> ByteBuffer.allocateDirect(SCRATCH_SIZE));
    private static final byte[] CONTINUE = "HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    private final HttpHandler handler;
    private final Http1Config config;

    public Http1ChannelHandler(HttpHandler handler) {
        this(handler, Http1Config.DEFAULT);
    }

    public Http1ChannelHandler(HttpHandler handler, Http1Config config) {
        this.handler = handler;
        this.config = config;
    }

    private static void cancelBodyTimer(Session session) {
        if (session.bodyTimer != null) {
            session.bodyTimer.cancel();
            session.bodyTimer = null;
        }
    }

    @Override
    public void onOpen(Connection connection) {
        connection.userData(new Session(config.limits()));
    }

    @Override
    public void onRead(Connection connection, ByteBuffer data) {
        Session session = (Session) connection.userData();
        if (session.closing) {
            return;
        }
        ByteBuffer input = data;
        if (session.stash != null) { // not expected (reads pause while stashed), but never lose bytes
            input = ByteBuffer.allocate(session.stash.remaining() + data.remaining());
            input.put(session.stash).put(data).flip();
            session.stash = null;
        }
        process(connection, session, input);
    }

    @Override
    public void onWritabilityChanged(Connection connection) {
        if (!connection.isWritable()) {
            return;
        }
        Session session = (Session) connection.userData();
        if (session.stash == null || session.closing) {
            return;
        }
        ByteBuffer held = session.stash; // the client is reading again: continue with the held-back bytes
        session.stash = null;
        process(connection, session, held);
    }

    @Override
    public void onClose(Connection connection) {
        if (connection.userData() instanceof Session session) {
            cancelHeaderTimer(session);
            cancelBodyTimer(session);
            session.stash = null;
        }
    }

    // ---------------------------------------------------------------- request loop

    private void process(Connection connection, Session session, ByteBuffer data) {
        while (data.hasRemaining() && !session.closing) {
            if (session.readingBody) {
                if (!readBody(connection, session, data)) {
                    return;
                }
            } else {
                HttpRequestParser.Result result = session.parser.parse(data);
                if (result == HttpRequestParser.Result.NEED_MORE) {
                    armHeaderTimer(connection, session); // the head is partial: it must finish in time
                    return;
                }
                cancelHeaderTimer(session);
                if (result == HttpRequestParser.Result.ERROR) {
                    fail(connection, session, session.parser.errorStatus());
                    return;
                }
                startRequest(connection, session, data);
            }
            if (!session.closing && data.hasRemaining() && !connection.isWritable()) {
                ByteBuffer held = ByteBuffer.allocate(data.remaining());
                held.put(data).flip();
                session.stash = held; // resume from onWritabilityChanged
                return;
            }
        }
    }

    /**
     * The head is complete: decide how its body is read, then dispatch or start reading it.
     */
    private void startRequest(Connection connection, Session session, ByteBuffer data) {
        HttpRequestParser request = session.parser;
        session.requestCount++;
        BodyKind kind = request.bodyKind();
        session.sendContinue = false;
        if (request.version() == HttpVersion.HTTP_1_1) {
            int expect = request.indexOfHeader("expect");
            if (expect >= 0) {
                if (!"100-continue".equalsIgnoreCase(request.headerValue(expect).trim())) {
                    fail(connection, session, 417);
                    return;
                }
                // Only worth answering if the client is actually waiting: no body bytes have arrived yet.
                session.sendContinue = kind != BodyKind.NONE && !data.hasRemaining();
            }
        }
        switch (kind) {
            case NONE -> dispatch(connection, session);
            case CONTENT_LENGTH -> {
                long length = request.contentLength();
                if (data.remaining() >= length) {
                    // The whole body is already here: hand it over in place, without copying.
                    ByteBuffer body = data.slice();
                    body.limit((int) length);
                    data.position(data.position() + (int) length);
                    request.body(body.asReadOnlyBuffer());
                    dispatch(connection, session);
                } else {
                    beginBody(connection, session, false, length);
                }
            }
            case CHUNKED -> beginBody(connection, session, true, -1);
        }
    }

    private void beginBody(Connection connection, Session session, boolean chunked, long length) {
        session.readingBody = true;
        session.chunkedBody = chunked;
        session.bodyRemaining = length;
        session.body.clear();
        if (chunked) {
            session.chunked.reset();
        }
        if (session.sendContinue) {
            connection.write(ByteBuffer.wrap(CONTINUE));
            session.sendContinue = false;
        }
        armBodyTimer(connection, session);
    }

    /**
     * Feeds body bytes. Returns true when the request was dispatched and parsing may continue.
     */
    private boolean readBody(Connection connection, Session session, ByteBuffer data) {
        if (session.chunkedBody) {
            ChunkedDecoder.Result result = session.chunked.decode(data, session.body);
            if (result == ChunkedDecoder.Result.NEED_MORE) {
                return false;
            }
            if (result == ChunkedDecoder.Result.ERROR) {
                fail(connection, session, session.chunked.errorStatus());
                return false;
            }
        } else {
            int count = (int) Math.min(data.remaining(), session.bodyRemaining);
            if (!session.body.append(data, count)) {
                fail(connection, session, 413);
                return false;
            }
            session.bodyRemaining -= count;
            if (session.bodyRemaining > 0) {
                return false;
            }
        }
        cancelBodyTimer(session);
        session.readingBody = false;
        session.parser.body(session.body.view());
        dispatch(connection, session);
        session.body.clear();
        return true;
    }

    private void dispatch(Connection connection, Session session) {
        HttpRequestParser request = session.parser;
        boolean keepAlive = request.keepAlive() && session.requestCount < config.maxRequestsPerConnection();
        boolean http10 = request.version() == HttpVersion.HTTP_1_0;
        boolean head = "HEAD".equals(request.method());

        HttpResponse response = session.response;
        response.reset();
        try {
            handler.handle(request, response);
        } catch (Exception e) {
            LOG.log(System.Logger.Level.WARNING, "request handler failed", e);
            fail(connection, session, 500); // generic body: never leak internals
            return;
        }
        send(connection, response, keepAlive, http10, head);
        request.reset();
        if (!keepAlive) {
            session.closing = true;
            connection.closeAfterWrite();
        }
    }

    /** Sends an empty error response and closes the connection once it has been written. */
    private void fail(Connection connection, Session session, int status) {
        cancelHeaderTimer(session);
        cancelBodyTimer(session);
        session.readingBody = false;
        session.closing = true;
        HttpResponse response = session.response;
        response.reset();
        response.status(status);
        send(connection, response, false, false, false);
        connection.closeAfterWrite();
    }

    private static void send(Connection connection, HttpResponse response, boolean keepAlive, boolean http10, boolean head) {
        ByteBuffer out = SCRATCH.get();
        out.clear();
        ResponseEncoder.encodeHead(out, response, keepAlive, http10);
        byte[] body = response.bodyBytes();
        boolean sendBody = !head && ResponseEncoder.hasBody(response.status()) && body.length > 0;
        if (sendBody && body.length <= out.remaining()) {
            out.put(body); // small response: head and body leave in one write
            out.flip();
            connection.write(out);
        } else {
            out.flip();
            connection.write(out);
            if (sendBody) {
                connection.write(ByteBuffer.wrap(body));
            }
        }
    }

    // --------------------------------------------------------------------- timers

    private void armHeaderTimer(Connection connection, Session session) {
        long timeoutNanos = config.headerReadTimeout().toNanos();
        if (session.headerTimer == null && timeoutNanos > 0) {
            session.headerTimer = connection.loop()
                    .schedule(() -> onTimeout(connection, session, true), timeoutNanos, TimeUnit.NANOSECONDS);
        }
    }

    private void armBodyTimer(Connection connection, Session session) {
        long timeoutNanos = config.bodyReadTimeout().toNanos();
        if (session.bodyTimer == null && timeoutNanos > 0) {
            session.bodyTimer = connection.loop()
                    .schedule(() -> onTimeout(connection, session, false), timeoutNanos, TimeUnit.NANOSECONDS);
        }
    }

    private void onTimeout(Connection connection, Session session, boolean header) {
        if (header) {
            session.headerTimer = null;
        } else {
            session.bodyTimer = null;
        }
        if (!session.closing) {
            fail(connection, session, 408);
        }
    }

    private static void cancelHeaderTimer(Session session) {
        if (session.headerTimer != null) {
            session.headerTimer.cancel();
            session.headerTimer = null;
        }
    }

    /** Everything one connection needs between reads. */
    private static final class Session {
        final HttpRequestParser parser;
        final HttpResponse response = new HttpResponse();
        final BodyBuffer body;
        final ChunkedDecoder chunked;
        int requestCount;
        boolean readingBody; // true between the end of a head and the end of its body
        boolean chunkedBody;
        long bodyRemaining; // Content-Length bytes still expected
        boolean sendContinue; // the client waits for "100 Continue" before sending the body
        TimerHandle headerTimer; // armed while a request head is arriving
        TimerHandle bodyTimer; // armed while a request body is arriving
        ByteBuffer stash; // pipelined bytes held back while the client is not reading
        boolean closing;

        Session(HttpLimits limits) {
            this.parser = new HttpRequestParser(limits);
            this.body = new BodyBuffer(limits.maxBodyBytes());
            this.chunked = new ChunkedDecoder(limits.maxBodyBytes());
        }
    }
}
