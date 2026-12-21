package dev.miuin.runtime;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal strict JSON codec for the Runtime workspace tool boundary (zero {@code android.*}
 * dependencies, runs on desktop JVM and Android).
 *
 * <p>Supports JSON objects, arrays, strings, integers (no fractions/exponents), booleans, and
 * null. Enforces bounded input length, nesting depth, string length, collection sizes, unique
 * object keys, and rejects trailing data or malformed escapes. Used for both incoming tool
 * arguments and outgoing success results.
 */
final class WorkspaceJson {

    static final class ParseException extends Exception {
        private static final long serialVersionUID = 1L;

        ParseException(String message) {
            super(message);
        }
    }

    static final int MAX_DEPTH = 16;
    static final int MAX_INPUT_CHARS = 420 * 1024;
    static final int MAX_STRING_CHARS = 256 * 1024;
    static final int MAX_OBJECT_KEYS = 64;
    static final int MAX_ARRAY_ITEMS = 1024;

    private WorkspaceJson() {
    }

    static Object parse(String text) throws ParseException {
        if (text == null) {
            throw new ParseException("input is null");
        }
        if (text.length() > MAX_INPUT_CHARS) {
            throw new ParseException("input too large");
        }
        Parser parser = new Parser(text);
        parser.skipWhitespace();
        Object value = parser.parseValue(0);
        parser.skipWhitespace();
        if (parser.pos != text.length()) {
            throw new ParseException("trailing data after JSON value");
        }
        return value;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> parseObject(String text) throws ParseException {
        Object value = parse(text);
        if (!(value instanceof Map)) {
            throw new ParseException("expected JSON object");
        }
        return (Map<String, Object>) value;
    }

    static String stringify(Object value) {
        StringBuilder builder = new StringBuilder();
        writeValue(builder, value);
        return builder.toString();
    }

    private static void writeValue(StringBuilder out, Object value) {
        if (value == null) {
            out.append("null");
        } else if (value instanceof String) {
            writeString(out, (String) value);
        } else if (value instanceof Boolean) {
            out.append(((Boolean) value).booleanValue() ? "true" : "false");
        } else if (value instanceof Integer || value instanceof Long) {
            out.append(value.toString());
        } else if (value instanceof Map) {
            out.append('{');
            boolean first = true;
            for (Object rawEntry : ((Map<?, ?>) value).entrySet()) {
                Map.Entry<?, ?> entry = (Map.Entry<?, ?>) rawEntry;
                if (!(entry.getKey() instanceof String)) {
                    throw new IllegalArgumentException("object key must be a string");
                }
                if (!first) {
                    out.append(',');
                }
                first = false;
                writeString(out, (String) entry.getKey());
                out.append(':');
                writeValue(out, entry.getValue());
            }
            out.append('}');
        } else if (value instanceof List) {
            out.append('[');
            boolean first = true;
            for (Object item : (List<?>) value) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                writeValue(out, item);
            }
            out.append(']');
        } else {
            throw new IllegalArgumentException("unsupported JSON value type");
        }
    }

