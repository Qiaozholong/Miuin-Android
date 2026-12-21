package dev.miuin.app;

import java.io.IOException;

/**
 * Failure of a native web tool carrying only a user-safe Chinese message. The message never
 * contains URLs, queries, response bytes, keys or low-level exception text.
 */
final class WebException extends IOException {

    static final int KIND_GENERIC = 0;
    static final int KIND_CANCELLED = 1;
    static final int KIND_REDIRECT = 2;

    final int kind;

    WebException(String safeMessage) {
        this(KIND_GENERIC, safeMessage);
    }

    WebException(int kind, String safeMessage) {
        super(safeMessage == null ? "网络请求失败。" : safeMessage);
        this.kind = kind;
    }

    @Override
    public synchronized Throwable fillInStackTrace() {
        // No stack trace data is needed and none must leak.
        return this;
    }
}
