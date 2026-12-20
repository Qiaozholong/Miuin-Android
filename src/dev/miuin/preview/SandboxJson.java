package dev.miuin.preview;

import org.mozilla.javascript.Callable;
import org.mozilla.javascript.Context;
import org.mozilla.javascript.NativeArray;
import org.mozilla.javascript.NativeJavaClass;
import org.mozilla.javascript.NativeJavaObject;
import org.mozilla.javascript.NativeJavaPackage;
import org.mozilla.javascript.ScriptRuntime;
import org.mozilla.javascript.Scriptable;
import org.mozilla.javascript.ScriptableObject;
import org.mozilla.javascript.Symbol;
import org.mozilla.javascript.Undefined;
import org.mozilla.javascript.Wrapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * Strict RFC 8259 JSON parser (to pure Rhino JS values) and bounded JSON serializer
 * (from Rhino JS values) with cycle detection, depth limits, UTF-8 byte budget enforcement,
 * and prototype-pollution resistance.
 */
final class SandboxJson {

    private static final char[] HEX_DIGITS = "0123456789abcdef".toCharArray();

    interface AbortChecker {
        void checkAbort();
    }

    static final class SandboxJsonException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        SandboxJsonException(String message) {
            super(message);
        }
    }

    private SandboxJson() {
    }

    /**
     * Escapes and quotes a Java string as a strict JSON string literal.
     * Also escapes U+2028 and U+2029 for safe embedding in JavaScript expressions.
     */
    static String quoteString(String value) {
        StringBuilder sb = new StringBuilder(value.length() + 8);
        appendQuotedString(sb, value, null);
        return sb.toString();
    }

    private static void appendQuotedString(StringBuilder sb, CharSequence value, ByteBudget budget) {
        appendAsciiChar(sb, '"', budget);
        int len = value.length();
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"':
                    appendAscii(sb, "\\\"", budget);
                    break;
                case '\\':
                    appendAscii(sb, "\\\\", budget);
                    break;
                case '\b':
                    appendAscii(sb, "\\b", budget);
                    break;
                case '\f':
                    appendAscii(sb, "\\f", budget);
                    break;
                case '\n':
                    appendAscii(sb, "\\n", budget);
                    break;
                case '\r':
                    appendAscii(sb, "\\r", budget);
                    break;
                case '\t':
                    appendAscii(sb, "\\t", budget);
                    break;
                case '\u2028':
                    appendAscii(sb, "\\u2028", budget);
                    break;
                case '\u2029':
                    appendAscii(sb, "\\u2029", budget);
                    break;
                default:
                    if (c < 0x20) {
                        appendUnicodeEscape(sb, c, budget);
                    } else if (c < 0x80) {
                        appendAsciiChar(sb, c, budget);
                    } else if (c < 0x800) {
                        if (budget != null) {
                            budget.consume(2);
                        }
                        sb.append(c);
                    } else if (Character.isHighSurrogate(c)) {
                        if (i + 1 < len && Character.isLowSurrogate(value.charAt(i + 1))) {
                            if (budget != null) {
                                budget.consume(4);
                            }
                            sb.append(c);
                            sb.append(value.charAt(i + 1));
                            i++;
                        } else {
                            // Escape lone surrogate so output remains valid UTF-8 JSON.
                            appendUnicodeEscape(sb, c, budget);
                        }
                    } else if (Character.isLowSurrogate(c)) {
                        appendUnicodeEscape(sb, c, budget);
                    } else {
                        if (budget != null) {
                            budget.consume(3);
                        }
                        sb.append(c);
                    }
                    break;
            }
        }
        appendAsciiChar(sb, '"', budget);
    }

    private static void appendUnicodeEscape(StringBuilder sb, char c, ByteBudget budget) {
        if (budget != null) {
            budget.consume(6);
        }
        sb.append("\\u");
        sb.append(HEX_DIGITS[(c >>> 12) & 0xF]);
        sb.append(HEX_DIGITS[(c >>> 8) & 0xF]);
        sb.append(HEX_DIGITS[(c >>> 4) & 0xF]);
        sb.append(HEX_DIGITS[c & 0xF]);
    }

    private static void appendAscii(StringBuilder sb, String s, ByteBudget budget) {
        if (budget != null) {
            budget.consume(s.length());
        }
        sb.append(s);
    }

    private static void appendAsciiChar(StringBuilder sb, char c, ByteBudget budget) {
        if (budget != null) {
            budget.consume(1);
        }
        sb.append(c);
    }

    /**
     * Parses strict RFC 8259 JSON text directly into pure Rhino JS values inside {@code scope}.
     */
    static Object parseToRhino(Context cx, Scriptable scope, String json, int maxDepth) {
        if (json == null) {
            return null;
        }
        Parser parser = new Parser(cx, scope, json, maxDepth);
        Object value = parser.parseValue(0);
        parser.skipWhitespace();
        if (parser.pos != parser.len) {
            throw new SandboxJsonException("输入数据不是有效的 JSON");
        }
        return value;
    }

    /**
     * Serializes a Rhino JS return value into strict JSON while enforcing UTF-8 byte limits,
     * nesting depth, cycle detection, and cooperative abort checks.
     */
    static String stringifyFromRhino(
            Object value,
            int maxOutputBytes,
            int maxDepth,
            AbortChecker abortChecker
    ) {
        if (isNonJsonSentinel(value)) {
            throw new SandboxJsonException("脚本必须显式返回有效的 JSON 兼容值");
        }
        Serializer serializer = new Serializer(maxOutputBytes, maxDepth, abortChecker);
        serializer.writeValue(value, 0, true);
        return serializer.sb.toString();
    }

    private static boolean isNonJsonSentinel(Object value) {
        return value == Undefined.instance
                || value == Scriptable.NOT_FOUND
                || value instanceof Callable
                || value instanceof Symbol;
    }

    private static final class ByteBudget {
        private final int maxBytes;
        private int used;

        ByteBudget(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        void consume(int n) {
            used += n;
            if (used > maxBytes) {
                throw new SandboxJsonException("脚本输出 JSON 超过 64 KiB 限制");
            }
        }

        int remaining() {
            return maxBytes - used;
        }
    }

    private static final class Serializer {
        private final StringBuilder sb = new StringBuilder(256);
        private final ByteBudget budget;
        private final int maxDepth;
        private final AbortChecker abortChecker;
        private final IdentityHashMap<Object, Boolean> active = new IdentityHashMap<Object, Boolean>();

        Serializer(int maxOutputBytes, int maxDepth, AbortChecker abortChecker) {
            this.budget = new ByteBudget(maxOutputBytes);
            this.maxDepth = maxDepth;
            this.abortChecker = abortChecker;
        }

        private void checkAbort() {
            if (abortChecker != null) {
                abortChecker.checkAbort();
            }
        }

        void writeValue(Object value, int depth, boolean topLevel) {
            checkAbort();
            if (value == null) {
                appendAscii(sb, "null", budget);
                return;
            }
            if (isNonJsonSentinel(value)) {
                if (topLevel) {
                    throw new SandboxJsonException("脚本必须显式返回有效的 JSON 兼容值");
                }
                appendAscii(sb, "null", budget);
                return;
            }
            if (value instanceof Wrapper
                    || value instanceof NativeJavaObject
                    || value instanceof NativeJavaClass
                    || value instanceof NativeJavaPackage) {
                throw new SecurityException("Java object access denied");
            }
            if (value instanceof Boolean) {
                appendAscii(sb, ((Boolean) value).booleanValue() ? "true" : "false", budget);
                return;
            }
            if (value instanceof Number) {
                writeNumber(((Number) value).doubleValue());
                return;
            }
            if (value instanceof CharSequence) {
                CharSequence cs = (CharSequence) value;
                // Guard against giant ConsString before scanning/flattening.
                if (cs.length() / 2 > budget.remaining()) {
                    throw new SandboxJsonException("脚本输出 JSON 超过 64 KiB 限制");
                }
                appendQuotedString(sb, cs, budget);
                return;
            }
            if (value instanceof Scriptable) {
                Scriptable scriptable = (Scriptable) value;
                String className = scriptable.getClassName();
                if ("Boolean".equals(className)) {
                    appendAscii(sb, ScriptRuntime.toBoolean(scriptable) ? "true" : "false", budget);
                    return;
                }
                if ("Number".equals(className)) {
                    writeNumber(ScriptRuntime.toNumber(scriptable));
                    return;
                }
                if ("String".equals(className)) {
                    CharSequence cs = ScriptRuntime.toCharSequence(scriptable);
                    if (cs.length() / 2 > budget.remaining()) {
                        throw new SandboxJsonException("脚本输出 JSON 超过 64 KiB 限制");
                    }
                    appendQuotedString(sb, cs, budget);
                    return;
                }
                if ("Date".equals(className)) {
                    double ms = ScriptRuntime.toNumber(scriptable);
                    if (Double.isNaN(ms) || Double.isInfinite(ms)) {
                        throw new SandboxJsonException("脚本返回值包含无效日期");
                    }
                    String iso = Instant.ofEpochMilli((long) ms).toString();
                    appendQuotedString(sb, iso, budget);
                    return;
                }

                if (depth >= maxDepth) {
                    throw new SandboxJsonException("脚本返回值嵌套层数超过限制");
                }
                if (active.put(scriptable, Boolean.TRUE) != null) {
                    throw new SandboxJsonException("脚本返回值包含循环引用，无法序列化为 JSON");
                }
                try {
                    if (scriptable instanceof NativeArray) {
                        writeArray((NativeArray) scriptable, depth + 1);
                    } else {
                        writeObject(scriptable, depth + 1);
                    }
                } finally {
                    active.remove(scriptable);
                }
                return;
            }

            // Any unexpected raw Java object must never be exposed or serialized.
            throw new SecurityException("Unsupported host object in sandbox result");
        }

        private void writeNumber(double d) {
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                throw new SandboxJsonException("脚本返回值包含无效数值（NaN 或 Infinity）");
            }
            if (d == 0.0d) {
                appendAscii(sb, "0", budget);
                return;
            }
            // Format exact integers within IEEE-754 safe integer range cleanly without ".0".
            if (d == Math.rint(d) && Math.abs(d) <= 9007199254740991.0d) {
                appendAscii(sb, Long.toString((long) d), budget);
                return;
            }
            String s = ScriptRuntime.numberToString(d, 10);
            if ("NaN".equals(s) || "Infinity".equals(s) || "-Infinity".equals(s)) {
                throw new SandboxJsonException("脚本返回值包含无效数值（NaN 或 Infinity）");
            }
            appendAscii(sb, s, budget);
        }

        private void writeArray(NativeArray arr, int depth) {
            long length = arr.getLength();
            if (length < 0 || length > budget.remaining()) {
                // Even 1-byte elements plus commas cannot fit when length exceeds remaining bytes.
                throw new SandboxJsonException("脚本输出 JSON 超过 64 KiB 限制");
            }
            appendAsciiChar(sb, '[', budget);
            int intLen = (int) length;
            for (int i = 0; i < intLen; i++) {
                checkAbort();
                if (i > 0) {
                    appendAsciiChar(sb, ',', budget);
                }
                Object elem = ScriptableObject.getProperty(arr, i);
                if (isNonJsonSentinel(elem)) {
                    appendAscii(sb, "null", budget);
                } else {
                    writeValue(elem, depth, false);
                }
            }
            appendAsciiChar(sb, ']', budget);
        }

        private void writeObject(Scriptable obj, int depth) {
            Object[] ids = obj.getIds();
            appendAsciiChar(sb, '{', budget);
            boolean first = true;
            for (Object id : ids) {
                checkAbort();
                String key;
                Object propValue;
                if (id instanceof String) {
                    key = (String) id;
                    propValue = obj.get(key, obj);
                } else if (id instanceof Integer) {
                    int idx = ((Integer) id).intValue();
                    key = Integer.toString(idx);
                    propValue = obj.get(idx, obj);
                } else {
                    continue;
                }
                if (isNonJsonSentinel(propValue)) {
                    continue;
                }
                if (!first) {
                    appendAsciiChar(sb, ',', budget);
                }
                first = false;
                appendQuotedString(sb, key, budget);
                appendAsciiChar(sb, ':', budget);
                writeValue(propValue, depth, false);
            }
            appendAsciiChar(sb, '}', budget);
        }
    }

    private static final class Parser {
        private final Context cx;
        private final Scriptable scope;
        private final String src;
        private final int len;
        private final int maxDepth;
        private int pos;

        Parser(Context cx, Scriptable scope, String src, int maxDepth) {
            this.cx = cx;
            this.scope = scope;
            this.src = src;
            this.len = src.length();
            this.maxDepth = maxDepth;
        }

        void skipWhitespace() {
            while (pos < len) {
                char c = src.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        Object parseValue(int depth) {
            skipWhitespace();
            if (pos >= len) {
                throw new SandboxJsonException("输入数据不是有效的 JSON");
            }
            char c = src.charAt(pos);
            switch (c) {
                case '{':
                    if (depth >= maxDepth) {
                        throw new SandboxJsonException("输入 JSON 嵌套层数超过限制");
                    }
                    return parseObject(depth + 1);
                case '[':
                    if (depth >= maxDepth) {
                        throw new SandboxJsonException("输入 JSON 嵌套层数超过限制");
                    }
                    return parseArray(depth + 1);
                case '"':
                    return parseString();
                case 't':
                    expectLiteral("true");
                    return Boolean.TRUE;
                case 'f':
                    expectLiteral("false");
                    return Boolean.FALSE;
                case 'n':
                    expectLiteral("null");
                    return null;
                default:
                    if (c == '-' || (c >= '0' && c <= '9')) {
                        return parseNumber();
                    }
                    throw new SandboxJsonException("输入数据不是有效的 JSON");
            }
        }

        private Scriptable parseObject(int depth) {
            pos++; // consume '{'
            Scriptable obj = cx.newObject(scope);
            skipWhitespace();
            if (pos < len && src.charAt(pos) == '}') {
                pos++;
                return obj;
            }
            while (true) {
                skipWhitespace();
                if (pos >= len || src.charAt(pos) != '"') {
                    throw new SandboxJsonException("输入数据不是有效的 JSON");
                }
                String key = parseString();
                skipWhitespace();
                if (pos >= len || src.charAt(pos) != ':') {
                    throw new SandboxJsonException("输入数据不是有效的 JSON");
                }
                pos++; // consume ':'
                Object value = parseValue(depth);
                defineOwnDataProperty(obj, key, value);
                skipWhitespace();
                if (pos >= len) {
                    throw new SandboxJsonException("输入数据不是有效的 JSON");
                }
                char next = src.charAt(pos);
                if (next == '}') {
                    pos++;
                    return obj;
                }
                if (next != ',') {
                    throw new SandboxJsonException("输入数据不是有效的 JSON");
                }
                pos++; // consume ','
            }
        }

        private void defineOwnDataProperty(Scriptable obj, String key, Object value) {
            if (obj instanceof ScriptableObject) {
                ScriptableObject desc = (ScriptableObject) cx.newObject(scope);
                desc.put("value", desc, value);
                desc.put("writable", desc, Boolean.TRUE);
                desc.put("enumerable", desc, Boolean.TRUE);
                desc.put("configurable", desc, Boolean.TRUE);
                ((ScriptableObject) obj).defineOwnProperty(cx, key, desc);
            } else {
                obj.put(key, obj, value);
            }
        }

        private Scriptable parseArray(int depth) {
            pos++; // consume '['
            List<Object> items = new ArrayList<Object>();
            skipWhitespace();
            if (pos < len && src.charAt(pos) == ']') {
                pos++;
                return cx.newArray(scope, 0);
            }
            while (true) {
                items.add(parseValue(depth));
                skipWhitespace();
                if (pos >= len) {
                    throw new SandboxJsonException("输入数据不是有效的 JSON");
                }
                char next = src.charAt(pos);
                if (next == ']') {
                    pos++;
                    return cx.newArray(scope, items.toArray());
                }
                if (next != ',') {
                    throw new SandboxJsonException("输入数据不是有效的 JSON");
                }
                pos++; // consume ','
            }
        }

        private String parseString() {
            pos++; // consume opening '"'
            StringBuilder sb = new StringBuilder();
            while (pos < len) {
                char c = src.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c < 0x20) {
                    throw new SandboxJsonException("输入数据不是有效的 JSON");
                }
                if (c == '\\') {
                    if (pos >= len) {
                        throw new SandboxJsonException("输入数据不是有效的 JSON");
                    }
                    char esc = src.charAt(pos++);
                    switch (esc) {
                        case '"':
                            sb.append('"');
                            break;
                        case '\\':
                            sb.append('\\');
                            break;
                        case '/':
                            sb.append('/');
                            break;
                        case 'b':
                            sb.append('\b');
                            break;
                        case 'f':
                            sb.append('\f');
                            break;
                        case 'n':
                            sb.append('\n');
                            break;
                        case 'r':
                            sb.append('\r');
                            break;
                        case 't':
                            sb.append('\t');
                            break;
                        case 'u':
                            if (pos + 4 > len) {
                                throw new SandboxJsonException("输入数据不是有效的 JSON");
                            }
                            int codePoint = 0;
                            for (int i = 0; i < 4; i++) {
                                int d = hexDigit(src.charAt(pos++));
                                if (d < 0) {
                                    throw new SandboxJsonException("输入数据不是有效的 JSON");
                                }
                                codePoint = (codePoint << 4) | d;
                            }
                            sb.append((char) codePoint);
                            break;
                        default:
                            throw new SandboxJsonException("输入数据不是有效的 JSON");
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new SandboxJsonException("输入数据不是有效的 JSON");
        }

        private Object parseNumber() {
            int start = pos;
            if (src.charAt(pos) == '-') {
                pos++;
                if (pos >= len) {
                    throw new SandboxJsonException("输入数据不是有效的 JSON");
                }
            }
            char firstDigit = src.charAt(pos);
            if (firstDigit == '0') {
                pos++;
                if (pos < len) {
                    char afterZero = src.charAt(pos);
                    if (afterZero >= '0' && afterZero <= '9') {
                        throw new SandboxJsonException("输入数据不是有效的 JSON");
                    }
                }
            } else if (firstDigit >= '1' && firstDigit <= '9') {
                pos++;
                while (pos < len) {
                    char d = src.charAt(pos);
                    if (d >= '0' && d <= '9') {
                        pos++;
                    } else {
                        break;
                    }
                }
            } else {
                throw new SandboxJsonException("输入数据不是有效的 JSON");
            }

            boolean isFloat = false;
            if (pos < len && src.charAt(pos) == '.') {
                isFloat = true;
                pos++;
                if (pos >= len || src.charAt(pos) < '0' || src.charAt(pos) > '9') {
                    throw new SandboxJsonException("输入数据不是有效的 JSON");
                }
                while (pos < len && src.charAt(pos) >= '0' && src.charAt(pos) <= '9') {
                    pos++;
                }
            }

            if (pos < len && (src.charAt(pos) == 'e' || src.charAt(pos) == 'E')) {
                isFloat = true;
                pos++;
                if (pos < len && (src.charAt(pos) == '+' || src.charAt(pos) == '-')) {
                    pos++;
                }
                if (pos >= len || src.charAt(pos) < '0' || src.charAt(pos) > '9') {
                    throw new SandboxJsonException("输入数据不是有效的 JSON");
                }
                while (pos < len && src.charAt(pos) >= '0' && src.charAt(pos) <= '9') {
                    pos++;
                }
            }

            String token = src.substring(start, pos);
            try {
                if (!isFloat) {
                    long lv = Long.parseLong(token);
                    if (lv >= Integer.MIN_VALUE && lv <= Integer.MAX_VALUE) {
                        return Integer.valueOf((int) lv);
                    }
                    return Double.valueOf((double) lv);
                }
            } catch (NumberFormatException ignored) {
                // Fall through to double parsing for large integers.
            }
            try {
                double dv = Double.parseDouble(token);
                if (Double.isNaN(dv) || Double.isInfinite(dv)) {
                    // Reject overflowing exponents like 1e999 cleanly.
                    if (new BigDecimal(token).doubleValue() != dv || Double.isInfinite(dv)) {
                        throw new SandboxJsonException("输入 JSON 包含超出范围的数值");
                    }
                }
                return Double.valueOf(dv);
            } catch (NumberFormatException e) {
                throw new SandboxJsonException("输入数据不是有效的 JSON");
            }
        }

        private void expectLiteral(String literal) {
            int n = literal.length();
            if (pos + n > len || !src.regionMatches(pos, literal, 0, n)) {
                throw new SandboxJsonException("输入数据不是有效的 JSON");
            }
            pos += n;
        }

        private static int hexDigit(char c) {
            if (c >= '0' && c <= '9') {
                return c - '0';
            }
            if (c >= 'a' && c <= 'f') {
                return c - 'a' + 10;
            }
            if (c >= 'A' && c <= 'F') {
                return c - 'A' + 10;
            }
            return -1;
        }
    }
}
