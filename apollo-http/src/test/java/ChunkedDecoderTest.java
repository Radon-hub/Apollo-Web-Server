import io.radon.http.parser.BodyBuffer;
import io.radon.http.parser.ChunkedDecoder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
class ChunkedDecoderTest {

    private static final long LIMIT = 1_000;

    private static ByteBuffer bytes(String text) {
        return ByteBuffer.wrap(text.getBytes(StandardCharsets.ISO_8859_1));
    }

    private static String text(BodyBuffer buffer) {
        return StandardCharsets.ISO_8859_1.decode(buffer.view()).toString();
    }

    // ------------------------------------------------------------------- valid

    @Test
    void decodesASingleChunk() {
        ChunkedDecoder decoder = new ChunkedDecoder(LIMIT);
        BodyBuffer out = new BodyBuffer(LIMIT);

        assertEquals(ChunkedDecoder.Result.COMPLETE, decoder.decode(bytes("5\r\nhello\r\n0\r\n\r\n"), out));

        assertEquals("hello", text(out));
    }

    @Test
    void decodesSeveralChunksWithHexSizesInEitherCase() {
        ChunkedDecoder decoder = new ChunkedDecoder(LIMIT);
        BodyBuffer out = new BodyBuffer(LIMIT);

        ChunkedDecoder.Result result = decoder.decode(
                bytes("A\r\n0123456789\r\na\r\nabcdefghij\r\n0005\r\nxyz!!\r\n0\r\n\r\n"), out);

        assertEquals(ChunkedDecoder.Result.COMPLETE, result);
        assertEquals("0123456789abcdefghijxyz!!", text(out));
    }

    @Test
    void anEmptyBodyIsJustTheLastChunk() {
        ChunkedDecoder decoder = new ChunkedDecoder(LIMIT);
        BodyBuffer out = new BodyBuffer(LIMIT);
        assertEquals(ChunkedDecoder.Result.COMPLETE, decoder.decode(bytes("0\r\n\r\n"), out));
        assertEquals(0, out.length());
    }

    @Test
    void stopsExactlyAtTheEndOfTheBodyLeavingTheNextRequestUntouched() {
        ChunkedDecoder decoder = new ChunkedDecoder(LIMIT);
        BodyBuffer out = new BodyBuffer(LIMIT);
        ByteBuffer input = bytes("3\r\nabc\r\n0\r\n\r\nGET /next HTTP/1.1\r\n");

        assertEquals(ChunkedDecoder.Result.COMPLETE, decoder.decode(input, out));

        assertEquals("GET /next HTTP/1.1\r\n", StandardCharsets.ISO_8859_1.decode(input).toString());
    }

    @Test
    void givesTheSameResultWhenSplitAtEveryPosition() {
        String stream = "5\r\nhello\r\n1\r\n \r\n6\r\nworld!\r\n0\r\n\r\n";
        for (int split = 1; split < stream.length(); split++) {
            ChunkedDecoder decoder = new ChunkedDecoder(LIMIT);
            BodyBuffer out = new BodyBuffer(LIMIT);
            ChunkedDecoder.Result result = decoder.decode(bytes(stream.substring(0, split)), out);
            if (result == ChunkedDecoder.Result.NEED_MORE) {
                result = decoder.decode(bytes(stream.substring(split)), out);
            }
            assertEquals(ChunkedDecoder.Result.COMPLETE, result, "split at " + split);
            assertEquals("hello world!", text(out), "split at " + split);
        }
    }

    @Test
    void givesTheSameResultFedOneByteAtATime() {
        String stream = "5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n";
        ChunkedDecoder decoder = new ChunkedDecoder(LIMIT);
        BodyBuffer out = new BodyBuffer(LIMIT);
        ChunkedDecoder.Result result = ChunkedDecoder.Result.NEED_MORE;
        byte[] all = stream.getBytes(StandardCharsets.ISO_8859_1);
        for (int i = 0; i < all.length; i++) {
            assertEquals(ChunkedDecoder.Result.NEED_MORE, result, "finished early at byte " + i);
            result = decoder.decode(ByteBuffer.wrap(all, i, 1), out);
        }
        assertEquals(ChunkedDecoder.Result.COMPLETE, result);
        assertEquals("hello world", text(out));
    }

    @Test
    void canBeResetAndReused() {
        ChunkedDecoder decoder = new ChunkedDecoder(LIMIT);
        BodyBuffer out = new BodyBuffer(LIMIT);
        assertEquals(ChunkedDecoder.Result.ERROR, decoder.decode(bytes("zz\r\n"), out));

        decoder.reset();
        out.clear();

        assertEquals(ChunkedDecoder.Result.COMPLETE, decoder.decode(bytes("2\r\nok\r\n0\r\n\r\n"), out));
        assertEquals("ok", text(out));
    }

    // ----------------------------------------------------------------- rejections

