package dev.miuin.app;

import java.net.URI;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Strict validation for the user-configured OpenAI-compatible HTTPS model endpoint.
 * Pure Java, unit-testable on the JVM.
 */
final class ModelEndpoint {

    static final int MAX_URL_LENGTH = 300;
    private static final Pattern HOST_PATTERN = Pattern.compile("^[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?$");
    private static final Pattern PATH_PATTERN = Pattern.compile("^[A-Za-z0-9._~/-]*$");

    private ModelEndpoint() {
    }

    /**
     * Normalizes and validates a base URL. Only absolute HTTPS URLs without userinfo, query,
     * fragment, control characters, or path traversal segments are accepted.
     *
     * @throws IllegalArgumentException with a concise Chinese message on invalid input
     */
    static String normalizeBaseUrl(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("模型服务 Base URL 不能为空。");
        }
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c < 0x20 || c >= 0x7F) {
                throw new IllegalArgumentException("模型服务 Base URL 只能包含可见 ASCII 字符。");
            }
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_URL_LENGTH) {
            throw new IllegalArgumentException("模型服务 Base URL 长度无效（最多 300 字符）。");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c <= 0x20) {
                throw new IllegalArgumentException("模型服务 Base URL 只能包含可见 ASCII 字符。");
            }
        }
        URI uri;
        try {
            uri = new URI(trimmed);
        } catch (Exception e) {
            throw new IllegalArgumentException("模型服务 Base URL 格式无效。");
        }
        String scheme = uri.getScheme();
        if (scheme == null || !"https".equalsIgnoreCase(scheme)) {
            throw new IllegalArgumentException("模型服务地址必须使用 HTTPS。");
        }
        if (uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("模型服务 Base URL 不能包含用户信息。");
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("模型服务 Base URL 不能包含查询字符串或片段。");
        }
        String host = uri.getHost();
        if (host == null || host.isEmpty() || host.length() > 253 || !HOST_PATTERN.matcher(host).matches()) {
            throw new IllegalArgumentException("模型服务主机名无效。");
        }
        int port = uri.getPort();
        if (port != -1 && (port < 1 || port > 65535)) {
            throw new IllegalArgumentException("模型服务端口无效。");
        }
        String path = uri.getRawPath();
        if (path == null) {
            path = "";
        }
        if (path.length() > 0) {
            if (!path.startsWith("/") || !PATH_PATTERN.matcher(path).matches()) {
                throw new IllegalArgumentException("模型服务 Base URL 路径包含不允许的字符。");
            }
            while (path.endsWith("/")) {
                path = path.substring(0, path.length() - 1);
            }
            String[] segments = path.split("/");
            for (String seg : segments) {
                if ("..".equals(seg) || ".".equals(seg)) {
                    throw new IllegalArgumentException("模型服务 Base URL 路径不能包含相对路径段。");
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("https://").append(host.toLowerCase(Locale.ROOT));
        if (port != -1 && port != 443) {
            sb.append(':').append(port);
        }
        sb.append(path);
        String normalized = sb.toString();
        if (normalized.length() > MAX_URL_LENGTH) {
            throw new IllegalArgumentException("模型服务 Base URL 长度无效（最多 300 字符）。");
        }
        return normalized;
    }

    static String buildChatCompletionsUrl(String rawBaseUrl) {
        String base = normalizeBaseUrl(rawBaseUrl);
        if (base.endsWith("/chat/completions")) {
            return base;
        }
        return base + "/chat/completions";
    }

    static boolean isValidModelName(String model) {
        if (model == null) {
            return false;
        }
        String m = model.trim();
        if (m.isEmpty() || m.length() > 128) {
            return false;
        }
        for (int i = 0; i < m.length(); i++) {
            char c = m.charAt(i);
            if (c <= 0x20 || c >= 0x7F || c == '/' || c == '\\') {
                return false;
            }
        }
        return true;
    }

    static int clampMaxTokensExtended(int value) {
        return Math.max(64, Math.min(value, 65536));
    }

    static int clampMaxTokens(int value) {
        if (value < 64) {
            return 64;
        }
        if (value > 4096) {
            return 4096;
        }
        return value;
    }
}
