import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import io.radon.core.ChannelHandler;
import io.radon.core.connection.Connection;
import io.radon.core.eventloop.EventLoop;
import io.radon.core.eventloop.EventLoopGroup;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Test;

@Timeout(60)
class EventLoopGroupEchoTest {

    private static final int LOOPS = 4;

    private final Set<EventLoop> loopsUsed = ConcurrentHashMap.newKeySet();
    private EventLoopGroup group;
    private InetSocketAddress address;

    @BeforeEach
    void startEchoServer() throws Exception {
        group = new EventLoopGroup(LOOPS);
        group.start();
        address = group.listen(
                new InetSocketAddress("127.0.0.1", 0),
                new ChannelHandler() {
                    @Override
                    public void onOpen(Connection connection) {
                        loopsUsed.add(connection.loop());
                    }

                    @Override
                    public void onRead(Connection connection, java.nio.ByteBuffer data) {
                        connection.write(data);
                    }
                });
    }

    @AfterEach
    void stopServer() {
        group.shutdown();
    }

    @Test
    void echoesBytes() throws Exception {
        try (Socket socket = connect()) {
            socket.getOutputStream().write("hello".getBytes(StandardCharsets.UTF_8));
            assertEquals("hello", new String(socket.getInputStream().readNBytes(5), StandardCharsets.UTF_8));
        }
    }

    @Test
    void spreadsConnectionsAcrossAllLoops() throws Exception {
        List<Socket> sockets = new ArrayList<>();
        try {
            for (int i = 0; i < LOOPS * 2; i++) {
                Socket socket = connect();
                sockets.add(socket);
                socket.getOutputStream().write('x');
                assertEquals('x', socket.getInputStream().read()); // proves onOpen already ran
            }
            assertEquals(LOOPS, loopsUsed.size());
        } finally {
            for (Socket socket : sockets) {
                socket.close();
            }
        }
    }

