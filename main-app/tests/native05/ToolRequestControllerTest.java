package dev.miuin.app;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure JVM integration tests for ToolRequestController using stub WorkspaceTransport (simulating
 * the parallel RuntimeClient.workspace contract), LegacyLinuxBackend, HostBridge and Repository.
 * No Android, no real Runtime, no model/network/device access.
 */
public final class ToolRequestControllerTest {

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

    // -------------------------------------------------------------------------
    // Stubs
    // -------------------------------------------------------------------------

    interface Handler {
        String handle(String id, String tool, String argsJson, int timeoutSeconds)
                throws IOException;
    }

    static final class FakeTransport implements ToolRequestController.WorkspaceTransport {
        final List<String[]> log = new ArrayList<String[]>();
        final List<String> cancelled = new ArrayList<String>();
        final AtomicInteger active = new AtomicInteger(0);
        final AtomicInteger maxActive = new AtomicInteger(0);
        Handler handler;
        String defaultResult = "{\"ok\":true}";
        Throwable error;
        int calls = 0;

        @Override
        public String workspace(String id, String tool, String argsJson, int timeoutSeconds)
                throws IOException {
            int now = active.incrementAndGet();
            int prev;
            do {
                prev = maxActive.get();
                if (now <= prev) break;
            } while (!maxActive.compareAndSet(prev, now));
            try {
                synchronized (this) {
                    calls++;
                    log.add(new String[] {id, tool, argsJson, String.valueOf(timeoutSeconds)});
                }
                if (handler != null) {
                    return handler.handle(id, tool, argsJson, timeoutSeconds);
                }
                if (error != null) {
                    if (error instanceof IOException) {
                        throw (IOException) error;
                    }
                    throw new IOException(error.getMessage());
                }
                return defaultResult;
            } finally {
                active.decrementAndGet();
            }
        }

        @Override
        public void cancelWorkspace(String id) {
            synchronized (this) {
                cancelled.add(id);
            }
        }

        synchronized String[] lastCall() {
            return log.isEmpty() ? null : log.get(log.size() - 1);
        }

        synchronized int callCount() {
            return log.size();
        }

        synchronized List<String> cancelledCopy() {
            return new ArrayList<String>(cancelled);
        }
    }

    static final class FakeLegacy implements ToolRequestController.LegacyLinuxBackend {
        String unavailable = null;
        String runResult = "ok\n[exit code: 0]";
        IOException ensureError;
        IOException runError;
        final List<String> commands = new ArrayList<String>();
        final List<Integer> timeouts = new ArrayList<Integer>();
        int ensureCount = 0;
        int cancelCount = 0;

        @Override
        public String quickUnavailableMessage() {
            return unavailable;
        }

        @Override
        public void ensureEnvironment() throws IOException {
            ensureCount++;
            if (ensureError != null) {
                throw ensureError;
            }
        }

        @Override
        public String runCommand(String command, int timeoutSeconds) throws IOException {
            commands.add(command);
            timeouts.add(Integer.valueOf(timeoutSeconds));
            if (runError != null) {
                throw runError;
            }
            return runResult;
        }

        @Override
        public void cancelActiveCommand() {
            cancelCount++;
        }
    }

    static final class FakeRepo implements ToolRequestController.Repository {
        ToolPolicy policy = ToolPolicy.defaults();
        int saves = 0;
        boolean throwOnLoad = false;

        @Override
        public ToolPolicy load() {
            if (throwOnLoad) {
                throw new IllegalStateException("io");
            }
            return policy;
        }

        @Override
        public void save(ToolPolicy next) {
            saves++;
            policy = next;
        }
    }

    static final class Scheduled implements ToolRequestController.Cancelable {
        final long delayMs;
        final Runnable task;
        boolean cancelled = false;
        boolean fired = false;

        Scheduled(long delayMs, Runnable task) {
            this.delayMs = delayMs;
            this.task = task;
        }

        @Override
        public void cancel() {
            cancelled = true;
        }
    }

    static final class FakeDialog implements ToolRequestController.DialogHandle {
        final FakeHost host;
        final ToolApprovalPresenter.ApprovalContent content;
        final Runnable onOnce;
        final Runnable onSession;
        final Runnable onPermanent;
        final Runnable onReject;
        final Runnable onCancel;
        boolean dismissed = false;
        boolean clicked = false;

        FakeDialog(FakeHost host, ToolApprovalPresenter.ApprovalContent content,
                   Runnable onOnce, Runnable onSession, Runnable onPermanent,
                   Runnable onReject, Runnable onCancel) {
            this.host = host;
            this.content = content;
            this.onOnce = onOnce;
            this.onSession = onSession;
            this.onPermanent = onPermanent;
            this.onReject = onReject;
            this.onCancel = onCancel;
        }

        @Override
        public void dismiss() {
            dismissed = true;
        }

        void click(String action) {
            assertFalse("dialog not clicked twice", clicked);
            clicked = true;
            if (ToolApprovalPresenter.ACTION_ONCE.equals(action)) {
                onOnce.run();
            } else if (ToolApprovalPresenter.ACTION_SESSION.equals(action)) {
                onSession.run();
            } else if (ToolApprovalPresenter.ACTION_PERMANENT.equals(action)) {
                onPermanent.run();
            } else if (ToolApprovalPresenter.ACTION_REJECT.equals(action)) {
                onReject.run();
            } else {
                throw new IllegalArgumentException("unknown action " + action);
            }
        }

        void backOrOutside() {
            assertFalse("dialog cancel not clicked twice", clicked);
            clicked = true;
            onCancel.run();
        }

        boolean hasAction(String action) {
            return content.hasAction(action);
        }
    }

    static final class FakeAsk implements ToolRequestController.DialogHandle {
        final String question;
        final List<String> options;
        final ToolRequestController.AskUserCallback callback;
        boolean dismissed = false;
        boolean answered = false;

        FakeAsk(String question, List<String> options,
                ToolRequestController.AskUserCallback callback) {
            this.question = question;
            this.options = options;
            this.callback = callback;
        }

        @Override
        public void dismiss() {
            dismissed = true;
        }

        void answer(String answer) {
            assertFalse("ask answered twice", answered);
            answered = true;
            callback.onAnswered(answer);
        }

        void cancel() {
            assertFalse("ask cancelled twice", answered);
            answered = true;
            callback.onCancelled();
        }
    }

    static final class FakeHost implements ToolRequestController.HostBridge {
        boolean foregroundNew = true;
        boolean foregroundDialog = true;
        boolean runtimeReady = true;
        String runtimeUnavailable = null;
        String safImportError = null;
        String safExportError = null;
        String policySettingsError = null;
        boolean approvalDialogNull = false;
        boolean askDialogNull = false;
        ExecutorService backgroundExecutor = null;
        boolean deferPostToMain = false;
        final ConcurrentLinkedQueue<Runnable> mainQueue = new ConcurrentLinkedQueue<Runnable>();
        final List<FakeDialog> dialogs = new ArrayList<FakeDialog>();
        final List<FakeAsk> asks = new ArrayList<FakeAsk>();
        final Map<String, String> successes = new LinkedHashMap<String, String>();
        final Map<String, String> errors = new LinkedHashMap<String, String>();
        final List<Runnable> background = new ArrayList<Runnable>();
        final List<Scheduled> scheduled = new ArrayList<Scheduled>();
        final List<String> events = new ArrayList<String>();
        String safImportId = null;
        String safExportId = null;
        String safExportSuggested = null;
        String safExportText = null;
        String policySettingsJson = null;
        int openPolicyCalls = 0;
        int deliverCount = 0;

        @Override
        public boolean isForegroundForNewApproval() {
            return foregroundNew;
        }

        @Override
        public boolean isForegroundForActiveDialog() {
            return foregroundDialog;
        }

        @Override
        public ToolRequestController.DialogHandle showApprovalDialog(
                ToolApprovalPresenter.ApprovalContent content,
                Runnable onOnce, Runnable onSession, Runnable onPermanent,
                Runnable onReject, Runnable onCancel) {
            if (approvalDialogNull) {
                return null;
            }
            FakeDialog d = new FakeDialog(this, content, onOnce, onSession, onPermanent,
                    onReject, onCancel);
            dialogs.add(d);
            events.add("dialog:" + content.tool);
            return d;
        }

        @Override
        public ToolRequestController.DialogHandle showAskUserDialog(
                String question, List<String> options,
                ToolRequestController.AskUserCallback callback) {
            if (askDialogNull) {
                return null;
            }
            FakeAsk ask = new FakeAsk(question, options, callback);
            asks.add(ask);
            events.add("ask");
            return ask;
        }

        @Override
        public String launchSafImport(String requestId) {
            events.add("safImport:" + requestId);
            safImportId = requestId;
            return safImportError;
        }

        @Override
        public String launchSafExport(String requestId, String suggestedName, String text) {
            events.add("safExport:" + requestId);
            safExportId = requestId;
            safExportSuggested = suggestedName;
            safExportText = text;
            return safExportError;
        }

        @Override
        public String openPolicySettings(String sessionGrantsJson) {
            events.add("policySettings");
            openPolicyCalls++;
            policySettingsJson = sessionGrantsJson;
            return policySettingsError;
        }

        @Override
        public boolean isRuntimeReady() {
            return runtimeReady;
        }

        @Override
        public String runtimeUnavailableMessage() {
            return runtimeUnavailable;
        }

