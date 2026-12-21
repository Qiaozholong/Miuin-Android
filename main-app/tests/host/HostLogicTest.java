package dev.miuin.app;

import java.io.ByteArrayInputStream;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;

/**
 * Pure JVM unit tests for MainActivity static security, whitelist, SAF, and encoding helpers.
 */
public class HostLogicTest {

    private static int passed = 0;

    private static void assertTrue(String name, boolean cond) {
        if (!cond) {
            throw new AssertionError("FAILED: " + name);
        }
        passed++;
    }

    private static void assertEquals(String name, Object expected, Object actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAILED: " + name + " expected=" + expected + " actual=" + actual);
        }
        passed++;
    }

    private static String rep(String s, int n) {
        StringBuilder sb = new StringBuilder(s.length() * n);
        for (int i = 0; i < n; i++) sb.append(s);
        return sb.toString();
    }

    public static void main(String[] args) throws Exception {
        // 1. Whitelisted local HTTPS paths (nested .mjs/.js/.css/.html/etc.)
        assertEquals("root maps to index.html", "index.html",
                MainActivity.resolveWhitelistedAssetPath("https", null, "miuin.local", -1, "/"));
        assertEquals("index.html", "index.html",
                MainActivity.resolveWhitelistedAssetPath("https", null, "miuin.local", 443, "/index.html"));
        assertEquals("portrait.html", "portrait.html",
                MainActivity.resolveWhitelistedAssetPath("https", null, "miuin.local", -1, "/portrait.html"));
        assertEquals("nested mjs", "core/session.mjs",
                MainActivity.resolveWhitelistedAssetPath("https", null, "miuin.local", -1, "/core/session.mjs"));
        assertEquals("nested js", "core/sub/helper.js",
                MainActivity.resolveWhitelistedAssetPath("https", null, "miuin.local", -1, "/core/sub/helper.js"));
        assertEquals("css", "style.css",
                MainActivity.resolveWhitelistedAssetPath("https", null, "miuin.local", -1, "/style.css"));

        // MIME checks
        assertEquals("mjs mime", "text/javascript", MainActivity.mimeForAssetPath("core/a.mjs").mimeType);
        assertEquals("js mime", "text/javascript", MainActivity.mimeForAssetPath("ui.js").mimeType);
        assertEquals("css mime", "text/css", MainActivity.mimeForAssetPath("style.css").mimeType);
        assertEquals("html mime", "text/html", MainActivity.mimeForAssetPath("index.html").mimeType);
        assertTrue("html flag", MainActivity.mimeForAssetPath("index.html").isHtml);
        assertTrue("js not html", !MainActivity.mimeForAssetPath("ui.js").isHtml);
        assertEquals("disallowed ext", null, MainActivity.mimeForAssetPath("secret.dex"));

        // 2. Blocked schemes, hosts, ports, userinfo, traversal, encoded traversal, system dirs
        assertEquals("block http", null,
                MainActivity.resolveWhitelistedAssetPath("http", null, "miuin.local", -1, "/index.html"));
        assertEquals("block file", null,
                MainActivity.resolveWhitelistedAssetPath("file", null, "", -1, "/android_asset/index.html"));
        assertEquals("block content", null,
                MainActivity.resolveWhitelistedAssetPath("content", null, "com.example", -1, "/a.txt"));
        assertEquals("block external host", null,
                MainActivity.resolveWhitelistedAssetPath("https", null, "example.com", -1, "/index.html"));
        assertEquals("block subdomain", null,
                MainActivity.resolveWhitelistedAssetPath("https", null, "evil.miuin.local", -1, "/index.html"));
        assertEquals("block non-443 port", null,
                MainActivity.resolveWhitelistedAssetPath("https", null, "miuin.local", 8443, "/index.html"));
        assertEquals("block userInfo", null,
                MainActivity.resolveWhitelistedAssetPath("https", "user:pass", "miuin.local", -1, "/index.html"));
        assertEquals("block dotdot", null,
                MainActivity.resolveWhitelistedAssetPath("https", null, "miuin.local", -1, "/../AndroidManifest.xml"));
        assertEquals("block nested dotdot", null,
                MainActivity.resolveWhitelistedAssetPath("https", null, "miuin.local", -1, "/core/../../index.html"));
        assertEquals("block percent encoding", null,
                MainActivity.resolveWhitelistedAssetPath("https", null, "miuin.local", -1, "/%2e%2e/index.html"));
        assertEquals("block backslash", null,
                MainActivity.resolveWhitelistedAssetPath("https", null, "miuin.local", -1, "/core\\a.js"));
        assertEquals("block hidden file", null,
                MainActivity.resolveWhitelistedAssetPath("https", null, "miuin.local", -1, "/.env.txt"));
        assertEquals("block double slash", null,
                MainActivity.resolveWhitelistedAssetPath("https", null, "miuin.local", -1, "//index.html"));
        assertEquals("block trailing slash", null,
                MainActivity.resolveWhitelistedAssetPath("https", null, "miuin.local", -1, "/core/"));
        assertEquals("block webkit system dir", null,
                MainActivity.resolveWhitelistedAssetPath("https", null, "miuin.local", -1, "/webkit/a.html"));
        assertEquals("block unknown ext", null,
                MainActivity.resolveWhitelistedAssetPath("https", null, "miuin.local", -1, "/foo.sh"));

        // 3. Portrait subframe check
        assertTrue("allow portrait subframe",
                MainActivity.isAllowedPortraitSubframe("https", null, "miuin.local", -1, "/portrait.html"));
        assertTrue("block other subframe",
                !MainActivity.isAllowedPortraitSubframe("https", null, "miuin.local", -1, "/index.html"));
        assertTrue("block external subframe",
                !MainActivity.isAllowedPortraitSubframe("https", null, "evil.com", -1, "/portrait.html"));

        // 4. ID validation
        assertTrue("valid id", MainActivity.isValidId("run_123-abcZ"));
        assertTrue("valid 64-char id", MainActivity.isValidId(rep("a", 64)));
        assertTrue("reject empty id", !MainActivity.isValidId(""));
        assertTrue("reject null id", !MainActivity.isValidId(null));
        assertTrue("reject 65-char id", !MainActivity.isValidId(rep("a", 65)));
        assertTrue("reject quote in id", !MainActivity.isValidId("run'1"));
        assertTrue("reject unicode in id", !MainActivity.isValidId("任务1"));

        // 5. Byte limits (UTF-8)
        assertTrue("8KiB exact ok", !MainActivity.exceedsUtf8Bytes(rep("a", 8192), MainActivity.MAX_CODE_BYTES));
        assertTrue("8KiB+1 rejected", MainActivity.exceedsUtf8Bytes(rep("a", 8193), MainActivity.MAX_CODE_BYTES));
        // 3-byte Chinese char: 2731 * 3 = 8193 > 8192
        assertTrue("CJK 8KiB+1 rejected", MainActivity.exceedsUtf8Bytes(rep("中", 2731), MainActivity.MAX_CODE_BYTES));
        assertTrue("CJK 2730 ok", !MainActivity.exceedsUtf8Bytes(rep("中", 2730), MainActivity.MAX_CODE_BYTES));

        // 6. Filename sanitization & import filter
        assertEquals("strip path traversal in filename", "report.csv",
                MainActivity.sanitizeFileName("../../etc/report.csv", "fallback.txt"));
        assertEquals("strip bad chars", "a_b_c.json",
                MainActivity.sanitizeFileName("a:b*c.json", "fallback.txt"));
        assertEquals("strip leading dots", "hidden.txt",
                MainActivity.sanitizeFileName("...hidden.txt", "fallback.txt"));
        assertTrue("allow csv", MainActivity.isAllowedImportFileName("data.CSV", null));
        assertTrue("allow json", MainActivity.isAllowedImportFileName("summary.json", null));
        assertTrue("allow txt", MainActivity.isAllowedImportFileName("notes.txt", null));
        assertTrue("reject exe", !MainActivity.isAllowedImportFileName("bad.exe", "text/plain"));
        assertTrue("allow no-ext text/csv", MainActivity.isAllowedImportFileName("export", "text/csv; charset=utf-8"));
        assertEquals("export mime json", "application/json", MainActivity.exportMimeForFileName("out.json"));
        assertEquals("export mime csv", "text/csv", MainActivity.exportMimeForFileName("out.csv"));
        assertEquals("export mime default", "text/plain", MainActivity.exportMimeForFileName("out.txt"));

        // 7. Bounded stream read & strict UTF-8 decoding
        byte[] exact64 = new byte[64];
        assertEquals("bounded ok", 64, MainActivity.readStreamBounded(new ByteArrayInputStream(exact64), 64).length);
        assertEquals("bounded overflow returns null", null,
                MainActivity.readStreamBounded(new ByteArrayInputStream(new byte[65]), 64));

        byte[] bomUtf8 = new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, 'a', 'b'};
        assertEquals("strip UTF-8 BOM", "ab", MainActivity.decodeStrictUtf8(bomUtf8));

        boolean threwBadUtf8 = false;
        try {
            MainActivity.decodeStrictUtf8(new byte[] {(byte) 0xFF, (byte) 0xFE, 0x00});
        } catch (CharacterCodingException expected) {
            threwBadUtf8 = true;
        }
        assertTrue("reject invalid UTF-8 bytes", threwBadUtf8);

        // 8. Safe JS string escaping & callback script generation
        String nasty = "</script>\u2028\u2029\"'\\\n\r\t\u0000";
        String escaped = MainActivity.escapeJsString(nasty);
        assertTrue("no raw angle brackets", !escaped.contains("<") && !escaped.contains(">"));
        assertTrue("no raw line separators", !escaped.contains("\u2028") && !escaped.contains("\u2029"));
        assertTrue("no raw newline", !escaped.contains("\n") && !escaped.contains("\r"));
        assertTrue("escaped unicode sep", escaped.contains("\\u2028") && escaped.contains("\\u2029"));

        String script = MainActivity.buildCallbackScript("run_1", "{\"ok\":true,\"value\":\"</script>\u2028\"}");
        assertTrue("callback wraps JSON.parse", script.contains("window.onMiuinResult(\"run_1\",JSON.parse("));
        assertTrue("callback has no raw script close", !script.contains("</script>"));
        assertEquals("callback rejects bad id", null, MainActivity.buildCallbackScript("bad id!", "{}"));

        // 9. Provider presets and strict endpoint policy
        assertEquals("deepseek preset base", "https://api.deepseek.com", ModelPresets.DEEPSEEK_BASE_URL);
        assertEquals("deepseek preset model", "deepseek-flash", ModelPresets.DEEPSEEK_MODEL);
        assertEquals("openai preset base", "https://api.openai.com/v1", ModelPresets.OPENAI_BASE_URL);
        assertEquals("deepseek normalized", ModelPresets.DEEPSEEK_BASE_URL,
                ModelEndpoint.normalizeBaseUrl(ModelPresets.DEEPSEEK_BASE_URL));
        assertEquals("openai normalized", ModelPresets.OPENAI_BASE_URL,
                ModelEndpoint.normalizeBaseUrl(ModelPresets.OPENAI_BASE_URL));
        assertEquals("deepseek endpoint", "https://api.deepseek.com/chat/completions",
                ModelEndpoint.buildChatCompletionsUrl(ModelPresets.DEEPSEEK_BASE_URL));
        assertEquals("openai endpoint", "https://api.openai.com/v1/chat/completions",
                ModelEndpoint.buildChatCompletionsUrl(ModelPresets.OPENAI_BASE_URL));
        assertTrue("deepseek model valid", ModelEndpoint.isValidModelName(ModelPresets.DEEPSEEK_MODEL));
        assertTrue("openai model valid", ModelEndpoint.isValidModelName(ModelPresets.OPENAI_MODEL));

        // 10. Saved key endpoint-change confirmation policy
        assertTrue("no saved key no confirmation",
                !ModelConfigPolicy.needsEndpointKeyConfirmation(
                        "https://api.deepseek.com", false, "https://evil.example/v1", ""));
        assertTrue("new key entered no confirmation",
                !ModelConfigPolicy.needsEndpointKeyConfirmation(
                        "https://api.deepseek.com", true, "https://api.openai.com/v1", "sk-new"));
        assertTrue("same endpoint (whitespace/slash) no confirmation",
                !ModelConfigPolicy.needsEndpointKeyConfirmation(
                        "https://api.deepseek.com", true, "  https://api.deepseek.com/ ", ""));
        assertTrue("changed endpoint requires confirmation",
                ModelConfigPolicy.needsEndpointKeyConfirmation(
                        "https://api.deepseek.com", true, "https://api.openai.com/v1", ""));
        assertTrue("blank entered key requires confirmation",
                ModelConfigPolicy.needsEndpointKeyConfirmation(
                        "https://api.deepseek.com", true, "https://api.openai.com/v1", "   "));
        assertTrue("empty saved endpoint requires confirmation",
                ModelConfigPolicy.needsEndpointKeyConfirmation("", true, "https://api.deepseek.com", ""));
        assertTrue("empty candidate endpoint no confirmation",
                !ModelConfigPolicy.needsEndpointKeyConfirmation(
                        "https://api.deepseek.com", true, "", ""));
        assertTrue("invalid candidate deferred to store validation",
                !ModelConfigPolicy.needsEndpointKeyConfirmation(
                        "https://api.deepseek.com", true, "http://insecure.example/v1", ""));
        assertTrue("endpointsDiffer same false",
                !ModelConfigPolicy.endpointsDiffer("https://api.deepseek.com/", "https://api.deepseek.com"));
        assertTrue("endpointsDiffer host true",
                ModelConfigPolicy.endpointsDiffer("https://api.deepseek.com", "https://api.openai.com/v1"));

        // 11. Existing model key alias preserved; dedicated history alias separate
        assertEquals("model key alias preserved", "miuin_model_key_v1", ModelConfigStore.KEY_ALIAS);
        assertEquals("history key alias dedicated", "miuin_history_key_v1", HistoryStore.KEY_ALIAS);
        assertTrue("keystore aliases distinct",
                !ModelConfigStore.KEY_ALIAS.equals(HistoryStore.KEY_ALIAS));

        // 12. History bridge ID validation
        assertTrue("valid history id", HistoryCodec.isValidId("history-1"));
        assertTrue("valid history id with hyphen/alnum", HistoryCodec.isValidId("history-Ab-12"));
        assertTrue("valid 64-char history id", HistoryCodec.isValidId("history-" + rep("a", 56)));
        assertTrue("reject 65-char history id", !HistoryCodec.isValidId("history-" + rep("a", 57)));
        assertTrue("reject missing prefix", !HistoryCodec.isValidId("run-1"));
        assertTrue("reject bare prefix", !HistoryCodec.isValidId("history-"));
        assertTrue("reject underscore in history id", !HistoryCodec.isValidId("history-a_b"));
        assertTrue("reject space in history id", !HistoryCodec.isValidId("history-a b"));
        assertTrue("reject null history id", !HistoryCodec.isValidId(null));

        // 13. History JSON bounds and structural validation
        String validHistory = "{\"version\":1,\"activeId\":\"s1\",\"sessions\":[{\"id\":\"s1\","
                + "\"title\":\"测试\",\"updatedAt\":1700000000000,\"messages\":["
                + "{\"role\":\"user\",\"text\":\"你好\"},"
                + "{\"role\":\"assistant\",\"text\":\"世界\"}]}]}";
        expectHistoryValid("valid synthetic history", validHistory);
        String extraFieldsHistory = "{\"version\":1,\"activeId\":\"s1\",\"theme\":\"dark\","
                + "\"sessions\":[{\"id\":\"s1\",\"title\":\"t\",\"updatedAt\":1,\"pinned\":true,"
                + "\"messages\":[{\"role\":\"user\",\"text\":\"hi\",\"ts\":1}]}]}";
        expectHistoryValid("unknown extra fields tolerated", extraFieldsHistory);
        String emptyHistory = "{\"version\":1,\"activeId\":\"\",\"sessions\":[]}";
        expectHistoryValid("empty history state", emptyHistory);

        StringBuilder messages100 = new StringBuilder();
        for (int i = 0; i < 100; i++) {
            if (i > 0) messages100.append(',');
            messages100.append("{\"role\":\"user\",\"text\":\"m\"}");
        }
        String history100 = "{\"version\":1,\"activeId\":\"s\",\"sessions\":[{\"id\":\"s\","
                + "\"title\":\"t\",\"updatedAt\":1,\"messages\":[" + messages100 + "]}]}";
        expectHistoryValid("100 messages accepted", history100);
        String history101 = history100.replace("{\"role\":\"user\",\"text\":\"m\"}]",
                "{\"role\":\"user\",\"text\":\"m\"},{\"role\":\"user\",\"text\":\"m\"}]");
        expectHistoryInvalid("101 messages rejected", history101);

        StringBuilder sessions30 = new StringBuilder();
        for (int i = 0; i < 30; i++) {
            if (i > 0) sessions30.append(',');
            sessions30.append("{\"id\":\"s").append(i)
                    .append("\",\"title\":\"t\",\"updatedAt\":1,\"messages\":[]}");
        }
        String history30 = "{\"version\":1,\"activeId\":\"s0\",\"sessions\":[" + sessions30 + "]}";
        expectHistoryValid("30 sessions accepted", history30);
        StringBuilder sessions31 = new StringBuilder(sessions30);
        sessions31.append(",{\"id\":\"s30\",\"title\":\"t\",\"updatedAt\":1,\"messages\":[]}");
        String history31 = "{\"version\":1,\"activeId\":\"s0\",\"sessions\":[" + sessions31 + "]}";
        expectHistoryInvalid("31 sessions rejected", history31);

        StringBuilder big = new StringBuilder(
                "{\"version\":1,\"activeId\":\"s\",\"sessions\":[{\"id\":\"s\",\"title\":\"t\","
                        + "\"updatedAt\":1,\"messages\":[{\"role\":\"user\",\"text\":\"");
        while (big.length() < HistoryCodec.MAX_JSON_BYTES + 10) {
            big.append(rep("a", 4096));
        }
        big.append("\"}]}]}");
        expectHistoryInvalid("oversized > 2 MiB JSON rejected", big.toString());

        StringBuilder cjkBig = new StringBuilder(
                "{\"version\":1,\"activeId\":\"s\",\"sessions\":[{\"id\":\"s\",\"title\":\"t\","
                        + "\"updatedAt\":1,\"messages\":[{\"role\":\"user\",\"text\":\"");
        for (int i = 0; i < 700000; i++) {
            cjkBig.append('中');
        }
        cjkBig.append("\"}]}]}");
        expectHistoryInvalid("oversized > 2 MiB UTF-8 bytes rejected", cjkBig.toString());

        expectHistoryInvalid("null JSON rejected", null);
        expectHistoryInvalid("empty JSON rejected", "");
        expectHistoryInvalid("malformed JSON rejected", "{not json");
        expectHistoryInvalid("array root rejected", "[]");
        expectHistoryInvalid("wrong version rejected",
                validHistory.replace("\"version\":1", "\"version\":2"));
        expectHistoryInvalid("missing activeId rejected",
                "{\"version\":1,\"sessions\":[]}");
        expectHistoryInvalid("numeric activeId rejected",
                validHistory.replace("\"activeId\":\"s1\"", "\"activeId\":1"));
        expectHistoryInvalid("missing sessions rejected",
                "{\"version\":1,\"activeId\":\"\"}");
        expectHistoryInvalid("non-list sessions rejected",
                "{\"version\":1,\"activeId\":\"\",\"sessions\":{}}");
        expectHistoryInvalid("empty session id rejected",
                validHistory.replace("\"id\":\"s1\"", "\"id\":\"\""));
        expectHistoryInvalid("numeric title rejected",
                validHistory.replace("\"title\":\"测试\"", "\"title\":1"));
        expectHistoryInvalid("string updatedAt rejected",
                validHistory.replace("\"updatedAt\":1700000000000", "\"updatedAt\":\"yesterday\""));
        expectHistoryInvalid("system role rejected",
                validHistory.replace("{\"role\":\"user\",\"text\":\"你好\"}",
                        "{\"role\":\"system\",\"text\":\"sys\"}"));
        expectHistoryInvalid("tool role rejected",
                validHistory.replace("{\"role\":\"assistant\",\"text\":\"世界\"}",
                        "{\"role\":\"tool\",\"text\":\"x\"}"));
        expectHistoryInvalid("non-string message text rejected",
                validHistory.replace("{\"role\":\"user\",\"text\":\"你好\"}",
                        "{\"role\":\"user\",\"text\":42}"));

        // 14. History callback script safety
        String historyScript = MainActivity.buildHistoryCallbackScript(
                "history-1", "{\"ok\":true,\"value\":\"\"}");
        assertTrue("history callback wraps JSON.parse",
                historyScript.contains("window.onMiuinHistory(\"history-1\",JSON.parse("));
        assertTrue("history callback has no raw script close", !historyScript.contains("</script>"));
        assertEquals("history callback rejects bad id", null,
                MainActivity.buildHistoryCallbackScript("history-bad_id", "{}"));

        System.out.println("HostLogicTest PASSED: " + passed + " assertions.");
    }

    private static void expectHistoryValid(String name, String json) {
        try {
            HistoryCodec.validate(json);
            passed++;
        } catch (RuntimeException e) {
            throw new AssertionError("FAILED: " + name + " rejected: " + e.getMessage());
        }
    }

    private static void expectHistoryInvalid(String name, String json) {
        try {
            HistoryCodec.validate(json);
        } catch (IllegalArgumentException expected) {
            passed++;
            return;
        }
        throw new AssertionError("FAILED: " + name + " should be rejected");
    }
}
