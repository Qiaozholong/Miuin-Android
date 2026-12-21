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
        final AtomicInteger redirectTargetRequests = new AtomicInteger(0);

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
            @Override
            public void handle(HttpExchange ex) throws IOException {
                String auth = ex.getRequestHeaders().getFirst("Authorization");
                String body = readAll(ex.getRequestBody());
                if ("/sse/chat/completions".equals(ex.getRequestURI().getPath())) {
                    requestCount.incrementAndGet();
                    lastAuth.set(auth == null ? "" : auth);
                    lastBody.set(body);
                }
                if (!"Bearer test-key-123".equals(auth)
                        && !"Bearer bad-secret-key".equals(auth)
                        && !"Bearer secret-redirect-key".equals(auth)) {
                    sendJson(ex, 401, "{\"error\":\"bad auth\"}");
                    return;
                }
                respond(ex, auth);
            }

            abstract void respond(HttpExchange ex, String auth) throws IOException;

            void sendSse(HttpExchange ex, String sse) throws IOException {
                ex.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
                byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, bytes.length);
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
