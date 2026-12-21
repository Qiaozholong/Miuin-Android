package dev.miuin.runtime;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Runnable desktop JVM regression tests for the pure-Java Runtime workspace engine: JSON codec,
 * path validation and symlink/junction containment, bounded file operations, search/grep breadth,
 * execution script isolation, output capping and log bounds, cancellation, and error mapping.
 */
public final class WorkspaceDesktopTest {

    private WorkspaceDesktopTest() {
    }

    private interface TestCase {
        void run() throws Exception;
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static final class FakeExecutor implements RuntimeWorkspaceTools.CommandExecutor {
        interface Handler {
            String run(String command, int timeoutSeconds) throws IOException;
        }

        Handler handler;
        final List<String> commands = new ArrayList<String>();
        final List<Integer> timeouts = new ArrayList<Integer>();

        @Override
        public String run(String command, int timeoutSeconds) throws IOException {
            commands.add(command);
            timeouts.add(Integer.valueOf(timeoutSeconds));
            if (handler != null) {
                return handler.run(command, timeoutSeconds);
            }
            return "[exit code: 0]";
        }

        @Override
        public void cancel() {
            // Cancellation is simulated by handlers and cancel signals.
        }
    }

    private static final class FakeProbe implements RuntimeWorkspaceTools.EnvironmentProbe {
        boolean installed;
        String version = "";
        boolean throwOnCall;

        @Override
        public boolean environmentInstalled() {
            if (throwOnCall) {
                throw new RuntimeException("probe failure");
            }
            return installed;
        }

        @Override
        public String runtimeVersion() {
            if (throwOnCall) {
                throw new RuntimeException("probe failure");
            }
            return version;
        }
    }

    private static final class TestContext {
        final Path base;
        final Path root;
        final Path guestTmp;
        final RuntimeWorkspace workspace;
        final FakeExecutor executor = new FakeExecutor();
        final FakeProbe probe = new FakeProbe();
        final RuntimeWorkspaceTools tools;

        TestContext() throws Exception {
            base = Files.createTempDirectory("miuin-ws-test-");
            root = Files.createDirectories(base.resolve("workspace"));
            guestTmp = Files.createDirectories(base.resolve("guest-tmp"));
            workspace = new RuntimeWorkspace(root.toFile());
            tools = new RuntimeWorkspaceTools(workspace, guestTmp.toFile(), executor, probe);
        }

        Path w(String rel) {
            return root.resolve(rel);
        }

        void writeFixture(String rel, String content) throws IOException {
            Path target = root.resolve(rel);
            if (target.getParent() != null) {
                Files.createDirectories(target.getParent());
            }
            Files.write(target, content.getBytes(StandardCharsets.UTF_8));
        }

        void writeBytes(String rel, byte[] data) throws IOException {
            Path target = root.resolve(rel);
            if (target.getParent() != null) {
                Files.createDirectories(target.getParent());
            }
            Files.write(target, data);
        }

        String readText(String rel) throws IOException {
            return new String(Files.readAllBytes(root.resolve(rel)), StandardCharsets.UTF_8);
        }

        Map<String, Object> call(String tool, Object... kv) throws Exception {
            return callArgs(tool, argsMap(kv), 60, null);
        }

        Map<String, Object> callArgs(
                String tool, Map<String, Object> args, int timeoutSeconds,
                RuntimeWorkspace.CancelSignal signal) throws Exception {
            String json = tools.handle(tool, WorkspaceJson.stringify(args), timeoutSeconds, signal);
            return WorkspaceJson.parseObject(json);
        }

        void close() {
            deleteTreeNoFollow(base);
        }
    }

    private static Map<String, Object> argsMap(Object... kv) {
        if (kv.length % 2 != 0) {
            throw new IllegalArgumentException("odd key/value count");
        }
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        for (int i = 0; i < kv.length; i += 2) {
            map.put((String) kv[i], kv[i + 1]);
        }
        return map;
    }

