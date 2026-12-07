package io.radon.http.parser;

/** Character classes shared by the request parser and the response builder. */
public final class HttpChars {

    /** RFC 9110 "tchar": the characters allowed in methods and header names. */
    public static final boolean[] TOKEN = new boolean[256];

    static {
        for (int c = 'a'; c <= 'z'; c++) {
            TOKEN[c] = true;
            TOKEN[c - 32] = true;
        }
        for (int c = '0'; c <= '9'; c++) {
            TOKEN[c] = true;
        }
        for (char c : "!#$%&'*+-.^_`|~".toCharArray()) {
            TOKEN[c] = true;
        }
    }

    public static boolean isToken(String s) {
        if (s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c > 0xFF || !TOKEN[c]) {
                return false;
            }
        }
        return true;
    }

    /** Output side is stricter than input: printable ASCII and tab only, so no CR, LF, NUL or 8-bit text. */
    public static boolean isSafeHeaderValue(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\t' && (c < 0x20 || c >= 0x7F)) {
                return false;
            }
        }
        return true;
    }

    private HttpChars() {}
}
