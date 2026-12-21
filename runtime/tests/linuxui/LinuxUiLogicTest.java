package dev.miuin.runtime;

import java.io.IOException;

/**
 * Pure JVM unit tests for LinuxActivity state machine, self-check verifier,
 * command validation, output truncation, and error formatting.
 */
public class LinuxUiLogicTest {

    private static int passed = 0;

    private static void assertTrue(String name, boolean cond) {
        if (!cond) {
            throw new AssertionError("FAILED: " + name);
        }
        passed++;
    }

    private static void assertFalse(String name, boolean cond) {
        if (cond) {
            throw new AssertionError("FAILED (expected false): " + name);
        }
        passed++;
    }

    private static void assertEquals(String name, Object expected, Object actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAILED: " + name + " expected=" + expected + " actual=" + actual);
        }
        passed++;
    }

    private static String repeat(String s, int n) {
        StringBuilder sb = new StringBuilder(s.length() * n);
        for (int i = 0; i < n; i++) {
            sb.append(s);
        }
        return sb.toString();
    }

    public static void main(String[] args) {
        testSelfCheckCommandAndPass();
        testSelfCheckFailuresNeverShowPass();
        testStateMachineBusyCancelRetryLifecycle();
        testCommandValidationAndOutputHelpers();
        System.out.println("LinuxUiLogicTest PASSED: " + passed + " assertions.");
    }

    private static void testSelfCheckCommandAndPass() {
        LinuxActivity.SelfCheckSpec randSpec = LinuxActivity.createSelfCheckSpec();
        assertTrue("random spec arithmetic matches",
                randSpec.expectedArithmetic == randSpec.leftOperand * randSpec.rightOperand + randSpec.addend);
        assertEquals("reserved lab filename",
                "/workspace/.miuin_linux_lab_selfcheck.json", randSpec.reservedFile);
        assertTrue("random token non-empty", randSpec.token != null && randSpec.token.length() >= 8);

        LinuxActivity.SelfCheckSpec spec =
                LinuxActivity.createSelfCheckSpec(17, 23, 9, "sc1a2b3c4d");
        assertEquals("expected arithmetic 17*23+9", Integer.valueOf(400),
                Integer.valueOf(spec.expectedArithmetic));

        String cmd = LinuxActivity.buildSelfCheckCommand(spec);
        assertTrue("command invokes uname", cmd.contains("uname -srm"));
        assertTrue("command checks /etc/os-release", cmd.contains("/etc/os-release"));
        assertTrue("command invokes python3", cmd.contains("python3 -c"));
        assertTrue("command uses reserved lab filename",
                cmd.contains("/workspace/.miuin_linux_lab_selfcheck.json"));
        assertFalse("command does not contain literal SELFCHECK_UNAME=",
                cmd.contains("SELFCHECK_UNAME="));
        assertFalse("command does not contain literal SELFCHECK_JSON_OK=",
                cmd.contains("SELFCHECK_JSON_OK="));
        assertFalse("command does not contain literal SELFCHECK_DONE=",
                cmd.contains("SELFCHECK_DONE="));

        // Echoing command verbatim must NOT pass
        LinuxActivity.SelfCheckReport echoed = LinuxActivity.evaluateSelfCheck(spec, cmd);
        assertFalse("echoed command must fail", echoed.passed);
        assertEquals("echoed command has 0 passed items", Integer.valueOf(0),
                Integer.valueOf(echoed.passedCount));
        assertFalse("echoed fail banner must not contain PASS",
                echoed.formatBanner().contains("PASS"));

        // Valid real execution output with [exit=0]
        String validOut = ""
                + "SELFCHECK_UNAME=Linux 6.1.75-android14-11 aarch64\n"
                + "SELFCHECK_UBUNTU=Ubuntu 24.04.1 LTS\n"
                + "SELFCHECK_PY_VER=3.12.3\n"
                + "SELFCHECK_PY_ARITH=400\n"
                + "SELFCHECK_JSON_FILE=/workspace/.miuin_linux_lab_selfcheck.json\n"
                + "SELFCHECK_JSON_CWD=/workspace\n"
                + "SELFCHECK_JSON_TOKEN=sc1a2b3c4d\n"
                + "SELFCHECK_JSON_ARITH=400\n"
                + "SELFCHECK_JSON_OK=1\n"
                + "SELFCHECK_DONE=0\n"
                + "[exit=0]\n";

        LinuxActivity.SelfCheckReport ok = LinuxActivity.evaluateSelfCheck(spec, validOut);
        assertTrue("valid self-check passes", ok.passed);
        assertTrue("unameOk", ok.unameOk);
        assertTrue("ubuntuOk", ok.ubuntuOk);
        assertTrue("pythonArithOk", ok.pythonArithOk);
        assertTrue("jsonIoOk", ok.jsonIoOk);
        assertTrue("exitCodeOk", ok.exitCodeOk);
        assertEquals("4/4 passed", Integer.valueOf(4), Integer.valueOf(ok.passedCount));
        assertTrue("banner shows PASS", ok.formatBanner().contains("PASS"));
        assertTrue("details include Ubuntu version", ok.formatDetails().contains("Ubuntu 24.04.1 LTS"));
        assertTrue("details include reserved json path",
                ok.formatDetails().contains("/workspace/.miuin_linux_lab_selfcheck.json"));

        // Alternative exit code formats ([exit code: 0], exit code: 0, Chinese 退出码：0)
        String bracketExit = validOut.replace("[exit=0]", "[exit code: 0]");
        assertTrue("[exit code: 0] passes", LinuxActivity.evaluateSelfCheck(spec, bracketExit).passed);
        String altExit = validOut.replace("[exit=0]", "exit code: 0");
        assertTrue("exit code: 0 passes", LinuxActivity.evaluateSelfCheck(spec, altExit).passed);
        String cnExit = validOut.replace("[exit=0]", "退出码：0");
        assertTrue("Chinese exit code 0 passes", LinuxActivity.evaluateSelfCheck(spec, cnExit).passed);
    }

    private static void testSelfCheckFailuresNeverShowPass() {
        LinuxActivity.SelfCheckSpec spec =
                LinuxActivity.createSelfCheckSpec(17, 23, 9, "scdeadbeef");

        String base = ""
                + "SELFCHECK_UNAME=Linux 6.1.75 aarch64\n"
                + "SELFCHECK_UBUNTU=Ubuntu 24.04 LTS\n"
                + "SELFCHECK_PY_VER=3.12.3\n"
                + "SELFCHECK_PY_ARITH=400\n"
                + "SELFCHECK_JSON_FILE=/workspace/.miuin_linux_lab_selfcheck.json\n"
                + "SELFCHECK_JSON_CWD=/workspace\n"
                + "SELFCHECK_JSON_TOKEN=scdeadbeef\n"
                + "SELFCHECK_JSON_ARITH=400\n"
                + "SELFCHECK_JSON_OK=1\n"
                + "SELFCHECK_DONE=0\n"
                + "[exit=0]\n";

        // 1. Non-zero exit code must fail even if all markers appeared
        LinuxActivity.SelfCheckReport badExit =
                LinuxActivity.evaluateSelfCheck(spec, base.replace("[exit=0]", "[exit=1]"));
        assertFalse("non-zero exit fails", badExit.passed);
        assertFalse("non-zero exit banner has no PASS", badExit.formatBanner().contains("PASS"));
        assertFalse("non-zero exit details have no PASS", badExit.formatDetails().contains("PASS"));

        LinuxActivity.SelfCheckReport badBracketExit =
                LinuxActivity.evaluateSelfCheck(spec, base.replace("[exit=0]", "[exit code: 1]"));
        assertFalse("[exit code: 1] fails", badBracketExit.passed);
        assertFalse("[exit code: 1] banner has no PASS", badBracketExit.formatBanner().contains("PASS"));

        // 2. Missing SELFCHECK_DONE=0
        LinuxActivity.SelfCheckReport noDone =
                LinuxActivity.evaluateSelfCheck(spec, base.replace("SELFCHECK_DONE=0\n", ""));
        assertFalse("missing done marker fails", noDone.passed);
        assertFalse("missing done has no PASS", noDone.formatBanner().contains("PASS"));

        // 3. Non-Linux uname
        LinuxActivity.SelfCheckReport badUname =
                LinuxActivity.evaluateSelfCheck(spec, base.replace("Linux 6.1.75", "Darwin 23.0"));
        assertFalse("non-linux uname fails", badUname.passed);
        assertFalse("unameOk false", badUname.unameOk);
        assertFalse("bad uname has no PASS", badUname.formatBanner().contains("PASS"));

        // 4. Non-Ubuntu OS
        LinuxActivity.SelfCheckReport badOs =
                LinuxActivity.evaluateSelfCheck(spec, base.replace("Ubuntu 24.04 LTS", "Alpine 3.19"));
        assertFalse("non-ubuntu fails", badOs.passed);
        assertFalse("ubuntuOk false", badOs.ubuntuOk);
        assertFalse("bad os has no PASS", badOs.formatBanner().contains("PASS"));

        // 5. Ubuntu without version number
        LinuxActivity.SelfCheckReport noVer =
                LinuxActivity.evaluateSelfCheck(spec, base.replace("Ubuntu 24.04 LTS", "Ubuntu"));
        assertFalse("ubuntu without version digit fails", noVer.passed);
        assertFalse("no version has no PASS", noVer.formatBanner().contains("PASS"));

        // 6. Wrong Python arithmetic
        LinuxActivity.SelfCheckReport badArith =
                LinuxActivity.evaluateSelfCheck(spec, base.replace("SELFCHECK_PY_ARITH=400", "SELFCHECK_PY_ARITH=401"));
        assertFalse("wrong python arithmetic fails", badArith.passed);
        assertFalse("pythonArithOk false", badArith.pythonArithOk);
        assertFalse("bad arith has no PASS", badArith.formatBanner().contains("PASS"));

        // 7. Stale JSON token (different from current spec)
        LinuxActivity.SelfCheckReport staleToken =
                LinuxActivity.evaluateSelfCheck(spec, base.replace("scdeadbeef", "sc00000000"));
        assertFalse("stale json token fails", staleToken.passed);
        assertFalse("jsonIoOk false on stale token", staleToken.jsonIoOk);
        assertFalse("stale token has no PASS", staleToken.formatBanner().contains("PASS"));

        // 8. Wrong JSON file path
        LinuxActivity.SelfCheckReport wrongPath =
                LinuxActivity.evaluateSelfCheck(spec, base.replace(
                        "/workspace/.miuin_linux_lab_selfcheck.json", "/tmp/other.json"));
        assertFalse("wrong json path fails", wrongPath.passed);
        assertFalse("wrong path has no PASS", wrongPath.formatBanner().contains("PASS"));

        // 9. Empty / null output
        LinuxActivity.SelfCheckReport empty = LinuxActivity.evaluateSelfCheck(spec, "");
        assertFalse("empty fails", empty.passed);
        assertFalse("empty has no PASS", empty.formatBanner().contains("PASS"));
        LinuxActivity.SelfCheckReport nullOut = LinuxActivity.evaluateSelfCheck(spec, null);
        assertFalse("null fails", nullOut.passed);
        assertFalse("null has no PASS", nullOut.formatBanner().contains("PASS"));

        // 10. Invalid token rejected
        boolean rejectedToken = false;
        try {
            LinuxActivity.createSelfCheckSpec(2, 3, 4, "bad'token");
        } catch (IllegalArgumentException expected) {
            rejectedToken = true;
        }
        assertTrue("invalid token with quote rejected", rejectedToken);
    }

    private static void testStateMachineBusyCancelRetryLifecycle() {
        LinuxActivity.UiState st = new LinuxActivity.UiState();
        assertEquals("initial initState", LinuxActivity.InitState.INITIALIZING, st.getInitState());
        assertFalse("cannot run while initializing", st.canRunCommands());
        assertFalse("cannot stop while idle", st.canStop());
        assertFalse("cannot retry while initializing", st.canRetryInit());
        assertTrue("can open Miuin while initializing", st.canOpenMiuin());

        int gen1 = st.beginInit();
        assertEquals("first init generation is 1", Integer.valueOf(1), Integer.valueOf(gen1));
        assertEquals("duplicate beginInit blocked", Integer.valueOf(-1), Integer.valueOf(st.beginInit()));
        assertFalse("stale gen 0 ignored", st.onInitSuccess(0));
        assertFalse("cannot start task during init",
                st.tryStartTask(LinuxActivity.TaskKind.SELF_CHECK) > 0L);

        // Init fails -> Retry enabled
        assertTrue("init failure transitions to FAILED", st.onInitFailure(gen1));
        assertEquals("state is FAILED", LinuxActivity.InitState.FAILED, st.getInitState());
        assertTrue("can retry after failure", st.canRetryInit());
        assertFalse("cannot run after failure", st.canRunCommands());
        assertEquals("task rejected when failed", Long.valueOf(-1L),
                Long.valueOf(st.tryStartTask(LinuxActivity.TaskKind.MANUAL)));

        // Retry succeeds -> READY
        int gen2 = st.beginInit();
        assertEquals("second init generation is 2", Integer.valueOf(2), Integer.valueOf(gen2));
        assertFalse("stale gen1 success ignored", st.onInitSuccess(gen1));
        assertTrue("gen2 success transitions to READY", st.onInitSuccess(gen2));
        assertEquals("state is READY", LinuxActivity.InitState.READY, st.getInitState());
        assertTrue("can run when ready", st.canRunCommands());
        assertFalse("cannot retry when ready", st.canRetryInit());

        // Start long task -> Busy blocks concurrent tasks
        long t1 = st.tryStartTask(LinuxActivity.TaskKind.LONG_TASK);
        assertTrue("long task started", t1 > 0L);
        assertEquals("taskState RUNNING", LinuxActivity.TaskState.RUNNING, st.getTaskState());
        assertFalse("cannot run while busy", st.canRunCommands());
        assertTrue("can stop while running", st.canStop());
        assertEquals("concurrent manual task blocked", Long.valueOf(-1L),
                Long.valueOf(st.tryStartTask(LinuxActivity.TaskKind.MANUAL)));
        assertEquals("concurrent self-check blocked", Long.valueOf(-1L),
                Long.valueOf(st.tryStartTask(LinuxActivity.TaskKind.SELF_CHECK)));

        // Request cancel -> CANCELLING still blocks new tasks until runner settles
        assertTrue("requestCancel succeeds once", st.requestCancel());
        assertFalse("duplicate requestCancel ignored", st.requestCancel());
        assertEquals("taskState CANCELLING", LinuxActivity.TaskState.CANCELLING, st.getTaskState());
        assertFalse("cannot stop while already cancelling", st.canStop());
        assertFalse("cannot run while cancelling", st.canRunCommands());
        assertTrue("wasActiveTaskCancelled true", st.wasActiveTaskCancelled(t1));
        assertEquals("new task blocked during CANCELLING", Long.valueOf(-1L),
                Long.valueOf(st.tryStartTask(LinuxActivity.TaskKind.MANUAL)));

        // Wrong task ID ignored; matching task ID returns to IDLE
        assertFalse("wrong taskId finish ignored", st.finishTask(t1 + 99));
        assertTrue("matching taskId finishes cleanly", st.finishTask(t1));
        assertEquals("back to IDLE", LinuxActivity.TaskState.IDLE, st.getTaskState());
        assertTrue("can run again after cancel settled", st.canRunCommands());

        // Start another task and destroy activity -> lifecycle guards reject everything
        long t2 = st.tryStartTask(LinuxActivity.TaskKind.MANUAL);
        assertTrue("second task started", t2 > t1);
        st.markDestroyed();
        assertTrue("destroyed flag set", st.isDestroyed());
        assertFalse("cannot run after destroy", st.canRunCommands());
        assertFalse("cannot stop after destroy", st.canStop());
        assertFalse("cannot retry after destroy", st.canRetryInit());
        assertFalse("cannot open Miuin after destroy", st.canOpenMiuin());
        assertEquals("beginInit blocked after destroy", Integer.valueOf(-1), Integer.valueOf(st.beginInit()));
        assertEquals("tryStartTask blocked after destroy", Long.valueOf(-1L),
                Long.valueOf(st.tryStartTask(LinuxActivity.TaskKind.SELF_CHECK)));
    }

    private static void testCommandValidationAndOutputHelpers() {
        assertEquals("null command invalid", null, LinuxActivity.validateManualCommand(null));
        assertEquals("blank command invalid", null, LinuxActivity.validateManualCommand("   \t\n "));
        assertTrue("blank command error is Chinese",
                LinuxActivity.manualCommandError("  ").contains("请输入"));

        String huge = repeat("a", LinuxActivity.MAX_COMMAND_CHARS + 1);
        assertEquals("huge command invalid", null, LinuxActivity.validateManualCommand(huge));
        assertTrue("huge command error mentions limit",
                LinuxActivity.manualCommandError(huge).contains(String.valueOf(LinuxActivity.MAX_COMMAND_CHARS)));

        assertEquals("valid command trimmed", "ls -la /workspace",
                LinuxActivity.validateManualCommand("  ls -la /workspace  "));

        assertEquals("sanitizeOutput strips NUL and normalizes CRLF",
                "a\nb\nc", LinuxActivity.sanitizeOutput("a\r\n\0b\rc"));

        assertEquals("sanitizeSingleLine collapses control chars",
                "hello world", LinuxActivity.sanitizeSingleLine("  hello\r\n\tworld  ", 50));
        String truncLine = LinuxActivity.sanitizeSingleLine("1234567890abcdef", 10);
        assertTrue("sanitizeSingleLine truncates with ellipsis",
                truncLine.length() <= 10 && truncLine.endsWith("…"));

        String capped = LinuxActivity.capOutputBuffer("", repeat("line\n", 100), 120);
        assertTrue("capped output has Chinese header", capped.startsWith("[输出较长"));
        assertTrue("capped output bounded", capped.length() <= 140);

        assertTrue("cancelled failure message",
                LinuxActivity.formatFailureMessage(new IOException("interrupted"), true).contains("用户停止"));
        assertTrue("timeout failure message",
                LinuxActivity.formatFailureMessage(new IOException("Command timed out"), false).contains("超时"));
        assertTrue("generic failure message",
                LinuxActivity.formatFailureMessage(new IOException("spawn failed"), false).contains("spawn failed"));
    }
}
