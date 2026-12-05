import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import io.radon.core.ChannelHandler;
import io.radon.core.connection.CloseReason;
import io.radon.core.timer.Timeouts;
import io.radon.core.connection.Connection;
import io.radon.core.eventloop.EventLoopGroup;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(60)
class ConnectionTimeoutTest {

    private final CompletableFuture<CloseReason> closed = new CompletableFuture<>();
    private EventLoopGroup group;

    @BeforeEach
    void startGroup() throws Exception {
        group = new EventLoopGroup(2);
        group.start();
    }

    @AfterEach
    void stopGroup() {
        group.shutdown();
    }

    private InetSocketAddress listen(Timeouts timeouts) throws IOException {
        return group.listen(
                new InetSocketAddress("127.0.0.1", 0),
                new ChannelHandler() {
                    @Override
                    public void onRead(Connection connection, java.nio.ByteBuffer data) {
                        connection.write(data);
                    }

                    @Override
                    public void onClose(Connection connection) {
                        closed.complete(connection.closeReason());
                    }
                },
                timeouts);
    }

    private static Socket connect(InetSocketAddress address) throws IOException {
        Socket socket = new Socket(address.getAddress(), address.getPort());
        socket.setSoTimeout(5_000);
        return socket;
    }

    @Test
    void idleConnectionIsClosedAfterTheIdleTimeout() throws Exception {
        InetSocketAddress address = listen(new Timeouts(Duration.ofMillis(400), Duration.ZERO));
        try (Socket socket = connect(address)) {
            long start = System.nanoTime();
            assertEquals(-1, socket.getInputStream().read()); // server closed it
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

            assertEquals(CloseReason.IDLE_TIMEOUT, closed.get(2, TimeUnit.SECONDS));
            assertTrue(elapsedMillis >= 350, "closed too early: " + elapsedMillis + " ms");
            assertTrue(elapsedMillis < 1_500, "closed too late: " + elapsedMillis + " ms");
        }
    }

    @Test
    void trafficKeepsAConnectionAliveAndSilenceThenClosesIt() throws Exception {
        InetSocketAddress address = listen(new Timeouts(Duration.ofMillis(500), Duration.ZERO));
        try (Socket socket = connect(address)) {
            for (int i = 0; i < 10; i++) { // 1.5 s of traffic, three times the idle timeout
                socket.getOutputStream().write('a');
                assertEquals('a', socket.getInputStream().read());
                Thread.sleep(150);
            }
            assertTrue(!closed.isDone(), "closed while traffic was flowing");

            assertEquals(-1, socket.getInputStream().read()); // now silent: must close
            assertEquals(CloseReason.IDLE_TIMEOUT, closed.get(2, TimeUnit.SECONDS));
        }
    }

    @Test
    void peerThatStopsReadingIsClosedAfterTheWriteStallTimeout() throws Exception {
        InetSocketAddress address = listen(new Timeouts(Duration.ofSeconds(60), Duration.ofMillis(500)));
        try (Socket socket = new Socket()) {
            socket.setReceiveBufferSize(4096); // tiny window, and we never read
            socket.connect(new InetSocketAddress(address.getAddress(), address.getPort()));
            Thread uploader = new Thread(() -> {
                try {
                    socket.getOutputStream().write(new byte[16 * 1024 * 1024]);
                } catch (IOException ignored) {
                    // expected: the server closes the connection
                }
            });
            uploader.setDaemon(true);
            uploader.start();

            assertEquals(CloseReason.WRITE_STALL_TIMEOUT, closed.get(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void timersAreCancelledWhenTheConnectionCloses() throws Exception {
        InetSocketAddress address = listen(Timeouts.DEFAULT);
        try (Socket socket = connect(address)) {
            socket.getOutputStream().write('x');
            assertEquals('x', socket.getInputStream().read());
            assertEquals(1, group.pendingTimers(), "one idle timer per open connection");
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (group.pendingTimers() != 0 && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertEquals(0, group.pendingTimers(), "timers leaked after close");
        assertEquals(CloseReason.PEER_CLOSED, closed.get(2, TimeUnit.SECONDS));
    }

    @Test
    void noTimersAreScheduledWhenTimeoutsAreDisabled() throws Exception {
        InetSocketAddress address = listen(Timeouts.NONE);
        try (Socket socket = connect(address)) {
            socket.getOutputStream().write('x');
            assertEquals('x', socket.getInputStream().read());
            assertEquals(0, group.pendingTimers());
        }
    }
}