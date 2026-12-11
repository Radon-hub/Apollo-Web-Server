package io.radon.http.parser;


import io.radon.http.domain.HttpRequest;
import io.radon.http.domain.HttpVersion;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Incremental, strict parser for an HTTP/1.x request head: the request line and the headers.
 *
 * <p>Feed it whatever bytes arrive with {@link #parse}; it consumes only what belongs to the
 * head and leaves the rest (a body, the next pipelined request) in the buffer. Header names and
 * values are stored as offsets into the parser's own byte array, so parsing allocates nothing in
 * steady state; Strings are created only when an accessor asks for one.
 *
 * <p>Strictness (see docs/05-security.md): only CRLF line endings, no obsolete line folding, no
 * whitespace before the colon, no control characters, exactly one Host header on HTTP/1.1, and
 * any ambiguity about body length (Content-Length with Transfer-Encoding, conflicting
 * Content-Lengths) is rejected rather than guessed. On error {@link #errorStatus()} holds the
 * status the server should answer with before closing the connection.
 *
 * <p>One instance serves one connection: call {@link #reset()} after each request. Not thread-safe.
 */
public final class HttpRequestParser implements HttpRequest {

    /** Outcome of {@link #parse}. */
    public enum Result {
        /** The head is not complete yet; call again when more bytes arrive. */
        NEED_MORE,
        /** The head is complete and the accessors are valid. */
        COMPLETE,
        /** The input is not acceptable; see {@link #errorStatus()}. */
        ERROR
    }

    private enum State { REQUEST_LINE, HEADERS, DONE, ERROR }

    private static final int INITIAL_CAPACITY = 512;
    private static final int SHRINK_THRESHOLD = 4096;
    private static final int MAX_METHOD_LENGTH = 32;
    private static final ByteBuffer NO_BODY = ByteBuffer.allocate(0).asReadOnlyBuffer();
    private static final int HEADER_FIELDS = 4; // nameStart, nameLength, valueStart, valueLength

    private static final boolean[] TOKEN = HttpChars.TOKEN;
    private static final boolean[] REG_NAME = new boolean[256];
    private static final String[] KNOWN_METHODS = {
            "GET", "POST", "PUT", "DELETE", "HEAD", "OPTIONS", "PATCH", "CONNECT", "TRACE"
    };

    static {
        for (int c = 'a'; c <= 'z'; c++) {
            REG_NAME[c] = true;
            REG_NAME[c - 32] = true;
        }
        for (int c = '0'; c <= '9'; c++) {
            REG_NAME[c] = true;
        }
        for (char c : "-._~%!$&'()*+,;=".toCharArray()) {
            REG_NAME[c] = true;
        }
    }

    private final HttpLimits limits;
    private byte[] buf = new byte[INITIAL_CAPACITY];
    private int len; // bytes of the current head held in buf
    private int lineStart; // start of the line being scanned
    private int searchPos; // where to resume looking for the end of that line
    private State state = State.REQUEST_LINE;

    // request line: the method always starts at buf[0]
    private int methodLength;
    private int targetStart;
    private int targetLength;
    private HttpVersion version;
    private String methodText;
    private String targetText;

    // headers: HEADER_FIELDS ints each
    private int[] headers = new int[16 * HEADER_FIELDS];
    private int headerCount;
    private int hostCount;
    private long contentLength = -1;
    private int transferEncodingCount;
    private int transferEncodingStart;
    private int transferEncodingLength;
    private boolean connectionClose;
    private boolean connectionKeepAlive;
    private BodyKind bodyKind = BodyKind.NONE;
    private ByteBuffer body = NO_BODY;

    private int errorStatus;
    private String errorReason;

    public HttpRequestParser() {
        this(HttpLimits.DEFAULT);
    }

    public HttpRequestParser(HttpLimits limits) {
        this.limits = limits;
    }

    // ------------------------------------------------------------------ parsing

    /**
     * Consumes bytes from {@code data} until the head is complete or invalid. Never consumes more
     * than the configured head limit. After {@link Result#COMPLETE} the buffer's position is just
     * past the blank line that ends the head.
     */
    public Result parse(ByteBuffer data) {
        if (state == State.DONE) {
            return Result.COMPLETE;
        }
        if (state == State.ERROR) {
            return Result.ERROR;
        }
        int take = Math.min(data.remaining(), limits.maxHeadBytes() - len);
        if (take > 0) {
            ensureCapacity(len + take);
            data.get(buf, len, take);
            len += take;
        }
        Result result = scan();
        if (result == Result.COMPLETE) {
            data.position(data.position() - (len - lineStart)); // give back what is not ours
            len = lineStart;
        } else if (result == Result.NEED_MORE && len >= limits.maxHeadBytes()) {
            fail(state == State.REQUEST_LINE ? 414 : 431, "request head too large");
            return Result.ERROR;
        }
        return result;
    }

    /** Prepares for the next request on the same connection (keep-alive). */
    public void reset() {
        state = State.REQUEST_LINE;
        len = 0;
        lineStart = 0;
        searchPos = 0;
        methodLength = 0;
        targetStart = 0;
        targetLength = 0;
        version = null;
        methodText = null;
        targetText = null;
        headerCount = 0;
        hostCount = 0;
        contentLength = -1;
        transferEncodingCount = 0;
        connectionClose = false;
        connectionKeepAlive = false;
        bodyKind = BodyKind.NONE;
        body = NO_BODY;
        errorStatus = 0;
        errorReason = null;
        if (buf.length > SHRINK_THRESHOLD) {
            buf = new byte[INITIAL_CAPACITY]; // one oversized request must not bloat the connection forever
        }
        if (headers.length > 32 * HEADER_FIELDS) {
            headers = new int[16 * HEADER_FIELDS];
        }
    }

    private Result scan() {
        while (true) {
            int eol = findLineEnd();
            if (eol == -2) {
                return Result.ERROR;
            }
            if (eol == -1) {
                if (state == State.REQUEST_LINE && len - lineStart > limits.maxRequestLineBytes()) {
                    fail(414, "request line too long");
                    return Result.ERROR;
                }
                return Result.NEED_MORE;
            }
            if (state == State.REQUEST_LINE) {
                if (eol - lineStart > limits.maxRequestLineBytes()) {
                    fail(414, "request line too long");
                    return Result.ERROR;
                }
                if (!parseRequestLine(lineStart, eol)) {
                    return Result.ERROR;
                }
                state = State.HEADERS;
            } else if (eol == lineStart) { // blank line: end of the head
                lineStart = eol + 2;
                searchPos = lineStart;
                return finishHead() ? Result.COMPLETE : Result.ERROR;
            } else if (!parseHeaderLine(lineStart, eol)) {
                return Result.ERROR;
            }
            lineStart = eol + 2;
            searchPos = lineStart;
        }
    }

    /**
     * Finds the CR of the next CRLF. Returns -1 when the line is not complete yet and -2 on a bare
     * CR or LF, which is rejected: lenient line endings are a request-smuggling ingredient.
     */
    private int findLineEnd() {
        for (int i = searchPos; i < len; i++) {
            byte b = buf[i];
            if (b == '\r') {
                if (i + 1 >= len) {
                    searchPos = i; // need one more byte to see whether an LF follows
                    return -1;
                }
                if (buf[i + 1] != '\n') {
                    fail(400, "bare CR in request head");
                    return -2;
                }
                return i;
            }
            if (b == '\n') {
                fail(400, "bare LF in request head");
                return -2;
            }
        }
        searchPos = len;
        return -1;
    }

    // ------------------------------------------------------------ request line

    private boolean parseRequestLine(int start, int end) {
        int sp1 = indexOf(' ', start, end);
        if (sp1 < 0) {
            return fail(400, "malformed request line");
        }
        if (sp1 == start) {
            return fail(400, "empty method");
        }
        methodLength = sp1 - start;
        if (methodLength > MAX_METHOD_LENGTH) {
            return fail(501, "method too long");
        }
        for (int i = start; i < sp1; i++) {
            if (!TOKEN[buf[i] & 0xFF]) {
                return fail(400, "invalid character in method");
            }
        }
        int sp2 = indexOf(' ', sp1 + 1, end);
        if (sp2 < 0) {
            return fail(400, "missing HTTP version");
        }
        targetStart = sp1 + 1;
        targetLength = sp2 - targetStart;
        if (targetLength == 0) {
            return fail(400, "empty request target");
        }
        if (!parseVersion(sp2 + 1, end)) {
            return false;
        }
        return validateTarget(targetStart, targetStart + targetLength);
    }

    private boolean parseVersion(int start, int end) {
        if (matches(start, end, "HTTP/1.1")) {
            version = HttpVersion.HTTP_1_1;
            return true;
        }
        if (matches(start, end, "HTTP/1.0")) {
            version = HttpVersion.HTTP_1_0;
            return true;
        }
        boolean wellFormed = end - start == 8
                && matches(start, start + 5, "HTTP/")
                && isDigit(buf[start + 5])
                && buf[start + 6] == '.'
                && isDigit(buf[start + 7]);
        return wellFormed ? fail(505, "HTTP version not supported") : fail(400, "malformed HTTP version");
    }

    private boolean validateTarget(int start, int end) {
        for (int i = start; i < end; i++) {
            int b = buf[i] & 0xFF;
            if (b <= 0x20 || b >= 0x7F || b == '#') {
                return fail(400, "invalid character in request target");
            }
            if (b == '%') {
                if (i + 2 >= end || !isHex(buf[i + 1]) || !isHex(buf[i + 2])) {
                    return fail(400, "invalid percent-encoding in request target");
                }
                if (buf[i + 1] == '0' && buf[i + 2] == '0') {
                    return fail(400, "encoded NUL in request target");
                }
                i += 2;
            }
        }
        boolean connect = methodIs("CONNECT");
        byte first = buf[start];
        if (first == '/') { // origin-form
            return !connect ? true : fail(400, "CONNECT requires authority-form");
        }
        if (first == '*') { // asterisk-form
            return end - start == 1 && methodIs("OPTIONS") ? true : fail(400, "invalid asterisk-form target");
        }
        if (connect) { // authority-form
            return validHostPort(start, end - start, true) ? true : fail(400, "invalid authority-form target");
        }
        int schemeLength = matchesIgnoreCase(start, end, "http://") ? 7 : matchesIgnoreCase(start, end, "https://") ? 8 : 0;
        if (schemeLength == 0) {
            return fail(400, "unsupported request target form");
        }
        int authorityStart = start + schemeLength;
        int authorityEnd = authorityStart;
        while (authorityEnd < end && buf[authorityEnd] != '/' && buf[authorityEnd] != '?') {
            authorityEnd++;
        }
        return validHostPort(authorityStart, authorityEnd - authorityStart, false)
                ? true
                : fail(400, "invalid authority in absolute-form target");
    }

    // ----------------------------------------------------------------- headers

    private boolean parseHeaderLine(int start, int end) {
        if (buf[start] == ' ' || buf[start] == '\t') {
            return fail(400, "obsolete line folding is not allowed");
        }
        int colon = indexOf(':', start, end);
        if (colon < 0) {
            return fail(400, "header line without a colon");
        }
        if (colon == start) {
            return fail(400, "empty header name");
        }
        for (int i = start; i < colon; i++) {
            if (!TOKEN[buf[i] & 0xFF]) { // also rejects whitespace before the colon
                return fail(400, "invalid character in header name");
            }
        }
        int valueStart = colon + 1;
        while (valueStart < end && (buf[valueStart] == ' ' || buf[valueStart] == '\t')) {
            valueStart++;
        }
        int valueEnd = end;
        while (valueEnd > valueStart && (buf[valueEnd - 1] == ' ' || buf[valueEnd - 1] == '\t')) {
            valueEnd--;
        }
        for (int i = valueStart; i < valueEnd; i++) {
            int b = buf[i] & 0xFF;
            if ((b < 0x20 && b != '\t') || b == 0x7F) {
                return fail(400, "control character in header value");
            }
        }
        if (headerCount >= limits.maxHeaderCount()) {
            return fail(431, "too many header fields");
        }
        int nameLength = colon - start;
        if (nameLength == 4 && nameEquals(start, nameLength, "host")) {
            hostCount++;
            if (hostCount > 1) {
                return fail(400, "multiple Host headers");
            }
            if (!validHostPort(valueStart, valueEnd - valueStart, false)) {
                return fail(400, "invalid Host header");
            }
        } else if (nameLength == 14 && nameEquals(start, nameLength, "content-length")) {
            if (!recordContentLength(valueStart, valueEnd)) {
                return false;
            }
        } else if (nameLength == 17 && nameEquals(start, nameLength, "transfer-encoding")) {
            transferEncodingCount++;
            if (transferEncodingCount > 1) {
                return fail(400, "multiple Transfer-Encoding headers");
            }
            transferEncodingStart = valueStart;
            transferEncodingLength = valueEnd - valueStart;
        } else if (nameLength == 10 && nameEquals(start, nameLength, "connection")) {
            scanConnectionTokens(valueStart, valueEnd);
        }
        if (headers.length < (headerCount + 1) * HEADER_FIELDS) {
            headers = Arrays.copyOf(headers, headers.length * 2);
        }
        int slot = headerCount * HEADER_FIELDS;
        headers[slot] = start;
        headers[slot + 1] = nameLength;
        headers[slot + 2] = valueStart;
        headers[slot + 3] = valueEnd - valueStart;
        headerCount++;
        return true;
    }

    private boolean recordContentLength(int start, int end) {
        if (start == end) {
            return fail(400, "empty Content-Length");
        }
        long value = 0;
        boolean overflow = false;
        for (int i = start; i < end; i++) {
            int digit = buf[i] - '0';
            if (digit < 0 || digit > 9) {
                return fail(400, "invalid Content-Length"); // rejects signs, spaces, hex, lists
            }
            if (value > (Long.MAX_VALUE - digit) / 10) {
                overflow = true;
            } else {
                value = value * 10 + digit;
            }
        }
        if (overflow || value > limits.maxBodyBytes()) {
            return fail(413, "Content-Length exceeds the body limit");
        }
        if (contentLength >= 0 && contentLength != value) {
            return fail(400, "conflicting Content-Length headers");
        }
        contentLength = value;
        return true;
    }

    private boolean finishHead() {
        if (version == HttpVersion.HTTP_1_1 && hostCount != 1) {
            return fail(400, "HTTP/1.1 requires exactly one Host header");
        }
        if (transferEncodingCount > 0) {
            if (contentLength >= 0) {
                return fail(400, "both Content-Length and Transfer-Encoding present");
            }
            if (version == HttpVersion.HTTP_1_0) {
                return fail(400, "Transfer-Encoding is not allowed in HTTP/1.0");
            }
            if (!checkTransferEncoding()) {
                return false;
            }
            bodyKind = BodyKind.CHUNKED;
        } else if (contentLength > 0) {
            bodyKind = BodyKind.CONTENT_LENGTH;
        } else {
            bodyKind = BodyKind.NONE;
            contentLength = 0;
        }
        state = State.DONE;
        return true;
    }

    /** Only a lone "chunked" is supported. Other codings give 501; a non-final or repeated chunked gives 400. */
    private boolean checkTransferEncoding() {
        int tokens = 0;
        int chunkedTokens = 0;
        boolean lastIsChunked = false;
        int i = transferEncodingStart;
        int end = transferEncodingStart + transferEncodingLength;
        while (i <= end) {
            int comma = indexOf(',', i, end);
            int tokenEnd = comma < 0 ? end : comma;
            int s = i;
            while (s < tokenEnd && (buf[s] == ' ' || buf[s] == '\t')) {
                s++;
            }
            int e = tokenEnd;
            while (e > s && (buf[e - 1] == ' ' || buf[e - 1] == '\t')) {
                e--;
            }
            if (s == e) {
                return fail(400, "empty transfer coding");
            }
            tokens++;
            lastIsChunked = e - s == 7 && matchesIgnoreCase(s, e, "chunked");
            if (lastIsChunked) {
                chunkedTokens++;
            }
            if (comma < 0) {
                break;
            }
            i = comma + 1;
        }
        if (!lastIsChunked || chunkedTokens != 1) {
            return fail(400, "chunked must be the final transfer coding, exactly once");
        }
        return tokens == 1 ? true : fail(501, "unsupported transfer coding");
    }

    // ----------------------------------------------------------------- results

    /** The error status to answer with (400, 413, 414, 431, 501 or 505). Valid after {@link Result#ERROR}. */
    public int errorStatus() {
        return errorStatus;
    }

    /** Short constant reason, for logs only. Never echo request bytes back to the client. */
    public String errorReason() {
        return errorReason;
    }

    public String method() {
        requireComplete();
        if (methodText == null) {
            methodText = decodeMethod();
        }
        return methodText;
    }

    /** The raw request target exactly as sent (not decoded, not normalized). */
    public String target() {
        requireComplete();
        if (targetText == null) {
            targetText = new String(buf, targetStart, targetLength, StandardCharsets.ISO_8859_1);
        }
        return targetText;
    }

    public HttpVersion version() {
        requireComplete();
        return version;
    }

    public int headerCount() {
        requireComplete();
        return headerCount;
    }

    public String headerName(int index) {
        requireComplete();
        int slot = slot(index);
        return new String(buf, headers[slot], headers[slot + 1], StandardCharsets.ISO_8859_1);
    }

    public String headerValue(int index) {
        requireComplete();
        int slot = slot(index);
        return new String(buf, headers[slot + 2], headers[slot + 3], StandardCharsets.ISO_8859_1);
    }

    /** Index of the first header with this name (case-insensitive), or -1. Allocates nothing. */
    public int indexOfHeader(String name) {
        requireComplete();
        for (int i = 0; i < headerCount; i++) {
            int slot = i * HEADER_FIELDS;
            if (headers[slot + 1] == name.length() && nameEquals(headers[slot], headers[slot + 1], name)) {
                return i;
            }
        }
        return -1;
    }

    /** Value of the first header with this name (case-insensitive), or null. */
    public String header(String name) {
        int index = indexOfHeader(name);
        return index < 0 ? null : headerValue(index);
    }

    /**
     * Whether the connection may be reused after this request: HTTP/1.1 unless "Connection: close",
     * HTTP/1.0 only with "Connection: keep-alive". "close" wins if both appear.
     */
    public boolean keepAlive() {
        requireComplete();
        if (connectionClose) {
            return false;
        }
        return version == HttpVersion.HTTP_1_1 || connectionKeepAlive;
    }

    /**
     * Attaches the decoded body for the handler. Called by the connection handler once the body is complete.
     */
    void body(ByteBuffer body) {
        this.body = body;
    }

    public ByteBuffer body() {
        requireComplete();
        return body.duplicate(); // a fresh read-only view each time; the duplicate of a read-only buffer is read-only
    }

    public BodyKind bodyKind() {
        requireComplete();
        return bodyKind;
    }

    /** The declared body length for {@link BodyKind#CONTENT_LENGTH}; 0 for no body; -1 for chunked. */
    public long contentLength() {
        requireComplete();
        return bodyKind == BodyKind.CHUNKED ? -1 : contentLength;
    }

    // ----------------------------------------------------------------- helpers

    /** Looks for the "close" and "keep-alive" tokens in a comma-separated Connection value. */
    private void scanConnectionTokens(int start, int end) {
        int i = start;
        while (i <= end) {
            int comma = indexOf(',', i, end);
            int tokenEnd = comma < 0 ? end : comma;
            int s = i;
            while (s < tokenEnd && (buf[s] == ' ' || buf[s] == '\t')) {
                s++;
            }
            int e = tokenEnd;
            while (e > s && (buf[e - 1] == ' ' || buf[e - 1] == '\t')) {
                e--;
            }
            if (e - s == 5 && matchesIgnoreCase(s, e, "close")) {
                connectionClose = true;
            } else if (e - s == 10 && matchesIgnoreCase(s, e, "keep-alive")) {
                connectionKeepAlive = true;
            }
            if (comma < 0) {
                break;
            }
            i = comma + 1;
        }
    }

    private boolean fail(int status, String reason) {
        state = State.ERROR;
        errorStatus = status;
        errorReason = reason;
        return false;
    }

    private void requireComplete() {
        if (state != State.DONE) {
            throw new IllegalStateException("request head is not complete");
        }
    }

    private int slot(int index) {
        if (index < 0 || index >= headerCount) {
            throw new IndexOutOfBoundsException("header index " + index);
        }
        return index * HEADER_FIELDS;
    }

    private void ensureCapacity(int needed) {
        if (buf.length < needed) {
            buf = Arrays.copyOf(buf, Math.max(needed, Math.min(limits.maxHeadBytes(), buf.length * 2)));
        }
    }

    private String decodeMethod() {
        for (String known : KNOWN_METHODS) {
            if (known.length() == methodLength && matches(0, methodLength, known)) {
                return known; // shared constant: no allocation for the common methods
            }
        }
        return new String(buf, 0, methodLength, StandardCharsets.ISO_8859_1);
    }

    private boolean methodIs(String method) {
        return methodLength == method.length() && matches(0, methodLength, method);
    }

    private int indexOf(char c, int from, int to) {
        for (int i = from; i < to; i++) {
            if (buf[i] == c) {
                return i;
            }
        }
        return -1;
    }

    private int lastIndexOf(char c, int from, int to) {
        for (int i = to - 1; i >= from; i--) {
            if (buf[i] == c) {
                return i;
            }
        }
        return -1;
    }

    /** Exact (case-sensitive) comparison of buf[start, end) with an ASCII string. */
    private boolean matches(int start, int end, String text) {
        if (end - start != text.length()) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            if (buf[start + i] != text.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    /** Case-insensitive prefix test: does buf[start, end) begin with the ASCII prefix? */
    private boolean matchesIgnoreCase(int start, int end, String prefix) {
        if (end - start < prefix.length()) {
            return false;
        }
        for (int i = 0; i < prefix.length(); i++) {
            if (lower(buf[start + i]) != lower(prefix.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private boolean nameEquals(int start, int length, String name) {
        if (length != name.length()) {
            return false;
        }
        for (int i = 0; i < length; i++) {
            if (lower(buf[start + i]) != lower(name.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static int lower(int c) {
        return c >= 'A' && c <= 'Z' ? c + 32 : c;
    }

    private static boolean isDigit(int c) {
        return c >= '0' && c <= '9';
    }

    private static boolean isHex(int c) {
        return isDigit(c) || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    /** host or host:port (reg-name, IPv4, or bracketed IPv6). Userinfo is rejected on purpose. */
    private boolean validHostPort(int start, int length, boolean requirePort) {
        if (length == 0) {
            return false;
        }
        int end = start + length;
        int hostEnd;
        if (buf[start] == '[') {
            int close = indexOf(']', start, end);
            if (close < 0 || close == start + 1) {
                return false;
            }
            for (int i = start + 1; i < close; i++) {
                if (!isHex(buf[i]) && buf[i] != ':' && buf[i] != '.') {
                    return false;
                }
            }
            hostEnd = close + 1;
        } else {
            int colon = lastIndexOf(':', start, end);
            hostEnd = colon >= 0 ? colon : end;
            if (hostEnd == start) {
                return false;
            }
            for (int i = start; i < hostEnd; i++) {
                if (!REG_NAME[buf[i] & 0xFF]) {
                    return false;
                }
            }
        }
        if (hostEnd == end) {
            return !requirePort;
        }
        if (buf[hostEnd] != ':') {
            return false;
        }
        int digits = end - hostEnd - 1;
        if (digits < 1 || digits > 5) {
            return false;
        }
        int port = 0;
        for (int i = hostEnd + 1; i < end; i++) {
            if (!isDigit(buf[i])) {
                return false;
            }
            port = port * 10 + (buf[i] - '0');
        }
        return port <= 65_535;
    }
}
