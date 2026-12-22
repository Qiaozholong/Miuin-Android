package dev.miuin.app;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocketFactory;

/**
 * Native OpenAI-compatible HTTPS model client with SSE streaming, tool-call assembly,
 * cancellation, size limits, and strict endpoint/redirect policy.
 *
 * <p>Pure Java (java.net + JDK) so the core protocol logic is unit-testable on the JVM.
 * The API key is supplied per call and only used in the Authorization header; it is never
 * logged, echoed, persisted, or returned in responses/errors.
 *
 * <p>Security invariants:
 * <ul>
 *   <li>Endpoint is always the validated configured HTTPS URL; request JSON cannot change it.</li>
 *   <li>Redirects are never followed (cross-origin credential leak prevention).</li>
 *   <li>Response, text, tool-call count, and tool-argument sizes are strictly bounded.</li>
 *   <li>No automatic retry of model requests.</li>
 * </ul>
 */
final class ModelClient {

    static final int MAX_REQUEST_JSON_BYTES = 256 * 1024;
    static final int MAX_MESSAGES = 64;
    static final int MAX_TOOLS = 32;
    static final int MAX_TOOL_CALLS = 4;
    static final int MAX_RESPONSE_TEXT_BYTES = 64 * 1024;
    static final int MAX_TOOL_ARGS_BYTES = 16 * 1024;
    static final int MAX_SSE_CHARS = 2 * 1024 * 1024;
    static final int MAX_NON_SSE_BYTES = 256 * 1024;
    static final int MAX_LINE_CHARS = 64 * 1024;
    static final String PROBE_PROMPT = "你好";
    static final int PROBE_MAX_TOKENS = 16;
    private static final String TOOL_NAME_PATTERN = "^[A-Za-z0-9_-]{1,64}$";

    interface Listener {
        void onDelta(String text);
        default void onReasoning(String text) { }
    }

    static final class Config {
        final String baseUrl;
        final String model;
        final int maxOutputTokens;
        final ModelProfile profile;
        final boolean nativeWeb;

        Config(String baseUrl, String model, int maxOutputTokens) {
            this(baseUrl, model, maxOutputTokens, null, false);
        }

        Config(String baseUrl, String model, int maxOutputTokens, ModelProfile profile) {
            this(baseUrl, model, maxOutputTokens, profile, false);
        }

        Config(String baseUrl, String model, int maxOutputTokens, ModelProfile profile,
               boolean nativeWeb) {
            this.profile = profile;
            this.baseUrl = baseUrl;
            this.model = model;
            this.maxOutputTokens = maxOutputTokens;
            this.nativeWeb = nativeWeb;
        }
    }

    static final class ToolCall {
        final String id;
        final String name;
        final String argsJson;

        ToolCall(String id, String name, String argsJson) {
            this.id = id;
            this.name = name;
            this.argsJson = argsJson;
        }
    }

    static final class Response {
        final String text;
        final List<ToolCall> toolCalls;
        final int inputTokens;
        final int outputTokens;
        final boolean usageComplete;
        final String finishReason;
        final List<DeepSeekWebTools.Source> sources;
        final DeepSeekWebTools.ServerWebStats serverWeb;

        Response(String text, List<ToolCall> toolCalls, int inputTokens, int outputTokens,
                 boolean usageComplete, String finishReason) {
            this(text, toolCalls, inputTokens, outputTokens, usageComplete, finishReason,
                    Collections.<DeepSeekWebTools.Source>emptyList(), null);
        }

        Response(String text, List<ToolCall> toolCalls, int inputTokens, int outputTokens,
                 boolean usageComplete, String finishReason,
                 List<DeepSeekWebTools.Source> sources,
                 DeepSeekWebTools.ServerWebStats serverWeb) {
            this.text = text;
            this.toolCalls = toolCalls;
            this.inputTokens = inputTokens;
            this.outputTokens = outputTokens;
            this.usageComplete = usageComplete;
            this.finishReason = finishReason;
            this.sources = sources == null
                    ? Collections.<DeepSeekWebTools.Source>emptyList()
                    : sources;
            this.serverWeb = serverWeb != null && serverWeb.hasAny() ? serverWeb : null;
        }

        /** Serializes to the JS harness model-response shape, embedding validated args objects. */
        String toJsJson() {
            StringBuilder sb = new StringBuilder();
            sb.append("{\"text\":").append(MiniJson.quote(text)).append(",\"toolCalls\":[");
            for (int i = 0; i < toolCalls.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                ToolCall c = toolCalls.get(i);
                sb.append("{\"id\":").append(MiniJson.quote(c.id))
                        .append(",\"name\":").append(MiniJson.quote(c.name))
                        .append(",\"args\":").append(c.argsJson).append('}');
            }
            sb.append("],\"usage\":{\"inputTokens\":").append(inputTokens)
                    .append(",\"outputTokens\":").append(outputTokens)
                    .append(",\"complete\":").append(usageComplete ? "true" : "false")
                    .append('}');
            if (!sources.isEmpty()) {
                sb.append(",\"sources\":[");
                for (int i = 0; i < sources.size(); i++) {
                    if (i > 0) {
                        sb.append(',');
                    }
                    DeepSeekWebTools.Source s = sources.get(i);
                    sb.append("{\"url\":").append(MiniJson.quote(s.url))
                            .append(",\"title\":").append(MiniJson.quote(s.title))
                            .append('}');
                }
                sb.append(']');
            }
            if (serverWeb != null && serverWeb.hasAny()) {
                sb.append(",\"serverWeb\":{\"search\":").append(serverWeb.search)
                        .append(",\"fetch\":").append(serverWeb.fetch)
                        .append(",\"failed\":").append(serverWeb.failed)
                        .append('}');
            }
            sb.append('}');
            return sb.toString();
        }
    }