    @Test
    void handlesManyConcurrentConnections() throws Exception {
        // 200 clients + 200 server sockets stay well under a 1024 open-file limit; the 1,000-connection
        // scale check lives in the smoke script, not in unit tests.
        int connections = 200;
        CountDownLatch allConnected = new CountDownLatch(connections);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<String>> results = new ArrayList<>();
            for (int i = 0; i < connections; i++) {
                String message = "hello-" + i;
                results.add(pool.submit(() -> {
                    try (Socket socket = connect()) {
                        allConnected.countDown();
                        // keep every connection open at the same time, but never wait forever
                        if (!allConnected.await(20, TimeUnit.SECONDS)) {
                            throw new AssertionError("not all clients managed to connect");
                        }
                        byte[] bytes = message.getBytes(StandardCharsets.UTF_8);
                        socket.getOutputStream().write(bytes);
                        return new String(socket.getInputStream().readNBytes(bytes.length), StandardCharsets.UTF_8);
                    }
                }));
            }
            for (int i = 0; i < connections; i++) {
                assertEquals("hello-" + i, results.get(i).get(30, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void echoesLargePayloadThroughPartialWrites() throws Exception {
        byte[] payload = new byte[8 * 1024 * 1024];
        new Random(42).nextBytes(payload);
        try (Socket socket = connect()) {
            socket.setSoTimeout(10_000);
            Thread writer = new Thread(() -> {
                try {
                    socket.getOutputStream().write(payload);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            writer.start();
            byte[] echoed = socket.getInputStream().readNBytes(payload.length);
            writer.join(20_000);
            assertArrayEquals(payload, echoed);
        }
    }

    @Test
    void shutdownClosesOpenConnections() throws Exception {
        try (Socket socket = connect()) {
            socket.getOutputStream().write('x');
            assertEquals('x', socket.getInputStream().read());
            group.shutdown();
            assertEquals(-1, socket.getInputStream().read()); // server closed its side
        }
    }

    @Test
    void returnsAllBuffersAfterEchoAndClose() throws Exception {
        byte[] payload = new byte[1024 * 1024];
        new Random(7).nextBytes(payload);
        try (Socket socket = connect()) {
            socket.setSoTimeout(10_000);
            Thread writer = new Thread(() -> {
                try {
                    socket.getOutputStream().write(payload);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            writer.start();
            socket.getInputStream().readNBytes(payload.length);
            writer.join(20_000);
        }
        awaitNoOutstandingBuffers();
    }

    @Test
    void slowReaderKeepsServerMemoryBoundedAndLosesNoData() throws Exception {
        byte[] payload = new byte[16 * 1024 * 1024];
        new Random(1).nextBytes(payload);
        try (Socket socket = connectWithTinyReceiveWindow(address)) {
            Thread uploader = upload(socket, payload);
            Thread.sleep(500); // the client is not reading: the server must stall, not buffer it all
            assertTrue(group.outstandingBuffers() <= 32, "server buffered too much for a stalled client");
            byte[] echoed = socket.getInputStream().readNBytes(payload.length);
            uploader.join(20_000);
            assertArrayEquals(payload, echoed);
        }
    }

    @Test
    void returnsBuffersWhenClientDisconnectsWhileStalled() throws Exception {
        try (Socket socket = connectWithTinyReceiveWindow(address)) {
            upload(socket, new byte[16 * 1024 * 1024]);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (group.outstandingBuffers() == 0 && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertTrue(group.outstandingBuffers() > 0, "scenario did not create pending writes");
        } // closing the socket also unblocks the uploader thread
        awaitNoOutstandingBuffers();
    }

    @Test
    void writabilityCallbacksComeInPairsAndEndWritable() throws Exception {
        List<Boolean> events = new CopyOnWriteArrayList<>();
        InetSocketAddress custom = group.listen(
                new InetSocketAddress("127.0.0.1", 0),
                new ChannelHandler() {
                    @Override
                    public void onRead(Connection connection, java.nio.ByteBuffer data) {
                        connection.write(data);
                    }

                    @Override
                    public void onWritabilityChanged(Connection connection) {
                        events.add(connection.isWritable());
                    }
                });
        byte[] payload = new byte[16 * 1024 * 1024];
        try (Socket socket = connectWithTinyReceiveWindow(custom)) {
            Thread uploader = upload(socket, payload);
            Thread.sleep(300);
            socket.getInputStream().readNBytes(payload.length);
            uploader.join(20_000);
        }
        assertTrue(events.size() >= 2, "backpressure never engaged");
        for (int i = 0; i < events.size(); i++) {
            assertEquals(i % 2 == 1, events.get(i), "events must alternate false, true, false, true...");
        }
        assertTrue(events.get(events.size() - 1), "must end writable");
    }

    private void awaitNoOutstandingBuffers() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        int outstanding;
        while ((outstanding = group.outstandingBuffers()) != 0 && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertEquals(0, outstanding, "buffers leaked");
    }

    private static Socket connectWithTinyReceiveWindow(InetSocketAddress target) throws IOException {
        Socket socket = new Socket();
        socket.setReceiveBufferSize(4096); // must be set before connect
        socket.connect(new InetSocketAddress(target.getAddress(), target.getPort()));
        socket.setSoTimeout(20_000);
        return socket;
    }

    /** Writes in the background; the write blocks while the server applies backpressure. */
    private static Thread upload(Socket socket, byte[] payload) {
        Thread uploader = new Thread(() -> {
            try {
                socket.getOutputStream().write(payload);
            } catch (IOException ignored) {
                // expected when the test closes the socket mid-upload
            }
        });
        uploader.setDaemon(true);
        uploader.start();
        return uploader;
    }

    private Socket connect() throws IOException {
        Socket socket = new Socket(address.getAddress(), address.getPort());
        socket.setSoTimeout(5_000);
        return socket;
    }
}