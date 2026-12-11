package io.radon.http.parser;


import java.nio.ByteBuffer;

/**
 * Incremental, strict decoder for a chunked request body.
 *
 * <p>Accepted: {@code HEXDIG+ CRLF data CRLF} chunks and a final {@code 0 CRLF CRLF}. Rejected with a
 * status instead of tolerated (see ADR-010): chunk extensions, trailer fields, bare CR or LF, any
 * whitespace or sign in the size line, size lines longer than 16 digits, and a total decoded size
 * above the limit. It consumes input only up to the end of the body and leaves what follows (the
 * next pipelined request) in the buffer.
 */
public final class ChunkedDecoder {

    private static final int MAX_SIZE_DIGITS = 16;
    private final long limit;
    private State state = State.SIZE;
    private long size;
    private int sizeDigits;
    private long chunkRemaining;
    private long total;
    private int errorStatus;
    private String errorReason;
    public ChunkedDecoder(long limit) {
        this.limit = limit;
    }

    private static int hexValue(int b) {
        if (b >= '0' && b <= '9') {
            return b - '0';
        }
        if (b >= 'a' && b <= 'f') {
            return b - 'a' + 10;
        }
        if (b >= 'A' && b <= 'F') {
            return b - 'A' + 10;
        }
        return -1;
    }

    public void reset() {
        state = State.SIZE;
        size = 0;
        sizeDigits = 0;
        chunkRemaining = 0;
        total = 0;
        errorStatus = 0;
        errorReason = null;
    }

    public int errorStatus() {
        return errorStatus;
    }

    public String errorReason() {
        return errorReason;
    }

    /**
     * Decodes from {@code in} into {@code out}, consuming input until the body ends, more is needed, or it is invalid.
     */
    public Result decode(ByteBuffer in, BodyBuffer out) {
        while (in.hasRemaining()) {
            switch (state) {
                case SIZE -> {
                    byte b = in.get();
                    int digit = hexValue(b);
                    if (digit >= 0) {
                        if (++sizeDigits > MAX_SIZE_DIGITS) {
                            return fail(400, "chunk size line too long");
                        }
                        if (size > (Long.MAX_VALUE >> 4)) {
                            return fail(413, "chunk size too large");
                        }
                        size = size * 16 + digit;
                    } else if (b == '\r' && sizeDigits > 0) {
                        state = State.SIZE_LF;
                    } else {
                        // covers extensions (';'), whitespace, signs, an empty size and a bare LF
                        return fail(400, b == '\n' ? "bare LF in chunk size line" : "invalid chunk size line");
                    }
                }
                case SIZE_LF -> {
                    if (in.get() != '\n') {
                        return fail(400, "bare CR in chunk size line");
                    }
                    if (size > limit - total) {
                        return fail(413, "request body exceeds the limit");
                    }
                    if (size == 0) {
                        state = State.FINAL_CR;
                    } else {
                        chunkRemaining = size;
                        state = State.DATA;
                    }
                }
                case DATA -> {
                    int count = (int) Math.min(in.remaining(), chunkRemaining);
                    if (!out.append(in, count)) {
                        return fail(413, "request body exceeds the limit");
                    }
                    total += count;
                    chunkRemaining -= count;
                    if (chunkRemaining == 0) {
                        state = State.DATA_CR;
                    }
                }
                case DATA_CR -> {
                    if (in.get() != '\r') {
                        return fail(400, "missing CRLF after chunk data");
                    }
                    state = State.DATA_LF;
                }
                case DATA_LF -> {
                    if (in.get() != '\n') {
                        return fail(400, "missing CRLF after chunk data");
                    }
                    size = 0;
                    sizeDigits = 0;
                    state = State.SIZE;
                }
                case FINAL_CR -> {
                    if (in.get() != '\r') {
                        return fail(400, "trailer fields are not supported");
                    }
                    state = State.FINAL_LF;
                }
                case FINAL_LF -> {
                    if (in.get() != '\n') {
                        return fail(400, "malformed end of chunked body");
                    }
                    state = State.DONE;
                    return Result.COMPLETE;
                }
                case DONE -> {
                    return Result.COMPLETE;
                }
                case ERROR -> {
                    return Result.ERROR;
                }
            }
        }
        return state == State.DONE ? Result.COMPLETE : Result.NEED_MORE;
    }

    private Result fail(int status, String reason) {
        state = State.ERROR;
        errorStatus = status;
        errorReason = reason;
        return Result.ERROR;
    }

    public enum Result {NEED_MORE, COMPLETE, ERROR}

    private enum State {SIZE, SIZE_LF, DATA, DATA_CR, DATA_LF, FINAL_CR, FINAL_LF, DONE, ERROR}
}

