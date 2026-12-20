package dev.miuin.preview;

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

        System.out.println("HostLogicTest PASSED: " + passed + " assertions.");
    }
}
