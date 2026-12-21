package dev.miuin.app;

/**
 * Pure-Java Server-Sent Events line parser (WHATWG event-stream subset).
 * Handles multi-line data fields, comments, CR/LF endings, and blank-line dispatch.
 */
final class SseParser {

    interface Sink {
        void onData(String data);
    }

    private final StringBuilder data = new StringBuilder();
    private boolean hasData = false;
    private boolean firstLine = true;

    void feedLine(String line, Sink sink) {
        if (line == null) {
            return;
        }
        if (firstLine) {
            firstLine = false;
            if (line.startsWith("\uFEFF")) {
                line = line.substring(1);
            }
        }
        if (line.endsWith("\r")) {
            line = line.substring(0, line.length() - 1);
        }
        if (line.isEmpty()) {
            dispatch(sink);
            return;
        }
        if (line.charAt(0) == ':') {
            return; // comment / keepalive
        }
        int colon = line.indexOf(':');
        String field;
        String value;
        if (colon < 0) {
            field = line;
            value = "";
        } else {
            field = line.substring(0, colon);
            value = line.substring(colon + 1);
            if (value.startsWith(" ")) {
                value = value.substring(1);
            }
        }
        if ("data".equals(field)) {
            if (hasData) {
                data.append('\n');
            }
            data.append(value);
            hasData = true;
        }
        // event/id/retry fields are intentionally ignored.
    }

    void end(Sink sink) {
        dispatch(sink);
    }

    private void dispatch(Sink sink) {
        if (hasData) {
            String payload = data.toString();
            data.setLength(0);
            hasData = false;
            if (sink != null) {
                sink.onData(payload);
            }
        }
    }
}