    static final class ModelException extends Exception {
        final String userMessage;

        ModelException(String userMessage) {
            super(userMessage);
            this.userMessage = userMessage;
        }
    }

    static final class CancelledException extends Exception {
        CancelledException() {
            super("cancelled");
        }
    }

    static final class CancelToken {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private volatile HttpsURLConnection connection;

        void cancel() {
            cancelled.set(true);
            HttpsURLConnection c = connection;
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }

        boolean isCancelled() {
            return cancelled.get();
        }

        boolean attach(HttpsURLConnection c) {
            connection = c;
            if (cancelled.get()) {
                if (c != null) {
                    try {
                        c.disconnect();
                    } catch (Throwable ignored) {
                    }
                }
                return false;
            }
            return true;
        }

        void detach() {
            connection = null;
        }
    }

    private static final class ToolCallAccum {
        String id;
        String name = "";
        StringBuilder args = new StringBuilder();
    }

    private final SSLSocketFactory sslSocketFactory;
    private final HostnameVerifier hostnameVerifier;
    private final int connectTimeoutMs;
    private final int readTimeoutMs;

    ModelClient() {
        this(null, null, 15000, 90000);
    }

    ModelClient(SSLSocketFactory sslSocketFactory, HostnameVerifier hostnameVerifier,
                int connectTimeoutMs, int readTimeoutMs) {
        this.sslSocketFactory = sslSocketFactory;
        this.hostnameVerifier = hostnameVerifier;
        this.connectTimeoutMs = connectTimeoutMs;
        this.readTimeoutMs = readTimeoutMs;
    }

    // -------------------------------------------------------------------------
    // Request construction
    // -------------------------------------------------------------------------