        @Override
        public void deliverSuccess(String id, String valueJson) {
            deliverCount++;
            successes.put(id, valueJson);
            events.add("success:" + id);
        }

        @Override
        public void deliverError(String id, String message) {
            deliverCount++;
            errors.put(id, message);
            events.add("error:" + id);
        }

        @Override
        public void postToMain(Runnable task) {
            if (deferPostToMain) {
                mainQueue.add(task);
            } else {
                task.run();
            }
        }

        @Override
        public void executeBackground(Runnable task) {
            if (backgroundExecutor != null) {
                backgroundExecutor.execute(task);
            } else {
                background.add(task);
            }
        }

        @Override
        public ToolRequestController.Cancelable schedule(long delayMs, Runnable task) {
            Scheduled s = new Scheduled(delayMs, task);
            scheduled.add(s);
            return s;
        }

        FakeDialog activeDialog() {
            for (int i = dialogs.size() - 1; i >= 0; i--) {
                FakeDialog d = dialogs.get(i);
                if (!d.dismissed && !d.clicked) {
                    return d;
                }
            }
            return null;
        }

        FakeAsk activeAsk() {
            for (int i = asks.size() - 1; i >= 0; i--) {
                FakeAsk a = asks.get(i);
                if (!a.dismissed && !a.answered) {
                    return a;
                }
            }
            return null;
        }

        void runBackgroundTasks() {
            while (!background.isEmpty()) {
                Runnable task = background.remove(0);
                task.run();
            }
        }

        void runNextBackground() {
            if (background.isEmpty()) {
                throw new AssertionError("no background task queued");
            }
            background.remove(0).run();
        }

        void fireScheduled(Scheduled s) {
            assertFalse("scheduled not cancelled", s.cancelled);
            assertFalse("scheduled not fired", s.fired);
            s.fired = true;
            s.task.run();
        }

