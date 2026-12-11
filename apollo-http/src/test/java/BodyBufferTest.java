import io.radon.http.parser.BodyBuffer;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ReadOnlyBufferException;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class BodyBufferTest {

    private static ByteBuffer bytes(String text) {
        return ByteBuffer.wrap(text.getBytes(StandardCharsets.ISO_8859_1));
    }

    private static String text(BodyBuffer buffer) {
        return StandardCharsets.ISO_8859_1.decode(buffer.view()).toString();
    }

    @Test
    void accumulatesPiecesInOrder() {
        BodyBuffer buffer = new BodyBuffer(1_000_000);
        ByteBuffer first = bytes("hello ");
        ByteBuffer second = bytes("world");
        assertTrue(buffer.append(first, first.remaining()));
        assertTrue(buffer.append(second, second.remaining()));
        assertEquals("hello world", text(buffer));
        assertEquals(11, buffer.length());
    }

    @Test
    void growsWithTheBytesThatArriveNotWithTheDeclaredSize() {
        BodyBuffer buffer = new BodyBuffer(1_000_000); // a client may *declare* up to this much
        ByteBuffer ten = bytes("0123456789");

        assertTrue(buffer.append(ten, 10));

        assertTrue(buffer.capacity() <= 2_048, "allocated " + buffer.capacity() + " bytes for 10 bytes of input");
    }

    @Test
    void growthIsGeometricSoLargeBodiesAreNotQuadratic() {
        BodyBuffer buffer = new BodyBuffer(10_000_000);
        byte[] piece = new byte[1_000];
        int reallocations = 0;
        int lastCapacity = buffer.capacity();
        for (int i = 0; i < 2_000; i++) { // 2 MB in 1 KB pieces
            assertTrue(buffer.append(ByteBuffer.wrap(piece), piece.length));
            if (buffer.capacity() != lastCapacity) {
                reallocations++;
                lastCapacity = buffer.capacity();
            }
        }
        assertTrue(reallocations < 20, "reallocated " + reallocations + " times");
        assertEquals(2_000_000, buffer.length());
    }

    @Test
    void refusesToExceedTheLimitAndCopiesNothingWhenItRefuses() {
        BodyBuffer buffer = new BodyBuffer(10);
        ByteBuffer source = bytes("0123456789ABC");
        assertTrue(buffer.append(source, 10));

        assertFalse(buffer.append(source, 3));

        assertEquals(10, buffer.length());
        assertEquals(3, source.remaining(), "a refused append must not consume input");
        assertEquals("0123456789", text(buffer));
    }

    @Test
    void theLimitMayBeReachedExactly() {
        BodyBuffer buffer = new BodyBuffer(5);
        assertTrue(buffer.append(bytes("12345"), 5));
        assertFalse(buffer.append(bytes("6"), 1));
    }

    @Test
    void viewIsReadOnly() {
        BodyBuffer buffer = new BodyBuffer(100);
        buffer.append(bytes("abc"), 3);
        ByteBuffer view = buffer.view();
        assertThrows(ReadOnlyBufferException.class, () -> view.put((byte) 1));
    }

    @Test
    void clearKeepsASmallArrayButReleasesALargeOne() {
        BodyBuffer small = new BodyBuffer(1_000_000);
        small.append(bytes("tiny"), 4);
        int smallCapacity = small.capacity();
        small.clear();
        assertEquals(0, small.length());
        assertEquals(smallCapacity, small.capacity(), "small arrays are reused by the next request");

        BodyBuffer large = new BodyBuffer(1_000_000);
        large.append(ByteBuffer.wrap(new byte[100_000]), 100_000);
        large.clear();
        assertEquals(0, large.capacity(), "one big upload must not pin memory on a keep-alive connection");
    }
}