    private static void writeString(StringBuilder out, String value) {
        out.append('"');
        int length = value.length();
        for (int i = 0; i < length; i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"':
                    out.append("\\\"");
                    break;
                case '\\':
                    out.append("\\\\");
                    break;
                case '\b':
                    out.append("\\b");
                    break;
                case '\f':
                    out.append("\\f");
                    break;
                case '\n':
                    out.append("\\n");
                    break;
                case '\r':
                    out.append("\\r");
                    break;
                case '\t':
                    out.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        out.append("\\u");
                        appendHex4(out, c);
                    } else {
                        out.append(c);
                    }
                    break;
            }
        }
        out.append('"');
    }

    private static void appendHex4(StringBuilder out, int value) {
        final String hex = "0123456789abcdef";
        out.append(hex.charAt((value >>> 12) & 0xF));
        out.append(hex.charAt((value >>> 8) & 0xF));
        out.append(hex.charAt((value >>> 4) & 0xF));
        out.append(hex.charAt(value & 0xF));
    }

    private static final class Parser {
        private final String source;
        private int pos;

        Parser(String source) {
            this.source = source;
        }

        void skipWhitespace() {
            while (pos < source.length()) {
                char c = source.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        Object parseValue(int depth) throws ParseException {
            if (depth > MAX_DEPTH) {
                throw new ParseException("nesting too deep");
            }
            if (pos >= source.length()) {
                throw new ParseException("unexpected end of JSON");
            }
            char c = source.charAt(pos);
            if (c == '{') {
                return parseObject(depth);
            }
            if (c == '[') {
                return parseArray(depth);
            }
            if (c == '"') {
                return parseString();
            }
            if (c == 't') {
                expectLiteral("true");
                return Boolean.TRUE;
            }
            if (c == 'f') {
                expectLiteral("false");
                return Boolean.FALSE;
            }
            if (c == 'n') {
                expectLiteral("null");
                return null;
            }
            if (c == '-' || (c >= '0' && c <= '9')) {
                return parseInteger();
            }
            throw new ParseException("unexpected character in JSON");
        }

        private Map<String, Object> parseObject(int depth) throws ParseException {
            pos++;
            Map<String, Object> map = new LinkedHashMap<String, Object>();
            skipWhitespace();
            if (pos < source.length() && source.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWhitespace();
                if (pos >= source.length() || source.charAt(pos) != '"') {
                    throw new ParseException("expected object key");
                }
                String key = parseString();
                if (map.containsKey(key)) {
                    throw new ParseException("duplicate object key");
                }
                skipWhitespace();
                if (pos >= source.length() || source.charAt(pos) != ':') {
                    throw new ParseException("expected colon");
                }
                pos++;
                skipWhitespace();
                Object value = parseValue(depth + 1);
                map.put(key, value);
                if (map.size() > MAX_OBJECT_KEYS) {
                    throw new ParseException("too many object keys");
                }
                skipWhitespace();
                if (pos >= source.length()) {
                    throw new ParseException("unterminated object");
                }
                char c = source.charAt(pos++);
                if (c == ',') {
                    continue;
                }
                if (c == '}') {
                    return map;
                }
                throw new ParseException("expected comma or end of object");
            }
        }

        private List<Object> parseArray(int depth) throws ParseException {
            pos++;
            List<Object> list = new ArrayList<Object>();
            skipWhitespace();
            if (pos < source.length() && source.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                skipWhitespace();
                list.add(parseValue(depth + 1));
                if (list.size() > MAX_ARRAY_ITEMS) {
                    throw new ParseException("too many array items");
                }
                skipWhitespace();
                if (pos >= source.length()) {
                    throw new ParseException("unterminated array");
                }
                char c = source.charAt(pos++);
                if (c == ',') {
                    continue;
                }
                if (c == ']') {
                    return list;
                }
                throw new ParseException("expected comma or end of array");
            }
        }

        private String parseString() throws ParseException {
            if (pos >= source.length() || source.charAt(pos) != '"') {
                throw new ParseException("expected string");
            }
            pos++;
            StringBuilder out = new StringBuilder();
            while (true) {
                if (pos >= source.length()) {
                    throw new ParseException("unterminated string");
                }
                char c = source.charAt(pos++);
                if (c == '"') {
                    return out.toString();
                }
                if (c == '\\') {
                    if (pos >= source.length()) {
                        throw new ParseException("unterminated escape");
                    }
                    char esc = source.charAt(pos++);
                    switch (esc) {
                        case '"':
                            out.append('"');
                            break;
                        case '\\':
                            out.append('\\');
                            break;
                        case '/':
                            out.append('/');
                            break;
                        case 'b':
                            out.append('\b');
                            break;
                        case 'f':
                            out.append('\f');
                            break;
                        case 'n':
                            out.append('\n');
                            break;
                        case 'r':
                            out.append('\r');
                            break;
                        case 't':
                            out.append('\t');
                            break;
                        case 'u':
                            if (pos + 4 > source.length()) {
                                throw new ParseException("short unicode escape");
                            }
                            int value = 0;
                            for (int i = 0; i < 4; i++) {
                                int digit = Character.digit(source.charAt(pos + i), 16);
                                if (digit < 0) {
                                    throw new ParseException("invalid unicode escape");
                                }
                                value = (value << 4) | digit;
                            }
                            pos += 4;
                            out.append((char) value);
                            break;
                        default:
                            throw new ParseException("invalid escape sequence");
                    }
                } else if (c < 0x20) {
                    throw new ParseException("unescaped control character in string");
                } else {
                    out.append(c);
                }
                if (out.length() > MAX_STRING_CHARS) {
                    throw new ParseException("string too long");
                }
            }
        }

        private Long parseInteger() throws ParseException {
            int start = pos;
            boolean negative = false;
            if (source.charAt(pos) == '-') {
                negative = true;
                pos++;
                if (pos >= source.length()) {
                    throw new ParseException("invalid number");
                }
            }
            char first = source.charAt(pos);
            if (first < '0' || first > '9') {
                throw new ParseException("invalid number");
            }
            long value = 0L;
            if (first == '0') {
                pos++;
            } else {
                while (pos < source.length()) {
                    char c = source.charAt(pos);
                    if (c < '0' || c > '9') {
                        break;
                    }
                    int digit = c - '0';
                    if (value > (Long.MAX_VALUE - digit) / 10L) {
                        throw new ParseException("integer out of range");
                    }
                    value = value * 10L + digit;
                    pos++;
                }
            }
            if (pos < source.length()) {
                char next = source.charAt(pos);
                if (next == '.' || next == 'e' || next == 'E') {
                    throw new ParseException("only integer numbers are supported");
                }
            }
            if (start == pos) {
                throw new ParseException("invalid number");
            }
            return Long.valueOf(negative ? -value : value);
        }

        private void expectLiteral(String literal) throws ParseException {
            if (!source.startsWith(literal, pos)) {
                throw new ParseException("invalid literal");
            }
            pos += literal.length();
        }
    }
}