    @Test
    void rejectsEveryMalformedOrOversizedBodyWithTheRightStatus() {
        String sixHundred = "a".repeat(600);
        List<Case> cases = List.of(
                new Case("empty size line", "\r\n0\r\n\r\n", 400),
                new Case("non-hex size", "zz\r\nxx\r\n0\r\n\r\n", 400),
                new Case("chunk extension", "5;ext=1\r\nhello\r\n0\r\n\r\n", 400),
                new Case("bare semicolon extension", "5;\r\nhello\r\n0\r\n\r\n", 400),
                new Case("leading space", " 5\r\nhello\r\n0\r\n\r\n", 400),
                new Case("trailing space", "5 \r\nhello\r\n0\r\n\r\n", 400),
                new Case("plus sign", "+5\r\nhello\r\n0\r\n\r\n", 400),
                new Case("minus sign", "-1\r\nhello\r\n0\r\n\r\n", 400),
                new Case("0x prefix", "0x5\r\nhello\r\n0\r\n\r\n", 400),
                new Case("bare LF after size", "5\nhello\r\n0\r\n\r\n", 400),
                new Case("bare CR after size", "5\rXhello\r\n0\r\n\r\n", 400),
                new Case("LF instead of CRLF after data", "5\r\nhello\n0\r\n\r\n", 400),
                new Case("data longer than declared", "5\r\nhelloX\r\n0\r\n\r\n", 400),
                new Case("CR then junk after data", "5\r\nhello\rX0\r\n\r\n", 400),
                new Case("trailer field present", "0\r\nX-Trailer: y\r\n\r\n", 400),
                new Case("LF-only end", "0\r\n\n", 400),
                new Case("junk after final CR", "0\r\n\rX", 400),
                new Case("17 digit size line", "00000000000000001\r\nx\r\n0\r\n\r\n", 400),
                new Case("size overflows 64 bits", "ffffffffffffffff\r\n", 413),
                new Case("size is Long.MAX_VALUE", "7fffffffffffffff\r\n", 413),
                new Case("single chunk over the limit", "3e9\r\n", 413), // 1001 > 1000
                new Case("two chunks over the limit together", Integer.toHexString(600) + "\r\n" + sixHundred
                        + "\r\n" + Integer.toHexString(600) + "\r\n", 413));
        List<String> problems = new ArrayList<>();
        for (Case c : cases) {
            ChunkedDecoder decoder = new ChunkedDecoder(LIMIT);
            BodyBuffer out = new BodyBuffer(LIMIT);
            ChunkedDecoder.Result result = decoder.decode(bytes(c.input()), out);
            if (result != ChunkedDecoder.Result.ERROR) {
                problems.add(c.name() + ": expected ERROR " + c.status() + " but got " + result);
            } else if (decoder.errorStatus() != c.status()) {
                problems.add(c.name() + ": expected " + c.status() + " but got " + decoder.errorStatus()
                        + " (" + decoder.errorReason() + ")");
            }
        }
        assertEquals(List.of(), problems);
    }

    @Test
    void aBodyExactlyAtTheLimitIsAccepted() {
        ChunkedDecoder decoder = new ChunkedDecoder(LIMIT);
        BodyBuffer out = new BodyBuffer(LIMIT);
        String stream = "3e8\r\n" + "x".repeat(1_000) + "\r\n0\r\n\r\n";
        assertEquals(ChunkedDecoder.Result.COMPLETE, decoder.decode(bytes(stream), out));
        assertEquals(1_000, out.length());
    }

    @Test
    void anOversizedChunkIsRefusedBeforeItsDataIsRead() {
        ChunkedDecoder decoder = new ChunkedDecoder(LIMIT);
        BodyBuffer out = new BodyBuffer(LIMIT);
        ByteBuffer input = bytes("ffff\r\n" + "x".repeat(500));

        assertEquals(ChunkedDecoder.Result.ERROR, decoder.decode(input, out));

        assertEquals(413, decoder.errorStatus());
        assertEquals(0, out.length(), "nothing may be buffered for a chunk that is already known to be too big");
    }

    @Test
    void anErrorIsStickyUntilReset() {
        ChunkedDecoder decoder = new ChunkedDecoder(LIMIT);
        BodyBuffer out = new BodyBuffer(LIMIT);
        assertEquals(ChunkedDecoder.Result.ERROR, decoder.decode(bytes("zz\r\n"), out));
        assertEquals(ChunkedDecoder.Result.ERROR, decoder.decode(bytes("5\r\nhello\r\n0\r\n\r\n"), out));
    }

    @Test
    void survivesMutatedAndRandomInputWithoutExceedingTheLimit() {
        Random random = new Random(777);
        String valid = "5\r\nhello\r\n10\r\n0123456789abcdef\r\n0\r\n\r\n";
        int complete = 0;
        int errors = 0;
        for (int iteration = 0; iteration < 50_000; iteration++) {
            byte[] input;
            if (iteration % 4 == 0) {
                input = new byte[random.nextInt(200)];
                random.nextBytes(input);
            } else {
                input = valid.getBytes(StandardCharsets.ISO_8859_1);
                for (int m = 0, n = 1 + random.nextInt(3); m < n; m++) {
                    input[random.nextInt(input.length)] = (byte) random.nextInt(256);
                }
            }
            ChunkedDecoder decoder = new ChunkedDecoder(64);
            BodyBuffer out = new BodyBuffer(64);
            int offset = 0;
            ChunkedDecoder.Result result = ChunkedDecoder.Result.NEED_MORE;
            while (result == ChunkedDecoder.Result.NEED_MORE && offset < input.length) {
                int piece = Math.min(input.length - offset, 1 + random.nextInt(12));
                ByteBuffer buffer = ByteBuffer.wrap(input, offset, piece);
                result = decoder.decode(buffer, out); // must never throw
                offset += piece - buffer.remaining();
                assertTrue(out.length() <= 64, "decoded past the limit");
            }
            if (result == ChunkedDecoder.Result.COMPLETE) {
                complete++;
            } else if (result == ChunkedDecoder.Result.ERROR) {
                errors++;
                assertTrue(decoder.errorStatus() == 400 || decoder.errorStatus() == 413);
            }
        }
        assertTrue(complete > 500, "fuzzer never produced valid bodies: " + complete);
        assertTrue(errors > 500, "fuzzer never produced invalid bodies: " + errors);
    }

    // -------------------------------------------------------------------- fuzzing

    private record Case(String name, String input, int status) {
    }
}