    static Map<String, Object> buildOpenAiRequest(String requestJson, Config config)
            throws ModelException {
        if (config == null) {
            throw new ModelException("模型配置无效。");
        }
        String endpoint;
        try {
            endpoint = ModelEndpoint.buildChatCompletionsUrl(config.baseUrl);
        } catch (IllegalArgumentException e) {
            throw new ModelException(e.getMessage());
        }
        if (!ModelEndpoint.isValidModelName(config.model)) {
            throw new ModelException("模型名称无效，请在设置中检查模型名称。");
        }
        if (requestJson == null || requestJson.trim().isEmpty()) {
            throw new ModelException("模型请求内容不能为空。");
        }
        if (utf8Length(requestJson) > MAX_REQUEST_JSON_BYTES) {
            throw new ModelException("模型请求内容超过 256 KiB 限制。");
        }
        Map<String, Object> req;
        try {
            req = MiniJson.parseObject(requestJson);
        } catch (MiniJson.JsonException e) {
            throw new ModelException("模型请求内容格式无效。");
        }
        Object messagesObj = req.get("messages");
        if (!(messagesObj instanceof List)) {
            throw new ModelException("模型请求缺少消息列表。");
        }
        List<?> messages = (List<?>) messagesObj;
        if (messages.isEmpty() || messages.size() > MAX_MESSAGES) {
            throw new ModelException("模型请求消息数量超出限制。");
        }
        List<Object> oaMessages = new ArrayList<Object>();
        for (Object mObj : messages) {
            if (!(mObj instanceof Map)) {
                throw new ModelException("模型请求消息格式无效。");
            }
            Map<?, ?> m = (Map<?, ?>) mObj;
            Object roleObj = m.get("role");
            if (!(roleObj instanceof String)) {
                throw new ModelException("模型请求消息缺少角色。");
            }
            String role = (String) roleObj;
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            if ("system".equals(role) || "user".equals(role)) {
                Object content = m.get("content");
                if (!(content instanceof String)) {
                    throw new ModelException("模型请求消息内容无效。");
                }
                out.put("role", role);
                out.put("content", content);
            } else if ("assistant".equals(role)) {
                out.put("role", "assistant");
                Object content = m.get("content");
                out.put("content", content instanceof String ? content : "");
                Object toolCallsObj = m.get("toolCalls");
                if (toolCallsObj instanceof List && !((List<?>) toolCallsObj).isEmpty()) {
                    List<Object> oaCalls = new ArrayList<Object>();
                    for (Object tcObj : (List<?>) toolCallsObj) {
                        if (!(tcObj instanceof Map)) {
                            throw new ModelException("模型请求历史工具调用格式无效。");
                        }
                        Map<?, ?> tc = (Map<?, ?>) tcObj;
                        String id = requireString(tc.get("id"), "工具调用编号无效。");
                        String name = requireString(tc.get("name"), "工具调用名称无效。");
                        if (DeepSeekWebTools.isReservedServerToolName(name)) {
                            throw new ModelException("工具调用名称无效。");
                        }
                        Object args = tc.get("args");
                        if (!(args instanceof Map)) {
                            throw new ModelException("工具调用参数格式无效。");
                        }
                        Map<String, Object> fn = new LinkedHashMap<String, Object>();
                        fn.put("name", name);
                        fn.put("arguments", MiniJson.stringify(args));
                        Map<String, Object> call = new LinkedHashMap<String, Object>();
                        call.put("id", id);
                        call.put("type", "function");
                        call.put("function", fn);
                        oaCalls.add(call);
                    }
                    out.put("tool_calls", oaCalls);
                }
            } else if ("tool".equals(role)) {
                String callId = requireString(m.get("toolCallId"), "工具结果缺少调用编号。");
                Object content = m.get("content");
                String contentText;
                if (content instanceof String) {
                    contentText = (String) content;
                } else {
                    contentText = MiniJson.stringify(content);
                }
                out.put("role", "tool");
                out.put("tool_call_id", callId);
                out.put("content", contentText);
            } else {
                throw new ModelException("模型请求包含不支持的消息角色。");
            }
            oaMessages.add(out);
        }

        boolean nativeWebAllowed = DeepSeekWebTools.isAllowed(config);
        List<Object> oaTools = new ArrayList<Object>();
        Object toolsObj = req.get("tools");
        if (toolsObj != null) {
            if (!(toolsObj instanceof List)) {
                throw new ModelException("模型工具列表格式无效。");
            }
            List<?> tools = (List<?>) toolsObj;
            if (tools.size() > MAX_TOOLS) {
                throw new ModelException("模型工具数量超出限制。");
            }
            for (Object tObj : tools) {
                if (!(tObj instanceof Map)) {
                    throw new ModelException("模型工具定义格式无效。");
                }
                Map<?, ?> t = (Map<?, ?>) tObj;
                String name = requireString(t.get("name"), "模型工具名称无效。");
                if (!name.matches(TOOL_NAME_PATTERN)
                        || DeepSeekWebTools.isReservedServerToolName(name)) {
                    throw new ModelException("模型工具名称无效。");
                }
                Object descObj = t.get("description");
                String desc = descObj instanceof String ? (String) descObj : "";
                if (desc.length() > 1000) {
                    desc = desc.substring(0, 1000);
                }
                Object params = t.get("parameters");
                if (!(params instanceof Map)) {
                    throw new ModelException("模型工具参数结构无效。");
                }
                if (nativeWebAllowed && DeepSeekWebTools.isClientWebFunction(name)) {
                    continue;
                }
                Map<String, Object> fn = new LinkedHashMap<String, Object>();
                fn.put("name", name);
                fn.put("description", desc);
                fn.put("parameters", params);
                Map<String, Object> tool = new LinkedHashMap<String, Object>();
                tool.put("type", "function");
                tool.put("function", fn);
                oaTools.add(tool);
            }
        }
        if (nativeWebAllowed) {
            DeepSeekWebTools.appendNativeTools(oaTools);
        }

        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("model", config.model.trim());
        body.put("messages", oaMessages);
        body.put("stream", Boolean.TRUE);
        ModelProfile p = config.profile;
        body.put(p != null && p.maxCompletionTokens ? "max_completion_tokens" : "max_tokens",
                Integer.valueOf(ModelEndpoint.clampMaxTokens(config.maxOutputTokens)));
        if (p != null) {
            if (p.temperature != null) body.put("temperature", p.temperature);
            if (p.topP != null) body.put("top_p", p.topP);
            if (!p.reasoningEffort.isEmpty()) body.put("reasoning_effort", p.reasoningEffort);
            if (p.includeUsage) body.put("stream_options", java.util.Collections.singletonMap("include_usage", true));
        }
        if (!oaTools.isEmpty()) {
            body.put("tools", oaTools);
            body.put("tool_choice", "auto");
        }
        body.put("__endpoint", endpoint); // internal marker removed before serialization
        return body;
    }

    private static String requireString(Object value, String errorMessage) throws ModelException {
        if (!(value instanceof String) || ((String) value).trim().isEmpty()) {
            throw new ModelException(errorMessage);
        }
        String s = (String) value;
        if (s.length() > 128) {
            throw new ModelException(errorMessage);
        }
        return s;
    }

    // -------------------------------------------------------------------------
    // HTTP execution
    // -------------------------------------------------------------------------

