package dev.miuin.preview;

/**
 * Shared limits and validation helpers for the Miuin JS sandbox.
 * Pure Java 8 (no Android dependencies) so the execution core is directly testable on JVM.
 */
public final class SandboxLimits {

    /** Maximum UTF-8 byte length of user script function body (8 KiB). */
    public static final int MAX_CODE_BYTES = 8 * 1024;

    /** Maximum UTF-8 byte length of input JSON text (64 KiB). */
    public static final int MAX_INPUT_BYTES = 64 * 1024;

    /** Maximum UTF-8 byte length of serialized output JSON value (64 KiB). */
    public static final int MAX_OUTPUT_BYTES = 64 * 1024;

    /** Maximum ASCII length of a request ID. */
    public static final int MAX_ID_LENGTH = 64;

    /** Default script execution timeout in milliseconds (3 seconds). */
    public static final long DEFAULT_TIMEOUT_MS = 3_000L;

    /** Minimum allowed execution timeout in milliseconds. */
    public static final long MIN_TIMEOUT_MS = 20L;

    /** Maximum allowed execution timeout in milliseconds. */
    public static final long MAX_TIMEOUT_MS = 30_000L;

    /** Maximum nesting depth for input and output JSON structures. */
    public static final int MAX_JSON_DEPTH = 64;

    /** Maximum Rhino interpreter call stack depth. */
    public static final int MAX_INTERPRETER_STACK_DEPTH = 256;

    /** Rhino bytecode instruction interval between timeout/cancel checks. */
    public static final int INSTRUCTION_OBSERVER_THRESHOLD = 5_000;

    /** Maximum character count kept from a sanitized script error message. */
    public static final int MAX_ERROR_DETAIL_CHARS = 160;

    /** Maximum queued tasks per SandboxClient to prevent unbounded memory growth. */
    public static final int MAX_PENDING_TASKS = 32;

    private SandboxLimits() {
    }

    /**
     * Validates task ID against ^[A-Za-z0-9_-]{1,64}$.
     */
    public static boolean isValidTaskId(String id) {
        if (id == null) {
            return false;
        }
        int len = id.length();
        if (len < 1 || len > MAX_ID_LENGTH) {
            return false;
        }
        for (int i = 0; i < len; i++) {
            char c = id.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '_'
                    || c == '-';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    /**
     * Computes exact UTF-8 encoded byte length of a CharSequence without allocating a byte array.
     */
    public static int utf8ByteLength(CharSequence text) {
        if (text == null) {
            return 0;
        }
        int bytes = 0;
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (c < 0x80) {
                bytes += 1;
            } else if (c < 0x800) {
                bytes += 2;
            } else if (Character.isHighSurrogate(c)
                    && i + 1 < len
                    && Character.isLowSurrogate(text.charAt(i + 1))) {
                bytes += 4;
                i++;
            } else {
                bytes += 3;
            }
        }
        return bytes;
    }

    /**
     * Checks whether the UTF-8 byte length of {@code text} exceeds {@code maxBytes},
     * short-circuiting immediately to avoid scanning adversarial huge strings.
     */
    public static boolean exceedsUtf8Bytes(CharSequence text, int maxBytes) {
        if (text == null) {
            return false;
        }
        int len = text.length();
        // Even all-ASCII strings take at least 1 byte per char (or 2 bytes per surrogate pair, i.e., >= len/2).
        if (len / 2 > maxBytes) {
            return true;
        }
        int bytes = 0;
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (c < 0x80) {
                bytes += 1;
            } else if (c < 0x800) {
                bytes += 2;
            } else if (Character.isHighSurrogate(c)
                    && i + 1 < len
                    && Character.isLowSurrogate(text.charAt(i + 1))) {
                bytes += 4;
                i++;
            } else {
                bytes += 3;
            }
            if (bytes > maxBytes) {
                return true;
            }
        }
        return false;
    }

    public static long clampTimeoutMs(long timeoutMs) {
        if (timeoutMs <= 0L) {
            return DEFAULT_TIMEOUT_MS;
        }
        if (timeoutMs < MIN_TIMEOUT_MS) {
            return MIN_TIMEOUT_MS;
        }
        if (timeoutMs > MAX_TIMEOUT_MS) {
            return MAX_TIMEOUT_MS;
        }
        return timeoutMs;
    }
}
