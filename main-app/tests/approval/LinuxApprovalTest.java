package dev.miuin.app;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure JVM unit and concurrency-race test suite for {@link LinuxApprovalPolicy},
 * {@link LinuxApprovalController}, and {@link LinuxApprovalDialog#isTouchObscured(int, int)}.
 */
public final class LinuxApprovalTest {

    private static int passed = 0;

    private static void assertTrue(String name, boolean condition) {
        if (!condition) {
            throw new AssertionError("FAILED: " + name);
        }
        passed++;
    }

    private static void assertFalse(String name, boolean condition) {
        assertTrue(name, !condition);
    }

    private static void assertEquals(String name, Object expected, Object actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(
                    "FAILED: " + name + " expected=[" + expected + "] actual=[" + actual + "]");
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

    // -------------------------------------------------------------------------
    // 1. Validation Tests
    // -------------------------------------------------------------------------

    private static void testIdValidation() {
        assertTrue("valid simple linux id", LinuxApprovalPolicy.isValidLinuxId("linux-1"));
        assertTrue("valid bridge linux id", LinuxApprovalPolicy.isValidLinuxId("linux-1_a1b2c3d4e5f6"));
        assertTrue("valid max 64-char linux id",
                LinuxApprovalPolicy.isValidLinuxId("linux-" + repeat("a", 58)));

        assertFalse("reject null id", LinuxApprovalPolicy.isValidLinuxId(null));
        assertFalse("reject empty id", LinuxApprovalPolicy.isValidLinuxId(""));
        assertFalse("reject bare linux-", LinuxApprovalPolicy.isValidLinuxId("linux-"));
        assertFalse("reject underscore prefix", LinuxApprovalPolicy.isValidLinuxId("linux_1"));
        assertFalse("reject run prefix", LinuxApprovalPolicy.isValidLinuxId("run_1"));
        assertFalse("reject 65-char linux id",
                LinuxApprovalPolicy.isValidLinuxId("linux-" + repeat("a", 59)));
        assertFalse("reject space in id", LinuxApprovalPolicy.isValidLinuxId("linux-1 2"));
        assertFalse("reject quote in id", LinuxApprovalPolicy.isValidLinuxId("linux-1'"));
        assertFalse("reject newline in id", LinuxApprovalPolicy.isValidLinuxId("linux-1\n"));
        assertFalse("reject unicode in id", LinuxApprovalPolicy.isValidLinuxId("linux-中文"));
    }

    private static void testCommandValidation() {
        // Valid commands
        String[] validCommands = new String[] {
                "uname -m",
                "python3 -c \"print(6*7)\"",
                "sleep 30",
                "echo '你好，世界'",
                "ls -la /workspace && pwd",
                "  echo exact_spaces_preserved  ",
                repeat("a", 2048),
                repeat("中", 682), // 682 * 3 = 2046 <= 2048
                "echo \uD83D\uDE00" // valid surrogate pair (4-byte emoji)
        };
        for (int i = 0; i < validCommands.length; i++) {
            String cmd = validCommands[i];
            LinuxApprovalPolicy.ValidationResult r = LinuxApprovalPolicy.validateCommand(cmd);
            assertTrue("valid command #" + i, r.valid);
            assertEquals("exact unmodified command #" + i, cmd, r.command);
            assertEquals("utf8 byte count #" + i,
                    cmd.getBytes(StandardCharsets.UTF_8).length, r.utf8Bytes);
        }

        // Empty / whitespace-only
        String[] emptyCommands = new String[] {
                null, "", " ", "   ", "\u00A0", "\u3000"
        };
        for (int i = 0; i < emptyCommands.length; i++) {
            LinuxApprovalPolicy.ValidationResult r = LinuxApprovalPolicy.validateCommand(emptyCommands[i]);
            assertFalse("reject empty #" + i, r.valid);
        }

        // Size limit (> 2048 UTF-8 bytes)
        assertFalse("reject 2049 ASCII bytes",
                LinuxApprovalPolicy.validateCommand(repeat("a", 2049)).valid);
        assertFalse("reject 2049 CJK bytes (683*3)",
                LinuxApprovalPolicy.validateCommand(repeat("中", 683)).valid);
        assertFalse("reject 2052 emoji bytes (513*4)",
                LinuxApprovalPolicy.validateCommand(repeat("\uD83D\uDE00", 513)).valid);

        // Control characters including newline, CR, TAB, NUL, ESC, DEL, C1, U+2028/U+2029
        String[] controlCommands = new String[] {
                "echo a\necho b",
                "echo a\recho b",
                "echo a\r\necho b",
                "echo\thi",
                "echo\0hi",
                "echo \u001B[31mred",
                "echo \u007Fdel",
                "echo \u0085nel",
                "echo \u009Bcsi",
                "echo \u2028line",
                "echo \u2029para",
                "echo \u0007bell"
        };
        for (int i = 0; i < controlCommands.length; i++) {
            LinuxApprovalPolicy.ValidationResult r =
                    LinuxApprovalPolicy.validateCommand(controlCommands[i]);
            assertFalse("reject control char #" + i, r.valid);
            assertFalse("error must not echo command #" + i,
                    r.errorMessage.contains("echo"));
        }

        // Bidi overrides/isolates/marks & zero-width/invisible/format/tag chars
        String[] bidiAndZeroWidth = new String[] {
                "echo \u061Calm",
                "echo \u200Elrm",
                "echo \u200Frlm",
                "echo \u202Alre",
                "echo \u202Brle",
                "echo \u202Cpdf",
                "echo \u202Dlro",
                "echo \u202Erlo",
                "echo \u2066lri",
                "echo \u2067rli",
                "echo \u2068fsi",
                "echo \u2069pdi",
                "echo \u00ADshy",
                "echo \u034Fcgj",
                "echo \u180Emvs",
                "echo \u200Bzwsp",
                "echo \u200Czwnj",
                "echo \u200Dzwj",
                "echo \u2060wj",
                "echo \u2061inv",
                "echo \u206Adep",
                "echo \uFEFFbom",
                "echo \uFFF9iaa",
                "echo " + new String(Character.toChars(0xE0001)) + "tag"
        };
        for (int i = 0; i < bidiAndZeroWidth.length; i++) {
            LinuxApprovalPolicy.ValidationResult r =
                    LinuxApprovalPolicy.validateCommand(bidiAndZeroWidth[i]);
            assertFalse("reject bidi/zw #" + i, r.valid);
            assertFalse("bidi error must not echo command #" + i,
                    r.errorMessage.contains("echo"));
        }

        // Unpaired UTF-16 surrogates
        assertFalse("reject lone high surrogate",
                LinuxApprovalPolicy.validateCommand("echo \uD800").valid);
        assertFalse("reject lone low surrogate",
                LinuxApprovalPolicy.validateCommand("echo \uDC00").valid);
    }

    // -------------------------------------------------------------------------
    // 2. Output Tail-Capping & Error Sanitization Tests
    // -------------------------------------------------------------------------

    private static void testOutputTailCapping() {
        String shortOut = "aarch64\n[exit code: 0]";
        assertEquals("short output unchanged", shortOut,
                LinuxApprovalPolicy.capOutputUtf8PreserveTail(shortOut, 8192));

        String exact8k = repeat("x", 8192 - 15) + "\n[exit code: 0]";
        assertEquals("exact 8192 bytes unchanged", exact8k,
                LinuxApprovalPolicy.capOutputUtf8PreserveTail(exact8k, 8192));

        // Large ASCII output -> keep tail + exit code
        String largeAscii = "HEAD_MARKER_" + repeat("A", 12000) + "TAIL_MARKER_OK\n[exit code: 127]";
        String cappedAscii = LinuxApprovalPolicy.capOutputUtf8PreserveTail(largeAscii, 8192);
        assertTrue("capped ASCII <= 8192 bytes",
                cappedAscii.getBytes(StandardCharsets.UTF_8).length <= 8192);
        assertTrue("capped ASCII starts with notice",
                cappedAscii.startsWith(LinuxApprovalPolicy.OUTPUT_TRUNCATED_PREFIX));
        assertTrue("capped ASCII preserves tail & exit code",
                cappedAscii.endsWith("TAIL_MARKER_OK\n[exit code: 127]"));
        assertFalse("capped ASCII dropped head", cappedAscii.contains("HEAD_MARKER_"));

        // Large CJK output -> no broken UTF-8 multibyte chars
        String largeCjk = repeat("中", 3500) + "末尾验证\n[exit code: 2]";
        String cappedCjk = LinuxApprovalPolicy.capOutputUtf8PreserveTail(largeCjk, 8192);
        byte[] cjkBytes = cappedCjk.getBytes(StandardCharsets.UTF_8);
        assertTrue("capped CJK <= 8192 bytes", cjkBytes.length <= 8192);
        assertTrue("capped CJK preserves tail", cappedCjk.endsWith("末尾验证\n[exit code: 2]"));
        assertEquals("capped CJK round-trips cleanly", cappedCjk,
                new String(cjkBytes, StandardCharsets.UTF_8));

        // Large 4-byte emoji output -> no orphaned surrogate at boundary
        String largeEmoji = repeat("\uD83D\uDE00", 2500) + "\n[exit code: 0]";
        String cappedEmoji = LinuxApprovalPolicy.capOutputUtf8PreserveTail(largeEmoji, 8192);
        assertTrue("capped emoji <= 8192 bytes",
                cappedEmoji.getBytes(StandardCharsets.UTF_8).length <= 8192);
        assertTrue("capped emoji preserves exit code", cappedEmoji.endsWith("\n[exit code: 0]"));
        for (int i = 0; i < cappedEmoji.length(); i++) {
            char c = cappedEmoji.charAt(i);
            if (Character.isHighSurrogate(c)) {
                assertTrue("high surrogate paired",
                        i + 1 < cappedEmoji.length() && Character.isLowSurrogate(cappedEmoji.charAt(i + 1)));
                i++;
            } else {
                assertFalse("no stray low surrogate", Character.isLowSurrogate(c));
            }
        }

        // Tiny limit smaller than notice prefix
        String tiny = LinuxApprovalPolicy.capOutputUtf8PreserveTail("abcdef[exit code: 0]", 14);
        assertEquals("tiny cap preserves tail only", "[exit code: 0]", tiny);
    }

    private static void testErrorMappingSanitization() {
        String timeout = LinuxApprovalPolicy.mapExecutionError(
                new IOException("Command timed out after 60s"), false);
        assertTrue("timeout message in Chinese", timeout.contains("超时") && timeout.contains("60"));

        String cancel = LinuxApprovalPolicy.mapExecutionError(
                new IOException("Command cancelled"), false);
        assertTrue("cancel message contains 取消", cancel.contains("取消"));

        String leaky = LinuxApprovalPolicy.mapExecutionError(
                new IOException("Failed in /data/user/0/secret_cmd_xyz"), false);
        assertFalse("never leak path or secret", leaky.contains("/data/user") || leaky.contains("secret_cmd_xyz"));

        String installErr = LinuxApprovalPolicy.mapInstallError(
                new IOException("APK file not found: /data/app/secret.apk"), false);
        assertFalse("install error never leaks apk path", installErr.contains("/data/app"));

        // Verify callback script generation for linux-* IDs with hostile output characters
        String hostileOutputJson = "{\"ok\":true,\"value\":\"</script>\\u2028\\u2029\\n[exit code: 0]\"}";
        String script = MainActivity.buildCallbackScript("linux-1_aabbcc", hostileOutputJson);
        assertTrue("callback script generated for linux- id", script != null);
        assertTrue("callback calls onMiuinResult with linux- id",
                script.contains("window.onMiuinResult(\"linux-1_aabbcc\",JSON.parse("));
        assertFalse("callback has no raw script close tag", script.contains("</script>"));
    }

    private static void testOverlayTouchHelper() {
        assertFalse("clear flags API 26", LinuxApprovalDialog.isTouchObscured(0, 26));
        assertFalse("clear flags API 35", LinuxApprovalDialog.isTouchObscured(0, 35));
        assertTrue("full obscured API 26", LinuxApprovalDialog.isTouchObscured(0x1, 26));
        assertTrue("full obscured API 35", LinuxApprovalDialog.isTouchObscured(0x1, 35));
        assertFalse("partial obscured ignored below API 29", LinuxApprovalDialog.isTouchObscured(0x2, 28));
        assertTrue("partial obscured blocked API 29", LinuxApprovalDialog.isTouchObscured(0x2, 29));
        assertTrue("partial obscured blocked API 35", LinuxApprovalDialog.isTouchObscured(0x2, 35));
        assertTrue("both flags blocked API 35", LinuxApprovalDialog.isTouchObscured(0x3, 35));
    }

    // -------------------------------------------------------------------------
    // 3. Test Harness for LinuxApprovalController
    // -------------------------------------------------------------------------

    private static final class DeliveredCallback {
        final String id;
        final boolean ok;
        final String valueOrError;

        DeliveredCallback(String id, boolean ok, String valueOrError) {
            this.id = id;
            this.ok = ok;
            this.valueOrError = valueOrError;
        }
    }

    private static final class FakeDialog implements LinuxApprovalController.DialogHandle {
        final String command;
        final int utf8Bytes;
        final Runnable onApprove;
        final Runnable onReject;
        final Runnable onCancel;
        int dismissCount = 0;

        FakeDialog(String command, int utf8Bytes, Runnable onApprove, Runnable onReject, Runnable onCancel) {
            this.command = command;
            this.utf8Bytes = utf8Bytes;
            this.onApprove = onApprove;
            this.onReject = onReject;
            this.onCancel = onCancel;
        }

        @Override
        public void dismiss() {
            dismissCount++;
        }
    }

    private static final class FakeHost implements LinuxApprovalController.HostBridge {
        boolean foregroundNew = true;
        boolean foregroundActive = true;
        boolean failShowDialog = false;
        boolean throwOnShowDialog = false;
        boolean syncBackground = true;
        ExecutorService asyncExecutor = null;

        final List<FakeDialog> dialogs = new ArrayList<FakeDialog>();
        final List<DeliveredCallback> callbacks = new ArrayList<DeliveredCallback>();
        final LinkedBlockingQueue<Runnable> mainQueue = new LinkedBlockingQueue<Runnable>();
        boolean immediateMainPost = true;

        @Override
        public boolean isForegroundForNewApproval() {
            return foregroundNew;
        }

        @Override
        public boolean isForegroundForActiveDialog() {
            return foregroundActive;
        }

        @Override
        public LinuxApprovalController.DialogHandle showApprovalDialog(
                String exactCommand,
                int utf8Bytes,
                Runnable onApprove,
                Runnable onReject,
                Runnable onCancel
        ) {
            if (throwOnShowDialog) {
                throw new RuntimeException("WindowManager BadTokenException");
            }
            if (failShowDialog) {
                return null;
            }
            FakeDialog d = new FakeDialog(exactCommand, utf8Bytes, onApprove, onReject, onCancel);
            dialogs.add(d);
            return d;
        }

        @Override
        public void deliverSuccess(String id, String output) {
            synchronized (callbacks) {
                callbacks.add(new DeliveredCallback(id, true, output));
            }
        }

        @Override
        public void deliverError(String id, String errorMessage) {
            synchronized (callbacks) {
                callbacks.add(new DeliveredCallback(id, false, errorMessage));
            }
        }

        @Override
        public void postToMain(Runnable task) {
            if (immediateMainPost) {
                task.run();
            } else {
                mainQueue.offer(task);
            }
        }

        @Override
        public void executeBackground(Runnable task) {
            if (syncBackground) {
                task.run();
            } else {
                asyncExecutor.execute(task);
            }
        }

        void drainMainQueue() {
            Runnable r;
            while ((r = mainQueue.poll()) != null) {
                r.run();
            }
        }

        FakeDialog lastDialog() {
            return dialogs.get(dialogs.size() - 1);
        }

        DeliveredCallback lastCallback() {
            synchronized (callbacks) {
                return callbacks.get(callbacks.size() - 1);
            }
        }

        int callbackCount() {
            synchronized (callbacks) {
                return callbacks.size();
            }
        }
    }

    private static final class FakeBackend implements LinuxApprovalController.LinuxBackend {
        final AtomicInteger ensureCalls = new AtomicInteger(0);
        final AtomicInteger runCalls = new AtomicInteger(0);
        final AtomicInteger cancelCalls = new AtomicInteger(0);
        volatile String lastCommand = null;
        volatile int lastTimeout = -1;
        volatile String nextOutput = "aarch64\n[exit code: 0]";
        volatile IOException ensureError = null;
        volatile IOException runError = null;

        @Override
        public void ensureEnvironment() throws IOException {
            ensureCalls.incrementAndGet();
            if (ensureError != null) {
                throw ensureError;
            }
        }

        @Override
        public String runCommand(String command, int timeoutSeconds) throws IOException {
            runCalls.incrementAndGet();
            lastCommand = command;
            lastTimeout = timeoutSeconds;
            if (runError != null) {
                throw runError;
            }
            return nextOutput;
        }

        @Override
        public void cancelActiveCommand() {
            cancelCalls.incrementAndGet();
        }
    }

    // -------------------------------------------------------------------------
    // 4. Approval State Machine & Lifecycle Tests
    // -------------------------------------------------------------------------

    private static void testHappyPathAndNoAutoApprove() {
        FakeHost host = new FakeHost();
        FakeBackend backend = new FakeBackend();
        LinuxApprovalController ctrl = new LinuxApprovalController(host, backend);

        ctrl.submitRequest("linux-1", "python3 -c \"print(6*7)\"");
        assertEquals("awaiting approval", LinuxApprovalController.State.AWAITING_APPROVAL, ctrl.getState());
        assertEquals("one dialog opened", 1, host.dialogs.size());
        assertEquals("dialog shows exact command", "python3 -c \"print(6*7)\"", host.lastDialog().command);
        assertEquals("backend not called before approval", 0, backend.runCalls.get());

        // Approve
        backend.nextOutput = "42\n[exit code: 0]";
        FakeDialog d1 = host.lastDialog();
        d1.onApprove.run();
        // Simulate trailing Android onDismiss after approve: must be ignored
        d1.onCancel.run();
        // Simulate accidental double-tap on approve: must be ignored
        d1.onApprove.run();

        assertEquals("returns to IDLE", LinuxApprovalController.State.IDLE, ctrl.getState());
        assertEquals("dialog dismissed once", 1, d1.dismissCount);
        assertEquals("ensure called once", 1, backend.ensureCalls.get());
        assertEquals("run called strictly once", 1, backend.runCalls.get());
        assertEquals("60s timeout enforced", 60, backend.lastTimeout);
        assertEquals("exact command executed", "python3 -c \"print(6*7)\"", backend.lastCommand);
        assertEquals("exactly one callback", 1, host.callbackCount());
        assertTrue("callback ok", host.lastCallback().ok);
        assertEquals("callback output", "42\n[exit code: 0]", host.lastCallback().valueOrError);

        // Same command again with new ID MUST still prompt (no auto-approve!)
        ctrl.submitRequest("linux-2", "python3 -c \"print(6*7)\"");
        assertEquals("second invocation prompts again", 2, host.dialogs.size());
        assertEquals("still awaiting approval", LinuxApprovalController.State.AWAITING_APPROVAL, ctrl.getState());
        assertEquals("run not yet called for linux-2", 1, backend.runCalls.get());

        // Non-zero exit code returns ok=true with [exit code: 1] and NO retry
        backend.nextOutput = "error msg\n[exit code: 1]";
        host.lastDialog().onApprove.run();
        assertEquals("no retry on nonzero exit", 2, backend.runCalls.get());
        assertTrue("nonzero exit still ok=true value", host.lastCallback().ok);
        assertEquals("nonzero exit value preserved", "error msg\n[exit code: 1]",
                host.lastCallback().valueOrError);
    }

    private static void testRejectAndBackCancelAndDialogFailure() {
        FakeHost host = new FakeHost();
        FakeBackend backend = new FakeBackend();
        LinuxApprovalController ctrl = new LinuxApprovalController(host, backend);

        // User clicks 拒绝
        ctrl.submitRequest("linux-r1", "uname -m");
        FakeDialog d1 = host.lastDialog();
        d1.onReject.run();
        d1.onCancel.run(); // trailing dismiss must be ignored
        assertEquals("idle after reject", LinuxApprovalController.State.IDLE, ctrl.getState());
        assertEquals("backend never ran on reject", 0, backend.runCalls.get());
        assertEquals("one callback on reject", 1, host.callbackCount());
        assertFalse("reject ok=false", host.lastCallback().ok);
        assertTrue("reject mentions 拒绝", host.lastCallback().valueOrError.contains("拒绝"));

        // User presses Back / dismiss
        ctrl.submitRequest("linux-r2", "uname -m");
        host.lastDialog().onCancel.run();
        assertEquals("idle after back cancel", LinuxApprovalController.State.IDLE, ctrl.getState());
        assertEquals("backend never ran on cancel", 0, backend.runCalls.get());
        assertEquals("two callbacks total", 2, host.callbackCount());
        assertFalse("cancel ok=false", host.lastCallback().ok);
        assertTrue("cancel mentions 取消", host.lastCallback().valueOrError.contains("取消"));

        // Dialog show returns null -> fail closed
        host.failShowDialog = true;
        ctrl.submitRequest("linux-r3", "uname -m");
        assertEquals("idle on dialog null", LinuxApprovalController.State.IDLE, ctrl.getState());
        assertEquals("backend never ran on dialog null", 0, backend.runCalls.get());
        assertFalse("dialog null ok=false", host.lastCallback().ok);
        host.failShowDialog = false;

        // Dialog show throws -> fail closed
        host.throwOnShowDialog = true;
        ctrl.submitRequest("linux-r4", "uname -m");
        assertEquals("idle on dialog throw", LinuxApprovalController.State.IDLE, ctrl.getState());
        assertEquals("backend never ran on dialog throw", 0, backend.runCalls.get());
        assertFalse("dialog throw ok=false", host.lastCallback().ok);
    }

    private static void testStrictForegroundAndSingleFlightAndIdGuards() {
        FakeHost host = new FakeHost();
        FakeBackend backend = new FakeBackend();
        LinuxApprovalController ctrl = new LinuxApprovalController(host, backend);

        // Invalid general ID -> silent drop (0 callbacks)
        ctrl.submitRequest("bad id!", "uname -m");
        assertEquals("invalid general id silent drop", 0, host.callbackCount());

        // Non-linux prefix valid ID -> error callback, no dialog
        ctrl.submitRequest("run_99", "uname -m");
        assertEquals("non-linux id rejected", 1, host.callbackCount());
        assertFalse("non-linux id ok=false", host.lastCallback().ok);
        assertEquals("no dialog for non-linux id", 0, host.dialogs.size());

        // Background / unfocused -> fail closed, no dialog
        host.foregroundNew = false;
        ctrl.submitRequest("linux-bg1", "uname -m");
        assertEquals("bg rejected", 2, host.callbackCount());
        assertFalse("bg ok=false", host.lastCallback().ok);
        assertEquals("no dialog when background", 0, host.dialogs.size());
        host.foregroundNew = true;

        // Open approval for linux-s1
        ctrl.submitRequest("linux-s1", "uname -m");
        assertEquals("dialog open for linux-s1", 1, host.dialogs.size());
        FakeDialog d1 = host.lastDialog();

        // Duplicate active ID submit -> ignored silently without affecting linux-s1
        ctrl.submitRequest("linux-s1", "rm -rf /");
        assertEquals("dup active id does not emit callback", 2, host.callbackCount());
        assertEquals("active dialog unchanged", "uname -m", d1.command);

        // Concurrent second request with different ID -> rejected (single-flight)
        ctrl.submitRequest("linux-s2", "pwd");
        assertEquals("concurrent id rejected", 3, host.callbackCount());
        assertEquals("concurrent id error matches linux-s2", "linux-s2", host.lastCallback().id);
        assertFalse("concurrent ok=false", host.lastCallback().ok);
        assertEquals("still only 1 dialog", 1, host.dialogs.size());

        // Cancel with wrong ID -> ignored
        ctrl.cancelById("linux-other");
        assertEquals("wrong cancel id ignored", LinuxApprovalController.State.AWAITING_APPROVAL, ctrl.getState());

        // Backgrounded right before user clicks approve -> fail closed!
        host.foregroundActive = false;
        d1.onApprove.run();
        assertEquals("idle after bg approve fail-closed", LinuxApprovalController.State.IDLE, ctrl.getState());
        assertEquals("backend never ran when bg on approve", 0, backend.runCalls.get());
        assertEquals("callback for linux-s1", "linux-s1", host.lastCallback().id);
        assertFalse("bg approve ok=false", host.lastCallback().ok);
        assertTrue("bg approve mentions 取消", host.lastCallback().valueOrError.contains("取消"));
        host.foregroundActive = true;

        // Replay of previously settled ID linux-s1 in same epoch -> rejected!
        ctrl.submitRequest("linux-s1", "uname -m");
        assertFalse("replayed id rejected", host.lastCallback().ok);
        assertTrue("replay mentions 重复", host.lastCallback().valueOrError.contains("重复"));

        // After page navigation, epoch advances and linux-s1 is accepted again
        ctrl.onPageNavigationOrReset();
        ctrl.submitRequest("linux-s1", "uname -m");
        assertEquals("reused id ok in new epoch", LinuxApprovalController.State.AWAITING_APPROVAL, ctrl.getState());

        // Pause while awaiting approval cancels dialog
        ctrl.onActivityPaused();
        assertEquals("pause cancels approval", LinuxApprovalController.State.IDLE, ctrl.getState());
        assertEquals("pause dismissed dialog", 1, host.lastDialog().dismissCount);
        assertFalse("pause callback ok=false", host.lastCallback().ok);
        assertTrue("pause callback mentions 取消", host.lastCallback().valueOrError.contains("取消"));

        // Stale callbacks from old dialog token cannot affect new request
        FakeDialog staleDialog = host.lastDialog();
        ctrl.submitRequest("linux-s3", "pwd");
        staleDialog.onApprove.run();
        staleDialog.onReject.run();
        staleDialog.onCancel.run();
        assertEquals("stale dialog callbacks ignored", LinuxApprovalController.State.AWAITING_APPROVAL, ctrl.getState());
        assertEquals("backend not called by stale approve", 0, backend.runCalls.get());

        // Cancel by matching ID while awaiting approval
        ctrl.cancelById("linux-s3");
        assertEquals("cancelById cancels approval", LinuxApprovalController.State.IDLE, ctrl.getState());
        assertEquals("cancelById callback id", "linux-s3", host.lastCallback().id);
        assertTrue("cancelById callback mentions 取消", host.lastCallback().valueOrError.contains("取消"));
    }

    private static void testNoRetryOnInstallOrRunErrors() {
        FakeHost host = new FakeHost();
        FakeBackend backend = new FakeBackend();
        LinuxApprovalController ctrl = new LinuxApprovalController(host, backend);

        // Install error -> no retry, run never called
        backend.ensureError = new IOException("APK missing rootfs");
        ctrl.submitRequest("linux-e1", "uname -m");
        host.lastDialog().onApprove.run();
        assertEquals("ensure called once", 1, backend.ensureCalls.get());
        assertEquals("run not called when ensure fails", 0, backend.runCalls.get());
        assertFalse("install err ok=false", host.lastCallback().ok);
        assertTrue("install err Chinese", host.lastCallback().valueOrError.contains("初始化失败"));
        backend.ensureError = null;

        // Run timeout error -> no retry
        backend.runError = new IOException("Command timed out after 60s");
        ctrl.submitRequest("linux-e2", "sleep 99");
        host.lastDialog().onApprove.run();
        assertEquals("run called once on timeout (no retry)", 1, backend.runCalls.get());
        assertFalse("timeout ok=false", host.lastCallback().ok);
        assertTrue("timeout Chinese", host.lastCallback().valueOrError.contains("超时"));
        backend.runError = null;

        // Large output capped at 8 KiB preserving tail
        backend.nextOutput = repeat("Z", 20000) + "END_TAIL\n[exit code: 0]";
        ctrl.submitRequest("linux-e3", "yes | head -n 1000");
        host.lastDialog().onApprove.run();
        assertTrue("large output ok=true", host.lastCallback().ok);
        assertTrue("large output capped <= 8KiB",
                host.lastCallback().valueOrError.getBytes(StandardCharsets.UTF_8).length <= 8192);
        assertTrue("large output keeps tail", host.lastCallback().valueOrError.endsWith("END_TAIL\n[exit code: 0]"));
    }

    // -------------------------------------------------------------------------
    // 5. Async Cancellation, Pause, Navigation, Destroy & Concurrency Races
    // -------------------------------------------------------------------------

    private static void testCancelDuringPrepareSkipsCommandExecution() throws Exception {
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            FakeHost host = new FakeHost();
            host.syncBackground = false;
            host.immediateMainPost = false;
            host.asyncExecutor = exec;

            final CountDownLatch ensureEntered = new CountDownLatch(1);
            final CountDownLatch allowEnsureReturn = new CountDownLatch(1);
            final AtomicInteger runCalls = new AtomicInteger(0);
            final AtomicInteger cancelCalls = new AtomicInteger(0);

            LinuxApprovalController.LinuxBackend backend = new LinuxApprovalController.LinuxBackend() {
                @Override
                public void ensureEnvironment() throws IOException {
                    ensureEntered.countDown();
                    try {
                        allowEnsureReturn.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }

                @Override
                public String runCommand(String command, int timeoutSeconds) {
                    runCalls.incrementAndGet();
                    return "[exit code: 0]";
                }

                @Override
                public void cancelActiveCommand() {
                    cancelCalls.incrementAndGet();
                }
            };

            LinuxApprovalController ctrl = new LinuxApprovalController(host, backend);
            ctrl.submitRequest("linux-prep1", "uname -m");
            host.lastDialog().onApprove.run();

            assertTrue("worker entered ensureEnvironment", ensureEntered.await(5, TimeUnit.SECONDS));
            assertEquals("state is PREPARING", LinuxApprovalController.State.PREPARING, ctrl.getState());

            // Pause while preparing!
            ctrl.onActivityPaused();
            assertEquals("state is CANCELLING while worker unwinds",
                    LinuxApprovalController.State.CANCELLING, ctrl.getState());
            assertEquals("cancel callback delivered once immediately", 1, host.callbackCount());
            assertFalse("cancel callback ok=false", host.lastCallback().ok);

            // While CANCELLING, new request must be rejected (single-flight protection)
            ctrl.submitRequest("linux-prep2", "pwd");
            assertEquals("blocked while cancelling", 2, host.callbackCount());
            assertFalse("blocked ok=false", host.lastCallback().ok);
            assertTrue("blocked mentions 停止", host.lastCallback().valueOrError.contains("停止"));

            // Let ensure finish -> command MUST NOT run, controller returns to IDLE
            allowEnsureReturn.countDown();
            Runnable finishTask = host.mainQueue.poll(5, TimeUnit.SECONDS);
            assertTrue("worker posted finish task", finishTask != null);
            finishTask.run();
            host.drainMainQueue();

            assertEquals("command skipped after cancel during prepare", 0, runCalls.get());
            assertEquals("back to IDLE after unwind", LinuxApprovalController.State.IDLE, ctrl.getState());
            assertEquals("no duplicate callback for linux-prep1", 2, host.callbackCount());
        } finally {
            exec.shutdownNow();
        }
    }

    private static void testRunningCancelNavigationAndDestroyRaces() throws Exception {
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            // Case A: Cancel during RUNNING + verify late completion does not duplicate callback
            {
                FakeHost host = new FakeHost();
                host.syncBackground = false;
                host.immediateMainPost = false;
                host.asyncExecutor = exec;

                final CountDownLatch runStarted = new CountDownLatch(1);
                final CountDownLatch releaseRun = new CountDownLatch(1);
                final AtomicInteger cancelCalls = new AtomicInteger(0);

                LinuxApprovalController.LinuxBackend backend = new LinuxApprovalController.LinuxBackend() {
                    @Override
                    public void ensureEnvironment() {
                    }

                    @Override
                    public String runCommand(String command, int timeoutSeconds) throws IOException {
                        runStarted.countDown();
                        try {
                            releaseRun.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return "late output\n[exit code: 0]";
                    }

                    @Override
                    public void cancelActiveCommand() {
                        cancelCalls.incrementAndGet();
                        releaseRun.countDown();
                    }
                };

                LinuxApprovalController ctrl = new LinuxApprovalController(host, backend);
                ctrl.submitRequest("linux-run1", "sleep 30");
                host.lastDialog().onApprove.run();

                assertTrue("run started", runStarted.await(5, TimeUnit.SECONDS));
                // Pump PREPARING -> RUNNING transition
                Runnable toRunning = host.mainQueue.poll(5, TimeUnit.SECONDS);
                if (toRunning != null) {
                    toRunning.run();
                }
                assertEquals("state RUNNING", LinuxApprovalController.State.RUNNING, ctrl.getState());

                ctrl.cancelById("linux-run1");
                assertEquals("backend cancel invoked", 1, cancelCalls.get());
                assertEquals("cancel callback delivered once", 1, host.callbackCount());
                assertFalse("cancel ok=false", host.lastCallback().ok);

                // Wait for worker completion task
                Runnable done = host.mainQueue.poll(5, TimeUnit.SECONDS);
                assertTrue("worker done posted", done != null);
                done.run();
                host.drainMainQueue();

                assertEquals("no duplicate callback after late completion", 1, host.callbackCount());
                assertEquals("back to IDLE", LinuxApprovalController.State.IDLE, ctrl.getState());
            }

            // Case B: Navigation during RUNNING drops ALL callbacks for old page
            {
                FakeHost host = new FakeHost();
                host.syncBackground = false;
                host.immediateMainPost = false;
                host.asyncExecutor = exec;

                final CountDownLatch runStarted = new CountDownLatch(1);
                final CountDownLatch releaseRun = new CountDownLatch(1);

                LinuxApprovalController.LinuxBackend backend = new LinuxApprovalController.LinuxBackend() {
                    @Override
                    public void ensureEnvironment() {
                    }

                    @Override
                    public String runCommand(String command, int timeoutSeconds) {
                        runStarted.countDown();
                        try {
                            releaseRun.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return "stale page output\n[exit code: 0]";
                    }

                    @Override
                    public void cancelActiveCommand() {
                        releaseRun.countDown();
                    }
                };

                LinuxApprovalController ctrl = new LinuxApprovalController(host, backend);
                ctrl.submitRequest("linux-nav1", "sleep 30");
                host.lastDialog().onApprove.run();
                assertTrue("nav run started", runStarted.await(5, TimeUnit.SECONDS));

                ctrl.onPageNavigationOrReset();
                assertEquals("no callback delivered on navigation", 0, host.callbackCount());

                // Drain worker completion tasks
                long deadline = System.currentTimeMillis() + 5000L;
                while (ctrl.getState() != LinuxApprovalController.State.IDLE
                        && System.currentTimeMillis() < deadline) {
                    Runnable r = host.mainQueue.poll(100, TimeUnit.MILLISECONDS);
                    if (r != null) {
                        r.run();
                    }
                }
                host.drainMainQueue();

                assertEquals("idle after nav unwind", LinuxApprovalController.State.IDLE, ctrl.getState());
                assertEquals("stale callback completely suppressed after nav", 0, host.callbackCount());
            }

            // Case C: Destroy during RUNNING suppresses callbacks and permanently blocks new requests
            {
                FakeHost host = new FakeHost();
                host.syncBackground = false;
                host.immediateMainPost = false;
                host.asyncExecutor = exec;

                final CountDownLatch runStarted = new CountDownLatch(1);
                final CountDownLatch releaseRun = new CountDownLatch(1);
                final AtomicBoolean cancelled = new AtomicBoolean(false);

                LinuxApprovalController.LinuxBackend backend = new LinuxApprovalController.LinuxBackend() {
                    @Override
                    public void ensureEnvironment() {
                    }

                    @Override
                    public String runCommand(String command, int timeoutSeconds) {
                        runStarted.countDown();
                        try {
                            releaseRun.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return "destroyed output\n[exit code: 0]";
                    }

                    @Override
                    public void cancelActiveCommand() {
                        cancelled.set(true);
                        releaseRun.countDown();
                    }
                };

                LinuxApprovalController ctrl = new LinuxApprovalController(host, backend);
                ctrl.submitRequest("linux-dest1", "sleep 30");
                host.lastDialog().onApprove.run();
                assertTrue("destroy run started", runStarted.await(5, TimeUnit.SECONDS));

                ctrl.onActivityDestroyed();
                assertTrue("backend cancel invoked on destroy", cancelled.get());
                assertEquals("no callback after destroy", 0, host.callbackCount());

                // Drain any posted completion tasks
                Thread.sleep(50L);
                host.drainMainQueue();
                assertEquals("still zero callbacks after worker exits post-destroy", 0, host.callbackCount());

                // Future requests ignored permanently
                ctrl.submitRequest("linux-dest2", "uname -m");
                assertEquals("no dialogs after destroy", 1, host.dialogs.size());
                assertEquals("no callbacks after destroy submit", 0, host.callbackCount());
            }
        } finally {
            exec.shutdownNow();
        }
    }

    private static void testMultiThreadedRaceStress() throws Exception {
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            for (int iter = 0; iter < 40; iter++) {
                final int mode = iter % 4; // 0=normal, 1=cancelById, 2=pause, 3=navigation
                FakeHost host = new FakeHost();
                host.syncBackground = false;
                host.immediateMainPost = false;
                host.asyncExecutor = exec;

                final AtomicBoolean backendCancelled = new AtomicBoolean(false);
                final int sleepMs = (iter % 3) + 1;

                LinuxApprovalController.LinuxBackend backend = new LinuxApprovalController.LinuxBackend() {
                    @Override
                    public void ensureEnvironment() {
                    }

                    @Override
                    public String runCommand(String command, int timeoutSeconds) throws IOException {
                        try {
                            Thread.sleep(sleepMs);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IOException("Command cancelled");
                        }
                        if (backendCancelled.get()) {
                            throw new IOException("Command cancelled");
                        }
                        return "iter=" + command + "\n[exit code: 0]";
                    }

                    @Override
                    public void cancelActiveCommand() {
                        backendCancelled.set(true);
                    }
                };

                LinuxApprovalController ctrl = new LinuxApprovalController(host, backend);
                String id = "linux-race-" + iter;
                ctrl.submitRequest(id, "echo " + iter);
                host.lastDialog().onApprove.run();

                if (mode == 1) {
                    Thread.sleep(1L);
                    ctrl.cancelById(id);
                } else if (mode == 2) {
                    Thread.sleep(1L);
                    ctrl.onActivityPaused();
                } else if (mode == 3) {
                    Thread.sleep(1L);
                    ctrl.onPageNavigationOrReset();
                }

                long deadline = System.currentTimeMillis() + 5000L;
                while (ctrl.getState() != LinuxApprovalController.State.IDLE
                        && System.currentTimeMillis() < deadline) {
                    Runnable r = host.mainQueue.poll(50, TimeUnit.MILLISECONDS);
                    if (r != null) {
                        r.run();
                    }
                }
                host.drainMainQueue();

                assertEquals("stress iter " + iter + " returns to IDLE",
                        LinuxApprovalController.State.IDLE, ctrl.getState());
                if (mode == 3) {
                    assertEquals("stress nav iter " + iter + " has 0 callbacks", 0, host.callbackCount());
                } else {
                    assertEquals("stress iter " + iter + " has strictly 1 callback", 1, host.callbackCount());
                    assertEquals("stress iter " + iter + " callback matches id", id, host.lastCallback().id);
                }
            }
        } finally {
            exec.shutdownNow();
        }
    }

    public static void main(String[] args) throws Exception {
        testIdValidation();
        testCommandValidation();
        testOutputTailCapping();
        testErrorMappingSanitization();
        testOverlayTouchHelper();
        testHappyPathAndNoAutoApprove();
        testRejectAndBackCancelAndDialogFailure();
        testStrictForegroundAndSingleFlightAndIdGuards();
        testNoRetryOnInstallOrRunErrors();
        testCancelDuringPrepareSkipsCommandExecution();
        testRunningCancelNavigationAndDestroyRaces();
        testMultiThreadedRaceStress();

        System.out.println("LinuxApprovalTest PASSED: " + passed + " assertions.");
    }
}