    public static void main(String[] args) {
        Map<String, TestCase> tests = new LinkedHashMap<String, TestCase>();
        tests.put("jsonCodec", () -> testJsonCodec());
        tests.put("pathValidationAndSymlinkSafety", () -> testPathValidationAndSymlinkSafety());
        tests.put("writeFile", () -> testWriteFile());
        tests.put("readFile", () -> testReadFile());
        tests.put("listDirectory", () -> testListDirectory());
        tests.put("fileInfo", () -> testFileInfo());
        tests.put("editFile", () -> testEditFile());
        tests.put("moveAndDelete", () -> testMoveAndDelete());
        tests.put("searchAndGrep", () -> testSearchAndGrep());
        tests.put("executePythonAndOutput", () -> testExecutePythonAndOutput());
        tests.put("linuxShell", () -> testLinuxShell());
        tests.put("environmentAndDispatch", () -> testEnvironmentAndDispatch());
        tests.put("executionGate", () -> testExecutionGate());

        int passed = 0;
        int failed = 0;
        for (Map.Entry<String, TestCase> entry : tests.entrySet()) {
            try {
                entry.getValue().run();
                System.out.println("[PASS] " + entry.getKey());
                passed++;
            } catch (Throwable t) {
                System.out.println("[FAIL] " + entry.getKey() + ": " + t);
                t.printStackTrace(System.out);
                failed++;
            }
        }
        System.out.println("WorkspaceDesktopTest: passed=" + passed + " failed=" + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }

    // -------------------------------------------------------------------------
    // Assertions and helpers
    // -------------------------------------------------------------------------

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void eq(Object expected, Object actual, String label) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(label + ": expected <" + expected + "> but was <" + actual + ">");
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        check(value instanceof Map, "expected JSON object but got " + value);
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> asMapList(Object value) {
        check(value instanceof List, "expected JSON array but got " + value);
        List<?> raw = (List<?>) value;
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (Object item : raw) {
            check(item instanceof Map, "expected object item but got " + item);
            out.add((Map<String, Object>) item);
        }
        return out;
    }

    private static long asLong(Object value) {
        check(value instanceof Long, "expected integer but got " + value);
        return ((Long) value).longValue();
    }

    private static String repeat(String text, int count) {
        StringBuilder builder = new StringBuilder(text.length() * count);
        for (int i = 0; i < count; i++) {
            builder.append(text);
        }
        return builder.toString();
    }

    private static WorkspaceToolException expectError(ThrowingRunnable action, String fragment) {
        try {
            action.run();
        } catch (WorkspaceToolException e) {
            String message = e.getMessage();
            check(message != null && message.contains(fragment),
                    "expected error containing '" + fragment + "' but got '" + message + "'");
            return e;
        } catch (Throwable t) {
            throw new AssertionError(
                    "expected WorkspaceToolException containing '" + fragment + "' but got " + t, t);
        }
        throw new AssertionError("expected error containing '" + fragment + "' but call succeeded");
    }

    private static void expectParseError(String json) {
        try {
            WorkspaceJson.parse(json);
        } catch (WorkspaceJson.ParseException expected) {
            return;
        }
        throw new AssertionError("expected JSON parse error for: " + json);
    }

    private static int countFiles(Path dir) throws IOException {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            return 0;
        }
        int count = 0;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path child : stream) {
                if (Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS)) {
                    count++;
                }
            }
        }
        return count;
    }

    private static boolean createDirectoryLink(Path link, Path target) throws Exception {
        try {
            Files.createSymbolicLink(link, target);
            return true;
        } catch (IOException | UnsupportedOperationException e) {
            // Fall back to a Windows directory junction when symlink privilege is unavailable.
        }
        if (File.separatorChar == '\\') {
            Path out = Files.createTempFile("miuin-link-", ".txt");
            try {
                Process process = new ProcessBuilder(
                        "cmd", "/c", "mklink", "/J", link.toString(), target.toString())
                        .redirectErrorStream(true)
                        .redirectOutput(out.toFile())
                        .start();
                int code = process.waitFor();
                return code == 0 && Files.exists(link, LinkOption.NOFOLLOW_LINKS);
            } finally {
                try {
                    Files.deleteIfExists(out);
                } catch (IOException ignored) {
                    // Temp output cleanup.
                }
            }
        }
        return false;
    }

    private static boolean createFileLink(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
            return true;
        } catch (IOException | UnsupportedOperationException e) {
            return false;
        }
    }

    private static void deleteTreeNoFollow(Path path) {
        if (path == null) {
            return;
        }
        BasicFileAttributes attrs;
        try {
            attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException e) {
            return;
        }
        if (attrs.isSymbolicLink() || attrs.isOther()) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException ignored) {
                // Cleanup best effort.
            }
            return;
        }
        if (attrs.isDirectory()) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(path)) {
                for (Path child : stream) {
                    deleteTreeNoFollow(child);
                }
            } catch (IOException ignored) {
                // Cleanup best effort.
            }
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // Cleanup best effort.
        }
    }

    // -------------------------------------------------------------------------
    // Tests
    // -------------------------------------------------------------------------

    private static void testJsonCodec() throws Exception {
        Object parsed = WorkspaceJson.parse(
                "{\"a\":[true,false,null,-12,0,\"x\\n\\u4f60\\\"y\"],\"b\":{}}");
        Map<String, Object> root = asMap(parsed);
        @SuppressWarnings("unchecked")
        List<Object> list = (List<Object>) root.get("a");
        eq(6, list.size(), "array size");
        eq(Boolean.TRUE, list.get(0), "true");
        eq(Boolean.FALSE, list.get(1), "false");
        eq(null, list.get(2), "null");
        eq(Long.valueOf(-12L), list.get(3), "negative int");
        eq(Long.valueOf(0L), list.get(4), "zero");
        eq("x\n你\"y", list.get(5), "string escapes");
        eq(Long.valueOf(0L), WorkspaceJson.parse("-0"), "-0");
        String serialized = WorkspaceJson.stringify(root);
        eq(root, asMap(WorkspaceJson.parse(serialized)), "roundtrip");

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("text", "line1\nline2\t\"q\"\\");
        out.put("n", Long.valueOf(42L));
        out.put("list", Arrays.asList("a", Long.valueOf(1L)));
        String json = WorkspaceJson.stringify(out);
        check(json.contains("\\n") && json.contains("\\t") && json.contains("\\\"")
                && json.contains("\\\\"), "control escaping: " + json);
        eq(out, asMap(WorkspaceJson.parse(json)), "roundtrip2");
        eq("\"\\/\b\f\n\r\t",
                WorkspaceJson.parse("\"\\\"\\\\\\/\\b\\f\\n\\r\\t\""), "all escapes");

        String[] bad = {
                "{", "[1,]", "{\"a\":1,}", "{\"a\" 1}", "{\"a\":1} extra", "\"unterminated",
                "\"bad\\x\"", "\"\\u12G4\"", "\"raw\nnewline\"", "{\"a\":1,\"a\":2}",
                "01", "1.5", "1e3", "-", "tru", "nul", "9223372036854775808",
                repeat("[", 20) + repeat("]", 20)
        };
        for (String candidate : bad) {
            expectParseError(candidate);
        }
        StringBuilder manyKeys = new StringBuilder("{");
        for (int i = 0; i < 70; i++) {
            if (i > 0) {
                manyKeys.append(',');
            }
            manyKeys.append("\"k").append(i).append("\":0");
        }
        manyKeys.append('}');
        expectParseError(manyKeys.toString());
        expectParseError(repeat(" ", 0) + "[1] " + "{}");
    }

    private static void testPathValidationAndSymlinkSafety() throws Exception {
        final TestContext ctx = new TestContext();
        try {
            Path outside = Files.createDirectories(ctx.base.resolve("outside"));
            Files.write(outside.resolve("secret.txt"),
                    "TOPSECRET".getBytes(StandardCharsets.UTF_8));
            Path link = ctx.w("linkdir");
            check(createDirectoryLink(link, outside), "host must support directory links");

            expectError(() -> ctx.call("read_file", "path", "linkdir/secret.txt"), "符号链接");
            expectError(() -> ctx.call("file_info", "path", "linkdir"), "符号链接");
            expectError(() -> ctx.call("file_info", "path", "linkdir/secret.txt"), "符号链接");
            expectError(() -> ctx.call("list_directory", "path", "linkdir"), "符号链接");
            expectError(() -> ctx.call("write_file", "path", "linkdir/evil.txt", "text", "bad"),
                    "符号链接");
            expectError(() -> ctx.call("move_file", "path", "linkdir/secret.txt", "to", "stolen.txt"),
                    "符号链接");
            expectError(() -> ctx.call("move_file", "path", "linkdir", "to", "moved-link"),
                    "符号链接");
            expectError(() -> ctx.call("delete_file", "path", "linkdir"), "符号链接");

            Map<String, Object> listing = ctx.call("list_directory", "path", "");
            List<Map<String, Object>> entries = asMapList(listing.get("entries"));
            for (Map<String, Object> entry : entries) {
                check(!"linkdir".equals(entry.get("name")), "directory link must not be listed");
            }
            Map<String, Object> sf = ctx.call("search_files", "path", "", "query", "secret");
            eq(0, asMapList(sf.get("matches")).size(), "search must skip directory link");
            eq(Boolean.FALSE, sf.get("truncated"), "search truncated");
            Map<String, Object> gr = ctx.call("grep", "path", "", "query", "TOPSECRET");
            eq(0, asMapList(gr.get("matches")).size(), "grep must skip directory link");
            check(!Files.exists(outside.resolve("evil.txt")), "escape write must be blocked");
            eq("TOPSECRET",
                    new String(Files.readAllBytes(outside.resolve("secret.txt")),
                            StandardCharsets.UTF_8), "outside file unchanged");

            String[] badPaths = {
                    "/etc/passwd", "../x", "a/../b", "a/./b", ".", "..", "a\\b", "a//b",
                    "a/", "C:/x", "a:b", "a\u0001b", repeat("a", 513),
                    repeat("a", 256) + "/x"
            };
            for (final String bad : badPaths) {
                expectError(() -> ctx.call("read_file", "path", bad), "");
                expectError(() -> ctx.call("list_directory", "path", bad), "");
            }
            expectError(() -> ctx.call("read_file", "path", ""), "路径不能为空");
            expectError(() -> ctx.call("write_file", "path", "", "text", "x"), "路径不能为空");
            expectError(() -> ctx.call("list_directory", "path", "missing"), "不存在");

           Path fileLink = ctx.w("linkfile.txt");
            if (createFileLink(fileLink, outside.resolve("secret.txt"))) {
                expectError(() -> ctx.call("read_file", "path", "linkfile.txt"), "符号链接");
                expectError(() -> ctx.call("write_file", "path", "linkfile.txt", "text", "x"),
                        "符号链接");
                expectError(() -> ctx.call("delete_file", "path", "linkfile.txt"), "符号链接");
                Map<String, Object> rootList = ctx.call("list_directory", "path", "");
                for (Map<String, Object> entry : asMapList(rootList.get("entries"))) {
                    check(!"linkfile.txt".equals(entry.get("name")), "file link not listed");
                }
            } else {
                System.out.println(
                        "  (direct file symlink unavailable on this host; directory link tested)");
            }
        } finally {
            ctx.close();
        }
    }

    private static void testWriteFile() throws Exception {
        final TestContext ctx = new TestContext();
        try {
            expectError(() -> ctx.call("write_file", "path", "notes/a.txt", "text", "x"),
                    "父目录不存在");
            Files.createDirectories(ctx.w("notes"));
            expectError(() -> ctx.call("write_file", "path", "", "text", "x"), "路径不能为空");
            expectError(() -> ctx.call("write_file", "path", "notes", "text", "x"), "已存在");

            Map<String, Object> created = ctx.call(
                    "write_file", "path", "notes/a.txt", "text", "你好\nworld");
            eq("notes/a.txt", created.get("path"), "write path");
            eq(Long.valueOf(12L), created.get("size"), "write size");
            eq("你好\nworld", ctx.readText("notes/a.txt"), "written text");

            expectError(() -> ctx.call("write_file", "path", "notes/a.txt", "text", "other"),
                    "已存在");
            eq("你好\nworld", ctx.readText("notes/a.txt"), "content unchanged");

            String exact = repeat("a", 65536);
            Map<String, Object> big = ctx.call("write_file", "path", "big.txt", "text", exact);
            eq(Long.valueOf(65536L), big.get("size"), "64KiB size");
            expectError(() -> ctx.call("write_file", "path", "too-big.txt", "text", repeat("a", 65537)),
                    "64 KiB");
            expectError(() -> ctx.call(
                    "write_file", "path", "too-big-utf8.txt", "text", repeat("你", 21846)),
                    "64 KiB");
            Map<String, Object> cjk = ctx.call(
                    "write_file", "path", "cjk.txt", "text", repeat("你", 21845));
            eq(Long.valueOf(65535L), cjk.get("size"), "utf8 byte boundary");
            ctx.call("write_file", "path", "empty.txt", "text", "");
            eq("", ctx.readText("empty.txt"), "empty file");
            eq(0, countFiles(ctx.w(".miuin/tmp")), "no temp leftovers");

            expectError(() -> ctx.call("write_file", "text", "x"), "缺少参数：path");
            expectError(() -> ctx.call("write_file", "path", 5, "text", "x"), "类型无效");
        } finally {
            ctx.close();
        }
    }

    private static void testReadFile() throws Exception {
        final TestContext ctx = new TestContext();
        try {
            final String content = "你好world世界";
            ctx.writeFixture("paging.txt", content);
            eq(17, content.getBytes(StandardCharsets.UTF_8).length, "fixture bytes");
            Map<String, Object> split = ctx.call(
                    "read_file", "path", "paging.txt", "offset", 0, "limit", 4);
            eq("你", split.get("text"), "multibyte split");
            eq(Long.valueOf(3L), split.get("nextOffset"), "next offset");
            eq(Long.valueOf(17L), split.get("size"), "size");

            Map<String, Object> snapped = ctx.call(
                    "read_file", "path", "paging.txt", "offset", 4, "limit", 3);
            eq("wor", snapped.get("text"), "offset snaps past continuation byte");
            eq(Long.valueOf(9L), snapped.get("nextOffset"), "snapped next offset");

            Map<String, Object> tiny = ctx.call(
                    "read_file", "path", "paging.txt", "offset", 0, "limit", 1);
            eq("你", tiny.get("text"), "tiny limit completes one character");
            eq(Long.valueOf(3L), tiny.get("nextOffset"), "tiny next offset");

            StringBuilder rebuilt = new StringBuilder();
            long offset = 0L;
            while (true) {
                Map<String, Object> page = ctx.call(
                        "read_file", "path", "paging.txt", "offset", offset, "limit", 5);
                rebuilt.append((String) page.get("text"));
                if (!page.containsKey("nextOffset")) {
                    break;
                }
                long next = asLong(page.get("nextOffset"));
                check(next > offset, "paging must make progress");
                offset = next;
            }
            eq(content, rebuilt.toString(), "reconstructed content");

            Map<String, Object> end = ctx.call(
                    "read_file", "path", "paging.txt", "offset", 17);
            eq("", end.get("text"), "offset at end");
            check(!end.containsKey("nextOffset"), "no nextOffset at end");
            eq(Long.valueOf(17L), end.get("size"), "size at end");

            expectError(() -> ctx.call("read_file", "path", "paging.txt", "offset", 18),
                    "偏移量超出");
            expectError(() -> ctx.call("read_file", "path", "paging.txt", "offset", -1),
                    "不能为负数");
            expectError(() -> ctx.call("read_file", "path", "paging.txt", "limit", 0),
                    "limit 必须为正整数");
            expectError(() -> ctx.call("read_file", "path", "paging.txt", "offset", "0"),
                    "必须为整数");

            ctx.writeFixture("large.txt", repeat("a", 40000));
            Map<String, Object> clamped = ctx.call(
                    "read_file", "path", "large.txt", "limit", 100000);
            eq(32768, ((String) clamped.get("text")).length(), "clamped limit length");
            eq(Long.valueOf(32768L), clamped.get("nextOffset"), "clamped next offset");
            Map<String, Object> dflt = ctx.call("read_file", "path", "large.txt");
            eq(16384, ((String) dflt.get("text")).length(), "default limit");
            eq(Long.valueOf(16384L), dflt.get("nextOffset"), "default next offset");

            ctx.writeBytes("bin.txt", new byte[]{(byte) 0xFF, (byte) 0xFE, 'A'});
            String binText = (String) ctx.call("read_file", "path", "bin.txt").get("text");
            check(binText.indexOf('\uFFFD') >= 0 && binText.endsWith("A"),
                    "invalid utf8 decoded with replacement");

            Files.createDirectories(ctx.w("dir"));
            expectError(() -> ctx.call("read_file", "path", "dir"), "目标不是普通文件");
            expectError(() -> ctx.call("read_file", "path", "missing.txt"), "不存在");
        } finally {
            ctx.close();
        }
    }

    private static void testListDirectory() throws Exception {
        final TestContext ctx = new TestContext();
        try {
            Files.createDirectories(ctx.w("sub/inner"));
            ctx.writeFixture("b.txt", "12345");
            ctx.writeFixture("a.txt", "x");
            ctx.writeFixture("sub/c.txt", "yy");

            Map<String, Object> root = ctx.call("list_directory", "path", "");
            List<Map<String, Object>> entries = asMapList(root.get("entries"));
            eq(3, entries.size(), "root entry count");
            eq("a.txt", entries.get(0).get("name"), "sorted 0");
            eq("file", entries.get(0).get("type"), "type 0");
            eq(Long.valueOf(1L), entries.get(0).get("size"), "size 0");
            eq("a.txt", entries.get(0).get("path"), "path 0");
            eq("b.txt", entries.get(1).get("name"), "sorted 1");
            eq(Long.valueOf(5L), entries.get(1).get("size"), "size 1");
            eq("sub", entries.get(2).get("name"), "sorted 2");
            eq("dir", entries.get(2).get("type"), "type 2");
            eq(Long.valueOf(0L), entries.get(2).get("size"), "dir size");
            check(!root.containsKey("nextOffset"), "single page no nextOffset");

            Map<String, Object> sub = ctx.call("list_directory", "path", "sub");
            List<Map<String, Object>> subEntries = asMapList(sub.get("entries"));
            eq(2, subEntries.size(), "sub entry count");
            eq("c.txt", subEntries.get(0).get("name"), "sub sorted 0");
            eq("sub/c.txt", subEntries.get(0).get("path"), "sub path 0");
            eq("inner", subEntries.get(1).get("name"), "sub sorted 1");
            eq("sub/inner", subEntries.get(1).get("path"), "sub path 1");

            Files.createDirectories(ctx.w("many"));
            for (int i = 0; i < 105; i++) {
                ctx.writeFixture(String.format("many/f%03d.txt", Integer.valueOf(i)), "");
            }
            Map<String, Object> page1 = ctx.call("list_directory", "path", "many");
            List<Map<String, Object>> p1 = asMapList(page1.get("entries"));
            eq(100, p1.size(), "page 1 size");
            eq(Long.valueOf(100L), page1.get("nextOffset"), "page 1 nextOffset");
            eq("f000.txt", p1.get(0).get("name"), "page 1 first");
            eq("f099.txt", p1.get(99).get("name"), "page 1 last");
            Map<String, Object> page2 = ctx.call(
                    "list_directory", "path", "many", "offset", 100);
            List<Map<String, Object>> p2 = asMapList(page2.get("entries"));
            eq(5, p2.size(), "page 2 size");
            check(!page2.containsKey("nextOffset"), "page 2 no nextOffset");
            eq("f100.txt", p2.get(0).get("name"), "page 2 first");
            Map<String, Object> page3 = ctx.call(
                    "list_directory", "path", "many", "offset", 200);
            eq(0, asMapList(page3.get("entries")).size(), "offset beyond end");
            check(!page3.containsKey("nextOffset"), "no nextOffset beyond end");

            expectError(() -> ctx.call("list_directory", "path", "many", "offset", -1),
                    "不能为负数");
            expectError(() -> ctx.call("list_directory", "path", "many", "offset", "x"),
                    "必须为整数");
            expectError(() -> ctx.call("list_directory", "path", "a.txt"), "目标不是目录");
            expectError(() -> ctx.call("list_directory", "path", "missing"), "不存在");
        } finally {
            ctx.close();
        }
    }

    private static void testFileInfo() throws Exception {
        final TestContext ctx = new TestContext();
        try {
            ctx.writeFixture("f.txt", "hello");
            Files.createDirectories(ctx.w("sub"));
            Map<String, Object> info = ctx.call("file_info", "path", "f.txt");
            eq("f.txt", info.get("path"), "file path");
            eq("file", info.get("type"), "file type");
            eq(Long.valueOf(5L), info.get("size"), "file size");
            check(asLong(info.get("modifiedMs")) > 0L, "modifiedMs");

            Map<String, Object> root = ctx.call("file_info", "path", "");
            eq("", root.get("path"), "root path");
            eq("dir", root.get("type"), "root type");
            eq(Long.valueOf(0L), root.get("size"), "root size");
            check(asLong(root.get("modifiedMs")) > 0L, "root modifiedMs");

            Map<String, Object> sub = ctx.call("file_info", "path", "sub");
            eq("sub", sub.get("path"), "dir path");
            eq("dir", sub.get("type"), "dir type");
            expectError(() -> ctx.call("file_info", "path", "missing.txt"), "不存在");
        } finally {
            ctx.close();
        }
    }

    private static void testEditFile() throws Exception {
        final TestContext ctx = new TestContext();
        try {
            ctx.writeFixture("edit.txt", "alpha beta alpha");
            Map<String, Object> result = ctx.call(
                    "edit_file", "path", "edit.txt", "oldText", "beta", "newText", "BETA");
            eq("edit.txt", result.get("path"), "edit path");
            eq(Long.valueOf(1L), result.get("replacements"), "replacements");
            eq(Long.valueOf(16L), result.get("size"), "edited size");
            eq("alpha BETA alpha", ctx.readText("edit.txt"), "edited content");

            expectError(() -> ctx.call(
                    "edit_file", "path", "edit.txt", "oldText", "alpha", "newText", "x"),
                    "多处");
            expectError(() -> ctx.call(
                    "edit_file", "path", "edit.txt", "oldText", "missing", "newText", "x"),
                    "未找到");
            expectError(() -> ctx.call(
                    "edit_file", "path", "edit.txt", "oldText", "", "newText", "x"),
                    "不能为空");
            ctx.call("edit_file", "path", "edit.txt", "oldText", "BETA", "newText", "");
            eq("alpha  alpha", ctx.readText("edit.txt"), "deletion edit");

            expectError(() -> ctx.call(
                    "edit_file", "path", "edit.txt", "oldText", repeat("a", 65537),
                    "newText", "x"), "64 KiB");
            expectError(() -> ctx.call(
                    "edit_file", "path", "edit.txt", "oldText", "alpha",
                    "newText", repeat("b", 65537)), "64 KiB");

            ctx.writeBytes("invalid.bin", new byte[]{(byte) 0xFF, 'A'});
            expectError(() -> ctx.call(
                    "edit_file", "path", "invalid.bin", "oldText", "A", "newText", "B"),
                    "UTF-8");
            ctx.writeBytes("nul.bin", new byte[]{'A', 0, 'B'});
            expectError(() -> ctx.call(
                    "edit_file", "path", "nul.bin", "oldText", "A", "newText", "B"),
                    "UTF-8");

            ctx.writeFixture("big.txt", repeat("a", 256 * 1024 + 1));
            expectError(() -> ctx.call(
                    "edit_file", "path", "big.txt", "oldText", "a", "newText", "b"),
                    "256 KiB");

            ctx.writeFixture("grow.txt", "MARK" + repeat("x", 250 * 1024));
            expectError(() -> ctx.call(
                    "edit_file", "path", "grow.txt", "oldText", "MARK",
                    "newText", repeat("y", 64 * 1024)), "256 KiB");

            Files.createDirectories(ctx.w("dir"));
            expectError(() -> ctx.call(
                    "edit_file", "path", "dir", "oldText", "a", "newText", "b"),
                    "目标不是普通文件");

            String before = ctx.readText("edit.txt");
            expectError(() -> ctx.callArgs(
                    "edit_file",
                    argsMap("path", "edit.txt", "oldText", "alpha", "newText", "z"),
                    60, () -> true), "已取消");
            eq(before, ctx.readText("edit.txt"), "cancelled edit leaves file unchanged");
            eq(0, countFiles(ctx.w(".miuin/tmp")), "no temp leftovers");
        } finally {
            ctx.close();
        }
    }

    private static void testMoveAndDelete() throws Exception {
        final TestContext ctx = new TestContext();
        try {
            ctx.writeFixture("a.txt", "content-a");
            ctx.writeFixture("c.txt", "content-c");
            Map<String, Object> moved = ctx.call("move_file", "path", "a.txt", "to", "b.txt");
            eq("b.txt", moved.get("path"), "move path");
            eq("a.txt", moved.get("from"), "move from");
            eq("file", moved.get("type"), "move type");
            check(!Files.exists(ctx.w("a.txt"), LinkOption.NOFOLLOW_LINKS), "source removed");
            eq("content-a", ctx.readText("b.txt"), "moved content");

            expectError(() -> ctx.call("move_file", "path", "b.txt", "to", "c.txt"),
                    "目标路径已存在");
            eq("content-c", ctx.readText("c.txt"), "no-clobber destination unchanged");
            eq("content-a", ctx.readText("b.txt"), "source kept after failed move");
            expectError(() -> ctx.call("move_file", "path", "missing.txt", "to", "x.txt"),
                    "不存在");
            expectError(() -> ctx.call("move_file", "path", "b.txt", "to", "no/dir/x.txt"),
                    "父目录不存在");
            expectError(() -> ctx.call("move_file", "path", "b.txt", "to", "b.txt"),
                    "目标路径已存在");
            expectError(() -> ctx.call("move_file", "path", "", "to", "x.txt"), "路径不能为空");

            ctx.writeFixture("dir1/sub/f.txt", "deep");
            Map<String, Object> dirMoved = ctx.call("move_file", "path", "dir1", "to", "dir2");
            eq("dir2", dirMoved.get("path"), "dir move path");
            eq("dir", dirMoved.get("type"), "dir move type");
            eq("deep", ctx.readText("dir2/sub/f.txt"), "dir moved content");
            check(!Files.exists(ctx.w("dir1"), LinkOption.NOFOLLOW_LINKS), "dir1 removed");
            Files.createDirectories(ctx.w("dir2/inner"));
            expectError(() -> ctx.call("move_file", "path", "dir2", "to", "dir2/inner/x"),
                    "自身内部");

            Map<String, Object> deleted = ctx.call(
                    "delete_file", "path", "dir2/sub/f.txt");
            eq("dir2/sub/f.txt", deleted.get("path"), "delete path");
            check(!Files.exists(ctx.w("dir2/sub/f.txt"), LinkOption.NOFOLLOW_LINKS),
                    "file deleted");
            expectError(() -> ctx.call("delete_file", "path", "dir2"), "只能删除普通文件");
            expectError(() -> ctx.call("delete_file", "path", "nope.txt"), "不存在");
            expectError(() -> ctx.call("delete_file", "path", ""), "路径不能为空");

            ctx.writeFixture("keep.txt", "k");
            expectError(() -> ctx.callArgs(
                    "delete_file", argsMap("path", "keep.txt"), 60, () -> true), "已取消");
            check(Files.exists(ctx.w("keep.txt"), LinkOption.NOFOLLOW_LINKS),
                    "cancelled delete keeps file");
            expectError(() -> ctx.callArgs(
                    "move_file", argsMap("path", "keep.txt", "to", "moved.txt"), 60, () -> true),
                    "已取消");
            check(Files.exists(ctx.w("keep.txt"), LinkOption.NOFOLLOW_LINKS),
                    "cancelled move keeps source");
            check(!Files.exists(ctx.w("moved.txt"), LinkOption.NOFOLLOW_LINKS),
                    "cancelled move creates nothing");
            expectError(() -> ctx.callArgs(
                    "write_file", argsMap("path", "never.txt", "text", "x"), 60, () -> true),
                    "已取消");
            check(!Files.exists(ctx.w("never.txt"), LinkOption.NOFOLLOW_LINKS),
                    "cancelled write creates nothing");
            eq(0, countFiles(ctx.w(".miuin/tmp")), "no temp leftovers");
        } finally {
            ctx.close();
        }
    }

    private static void testSearchAndGrep() throws Exception {
        final TestContext ctx = new TestContext();
        try {
            ctx.writeFixture("docs/readme.txt", "Hello World\nsecond hello line\n");
            ctx.writeFixture("src/Main.java", "class Main {\n  String s = \"hello\";\n}\n");
            ctx.writeFixture("src/hello_util.txt", "nothing here\n");
            ctx.writeBytes("bin_hello.dat",
                    new byte[]{0, 1, 2, 'h', 'e', 'l', 'l', 'o'});
            ctx.writeFixture("crlf.txt", "first\r\nhello crlf\r\n");
            ctx.writeFixture("long.txt", repeat("x", 500) + "hello\n");

            Map<String, Object> found = ctx.call(
                    "search_files", "path", "", "query", "hello");
            List<Map<String, Object>> names = asMapList(found.get("matches"));
            eq(Boolean.FALSE, found.get("truncated"), "search truncated");
            eq(2, names.size(), "search matches");
            eq("bin_hello.dat", names.get(0).get("path"), "search match 0");
            eq("src/hello_util.txt", names.get(1).get("path"), "search match 1");

            Map<String, Object> scoped = ctx.call(
                    "search_files", "path", "docs", "query", "readme");
            eq(1, asMapList(scoped.get("matches")).size(), "scoped search");
            eq("docs/readme.txt", asMapList(scoped.get("matches")).get(0).get("path"),
                    "scoped path");
            Map<String, Object> single = ctx.call(
                    "search_files", "path", "src/Main.java", "query", "Main");
            eq("src/Main.java", asMapList(single.get("matches")).get(0).get("path"),
                    "file path search");

            Map<String, Object> grepped = ctx.call("grep", "path", "", "query", "hello");
            List<Map<String, Object>> matches = asMapList(grepped.get("matches"));
            eq(Boolean.FALSE, grepped.get("truncated"), "grep truncated");
            eq(4, matches.size(), "grep matches");
            eq("crlf.txt", matches.get(0).get("path"), "grep path 0");
            eq(Long.valueOf(2L), matches.get(0).get("line"), "grep line 0");
            eq("hello crlf", matches.get(0).get("text"), "grep text 0");
            eq("docs/readme.txt", matches.get(1).get("path"), "grep path 1");
            eq(Long.valueOf(2L), matches.get(1).get("line"), "grep line 1");
            eq("second hello line", matches.get(1).get("text"), "grep text 1");
            eq("long.txt", matches.get(2).get("path"), "grep path 2");
            String longText = (String) matches.get(2).get("text");
            eq(241, longText.length(), "long line truncated length");
            check(longText.endsWith("…"), "long line ellipsis");
            eq("src/Main.java", matches.get(3).get("path"), "grep path 3");
            eq(Long.valueOf(2L), matches.get(3).get("line"), "grep line 3");

            Map<String, Object> caseSensitive = ctx.call(
                    "grep", "path", "docs", "query", "Hello");
            List<Map<String, Object>> cs = asMapList(caseSensitive.get("matches"));
            eq(1, cs.size(), "case sensitive match count");
            eq(Long.valueOf(1L), cs.get(0).get("line"), "case sensitive line");

            expectError(() -> ctx.call("grep", "path", "", "query", ""), "搜索文本不能为空");
            expectError(() -> ctx.call(
                    "search_files", "path", "", "query", repeat("q", 513)), "512 字节");
            expectError(() -> ctx.call("grep", "path", "missing", "query", "x"), "不存在");

            Files.createDirectories(ctx.w("many"));
            for (int i = 0; i < 105; i++) {
                ctx.writeFixture(String.format("many/m%03d.txt", Integer.valueOf(i)),
                        "needle\n");
            }
            Map<String, Object> truncatedGrep = ctx.call(
                    "grep", "path", "many", "query", "needle");
            eq(100, asMapList(truncatedGrep.get("matches")).size(), "grep cap");
            eq(Boolean.TRUE, truncatedGrep.get("truncated"), "grep truncated flag");

            Files.createDirectories(ctx.w("names"));
            for (int i = 0; i < 105; i++) {
                ctx.writeFixture(String.format("names/needle_%03d.txt", Integer.valueOf(i)), "");
            }
            Map<String, Object> truncatedSearch = ctx.call(
                    "search_files", "path", "names", "query", "needle");
            eq(100, asMapList(truncatedSearch.get("matches")).size(), "search cap");
            eq(Boolean.TRUE, truncatedSearch.get("truncated"), "search truncated flag");

            final int[] checks = {0};
            RuntimeWorkspace.CancelSignal cancelAfterTwoChecks = () -> {
                checks[0]++;
                return checks[0] >= 2;
            };
            expectError(() -> ctx.callArgs(
                    "grep", argsMap("path", "many", "query", "needle"), 60,
                    cancelAfterTwoChecks), "已取消");
        } finally {
            ctx.close();
        }
    }

    private static void testExecutePythonAndOutput() throws Exception {
        final TestContext ctx = new TestContext();
        try {
            final byte[][] seen = new byte[1][];
            ctx.executor.handler = (cmd, timeout) -> {
                check(cmd.startsWith("python3 /tmp/miuin_py_"), "safe prefix: " + cmd);
                String name = cmd.substring("python3 /tmp/".length());
                check(name.matches("miuin_py_[0-9a-f]{32}\\.py"), "safe script name: " + name);
                Path host = ctx.guestTmp.resolve(name);
                check(Files.isRegularFile(host, LinkOption.NOFOLLOW_LINKS),
                        "script exists during execution");
                seen[0] = Files.readAllBytes(host);
                return "hello\n[exit code: 0]";
            };
            String code = "import sys\nprint('你好')\nprint(\"quote's\", 1 + 1)\n";
            Map<String, Object> ok = ctx.callArgs(
                    "execute_python", argsMap("code", code), 45, null);
            eq("hello\n[exit code: 0]", ok.get("output"), "python output");
            eq(Long.valueOf(0L), ok.get("exitCode"), "python exit code");
            check(!ok.containsKey("outputPath"), "short output has no log path");
            eq(code, new String(seen[0], StandardCharsets.UTF_8), "script content exact");
            eq(1, ctx.executor.commands.size(), "one execution");
            eq(45, ctx.executor.timeouts.get(0).intValue(), "timeout forwarded");
            eq(0, countFiles(ctx.guestTmp), "script cleaned up");

            ctx.executor.handler = (cmd, timeout) -> "fail\n[exit code: 3]";
            Map<String, Object> failed = ctx.call("execute_python", "code", "raise SystemExit(3)");
            eq(Long.valueOf(3L), failed.get("exitCode"), "nonzero exit code");
            eq("fail\n[exit code: 3]", failed.get("output"), "nonzero output");

            ctx.executor.handler = (cmd, timeout) -> "[exit code: 0]";
            ctx.callArgs("execute_python", argsMap("code", "print(1)"), 9999, null);
            eq(600, ctx.executor.timeouts.get(ctx.executor.timeouts.size() - 1).intValue(),
                    "timeout clamped to 600");
            ctx.callArgs("execute_python", argsMap("code", "print(1)"), 0, null);
            eq(1, ctx.executor.timeouts.get(ctx.executor.timeouts.size() - 1).intValue(),
                    "timeout clamped to 1");

            ctx.executor.handler =
                    (cmd, timeout) -> repeat("A", 40000) + "\n[exit code: 0]\n";
            Map<String, Object> overflow = ctx.call("execute_python", "code", "print('x')");
            String out = (String) overflow.get("output");
            check(out.startsWith("[输出超过 32 KiB"), "overflow prefix");
            check(out.endsWith("[exit code: 0]\n"), "overflow keeps final exit code");
            check(out.getBytes(StandardCharsets.UTF_8).length <= 32768, "output cap bytes");
            eq(Long.valueOf(0L), overflow.get("exitCode"), "overflow exitCode");
            String outputPath = (String) overflow.get("outputPath");
            check(outputPath != null && outputPath.startsWith(".miuin/logs/")
                    && outputPath.endsWith(".log"), "overflow log path: " + outputPath);
            Map<String, Object> logInfo = ctx.call("file_info", "path", outputPath);
            long logSize = asLong(logInfo.get("size"));
            check(logSize > 32768 && logSize <= 512L * 1024L, "log size bounded: " + logSize);
            String logTail = (String) ctx.call(
                    "read_file", "path", outputPath, "offset", logSize - 40, "limit", 40)
                    .get("text");
            check(logTail.endsWith("[exit code: 0]\n"), "log tail: " + logTail);

            ctx.executor.handler =
                    (cmd, timeout) -> repeat("你", 12000) + "\n[exit code: 0]\n";
            Map<String, Object> cjk = ctx.call("execute_python", "code", "print(1)");
            String cjkOut = (String) cjk.get("output");
            check(cjkOut.getBytes(StandardCharsets.UTF_8).length <= 32768, "cjk output cap");
            check(!cjkOut.contains("\uFFFD"), "cjk output stays valid UTF-8");
            check(cjkOut.endsWith("[exit code: 0]\n"), "cjk output keeps exit code");

            ctx.executor.handler =
                    (cmd, timeout) -> repeat("C", 700000) + "\n[exit code: 0]\n";
            Map<String, Object> huge = ctx.call("execute_python", "code", "print(1)");
            check(huge.get("outputPath") != null, "huge output has log");
            check(((String) huge.get("output")).getBytes(StandardCharsets.UTF_8).length <= 32768,
                    "huge output cap");
            long hugeLogSize = asLong(
                    ctx.call("file_info", "path", huge.get("outputPath")).get("size"));
            check(hugeLogSize <= 512L * 1024L && hugeLogSize > 32768,
                    "huge log bounded: " + hugeLogSize);
            String hugeTail = (String) ctx.call(
                    "read_file", "path", huge.get("outputPath"), "offset",
                    hugeLogSize - 40, "limit", 40).get("text");
            check(hugeTail.endsWith("[exit code: 0]\n"), "huge log tail: " + hugeTail);

            ctx.executor.handler =
                    (cmd, timeout) -> repeat("D", 33000) + "\n[exit code: 0]\n";
            for (int i = 0; i < 18; i++) {
                Map<String, Object> loop = ctx.call("execute_python", "code", "print(1)");
                check(loop.containsKey("outputPath"), "overflow log path present");
            }
            Map<String, Object> logs = ctx.call("list_directory", "path", ".miuin/logs");
            int logCount = asMapList(logs.get("entries")).size();
            check(logCount <= 16 && logCount >= 1, "logs pruned to bound: " + logCount);

            ctx.executor.handler = (cmd, timeout) -> {
                throw new IOException("Command timed out after 5s");
            };
            WorkspaceToolException timeoutError = expectError(() -> ctx.callArgs(
                    "execute_python", argsMap("code", "import time"), 5, null), "超时");
            check(timeoutError.kind == WorkspaceToolException.Kind.TIMEOUT, "timeout kind");
            check(timeoutError.getMessage().contains("5"), "timeout seconds in message");

            ctx.executor.handler = (cmd, timeout) -> {
                throw new IOException("Command cancelled");
            };
            WorkspaceToolException cancelled = expectError(() -> ctx.callArgs(
                    "execute_python", argsMap("code", "import time"), 10, null), "已取消");
            check(cancelled.kind == WorkspaceToolException.Kind.CANCELLED, "cancel kind");

            ctx.executor.handler = (cmd, timeout) -> {
                throw new IOException("Another Linux command is already running");
            };
            WorkspaceToolException busy = expectError(() -> ctx.callArgs(
                    "execute_python", argsMap("code", "print(1)"), 10, null), "已有 Linux 命令");
            check(busy.kind == WorkspaceToolException.Kind.BUSY, "busy kind");

            ctx.executor.handler = (cmd, timeout) -> {
                throw new IOException("PRoot executable is missing (libproot_exec.so)");
            };
            WorkspaceToolException env = expectError(() -> ctx.callArgs(
                    "execute_python", argsMap("code", "print(1)"), 10, null), "离线 Linux 环境");
            check(env.kind == WorkspaceToolException.Kind.ERROR, "env error kind");
            eq(RuntimeWorkspaceTools.ENVIRONMENT_INIT_GUIDANCE, env.getMessage(),
                    "environment guidance");

            ctx.executor.handler = (cmd, timeout) -> {
                throw new IOException("/data/user/0/secret-host-path failure");
            };
            WorkspaceToolException generic = expectError(() -> ctx.callArgs(
                    "execute_python", argsMap("code", "print(1)"), 10, null), "命令执行失败");
            check(!generic.getMessage().contains("/data"), "no host path leak");

            final boolean[] cancelledDuring = {false};
            ctx.executor.handler = (cmd, timeout) -> {
                cancelledDuring[0] = true;
                return "done\n[exit code: 0]";
            };
            WorkspaceToolException lateCancel = expectError(() -> ctx.callArgs(
                    "execute_python", argsMap("code", "print(1)"), 10,
                    () -> cancelledDuring[0]), "已取消");
            check(lateCancel.kind == WorkspaceToolException.Kind.CANCELLED, "late cancel kind");

            int beforePreCancel = ctx.executor.commands.size();
            expectError(() -> ctx.callArgs(
                    "execute_python", argsMap("code", "print(1)"), 10, () -> true), "已取消");
            eq(beforePreCancel, ctx.executor.commands.size(), "pre-cancel does not execute");

            expectError(() -> ctx.call("execute_python", "code", ""), "Python 代码不能为空");
            expectError(() -> ctx.call("execute_python", "code", "  \n\t "), "不能为空");
            expectError(() -> ctx.call("execute_python", "code", "print(1)\0"), "空字符");

            ctx.executor.handler = (cmd, timeout) -> "[exit code: 0]";
            Map<String, Object> maxCode = ctx.call(
                    "execute_python", "code", repeat("a", 12288));
            check(maxCode.containsKey("output"), "12 KiB code allowed");
            expectError(() -> ctx.call(
                    "execute_python", "code", repeat("a", 12289)), "12 KiB");
            Map<String, Object> maxCjk = ctx.call(
                    "execute_python", "code", repeat("你", 4096));
            check(maxCjk.containsKey("output"), "12 KiB cjk code allowed");
            expectError(() -> ctx.call(
                    "execute_python", "code", repeat("你", 4097)), "12 KiB");
            expectError(() -> ctx.call(
                    "execute_python", "code", "\uD800"), "无效字符");
            eq(0, countFiles(ctx.guestTmp), "no script leftovers after errors");
        } finally {
            ctx.close();
        }
    }

    private static void testLinuxShell() throws Exception {
        final TestContext ctx = new TestContext();
        try {
            ctx.executor.handler = (cmd, timeout) -> "OK\n[exit code: 0]";
            String command = "printf 'hello' && echo \" ok\"";
            Map<String, Object> ok = ctx.call("linux_shell", "command", command);
            eq("OK\n[exit code: 0]", ok.get("output"), "shell output");
            eq(Long.valueOf(0L), ok.get("exitCode"), "shell exit code");
            eq(command, ctx.executor.commands.get(0), "shell command passed literally");

            expectError(() -> ctx.call("linux_shell", "command", "echo a\necho b"), "单行文本");
            expectError(() -> ctx.call("linux_shell", "command", "echo a\techo b"), "单行文本");
            expectError(() -> ctx.call("linux_shell", "command", repeat("a", 2049)), "2048 字节");
            expectError(() -> ctx.call("linux_shell", "command", ""), "不能为空");
            expectError(() -> ctx.call("linux_shell", "command", "   "), "不能为空");
            expectError(() -> ctx.call("linux_shell", "command", "echo \u202E x"),
                    "双向控制字符");

            ctx.executor.handler = (cmd, timeout) -> {
                throw new IOException("Command timed out after 7s");
            };
            WorkspaceToolException timeoutError = expectError(() -> ctx.callArgs(
                    "linux_shell", argsMap("command", "sleep 90"), 7, null), "超时");
            check(timeoutError.kind == WorkspaceToolException.Kind.TIMEOUT, "shell timeout kind");
            check(timeoutError.getMessage().contains("7"), "shell timeout seconds");
        } finally {
            ctx.close();
        }
    }

    private static void testEnvironmentAndDispatch() throws Exception {
        final TestContext ctx = new TestContext();
        try {
            ctx.probe.installed = true;
            ctx.probe.version = "2 (preview02)";
            Map<String, Object> env = ctx.call("get_environment");
            eq("android", env.get("platform"), "platform");
            eq("Python 3.12", env.get("python"), "python");
            eq("/workspace", env.get("workspace"), "workspace");
            eq("/bin/sh", env.get("shell"), "shell");
            eq(".miuin/logs", env.get("logsDir"), "logsDir");
            eq(Boolean.TRUE, env.get("environmentInstalled"), "environmentInstalled");
            eq("2 (preview02)", env.get("runtimeVersion"), "runtimeVersion");
            expectError(() -> ctx.call("get_environment", "extra", 1), "未知字段");

            ctx.probe.throwOnCall = true;
            Map<String, Object> safeEnv = ctx.call("get_environment");
            eq(Boolean.FALSE, safeEnv.get("environmentInstalled"), "probe failure safe");
            eq("", safeEnv.get("runtimeVersion"), "probe failure version");

            expectError(() -> ctx.tools.handle("nope", "{}", 10, null), "不支持的工具");
            expectError(() -> ctx.tools.handle("get_environment", "{bad", 10, null),
                    "参数格式无效");
            expectError(() -> ctx.tools.handle("get_environment", "[]", 10, null),
                    "参数格式无效");
            expectError(() -> ctx.tools.handle("get_environment", "null", 10, null),
                    "参数格式无效");
            expectError(() -> ctx.tools.handle("get_environment", "{} trailing", 10, null),
                    "参数格式无效");
            expectError(() -> ctx.tools.handle("get_environment", null, 10, null),
                    "参数格式无效");
            expectError(() -> ctx.tools.handle(
                    "grep", "{\"path\":\"\",\"query\":\"a\",\"query\":\"b\"}", 10, null),
                    "参数格式无效");
            expectError(() -> ctx.tools.handle(
                    "read_file", "{\"path\":\"x\",\"offset\":1.5}", 10, null), "参数格式无效");
            expectError(() -> ctx.tools.handle(
                    "read_file", "{\"path\":\"x\",\"offset\":1e3}", 10, null), "参数格式无效");

            expectError(() -> ctx.call("read_file", "offset", 1), "缺少参数：path");
            expectError(() -> ctx.call("read_file", "path", "x", "offset", "0"), "必须为整数");
            expectError(() -> ctx.call("read_file", "path", "x", "offset", -1), "不能为负数");
            expectError(() -> ctx.call("read_file", "path", "x", "limit", -2),
                    "limit 必须为正整数");
            expectError(() -> ctx.call("file_info", "path", 1), "类型无效");
            expectError(() -> ctx.call("write_file", "path", "a.txt"), "缺少参数：text");
            expectError(() -> ctx.call(
                    "write_file", "path", "a.txt", "text", "x", "extra", 1), "未知字段");
        } finally {
            ctx.close();
        }
    }

    private static void testExecutionGate() throws Exception {
        check(RuntimeExecutionGate.tryEnter(), "gate enter");
        check(RuntimeExecutionGate.isBusy(), "gate busy while held");
        final boolean[] otherEntered = {false};
        Thread other = new Thread(() -> {
            otherEntered[0] = RuntimeExecutionGate.tryEnter();
            if (otherEntered[0]) {
                RuntimeExecutionGate.exit();
            }
        });
        other.start();
        other.join(5000L);
        check(!otherEntered[0], "other thread must not enter while held");

        check(RuntimeExecutionGate.tryEnter(), "reentrant enter");
        RuntimeExecutionGate.exit();
        check(RuntimeExecutionGate.isBusy(), "still held after nested exit");
        RuntimeExecutionGate.exit();
        check(!RuntimeExecutionGate.isBusy(), "released after outer exit");

        final boolean[] afterEntered = {false};
        Thread after = new Thread(() -> {
            afterEntered[0] = RuntimeExecutionGate.tryEnter();
            if (afterEntered[0]) {
                RuntimeExecutionGate.exit();
            }
        });
        after.start();
        after.join(5000L);
        check(afterEntered[0], "other thread enters after release");
        RuntimeExecutionGate.exit();
    }
}
