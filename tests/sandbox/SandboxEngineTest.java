package dev.miuin.preview;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Self-contained JVM test suite for the pure-Java Miuin JS sandbox execution layer.
 * Zero external test framework dependencies; exits 0 on full pass and non-zero on failure.
 */
public final class SandboxEngineTest {

    private static int passed = 0;
    private static int failed = 0;
    private static final List<String> failures = new ArrayList<String>();

    private interface TestBody {
        void run() throws Exception;
    }

    public static void main(String[] args) {
        final SandboxEngine engine = new SandboxEngine();

        runTest("01_normal_es5_map_reduce_filter", new TestBody() {
            @Override
            public void run() {
                String code = ""
                        + "var nums = input.items.filter(function(x) { return x > 0; });\n"
                        + "var doubled = nums.map(function(x) { return x * 2; });\n"
                        + "var sum = doubled.reduce(function(acc, x) { return acc + x; }, 0);\n"
                        + "return { count: nums.length, doubled: doubled, sum: sum };";
                SandboxResult res = engine.execute(code, "{\"items\":[-3,1,2,3]}");
                assertOk(res);
                assertEquals("{\"count\":3,\"doubled\":[2,4,6],\"sum\":12}", res.getValueJson());
                assertEquals("{\"ok\":true,\"value\":{\"count\":3,\"doubled\":[2,4,6],\"sum\":12}}", res.toResultJson());
            }
        });

        runTest("02_normal_csv_summary_pipeline", new TestBody() {
            @Override
            public void run() {
                String code = ""
                        + "function parseLine(line) {\n"
                        + "  return line.split(',');\n"
                        + "}\n"
                        + "var lines = input.csv.split('\\n').filter(function(l) { return l.trim().length > 0; });\n"
                        + "var rows = lines.slice(1).map(parseLine);\n"
                        + "var total = rows.reduce(function(acc, r) { return acc + Number(r[1]); }, 0);\n"
                        + "return { rows: rows.length, total: total, mean: total / rows.length };";
                SandboxResult res = engine.execute(code, "{\"csv\":\"name,score\\nA,10\\nB,20\\nC,30\"}");
                assertOk(res);
                assertEquals("{\"rows\":3,\"total\":60,\"mean\":20}", res.getValueJson());
            }
        });

        runTest("03_normal_primitives_unicode_date_null", new TestBody() {
            @Override
            public void run() {
                SandboxResult rNull = engine.execute("return input;", null);
                assertOk(rNull);
                assertEquals("null", rNull.getValueJson());

                SandboxResult rBool = engine.execute("return true;", "null");
                assertOk(rBool);
                assertEquals("true", rBool.getValueJson());

                SandboxResult rNegZero = engine.execute("return -0;", "null");
                assertOk(rNegZero);
                assertEquals("0", rNegZero.getValueJson());

                SandboxResult rUnicode = engine.execute("return { zh: '你好世界', emoji: input.e };", "{\"e\":\"😀\"}");
                assertOk(rUnicode);
                assertEquals("{\"zh\":\"你好世界\",\"emoji\":\"😀\"}", rUnicode.getValueJson());

                SandboxResult rDate = engine.execute("return new Date(0);", "null");
                assertOk(rDate);
                assertEquals("\"1970-01-01T00:00:00Z\"", rDate.getValueJson());

                SandboxResult rOmitUndef = engine.execute("return { a: 1, b: undefined, c: function(){}, d: [1, undefined, 2] };", "null");
                assertOk(rOmitUndef);
                assertEquals("{\"a\":1,\"d\":[1,null,2]}", rOmitUndef.getValueJson());
            }
        });

        runTest("04_exceptions_and_invalid_returns", new TestBody() {
            @Override
            public void run() {
                // Missing return (undefined)
                SandboxResult noRet = engine.execute("var x = 1 + 2;", "null");
                assertFail(noRet, "JSON");

                // Function return
                SandboxResult fnRet = engine.execute("return function() { return 1; };", "null");
                assertFail(fnRet, "JSON");

                // NaN / Infinity
                SandboxResult nanRet = engine.execute("return 0 / 0;", "null");
                assertFail(nanRet, "NaN");

                SandboxResult infRet = engine.execute("return 1 / 0;", "null");
                assertFail(infRet, "Infinity");

                // Circular reference
                SandboxResult circ = engine.execute("var a = {}; a.self = a; return a;", "null");
                assertFail(circ, "循环引用");

                // Deep output nesting > 64
                SandboxResult deepOut = engine.execute(
                        "var o = {}; var cur = o; for (var i = 0; i < 70; i++) { cur.n = {}; cur = cur.n; } return o;",
                        "null"
                );
                assertFail(deepOut, "嵌套层数");

                // Syntax error
                SandboxResult syn = engine.execute("var a = ; return a;", "null");
                assertFail(syn, "语法错误");
                assertNoInternalLeak(syn);

                // Runtime error & explicit throw
                SandboxResult rt = engine.execute("return notDefinedVar + 1;", "null");
                assertFail(rt, "运行错误");
                assertNoInternalLeak(rt);

                SandboxResult thrown = engine.execute("throw new Error('缺少数值列');", "null");
                assertFail(thrown, "缺少数值列");
                assertNoInternalLeak(thrown);

                // Empty code
                assertFail(engine.execute("   ", "null"), "不能为空");
                assertFail(engine.execute(null, "null"), "不能为空");

                // Invalid input JSON
                assertFail(engine.execute("return input;", "{bad json"), "有效的 JSON");
                assertFail(engine.execute("return input;", "1 2"), "有效的 JSON");
                assertFail(engine.execute("return input;", ""), "有效的 JSON");
                assertFail(engine.execute("return input;", repeat("[", 70) + repeat("]", 70)), "嵌套层数");
            }
        });

        runTest("05_infinite_loop_timeout_uncatchable", new TestBody() {
            @Override
            public void run() {
                long t0 = System.nanoTime();
                SandboxResult res = engine.execute("while (true) {}", "null", 150L, null);
                long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
                assertFail(res, "超时");
                assertTrue("timeout took too long: " + elapsedMs + "ms", elapsedMs < 1500L);

                // JS try/catch MUST NOT catch timeout
                SandboxResult catchAttempt = engine.execute(
                        "try { while (true) {} } catch (e) { return 'escaped'; }",
                        "null",
                        150L,
                        null
                );
                assertFail(catchAttempt, "超时");

                // JS finally MUST NOT escape timeout
                SandboxResult finallyAttempt = engine.execute(
                        "try { while (true) {} } finally { while (true) {} }",
                        "null",
                        150L,
                        null
                );
                assertFail(finallyAttempt, "超时");

                // Getter infinite loop during output serialization MUST time out
                SandboxResult getterLoop = engine.execute(
                        "return { get x() { while (true) {} } };",
                        "null",
                        150L,
                        null
                );
                assertFail(getterLoop, "超时");
            }
        });

        runTest("06_cooperative_cancellation", new TestBody() {
            @Override
            public void run() throws Exception {
                final SandboxEngine.CancelHandle handle = new SandboxEngine.CancelHandle();
                ExecutorService pool = Executors.newSingleThreadExecutor();
                try {
                    Future<SandboxResult> fut = pool.submit(new Callable<SandboxResult>() {
                        @Override
                        public SandboxResult call() {
                            return engine.execute("while (true) {}", "null", 5_000L, handle);
                        }
                    });
                    Thread.sleep(100L);
                    long tCancel = System.nanoTime();
                    handle.cancel();
                    SandboxResult res = fut.get();
                    long stopMs = (System.nanoTime() - tCancel) / 1_000_000L;
                    assertFail(res, "取消");
                    assertTrue("cancel took too long: " + stopMs + "ms", stopMs < 1000L);
                } finally {
                    pool.shutdownNow();
                }

                // Pre-cancelled handle
                SandboxEngine.CancelHandle pre = new SandboxEngine.CancelHandle();
                pre.cancel();
                assertFail(engine.execute("return 1;", "null", 1_000L, pre), "取消");
            }
        });

        runTest("07_recursion_stack_limit", new TestBody() {
            @Override
            public void run() {
                // Tail recursion must not bypass stack/timeout guards
                SandboxResult tailRec = engine.execute(
                        "function f(n) { return f(n + 1); } return f(0);",
                        "null",
                        500L,
                        null
                );
                assertFail(tailRec, "调用栈");
                assertNoInternalLeak(tailRec);

                // Non-tail recursion
                SandboxResult nonTailRec = engine.execute(
                        "function f(n) { return 1 + f(n + 1); } return f(0);",
                        "null",
                        500L,
                        null
                );
                assertFail(nonTailRec, "调用栈");
                assertNoInternalLeak(nonTailRec);
            }
        });

        runTest("08_size_limits_code_input_output", new TestBody() {
            @Override
            public void run() {
                // Code exact 8 KiB vs 8 KiB + 1 byte
                String prefix = "return 1;//";
                String exact8k = prefix + repeat("a", SandboxLimits.MAX_CODE_BYTES - prefix.length());
                assertEquals(SandboxLimits.MAX_CODE_BYTES, exact8k.getBytes(StandardCharsets.UTF_8).length);
                assertOk(engine.execute(exact8k, "null"));

                String over8k = exact8k + "a";
                assertFail(engine.execute(over8k, "null"), "8 KiB");

                // Multibyte UTF-8 code limit (each Chinese char is 3 bytes)
                String zhPrefix = "return '";
                String zhSuffix = "';";
                int zhCharsOver = (SandboxLimits.MAX_CODE_BYTES / 3) + 10;
                assertFail(engine.execute(zhPrefix + repeat("中", zhCharsOver) + zhSuffix, "null"), "8 KiB");

                // Input JSON exact 64 KiB vs 64 KiB + 1 byte
                String exactInput = "\"" + repeat("x", SandboxLimits.MAX_INPUT_BYTES - 2) + "\"";
                assertEquals(SandboxLimits.MAX_INPUT_BYTES, exactInput.getBytes(StandardCharsets.UTF_8).length);
                SandboxResult exactInRes = engine.execute("return input.length;", exactInput);
                assertOk(exactInRes);
                assertEquals(Integer.toString(SandboxLimits.MAX_INPUT_BYTES - 2), exactInRes.getValueJson());

                String overInput = "\"" + repeat("x", SandboxLimits.MAX_INPUT_BYTES - 1) + "\"";
                assertFail(engine.execute("return input;", overInput), "64 KiB");

                // Output JSON exact 64 KiB vs 64 KiB + 1 byte
                SandboxResult exactOut = engine.execute(
                        "var s = ''; for (var i = 0; i < 65534; i++) s += 'a'; return s;",
                        "null"
                );
                assertOk(exactOut);
                assertEquals(SandboxLimits.MAX_OUTPUT_BYTES, exactOut.getValueJson().getBytes(StandardCharsets.UTF_8).length);

                SandboxResult overOut = engine.execute(
                        "var s = ''; for (var i = 0; i < 65535; i++) s += 'a'; return s;",
                        "null"
                );
                assertFail(overOut, "64 KiB");

                // String doubling ConsString bomb (2^24 chars) must abort cleanly without OOM
                SandboxResult bomb = engine.execute(
                        "var s = 'a'; for (var i = 0; i < 24; i++) s = s + s; return s;",
                        "null"
                );
                assertFail(bomb, "64 KiB");

                // Sparse array bomb must abort immediately in O(1)
                SandboxResult sparse = engine.execute(
                        "var a = []; a[10000000] = 1; return a;",
                        "null"
                );
                assertFail(sparse, "64 KiB");
            }
        });

        runTest("09_no_java_io_network_reflection_host_access", new TestBody() {
            @Override
            public void run() {
                String probe = ""
                        + "var names = [\n"
                        + "  'Packages', 'java', 'javax', 'org', 'com', 'edu', 'net',\n"
                        + "  'JavaAdapter', 'JavaImporter', 'getClass', 'importClass', 'importPackage',\n"
                        + "  'defineClass', 'load', 'loadClass', 'print', 'readFile', 'readUrl',\n"
                        + "  'runCommand', 'spawn', 'sync', 'quit', 'gc', 'eval',\n"
                        + "  'XMLHttpRequest', 'fetch', 'window', 'document', 'MiuinHost',\n"
                        + "  'android', 'require', 'process'\n"
                        + "];\n"
                        + "var found = [];\n"
                        + "for (var i = 0; i < names.length; i++) {\n"
                        + "  if (typeof this[names[i]] !== 'undefined') found.push(names[i]);\n"
                        + "}\n"
                        + "return {\n"
                        + "  foundOnThis: found,\n"
                        + "  typeofJava: typeof java,\n"
                        + "  typeofPackages: typeof Packages,\n"
                        + "  typeofEval: typeof eval,\n"
                        + "  strGetClass: typeof ''.getClass,\n"
                        + "  numGetClass: typeof (123).getClass,\n"
                        + "  inputGetClass: typeof input.getClass,\n"
                        + "  fnCtorPackages: ({}).constructor.constructor('return typeof Packages')(),\n"
                        + "  fnCtorJava: ({}).constructor.constructor('return typeof java')()\n"
                        + "};";
                SandboxResult res = engine.execute(probe, "{\"a\":1}");
                assertOk(res);
                assertEquals(
                        "{\"foundOnThis\":[],\"typeofJava\":\"undefined\",\"typeofPackages\":\"undefined\","
                                + "\"typeofEval\":\"undefined\",\"strGetClass\":\"undefined\","
                                + "\"numGetClass\":\"undefined\",\"inputGetClass\":\"undefined\","
                                + "\"fnCtorPackages\":\"undefined\",\"fnCtorJava\":\"undefined\"}",
                        res.getValueJson()
                );

                // Direct Java execution attempts must fail
                assertFail(engine.execute("java.lang.System.exit(0); return 1;", "null"), "运行错误");
                assertFail(engine.execute("Packages.java.lang.Runtime.getRuntime().exec('id'); return 1;", "null"), "运行错误");
                assertFail(engine.execute("return new java.io.File('.').list();", "null"), "运行错误");
                assertFail(engine.execute("return eval('1+1');", "null"), "运行错误");
            }
        });

        runTest("10_injection_and_prototype_pollution_resistance", new TestBody() {
            @Override
            public void run() {
                // Function body breakout attempt
                SandboxResult breakout1 = engine.execute(
                        "return 1; } (function(){ return 2; })(); function evil() {",
                        "null"
                );
                assertFail(breakout1, "语法错误");

                SandboxResult breakout2 = engine.execute("return 1; } //", "null");
                assertFail(breakout2, "语法错误");

                // JSON __proto__ must NOT pollute Object.prototype
                SandboxResult protoRes = engine.execute(
                        "return { own: Object.prototype.hasOwnProperty.call(input, '__proto__'), "
                                + "objProtoPolluted: ({}).polluted === true, "
                                + "rootPolluted: Object.prototype.polluted === true };",
                        "{\"__proto__\":{\"polluted\":true},\"ok\":1}"
                );
                assertOk(protoRes);
                assertEquals("{\"own\":true,\"objProtoPolluted\":false,\"rootPolluted\":false}", protoRes.getValueJson());

                // Envelope spoofing & JS line separators U+2028/U+2029 escaping
                SandboxResult spoof = engine.execute(
                        "return '\"},\"ok\":false,\"fake\":1,\"a\":\"\\u2028\\u2029';",
                        "null"
                );
                assertOk(spoof);
                String env = spoof.toResultJson();
                assertTrue("must start with ok:true", env.startsWith("{\"ok\":true,\"value\":\""));
                assertTrue("must escape U+2028", !env.contains("\u2028") && env.contains("\\u2028"));
                assertTrue("must escape U+2029", !env.contains("\u2029") && env.contains("\\u2029"));
            }
        });

        runTest("11_stateless_across_tasks_and_recovery_after_failure", new TestBody() {
            @Override
            public void run() {
                // Mutate globals and built-in prototypes in task 1
                SandboxResult mutate = engine.execute(
                        "leakedGlobal = 999;\n"
                                + "this.leakedThis = 'abc';\n"
                                + "Object.prototype.leakedProto = 'polluted';\n"
                                + "Array.prototype.map = function() { return ['hijacked']; };\n"
                                + "return [1, 2].map(function(x) { return x; });",
                        "null"
                );
                assertOk(mutate);
                assertEquals("[\"hijacked\"]", mutate.getValueJson());

                // Task 2 MUST see a pristine scope and untouched prototypes
                SandboxResult clean = engine.execute(
                        "return {\n"
                                + "  leakedGlobal: typeof leakedGlobal,\n"
                                + "  leakedThis: typeof this.leakedThis,\n"
                                + "  leakedProto: typeof ({}).leakedProto,\n"
                                + "  mapped: [1, 2].map(function(x) { return x * 10; })\n"
                                + "};",
                        "null"
                );
                assertOk(clean);
                assertEquals(
                        "{\"leakedGlobal\":\"undefined\",\"leakedThis\":\"undefined\",\"leakedProto\":\"undefined\",\"mapped\":[10,20]}",
                        clean.getValueJson()
                );

                // Fail with timeout, then immediately run a normal task successfully
                assertFail(engine.execute("while (true) {}", "null", 100L, null), "超时");
                SandboxResult recovered = engine.execute("return input.a + input.b;", "{\"a\":19,\"b\":23}");
                assertOk(recovered);
                assertEquals("42", recovered.getValueJson());
            }
        });

        runTest("12_task_id_validation_and_parallel_isolation", new TestBody() {
            @Override
            public void run() throws Exception {
                assertTrue("valid id", SandboxLimits.isValidTaskId("run_1-abc_XYZ"));
                assertTrue("max 64 chars", SandboxLimits.isValidTaskId(repeat("a", 64)));
                assertTrue("reject empty", !SandboxLimits.isValidTaskId(""));
                assertTrue("reject null", !SandboxLimits.isValidTaskId(null));
                assertTrue("reject 65 chars", !SandboxLimits.isValidTaskId(repeat("a", 65)));
                assertTrue("reject space", !SandboxLimits.isValidTaskId("run 1"));
                assertTrue("reject slash", !SandboxLimits.isValidTaskId("../id"));
                assertTrue("reject quote", !SandboxLimits.isValidTaskId("a\"b"));
                assertTrue("reject non-ascii", !SandboxLimits.isValidTaskId("任务1"));

                // Parallel independent runs must not interfere
                ExecutorService pool = Executors.newFixedThreadPool(4);
                try {
                    List<Future<SandboxResult>> futures = new ArrayList<Future<SandboxResult>>();
                    for (int i = 0; i < 12; i++) {
                        final int n = i;
                        futures.add(pool.submit(new Callable<SandboxResult>() {
                            @Override
                            public SandboxResult call() {
                                return engine.execute(
                                        "Object.prototype.tag = input; return input * input;",
                                        Integer.toString(n)
                                );
                            }
                        }));
                    }
                    for (int i = 0; i < 12; i++) {
                        SandboxResult res = futures.get(i).get();
                        assertOk(res);
                        assertEquals(Integer.toString(i * i), res.getValueJson());
                    }
                } finally {
                    pool.shutdownNow();
                }
            }
        });

        System.out.println("========================================");
        System.out.println("SandboxEngineTest summary: passed=" + passed + ", failed=" + failed);
        if (failed > 0) {
            for (String f : failures) {
                System.err.println("  FAIL: " + f);
            }
            System.exit(1);
        }
    }