    Response request(Config config, String requestJson, String apiKey, Listener listener,
                     CancelToken token) throws ModelException, CancelledException {
        if (apiKey == null || apiKey.isEmpty()) {
            throw new ModelException("尚未配置模型服务 API Key。");
        }
        Map<String, Object> body = buildOpenAiRequest(requestJson, config);
        boolean nativeWebAllowed = DeepSeekWebTools.isAllowed(config);
        String endpoint = (String) body.remove("__endpoint");
        String bodyJson = MiniJson.stringify(body);
        byte[] bodyBytes = bodyJson.getBytes(StandardCharsets.UTF_8);
        if (bodyBytes.length > MAX_REQUEST_JSON_BYTES) {
            throw new ModelException("模型请求内容超过 256 KiB 限制。");
        }
        HttpsURLConnection conn = null;
        try {
            URL url = new URL(endpoint);
            java.net.URLConnection raw = url.openConnection();
            if (!(raw instanceof HttpsURLConnection)) {
                throw new ModelException("模型服务端点必须使用 HTTPS。");
            }
            conn = (HttpsURLConnection) raw;
            if (sslSocketFactory != null) {
                conn.setSSLSocketFactory(sslSocketFactory);
            }
            if (hostnameVerifier != null) {
                conn.setHostnameVerifier(hostnameVerifier);
            }
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(connectTimeoutMs);
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestMethod("POST");
            conn.setUseCaches(false);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Accept", "text/event-stream, application/json");
            conn.setRequestProperty("Accept-Encoding", "identity");
            conn.setRequestProperty("Authorization", "Bearer " + apiKey);
            conn.setFixedLengthStreamingMode(bodyBytes.length);
            if (token != null && !token.attach(conn)) {
                throw new CancelledException();
            }
            OutputStream out = conn.getOutputStream();
            try {
                out.write(bodyBytes);
                out.flush();
            } finally {
                try {
                    out.close();
                } catch (IOException ignored) {
                }
            }
            if (token != null && token.isCancelled()) {
                throw new CancelledException();
            }
            int code = conn.getResponseCode();
            if (code >= 300 && code < 400) {
                throw new ModelException("模型服务返回重定向（HTTP " + code + "），已拒绝跟随以保护凭据。");
            }
            if (code < 200 || code >= 300) {
                throw new ModelException(mapHttpError(code));
            }
            String contentType = conn.getContentType();
            String lowerType = contentType == null ? "" : contentType.toLowerCase(java.util.Locale.ROOT);
            Response response;
            if (lowerType.contains("text/event-stream")) {
                response = readSse(conn.getInputStream(), listener, token, code, nativeWebAllowed);
            } else {
                InputStream in = conn.getInputStream();
                int maxNonSseBytes = nativeWebAllowed
                        ? DeepSeekWebTools.MAX_NATIVE_WEB_NON_SSE_BYTES
                        : MAX_NON_SSE_BYTES;
                String rawBody = readBoundedUtf8(in, maxNonSseBytes);
                if (rawBody == null) {
                    throw new ModelException("模型响应超过大小限制。");
                }
                String trimmedBody = rawBody.trim();
                if (trimmedBody.startsWith("data:") || trimmedBody.startsWith("event:")
                        || trimmedBody.startsWith(":")) {
                    response = readSse(new java.io.ByteArrayInputStream(
                            rawBody.getBytes(StandardCharsets.UTF_8)), listener, token, code,
                            nativeWebAllowed);
                } else {
                    response = parseNonSse(rawBody, code, nativeWebAllowed);
                }
            }
            return response;
        } catch (ModelException e) {
            throw e;
        } catch (CancelledException e) {
            throw e;
        } catch (SocketTimeoutException e) {
            if (token != null && token.isCancelled()) {
                throw new CancelledException();
            }
            throw new ModelException("模型服务响应超时，请稍后重试。");
        } catch (SSLException e) {
            throw new ModelException("模型服务 TLS 校验失败，请检查证书与服务地址。");
        } catch (UnknownHostException e) {
            throw new ModelException("无法解析模型服务主机名，请检查 Base URL。");
        } catch (IOException e) {
            if (token != null && token.isCancelled()) {
                throw new CancelledException();
            }
            throw new ModelException("无法连接模型服务，请检查网络与 Base URL。");
        } catch (MiniJson.JsonException e) {
            throw new ModelException("模型服务返回了无效的数据格式。");
        } finally {
            if (token != null) {
                token.detach();
            }
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Connection probe ("测试连接" button)
    // -------------------------------------------------------------------------

    /**
     * Builds the fixed probe request body used by the native "测试连接" button: one user
     * message with a fixed hello prompt, no tools, no prior messages, non-streaming, short output.
     */
    static String buildProbeRequestJson(Config config) throws ModelException {
        if (config == null) {
            throw new ModelException("模型配置无效。");
        }
        try {
            ModelEndpoint.buildChatCompletionsUrl(config.baseUrl);
        } catch (IllegalArgumentException e) {
            throw new ModelException(e.getMessage());
        }
        if (!ModelEndpoint.isValidModelName(config.model)) {
            throw new ModelException("模型名称无效，请在设置中检查模型名称。");
        }
        Map<String, Object> message = new LinkedHashMap<String, Object>();
        message.put("role", "user");
        message.put("content", PROBE_PROMPT);
        List<Object> messages = new ArrayList<Object>();
        messages.add(message);
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("model", config.model.trim());
        body.put("messages", messages);
        body.put("stream", Boolean.FALSE);
        body.put("max_tokens", Integer.valueOf(PROBE_MAX_TOKENS));
        return MiniJson.stringify(body);
    }

    /**
     * Issues exactly one short Chat Completions request for connection testing: fixed hello
     * prompt only, no tool definitions, no prior messages, no redirect following, no retries.
     * Errors are sanitized Chinese messages that include the HTTP status where applicable and
     * never echo the provider response body or API key.
     */
    Response probe(Config config, String apiKey, CancelToken token)
            throws ModelException, CancelledException {
        if (apiKey == null || apiKey.isEmpty()) {
            throw new ModelException("尚未配置模型服务 API Key。");
        }
        String bodyJson = buildProbeRequestJson(config);
        String endpoint;
        try {
            endpoint = ModelEndpoint.buildChatCompletionsUrl(config.baseUrl);
        } catch (IllegalArgumentException e) {
            throw new ModelException(e.getMessage());
        }
        byte[] bodyBytes = bodyJson.getBytes(StandardCharsets.UTF_8);
        HttpsURLConnection conn = null;
        try {
            URL url = new URL(endpoint);
            java.net.URLConnection raw = url.openConnection();
            if (!(raw instanceof HttpsURLConnection)) {
                throw new ModelException("模型服务端点必须使用 HTTPS。");
            }
            conn = (HttpsURLConnection) raw;
            if (sslSocketFactory != null) {
                conn.setSSLSocketFactory(sslSocketFactory);
            }
            if (hostnameVerifier != null) {
                conn.setHostnameVerifier(hostnameVerifier);
            }
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(connectTimeoutMs);
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestMethod("POST");
            conn.setUseCaches(false);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Accept-Encoding", "identity");
            conn.setRequestProperty("Authorization", "Bearer " + apiKey);
            conn.setFixedLengthStreamingMode(bodyBytes.length);
            if (token != null && !token.attach(conn)) {
                throw new CancelledException();
            }
            OutputStream out = conn.getOutputStream();
            try {
                out.write(bodyBytes);
                out.flush();
            } finally {
                try {
                    out.close();
                } catch (IOException ignored) {
                }
            }
            if (token != null && token.isCancelled()) {
                throw new CancelledException();
            }
            int code = conn.getResponseCode();
            if (code >= 300 && code < 400) {
                throw new ModelException("模型服务返回重定向（HTTP " + code + "），已拒绝跟随以保护凭据。");
            }
            if (code < 200 || code >= 300) {
                throw new ModelException(mapHttpError(code));
            }
            String contentType = conn.getContentType();
            String lowerType = contentType == null ? "" : contentType.toLowerCase(java.util.Locale.ROOT);
            if (lowerType.contains("text/event-stream")) {
                return readSse(conn.getInputStream(), null, token, code, false);
            }
            String rawBody = readBoundedUtf8(conn.getInputStream(), MAX_NON_SSE_BYTES);
            if (rawBody == null) {
                throw new ModelException("模型响应超过大小限制。");
            }
            String trimmed = rawBody.trim();
            if (trimmed.startsWith("data:") || trimmed.startsWith("event:")
                    || trimmed.startsWith(":")) {
                return readSse(new java.io.ByteArrayInputStream(
                        rawBody.getBytes(StandardCharsets.UTF_8)), null, token, code, false);
            }
            return parseProbeResponse(rawBody, code);
        } catch (ModelException e) {
            throw e;
        } catch (CancelledException e) {
            throw e;
        } catch (SocketTimeoutException e) {
            if (token != null && token.isCancelled()) {
                throw new CancelledException();
            }
            throw new ModelException("模型服务响应超时，请稍后重试。");
        } catch (SSLException e) {
            throw new ModelException("模型服务 TLS 校验失败，请检查证书与服务地址。");
        } catch (UnknownHostException e) {
            throw new ModelException("无法解析模型服务主机名，请检查 Base URL。");
        } catch (IOException e) {
            if (token != null && token.isCancelled()) {
                throw new CancelledException();
            }
            throw new ModelException("无法连接模型服务，请检查网络与 Base URL。");
        } catch (MiniJson.JsonException e) {
            throw new ModelException("模型服务返回了无效的数据格式。");
        } finally {
            if (token != null) {
                token.detach();
            }
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static Response parseProbeResponse(String rawBody, int httpCode)
            throws ModelException {
        Map<String, Object> obj;
        try {
            obj = MiniJson.parseObject(rawBody);
        } catch (MiniJson.JsonException e) {
            throw new ModelException("模型服务返回了无效的数据格式（HTTP " + httpCode + "）。");
        }
        if (obj.get("error") != null) {
            throw new ModelException("模型服务返回错误（HTTP " + httpCode
                    + "），请检查 Base URL、模型名称与 API Key。");
        }
        Object choicesObj = obj.get("choices");
        if (!(choicesObj instanceof List) || ((List<?>) choicesObj).isEmpty()) {
            throw new ModelException("模型服务响应格式无效（HTTP " + httpCode + "）。");
        }
        Object firstObj = ((List<?>) choicesObj).get(0);
        if (!(firstObj instanceof Map)) {
            throw new ModelException("模型服务响应格式无效（HTTP " + httpCode + "）。");
        }
        Map<?, ?> choice = (Map<?, ?>) firstObj;
        Object messageObj = choice.get("message");
        if (!(messageObj instanceof Map)) {
            messageObj = choice.get("delta");
        }
        if (!(messageObj instanceof Map)) {
            throw new ModelException("模型服务响应格式无效（HTTP " + httpCode + "）。");
        }
        Map<?, ?> message = (Map<?, ?>) messageObj;
        Object content = message.get("content");
        String text = content instanceof String ? (String) content : "";
        Object fr = choice.get("finish_reason");
        return new Response(text, new ArrayList<ToolCall>(), 0, 0, false,
                fr instanceof String ? (String) fr : "");
    }

    private static String mapHttpError(int code) {
        if (code == 400) {
            return "模型服务请求无效（HTTP 400），请检查模型名称与请求内容。";
        }
        if (code == 401 || code == 403) {
            return "模型服务鉴权失败（HTTP " + code + "），请检查设置中的 API Key 与模型权限。";
        }
        if (code == 402) {
            return "模型服务账户余额不足（HTTP 402），请检查服务商账户状态。";
        }
        if (code == 404) {
            return "模型服务端点不存在（HTTP 404），请检查 Base URL 与模型名称。";
        }
        if (code == 413) {
            return "模型请求内容过大（HTTP 413），请缩短输入后重试。";
        }
        if (code == 422) {
            return "模型请求参数无效（HTTP 422），请检查模型名称与请求内容。";
        }
        if (code == 429) {
            return "模型服务限流（HTTP 429），请稍后重试。";
        }
        if (code >= 500) {
            return "模型服务暂时不可用（HTTP " + code + "），请稍后重试。";
        }
        return "模型服务返回错误（HTTP " + code + "）。";
    }

    private static String readBoundedUtf8(InputStream in, int maxBytes) throws IOException {
        if (in == null) {
            return null;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) {
                return null;
            }
            out.write(buf, 0, n);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    // -------------------------------------------------------------------------
    // SSE streaming
    // -------------------------------------------------------------------------

    Response readSse(InputStream in, final Listener listener, final CancelToken token,
                     final int httpCode, final boolean nativeWebAllowed)
            throws ModelException, CancelledException, IOException, MiniJson.JsonException {
        final StringBuilder text = new StringBuilder();
        final TreeMap<Integer, ToolCallAccum> calls = new TreeMap<Integer, ToolCallAccum>();
        final int[] usage = new int[]{0, 0};
        final boolean[] usageComplete = new boolean[]{false};
        final String[] finishReason = new String[]{""};
        final boolean[] sawDone = new boolean[]{false};
        final ModelException[] streamError = new ModelException[1];
        final DeepSeekWebTools.Collector webCollector = nativeWebAllowed
                ? new DeepSeekWebTools.Collector()
                : null;
        final int maxLineChars = nativeWebAllowed
                ? DeepSeekWebTools.MAX_NATIVE_WEB_LINE_CHARS
                : MAX_LINE_CHARS;

        final SseParser.Sink sink = new SseParser.Sink() {
            @Override
            public void onData(String data) {
                if (streamError[0] != null || sawDone[0]) {
                    return;
                }
                String trimmed = data.trim();
                if ("[DONE]".equals(trimmed)) {
                    sawDone[0] = true;
                    return;
                }
                try {
                    applyStreamEvent(data, text, calls, usage, usageComplete, finishReason,
                            webCollector, listener, token, httpCode);
                } catch (ModelException e) {
                    streamError[0] = e;
                } catch (CancelledException e) {
                    streamError[0] = new ModelException("已取消本次模型请求。");
                } catch (MiniJson.JsonException e) {
                    streamError[0] = new ModelException(
                            "模型服务返回了无效的数据格式（HTTP " + httpCode + "）。");
                }
            }
        };

        SseParser parser = new SseParser();
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        long totalChars = 0;
        String line;
        while (true) {
            if (token != null && token.isCancelled()) {
                throw new CancelledException();
            }
            line = readLineBounded(reader, maxLineChars);
            if (line == null) {
                break;
            }
            totalChars += line.length() + 1L;
            if (totalChars > MAX_SSE_CHARS) {
                throw new ModelException("模型流式响应超过大小限制。");
            }
            parser.feedLine(line, sink);
            if (streamError[0] != null) {
                throw streamError[0];
            }
            if (sawDone[0]) {
                break;
            }
        }
        if (!sawDone[0] && streamError[0] == null) {
            parser.end(sink);
            if (streamError[0] != null) {
                throw streamError[0];
            }
        }
        if (streamError[0] != null) {
            throw streamError[0];
        }
        if (token != null && token.isCancelled()) {
            throw new CancelledException();
        }
        return finalizeResponse(text.toString(), calls, usage, usageComplete, finishReason,
                webCollector, httpCode);
    }

    private static String readLineBounded(BufferedReader reader, int maxLineChars)
            throws IOException, ModelException {
        StringBuilder sb = new StringBuilder();
        int c;
        boolean any = false;
        while ((c = reader.read()) != -1) {
            any = true;
            char ch = (char) c;
            if (ch == '\n') {
                break;
            }
            if (sb.length() >= maxLineChars) {
                throw new ModelException("模型流式响应单行超过大小限制。");
            }
            sb.append(ch);
        }
        if (!any) {
            return null;
        }
        return sb.toString();
    }

    private static void applyStreamEvent(String data, StringBuilder text,
                                         TreeMap<Integer, ToolCallAccum> calls,
                                         int[] usage, boolean[] usageComplete,
                                         String[] finishReason,
                                         DeepSeekWebTools.Collector webCollector,
                                         Listener listener,
                                         CancelToken token, int httpCode)
            throws ModelException, CancelledException, MiniJson.JsonException {
        if (token != null && token.isCancelled()) {
            throw new CancelledException();
        }
        Map<String, Object> obj = MiniJson.parseObject(data);
        if (obj.get("error") != null) {
            throw new ModelException("模型服务返回错误（HTTP " + httpCode
                    + "），请检查 Base URL、模型名称与 API Key。");
        }
        Object usageObj = obj.get("usage");
        if (usageObj instanceof Map) {
            Map<?, ?> u = (Map<?, ?>) usageObj;
            Integer in = asInt(u.get("prompt_tokens"));
            Integer out = asInt(u.get("completion_tokens"));
            if (in != null && out != null) {
                usage[0] = in.intValue();
                usage[1] = out.intValue();
                usageComplete[0] = true;
            }
            if (webCollector != null) {
                webCollector.recordUsageServerToolUse(u.get("server_tool_use"));
            }
        }
        Object choicesObj = obj.get("choices");
        if (!(choicesObj instanceof List) || ((List<?>) choicesObj).isEmpty()) {
            return;
        }
        Object first = ((List<?>) choicesObj).get(0);
        if (!(first instanceof Map)) {
            return;
        }
        Map<?, ?> choice = (Map<?, ?>) first;
        Object fr = choice.get("finish_reason");
        if (fr instanceof String && !((String) fr).isEmpty()) {
            finishReason[0] = (String) fr;
        }
        if (webCollector != null) {
            webCollector.recordServerToolEvent(choice.get("server_tool_event"));
        }
        Object deltaObj = choice.get("delta");
        if (!(deltaObj instanceof Map)) {
            deltaObj = choice.get("message");
        }
        if (!(deltaObj instanceof Map)) {
            return;
        }
        Map<?, ?> delta = (Map<?, ?>) deltaObj;
        if (webCollector != null) {
            webCollector.recordServerToolCalls(delta.get("server_tool_calls"));
            webCollector.recordAnnotations(delta.get("annotations"));
        }
        Object reasoning = delta.get("reasoning_content");
        if (reasoning instanceof String && listener != null) listener.onReasoning((String) reasoning);
        Object content = delta.get("content");
        if (content instanceof String) {
            String chunk = (String) content;
            if (!chunk.isEmpty()) {
                if (utf8Length(text.toString()) + utf8Length(chunk) > MAX_RESPONSE_TEXT_BYTES) {
                    throw new ModelException("模型输出文本超过 64 KiB 限制。");
                }
                text.append(chunk);
                if (listener != null) {
                    try {
                        listener.onDelta(chunk);
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        Object toolCallsObj = delta.get("tool_calls");
        if (toolCallsObj instanceof List) {
            for (Object tcObj : (List<?>) toolCallsObj) {
                if (!(tcObj instanceof Map)) {
                    throw new ModelException("模型返回的工具调用格式无效。");
                }
                Map<?, ?> tc = (Map<?, ?>) tcObj;
                Object typeObj = tc.get("type");
                if (typeObj instanceof String
                        && DeepSeekWebTools.isReservedServerToolName((String) typeObj)) {
                    continue;
                }
                Integer idxObj = asInt(tc.get("index"));
                int index = idxObj == null ? calls.size() : idxObj.intValue();
                if (index < 0 || index >= MAX_TOOL_CALLS) {
                    throw new ModelException("模型返回的工具调用数量超出限制。");
                }
                ToolCallAccum acc = calls.get(index);
                if (acc == null) {
                    if (calls.size() >= MAX_TOOL_CALLS) {
                        throw new ModelException("模型返回的工具调用数量超出限制。");
                    }
                    acc = new ToolCallAccum();
                    calls.put(index, acc);
                }
                Object idObj = tc.get("id");
                if (idObj instanceof String && !((String) idObj).trim().isEmpty()) {
                    String id = (String) idObj;
                    if (id.length() > 64) {
                        throw new ModelException("模型返回的工具调用编号无效。");
                    }
                    acc.id = id;
                }
                Object fnObj = tc.get("function");
                if (fnObj instanceof Map) {
                    Map<?, ?> fn = (Map<?, ?>) fnObj;
                    Object nameObj = fn.get("name");
                    if (nameObj instanceof String && !((String) nameObj).isEmpty()) {
                        String chunkName = (String) nameObj;
                        if (acc.name.isEmpty()) {
                            acc.name = chunkName;
                        } else if (!acc.name.equals(chunkName) && !acc.name.endsWith(chunkName)) {
                            acc.name = acc.name + chunkName;
                        }
                    }
                    Object argsObj = fn.get("arguments");
                    if (argsObj instanceof String) {
                        if (acc.args.length() + ((String) argsObj).length() > MAX_TOOL_ARGS_BYTES * 2) {
                            throw new ModelException("模型返回的工具参数超过 16 KiB 限制。");
                        }
                        acc.args.append((String) argsObj);
                    }
                }
            }
        }
    }

    static Response parseNonSse(String rawBody, int httpCode, boolean nativeWebAllowed)
            throws ModelException, MiniJson.JsonException {
        StringBuilder text = new StringBuilder();
        TreeMap<Integer, ToolCallAccum> calls = new TreeMap<Integer, ToolCallAccum>();
        int[] usage = new int[]{0, 0};
        boolean[] usageComplete = new boolean[]{false};
        String[] finishReason = new String[]{""};
        DeepSeekWebTools.Collector webCollector = nativeWebAllowed
                ? new DeepSeekWebTools.Collector()
                : null;
        Map<String, Object> obj;
        try {
            obj = MiniJson.parseObject(rawBody);
        } catch (MiniJson.JsonException e) {
            throw new ModelException("模型服务返回了无效的数据格式（HTTP " + httpCode + "）。");
        }
        if (obj.get("error") != null) {
            throw new ModelException("模型服务返回错误（HTTP " + httpCode
                    + "），请检查 Base URL、模型名称与 API Key。");
        }
        Object usageObj = obj.get("usage");
        if (usageObj instanceof Map) {
            Map<?, ?> u = (Map<?, ?>) usageObj;
            Integer in = asInt(u.get("prompt_tokens"));
            Integer out = asInt(u.get("completion_tokens"));
            if (in != null && out != null) {
                usage[0] = in.intValue();
                usage[1] = out.intValue();
                usageComplete[0] = true;
            }
            if (webCollector != null) {
                webCollector.recordUsageServerToolUse(u.get("server_tool_use"));
            }
        }
        Object choicesObj = obj.get("choices");
        if (choicesObj instanceof List && !((List<?>) choicesObj).isEmpty()) {
            Object first = ((List<?>) choicesObj).get(0);
            if (first instanceof Map) {
                Map<?, ?> choice = (Map<?, ?>) first;
                Object fr = choice.get("finish_reason");
                if (fr instanceof String) {
                    finishReason[0] = (String) fr;
                }
                Object msgObj = choice.get("message");
                if (msgObj instanceof Map) {
                    Map<?, ?> msg = (Map<?, ?>) msgObj;
                    if (webCollector != null) {
                        webCollector.recordServerToolCalls(msg.get("server_tool_calls"));
                        webCollector.recordAnnotations(msg.get("annotations"));
                    }
                    Object content = msg.get("content");
                    if (content instanceof String) {
                        text.append((String) content);
                    }
                    Object tcs = msg.get("tool_calls");
                    if (tcs instanceof List) {
                        int index = 0;
                        for (Object tcObj : (List<?>) tcs) {
                            if (!(tcObj instanceof Map)) {
                                throw new ModelException("模型返回的工具调用格式无效。");
                            }
                            Map<?, ?> tc = (Map<?, ?>) tcObj;
                            Object typeObj = tc.get("type");
                            if (typeObj instanceof String
                                    && DeepSeekWebTools.isReservedServerToolName((String) typeObj)) {
                                continue;
                            }
                            if (index >= MAX_TOOL_CALLS) {
                                throw new ModelException("模型返回的工具调用数量超出限制。");
                            }
                            ToolCallAccum acc = new ToolCallAccum();
                            Object idObj = tc.get("id");
                            if (idObj instanceof String) {
                                acc.id = (String) idObj;
                            }
                            Object fnObj = tc.get("function");
                            if (fnObj instanceof Map) {
                                Map<?, ?> fn = (Map<?, ?>) fnObj;
                                Object nameObj = fn.get("name");
                                if (nameObj instanceof String) {
                                    acc.name = (String) nameObj;
                                }
                                Object argsObj = fn.get("arguments");
                                if (argsObj instanceof String) {
                                    acc.args.append((String) argsObj);
                                } else if (argsObj instanceof Map) {
                                    acc.args.append(MiniJson.stringify(argsObj));
                                }
                            }
                            calls.put(index, acc);
                            index++;
                        }
                    }
                }
            }
        }
        return finalizeResponse(text.toString(), calls, usage, usageComplete, finishReason,
                webCollector, httpCode);
    }

    private static Response finalizeResponse(String text, TreeMap<Integer, ToolCallAccum> calls,
                                             int[] usage, boolean[] usageComplete,
                                             String[] finishReason,
                                             DeepSeekWebTools.Collector webCollector,
                                             int httpCode)
            throws ModelException {
        if (utf8Length(text) > MAX_RESPONSE_TEXT_BYTES) {
            throw new ModelException("模型输出文本超过 64 KiB 限制。");
        }
        List<ToolCall> toolCalls = new ArrayList<ToolCall>();
        int seq = 0;
        for (ToolCallAccum acc : calls.values()) {
            seq++;
            String name = acc.name == null ? "" : acc.name.trim();
            if (!name.matches(TOOL_NAME_PATTERN)
                    || DeepSeekWebTools.isReservedServerToolName(name)) {
                throw new ModelException("模型返回的工具名称无效。");
            }
            String id = acc.id == null || acc.id.trim().isEmpty() ? "call_" + seq : acc.id.trim();
            if (id.length() > 64) {
                throw new ModelException("模型返回的工具调用编号无效。");
            }
            String argsRaw = acc.args.length() == 0 ? "{}" : acc.args.toString();
            if (utf8Length(argsRaw) > MAX_TOOL_ARGS_BYTES) {
                throw new ModelException("模型返回的工具参数超过 16 KiB 限制。");
            }
            Object parsed;
            try {
                parsed = MiniJson.parse(argsRaw);
            } catch (MiniJson.JsonException e) {
                throw new ModelException("模型返回的工具参数不是有效的 JSON。");
            }
            if (!(parsed instanceof Map)) {
                throw new ModelException("模型返回的工具参数不是有效的 JSON 对象。");
            }
            toolCalls.add(new ToolCall(id, name, MiniJson.stringify(parsed)));
        }
        if (text.trim().isEmpty() && toolCalls.isEmpty()) {
            if ("content_filter".equals(finishReason[0])) {
                throw new ModelException("模型服务触发内容安全限制，未返回回答（HTTP " + httpCode + "）。");
            }
            throw new ModelException("模型返回了空响应（HTTP " + httpCode + "）。");
        }
        List<DeepSeekWebTools.Source> sources = webCollector == null
                ? Collections.<DeepSeekWebTools.Source>emptyList()
                : webCollector.buildSources();
        DeepSeekWebTools.ServerWebStats serverWeb = webCollector == null
                ? null
                : webCollector.buildStats();
        return new Response(text, toolCalls, usage[0], usage[1], usageComplete[0],
                finishReason[0], sources, serverWeb);
    }

    private static Integer asInt(Object value) {
        if (value instanceof Number) {
            return Integer.valueOf(((Number) value).intValue());
        }
        return null;
    }

    static int utf8Length(String s) {
        if (s == null) {
            return 0;
        }
        int bytes = 0;
        int len = s.length();
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (c < 0x80) {
                bytes += 1;
            } else if (c < 0x800) {
                bytes += 2;
            } else if (Character.isHighSurrogate(c) && i + 1 < len
                    && Character.isLowSurrogate(s.charAt(i + 1))) {
                bytes += 4;
                i++;
            } else {
                bytes += 3;
            }
        }
        return bytes;
    }
}
