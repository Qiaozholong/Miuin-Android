package dev.miuin.app;

import java.net.IDN;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Strict parser/normalizer for web tool targets. Only absolute {@code https} URLs on port 443 with
 * a registered-looking DNS host name are accepted. IP literals in any notation, user info,
 * non-443 ports, reserved/local suffixes, control characters and over-long URLs are rejected.
 * Pure Java, no logging.
 */
final class WebUrl {

    static final int MAX_URL_CHARS = 2048;
    static final int MAX_HOST_CHARS = 253;

    final String host;
    final String pathAndQuery;
    final String normalized;

    private WebUrl(String host, String pathAndQuery) {
        this.host = host;
        this.pathAndQuery = pathAndQuery;
        this.normalized = "https://" + host + pathAndQuery;
    }

    private static final String[] RESERVED_SUFFIXES = {
            "localhost", "local", "internal", "lan", "home", "home.arpa", "localdomain",
            "intranet", "corp", "private", "onion", "invalid", "example", "test", "arpa"
    };

    /** Parses a model/user supplied URL into a strict, normalized https target. */
    static WebUrl parse(String raw) throws WebException {
        if (raw == null) {
            throw new WebException("网址无效。");
        }
        String s = raw.trim();
        if (s.isEmpty() || s.length() > MAX_URL_CHARS) {
            throw new WebException("网址为空或过长。");
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c == 0x7F || (c >= 0x80 && c <= 0x9F) || c == '\\') {
                throw new WebException("网址包含空白、控制字符或反斜杠。");
            }
            if (WebText.isInvisibleFormat(c)) {
                throw new WebException("网址包含不可见字符。");
            }
        }
        String lower = s.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("https://")) {
            throw new WebException("仅支持 https:// 网址。");
        }
        String rest = s.substring(8);
        int end = rest.length();
        for (int i = 0; i < rest.length(); i++) {
            char c = rest.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                end = i;
                break;
            }
        }
        String authority = rest.substring(0, end);
        String tail = rest.substring(end);
        if (authority.isEmpty()) {
            throw new WebException("网址缺少主机名。");
        }
        if (authority.indexOf('@') >= 0) {
            throw new WebException("网址不能包含用户名或密码。");
        }
        if (authority.indexOf('[') >= 0 || authority.indexOf(']') >= 0) {
            throw new WebException("不支持 IP 地址形式的网址。");
        }
        String hostPart = authority;
        int colon = authority.indexOf(':');
        if (colon >= 0) {
            hostPart = authority.substring(0, colon);
            String port = authority.substring(colon + 1);
            if (!port.equals("443")) {
                throw new WebException("仅支持默认的 443 端口。");
            }
        }
        String host = normalizeHost(hostPart);
        int hash = tail.indexOf('#');
        if (hash >= 0) {
            tail = tail.substring(0, hash);
        }
        String pathAndQuery = encodePathAndQuery(tail);
        if (pathAndQuery.isEmpty() || pathAndQuery.charAt(0) == '?') {
            pathAndQuery = "/" + pathAndQuery;
        }
        if (("https://" + host + pathAndQuery).length() > MAX_URL_CHARS) {
            throw new WebException("网址过长。");
        }
        return new WebUrl(host, pathAndQuery);
    }

    /** Accepts a bare host or a full URL (used by the allow/block lists UI). */
    static String parseHostInput(String raw) throws WebException {
        if (raw == null) {
            throw new WebException("主机名无效。");
        }
        String s = raw.trim();
        if (s.toLowerCase(Locale.ROOT).startsWith("https://")) {
            return parse(s).host;
        }
        if (s.indexOf('/') >= 0 || s.indexOf(':') >= 0 || s.indexOf('@') >= 0 || s.indexOf('?') >= 0
                || s.indexOf('#') >= 0) {
            throw new WebException("请只输入主机名，例如 example.org。");
        }
        return normalizeHost(s);
    }

    static String normalizeHost(String hostPart) throws WebException {
        if (hostPart == null || hostPart.isEmpty()) {
            throw new WebException("网址缺少主机名。");
        }
        String h = hostPart;
        while (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        if (h.isEmpty()) {
            throw new WebException("网址缺少主机名。");
        }
        String ascii;
        try {
            ascii = IDN.toASCII(h, IDN.ALLOW_UNASSIGNED);
        } catch (IllegalArgumentException e) {
            throw new WebException("主机名无效。");
        }
        ascii = ascii.toLowerCase(Locale.ROOT);
        if (ascii.isEmpty() || ascii.length() > MAX_HOST_CHARS) {
            throw new WebException("主机名无效。");
        }
        String[] labels = ascii.split("\\.", -1);
        if (labels.length < 2) {
            throw new WebException("不支持无域名后缀的主机。");
        }
        for (String label : labels) {
            if (label.isEmpty() || label.length() > 63
                    || label.charAt(0) == '-' || label.charAt(label.length() - 1) == '-') {
                throw new WebException("主机名无效。");
            }
            for (int i = 0; i < label.length(); i++) {
                char c = label.charAt(i);
                boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-';
                if (!ok) {
                    throw new WebException("主机名无效。");
                }
            }
        }
        String tld = labels[labels.length - 1];
        boolean alphaTld = tld.length() >= 2;
        for (int i = 0; i < tld.length() && alphaTld; i++) {
            char c = tld.charAt(i);
            if (!(c >= 'a' && c <= 'z')) {
                alphaTld = false;
            }
        }
        if (!alphaTld && !tld.startsWith("xn--")) {
            // Blocks every numeric IPv4 notation (decimal, octal, hex, dotted shorthand).
            throw new WebException("不支持 IP 地址形式的网址。");
        }
        for (String suffix : RESERVED_SUFFIXES) {
            if (ascii.equals(suffix) || ascii.endsWith("." + suffix)) {
                throw new WebException("不支持本地或保留域名。");
            }
        }
        return ascii;
    }

    private static String encodePathAndQuery(String tail) throws WebException {
        StringBuilder sb = new StringBuilder(tail.length() + 16);
        int i = 0;
        while (i < tail.length()) {
            char c = tail.charAt(i);
            if (c == '%') {
                if (i + 2 < tail.length() && isHex(tail.charAt(i + 1)) && isHex(tail.charAt(i + 2))) {
                    sb.append(c).append(tail.charAt(i + 1)).append(tail.charAt(i + 2));
                    i += 3;
                } else {
                    sb.append("%25");
                    i++;
                }
                continue;
            }
            if (c > 0x20 && c < 0x7F && "\"<>^`{|}".indexOf(c) < 0) {
                sb.append(c);
                i++;
                continue;
            }
            int cp;
            int step = 1;
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= tail.length() || !Character.isLowSurrogate(tail.charAt(i + 1))) {
                    throw new WebException("网址包含无效字符。");
                }
                cp = Character.toCodePoint(c, tail.charAt(i + 1));
                step = 2;
            } else if (Character.isLowSurrogate(c)) {
                throw new WebException("网址包含无效字符。");
            } else {
                cp = c;
            }
            byte[] bytes = new String(Character.toChars(cp)).getBytes(StandardCharsets.UTF_8);
            for (byte b : bytes) {
                sb.append('%');
                sb.append(Character.toUpperCase(Character.forDigit((b >> 4) & 0xF, 16)));
                sb.append(Character.toUpperCase(Character.forDigit(b & 0xF, 16)));
            }
            i += step;
        }
        return sb.toString();
    }

    private static boolean isHex(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    /** Percent-encodes arbitrary text for a query value (UTF-8, RFC 3986 unreserved kept). */
    static String encodeQueryValue(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(bytes.length + 8);
        for (byte raw : bytes) {
            int b = raw & 0xFF;
            boolean keep = (b >= 'a' && b <= 'z') || (b >= 'A' && b <= 'Z') || (b >= '0' && b <= '9')
                    || b == '-' || b == '.' || b == '_' || b == '~';
            if (keep) {
                sb.append((char) b);
            } else {
                sb.append('%');
                sb.append(Character.toUpperCase(Character.forDigit(b >> 4, 16)));
                sb.append(Character.toUpperCase(Character.forDigit(b & 0xF, 16)));
            }
        }
        return sb.toString();
    }

    /** Percent-decodes (UTF-8); returns null on malformed input. '+' is treated as space. */
    static String decodeQueryValue(String value) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '%') {
                if (i + 2 >= value.length()) {
                    return null;
                }
                int hi = Character.digit(value.charAt(i + 1), 16);
                int lo = Character.digit(value.charAt(i + 2), 16);
                if (hi < 0 || lo < 0) {
                    return null;
                }
                out.write((hi << 4) | lo);
                i += 2;
            } else if (c == '+') {
                out.write(' ');
            } else if (c < 0x80) {
                out.write(c);
            } else {
                byte[] b = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                out.write(b, 0, b.length);
            }
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(out.toByteArray())).toString();
        } catch (java.nio.charset.CharacterCodingException e) {
            return null;
        }
    }
}