        void drainMain() {
            Runnable task;
            while ((task = mainQueue.poll()) != null) {
                task.run();
            }
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static final class Rig {
        final FakeHost host = new FakeHost();
        final FakeTransport transport = new FakeTransport();
        final FakeLegacy legacy = new FakeLegacy();
        final FakeRepo repo = new FakeRepo();
        ToolRequestController controller;

        Rig() {
            controller = new ToolRequestController(host, transport, legacy, repo);
        }

        void setPolicy(ToolPolicy p) {
            repo.policy = p;
            controller.onHostResumed();
        }

        void request(String id, String tool, String argsJson) {
            controller.handleToolRequest(id, "sess1", tool, argsJson);
        }

        String error(String id) {
            return host.errors.get(id);
        }

        String success(String id) {
            return host.successes.get(id);
        }

        Map<String, Object> successObj(String id) throws Exception {
            String raw = host.successes.get(id);
            assertTrue("success value exists for " + id, raw != null);
            return MiniJson.parseObject(raw);
        }

        void approveOnce(String id) {
            FakeDialog d = host.activeDialog();
            assertTrue("active dialog for " + id, d != null);
            d.click(ToolApprovalPresenter.ACTION_ONCE);
        }
    }

    public static void main(String[] args) throws Exception {
        testPolicySessionAndManage();
        testValidationAndErrors();
        testStrictFlowAndGrants();
        Rig scope = new Rig();
        String argsJson = "{\"path\":\"a.txt\"}";
        scope.request("tool-first", "read_file", argsJson);
        scope.host.activeDialog().click(ToolApprovalPresenter.ACTION_SESSION);
        scope.host.runBackgroundTasks();
        int prior = scope.host.dialogs.size();
        scope.controller.handleToolRequest("tool-next", "sess2", "read_file", argsJson);
        assertEquals("ID switch requires new approval", prior + 1, scope.host.dialogs.size());
        FakeDialog stale = scope.host.activeDialog();
        scope.request("tool-reset", "session_changed", "{}");
        stale.onSession.run();
        assertTrue("stale dialog cannot grant", !scope.controller.sessionGrantsJson().contains("read_file"));
        assertTrue("old approval settled", scope.error("tool-next") != null);
        testRulesAndModes();
        testAlwaysConfirmNeverAuto();
        testCancelAndTimeout();
        testLifecycle();
        testAskUser();
        testImportFlow();
        testExportFlow();
        testLegacyLinuxRoute();
        testUpgradeAndErrorSanitization();
        testBoundsAndQueue();
        testParallelStub();
        System.out.println("ToolRequestControllerTest PASSED: " + passed + " assertions.");
    }

    private static void testPolicySessionAndManage() throws Exception {
        Rig rig = new Rig();
        rig.host.runtimeReady = true;
        rig.request("tool-p1", "tool_policy", "{}");
        Map<String, Object> pol = rig.successObj("tool-p1");
        assertEquals("policy mode", "strict", pol.get("mode"));
        assertEquals("policy timeout", Long.valueOf(60L), pol.get("timeoutSeconds"));
        assertEquals("policy model", Long.valueOf(24L), pol.get("maxModelCalls"));
        assertEquals("policy tools", Long.valueOf(16L), pol.get("maxToolCalls"));
        assertEquals("policy runtimeReady", Boolean.TRUE, pol.get("runtimeReady"));
        assertTrue("policy grants object", pol.get("grants") instanceof Map);
        rig.host.runtimeReady = false;
        rig.request("tool-p2", "tool_policy", "{}");
        assertEquals("policy runtimeReady false",
                Boolean.FALSE, rig.successObj("tool-p2").get("runtimeReady"));
        // tool_policy remains allowed even in disabled mode.
        rig.setPolicy(ToolPolicy.defaults().withMode(ToolPolicy.Mode.DISABLED));
        rig.request("tool-p3", "tool_policy", "{}");
        assertTrue("policy control allowed in disabled", rig.success("tool-p3") != null);

        // session_changed clears session grants only (permanent remains).
        rig.setPolicy(ToolPolicy.defaults().withPermanentGrant("write_file"));
        rig.request("tool-s1", "session_changed", "{}");
        assertEquals("session_changed value", "{}", rig.success("tool-s1"));

        // manage_policy opens native settings and returns refreshed policy on dismissal.
        rig.request("tool-m1", "manage_policy", "{}");
        assertEquals("manage opened once", 1, rig.host.openPolicyCalls);
        assertTrue("manage grants json", rig.host.policySettingsJson.contains("{"));
        assertTrue("manage pending no result", rig.success("tool-m1") == null);
        rig.request("tool-m2", "manage_policy", "{}");
        assertTrue("second manage rejected", rig.error("tool-m2").contains("已打开"));
        rig.repo.policy = ToolPolicy.defaults().withMode(ToolPolicy.Mode.STANDARD)
                .withBudgets(300, 10, 5).withPermanentGrant("read_file");
        rig.controller.onPolicySettingsClosed("", false);
        Map<String, Object> updated = rig.successObj("tool-m1");
        assertEquals("manage returned mode", "standard", updated.get("mode"));
        assertEquals("manage returned timeout", Long.valueOf(300L), updated.get("timeoutSeconds"));
        @SuppressWarnings("unchecked")
        Map<String, Object> grants = (Map<String, Object>) updated.get("grants");
        assertEquals("manage returned permanent", "permanent", grants.get("read_file"));
        assertTrue("manage no active", rig.controller.activeRequestCount() == 0);
        // openPolicySettings failure path:
        rig.host.policySettingsError = "无法打开原生设置页。";
        rig.request("tool-m3", "manage_policy", "{}");
        assertTrue("open settings failure", rig.error("tool-m3").contains("设置页"));

        // manage_policy cancellation while pending.
        rig.host.policySettingsError = null;
        rig.request("tool-m4", "manage_policy", "{}");
        rig.controller.handleCancel("tool-m4");
        assertTrue("manage cancel error", rig.error("tool-m4").contains("取消"));
        rig.controller.onPolicySettingsClosed("", false);
        assertTrue("canceled manage not delivered again", rig.success("tool-m4") == null);
    }

    private static void testValidationAndErrors() {
        Rig rig = new Rig();
        // Invalid general id is silently ignored (cannot safely deliver).
        rig.controller.handleToolRequest("bad id!", "sess1", "read_file", "{}");
        assertTrue("invalid id ignored", rig.host.deliverCount == 0);
        rig.request("wrong-1", "read_file", "{\"path\":\"a\"}");
        assertTrue("wrong prefix error", rig.error("wrong-1").contains("tool-"));
        rig.controller.handleToolRequest("tool-1", "bad session!", "read_file", "{\"path\":\"a\"}");
        assertTrue("bad session error", rig.error("tool-1").contains("会话"));
        rig.controller.handleToolRequest("tool-2", repeat("s", 97), "read_file", "{\"path\":\"a\"}");
        assertTrue("long session error", rig.error("tool-2").contains("会话"));
        rig.request("tool-3", "nope_tool", "{}");
        assertTrue("unknown tool error", rig.error("tool-3").contains("不支持"));
        rig.request("tool-4", "read_file", "{\"path\":\"../x\"}");
        assertTrue("bad args error", rig.error("tool-4") != null);
        assertTrue("no transport call on validation error", rig.transport.calls == 0);
        assertTrue("no dialog on validation error", rig.host.dialogs.isEmpty());

        // Unavailable runtime fails closed before dialog.
        rig.host.runtimeUnavailable = "未安装 Miuin Runtime。";
        rig.request("tool-5", "read_file", "{\"path\":\"a.txt\"}");
        assertTrue("runtime unavailable error", rig.error("tool-5").contains("未安装"));
        assertTrue("runtime unavailable no dialog", rig.host.dialogs.isEmpty());
        rig.host.runtimeUnavailable = null;

        // Approval dialog failure fails closed.
        rig.host.approvalDialogNull = true;
        rig.request("tool-6", "read_file", "{\"path\":\"a.txt\"}");
        assertTrue("dialog failure error", rig.error("tool-6").contains("无法显示"));
        assertTrue("dialog failure clears active", rig.controller.activeRequestCount() == 0);
        rig.host.approvalDialogNull = false;

        // Not foreground fails closed for approvals and auto execution.
        rig.host.foregroundNew = false;
        rig.request("tool-7", "read_file", "{\"path\":\"a.txt\"}");
        assertTrue("not foreground error", rig.error("tool-7").contains("前台"));
        assertTrue("not foreground no dialog", rig.host.dialogs.isEmpty());
        rig.host.foregroundNew = true;

        // Repository load failure falls back to defaults.
        FakeRepo broken = new FakeRepo();
        broken.throwOnLoad = true;
        ToolRequestController c = new ToolRequestController(new FakeHost(), new FakeTransport(),
                new FakeLegacy(), broken);
        assertEquals("broken repo defaults strict", ToolPolicy.Mode.STRICT,
                c.policySnapshot().mode);
    }

    private static void testStrictFlowAndGrants() throws Exception {
        Rig rig = new Rig();
        rig.transport.defaultResult = "{\"entries\":[{\"name\":\"a.txt\",\"type\":\"file\"}]}";
        rig.request("tool-1", "read_file", "{\"path\":\"a.txt\"}");
        FakeDialog d = rig.host.activeDialog();
        assertTrue("strict read_file asks", d != null);
        assertEquals("dialog content tool", "read_file", d.content.tool);
        assertTrue("dialog content path", d.content.allText().contains("a.txt"));
        d.click(ToolApprovalPresenter.ACTION_ONCE);
        assertTrue("queued background", rig.host.background.size() == 1);
        rig.host.runBackgroundTasks();
        Map<String, Object> val = rig.successObj("tool-1");
        assertTrue("result entries preserved", val.containsKey("entries"));
        assertEquals("transport tool", "read_file", rig.transport.lastCall()[1]);
        assertEquals("transport canonical args", "{\"path\":\"a.txt\"}",
                rig.transport.lastCall()[2]);
        assertEquals("transport timeout", "60", rig.transport.lastCall()[3]);
        assertTrue("timeout cancelled on finish", rig.host.scheduled.get(0).cancelled);
        assertEquals("timeout delay", (60 + 8) * 1000L,
                rig.host.scheduled.get(0).delayMs);

        // Duplicate settled ID rejected.
        rig.request("tool-1", "read_file", "{\"path\":\"a.txt\"}");
        assertTrue("duplicate id rejected", rig.error("tool-1").contains("已使用"));
        // Duplicate active ID ignored while active.
        rig.request("tool-dup", "read_file", "{\"path\":\"a.txt\"}");
        int dialogsBefore = rig.host.dialogs.size();
        rig.request("tool-dup", "read_file", "{\"path\":\"b.txt\"}");
        assertEquals("duplicate active ignored", dialogsBefore, rig.host.dialogs.size());

        // Reject path.
        rig.host.activeDialog().click(ToolApprovalPresenter.ACTION_REJECT);
        assertTrue("rejected error", rig.error("tool-dup").contains("拒绝"));
        assertEquals("reject no transport call", 1, rig.transport.calls);
        // Back/cancel dialog path.
        rig.request("tool-cancel-dialog", "read_file", "{\"path\":\"a.txt\"}");
        rig.host.activeDialog().backOrOutside();
        assertTrue("dialog cancel error", rig.error("tool-cancel-dialog").contains("取消"));

        // Session grant reused within the same session, cleared by session_changed.
        rig.request("tool-sess1", "read_file", "{\"path\":\"a.txt\"}");
        rig.host.activeDialog().click(ToolApprovalPresenter.ACTION_SESSION);
        rig.host.runBackgroundTasks();
        assertTrue("session grant success", rig.success("tool-sess1") != null);
        int dialogsAfterSession = rig.host.dialogs.size();
        rig.request("tool-sess2", "read_file", "{\"path\":\"b.txt\"}");
        assertEquals("session grant no new dialog", dialogsAfterSession,
                rig.host.dialogs.size());
        rig.host.runBackgroundTasks();
        assertTrue("session grant second success", rig.success("tool-sess2") != null);
        // Tool policy reports session grant.
        rig.request("tool-pol", "tool_policy", "{}");
        @SuppressWarnings("unchecked")
        Map<String, Object> grants = (Map<String, Object>) rig.successObj("tool-pol")
                .get("grants");
        assertEquals("tool_policy session grant", "session", grants.get("read_file"));
        // Session changed clears grant.
        rig.request("tool-changed", "session_changed", "{}");
        rig.request("tool-sess3", "read_file", "{\"path\":\"c.txt\"}");
        assertTrue("session grant cleared asks again",
                rig.host.dialogs.size() == dialogsAfterSession + 1);
        rig.host.activeDialog().click(ToolApprovalPresenter.ACTION_REJECT);

        // Permanent grant persists via repository and works in a fresh controller instance.
        rig.request("tool-perm", "read_file", "{\"path\":\"a.txt\"}");
        rig.host.activeDialog().click(ToolApprovalPresenter.ACTION_PERMANENT);
        rig.host.runBackgroundTasks();
        assertTrue("permanent grant success", rig.success("tool-perm") != null);
        assertEquals("repository saved once", 1, rig.repo.saves);
        assertTrue("repository permanent stored", rig.repo.policy.hasPermanentGrant("read_file"));
        Rig rig2 = new Rig();
        rig2.repo.policy = rig.repo.policy;
        rig2.controller = new ToolRequestController(rig2.host, rig2.transport, rig2.legacy,
                rig2.repo);
        rig2.request("tool-p1", "read_file", "{\"path\":\"a.txt\"}");
        assertTrue("permanent grant no dialog new instance", rig2.host.dialogs.isEmpty());
        rig2.host.runBackgroundTasks();
        assertTrue("permanent grant executed", rig2.success("tool-p1") != null);
        // Revoke permanent grant reloads policy and asks again.
        rig2.repo.policy = rig2.repo.policy.revokePermanentGrant("read_file");
        rig2.controller.onHostResumed();
        rig2.request("tool-p2", "read_file", "{\"path\":\"a.txt\"}");
        assertTrue("revoked permanent asks", rig2.host.activeDialog() != null);
        rig2.host.activeDialog().click(ToolApprovalPresenter.ACTION_REJECT);
    }

    private static void testRulesAndModes() throws Exception {
        // DISABLED blocks even permanent grants + allow rules; control still works.
        Rig rig = new Rig();
        rig.setPolicy(ToolPolicy.defaults().withMode(ToolPolicy.Mode.DISABLED)
                .withPermanentGrant("read_file")
                .withRule("write_file", ToolPolicy.Rule.ALLOW));
        rig.request("tool-d1", "read_file", "{\"path\":\"a.txt\"}");
        assertTrue("disabled denies read", rig.error("tool-d1").contains("禁用"));
        rig.request("tool-d2", "ask_user", "{\"question\":\"q\"}");
        assertTrue("disabled denies ask", rig.error("tool-d2").contains("禁用"));
        assertTrue("disabled no transport", rig.transport.calls == 0);
        assertTrue("disabled no dialog", rig.host.dialogs.isEmpty());
        rig.request("tool-d3", "write_file", "{\"path\":\"a\",\"text\":\"x\"}");
        assertTrue("disabled denies write", rig.error("tool-d3").contains("禁用"));

        // READONLY allows safe reads without dialog, denies writes/exec/SAF despite grants.
        Rig ro = new Rig();
        ro.setPolicy(ToolPolicy.defaults().withMode(ToolPolicy.Mode.READONLY)
                .withPermanentGrant("write_file")
                .withRule("execute_python", ToolPolicy.Rule.ALLOW));
        ro.transport.defaultResult = "{\"matches\":[],\"truncated\":false}";
        ro.request("tool-r1", "grep", "{\"query\":\"x\"}");
        assertTrue("readonly grep auto", ro.host.dialogs.isEmpty());
        ro.host.runBackgroundTasks();
        assertTrue("readonly grep success", ro.success("tool-r1") != null);
        ro.request("tool-r2", "write_file", "{\"path\":\"a\",\"text\":\"x\"}");
        assertTrue("readonly write denied", ro.error("tool-r2").contains("只读"));
        ro.request("tool-r3", "execute_python", "{\"code\":\"print(1)\"}");
        assertTrue("readonly python denied", ro.error("tool-r3").contains("只读"));
        ro.request("tool-r4", "delete_file", "{\"path\":\"a\"}");
        assertTrue("readonly delete denied", ro.error("tool-r4").contains("只读"));
        ro.request("tool-r5", "import_file", "{}");
        assertTrue("readonly import denied", ro.error("tool-r5").contains("只读"));
        ro.request("tool-r6", "export_file", "{\"path\":\"a\"}");
        assertTrue("readonly export denied", ro.error("tool-r6").contains("只读"));
        assertTrue("readonly no transport write", ro.transport.calls == 1);
        // ask_user still allowed in readonly.
        ro.request("tool-r7", "ask_user", "{\"question\":\"q\",\"options\":[\"y\"]}");
        assertTrue("readonly ask_user allowed", ro.host.activeAsk() != null);
        ro.host.activeAsk().answer("y");
        assertTrue("readonly ask_user answered", ro.success("tool-r7") != null);

        // STANDARD: reads/write/edit auto; move/exec ask; delete/import/export confirm.
        Rig std = new Rig();
        std.setPolicy(ToolPolicy.defaults().withMode(ToolPolicy.Mode.STANDARD));
        std.transport.handler = new Handler() {
            @Override
            public String handle(String id, String tool, String argsJson, int timeoutSeconds) {
                if ("read_file".equals(tool)) {
                    return "{\"text\":\"data\",\"size\":4}";
                }
                if ("list_directory".equals(tool)) {
                    return "{\"entries\":[]}";
                }
                if ("execute_python".equals(tool)) {
                    return "{\"output\":\"1\\n[exit code: 0]\",\"exitCode\":0}";
                }
                return "{\"path\":\"a.txt\"}";
            }
        };
        for (String[] req : new String[][] {
                {"tool-st1", "read_file", "{\"path\":\"a.txt\"}"},
                {"tool-st2", "list_directory", "{\"path\":\"\"}"},
                {"tool-st3", "write_file", "{\"path\":\"a.txt\",\"text\":\"x\"}"},
                {"tool-st4", "edit_file",
                        "{\"path\":\"a.txt\",\"oldText\":\"a\",\"newText\":\"b\"}"}}) {
            std.request(req[0], req[1], req[2]);
        }
        assertTrue("standard auto reads/write/edit no dialog", std.host.dialogs.isEmpty());
        std.host.runBackgroundTasks();
        assertTrue("standard read success", std.success("tool-st1") != null);
        assertTrue("standard write success", std.success("tool-st3") != null);
        assertTrue("standard edit success", std.success("tool-st4") != null);
        for (String tool : new String[] {"move_file", "execute_python", "linux_shell"}) {
            String args = "move_file".equals(tool) ? "{\"path\":\"a\",\"to\":\"b\"}"
                    : ("execute_python".equals(tool) ? "{\"code\":\"print(1)\"}"
                    : "{\"command\":\"echo hi\"}");
            String id = "tool-ask-" + tool;
            std.request(id, tool, args);
            FakeDialog d = std.host.activeDialog();
            assertTrue("standard asks " + tool, d != null);
            if ("execute_python".equals(tool)) {
                assertTrue("standard python dialog disclosure",
                        d.content.allText().contains("模型服务商"));
            }
            d.click(ToolApprovalPresenter.ACTION_REJECT);
            assertTrue("standard rejected " + tool, std.error(id) != null);
        }

        // AUTO: move/exec auto, delete/import/export still confirm.
        Rig auto = new Rig();
        auto.setPolicy(ToolPolicy.defaults().withMode(ToolPolicy.Mode.AUTO)
                .withBudgets(300, 24, 16));
        auto.transport.defaultResult = "{\"ok\":true}";
        auto.request("tool-a1", "move_file", "{\"path\":\"a\",\"to\":\"b\"}");
        auto.request("tool-a2", "execute_python", "{\"code\":\"print(1)\"}");
        auto.request("tool-a3", "linux_shell", "{\"command\":\"uname -m\"}");
        assertTrue("auto move/exec no dialog", auto.host.dialogs.isEmpty());
        auto.host.runBackgroundTasks();
        assertTrue("auto move success", auto.success("tool-a1") != null);
        assertTrue("auto python success", auto.success("tool-a2") != null);
        assertTrue("auto shell success via workspace", auto.success("tool-a3") != null);
        String[] tools = new String[] {"write_file", "move_file", "execute_python", "linux_shell"};
        for (String tool : tools) {
            String args = "write_file".equals(tool) ? "{\"path\":\"a\",\"text\":\"x\"}"
                    : "move_file".equals(tool) ? "{\"path\":\"a\",\"to\":\"b\"}"
                    : "execute_python".equals(tool) ? "{\"code\":\"print(1)\"}"
                    : "{\"command\":\"echo hi\"}";
            String id = "tool-a-" + tool;
            auto.request(id, tool, args);
            assertEquals("auto " + tool + " auto executes", 0, auto.host.dialogs.size());
        }
        auto.host.runBackgroundTasks();
        // Verify timeout used configured 300 for workspace (not legacy 60).
        boolean saw300 = false;
        for (String[] call : auto.transport.log) {
            if ("300".equals(call[3])) {
                saw300 = true;
            }
        }
        assertTrue("auto uses configured 300s timeout", saw300);
        // BLOCK rule overrides auto + grant.
        auto.setPolicy(ToolPolicy.defaults().withMode(ToolPolicy.Mode.AUTO)
                .withPermanentGrant("read_file")
                .withRule("read_file", ToolPolicy.Rule.BLOCK));
        auto.request("tool-b1", "read_file", "{\"path\":\"a.txt\"}");
        assertTrue("block rule controller", auto.error("tool-b1").contains("禁止"));
        // ALLOW rule in strict auto-executes; ASK rule in auto prompts.
        Rig rules = new Rig();
        rules.setPolicy(ToolPolicy.defaults().withRule("write_file", ToolPolicy.Rule.ALLOW));
        rules.request("tool-rule1", "write_file", "{\"path\":\"a\",\"text\":\"x\"}");
        assertTrue("allow rule no dialog", rules.host.dialogs.isEmpty());
        rules.host.runBackgroundTasks();
        assertTrue("allow rule success", rules.success("tool-rule1") != null);
        rules.setPolicy(ToolPolicy.defaults().withMode(ToolPolicy.Mode.AUTO)
                .withRule("read_file", ToolPolicy.Rule.ASK));
        rules.request("tool-rule2", "read_file", "{\"path\":\"a.txt\"}");
        assertTrue("ask rule prompts in auto", rules.host.activeDialog() != null);
        rules.host.activeDialog().click(ToolApprovalPresenter.ACTION_REJECT);
    }

    private static void testAlwaysConfirmNeverAuto() throws Exception {
        for (String tool : new String[] {"delete_file", "import_file", "export_file"}) {
            Rig rig = new Rig();
            rig.transport.defaultResult = "{\"text\":\"hello\",\"size\":5}";
            rig.setPolicy(ToolPolicy.defaults().withMode(ToolPolicy.Mode.AUTO)
                    .withPermanentGrant(tool)
                    .withRule(tool, ToolPolicy.Rule.ALLOW));
            String args = "import_file".equals(tool) ? "{}"
                    : ("export_file".equals(tool) ? "{\"path\":\"a.txt\"}"
                    : "{\"path\":\"a.txt\"}");
            rig.request("tool-x", tool, args);
            FakeDialog d = rig.host.activeDialog();
            assertTrue("always confirm dialog " + tool, d != null);
            assertTrue("always confirm content " + tool, d.content.isAlwaysConfirm());
            assertFalse("no session button " + tool,
                    d.hasAction(ToolApprovalPresenter.ACTION_SESSION));
            assertFalse("no permanent button " + tool,
                    d.hasAction(ToolApprovalPresenter.ACTION_PERMANENT));
            assertEquals("no transport before confirm " + tool, 0, rig.transport.calls);
            // Reject does nothing.
            d.click(ToolApprovalPresenter.ACTION_REJECT);
            assertTrue("rejected tool " + tool, rig.error("tool-x") != null);
            assertEquals("reject no transport " + tool, 0, rig.transport.calls);
            assertEquals("reject no repo save " + tool, 0, rig.repo.saves);
            // Confirm once proceeds depending on tool.
            rig.request("tool-y", tool, args);
            FakeDialog d2 = rig.host.activeDialog();
            assertTrue("second confirm dialog " + tool, d2 != null);
            d2.click(ToolApprovalPresenter.ACTION_ONCE);
            if ("import_file".equals(tool)) {
                assertTrue("import launches SAF", rig.host.safImportId != null);
            } else if ("export_file".equals(tool)) {
                rig.host.runBackgroundTasks();
                assertTrue("export read executed", rig.transport.calls == 1);
                assertTrue("export launches SAF", rig.host.safExportId != null);
            } else {
                rig.host.runBackgroundTasks();
                assertEquals("delete executed", 1, rig.transport.calls);
                assertEquals("delete canonical", "{\"path\":\"a.txt\"}",
                        rig.transport.lastCall()[2]);
            }
            assertEquals("confirm once no grant saved " + tool, 0, rig.repo.saves);
            // Always confirms again even after previous confirm.
            rig.request("tool-z", tool, args);
            assertTrue("always asks again " + tool, rig.host.activeDialog() != null);
        }
    }

    private static void testCancelAndTimeout() {
        // Cancel pending approval.
        Rig rig = new Rig();
        rig.request("tool-c1", "read_file", "{\"path\":\"a.txt\"}");
        FakeDialog d = rig.host.activeDialog();
        rig.controller.handleCancel("tool-c1");
        assertTrue("approval cancel error", rig.error("tool-c1").contains("取消"));
        assertTrue("approval cancel dismissed", d.dismissed);
        assertTrue("approval cancel no active", rig.controller.activeRequestCount() == 0);
        // Stale dialog callback cannot execute after cancel.
        d.click(ToolApprovalPresenter.ACTION_ONCE);
        assertTrue("stale callback no transport", rig.transport.calls == 0);
        // Cancel unknown id ignored.
        rig.controller.handleCancel("tool-unknown");
        assertEquals("cancel unknown no delivery", 1, rig.host.deliverCount);

        // Cancel executing request calls cancelWorkspace and ignores late result.
        Rig exec = new Rig();
        exec.setPolicy(ToolPolicy.defaults().withMode(ToolPolicy.Mode.AUTO));
        exec.transport.defaultResult = "{\"text\":\"late\"}";
        exec.request("tool-e1", "read_file", "{\"path\":\"a.txt\"}");
        assertEquals("execution queued", 1, exec.host.background.size());
        exec.controller.handleCancel("tool-e1");
        assertTrue("execution cancel workspace", exec.transport.cancelledCopy()
                .contains("tool-e1"));
        assertTrue("execution cancel error", exec.error("tool-e1").contains("取消"));
        assertTrue("cancel cancels timeout", exec.host.scheduled.get(0).cancelled);
        exec.host.runBackgroundTasks();
        assertTrue("late worker result ignored", exec.success("tool-e1") == null);
        assertEquals("late worker no extra error", 1, exec.host.deliverCount);

        // Workspace timeout watchdog.
        Rig to = new Rig();
        to.setPolicy(ToolPolicy.defaults().withMode(ToolPolicy.Mode.AUTO).withBudgets(120, 24, 16));
        to.request("tool-t1", "read_file", "{\"path\":\"a.txt\"}");
        Scheduled s = to.host.scheduled.get(0);
        assertEquals("timeout delay includes 120s plus grace", (120 + 8) * 1000L, s.delayMs);
        to.host.fireScheduled(s);
        assertTrue("timeout error mentions timeout", to.error("tool-t1").contains("超时"));
        assertTrue("timeout cancels workspace", to.transport.cancelledCopy().contains("tool-t1"));
        assertTrue("timeout removes active", to.controller.activeRequestCount() == 0);
        to.host.runBackgroundTasks();
        assertTrue("late result after timeout ignored", to.success("tool-t1") == null);
        assertEquals("timeout only one delivery", 1, to.host.deliverCount);
        // Timeout after finish is ignored (scheduled cancelled).
        Rig normal = new Rig();
        normal.setPolicy(ToolPolicy.defaults().withMode(ToolPolicy.Mode.AUTO));
        normal.request("tool-n1", "read_file", "{\"path\":\"a.txt\"}");
        normal.host.runBackgroundTasks();
        assertTrue("normal finish cancels timeout", normal.host.scheduled.get(0).cancelled);
    }

    private static void testLifecycle() {
        // Pause cancels approval/executing/ask/policy? keeps SAF and policy settings.
        Rig rig = new Rig();
        rig.request("tool-ap", "read_file", "{\"path\":\"a.txt\"}");
        FakeDialog d = rig.host.activeDialog();
        rig.controller.onActivityPaused();
        assertTrue("pause cancels approval", rig.error("tool-ap").contains("离开前台"));
        assertTrue("pause dismisses dialog", d.dismissed);
        assertTrue("pause active cleared", rig.controller.activeRequestCount() == 0);

        Rig ex = new Rig();
        ex.setPolicy(ToolPolicy.defaults().withMode(ToolPolicy.Mode.AUTO));
        ex.request("tool-ex", "read_file", "{\"path\":\"a.txt\"}");
        ex.controller.onActivityPaused();
        assertTrue("pause cancels executing workspace",
                ex.transport.cancelledCopy().contains("tool-ex"));
        assertTrue("pause executing error", ex.error("tool-ex").contains("离开前台"));
        ex.host.runBackgroundTasks();
        assertTrue("pause late result ignored", ex.success("tool-ex") == null);

        // Ask user cancelled on pause.
        Rig ask = new Rig();
        ask.request("tool-aq", "ask_user", "{\"question\":\"q\"}");
        FakeAsk askHandle = ask.host.activeAsk();
        ask.controller.onActivityPaused();
        assertTrue("pause cancels ask", ask.error("tool-aq").contains("提问"));
        assertTrue("pause dismisses ask dialog", askHandle.dismissed);
        // Late answer callback ignored.
        askHandle.answer("late");
        assertTrue("late ask answer ignored", ask.success("tool-aq") == null);

        // Policy settings survives pause and completes on result.
        Rig pol = new Rig();
        pol.request("tool-pol", "manage_policy", "{}");
        pol.controller.onActivityPaused();
        assertTrue("policy settings kept across pause", pol.success("tool-pol") == null
                && pol.error("tool-pol") == null
                && pol.controller.activeRequestCount() == 1);
        pol.repo.policy = ToolPolicy.defaults().withMode(ToolPolicy.Mode.READONLY);
        pol.controller.onPolicySettingsClosed("", false);
        assertTrue("policy settings delivered after pause", pol.success("tool-pol") != null);

        // SAF import survives own picker pause; continues after paused.
        Rig saf = new Rig();
        saf.request("tool-imp", "import_file", "{}");
        saf.host.activeDialog().click(ToolApprovalPresenter.ACTION_ONCE);
        assertEquals("SAF launched", "tool-imp", saf.host.safImportId);
        saf.controller.onActivityPaused();
        assertTrue("SAF not cancelled on own picker pause",
                saf.error("tool-imp") == null && saf.success("tool-imp") == null
                        && saf.controller.activeRequestCount() == 1);
        saf.controller.onImportPicked("tool-imp", "notes.txt", "hello");
        assertTrue("import write started", saf.host.background.size() == 1);
        saf.host.runBackgroundTasks();
        Map<String, Object> impVal;
        try {
            impVal = saf.successObj("tool-imp");
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        assertEquals("import result path", "notes.txt", impVal.get("path"));
        assertEquals("import result size", Long.valueOf(5L), impVal.get("size"));

        // SAF export survives own chooser pause.
        Rig exp = new Rig();
        exp.transport.defaultResult = "{\"text\":\"data\",\"size\":4}";
        exp.request("tool-exp", "export_file", "{\"path\":\"dir/a.txt\"}");
        exp.host.activeDialog().click(ToolApprovalPresenter.ACTION_ONCE);
        exp.host.runBackgroundTasks();
        assertEquals("export SAF launched", "tool-exp", exp.host.safExportId);
        exp.controller.onActivityPaused();
        assertTrue("SAF export kept across pause", exp.error("tool-exp") == null);
        exp.controller.onExportSafFinished("tool-exp", true, null);
        assertTrue("export delivered after pause", exp.success("tool-exp") != null);

        // Page navigation/reset cancels silently, clears session grants and seen IDs.
        Rig nav = new Rig();
        nav.request("tool-ns", "write_file", "{\"path\":\"w.txt\",\"text\":\"x\"}");
        nav.host.activeDialog().click(ToolApprovalPresenter.ACTION_SESSION);
        nav.host.runBackgroundTasks();
        assertTrue("nav setup session grant success", nav.success("tool-ns") != null);
        nav.request("tool-np", "read_file", "{\"path\":\"b.txt\"}");
        FakeDialog pending = nav.host.activeDialog();
        int deliveredBefore = nav.host.deliverCount;
        nav.controller.onPageNavigationOrReset();
        assertTrue("reset dismisses dialog", pending.dismissed);
        assertTrue("reset cancels active", nav.controller.activeRequestCount() == 0);
        assertEquals("reset delivers nothing", deliveredBefore, nav.host.deliverCount);
        pending.click(ToolApprovalPresenter.ACTION_ONCE);
        assertTrue("reset stale callback ignored", nav.transport.calls == 1);
        // Session grant cleared by reset -> asks again.
        nav.request("tool-np2", "write_file", "{\"path\":\"w.txt\",\"text\":\"y\"}");
        assertTrue("reset cleared session grants", nav.host.activeDialog() != null);
        nav.host.activeDialog().click(ToolApprovalPresenter.ACTION_REJECT);

        // Destroy cancels everything and suppresses later work.
        Rig dead = new Rig();
        dead.setPolicy(ToolPolicy.defaults().withMode(ToolPolicy.Mode.AUTO));
        dead.request("tool-dead", "execute_python", "{\"code\":\"print(1)\"}");
        dead.controller.onActivityDestroyed();
        assertTrue("destroy cancels workspace", dead.transport.cancelledCopy()
                .contains("tool-dead"));
        assertTrue("destroy no delivery", dead.host.deliverCount == 0);
        dead.host.runBackgroundTasks();
        dead.request("tool-after", "read_file", "{\"path\":\"a\"}");
        assertTrue("destroy ignores new requests", dead.host.deliverCount == 0);
        dead.controller.onActivityPaused();
        dead.controller.onPageNavigationOrReset();
    }

    private static void testAskUser() throws Exception {
        Rig rig = new Rig();
        rig.request("tool-q1", "ask_user", "{\"question\":\"选择颜色？\",\"options\":[\"红\",\"蓝\"]}");
        assertTrue("ask shows no approval dialog", rig.host.dialogs.isEmpty());
        FakeAsk ask = rig.host.activeAsk();
        assertTrue("ask dialog shown", ask != null);
        assertEquals("ask question", "选择颜色？", ask.question);
        assertEquals("ask options", Arrays.asList("红", "蓝"), ask.options);
        ask.answer("蓝");
        assertEquals("ask answer value", "蓝", rig.successObj("tool-q1").get("answer"));
        assertTrue("ask no transport", rig.transport.calls == 0);

        // No options -> null options passed to host; text answer supported.
        rig.request("tool-q2", "ask_user", "{\"question\":\"说明？\"}");
        FakeAsk ask2 = rig.host.activeAsk();
        assertTrue("ask2 shown", ask2 != null);
        assertEquals("ask2 options null", null, ask2.options);
        ask2.answer("多行\n回答😀");
        assertEquals("ask2 answer", "多行\n回答😀", rig.successObj("tool-q2").get("answer"));

        // Cancel question -> error, no success.
        rig.request("tool-q3", "ask_user", "{\"question\":\"q\"}");
        rig.host.activeAsk().cancel();
        assertTrue("ask cancel error", rig.error("tool-q3").contains("取消"));
        assertTrue("ask cancel no success", rig.success("tool-q3") == null);
        // Cancel by id dismisses dialog and delivers error.
        rig.request("tool-q4", "ask_user", "{\"question\":\"q\"}");
        FakeAsk q4 = rig.host.activeAsk();
        rig.controller.handleCancel("tool-q4");
        assertTrue("ask cancel id error", rig.error("tool-q4").contains("取消"));
        assertTrue("ask cancel id dismissed", q4.dismissed);
        q4.answer("late");
        assertTrue("ask late answer ignored", rig.success("tool-q4") == null);
        // Too long answer rejected safely.
        rig.request("tool-q5", "ask_user", "{\"question\":\"q\"}");
        rig.host.activeAsk().answer(repeat("a", ToolRequestController.MAX_ANSWER_UTF8_BYTES + 1));
        assertTrue("ask too long error", rig.error("tool-q5").contains("过长"));
        // Dialog failure fails closed.
        rig.host.askDialogNull = true;
        rig.request("tool-q6", "ask_user", "{\"question\":\"q\"}");
        assertTrue("ask dialog failure", rig.error("tool-q6").contains("无法显示"));
        rig.host.askDialogNull = false;
        // Invalid request args never open dialog.
        rig.request("tool-q7", "ask_user", "{\"question\":\"\"}");
        assertTrue("ask invalid args error", rig.error("tool-q7") != null);
    }

    private static void testImportFlow() throws Exception {
        Rig rig = new Rig();
        rig.request("tool-i1", "import_file", "{}");
        FakeDialog d = rig.host.activeDialog();
        assertTrue("import asks", d != null);
        assertTrue("import content always confirm", d.content.isAlwaysConfirm());
        assertTrue("import warning picker", d.content.allText().contains("系统文件选择"));
        assertTrue("import no SAF before approval", rig.host.safImportId == null);
        rig.host.activeDialog().click(ToolApprovalPresenter.ACTION_ONCE);
        assertEquals("import SAF started", "tool-i1", rig.host.safImportId);
        // Invalid filename rejected against path rules.
        rig.controller.onImportPicked("tool-i1", "../evil.txt", "x");
        assertTrue("import bad name rejected", rig.error("tool-i1") != null);
        assertEquals("import bad name no workspace call", 0, rig.transport.calls);

        rig.request("tool-i2", "import_file", "{}");
        rig.approveOnce("tool-i2");
        rig.host.runBackgroundTasks();
        assertEquals("import no workspace before pick", 0, rig.transport.calls);
        rig.controller.onImportPicked("tool-i2", "你好.txt", "中");
        assertEquals("import workspace write queued", 1, rig.host.background.size());
        rig.host.runBackgroundTasks();
        Map<String, Object> val = rig.successObj("tool-i2");
        assertEquals("import path", "你好.txt", val.get("path"));
        assertEquals("import size utf8 bytes", Long.valueOf(3L), val.get("size"));
        assertEquals("import workspace tool", "write_file", rig.transport.lastCall()[1]);
        assertEquals("import workspace args",
                "{\"path\":\"你好.txt\",\"text\":\"中\"}", rig.transport.lastCall()[2]);

        // Too large selected text rejected before workspace write.
        rig.request("tool-i3", "import_file", "{}");
        rig.approveOnce("tool-i3");
        rig.controller.onImportPicked("tool-i3", "big.txt",
                repeat("a", ToolArgumentValidator.MAX_TEXT_UTF8_BYTES + 1));
        assertTrue("import too large error", rig.error("tool-i3").contains("64 KiB"));
        assertEquals("import too large no workspace", 1, rig.transport.calls);
        // Unpaired surrogate rejected.
        rig.request("tool-i4", "import_file", "{}");
        rig.approveOnce("tool-i4");
        rig.controller.onImportPicked("tool-i4", "bad.txt", "\ud800");
        assertTrue("import invalid utf8 error", rig.error("tool-i4").contains("UTF-8"));
        // SAF cancelled.
        rig.request("tool-i5", "import_file", "{}");
        rig.approveOnce("tool-i5");
        rig.controller.onSafCancelled("tool-i5", "已取消选择文件。");
        assertTrue("import SAF cancel error", rig.error("tool-i5").contains("取消"));
        // SAF launch failure.
        Rig fail = new Rig();
        fail.host.safImportError = "当前设备未找到系统文件选择器。";
        fail.request("tool-i6", "import_file", "{}");
        fail.approveOnce("tool-i6");
        assertTrue("import SAF launch failure", fail.error("tool-i6").contains("文件选择器"));
        // Workspace write failure sanitized.
        Rig werr = new Rig();
        werr.transport.handler = new Handler() {
            @Override
            public String handle(String id, String tool, String argsJson, int timeoutSeconds)
                    throws IOException {
                throw new RuntimeRemoteException("ERROR", "工作区写入失败。\u0000secret");
            }
        };
        werr.request("tool-i7", "import_file", "{}");
        werr.approveOnce("tool-i7");
        werr.controller.onImportPicked("tool-i7", "a.txt", "x");
        werr.host.runBackgroundTasks();
        assertTrue("import write failure delivered", werr.error("tool-i7") != null);
        assertFalse("import write failure sanitized",
                werr.error("tool-i7").contains("\u0000"));
        // Auto mode still forces confirmation + SAF.
        Rig auto = new Rig();
        auto.setPolicy(ToolPolicy.defaults().withMode(ToolPolicy.Mode.AUTO)
                .withPermanentGrant("import_file"));
        auto.request("tool-i8", "import_file", "{}");
        assertTrue("import still confirms in auto", auto.host.activeDialog() != null);
        assertTrue("import confirm content auto", auto.host.activeDialog().content
                .isAlwaysConfirm());
        auto.host.activeDialog().click(ToolApprovalPresenter.ACTION_ONCE);
        assertEquals("import auto launches SAF", "tool-i8", auto.host.safImportId);
    }

    private static void testExportFlow() throws Exception {
        Rig rig = new Rig();
        rig.transport.handler = new Handler() {
            @Override
            public String handle(String id, String tool, String argsJson, int timeoutSeconds) {
                if ("read_file".equals(tool)) {
                    return "{\"text\":\"hello\",\"size\":5}";
                }
                return "{}";
            }
        };
        rig.request("tool-e1", "export_file", "{\"path\":\"dir/报告.txt\"}");
        FakeDialog d = rig.host.activeDialog();
        assertTrue("export asks", d != null);
        assertTrue("export always confirm", d.content.isAlwaysConfirm());
        assertTrue("export path shown", d.content.allText().contains("dir/报告.txt"));
        assertTrue("export warning automatic exfil",
                d.content.allText().contains("不会自动"));
        d.click(ToolApprovalPresenter.ACTION_ONCE);
        assertTrue("export read background queued", rig.host.background.size() == 1);
        rig.host.runBackgroundTasks();
        assertEquals("export read_file call", "read_file", rig.transport.lastCall()[1]);
        assertEquals("export read args",
                "{\"path\":\"dir/报告.txt\",\"offset\":0,\"limit\":65536}",
                rig.transport.lastCall()[2]);
        assertEquals("export SAF id", "tool-e1", rig.host.safExportId);
        assertEquals("export suggested name", "报告.txt", rig.host.safExportSuggested);
        assertEquals("export text", "hello", rig.host.safExportText);
        assertTrue("export read timeout cancelled", rig.host.scheduled.get(0).cancelled);
        // Not delivered until SAF result arrives.
        assertTrue("export pending no delivery", rig.success("tool-e1") == null
                && rig.error("tool-e1") == null);
        rig.controller.onExportSafFinished("tool-e1", true, null);
        Map<String, Object> val = rig.successObj("tool-e1");
        assertEquals("export result path", "dir/报告.txt", val.get("path"));

        // File larger than 64 KiB rejected before SAF launch.
        Rig big = new Rig();
        big.transport.defaultResult = "{\"text\":\"abc\",\"nextOffset\":3,\"size\":6}";
        big.request("tool-e2", "export_file", "{\"path\":\"big.txt\"}");
        big.approveOnce("tool-e2");
        big.host.runBackgroundTasks();
        assertTrue("export too large error", big.error("tool-e2").contains("64 KiB"));
        assertEquals("export too large no SAF", null, big.host.safExportId);
        // Exact 64 KiB is allowed.
        final String exact = repeat("a", 65536);
        Rig exactRig = new Rig();
        exactRig.transport.defaultResult = "{\"text\":\"" + exact + "\",\"size\":65536}";
        exactRig.request("tool-e3", "export_file", "{\"path\":\"ok.txt\"}");
        exactRig.approveOnce("tool-e3");
        exactRig.host.runBackgroundTasks();
        assertEquals("export exact 64KiB text length", 65536, exactRig.host.safExportText.length());
        assertEquals("export exact suggested", "ok.txt", exactRig.host.safExportSuggested);
        exactRig.controller.onExportSafFinished("tool-e3", true, null);
        assertTrue("export exact success", exactRig.success("tool-e3") != null);
        // Over 64 KiB via text alone rejected.
        final String over = repeat("a", 65537);
        Rig overRig = new Rig();
        overRig.transport.defaultResult = "{\"text\":\"" + over + "\",\"size\":65537}";
        overRig.request("tool-e4", "export_file", "{\"path\":\"over.txt\"}");
        overRig.approveOnce("tool-e4");
        overRig.host.runBackgroundTasks();
        assertTrue("export over 64KiB error", overRig.error("tool-e4").contains("64 KiB"));
        // Invalid read result.
        Rig bad = new Rig();
        bad.transport.defaultResult = "{\"size\":5}";
        bad.request("tool-e5", "export_file", "{\"path\":\"a.txt\"}");
        bad.approveOnce("tool-e5");
        bad.host.runBackgroundTasks();
        assertTrue("export invalid read error", bad.error("tool-e5").contains("无法读取"));
        // SAF chooser cancelled / write failure.
        rig.request("tool-e6", "export_file", "{\"path\":\"a.txt\"}");
        rig.approveOnce("tool-e6");
        rig.host.runBackgroundTasks();
        rig.controller.onSafCancelled("tool-e6", "已取消导出文件。");
        assertTrue("export chooser cancel error", rig.error("tool-e6").contains("取消"));
        rig.request("tool-e7", "export_file", "{\"path\":\"a.txt\"}");
        rig.approveOnce("tool-e7");
        rig.host.runBackgroundTasks();
        rig.controller.onExportSafFinished("tool-e7", false, "写入导出文件失败，请重试。");
        assertTrue("export write failure error", rig.error("tool-e7").contains("写入"));
        // SAF launch failure.
        Rig safFail = new Rig();
        safFail.transport.defaultResult = "{\"text\":\"x\"}";
        safFail.host.safExportError = "无法打开系统保存面板。";
        safFail.request("tool-e8", "export_file", "{\"path\":\"a.txt\"}");
        safFail.approveOnce("tool-e8");
        safFail.host.runBackgroundTasks();
        assertTrue("export SAF launch failure", safFail.error("tool-e8").contains("保存面板"));
        // Export always asks even with auto + permanent grant.
        Rig auto = new Rig();
        auto.setPolicy(ToolPolicy.defaults().withMode(ToolPolicy.Mode.AUTO)
                .withPermanentGrant("export_file"));
        auto.request("tool-e9", "export_file", "{\"path\":\"a.txt\"}");
        assertTrue("export still confirms in auto", auto.host.activeDialog() != null);
        assertTrue("export auto content always confirm",
                auto.host.activeDialog().content.isAlwaysConfirm());
        auto.host.activeDialog().click(ToolApprovalPresenter.ACTION_REJECT);
        assertTrue("export auto reject error", auto.error("tool-e9") != null);
        assertEquals("export auto reject no transport", 0, auto.transport.calls);
    }

    private static void testLegacyLinuxRoute() throws Exception {
        Rig rig = new Rig();
        rig.controller.handleLegacyLinux("linux-1", "uname -m");
        FakeDialog d = rig.host.activeDialog();
        assertTrue("legacy asks", d != null);
        assertEquals("legacy content title", "确认执行 Linux 命令", d.content.title);
        assertTrue("legacy content command", d.content.allText().contains("uname -m"));
        assertTrue("legacy content arbitrary warning",
                d.content.allText().contains("任意"));
        assertTrue("legacy content model warning",
                d.content.allText().contains("模型服务商"));
        d.click(ToolApprovalPresenter.ACTION_ONCE);
        assertEquals("legacy execution queued", 1, rig.host.background.size());
        rig.host.runBackgroundTasks();
        assertEquals("legacy ensure called", 1, rig.legacy.ensureCount);
        assertEquals("legacy command", "uname -m", rig.legacy.commands.get(0));
        assertEquals("legacy timeout 60", Integer.valueOf(60), rig.legacy.timeouts.get(0));
        assertEquals("legacy value is string", "ok\n[exit code: 0]",
                MiniJson.parse(rig.success("linux-1")));
        assertEquals("legacy no workspace transport", 0, rig.transport.calls);
        assertEquals("legacy timeout delay", (60 + 12) * 1000L,
                rig.host.scheduled.get(0).delayMs);
        assertTrue("legacy timeout cancelled", rig.host.scheduled.get(0).cancelled);
        // Duplicate legacy id rejected after settle.
        rig.controller.handleLegacyLinux("linux-1", "uname -m");
        assertTrue("legacy duplicate rejected", rig.error("linux-1").contains("已使用"));
        // Invalid ids/commands.
        rig.controller.handleLegacyLinux("linux-2", "echo a\necho b");
        assertTrue("legacy newline rejected", rig.error("linux-2") != null);
        rig.controller.handleLegacyLinux("tool-1", "uname -m");
        assertTrue("legacy wrong id prefix", rig.error("tool-1").contains("linux-"));
        rig.controller.handleLegacyLinux("bad id", "uname -m");
        assertTrue("legacy invalid id ignored", rig.host.errors.size() == 3);
        // Output capped to 8 KiB preserving exit code tail.
        Rig cap = new Rig();
        cap.legacy.runResult = repeat("x", 9000) + "TAIL[exit code: 0]";
        cap.controller.handleLegacyLinux("linux-cap", "cat big");
        cap.host.activeDialog().click(ToolApprovalPresenter.ACTION_ONCE);
        cap.host.runBackgroundTasks();
        String capped = (String) MiniJson.parse(cap.success("linux-cap"));
        assertTrue("legacy output capped bytes",
                capped.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                        <= LinuxApprovalPolicy.MAX_OUTPUT_UTF8_BYTES);
        assertTrue("legacy truncated marker",
                capped.startsWith(LinuxApprovalPolicy.OUTPUT_TRUNCATED_PREFIX));
        assertTrue("legacy exit code preserved", capped.endsWith("TAIL[exit code: 0]"));
        // Reject wording for legacy.
        Rig rej = new Rig();
        rej.controller.handleLegacyLinux("linux-r", "uname -m");
        rej.host.activeDialog().click(ToolApprovalPresenter.ACTION_REJECT);
        assertTrue("legacy reject wording", rej.error("linux-r").contains("Linux 命令"));
        // Back/cancel wording.
        Rig can = new Rig();
        can.controller.handleLegacyLinux("linux-c", "uname -m");
        can.host.activeDialog().backOrOutside();
        assertTrue("legacy cancel wording", can.error("linux-c").contains("Linux"));
        // Session grant applies to legacy linux_shell.
        Rig ses = new Rig();
        ses.controller.handleLegacyLinux("linux-s1", "echo 1");
        ses.host.activeDialog().click(ToolApprovalPresenter.ACTION_SESSION);
        ses.host.runBackgroundTasks();
        assertTrue("legacy session success", ses.success("linux-s1") != null);
        ses.controller.handleLegacyLinux("linux-s2", "echo 2");
        assertTrue("legacy session no dialog", ses.host.dialogs.size() == 1);
        ses.host.runBackgroundTasks();
        assertTrue("legacy session second success", ses.success("linux-s2") != null);
        // Permanent grant applies to both legacy and workspace linux_shell.
        Rig perm = new Rig();
        perm.controller.handleLegacyLinux("linux-p1", "echo 1");
        perm.host.activeDialog().click(ToolApprovalPresenter.ACTION_PERMANENT);
        perm.host.runBackgroundTasks();
        assertTrue("legacy permanent saved", perm.repo.policy.hasPermanentGrant("linux_shell"));
        // Policy enforced on legacy: disabled/readonly/block deny before dialog.
        Rig dis = new Rig();
        dis.setPolicy(ToolPolicy.defaults().withMode(ToolPolicy.Mode.DISABLED)
                .withPermanentGrant("linux_shell"));
        dis.controller.handleLegacyLinux("linux-d", "uname -m");
        assertTrue("legacy disabled deny", dis.error("linux-d").contains("禁用"));
        Rig ro = new Rig();
        ro.setPolicy(ToolPolicy.defaults().withMode(ToolPolicy.Mode.READONLY)
                .withPermanentGrant("linux_shell"));
        ro.controller.handleLegacyLinux("linux-ro", "uname -m");
        assertTrue("legacy readonly deny", ro.error("linux-ro").contains("只读"));
        Rig blk = new Rig();
        blk.setPolicy(ToolPolicy.defaults().withMode(ToolPolicy.Mode.AUTO)
                .withRule("linux_shell", ToolPolicy.Rule.BLOCK));
        blk.controller.handleLegacyLinux("linux-b", "uname -m");
        assertTrue("legacy block deny", blk.error("linux-b").contains("禁止"));
        // Auto mode allows legacy without dialog; still 60s capped.
        Rig auto = new Rig();
        auto.setPolicy(ToolPolicy.defaults().withMode(ToolPolicy.Mode.AUTO)
                .withBudgets(600, 24, 16));
        auto.controller.handleLegacyLinux("linux-a", "uname -m");
        assertTrue("legacy auto no dialog", auto.host.dialogs.isEmpty());
        auto.host.runBackgroundTasks();
        assertEquals("legacy auto timeout still 60", Integer.valueOf(60),
                auto.legacy.timeouts.get(0));
        assertEquals("legacy auto delay 60+12", (60 + 12) * 1000L,
                auto.host.scheduled.get(0).delayMs);
        assertTrue("legacy auto success", auto.success("linux-a") != null);
        // Legacy unavailable before dialog.
        Rig unavail = new Rig();
        unavail.legacy.unavailable = "未安装 Miuin Runtime，Linux 工具当前不可用。";
        unavail.controller.handleLegacyLinux("linux-u", "uname -m");
        assertTrue("legacy unavailable error", unavail.error("linux-u").contains("Runtime"));
        assertTrue("legacy unavailable no dialog", unavail.host.dialogs.isEmpty());
        // Legacy timeout watchdog cancels legacy backend, not workspace.
        Rig to = new Rig();
        to.setPolicy(ToolPolicy.defaults().withMode(ToolPolicy.Mode.AUTO));
        to.controller.handleLegacyLinux("linux-t", "sleep 99");
        to.host.fireScheduled(to.host.scheduled.get(0));
        assertTrue("legacy timeout error", to.error("linux-t").contains("60 秒"));
        assertEquals("legacy timeout cancel count", 1, to.legacy.cancelCount);
        assertEquals("legacy timeout no transport cancel", 0,
                to.transport.cancelledCopy().size());
        to.host.runBackgroundTasks();
        assertTrue("legacy late result ignored", to.success("linux-t") == null);
    }

    private static void testUpgradeAndErrorSanitization() {
        Rig up = new Rig();
        up.setPolicy(ToolPolicy.defaults().withMode(ToolPolicy.Mode.AUTO));
        up.transport.error = new RuntimeRemoteException("UNSUPPORTED", "old runtime");
        up.request("tool-u1", "get_environment", "{}");
        up.host.runBackgroundTasks();
        assertTrue("upgrade guidance delivered",
                up.error("tool-u1").contains("升级"));
        assertTrue("upgrade guidance runtime name",
                up.error("tool-u1").contains("Runtime"));

        Rig leak = new Rig();
        leak.setPolicy(ToolPolicy.defaults().withMode(ToolPolicy.Mode.AUTO));
        leak.transport.error = new IOException("secret /etc/passwd token=abc");
        leak.request("tool-u2", "read_file", "{\"path\":\"a.txt\"}");
        leak.host.runBackgroundTasks();
        String err = leak.error("tool-u2");
        assertTrue("io error delivered", err != null);
        assertFalse("io error no secret", err.contains("secret"));
        assertFalse("io error no path", err.contains("/etc/passwd"));

        Rig bad = new Rig();
        bad.setPolicy(ToolPolicy.defaults().withMode(ToolPolicy.Mode.AUTO));
        bad.transport.defaultResult = "not json";
        bad.request("tool-u3", "read_file", "{\"path\":\"a.txt\"}");
        bad.host.runBackgroundTasks();
        assertTrue("invalid result json error", bad.error("tool-u3").contains("无效"));

        Rig arr = new Rig();
        arr.setPolicy(ToolPolicy.defaults().withMode(ToolPolicy.Mode.AUTO));
        arr.transport.defaultResult = "[]";
        arr.request("tool-u4", "read_file", "{\"path\":\"a.txt\"}");
        arr.host.runBackgroundTasks();
        assertTrue("array result rejected", arr.error("tool-u4").contains("无效"));

        Rig huge = new Rig();
        huge.setPolicy(ToolPolicy.defaults().withMode(ToolPolicy.Mode.AUTO));
        huge.transport.defaultResult = "{\"text\":\"" + repeat("a", 600000) + "\"}";
        huge.request("tool-u5", "read_file", "{\"path\":\"a.txt\"}");
        huge.host.runBackgroundTasks();
        assertTrue("oversized result rejected", huge.error("tool-u5").contains("过大"));

        // Control characters in RuntimeRemoteException are sanitized.
        Rig ctl = new Rig();
        ctl.setPolicy(ToolPolicy.defaults().withMode(ToolPolicy.Mode.AUTO));
        ctl.transport.error = new RuntimeRemoteException("ERROR", "bad\nline\u0000end");
        ctl.request("tool-u6", "read_file", "{\"path\":\"a.txt\"}");
        ctl.host.runBackgroundTasks();
        String cerr = ctl.error("tool-u6");
        assertFalse("control chars removed", cerr.contains("\n") || cerr.contains("\u0000"));
        assertTrue("error capped", cerr.length() <= 300);
    }

    private static void testBoundsAndQueue() throws Exception {
        // Concurrent execution slots bounded to 4.
        Rig rig = new Rig();
        rig.setPolicy(ToolPolicy.defaults().withMode(ToolPolicy.Mode.AUTO));
        rig.transport.defaultResult = "{\"text\":\"x\"}";
        for (int i = 1; i <= 4; i++) {
            rig.request("tool-c" + i, "read_file", "{\"path\":\"f" + i + "\"}");
        }
        assertEquals("four executing active", 4, rig.controller.activeRequestCount());
        rig.request("tool-c5", "read_file", "{\"path\":\"f5\"}");
        assertTrue("fifth concurrent rejected", rig.error("tool-c5").contains("同时运行"));
        rig.host.runBackgroundTasks();
        for (int i = 1; i <= 4; i++) {
            assertTrue("slot " + i + " success", rig.success("tool-c" + i) != null);
        }
        assertTrue("active cleared after batch", rig.controller.activeRequestCount() == 0);
        rig.request("tool-c6", "read_file", "{\"path\":\"f6\"}");
        rig.host.runBackgroundTasks();
        assertTrue("slot reusable", rig.success("tool-c6") != null);

        // Approval dialog queue bounds and serializes dialogs.
        Rig q = new Rig();
        for (int i = 1; i <= 5; i++) {
            q.request("tool-q" + i, "read_file", "{\"path\":\"f" + i + "\"}");
        }
        assertEquals("only one dialog shown", 1, q.host.dialogs.size());
        // 5 pending approvals + 1 shown = ok; 6th exceeds MAX_DIALOG_QUEUE(4)+current.
        q.request("tool-q6", "read_file", "{\"path\":\"f6\"}");
        assertTrue("queue full rejected", q.error("tool-q6").contains("队列已满"));
        // Reject current -> next queued dialog appears automatically.
        q.host.activeDialog().click(ToolApprovalPresenter.ACTION_REJECT);
        assertEquals("next dialog shown after reject", 2, q.host.dialogs.size());
        // Approve second -> execution runs, next dialog appears.
        q.host.activeDialog().click(ToolApprovalPresenter.ACTION_ONCE);
        q.host.runBackgroundTasks();
        assertTrue("queued second executed", q.success("tool-q2") != null);
        assertEquals("third dialog shown", 3, q.host.dialogs.size());

        // Per-epoch request cap bounds total workflow.
        Rig cap = new Rig();
        for (int i = 0; i < ToolRequestController.MAX_REQUESTS_PER_EPOCH; i++) {
            cap.controller.handleToolRequest("tool-cap", "sess1", "tool_policy", "{}");
        }
        assertEquals("cap successes", 0, cap.host.errors.size());
        cap.controller.handleToolRequest("tool-cap", "sess1", "tool_policy", "{}");
        assertTrue("request cap exceeded", cap.error("tool-cap") != null
                && cap.error("tool-cap").contains("上限"));
        // Reset clears per-epoch counter and seen IDs.
        cap.controller.onPageNavigationOrReset();
        cap.controller.handleToolRequest("tool-cap", "sess1", "tool_policy", "{}");
        assertTrue("cap reset", cap.host.errors.size() == 1);
    }

    private static void testParallelStub() throws Exception {
        // Two concurrent workspace calls run in parallel through stub RuntimeClient transport.
        final FakeHost host = new FakeHost();
        host.deferPostToMain = true;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        host.backgroundExecutor = pool;
        final FakeTransport transport = new FakeTransport();
        final FakeLegacy legacy = new FakeLegacy();
        final FakeRepo repo = new FakeRepo();
        repo.policy = ToolPolicy.defaults().withMode(ToolPolicy.Mode.AUTO);
        final ToolRequestController controller =
                new ToolRequestController(host, transport, legacy, repo);
        transport.handler = new Handler() {
            @Override
            public String handle(String id, String tool, String argsJson, int timeoutSeconds)
                    throws IOException {
                try {
                    Thread.sleep(60L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "{\"text\":\"" + id + "\"}";
            }
        };
        controller.handleToolRequest("tool-p1", "sess1", "read_file",
                "{\"path\":\"a.txt\"}");
        controller.handleToolRequest("tool-p2", "sess1", "read_file",
                "{\"path\":\"b.txt\"}");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while ((host.successes.size() < 2 || host.mainQueue.size() > 0)
                && System.nanoTime() < deadline) {
            host.drainMain();
            if (host.successes.size() < 2) {
                Thread.sleep(5L);
            }
        }
        pool.shutdownNow();
        pool.awaitTermination(2, TimeUnit.SECONDS);
        host.drainMain();
        assertTrue("parallel both delivered", host.successes.containsKey("tool-p1")
                && host.successes.containsKey("tool-p2"));
        assertTrue("parallel max concurrency >= 2", transport.maxActive.get() >= 2);
        assertEquals("parallel p1 value", "tool-p1",
                MiniJson.parseObject(host.successes.get("tool-p1")).get("text"));
        assertEquals("parallel p2 value", "tool-p2",
                MiniJson.parseObject(host.successes.get("tool-p2")).get("text"));
        assertTrue("parallel no errors", host.errors.isEmpty());
        assertTrue("parallel active cleared", controller.activeRequestCount() == 0);
        for (Scheduled s : host.scheduled) {
            assertTrue("parallel timeout cancelled", s.cancelled);
        }
    }
}
