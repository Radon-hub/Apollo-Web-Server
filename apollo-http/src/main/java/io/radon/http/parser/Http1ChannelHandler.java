package io.radon.http.parser;

import io.radon.core.ChannelHandler;
import io.radon.core.connection.Connection;
import io.radon.core.timer.TimerHandle;
import io.radon.http.domain.HttpResponse;
import io.radon.http.domain.HttpVersion;

import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;

/**
 * Speaks HTTP/1.1 on connections accepted by an {@code EventLoopGroup}: parses requests, calls an
 * {@link HttpHandler}, and writes the responses. Supports keep-alive and pipelining.
 *
 * <p>Current scope (Phase 2, step 2): request bodies with Content-Length are skipped, not delivered
 * to the handler, and chunked request bodies are answered with 501. Body decoding is the next step.
 *
 * <p>Safety properties enforced here:
 * <ul>
 *   <li>a head that takes longer than the header-read timeout gets 408 and is closed (slowloris);
 *   <li>a declared request body is consumed byte for byte, so its content can never be mistaken for
 *       the next request;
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

    private final HttpHandler handler;
    private final Http1Config config;

    public Http1ChannelHandler(HttpHandler handler) {
        this(handler, Http1Config.DEFAULT);
    }

    public Http1ChannelHandler(HttpHandler handler, Http1Config config) {
        this.handler = handler;
        this.config = config;
    }

    /** Everything one connection needs between reads. */
    private static final class Session {
        final HttpRequestParser parser;
        final HttpResponse response = new HttpResponse();
        int requestCount;
        long skipRemaining; // request body bytes still to be discarded
        TimerHandle headerTimer; // armed while a request head is arriving
        ByteBuffer stash; // pipelined bytes held back while the client is not reading
        boolean closing;

        Session(HttpLimits limits) {
            this.parser = new HttpRequestParser(limits);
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
        ByteBuffer held = session.stash; // the client is reading again: continue with the held-back requests
        session.stash = null;
        process(connection, session, held);
    }

    @Override
    public void onClose(Connection connection) {
        if (connection.userData() instanceof Session session) {
            cancelHeaderTimer(session);
            session.stash = null;
        }
    }

    // ---------------------------------------------------------------- request loop

    private void process(Connection connection, Session session, ByteBuffer data) {
        while (data.hasRemaining() && !session.closing) {
            if (session.skipRemaining > 0) {
                int skipped = (int) Math.min(data.remaining(), session.skipRemaining);
                data.position(data.position() + skipped);
                session.skipRemaining -= skipped;
                continue;
            }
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
            dispatch(connection, session);
            if (!session.closing && data.hasRemaining() && !connection.isWritable()) {
                ByteBuffer held = ByteBuffer.allocate(data.remaining());
                held.put(data).flip();
                session.stash = held; // resume from onWritabilityChanged
                return;
            }
        }
    }

    private void dispatch(Connection connection, Session session) {
        HttpRequestParser request = session.parser;
        session.requestCount++;
        if (request.bodyKind() == BodyKind.CHUNKED) {
            fail(connection, session, 501); // chunked request bodies arrive with body decoding
            return;
        }
        boolean keepAlive = request.keepAlive() && session.requestCount < config.maxRequestsPerConnection();
        boolean http10 = request.version() == HttpVersion.HTTP_1_0;
        boolean head = "HEAD".equals(request.method());
        long bodyToSkip = request.bodyKind() == BodyKind.CONTENT_LENGTH ? request.contentLength() : 0;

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
        session.skipRemaining = bodyToSkip;
        if (!keepAlive) {
            session.closing = true;
            connection.closeAfterWrite();
        }
    }

    /** Sends an empty error response and closes the connection once it has been written. */
    private void fail(Connection connection, Session session, int status) {
        cancelHeaderTimer(session);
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

    // ------------------------------------------------------------ header timeout

    private void armHeaderTimer(Connection connection, Session session) {
        long timeoutNanos = config.headerReadTimeout().toNanos();
        if (session.headerTimer == null && timeoutNanos > 0) {
            session.headerTimer = connection.loop()
                    .schedule(() -> onHeaderTimeout(connection, session), timeoutNanos, TimeUnit.NANOSECONDS);
        }
    }

    private void onHeaderTimeout(Connection connection, Session session) {
        session.headerTimer = null;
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
}