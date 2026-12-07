package io.radon.http.parser;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/** The {@code Date} header line, formatted at most once per second however many responses are sent. */
public final class HttpDate {

    private record Cached(long epochSecond, byte[] line) {}

    // IMF-fixdate: two-digit day, unlike DateTimeFormatter.RFC_1123_DATE_TIME
    private static final DateTimeFormatter FORMAT =
            DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC);

    private static volatile Cached cached = new Cached(Long.MIN_VALUE, new byte[0]);

    /** "Date: Sun, 06 Nov 1994 08:49:37 GMT\r\n" for the current second. */
    public static byte[] headerLine() {
        long now = System.currentTimeMillis() / 1000;
        Cached current = cached;
        if (current.epochSecond() != now) {
            byte[] line = ("Date: " + format(now) + "\r\n").getBytes(StandardCharsets.US_ASCII);
            current = new Cached(now, line);
            cached = current; // racing loops may both format once; harmless
        }
        return current.line();
    }

    public static String format(long epochSecond) {
        return FORMAT.format(Instant.ofEpochSecond(epochSecond));
    }

    private HttpDate() {}
}
