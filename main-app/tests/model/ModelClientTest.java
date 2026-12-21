package dev.miuin.app;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure-JVM tests for the native model client core: endpoint policy, SSE parsing, request mapping,
 * streaming/tool-call assembly, redirect/auth/limits behavior, and cancellation. Runs against a
 * local self-signed HTTPS test server; no real model provider or paid API is contacted.
 */
public final class ModelClientTest {

    private static int passedGroups = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
    }

    private static void pass(String name) {
        passedGroups++;
        System.out.println("PASS " + name);
    }

    public static void main(String[] args) throws Exception {
        String ksPath = args[0];
        String ksPass = args[1];

        testEndpointPolicy();
        testSseParser();
        testMiniJson();
        testRequestValidation();

        SSLContext serverCtx = buildServerContext(ksPath, ksPass);
        SSLSocketFactory clientFactory = buildClientFactory(ksPath, ksPass);
        TestServer server = new TestServer(serverCtx);
        server.start();
        try {
            int port = server.port();
            testStreamingAndToolCalls(port, clientFactory);
            testNonStreamJson(port, clientFactory);
            testRedirectRejected(port, clientFactory, server);
            testAuthErrorMapping(port, clientFactory);
            testInvalidToolArgs(port, clientFactory);
            testTooManyToolCalls(port, clientFactory);
            testOversizedText(port, clientFactory);
            testCancellation(port, clientFactory);
            testEndpointNotOverridable(port, clientFactory, server);
            testDeepSeekSseCompatibility(port, clientFactory, server);
            testErrorStatusMapping(port, clientFactory);
            testContentTypeSniffing(port, clientFactory);
            testProbeConnection(port, clientFactory, server);
        } finally {
            server.stop();
        }
        System.out.println("ALL MODEL CLIENT JVM TESTS PASSED: " + passedGroups + " groups");
    }

    // ---------------------------------------------------------------------

    private static void testEndpointPolicy() {
        try {
            check("https://api.example.com/v1".equals(ModelEndpoint.normalizeBaseUrl("  https://api.example.com/v1/  ")),
                    "normalize valid https base");
            check("https://api.example.com/v1/chat/completions".equals(
                    ModelEndpoint.buildChatCompletionsUrl("https://api.example.com/v1")), "append chat/completions");
            check("https://api.example.com/v1/chat/completions".equals(
                    ModelEndpoint.buildChatCompletionsUrl("https://api.example.com/v1/chat/completions")),
                    "keep existing chat/completions");
            check("https://api.example.com:8443/v1".equals(
                    ModelEndpoint.normalizeBaseUrl("https://api.example.com:8443/v1")), "explicit non-443 port");
            check("https://api.example.com".equals(ModelEndpoint.normalizeBaseUrl("https://api.example.com:443")),
                    "drop default port");
            String[] badUrls = new String[] {
                    null, "", "  ", "http://api.example.com/v1", "ftp://api.example.com/v1",
                    "https://user:pass@api.example.com/v1", "https://api.example.com/v1?x=1",
                    "https://api.example.com/v1#frag", "https://api.example.com/v1/../v2",
                    "https://api.example.com/v1\n", "https://api.example.com/v 1",
                    "https://api.example.com/v1%2f..", "https:///v1", "https://api.example.com:99999/v1",
                    "https://api.example.com/" + repeat("a", 300),
            };
            for (String bad : badUrls) {
                boolean rejected = false;
                try {
                    ModelEndpoint.normalizeBaseUrl(bad);
                } catch (IllegalArgumentException e) {
                    rejected = true;
                }
                check(rejected, "reject invalid base url: " + bad);
            }
            check(ModelEndpoint.isValidModelName("gpt-4o-mini"), "valid model name");
            check(!ModelEndpoint.isValidModelName("bad name"), "model name with space rejected");
            check(!ModelEndpoint.isValidModelName("bad/name"), "model name slash rejected");
            check(!ModelEndpoint.isValidModelName(""), "empty model rejected");
            check(ModelEndpoint.clampMaxTokens(1) == 64, "clamp min tokens");
            check(ModelEndpoint.clampMaxTokens(999999) == 4096, "clamp max tokens");
            pass("model endpoint strict HTTPS/redirect-boundary validation");
        } catch (RuntimeException | Error e) {
            throw e;
        }
    }

    private static void testSseParser() {
        final List<String> events = new ArrayList<String>();
        SseParser.Sink sink = new SseParser.Sink() {
            @Override
            public void onData(String data) {
                events.add(data);
            }
        };
        SseParser parser = new SseParser();
        parser.feedLine(": keepalive", sink);
        parser.feedLine("event: message", sink);
        parser.feedLine("data: {\"a\":1}", sink);
        parser.feedLine("", sink);
        parser.feedLine("data: line1", sink);
        parser.feedLine("data: line2", sink);
        parser.feedLine("", sink);
        parser.feedLine("data: [DONE]", sink);
        parser.end(sink);
        check(events.size() == 3, "sse events count=" + events.size());
        check("{\"a\":1}".equals(events.get(0)), "sse single data");
        check("line1\nline2".equals(events.get(1)), "sse multiline data");
        check("[DONE]".equals(events.get(2)), "sse trailing data dispatched at end");
        List<String> crlf = new ArrayList<String>();
        SseParser p2 = new SseParser();
        p2.feedLine("data: x\r", new SseParser.Sink() {
            @Override
            public void onData(String data) {
                crlf.add(data);
            }
        });
        p2.feedLine("\r", new SseParser.Sink() {
            @Override
            public void onData(String data) {
                crlf.add(data);
            }
        });
        check(crlf.size() == 1 && "x".equals(crlf.get(0)), "sse CRLF handling");
        pass("SSE parser multiline/comments/CRLF");
    }

    private static void testMiniJson() throws Exception {
        Object parsed = MiniJson.parse("{\"a\":1,\"b\":[true,null,\"x\\n\\u4e2d\"],\"c\":-2.5e1}");
        Map<String, Object> obj = MiniJson.parseObject(MiniJson.stringify(parsed));
        check(((Number) obj.get("a")).longValue() == 1L, "json int");
        List<?> b = (List<?>) obj.get("b");
        check(Boolean.TRUE.equals(b.get(0)) && b.get(1) == null && "x\n中".equals(b.get(2)), "json array/escapes");
        boolean rejected = false;
        try {
            MiniJson.parse("{\"a\":1} trailing");
        } catch (MiniJson.JsonException e) {
            rejected = true;
        }
        check(rejected, "trailing json rejected");
        pass("MiniJson parse/serialize strictness");
    }

    private static String sampleRequest(String extra) {
        return "{\"messages\":["
                + "{\"role\":\"system\",\"content\":\"sys\"},"
                + "{\"role\":\"user\",\"content\":\"hi\"},"
                + "{\"role\":\"assistant\",\"content\":\"\",\"toolCalls\":[{\"id\":\"c1\",\"name\":\"get_local_hour\",\"args\":{}}]},"
                + "{\"role\":\"tool\",\"toolCallId\":\"c1\",\"name\":\"get_local_hour\",\"content\":{\"hour\":12}}"
                + "],\"tools\":[{\"name\":\"get_local_hour\",\"description\":\"clock\",\"parameters\":{\"type\":\"object\",\"properties\":{}}}]"
                + (extra == null ? "" : "," + extra) + "}";
    }

    private static void testRequestValidation() {
        ModelClient.Config cfg = new ModelClient.Config("https://api.example.com/v1", "test-model", 512);
        try {
            Map<String, Object> body = ModelClient.buildOpenAiRequest(sampleRequest("\"url\":\"https://evil.example/x\""), cfg);
            check("test-model".equals(body.get("model")), "model field");
            check(Integer.valueOf(512).equals(body.get("max_tokens")), "max_tokens field");
            check(Boolean.TRUE.equals(body.get("stream")), "stream true");
            check("https://api.example.com/v1/chat/completions".equals(body.get("__endpoint")),
                    "endpoint fixed by config, not request JSON");
            List<?> msgs = (List<?>) body.get("messages");
            check(msgs.size() == 4, "messages converted");
            Map<?, ?> assistant = (Map<?, ?>) msgs.get(2);
            List<?> toolCalls = (List<?>) assistant.get("tool_calls");
            Map<?, ?> call = (Map<?, ?>) toolCalls.get(0);
            check("function".equals(call.get("type")), "assistant tool_calls type");
            Map<?, ?> fn = (Map<?, ?>) call.get("function");
            check("get_local_hour".equals(fn.get("name")) && "{}".equals(fn.get("arguments")),
                    "assistant tool_calls function");
            Map<?, ?> toolMsg = (Map<?, ?>) msgs.get(3);
            check("c1".equals(toolMsg.get("tool_call_id")) && "{\"hour\":12}".equals(toolMsg.get("content")),
                    "tool result mapping");
            List<?> tools = (List<?>) body.get("tools");
            check(tools.size() == 1, "tools mapped");

            String[] badRequests = new String[] {
                    "{}",
                    "{\"messages\":[]}",
                    "{\"messages\":[{\"role\":\"hacker\",\"content\":\"x\"}]}",
                    "{\"messages\":[{\"role\":\"user\",\"content\":123}]}",
                    "{\"messages\":[{\"role\":\"assistant\",\"content\":\"\",\"toolCalls\":[{\"id\":\"c1\",\"name\":\"x\",\"args\":\"str\"}]}]}",
                    "{\"messages\":[{\"role\":\"tool\",\"content\":\"x\"}]}",
                    "{\"messages\":[{\"role\":\"user\",\"content\":\"x\"}],\"tools\":[{\"name\":\"bad name\",\"parameters\":{}}]}",
                    "{\"messages\":[{\"role\":\"user\",\"content\":\"x\"}],\"tools\":[{\"name\":\"ok\",\"parameters\":\"notobj\"}]}",
            };
            for (String bad : badRequests) {
                boolean rejected = false;
                try {
                    ModelClient.buildOpenAiRequest(bad, cfg);
                } catch (ModelClient.ModelException e) {
                    rejected = true;
                }
                check(rejected, "reject invalid request: " + bad);
            }
            // Oversized request
            StringBuilder big = new StringBuilder("{\"messages\":[{\"role\":\"user\",\"content\":\"");
            for (int i = 0; i < 270 * 1024; i++) {
                big.append('a');
            }
            big.append("\"}]}");
            boolean tooBig = false;
            try {
                ModelClient.buildOpenAiRequest(big.toString(), cfg);
            } catch (ModelClient.ModelException e) {
                tooBig = true;
            }
            check(tooBig, "reject >256KiB request");
            pass("OpenAI request mapping, tool schemas, and input validation");
        } catch (ModelClient.ModelException e) {
            throw new AssertionError("unexpected: " + e.userMessage);
        }
    }

    // ---------------------------------------------------------------------

    private static void testStreamingAndToolCalls(int port, SSLSocketFactory factory) throws Exception {
        ModelClient client = new ModelClient(factory, null, 5000, 10000);
        ModelClient.Config cfg = new ModelClient.Config("https://localhost:" + port + "/sse", "test-model", 256);
        final StringBuilder streamed = new StringBuilder();
        ModelClient.Response resp = client.request(cfg, sampleRequest(null), "test-key-123",
                new ModelClient.Listener() {
                    @Override
                    public void onDelta(String text) {
                        streamed.append(text);
                    }
                }, null);
        check("你好！".equals(resp.text), "streamed text assembled: " + resp.text);
        check("你好！".equals(streamed.toString()), "delta listener received chunks");
        check(resp.toolCalls.size() == 1, "one streamed tool call");
        ModelClient.ToolCall tc = resp.toolCalls.get(0);
        check("call_abc".equals(tc.id), "tool call id");
        check("get_local_hour".equals(tc.name), "tool call name");
        check("{\"zone\":\"local\"}".equals(tc.argsJson), "tool call args assembled: " + tc.argsJson);
        check(resp.inputTokens == 11 && resp.outputTokens == 7 && resp.usageComplete, "usage parsed");
        String js = resp.toJsJson();
        Map<String, Object> parsed = MiniJson.parseObject(js);
        check("你好！".equals(parsed.get("text")), "js json text");
        List<?> tcs = (List<?>) parsed.get("toolCalls");
        Map<?, ?> first = (Map<?, ?>) tcs.get(0);
        check(first.get("args") instanceof Map, "js json args object");
        check(TestServer.lastAuth.get().equals("Bearer test-key-123"), "authorization header present");
        Map<String, Object> sent = MiniJson.parseObject(TestServer.lastBody.get());
        check("test-model".equals(sent.get("model")), "server saw configured model");
        pass("SSE streaming deltas, tool-call assembly, usage and OpenAI request mapping");
    }

    private static void testNonStreamJson(int port, SSLSocketFactory factory) throws Exception {
        ModelClient client = new ModelClient(factory, null, 5000, 10000);
        ModelClient.Config cfg = new ModelClient.Config("https://localhost:" + port + "/json", "test-model", 256);
        ModelClient.Response resp = client.request(cfg, sampleRequest(null), "test-key-123", null, null);
        check("plain reply".equals(resp.text), "non-stream text");
        check(resp.toolCalls.size() == 1 && "get_local_hour".equals(resp.toolCalls.get(0).name),
                "non-stream tool call");
        check("{}".equals(resp.toolCalls.get(0).argsJson), "non-stream args");
        pass("non-stream JSON response fallback with tool call");
    }

    private static void testRedirectRejected(int port, SSLSocketFactory factory, TestServer server) throws Exception {
        int before = server.redirectTargetRequests.get();
        ModelClient client = new ModelClient(factory, null, 5000, 10000);
        ModelClient.Config cfg = new ModelClient.Config(
                "https://localhost:" + port + "/redirect", "test-model", 256);
        boolean rejected = false;
        String msg = "";
        try {
            client.request(cfg, sampleRequest(null), "secret-redirect-key", null, null);
        } catch (ModelClient.ModelException e) {
            rejected = true;
            msg = e.userMessage;
        }
        check(rejected && msg.contains("重定向"), "redirect must be rejected: " + msg);
        check(msg.contains("HTTP 302"), "redirect error must include HTTP status: " + msg);
        check(server.redirectTargetRequests.get() == before,
                "redirect target must never be contacted (no cross-origin credential leak)");
        check(!msg.contains("secret-redirect-key"), "error must not echo API key");
        pass("cross-origin redirect rejected without following or leaking Authorization");
    }

    private static void testAuthErrorMapping(int port, SSLSocketFactory factory) throws Exception {
        ModelClient client = new ModelClient(factory, null, 5000, 10000);
        ModelClient.Config cfg = new ModelClient.Config(
                "https://localhost:" + port + "/authfail", "test-model", 256);
        boolean rejected = false;
        String msg = "";
        try {
            client.request(cfg, sampleRequest(null), "bad-secret-key", null, null);
        } catch (ModelClient.ModelException e) {
            rejected = true;
            msg = e.userMessage;
        }
        check(rejected && msg.contains("鉴权失败"), "401 mapped to auth failure: " + msg);
        check(!msg.contains("bad-secret-key"), "auth error must not echo key");
        pass("HTTP 401 mapped to sanitized auth error without key echo");
    }

    private static void testInvalidToolArgs(int port, SSLSocketFactory factory) throws Exception {
        ModelClient client = new ModelClient(factory, null, 5000, 10000);
        ModelClient.Config cfg = new ModelClient.Config(
                "https://localhost:" + port + "/badtool", "test-model", 256);
        boolean rejected = false;
        try {
            client.request(cfg, sampleRequest(null), "test-key-123", null, null);
        } catch (ModelClient.ModelException e) {
            rejected = true;
        }
        check(rejected, "invalid tool arguments JSON must be rejected");
        pass("invalid model tool-call argument JSON rejected");
    }

    private static void testTooManyToolCalls(int port, SSLSocketFactory factory) throws Exception {
        ModelClient client = new ModelClient(factory, null, 5000, 10000);
        ModelClient.Config cfg = new ModelClient.Config(
                "https://localhost:" + port + "/toomany", "test-model", 256);
        boolean rejected = false;
        try {
            client.request(cfg, sampleRequest(null), "test-key-123", null, null);
        } catch (ModelClient.ModelException e) {
            rejected = true;
        }
        check(rejected, "more than 4 tool calls must be rejected");
        pass("tool-call count limit enforced");
    }

    private static void testOversizedText(int port, SSLSocketFactory factory) throws Exception {
        ModelClient client = new ModelClient(factory, null, 5000, 10000);
        ModelClient.Config cfg = new ModelClient.Config(
                "https://localhost:" + port + "/big", "test-model", 256);
        boolean rejected = false;
        try {
            client.request(cfg, sampleRequest(null), "test-key-123", null, null);
        } catch (ModelClient.ModelException e) {
            rejected = true;
        }
        check(rejected, "text over 64KiB must be rejected");
        pass("streamed output size limit enforced");
    }

    private static void testCancellation(int port, SSLSocketFactory factory) throws Exception {
        final ModelClient client = new ModelClient(factory, null, 5000, 20000);
        final ModelClient.Config cfg = new ModelClient.Config(
                "https://localhost:" + port + "/slow", "test-model", 256);
        final ModelClient.CancelToken token = new ModelClient.CancelToken();
        final AtomicReference<String> outcome = new AtomicReference<String>();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    client.request(cfg, sampleRequest(null), "test-key-123",
                            new ModelClient.Listener() {
                                @Override
                                public void onDelta(String text) {
                                    token.cancel();
                                }
                            }, token);
                    outcome.set("ok");
                } catch (ModelClient.CancelledException e) {
                    outcome.set("cancelled");
                } catch (ModelClient.ModelException e) {
                    outcome.set(token.isCancelled() ? "cancelled" : "error:" + e.userMessage);
                }
            }
        });
        t.start();
        t.join(7000);
        check(!t.isAlive(), "cancellation must not hang");
        check("cancelled".equals(outcome.get()), "cancel outcome=" + outcome.get());
        pass("cancellation during streaming aborts promptly");
    }

    private static void testEndpointNotOverridable(int port, SSLSocketFactory factory, TestServer server)
            throws Exception {
        ModelClient client = new ModelClient(factory, null, 5000, 10000);
        ModelClient.Config cfg = new ModelClient.Config("https://localhost:" + port + "/sse", "test-model", 256);
        String req = "{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],"
                + "\"url\":\"https://evil.example.com/v1\",\"endpoint\":\"https://evil.example.com\","
                + "\"authorization\":\"attacker\"}";
        int before = server.requestCount.get();
        client.request(cfg, req, "test-key-123", null, null);
        check(server.requestCount.get() == before + 1, "only configured endpoint contacted");
        Map<String, Object> sent = MiniJson.parseObject(TestServer.lastBody.get());
        check(!sent.containsKey("url") && !sent.containsKey("endpoint") && !sent.containsKey("authorization"),
                "model request cannot inject endpoint/headers");
        pass("model/WebView request JSON cannot override endpoint or headers");
    }

    // ---------------------------------------------------------------------

    private static void testDeepSeekSseCompatibility(int port, SSLSocketFactory factory,
                                                     TestServer server) throws Exception {
        ModelClient client = new ModelClient(factory, null, 5000, 10000);
        ModelClient.Config cfg = new ModelClient.Config(
                "https://localhost:" + port + "/deepseek", "deepseek-flash", 256);
        final StringBuilder streamed = new StringBuilder();
        int before = server.requestCount.get();
        ModelClient.Response resp = client.request(cfg, sampleRequest(null), "test-key-123",
                new ModelClient.Listener() {
                    @Override
                    public void onDelta(String text) {
                        streamed.append(text);
                    }
                }, null);
        check(server.requestCount.get() == before + 1, "deepseek request reached configured endpoint once");
        check("你好，DeepSeek".equals(resp.text), "deepseek SSE text assembled: " + resp.text);
        check("你好，DeepSeek".equals(streamed.toString()), "deepseek SSE deltas delivered");
        check(resp.toolCalls.size() == 1, "deepseek SSE tool call parsed");
        ModelClient.ToolCall tc = resp.toolCalls.get(0);
        check("call_ds".equals(tc.id), "deepseek tool call id");
        check("get-hour".equals(tc.name), "hyphen tool name accepted: " + tc.name);
        check("{\"zone\":\"local\"}".equals(tc.argsJson), "deepseek tool args: " + tc.argsJson);
        check(resp.inputTokens == 5 && resp.outputTokens == 3 && resp.usageComplete, "deepseek usage parsed");
        check("stop".equals(resp.finishReason), "deepseek finish_reason preserved");
        Map<String, Object> sent = MiniJson.parseObject(TestServer.lastBody.get());
        check("deepseek-flash".equals(sent.get("model")), "deepseek model sent");
        check(Boolean.TRUE.equals(sent.get("stream")), "chat request remains streaming");
        check(TestServer.lastAuth.get().equals("Bearer test-key-123"), "deepseek auth header");

        String hyphenToolReq = "{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],"
                + "\"tools\":[{\"name\":\"get-hour\",\"description\":\"d\","
                + "\"parameters\":{\"type\":\"object\",\"properties\":{}}}]}";
        Map<String, Object> built = ModelClient.buildOpenAiRequest(hyphenToolReq, cfg);
        List<?> builtTools = (List<?>) built.get("tools");
        Map<?, ?> builtFn = (Map<?, ?>) ((Map<?, ?>) builtTools.get(0)).get("function");
        check("get-hour".equals(builtFn.get("name")), "request tool name with hyphen accepted");
        pass("DeepSeek-compatible SSE (BOM/CRLF/reasoning/null content/usage/hyphen tool) and request");
    }

    private static void testErrorStatusMapping(int port, SSLSocketFactory factory) throws Exception {
        ModelClient client = new ModelClient(factory, null, 5000, 10000);
        int[] codes = new int[] {400, 401, 402, 403, 404, 422, 429, 500};
        for (int i = 0; i < codes.length; i++) {
            int code = codes[i];
            ModelClient.Config cfg = new ModelClient.Config(
                    "https://localhost:" + port + "/status" + code, "test-model", 256);
            boolean rejected = false;
            String msg = "";
            try {
                client.request(cfg, sampleRequest(null), "test-key-123", null, null);
            } catch (ModelClient.ModelException e) {
                rejected = true;
                msg = e.userMessage;
            }
            check(rejected, "HTTP " + code + " must be rejected");
            check(msg.contains("HTTP " + code), "HTTP " + code + " included in message: " + msg);
            check(msg.contains("模型"), "safe Chinese message for HTTP " + code + ": " + msg);
            check(!msg.contains("PROVIDER_SECRET_BODY_MARKER"), "response body never echoed: " + msg);
            check(!msg.contains("test-key-123"), "API key never echoed: " + msg);
        }
        String[] errorPaths = new String[] {"/error200", "/errorsse"};
        for (int i = 0; i < errorPaths.length; i++) {
            ModelClient.Config cfg = new ModelClient.Config(
                    "https://localhost:" + port + errorPaths[i], "test-model", 256);
            boolean rejected = false;
            String msg = "";
            try {
                client.request(cfg, sampleRequest(null), "test-key-123", null, null);
            } catch (ModelClient.ModelException e) {
                rejected = true;
                msg = e.userMessage;
            }
            check(rejected, "HTTP 200 error body must be rejected: " + errorPaths[i]);
            check(msg.contains("HTTP 200"), "HTTP 200 error includes status: " + msg);
            check(!msg.contains("PROVIDER_SECRET_BODY_MARKER"), "error body not echoed: " + msg);
            check(!msg.contains("test-key-123"), "key not echoed: " + msg);
        }
        boolean badJsonRejected = false;
        String badJsonMsg = "";
        try {
            client.request(new ModelClient.Config(
                    "https://localhost:" + port + "/badjson", "test-model", 256),
                    sampleRequest(null), "test-key-123", null, null);
        } catch (ModelClient.ModelException e) {
            badJsonRejected = true;
            badJsonMsg = e.userMessage;
        }
        check(badJsonRejected && badJsonMsg.contains("HTTP 200"),
                "malformed 200 JSON error includes HTTP code: " + badJsonMsg);
        check(!badJsonMsg.contains("PROVIDER_SECRET_BODY_MARKER")
                && !badJsonMsg.contains("test-key-123"), "malformed JSON error has no echo");
        pass("error status mapping includes HTTP code, safe Chinese, no response/key echo");
    }

    private static void testContentTypeSniffing(int port, SSLSocketFactory factory) throws Exception {
        ModelClient client = new ModelClient(factory, null, 5000, 10000);
        ModelClient.Config sseAsJson = new ModelClient.Config(
                "https://localhost:" + port + "/ctjson-sse", "test-model", 256);
        ModelClient.Response r1 = client.request(sseAsJson, sampleRequest(null), "test-key-123", null, null);
        check("mismatch".equals(r1.text), "SSE body with application/json content-type parsed: " + r1.text);
        ModelClient.Config jsonAsText = new ModelClient.Config(
                "https://localhost:" + port + "/cttext-json", "test-model", 256);
        ModelClient.Response r2 = client.request(jsonAsText, sampleRequest(null), "test-key-123", null, null);
        check("text-json".equals(r2.text), "JSON body with text/plain content-type parsed: " + r2.text);
        pass("content-type sniffing handles SSE/JSON mismatches");
    }

    private static void testProbeConnection(int port, SSLSocketFactory factory, TestServer server)
            throws Exception {
        ModelClient client = new ModelClient(factory, null, 5000, 10000);
        ModelClient.Config cfg = new ModelClient.Config(
                "https://localhost:" + port + "/probe", "deepseek-flash", 256);
        try {
            Map<String, Object> built = MiniJson.parseObject(ModelClient.buildProbeRequestJson(cfg));
            check("deepseek-flash".equals(built.get("model")), "probe request model");
            check(Boolean.FALSE.equals(built.get("stream")), "probe request non-streaming");
            check(!built.containsKey("tools"), "probe request has no tools");
            List<?> msgs = (List<?>) built.get("messages");
            check(msgs.size() == 1, "probe request has single message/no history");
            Map<?, ?> msg = (Map<?, ?>) msgs.get(0);
            check("user".equals(msg.get("role")), "probe message role user");
            check(ModelClient.PROBE_PROMPT.equals(msg.get("content")), "probe fixed hello prompt");
            check(built.get("max_tokens") instanceof Number
                    && ((Number) built.get("max_tokens")).intValue() <= 32, "probe short max_tokens");
        } catch (ModelClient.ModelException e) {
            throw new AssertionError("unexpected probe build error: " + e.userMessage);
        }
        boolean badModelRejected = false;
        try {
            ModelClient.buildProbeRequestJson(new ModelClient.Config(
                    "https://localhost:" + port + "/probe", "bad name", 64));
        } catch (ModelClient.ModelException e) {
            badModelRejected = true;
        }
        check(badModelRejected, "probe rejects invalid model name");

        int before = TestServer.probeRequestCount.get();
        ModelClient.Response resp = client.probe(cfg, "probe-secret-key", null);
        check(resp != null, "probe returned response");
        check(TestServer.probeRequestCount.get() == before + 1,
                "probe issued exactly one HTTP request");
        check("Bearer probe-secret-key".equals(TestServer.lastProbeAuth.get()), "probe auth header");
        Map<String, Object> sent = MiniJson.parseObject(TestServer.lastProbeBody.get());
        check("deepseek-flash".equals(sent.get("model")), "probe sent configured model");
        check(Boolean.FALSE.equals(sent.get("stream")), "probe sent stream=false");
        check(!sent.containsKey("tools"), "probe sent no tool definitions");
        List<?> sentMsgs = (List<?>) sent.get("messages");
        check(sentMsgs.size() == 1, "probe sent no prior messages");
        Map<?, ?> sentMsg = (Map<?, ?>) sentMsgs.get(0);
        check("user".equals(sentMsg.get("role"))
                && ModelClient.PROBE_PROMPT.equals(sentMsg.get("content")),
                "probe sent fixed hello prompt only");

        int targetBefore = server.probeTargetRequests.get();
        boolean redirectRejected = false;
        String redirectMsg = "";
        try {
            client.probe(new ModelClient.Config(
                    "https://localhost:" + port + "/proberedirect", "deepseek-flash", 256),
                    "probe-secret-key", null);
        } catch (ModelClient.ModelException e) {
            redirectRejected = true;
            redirectMsg = e.userMessage;
        }
        check(redirectRejected && redirectMsg.contains("HTTP 302") && redirectMsg.contains("重定向"),
                "probe rejects redirect with HTTP code: " + redirectMsg);
        check(server.probeTargetRequests.get() == targetBefore,
                "probe never contacts redirect target");
        check(!redirectMsg.contains("probe-secret-key"), "probe redirect error no key echo");

        boolean authRejected = false;
        String authMsg = "";
        try {
            client.probe(new ModelClient.Config(
                    "https://localhost:" + port + "/probeauth", "deepseek-flash", 256),
                    "probe-secret-key", null);
        } catch (ModelClient.ModelException e) {
            authRejected = true;
            authMsg = e.userMessage;
        }
        check(authRejected && authMsg.contains("HTTP 401") && authMsg.contains("鉴权失败"),
                "probe 401 mapped safely: " + authMsg);
        check(!authMsg.contains("PROVIDER_SECRET_BODY_MARKER") && !authMsg.contains("probe-secret-key"),
                "probe 401 never echoes response or key");

        boolean error200Rejected = false;
        String error200Msg = "";
        try {
            client.probe(new ModelClient.Config(
                    "https://localhost:" + port + "/probeerror", "deepseek-flash", 256),
                    "probe-secret-key", null);
        } catch (ModelClient.ModelException e) {
            error200Rejected = true;
            error200Msg = e.userMessage;
        }
        check(error200Rejected && error200Msg.contains("HTTP 200"),
                "probe HTTP 200 error body rejected with status: " + error200Msg);
        check(!error200Msg.contains("PROVIDER_SECRET_BODY_MARKER")
                && !error200Msg.contains("probe-secret-key"), "probe error no response/key echo");

        boolean missingKeyRejected = false;
        try {
            client.probe(cfg, "", null);
        } catch (ModelClient.ModelException e) {
            missingKeyRejected = e.userMessage.contains("API Key");
        }
        check(missingKeyRejected, "probe requires API key");
        pass("native test-connection probe: single short fixed hello request, no tools/history/redirect");
    }

    // ---------------------------------------------------------------------

    private static SSLContext buildServerContext(String path, String pass) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(path)) {
            ks.load(in, pass.toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, pass.toCharArray());
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);
        return ctx;
    }

    private static SSLSocketFactory buildClientFactory(String path, String pass) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(path)) {
            ks.load(in, pass.toCharArray());
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx.getSocketFactory();
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static final class TestServer {
        static final AtomicReference<String> lastAuth = new AtomicReference<String>("");
        static final AtomicReference<String> lastBody = new AtomicReference<String>("");
        static final AtomicInteger requestCount = new AtomicInteger(0);
        static final AtomicReference<String> lastProbeAuth = new AtomicReference<String>("");
        static final AtomicReference<String> lastProbeBody = new AtomicReference<String>("");
        static final AtomicInteger probeRequestCount = new AtomicInteger(0);
        final AtomicInteger redirectTargetRequests = new AtomicInteger(0);
        final AtomicInteger probeTargetRequests = new AtomicInteger(0);

        private final HttpsServer server;
        private final ExecutorService executor = Executors.newCachedThreadPool();

        TestServer(SSLContext ctx) throws IOException {
            server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setHttpsConfigurator(new HttpsConfigurator(ctx));
            server.setExecutor(executor);
            server.createContext("/sse/chat/completions", new Handler() {
                @Override
                void respond(HttpExchange ex, String auth) throws IOException {
                    String sse = ""
                            + "data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"你好\"}}]}\n\n"
                            + ": keepalive\n\n"
                            + "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"！\"}}]}\n\n"
                            + "data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_abc\",\"type\":\"function\",\"function\":{\"name\":\"get_local_\",\"arguments\":\"{\\\"zone\\\":\"}}]}}]}\n\n"
                            + "data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"name\":\"hour\",\"arguments\":\"\\\"local\\\"}\"}}]}}]}\n\n"
                            + "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}],\"usage\":{\"prompt_tokens\":11,\"completion_tokens\":7}}\n\n"
                            + "data: [DONE]\n\n";
                    sendSse(ex, sse);
                }
            });
            server.createContext("/json/chat/completions", new Handler() {
                @Override
                void respond(HttpExchange ex, String auth) throws IOException {
                    String body = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"plain reply\","
                            + "\"tool_calls\":[{\"id\":\"call_1\",\"type\":\"function\","
                            + "\"function\":{\"name\":\"get_local_hour\",\"arguments\":\"{}\"}}]},"
                            + "\"finish_reason\":\"tool_calls\"}],\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2}}";
                    sendJson(ex, 200, body);
                }
            });
            server.createContext("/redirect/chat/completions", new Handler() {
                @Override
                void respond(HttpExchange ex, String auth) throws IOException {
                    ex.getResponseHeaders().add("Location", "/target/chat/completions");
                    ex.sendResponseHeaders(302, -1);
                    ex.close();
                }
            });
            server.createContext("/target/chat/completions", new Handler() {
                @Override
                void respond(HttpExchange ex, String auth) throws IOException {
                    redirectTargetRequests.incrementAndGet();
                    sendJson(ex, 200, "{}");
                }
            });
            server.createContext("/authfail/chat/completions", new Handler() {
                @Override
                void respond(HttpExchange ex, String auth) throws IOException {
                    sendJson(ex, 401, "{\"error\":\"unauthorized\"}");
                }
            });
            server.createContext("/badtool/chat/completions", new Handler() {
                @Override
                void respond(HttpExchange ex, String auth) throws IOException {
                    String body = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"\","
                            + "\"tool_calls\":[{\"id\":\"call_1\",\"type\":\"function\","
                            + "\"function\":{\"name\":\"get_local_hour\",\"arguments\":\"not-json\"}}]}}]}";
                    sendJson(ex, 200, body);
                }
            });
            server.createContext("/toomany/chat/completions", new Handler() {
                @Override
                void respond(HttpExchange ex, String auth) throws IOException {
                    StringBuilder sb = new StringBuilder("{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"\",\"tool_calls\":[");
                    for (int i = 0; i < 5; i++) {
                        if (i > 0) sb.append(',');
                        sb.append("{\"id\":\"call_").append(i).append("\",\"type\":\"function\",")
                                .append("\"function\":{\"name\":\"get_local_hour\",\"arguments\":\"{}\"}}");
                    }
                    sb.append("]}}]}");
                    sendJson(ex, 200, sb.toString());
                }
            });
            server.createContext("/big/chat/completions", new Handler() {
                @Override
                void respond(HttpExchange ex, String auth) throws IOException {
                    ex.getResponseHeaders().add("Content-Type", "text/event-stream");
                    ex.sendResponseHeaders(200, 0);
                    String chunk = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"" + repeat("x", 4000) + "\"}}]}\n\n";
                    OutputStream out = ex.getResponseBody();
                    for (int i = 0; i < 20; i++) {
                        out.write(chunk.getBytes(StandardCharsets.UTF_8));
                    }
                    out.flush();
                    ex.close();
                }
            });
            server.createContext("/slow/chat/completions", new Handler() {
                @Override
                void respond(HttpExchange ex, String auth) throws IOException {
                    ex.getResponseHeaders().add("Content-Type", "text/event-stream");
                    ex.sendResponseHeaders(200, 0);
                    OutputStream out = ex.getResponseBody();
                    out.write("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"slow\"}}]}\n\n"
                            .getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    try {
                        Thread.sleep(4000);
                    } catch (InterruptedException ignored) {
                    }
                    try {
                        out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    } catch (IOException ignored) {
                    }
                    ex.close();
                }
            });
            server.createContext("/deepseek/chat/completions", new Handler() {
                @Override
                void respond(HttpExchange ex, String auth) throws IOException {
                    String sse = "\uFEFF"
                            + "data: {\"id\":\"ds1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":null,\"reasoning_content\":\"思考\"}}]}\r\n\r\n"
                            + "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"你好\"}}]}\r\n\r\n"
                            + ": keep-alive\r\n\r\n"
                            + "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"，DeepSeek\"}}]}\r\n\r\n"
                            + "data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_ds\",\"type\":\"function\",\"function\":{\"name\":\"get-hour\",\"arguments\":\"{\\\"zone\\\":\\\"local\\\"}\"}}]}}]}\r\n\r\n"
                            + "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\r\n\r\n"
                            + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":3}}\r\n\r\n"
                            + "data: [DONE]";
                    sendRaw(ex, 200, "text/event-stream;charset=UTF-8", sse);
                }
            });
            int[] statusCodes = new int[] {400, 401, 402, 403, 404, 422, 429, 500};
            for (int i = 0; i < statusCodes.length; i++) {
                final int statusCode = statusCodes[i];
                server.createContext("/status" + statusCode + "/chat/completions", new Handler() {
                    @Override
                    void respond(HttpExchange ex, String auth) throws IOException {
                        sendJson(ex, statusCode,
                                "{\"error\":{\"message\":\"PROVIDER_SECRET_BODY_MARKER\"}}");
                    }
                });
            }
            server.createContext("/error200/chat/completions", new Handler() {
                @Override
                void respond(HttpExchange ex, String auth) throws IOException {
                    sendJson(ex, 200,
                            "{\"error\":{\"message\":\"PROVIDER_SECRET_BODY_MARKER\"}}");
                }
            });
            server.createContext("/errorsse/chat/completions", new Handler() {
                @Override
                void respond(HttpExchange ex, String auth) throws IOException {
                    sendSse(ex, "data: {\"error\":{\"message\":\"PROVIDER_SECRET_BODY_MARKER\"}}\n\n");
                }
            });
            server.createContext("/ctjson-sse/chat/completions", new Handler() {
                @Override
                void respond(HttpExchange ex, String auth) throws IOException {
                    sendRaw(ex, 200, "application/json; charset=utf-8",
                            "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"mismatch\"}}]}\n\n"
                                    + "data: [DONE]\n\n");
                }
            });
            server.createContext("/cttext-json/chat/completions", new Handler() {
                @Override
                void respond(HttpExchange ex, String auth) throws IOException {
                    sendRaw(ex, 200, "text/plain; charset=utf-8",
                            "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"text-json\"},"
                                    + "\"finish_reason\":\"stop\"}]}");
                }
            });
            server.createContext("/badjson/chat/completions", new Handler() {
                @Override
                void respond(HttpExchange ex, String auth) throws IOException {
                    sendRaw(ex, 200, "application/json; charset=utf-8",
                            "not-json PROVIDER_SECRET_BODY_MARKER");
                }
            });
            server.createContext("/probe/chat/completions", new Handler() {
                @Override
                void respond(HttpExchange ex, String auth) throws IOException {
                    probeRequestCount.incrementAndGet();
                    lastProbeAuth.set(auth == null ? "" : auth);
                    lastProbeBody.set(Handler.lastRequestBody.get());
                    sendJson(ex, 200,
                            "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"你好！\"},"
                                    + "\"finish_reason\":\"stop\"}]}");
                }
            });
            server.createContext("/probeauth/chat/completions", new Handler() {
                @Override
                void respond(HttpExchange ex, String auth) throws IOException {
                    sendJson(ex, 401,
                            "{\"error\":{\"message\":\"PROVIDER_SECRET_BODY_MARKER\"}}");
                }
            });
            server.createContext("/probeerror/chat/completions", new Handler() {
                @Override
                void respond(HttpExchange ex, String auth) throws IOException {
                    sendJson(ex, 200,
                            "{\"error\":{\"message\":\"PROVIDER_SECRET_BODY_MARKER\"}}");
                }
            });
            server.createContext("/proberedirect/chat/completions", new Handler() {
                @Override
                void respond(HttpExchange ex, String auth) throws IOException {
                    ex.getResponseHeaders().add("Location", "/probetarget/chat/completions");
                    ex.sendResponseHeaders(302, -1);
                    ex.close();
                }
            });
            server.createContext("/probetarget/chat/completions", new Handler() {
                @Override
                void respond(HttpExchange ex, String auth) throws IOException {
                    probeTargetRequests.incrementAndGet();
                    sendJson(ex, 200, "{}");
                }
            });
        }

        void start() {
            server.start();
        }

        int port() {
            return server.getAddress().getPort();
        }

        void stop() {
            server.stop(0);
            executor.shutdownNow();
        }

        abstract static class Handler implements HttpHandler {
            static final AtomicReference<String> lastRequestBody =
                    new AtomicReference<String>("");

            @Override
            public void handle(HttpExchange ex) throws IOException {
                String auth = ex.getRequestHeaders().getFirst("Authorization");
                String body = readAll(ex.getRequestBody());
                lastRequestBody.set(body);
                String path = ex.getRequestURI().getPath();
                if ("/sse/chat/completions".equals(path)
                        || "/deepseek/chat/completions".equals(path)) {
                    requestCount.incrementAndGet();
                    lastAuth.set(auth == null ? "" : auth);
                    lastBody.set(body);
                }
                if (!"Bearer test-key-123".equals(auth)
                        && !"Bearer bad-secret-key".equals(auth)
                        && !"Bearer secret-redirect-key".equals(auth)
                        && !"Bearer probe-secret-key".equals(auth)) {
                    sendJson(ex, 401, "{\"error\":\"bad auth\"}");
                    return;
                }
                respond(ex, auth);
            }

            abstract void respond(HttpExchange ex, String auth) throws IOException;

            void sendSse(HttpExchange ex, String sse) throws IOException {
                sendRaw(ex, 200, "text/event-stream; charset=utf-8", sse);
            }

            void sendRaw(HttpExchange ex, int statusCode, String contentType, String body)
                    throws IOException {
                ex.getResponseHeaders().add("Content-Type", contentType);
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(statusCode, bytes.length);
                OutputStream out = ex.getResponseBody();
                out.write(bytes);
                out.close();
            }

            void sendJson(HttpExchange ex, int code, String json) throws IOException {
                ex.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
                byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(code, bytes.length);
                OutputStream out = ex.getResponseBody();
                out.write(bytes);
                out.close();
            }
        }
    }

    private static String repeat(String s, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append(s);
        }
        return sb.toString();
    }
}
