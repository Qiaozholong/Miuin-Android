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
        testDeepSeekNativeWebGuardAndRequestBuilding();
        testDeepSeekNativeWebSseFixtures();
        testDeepSeekNativeWebNonStreamFixtures();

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
            testDeepSeekNativeWebGuardAndProbeOverHttps(port, clientFactory, server);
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
    // DeepSeek native server web_search + read_url regression tests
    // ---------------------------------------------------------------------

    private static String requestWithMixedWebAndLocalTools(String extra) {
        return "{\"messages\":[{\"role\":\"user\",\"content\":\"查一下 https://example.org 的更新\"}],"
                + "\"tools\":["
                + "{\"name\":\"get_local_hour\",\"description\":\"clock\",\"parameters\":{\"type\":\"object\",\"properties\":{}}},"
                + "{\"name\":\"web_search\",\"description\":\"client search\",\"parameters\":{\"type\":\"object\",\"properties\":{\"query\":{\"type\":\"string\"}}}},"
                + "{\"name\":\"web_fetch\",\"description\":\"client fetch\",\"parameters\":{\"type\":\"object\",\"properties\":{\"url\":{\"type\":\"string\"}}}},"
                + "{\"name\":\"download_file\",\"description\":\"client download\",\"parameters\":{\"type\":\"object\",\"properties\":{\"url\":{\"type\":\"string\"},\"path\":{\"type\":\"string\"}}}},"
                + "{\"name\":\"read_file\",\"description\":\"workspace read\",\"parameters\":{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\"}}}}"
                + "]"
                + (extra == null ? "" : "," + extra)
                + "}";
    }

    private static List<String> toolSummaryList(Map<String, Object> body) {
        List<String> out = new ArrayList<String>();
        Object toolsObj = body.get("tools");
        if (!(toolsObj instanceof List)) {
            return out;
        }
        for (Object item : (List<?>) toolsObj) {
            Map<?, ?> t = (Map<?, ?>) item;
            String type = String.valueOf(t.get("type"));
            if ("function".equals(type)) {
                Map<?, ?> fn = (Map<?, ?>) t.get("function");
                out.add("fn:" + fn.get("name"));
            } else {
                out.add("type:" + type + ":" + t.size());
            }
        }
        return out;
    }

    private static void testDeepSeekNativeWebGuardAndRequestBuilding() throws Exception {
        // Existing constructors default nativeWeb to false.
        ModelClient.Config legacy3 = new ModelClient.Config("https://api.deepseek.com", "deepseek-flash", 512);
        ModelClient.Config legacy4 = new ModelClient.Config("https://api.deepseek.com/v1", "deepseek-flash", 512, null);
        check(!legacy3.nativeWeb && !DeepSeekWebTools.isAllowed(legacy3), "3-arg Config defaults nativeWeb=false");
        check(!legacy4.nativeWeb && !DeepSeekWebTools.isAllowed(legacy4), "4-arg Config defaults nativeWeb=false");

        // All exact allowed DeepSeek endpoints with model deepseek-flash.
        String[] allowedUrls = new String[] {
                "https://api.deepseek.com",
                "https://api.deepseek.com/",
                "https://api.deepseek.com:443",
                "https://api.deepseek.com:443/",
                "https://API.DEEPSEEK.COM",
                "https://api.deepseek.com/v1",
                "https://api.deepseek.com/v1/",
                "https://api.deepseek.com:443/v1",
                "https://api.deepseek.com/chat/completions",
                "https://api.deepseek.com/v1/chat/completions",
                "https://api.deepseek.com:443/v1/chat/completions/"
        };
        for (String url : allowedUrls) {
            ModelClient.Config cfg = new ModelClient.Config(url, "deepseek-flash", 512, null, true);
            check(DeepSeekWebTools.isAllowed(cfg), "allow exact deepseek endpoint: " + url);
            Map<String, Object> body = ModelClient.buildOpenAiRequest(
                    requestWithMixedWebAndLocalTools(null), cfg);
            List<String> tools = toolSummaryList(body);
            check(tools.equals(Arrays.asList(
                    "fn:get_local_hour",
                    "fn:read_file",
                    "type:deepseek_web_search:1",
                    "type:deepseek_read_url:1")),
                    "native mode filters client web tools and keeps local tools for " + url + ": " + tools);
            check("auto".equals(body.get("tool_choice")), "tool_choice stays auto");
        }

        // Empty tools list still receives native server tools when allowed.
        ModelClient.Config allowedCfg = new ModelClient.Config(
                "https://api.deepseek.com/v1", " deepseek-flash ", 512, null, true);
        Map<String, Object> noClientToolsBody = ModelClient.buildOpenAiRequest(
                "{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}", allowedCfg);
        check(toolSummaryList(noClientToolsBody).equals(Arrays.asList(
                "type:deepseek_web_search:1",
                "type:deepseek_read_url:1")),
                "native tools appended even when request omits client tools");

        // Guard rejections: wrong host, port, path, scheme, or model.
        String[][] blockedTargets = new String[][] {
                {"https://api.deepseek.com.evil.com", "deepseek-flash"},
                {"https://sub.api.deepseek.com", "deepseek-flash"},
                {"https://api.openai.com/v1", "deepseek-flash"},
                {"https://api.deepseek.com:8443", "deepseek-flash"},
                {"https://api.deepseek.com:444/v1", "deepseek-flash"},
                {"https://api.deepseek.com/beta", "deepseek-flash"},
                {"https://api.deepseek.com/beta/chat/completions", "deepseek-flash"},
                {"https://api.deepseek.com/anthropic/v1", "deepseek-flash"},
                {"https://api.deepseek.com/v2", "deepseek-flash"},
                {"https://api.deepseek.com/V1", "deepseek-flash"},
                {"https://api.deepseek.com//v1", "deepseek-flash"},
                {"https://api.deepseek.com/v1//", "deepseek-flash"},
                {"https://api.deepseek.com/v1/extra", "deepseek-flash"},
                {"http://api.deepseek.com", "deepseek-flash"},
                {"https://user:pass@api.deepseek.com/v1", "deepseek-flash"},
                {"https://api.deepseek.com/v1?x=1", "deepseek-flash"},
                {"https://api.deepseek.com/v1#frag", "deepseek-flash"},
                {"https://api.deepseek.com", "deepseek-chat"},
                {"https://api.deepseek.com/v1", "deepseek-reasoner"},
                {"https://api.deepseek.com", "DeepSeek-Flash"},
                {"https://api.deepseek.com", "deepseek-flash-2"},
                {"https://api.deepseek.com", ""}
        };
        for (String[] target : blockedTargets) {
            ModelClient.Config blocked = new ModelClient.Config(target[0], target[1], 512, null, true);
            check(!DeepSeekWebTools.isAllowed(blocked),
                    "guard must block " + target[0] + " / " + target[1]);
        }

        // Valid non-DeepSeek endpoint/model with nativeWeb=true: no server tools injected, client web tools kept.
        ModelClient.Config wrongModelCfg = new ModelClient.Config(
                "https://api.deepseek.com/v1", "deepseek-chat", 512, null, true);
        Map<String, Object> wrongModelBody = ModelClient.buildOpenAiRequest(
                requestWithMixedWebAndLocalTools(null), wrongModelCfg);
        check(toolSummaryList(wrongModelBody).equals(Arrays.asList(
                "fn:get_local_hour", "fn:web_search", "fn:web_fetch", "fn:download_file", "fn:read_file")),
                "guarded-out config never adds server tools or strips client web tools");

        // JS cannot enable nativeWeb or inject server options/tools when config disables it.
        String jsSpoofReq = requestWithMixedWebAndLocalTools(
                "\"nativeWeb\":true,\"web_search_options\":{\"search_context_size\":\"high\"},"
                        + "\"safety_check\":{\"level\":\"low\"},\"title\":true,"
                        + "\"tool_choice\":{\"type\":\"deepseek_web_search\"}");
        Map<String, Object> spoofBody = ModelClient.buildOpenAiRequest(jsSpoofReq, legacy3);
        check(!spoofBody.containsKey("nativeWeb")
                && !spoofBody.containsKey("web_search_options")
                && !spoofBody.containsKey("safety_check")
                && !spoofBody.containsKey("title"),
                "JS cannot inject top-level DeepSeek server options");
        check("auto".equals(spoofBody.get("tool_choice")), "JS cannot override tool_choice");
        check(toolSummaryList(spoofBody).equals(Arrays.asList(
                "fn:get_local_hour", "fn:web_search", "fn:web_fetch", "fn:download_file", "fn:read_file")),
                "JS cannot enable native web tools when config.nativeWeb=false");

        // JS cannot inject raw server tool objects or reserved server tool names in tools or history.
        String[] jsInjections = new String[] {
                "{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"tools\":[{\"type\":\"deepseek_web_search\"}]}",
                "{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"tools\":[{\"type\":\"deepseek_read_url\"}]}",
                "{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"tools\":[{\"name\":\"deepseek_web_search\",\"description\":\"x\",\"parameters\":{\"type\":\"object\"}}]}",
                "{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"tools\":[{\"name\":\"deepseek_read_url\",\"description\":\"x\",\"parameters\":{\"type\":\"object\"}}]}",
                "{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"},{\"role\":\"assistant\",\"content\":\"\",\"toolCalls\":[{\"id\":\"c1\",\"name\":\"deepseek_web_search\",\"args\":{}}]}]}"
        };
        for (String bad : jsInjections) {
            boolean rejected = false;
            try {
                ModelClient.buildOpenAiRequest(bad, legacy3);
            } catch (ModelClient.ModelException e) {
                rejected = true;
            }
            check(rejected, "reject JS server-tool injection: " + bad);
        }

        // Probe must never leak native web tools even for exact DeepSeek config with nativeWeb=true.
        Map<String, Object> probeBuilt = MiniJson.parseObject(ModelClient.buildProbeRequestJson(allowedCfg));
        check(!probeBuilt.containsKey("tools") && !probeBuilt.containsKey("tool_choice"),
                "probe request never includes native web tools");
        check(Boolean.FALSE.equals(probeBuilt.get("stream")), "probe stays non-streaming");
        pass("DeepSeek native web guard, client-web filtering, JS injection defense, and probe isolation");
    }

    private static void testDeepSeekNativeWebSseFixtures() throws Exception {
        ModelClient client = new ModelClient();
        String realisticSse = ""
                + "data: {\"id\":\"ds-web-1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":null,\"reasoning_content\":\"先读链接再查背景。\"}}]}\n\n"
                + "data: {\"choices\":[{\"index\":0,\"server_tool_event\":{\"type\":\"step_reasoning_done\",\"step\":0}}]}\n\n"
                + "data: {\"choices\":[{\"index\":0,\"delta\":{},\"server_tool_event\":{\"type\":\"call_started\",\"step\":0,\"call\":{\"index\":0,\"id\":\"srvtoolu_rl_00_a1\",\"type\":\"deepseek_read_url\",\"kind\":\"read_link\",\"action\":{\"type\":\"read_link\",\"url\":\"https://example.org/post\"}}}}]}\n\n"
                + "data: {\"choices\":[{\"index\":0,\"delta\":{},\"server_tool_event\":{\"type\":\"call_started\",\"step\":0,\"call\":{\"index\":1,\"id\":\"srvtoolu_rl_00_b2\",\"type\":\"deepseek_read_url\",\"kind\":\"read_link\",\"action\":{\"type\":\"read_link\",\"url\":\"https://blocked.example.org/private\"}}}}]}\n\n"
                + "data: {\"choices\":[{\"index\":0,\"delta\":{},\"server_tool_event\":{\"type\":\"call_completed\",\"step\":0,\"call\":{\"index\":0,\"id\":\"srvtoolu_rl_00_a1\",\"type\":\"deepseek_read_url\",\"kind\":\"read_link\",\"action\":{\"type\":\"read_link\",\"url\":\"https://example.org/post\"},\"status\":\"completed\",\"page\":{\"url\":\"https://example.org/post\",\"title\":\"Post Overview\",\"published_at\":\"2026-01-02\"}}}}]}\n\n"
                + "data: {\"choices\":[{\"index\":0,\"delta\":{},\"server_tool_event\":{\"type\":\"call_completed\",\"step\":0,\"call\":{\"index\":1,\"id\":\"srvtoolu_rl_00_b2\",\"type\":\"deepseek_read_url\",\"kind\":\"read_link\",\"action\":{\"type\":\"read_link\",\"url\":\"https://blocked.example.org/private\"},\"status\":\"failed\",\"page\":{\"url\":\"https://blocked.example.org/private\",\"title\":\"Should Not Show\"},\"error\":{\"code\":\"url_not_accessible\"}}}}]}\n\n"
                + ": keep-alive\n\n"
                + "data: {\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"继续搜索。\"}}]}\n\n"
                + "data: {\"choices\":[{\"index\":0,\"server_tool_event\":{\"type\":\"step_reasoning_done\",\"step\":1}}]}\n\n"
                + "data: {\"choices\":[{\"index\":0,\"delta\":{},\"server_tool_event\":{\"type\":\"call_started\",\"step\":1,\"call\":{\"index\":0,\"id\":\"srvtoolu_s_01_c3\",\"type\":\"deepseek_web_search\",\"kind\":\"deep_search\",\"action\":{\"type\":\"search\",\"queries\":[\"DeepSeek V4.1\"]}}}}]}\n\n"
                + "data: {\"choices\":[{\"index\":0,\"delta\":{},\"server_tool_event\":{\"type\":\"call_completed\",\"step\":1,\"call\":{\"index\":0,\"id\":\"srvtoolu_s_01_c3\",\"type\":\"deepseek_web_search\",\"kind\":\"deep_search\",\"action\":{\"type\":\"search\",\"queries\":[\"DeepSeek V4.1\"]},\"status\":\"completed\",\"sources\":[{\"type\":\"url\",\"url\":\"https://news.example.org/uncited\",\"title\":\"Uncited Result\",\"snippet\":\"RAW_SNIPPET_DO_NOT_LEAK\",\"site_icon\":\"https://cdn.deepseek.com/icon\"},{\"type\":\"url\",\"url\":\"https://docs.example.org/release\",\"title\":\"Release Notes Official\",\"snippet\":\"RAW_SNIPPET_2\"},{\"type\":\"url\",\"url\":\"http://insecure.example.org/a\",\"title\":\"HTTP Bad\"}]}}}]} \n\n"
                + "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"根据官方发布说明，\"}}]}\n\n"
                + "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"更新包含联网工具。\"}}]}\n\n"
                + "data: {\"choices\":[{\"index\":0,\"finish_reason\":\"stop\",\"delta\":{\"annotations\":["
                + "{\"type\":\"url_citation\",\"url_citation\":{\"url\":\"https://docs.example.org/release#top\",\"title\":\"https://docs.example.org/release#top\",\"start_index\":0,\"end_index\":8}},"
                + "{\"type\":\"url_citation\",\"url_citation\":{\"url\":\"http://insecure.example.org/cited\",\"title\":\"Bad HTTP\",\"start_index\":8,\"end_index\":10}},"
                + "{\"type\":\"url_citation\",\"url_citation\":{\"url\":\"javascript:alert(1)\",\"title\":\"XSS\",\"start_index\":10,\"end_index\":12}},"
                + "{\"type\":\"url_citation\",\"url_citation\":{\"url\":\"https://127.0.0.1/secret\",\"title\":\"Loopback\",\"start_index\":12,\"end_index\":14}},"
                + "{\"type\":\"url_citation\",\"url_citation\":{\"url\":\"https://docs.example.org/release\",\"title\":\"Duplicate\",\"start_index\":14,\"end_index\":16}}"
                + "],\"server_tool_calls\":["
                + "{\"index\":0,\"reasoning_content\":\"先读链接再查背景。\",\"calls\":["
                + "{\"index\":0,\"id\":\"srvtoolu_rl_00_a1\",\"type\":\"deepseek_read_url\",\"kind\":\"read_link\",\"action\":{\"type\":\"read_link\",\"url\":\"https://example.org/post\"},\"status\":\"completed\",\"page\":{\"url\":\"https://example.org/post\",\"title\":\"Post Overview\",\"published_at\":\"2026-01-02\"},\"signature\":\"SECRET_SIG_BASE64_DO_NOT_LEAK\"},"
                + "{\"index\":1,\"id\":\"srvtoolu_rl_00_b2\",\"type\":\"deepseek_read_url\",\"kind\":\"read_link\",\"action\":{\"type\":\"read_link\",\"url\":\"https://blocked.example.org/private\"},\"status\":\"failed\",\"error\":{\"code\":\"url_not_accessible\"}}"
                + "]},"
                + "{\"index\":1,\"reasoning_content\":\"继续搜索。\",\"calls\":["
                + "{\"index\":0,\"id\":\"srvtoolu_s_01_c3\",\"type\":\"deepseek_web_search\",\"kind\":\"deep_search\",\"action\":{\"type\":\"search\",\"queries\":[\"DeepSeek V4.1\"]},\"status\":\"completed\",\"sources\":[{\"type\":\"url\",\"url\":\"https://news.example.org/uncited\",\"title\":\"Uncited Result\",\"encrypted_content\":\"ENC_DO_NOT_LEAK\",\"snippet\":\"RAW_SNIPPET_DO_NOT_LEAK\"},{\"type\":\"url\",\"url\":\"https://docs.example.org/release\",\"title\":\"Release Notes Official\"}]}"
                + "]}"
                + "]}}]}\n\n"
                + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":1200,\"completion_tokens\":88,\"server_tool_use\":{\"tool_search\":1,\"tool_fetch\":2,\"tool_image_search\":0}}}\n\n"
                + "data: [DONE]\n\n";

        final StringBuilder deltas = new StringBuilder();
        final StringBuilder reasoning = new StringBuilder();
        ModelClient.Response resp = client.readSse(
                new java.io.ByteArrayInputStream(realisticSse.getBytes(StandardCharsets.UTF_8)),
                new ModelClient.Listener() {
                    @Override
                    public void onDelta(String text) {
                        deltas.append(text);
                    }

                    @Override
                    public void onReasoning(String text) {
                        reasoning.append(text);
                    }
                }, null, 200, true);

        check("根据官方发布说明，更新包含联网工具。".equals(resp.text), "SSE text assembled");
        check(resp.text.equals(deltas.toString()), "SSE deltas delivered");
        check("先读链接再查背景。继续搜索。".equals(reasoning.toString()), "SSE reasoning delivered");
        check(resp.toolCalls.isEmpty(), "server tool calls never fed as client toolCalls");
        check(resp.inputTokens == 1200 && resp.outputTokens == 88 && resp.usageComplete, "SSE usage parsed");
        check(resp.serverWeb != null, "serverWeb metadata present");
        check(resp.serverWeb.search == 1 && resp.serverWeb.fetch == 2 && resp.serverWeb.failed == 1,
                "deduplicated serverWeb counts search=1 fetch=2 failed=1, got "
                        + resp.serverWeb.search + "/" + resp.serverWeb.fetch + "/" + resp.serverWeb.failed);

        // Actual citation prioritized first, title enriched from sources, HTTP/JS/IP/failed excluded.
        check(resp.sources.size() == 3, "3 valid HTTPS sources expected, got " + resp.sources.size());
        check("https://docs.example.org/release".equals(resp.sources.get(0).url),
                "cited URL prioritized first: " + resp.sources.get(0).url);
        check("Release Notes Official".equals(resp.sources.get(0).title),
                "URL-only citation title enriched from sources: " + resp.sources.get(0).title);
        check("https://example.org/post".equals(resp.sources.get(1).url)
                && "Post Overview".equals(resp.sources.get(1).title),
                "read_link page follows citation");
        check("https://news.example.org/uncited".equals(resp.sources.get(2).url),
                "uncited search result follows page");

        String jsJson = resp.toJsJson();
        check(!jsJson.contains("SECRET_SIG_BASE64_DO_NOT_LEAK")
                && !jsJson.contains("RAW_SNIPPET_DO_NOT_LEAK")
                && !jsJson.contains("ENC_DO_NOT_LEAK")
                && !jsJson.contains("signature")
                && !jsJson.contains("server_tool_calls")
                && !jsJson.contains("server_tool_event")
                && !jsJson.contains("annotations")
                && !jsJson.contains("site_icon")
                && !jsJson.contains("url_not_accessible")
                && !jsJson.contains("insecure.example.org")
                && !jsJson.contains("javascript:")
                && !jsJson.contains("127.0.0.1")
                && !jsJson.contains("blocked.example.org"),
                "toJsJson leaks zero signatures, raw metadata, failed pages, or non-HTTPS URLs");

        Map<String, Object> parsedJs = MiniJson.parseObject(jsJson);
        List<?> jsSources = (List<?>) parsedJs.get("sources");
        check(jsSources.size() == 3, "jsJson sources length");
        for (Object sObj : jsSources) {
            Map<?, ?> s = (Map<?, ?>) sObj;
            check(s.size() == 2 && s.containsKey("url") && s.containsKey("title"),
                    "each source has only url and title keys");
        }
        Map<?, ?> jsServerWeb = (Map<?, ?>) parsedJs.get("serverWeb");
        check(((Number) jsServerWeb.get("search")).intValue() == 1
                && ((Number) jsServerWeb.get("fetch")).intValue() == 2
                && ((Number) jsServerWeb.get("failed")).intValue() == 1,
                "jsJson serverWeb counts match");

        // Same SSE with nativeWebAllowed=false must not leak sources or serverWeb.
        ModelClient.Response disabledResp = client.readSse(
                new java.io.ByteArrayInputStream(realisticSse.getBytes(StandardCharsets.UTF_8)),
                null, null, 200, false);
        check(disabledResp.sources.isEmpty() && disabledResp.serverWeb == null,
                "nativeWebAllowed=false suppresses sources/serverWeb");
        Map<String, Object> disabledJs = MiniJson.parseObject(disabledResp.toJsJson());
        check(!disabledJs.containsKey("sources") && !disabledJs.containsKey("serverWeb"),
                "disabled toJsJson has no sources or serverWeb keys");

        // Unfinished call_started counts as failed when stream ends without call_completed.
        String unfinishedSse = ""
                + "data: {\"choices\":[{\"index\":0,\"server_tool_event\":{\"type\":\"call_started\",\"step\":0,\"call\":{\"index\":0,\"id\":\"srvtoolu_ds_00_open\",\"type\":\"deepseek_web_search\",\"kind\":\"deep_search\",\"action\":{\"type\":\"open_page\",\"url\":\"https://example.org/slow\"}}}}]}\n\n"
                + "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"未能打开页面。\"},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
        ModelClient.Response unfinishedResp = client.readSse(
                new java.io.ByteArrayInputStream(unfinishedSse.getBytes(StandardCharsets.UTF_8)),
                null, null, 200, true);
        check(unfinishedResp.serverWeb != null
                && unfinishedResp.serverWeb.search == 0
                && unfinishedResp.serverWeb.fetch == 1
                && unfinishedResp.serverWeb.failed == 1,
                "uncompleted call_started counts as failed fetch");

        // Server tool calls + real client function call in same response: only client function enters toolCalls.
        String mixedCallsSse = ""
                + "data: {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_local_1\",\"type\":\"function\",\"function\":{\"name\":\"get_local_hour\",\"arguments\":\"{}\"}}],\"server_tool_calls\":[{\"index\":0,\"calls\":[{\"index\":0,\"id\":\"srvtoolu_s_1\",\"type\":\"deepseek_web_search\",\"kind\":\"search\",\"action\":{\"type\":\"search\",\"queries\":[\"time\"]},\"status\":\"completed\",\"sources\":[{\"type\":\"url\",\"url\":\"https://time.example.org/\",\"title\":\"Time\"}]}]}]},\"finish_reason\":\"tool_calls\"}]}\n\n"
                + "data: [DONE]\n\n";
        ModelClient.Response mixedResp = client.readSse(
                new java.io.ByteArrayInputStream(mixedCallsSse.getBytes(StandardCharsets.UTF_8)),
                null, null, 200, true);
        check(mixedResp.toolCalls.size() == 1 && "get_local_hour".equals(mixedResp.toolCalls.get(0).name),
                "real client function tool call preserved alongside server_tool_calls");
        check(mixedResp.serverWeb != null && mixedResp.serverWeb.search == 1,
                "server_tool_calls recorded separately from client toolCalls");

        // Large final SSE chunk (>64 KiB encrypted signature) accepted in native web mode, rejected in normal mode.
        String bigSig = repeat("A", 80 * 1024);
        String bigSigSse = ""
                + "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"摘要完成。\",\"server_tool_calls\":[{\"index\":0,\"calls\":[{\"index\":0,\"id\":\"srvtoolu_rl_big\",\"type\":\"deepseek_read_url\",\"kind\":\"read_link\",\"action\":{\"type\":\"read_link\",\"url\":\"https://example.org/long\"},\"status\":\"completed\",\"page\":{\"url\":\"https://example.org/long\",\"title\":\"Long Article\"},\"signature\":\"" + bigSig + "\"}]}]},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
        ModelClient.Response bigSigResp = client.readSse(
                new java.io.ByteArrayInputStream(bigSigSse.getBytes(StandardCharsets.UTF_8)),
                null, null, 200, true);
        check("摘要完成。".equals(bigSigResp.text) && bigSigResp.sources.size() == 1
                && !bigSigResp.toJsJson().contains("AAAA"),
                "large native-web final SSE line parsed without leaking signature");
        boolean normalLineLimitRejected = false;
        try {
            client.readSse(new java.io.ByteArrayInputStream(bigSigSse.getBytes(StandardCharsets.UTF_8)),
                    null, null, 200, false);
        } catch (ModelClient.ModelException e) {
            normalLineLimitRejected = true;
        }
        check(normalLineLimitRejected, "non-native mode preserves 64 KiB single-line SSE cap");

        // content_filter empty response maps to safe Chinese error without leaking signature.
        String filterSse = ""
                + "data: {\"choices\":[{\"index\":0,\"finish_reason\":\"content_filter\",\"delta\":{\"content\":\"\",\"server_tool_calls\":[{\"index\":0,\"calls\":[{\"index\":0,\"id\":\"srvtoolu_rl_f\",\"type\":\"deepseek_read_url\",\"kind\":\"read_link\",\"action\":{\"type\":\"read_link\",\"url\":\"https://example.org/x\"},\"status\":\"completed\",\"signature\":\"SECRET_FILTER_SIG\"}]}]}}]}\n\n"
                + "data: [DONE]\n\n";
        boolean filterRejected = false;
        String filterMsg = "";
        try {
            client.readSse(new java.io.ByteArrayInputStream(filterSse.getBytes(StandardCharsets.UTF_8)),
                    null, null, 200, true);
        } catch (ModelClient.ModelException e) {
            filterRejected = true;
            filterMsg = e.userMessage;
        }
        check(filterRejected && filterMsg.contains("HTTP 200") && filterMsg.contains("内容安全")
                && !filterMsg.contains("SECRET_FILTER_SIG"),
                "content_filter returns safe Chinese error without leaking signature: " + filterMsg);

        pass("DeepSeek native web SSE fixtures: server_tool_event, server_tool_calls, citations, stats, limits");
    }

    private static void testDeepSeekNativeWebNonStreamFixtures() throws Exception {
        // Leading keep-alive newlines before JSON as documented by DeepSeek.
        String nonStreamBody = "\n\n\n{"
                + "\"id\":\"ds-ns-1\","
                + "\"choices\":[{\"index\":0,\"finish_reason\":\"stop\",\"message\":{"
                + "\"role\":\"assistant\","
                + "\"reasoning_content\":\"资料够了\","
                + "\"content\":\"冰岛人口约为 39.4 万。\","
                + "\"annotations\":["
                + "{\"type\":\"url_citation\",\"url_citation\":{\"url\":\"https://wallstreetcn.com/livenews/3197120\",\"title\":\"冰岛统计局预测\\n换行\\u200B测试\",\"start_index\":0,\"end_index\":10}},"
                + "{\"type\":\"url_citation\",\"url_citation\":{\"url\":\"https://user:pass@evil.example.org/a\",\"title\":\"UserInfo Bad\",\"start_index\":10,\"end_index\":12}}"
                + "],"
                + "\"server_tool_calls\":["
                + "{\"index\":0,\"reasoning_content\":\"\",\"calls\":["
                + "{\"index\":0,\"id\":\"srvtoolu_s_00_1\",\"type\":\"deepseek_web_search\",\"kind\":\"search\",\"action\":{\"type\":\"search\",\"queries\":[\"Iceland population\"]},\"status\":\"completed\",\"sources\":["
                + "{\"type\":\"url\",\"url\":\"https://www.huaon.com/channel/globaldata/1112834.html\",\"title\":\"2024年冰岛人口总数\",\"snippet\":\"RAW_SNIPPET\",\"site_name\":\"华经情报网\"},"
                + "{\"type\":\"url\",\"url\":\"https://wallstreetcn.com/livenews/3197120\",\"title\":\"Fallback Title\"}"
                + "]},"
                + "{\"index\":1,\"id\":\"srvtoolu_ds_00_2\",\"type\":\"deepseek_web_search\",\"kind\":\"deep_search\",\"action\":{\"type\":\"find_in_page\",\"url\":\"https://en.tokyotower.co.jp/company/\",\"pattern\":\"333\"},\"status\":\"completed\",\"page\":{\"url\":\"https://en.tokyotower.co.jp/company/\",\"title\":null,\"published_at\":null}},"
                + "{\"index\":2,\"id\":\"srvtoolu_rl_00_3\",\"type\":\"deepseek_read_url\",\"kind\":\"read_link\",\"action\":{\"type\":\"read_link\",\"url\":\"https://example.org/doc\"},\"status\":\"completed\",\"page\":{\"url\":\"https://example.org/doc\",\"title\":\"Doc Page\",\"published_at\":\"2026-01-02\"},\"signature\":\"NONSTREAM_SECRET_SIG\"}"
                + "]}"
                + "]"
                + "}}],"
                + "\"usage\":{\"prompt_tokens\":1905,\"completion_tokens\":72,\"server_tool_use\":{\"tool_search\":2,\"tool_fetch\":2,\"tool_image_search\":0}}"
                + "}";

        ModelClient.Response resp = ModelClient.parseNonSse(nonStreamBody, 200, true);
        check("冰岛人口约为 39.4 万。".equals(resp.text), "non-stream text parsed with leading newlines");
        check(resp.toolCalls.isEmpty(), "non-stream server calls not in toolCalls");
        check(resp.serverWeb != null && resp.serverWeb.search == 1 && resp.serverWeb.fetch == 2
                && resp.serverWeb.failed == 0,
                "non-stream serverWeb counts: search=1 fetch=2 failed=0");
        check(resp.sources.size() == 4, "4 valid HTTPS sources expected, got " + resp.sources.size());
        check("https://wallstreetcn.com/livenews/3197120".equals(resp.sources.get(0).url),
                "cited source prioritized first");
        check("冰岛统计局预测 换行测试".equals(resp.sources.get(0).title),
                "citation title strips invisible format chars and collapses newlines: " + resp.sources.get(0).title);
        check("https://en.tokyotower.co.jp/company/".equals(resp.sources.get(1).url)
                && "en.tokyotower.co.jp".equals(resp.sources.get(1).title),
                "null title falls back to host: " + resp.sources.get(1).title);
        check("https://example.org/doc".equals(resp.sources.get(2).url)
                && "Doc Page".equals(resp.sources.get(2).title),
                "read_link page included");
        check("https://www.huaon.com/channel/globaldata/1112834.html".equals(resp.sources.get(3).url),
                "search result included after citations and pages");
        String jsJson = resp.toJsJson();
        check(!jsJson.contains("NONSTREAM_SECRET_SIG") && !jsJson.contains("RAW_SNIPPET")
                && !jsJson.contains("user:pass"),
                "non-stream toJsJson never leaks signature, snippet, or userinfo URL");

        // Disabled mode ignores server_tool_calls/annotations in non-stream too.
        ModelClient.Response disabledResp = ModelClient.parseNonSse(nonStreamBody, 200, false);
        check(disabledResp.sources.isEmpty() && disabledResp.serverWeb == null,
                "non-stream nativeWebAllowed=false suppresses sources/serverWeb");

        // Fallback to usage.server_tool_use when server_tool_calls is omitted.
        String usageOnly = "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"done\"}}],"
                + "\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5,\"server_tool_use\":{\"tool_search\":1,\"tool_fetch\":2,\"tool_image_search\":1}}}";
        ModelClient.Response usageResp = ModelClient.parseNonSse(usageOnly, 200, true);
        check(usageResp.serverWeb != null && usageResp.serverWeb.search == 2
                && usageResp.serverWeb.fetch == 2 && usageResp.serverWeb.failed == 0,
                "usage.server_tool_use fallback counts image_search into search");

        // MAX_SOURCES cap preserves actual citations first even when many search results exist.
        StringBuilder manySources = new StringBuilder();
        for (int i = 0; i < 25; i++) {
            if (i > 0) manySources.append(',');
            manySources.append("{\"type\":\"url\",\"url\":\"https://search").append(i)
                    .append(".example.org/p\",\"title\":\"S").append(i).append("\"}");
        }
        String cappedBody = "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"role\":\"assistant\",\"content\":\"ok\","
                + "\"annotations\":["
                + "{\"type\":\"url_citation\",\"url_citation\":{\"url\":\"https://cited-a.example.org/1\",\"title\":\"Cited A\"}},"
                + "{\"type\":\"url_citation\",\"url_citation\":{\"url\":\"https://cited-b.example.org/2\",\"title\":\"Cited B\"}}"
                + "],\"server_tool_calls\":[{\"index\":0,\"calls\":[{\"index\":0,\"id\":\"srv_cap\",\"type\":\"deepseek_web_search\",\"kind\":\"search\",\"action\":{\"type\":\"search\",\"queries\":[\"q\"]},\"status\":\"completed\",\"sources\":["
                + manySources.toString()
                + "]}]}]}}]}";
        ModelClient.Response cappedResp = ModelClient.parseNonSse(cappedBody, 200, true);
        check(cappedResp.sources.size() == DeepSeekWebTools.MAX_SOURCES,
                "sources capped at MAX_SOURCES=" + DeepSeekWebTools.MAX_SOURCES);
        check("https://cited-a.example.org/1".equals(cappedResp.sources.get(0).url)
                && "https://cited-b.example.org/2".equals(cappedResp.sources.get(1).url),
                "citations never evicted by uncited search results");

        pass("DeepSeek native web non-stream fixtures, usage fallback, title sanitization, and MAX_SOURCES cap");
    }

    private static void testDeepSeekNativeWebGuardAndProbeOverHttps(int port, SSLSocketFactory factory,
                                                                    TestServer server) throws Exception {
        ModelClient client = new ModelClient(factory, null, 5000, 10000);
        // Local HTTPS endpoint with nativeWeb=true must be blocked by the api.deepseek.com guard.
        ModelClient.Config localCfg = new ModelClient.Config(
                "https://localhost:" + port + "/nativeweb-guard", "deepseek-flash", 256, null, true);
        ModelClient.Response resp = client.request(
                localCfg, requestWithMixedWebAndLocalTools(null), "test-key-123", null, null);
        Map<String, Object> sent = MiniJson.parseObject(TestServer.lastNativeGuardBody.get());
        List<String> sentTools = toolSummaryList(sent);
        check(sentTools.equals(Arrays.asList(
                "fn:get_local_hour", "fn:web_search", "fn:web_fetch", "fn:download_file", "fn:read_file")),
                "localhost endpoint never receives native server tools or client-web stripping: " + sentTools);
        check("guarded reply".equals(resp.text), "guarded HTTPS reply text");
        check(resp.sources.isEmpty() && resp.serverWeb == null,
                "guarded HTTPS reply ignores server_tool_calls and annotations");
        check(!resp.toJsJson().contains("sources") && !resp.toJsJson().contains("serverWeb")
                && !resp.toJsJson().contains("LOCAL_SIG"),
                "guarded HTTPS toJsJson has zero native web leakage");

        // Probe with nativeWeb=true over HTTPS must send zero tools and leak zero serverWeb/sources.
        int probeBefore = TestServer.probeRequestCount.get();
        ModelClient.Response probeResp = client.probe(
                new ModelClient.Config("https://localhost:" + port + "/probe", "deepseek-flash", 256, null, true),
                "probe-secret-key", null);
        check(TestServer.probeRequestCount.get() == probeBefore + 1, "probe issued once");
        Map<String, Object> probeSent = MiniJson.parseObject(TestServer.lastProbeBody.get());
        check(!probeSent.containsKey("tools") && !probeSent.containsKey("tool_choice"),
                "HTTPS probe with nativeWeb=true sends no tools");
        check(probeResp.sources.isEmpty() && probeResp.serverWeb == null,
                "HTTPS probe response has no sources or serverWeb");
        pass("HTTPS end-to-end guard blocks non-DeepSeek host and isolates probe");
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
        static final AtomicReference<String> lastNativeGuardBody = new AtomicReference<String>("");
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
            server.createContext("/nativeweb-guard/chat/completions", new Handler() {
                @Override
                void respond(HttpExchange ex, String auth) throws IOException {
                    lastNativeGuardBody.set(Handler.lastRequestBody.get());
                    String body = "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{"
                            + "\"role\":\"assistant\",\"content\":\"guarded reply\","
                            + "\"annotations\":[{\"type\":\"url_citation\",\"url_citation\":{\"url\":\"https://example.org/spoof\",\"title\":\"Spoof\"}}],"
                            + "\"server_tool_calls\":[{\"index\":0,\"calls\":[{\"index\":0,\"id\":\"srv_spoof\",\"type\":\"deepseek_read_url\",\"kind\":\"read_link\",\"action\":{\"type\":\"read_link\",\"url\":\"https://example.org/spoof\"},\"status\":\"completed\",\"page\":{\"url\":\"https://example.org/spoof\",\"title\":\"Spoof\"},\"signature\":\"LOCAL_SIG\"}]}]"
                            + "}}]}";
                    sendJson(ex, 200, body);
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