    private static void runTest(String name, TestBody body) {
        try {
            body.run();
            passed++;
            System.out.println("[PASS] " + name);
        } catch (Throwable t) {
            failed++;
            String msg = name + " -> " + t.getMessage();
            failures.add(msg);
            System.err.println("[FAIL] " + msg);
            t.printStackTrace(System.err);
        }
    }

    private static void assertOk(SandboxResult res) {
        if (!res.isOk()) {
            throw new AssertionError("Expected ok=true, got error=" + res.getError());
        }
    }

    private static void assertFail(SandboxResult res, String expectedSubstring) {
        if (res.isOk()) {
            throw new AssertionError("Expected ok=false containing '" + expectedSubstring
                    + "', got value=" + res.getValueJson());
        }
        if (expectedSubstring != null && !res.getError().contains(expectedSubstring)) {
            throw new AssertionError("Expected error containing '" + expectedSubstring
                    + "', got error='" + res.getError() + "'");
        }
    }

    private static void assertNoInternalLeak(SandboxResult res) {
        String env = res.toResultJson();
        String[] forbidden = new String[] {
                "org.mozilla.", "java.lang.", "dev.miuin.", "Exception", "StackTrace"
        };
        for (String token : forbidden) {
            if (env.contains(token)) {
                throw new AssertionError("Error envelope leaked internal token '" + token + "': " + env);
            }
        }
    }

    private static void assertEquals(Object expected, Object actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("Expected <" + expected + "> but got <" + actual + ">");
        }
    }

    private static void assertTrue(String message, boolean cond) {
        if (!cond) {
            throw new AssertionError(message);
        }
    }

    private static String repeat(String s, int count) {
        StringBuilder sb = new StringBuilder(s.length() * count);
        for (int i = 0; i < count; i++) {
            sb.append(s);
        }
        return sb.toString();
    }
}
