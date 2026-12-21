package dev.miuin.app;

import java.util.List;
import java.util.Map;

/**
 * Pure JVM tests for ToolArgumentValidator and ToolErrors: IDs, workspace paths, per-tool
 * argument limits, control/bidi rejection, canonicalisation and safe error mapping.
 */
public final class ToolRequestValidationTest {

    private static int passed = 0;

    private static void assertTrue(String name, boolean cond) {
        if (!cond) {
            throw new AssertionError("FAILED: " + name);
        }
        passed++;
    }

    private static void assertFalse(String name, boolean cond) {
        assertTrue(name, !cond);
    }

    private static void assertEquals(String name, Object expected, Object actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAILED: " + name + " expected=[" + expected
                    + "] actual=[" + actual + "]");
        }
        passed++;
    }

    private static String repeat(String s, int count) {
        StringBuilder sb = new StringBuilder(s.length() * count);
        for (int i = 0; i < count; i++) {
            sb.append(s);
        }
        return sb.toString();
    }

    private static void ok(String tool, String json) {
        ToolArgumentValidator.Result r = ToolArgumentValidator.validate(tool, json);
        assertTrue(tool + " should be valid: " + json + " err=" + r.error, r.ok);
    }

    private static void rejected(String tool, String json, String name) {
        ToolArgumentValidator.Result r = ToolArgumentValidator.validate(tool, json);
        assertFalse(name != null ? name : (tool + " reject " + json), r.ok);
    }

    public static void main(String[] args) throws Exception {
        testPaths();
        testJsonEnvelope();
        testDirectoryAndRead();
        testSearchTools();
        testWriteAndEdit();
        testMoveDeleteExport();
        testPythonAndShell();
        testAskUser();
        testNoArgToolsAndControls();
        testCanonicalisation();
        testUtf8Helper();
        testToolErrors();
        System.out.println("ToolRequestValidationTest PASSED: " + passed + " assertions.");
    }

    private static void testPaths() {
        String[] valid = new String[] {
                "a.txt", "dir/file.txt", "中文 文件.md", "a/b/c.py", ".hidden",
                "a-b_c.1", repeat("a", 255)
        };
        for (String p : valid) {
            assertEquals("valid path " + p, null, ToolArgumentValidator.validatePath(p, false));
        }
        assertEquals("root allowed", null, ToolArgumentValidator.validatePath("", true));
        assertEquals("root rejected", "路径不能为空。",
                ToolArgumentValidator.validatePath("", false));
        String[] invalid = new String[] {
                "/etc/passwd", "a\\b", "a//b", "a/", "..", "../x", "a/../b",
                "a/./b", ".", "a/\u0000b", "a/\tb", "a/\nb", "a/\u202Eb",
                "a/\u2028b", repeat("a", 1025)
        };
        for (String p : invalid) {
            assertTrue("invalid path " + p,
                    ToolArgumentValidator.validatePath(p, false) != null);
        }
        // Too many segments.
        StringBuilder many = new StringBuilder();
        for (int i = 0; i < 65; i++) {
            if (i > 0) many.append('/');
            many.append('a');
        }
        assertTrue("too many segments",
                ToolArgumentValidator.validatePath(many.toString(), false) != null);
        // Segment over 255 UTF-8 bytes.
        assertTrue("too long segment",
                ToolArgumentValidator.validatePath(repeat("中", 86), false) != null);
        assertEquals("85 CJK segment ok", null,
                ToolArgumentValidator.validatePath(repeat("中", 85), false));
        assertFalse("isValidPath helper", ToolArgumentValidator.isValidPath("a", false)
                == false);
        assertTrue("isValidPath root", ToolArgumentValidator.isValidPath("", true));
        assertFalse("isValidPath null", ToolArgumentValidator.isValidPath(null, true));
    }

    private static void testJsonEnvelope() {
        rejected("list_directory", "[]", "array root rejected");
        rejected("list_directory", "{bad", "malformed JSON rejected");
        rejected("list_directory", "null", "null JSON rejected");
        rejected("list_directory", "\"str\"", "string JSON rejected");
        rejected("nope", "{}", "unknown tool rejected");
        rejected(null, "{}", "null tool rejected");
        // Null or empty args behave like an empty object.
        ok("list_directory", null);
        ok("list_directory", "   ");
        ok("get_environment", null);
        // Oversized raw args envelope.
        String huge = "{\"text\":\"" + repeat("a", ToolArgumentValidator.MAX_ARGS_JSON_UTF8_BYTES)
                + "\"}";
        rejected("write_file", huge, "oversized args json rejected");
    }

    private static void testDirectoryAndRead() throws Exception {
        ToolArgumentValidator.Result r = ToolArgumentValidator.validate(
                "list_directory", "{\"path\":\"\",\"offset\":5}");
        assertTrue("list root valid", r.ok);
        Map<String, Object> m = MiniJson.parseObject(r.canonicalArgsJson);
        assertEquals("list path", "", m.get("path"));
        assertEquals("list offset", Long.valueOf(5L), m.get("offset"));
        ok("list_directory", "{\"path\":\"sub\"}");
        ok("list_directory", "{\"path\":\"sub\",\"offset\":0}");
        rejected("list_directory", "{\"path\":\"..\"}", "list rejects traversal");
        rejected("list_directory", "{\"offset\":-1}", "list negative offset");
        rejected("list_directory", "{\"offset\":1.5}", "list fractional offset");
        rejected("list_directory", "{\"offset\":\"1\"}", "list string offset");
        rejected("list_directory", "{\"offset\":10000001}", "list offset too large");

        ToolArgumentValidator.Result rf = ToolArgumentValidator.validate(
                "read_file", "{\"path\":\"a.txt\",\"offset\":10,\"limit\":65536}");
        assertTrue("read_file valid", rf.ok);
        Map<String, Object> rm = MiniJson.parseObject(rf.canonicalArgsJson);
        assertEquals("read offset", Long.valueOf(10L), rm.get("offset"));
        assertEquals("read limit", Long.valueOf(65536L), rm.get("limit"));
        ok("read_file", "{\"path\":\"a.txt\"}");
        rejected("read_file", "{}", "read_file missing path");
        rejected("read_file", "{\"path\":\"\"}", "read_file empty path");
        rejected("read_file", "{\"path\":\"/abs\"}", "read_file absolute path");
        rejected("read_file", "{\"path\":\"a\",\"limit\":0}", "read limit 0");
        rejected("read_file", "{\"path\":\"a\",\"limit\":65537}", "read limit too high");

        ToolArgumentValidator.Result fi = ToolArgumentValidator.validate("file_info", "{}");
        assertTrue("file_info root default valid", fi.ok);
        assertTrue("file_info root path",
                MiniJson.parseObject(fi.canonicalArgsJson).get("path").equals(""));
        ok("file_info", "{\"path\":\"a.txt\"}");
        rejected("file_info", "{\"path\":\"../a\"}", "file_info traversal");
    }

    private static void testSearchTools() {
        for (String tool : new String[] {"search_files", "grep"}) {
            ToolArgumentValidator.Result r = ToolArgumentValidator.validate(
                    tool, "{\"path\":\"src\",\"query\":\"hello\"}");
            assertTrue(tool + " valid", r.ok);
            ok(tool, "{\"query\":\"hello\"}");
            rejected(tool, "{}", tool + " missing query");
            rejected(tool, "{\"query\":\"\"}", tool + " empty query");
            rejected(tool, "{\"query\":\"   \"}", tool + " blank query");
            rejected(tool, "{\"query\":\"" + repeat("a", 2049) + "\"}",
                    tool + " oversized query");
            rejected(tool, "{\"query\":\"a\\nb\"}", tool + " newline query");
            rejected(tool, "{\"path\":\"../x\",\"query\":\"a\"}",
                    tool + " traversal path");
            ok(tool, "{\"query\":\"" + repeat("a", 2048) + "\"}");
        }
    }

    private static void testWriteAndEdit() {
        ok("write_file", "{\"path\":\"a.txt\",\"text\":\"\"}");
        ok("write_file", "{\"path\":\"a.txt\",\"text\":\"" + repeat("a", 65536) + "\"}");
        rejected("write_file", "{\"path\":\"a.txt\",\"text\":\""
                + repeat("a", 65537) + "\"}", "write text 64KiB+1 rejected");
        // CJK 3-byte boundary: 21845*3 = 65535 ok, 21846*3 = 65538 rejected.
        ok("write_file", "{\"path\":\"a.txt\",\"text\":\"" + repeat("中", 21845) + "\"}");
        rejected("write_file", "{\"path\":\"a.txt\",\"text\":\""
                + repeat("中", 21846) + "\"}", "write CJK too large");
        rejected("write_file", "{\"path\":\"a.txt\"}", "write missing text");
        rejected("write_file", "{\"path\":\"a.txt\",\"text\":1}", "write numeric text");
        rejected("write_file", "{\"path\":\"../a.txt\",\"text\":\"x\"}", "write traversal");
        rejected("write_file", "{\"path\":\"a.txt\",\"text\":\"a\\u0000b\"}",
                "write NUL rejected");
        rejected("write_file", "{\"path\":\"a.txt\",\"text\":\"\\ud800\"}",
                "write unpaired surrogate rejected");

        ToolArgumentValidator.Result e = ToolArgumentValidator.validate("edit_file",
                "{\"path\":\"a.txt\",\"oldText\":\"old\",\"newText\":\"new\"}");
        assertTrue("edit valid", e.ok);
        ok("edit_file", "{\"path\":\"a.txt\",\"oldText\":\"old\",\"newText\":\"\"}");
        rejected("edit_file", "{\"path\":\"a.txt\",\"oldText\":\"\",\"newText\":\"new\"}",
                "edit empty oldText rejected");
        rejected("edit_file", "{\"path\":\"a.txt\",\"oldText\":\"x\"}",
                "edit missing newText");
        rejected("edit_file", "{\"path\":\"a.txt\",\"newText\":\"x\"}",
                "edit missing oldText");
        rejected("edit_file", "{\"path\":\"/a.txt\",\"oldText\":\"x\",\"newText\":\"y\"}",
                "edit absolute path");
        rejected("edit_file", "{\"path\":\"a.txt\",\"oldText\":\""
                + repeat("a", 65537) + "\",\"newText\":\"y\"}", "edit old too large");
        rejected("edit_file", "{\"path\":\"a.txt\",\"oldText\":\"x\",\"newText\":\""
                + repeat("a", 65537) + "\"}", "edit new too large");
    }

    private static void testMoveDeleteExport() {
        ok("move_file", "{\"path\":\"a\",\"to\":\"b\"}");
        rejected("move_file", "{\"path\":\"a\",\"to\":\"a\"}", "move same path rejected");
        rejected("move_file", "{\"path\":\"a\"}", "move missing to");
        rejected("move_file", "{\"to\":\"b\"}", "move missing path");
        rejected("move_file", "{\"path\":\"a\",\"to\":\"../b\"}", "move traversal");
        ok("delete_file", "{\"path\":\"a\"}");
        rejected("delete_file", "{}", "delete missing path");
        rejected("delete_file", "{\"path\":\"\"}", "delete root rejected");
        rejected("delete_file", "{\"path\":\"a/..\"}", "delete dotdot rejected");
        ok("export_file", "{\"path\":\"a/b.txt\"}");
        rejected("export_file", "{}", "export missing path");
        rejected("export_file", "{\"path\":\"/etc/passwd\"}", "export absolute rejected");
        rejected("export_file", "{\"path\":\"\"}", "export root rejected");
    }

    private static void testPythonAndShell() {
        ok("execute_python", "{\"code\":\"print(6*7)\"}");
        ok("execute_python", "{\"code\":\"import math\\nprint(math.pi)\\n\"}");
        ok("execute_python", "{\"code\":\"x = '你好😀'\\nprint(x)\"}");
        rejected("execute_python", "{}", "python missing code");
        rejected("execute_python", "{\"code\":\"\"}", "python empty code");
        rejected("execute_python", "{\"code\":\"   \\n\\t \"}", "python blank code");
        rejected("execute_python", "{\"code\":\"a\\u0000b\"}", "python NUL rejected");
        rejected("execute_python", "{\"code\":\"a\\u001bb\"}", "python ESC rejected");
        rejected("execute_python", "{\"code\":\"a\\u202Eb\"}", "python bidi rejected");
        rejected("execute_python", "{\"code\":\"a\\u2028b\"}", "python line sep rejected");
        rejected("execute_python", "{\"code\":\"" + repeat("a", 12289) + "\"}",
                "python > 12KiB rejected");
        ok("execute_python", "{\"code\":\"" + repeat("a", 12288) + "\"}");
        rejected("execute_python", "{\"code\":\"\\ud800\"}",
                "python unpaired surrogate rejected");

        ok("linux_shell", "{\"command\":\"uname -m\"}");
        ok("linux_shell", "{\"command\":\"echo 你好\"}");
        ok("linux_shell", "{\"command\":\"" + repeat("a", 2048) + "\"}");
        rejected("linux_shell", "{}", "shell missing command");
        rejected("linux_shell", "{\"command\":\"\"}", "shell empty command");
        rejected("linux_shell", "{\"command\":\"echo a\\necho b\"}",
                "shell newline rejected");
        rejected("linux_shell", "{\"command\":\"echo\\ta\"}", "shell tab rejected");
        rejected("linux_shell", "{\"command\":\"echo \\u202Ea\"}",
                "shell bidi rejected");
        rejected("linux_shell", "{\"command\":\"" + repeat("a", 2049) + "\"}",
                "shell > 2048 rejected");
    }

    private static void testAskUser() throws Exception {
        ToolArgumentValidator.Result r = ToolArgumentValidator.validate(
                "ask_user", "{\"question\":\"继续？\",\"options\":[\"是\",\"否\"]}");
        assertTrue("ask valid", r.ok);
        Map<String, Object> m = MiniJson.parseObject(r.canonicalArgsJson);
        assertEquals("ask question", "继续？", m.get("question"));
        assertEquals("ask options size", 2, ((List<?>) m.get("options")).size());
        ok("ask_user", "{\"question\":\"你好\"}");
        ok("ask_user", "{\"question\":\"a\\nb\"}");
        ok("ask_user", "{\"question\":\"q\",\"options\":[\"only\"]}");
        rejected("ask_user", "{}", "ask missing question");
        rejected("ask_user", "{\"question\":\"\"}", "ask empty question");
        rejected("ask_user", "{\"question\":\"   \"}", "ask blank question");
        rejected("ask_user", "{\"question\":\"" + repeat("a", 4097) + "\"}",
                "ask question too long");
        rejected("ask_user", "{\"question\":\"q\",\"options\":[]}",
                "ask empty options rejected");
        rejected("ask_user", "{\"question\":\"q\",\"options\":\"x\"}",
                "ask non-array options rejected");
        rejected("ask_user", "{\"question\":\"q\",\"options\":[1]}",
                "ask numeric option rejected");
        rejected("ask_user", "{\"question\":\"q\",\"options\":[\"\"]}",
                "ask empty option rejected");
        rejected("ask_user", "{\"question\":\"q\",\"options\":[\"a\\nb\"]}",
                "ask newline option rejected");
        rejected("ask_user", "{\"question\":\"q\",\"options\":[\""
                + repeat("a", 1025) + "\"]}", "ask option too long");
        StringBuilder nine = new StringBuilder("{\"question\":\"q\",\"options\":[");
        for (int i = 0; i < 9; i++) {
            if (i > 0) nine.append(',');
            nine.append("\"o").append(i).append("\"");
        }
        nine.append("]}");
        rejected("ask_user", nine.toString(), "ask >8 options rejected");
        rejected("ask_user", "{\"question\":\"\\ud800\"}",
                "ask unpaired surrogate rejected");
        rejected("ask_user", "{\"question\":\"a\\u202Eb\"}",
                "ask bidi rejected");
    }

    private static void testNoArgToolsAndControls() throws Exception {
        for (String tool : new String[] {"get_environment", "import_file",
                "tool_policy", "manage_policy", "session_changed"}) {
            ToolArgumentValidator.Result r = ToolArgumentValidator.validate(
                    tool, "{\"extra\":123}");
            assertTrue(tool + " valid", r.ok);
            assertEquals(tool + " canonical empty object", "{}", r.canonicalArgsJson);
        }
        for (String tool : new String[] {"tool_policy", "manage_policy", "session_changed"}) {
            rejected(tool, "[]", tool + " array rejected");
            rejected(tool, "bad", tool + " garbage rejected");
        }
    }

    private static void testCanonicalisation() throws Exception {
        ToolArgumentValidator.Result r = ToolArgumentValidator.validate("read_file",
                "{\"path\":\"a.txt\",\"unknown\":\"drop\",\"limit\":10}");
        assertTrue("canonical ok", r.ok);
        assertEquals("canonical drops unknown fields",
                "{\"path\":\"a.txt\",\"limit\":10}", r.canonicalArgsJson);
        Map<String, Object> args = MiniJson.parseObject(r.canonicalArgsJson);
        assertEquals("result args matches canonical", args.get("path"),
                r.args.get("path"));
        assertFalse("result args no unknown", r.args.containsKey("unknown"));
        // Unknown fields never reach Runtime for each tool family.
        ToolArgumentValidator.Result w = ToolArgumentValidator.validate("write_file",
                "{\"path\":\"a.txt\",\"text\":\"x\",\"mode\":\"overwrite\"}");
        assertEquals("write canonical keys", "{\"path\":\"a.txt\",\"text\":\"x\"}",
                w.canonicalArgsJson);
        ToolArgumentValidator.Result py = ToolArgumentValidator.validate("execute_python",
                "{\"code\":\"print(1)\",\"timeout\":999}");
        assertEquals("python canonical keys", "{\"code\":\"print(1)\"}",
                py.canonicalArgsJson);
        ToolArgumentValidator.Result ask = ToolArgumentValidator.validate("ask_user",
                "{\"question\":\"q\",\"options\":[\"a\",\"b\"],\"x\":1}");
        assertEquals("ask canonical keys",
                "{\"question\":\"q\",\"options\":[\"a\",\"b\"]}", ask.canonicalArgsJson);
        // Order of keys in input does not matter.
        ToolArgumentValidator.Result m = ToolArgumentValidator.validate("move_file",
                "{\"to\":\"b\",\"path\":\"a\"}");
        assertEquals("move canonical order", "{\"path\":\"a\",\"to\":\"b\"}",
                m.canonicalArgsJson);
    }

    private static void testUtf8Helper() {
        assertEquals("ascii bytes", 3, ToolArgumentValidator.utf8Size("abc"));
        assertEquals("cjk bytes", 6, ToolArgumentValidator.utf8Size("中文"));
        assertEquals("emoji bytes", 4, ToolArgumentValidator.utf8Size("😀"));
        assertEquals("null bytes", 0, ToolArgumentValidator.utf8Size(null));
        assertEquals("unpaired high -1", -1, ToolArgumentValidator.utf8Size("\ud800"));
        assertEquals("unpaired low -1", -1, ToolArgumentValidator.utf8Size("\udc00"));
        assertEquals("utf8Bytes", 6, ToolArgumentValidator.utf8Bytes("中文"));
    }

    private static void testToolErrors() {
        // Upgrade guidance for old Runtime / unsupported workspace protocol.
        String up = ToolErrors.mapExecutionError(
                new RuntimeRemoteException("UNSUPPORTED", "old runtime"), false);
        assertTrue("upgrade guidance unsupported", up.contains("升级"));
        String up2 = ToolErrors.mapExecutionError(
                new RuntimeRemoteException("INCOMPATIBLE", "协议版本不兼容"), false);
        assertTrue("upgrade guidance incompatible", up2.contains("Runtime"));
        String up3 = ToolErrors.mapExecutionError(
                new RuntimeRemoteException("ERROR", "工具不支持，请升级"), false);
        assertTrue("upgrade guidance message", up3.contains("升级"));
        // Generic IO errors never leak raw exception text.
        String io = ToolErrors.mapExecutionError(
                new java.io.IOException("secret /etc/passwd token=abc"), false);
        assertFalse("io error no secret leak", io.contains("secret"));
        assertFalse("io error no path leak", io.contains("/etc/passwd"));
        String timeout = ToolErrors.mapExecutionError(
                new java.io.IOException("timed out after 60s"), false);
        assertTrue("io timeout mapped", timeout.contains("超时"));
        String cancelled = ToolErrors.mapExecutionError(
                new java.io.IOException("cancelled"), true);
        assertTrue("cancel mapped", cancelled.contains("取消"));
        String unknown = ToolErrors.mapExecutionError(new RuntimeException("raw"), false);
        assertFalse("unknown error no raw leak", unknown.contains("raw"));

        String sanitized = ToolErrors.sanitize("a\nb\u0000c", "fallback");
        assertFalse("sanitize removes newline", sanitized.contains("\n"));
        assertFalse("sanitize removes NUL", sanitized.contains("\u0000"));
        assertEquals("sanitize fallback", "fallback", ToolErrors.sanitize("   ", "fallback"));
        assertEquals("sanitize null fallback", "fallback", ToolErrors.sanitize(null, "fallback"));
        String longMsg = ToolErrors.sanitize(repeat("长", 500), "fallback");
        assertTrue("sanitize length cap", longMsg.length() <= 300);
        String remote = ToolErrors.mapExecutionError(
                new RuntimeRemoteException("ERROR", "工具执行失败。\u0000" + repeat("x", 400)),
                false);
        assertTrue("remote sanitize cap", remote.length() <= 300);
        assertFalse("remote sanitize NUL", remote.contains("\u0000"));
        assertTrue("dialog failure legacy",
                ToolErrors.mapDialogFailure(true).contains("Linux"));
        assertTrue("dialog failure normal",
                ToolErrors.mapDialogFailure(false).contains("工具"));
    }
}
