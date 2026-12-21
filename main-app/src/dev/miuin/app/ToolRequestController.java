package dev.miuin.app;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Pure-Java unified tool permission/approval/execution state machine for native tool requests
 * and the legacy {@code MiuinHost.linux} route (zero {@code android.*} dependencies).
 *
 * <p>All public methods must be invoked on the host main thread. Background execution happens
 * only through {@link HostBridge#executeBackground(Runnable)} and completions return via
 * {@link HostBridge#postToMain(Runnable)}.
 *
 * <p>Security &amp; lifecycle invariants:
 * <ul>
 *   <li>Every workspace/execution/SAF/native tool request is authorised by {@link ToolPolicy}
 *       before any Runtime call or native prompt; WebView JS cannot elevate privileges.</li>
 *   <li>One native modal dialog at a time, serialized through a bounded queue; shared bounded
 *       in-flight request count and concurrent execution slots bound total workflow.</li>
 *   <li>Each execution is bounded by the configured timeout plus a watchdog that cancels the
 *       Runtime request and delivers a safe Chinese error.</li>
 *   <li>Leaving the foreground cancels approval dialogs, ask-user prompts, and active work, but
 *       never cancels an in-flight SAF picker or the native policy-settings page opened by this
 *       controller (their own pause is expected and needed to receive the result).</li>
 *   <li>Page navigation/reset and destruction cancel everything silently, advance the epoch,
 *       clear session grants, and suppress stale callbacks.</li>
 *   <li>SAF import/export and delete always require a fresh native user confirmation; SAF flows
 *       are only launched from that confirmation, preventing automatic file exfiltration.</li>
 * </ul>
 */
final class ToolRequestController {

    static final int MAX_INFLIGHT_REQUESTS = 12;
    static final int MAX_CONCURRENT_EXECUTIONS = 4;
    static final int MAX_DIALOG_QUEUE = 4;
    static final int MAX_SEEN_IDS_PER_EPOCH = 1024;
    static final int MAX_REQUESTS_PER_EPOCH = 4096;
    static final int MAX_RESULT_JSON_UTF8_BYTES = 512 * 1024;
    static final int MAX_ANSWER_UTF8_BYTES = 8 * 1024;
    static final int WORKSPACE_TIMEOUT_GRACE_SECONDS = 8;
    static final int LEGACY_TIMEOUT_GRACE_SECONDS = 12;

    interface WorkspaceTransport {
        String workspace(String id, String tool, String argsJson, int timeoutSeconds)
                throws IOException;

        void cancelWorkspace(String id);
    }

    interface LegacyLinuxBackend {
        String quickUnavailableMessage();

        void ensureEnvironment() throws IOException;

        String runCommand(String command, int timeoutSeconds) throws IOException;

        void cancelActiveCommand();
    }

    interface Repository {
        ToolPolicy load();

        void save(ToolPolicy policy);
    }

    interface Cancelable {
        void cancel();
    }

    interface DialogHandle {
        void dismiss();
    }

    interface AskUserCallback {
        void onAnswered(String answer);

        void onCancelled();
    }

    interface HostBridge {
        boolean isForegroundForNewApproval();

        boolean isForegroundForActiveDialog();

        DialogHandle showApprovalDialog(
                ToolApprovalPresenter.ApprovalContent content,
                Runnable onOnce,
                Runnable onSession,
                Runnable onPermanent,
                Runnable onReject,
                Runnable onCancel);

        DialogHandle showAskUserDialog(String question, List<String> options,
                                       AskUserCallback callback);

        /** Starts an ACTION_OPEN_DOCUMENT picker; returns null when launched or a safe error. */
        String launchSafImport(String requestId);

        /** Starts an ACTION_CREATE_DOCUMENT chooser; returns null when launched or a safe error. */
        String launchSafExport(String requestId, String suggestedName, String text);

        /** Opens native policy settings; returns null when launched or a safe error. */
        String openPolicySettings(String sessionGrantsJson);

        boolean isRuntimeReady();

        /** User-safe reason when Miuin Runtime is unavailable, or null when usable. */
        String runtimeUnavailableMessage();

        void deliverSuccess(String id, String valueJson);

        void deliverError(String id, String message);

        void postToMain(Runnable task);

        void executeBackground(Runnable task);

        Cancelable schedule(long delayMs, Runnable task);
    }

    private enum Stage {
        APPROVAL,
        EXECUTING,
        SAF_IMPORT,
        SAF_EXPORT,
        ASK_USER,
        POLICY_SETTINGS
    }

    private static final class ActiveRequest {
        final String id;
        final String tool;
        final boolean legacy;
        final long token;
        final long epoch;
        final int timeoutSeconds;
        Map<String, Object> args;
        String canonicalArgsJson;
        String canonicalPath;
        boolean importFile;
        int importSize;
        Stage stage;
        DialogHandle dialog;
        Cancelable timeout;
        boolean settled;
        boolean cancelled;

        ActiveRequest(String id, String tool, boolean legacy, Map<String, Object> args,
                      String canonicalArgsJson, long token, long epoch, int timeoutSeconds) {
            this.id = id;
            this.tool = tool;
            this.legacy = legacy;
            this.args = args;
            this.canonicalArgsJson = canonicalArgsJson;
            this.token = token;
            this.epoch = epoch;
            this.timeoutSeconds = timeoutSeconds;
        }
    }

    private final HostBridge host;
    private final WorkspaceTransport transport;
    private final LegacyLinuxBackend legacyBackend;
    private final Repository repository;

    private ToolPolicy policy;
    private final Map<String, ToolPolicy.Grant> sessionGrants =
            new TreeMap<String, ToolPolicy.Grant>();
    private final LinkedHashMap<String, ActiveRequest> active =
            new LinkedHashMap<String, ActiveRequest>();
    private final ArrayDeque<ActiveRequest> dialogQueue = new ArrayDeque<ActiveRequest>();
    private final LinkedHashSet<String> seenIdsInEpoch = new LinkedHashSet<String>();

    private ActiveRequest currentDialog = null;
    private long sessionEpoch = 1L;
    private long nextToken = 0L;
    private int handledThisEpoch = 0;
    private boolean destroyed = false;

    ToolRequestController(HostBridge host, WorkspaceTransport transport,
                          LegacyLinuxBackend legacyBackend, Repository repository) {
        if (host == null) {
            throw new IllegalArgumentException("host must not be null");
        }
        if (transport == null) {
            throw new IllegalArgumentException("transport must not be null");
        }
        if (legacyBackend == null) {
            throw new IllegalArgumentException("legacyBackend must not be null");
        }
        if (repository == null) {
            throw new IllegalArgumentException("repository must not be null");
        }
        this.host = host;
        this.transport = transport;
        this.legacyBackend = legacyBackend;
        this.repository = repository;
        this.policy = loadPolicySafe();
    }

    // -------------------------------------------------------------------------
    // Public entry points (main thread)
    // -------------------------------------------------------------------------

    private String grantSessionId;

    private void switchSession(String sessionId) {
        grantSessionId = sessionId;
        sessionGrants.clear();
        // Invalidate dialogs before any delayed callback can grant a new session access.
        for (ActiveRequest req : new ArrayList<ActiveRequest>(active.values())) {
            if (req.stage == Stage.EXECUTING) {
                cancelTransportOrLegacy(req);
            }
            finishRequest(req, false, "会话已切换，已取消上个会话的请求。", true);
        }
    }

    void handleToolRequest(String id, String sessionId, String tool, String argsJson) {
        if (destroyed) {
            return;
        }
        if (!ToolCatalog.isValidGeneralId(id)) {
            return;
        }
        if (!ToolCatalog.isValidToolId(id)) {
            host.deliverError(id, "工具请求编号无效，必须以 tool- 开头。");
            return;
        }
        if (active.containsKey(id)) {
            return;
        }
        if (seenIdsInEpoch.contains(id)) {
            host.deliverError(id, "工具请求编号已使用，请勿重复提交。");
            return;
        }
        if (!ToolCatalog.isValidSessionId(sessionId)) {
            host.deliverError(id, "会话编号无效。");
            return;
        }
        if (++handledThisEpoch > MAX_REQUESTS_PER_EPOCH) {
            host.deliverError(id, "工具调用次数已达本页面上限，请重新加载页面。");
            return;
        }
        if (!ToolCatalog.isKnownTool(tool)) {
            host.deliverError(id, "不支持的工具。");
            return;
        }
        ToolArgumentValidator.Result vr = ToolArgumentValidator.validate(tool, argsJson);
        if (!vr.ok) {
            host.deliverError(id, vr.error);
            return;
        }

        if (ToolCatalog.SESSION_CHANGED.equals(tool)
                || (grantSessionId != null && !sessionId.equals(grantSessionId))) {
            switchSession(sessionId);
        }
        grantSessionId = sessionId;
        if (ToolCatalog.TOOL_POLICY.equals(tool)) {
            host.deliverSuccess(id, buildPolicyJson());
            return;
        }
        if (ToolCatalog.SESSION_CHANGED.equals(tool)) {
            host.deliverSuccess(id, "{}");
            return;
        }
        if (ToolCatalog.MANAGE_POLICY.equals(tool)) {
            if (findActiveByTool(ToolCatalog.MANAGE_POLICY) != null) {
                host.deliverError(id, "设置页已打开，请先完成当前设置。");
                return;
            }
            if (!host.isForegroundForNewApproval()) {
                host.deliverError(id, "应用未处于前台活跃状态，无法打开设置。");
                return;
            }
            if (active.size() >= MAX_INFLIGHT_REQUESTS) {
                host.deliverError(id, "当前工具请求过多，请稍后重试。");
                return;
            }
            ActiveRequest req = newRequest(id, tool, false, vr, false);
            req.stage = Stage.POLICY_SETTINGS;
            active.put(id, req);
            String err;
            try {
                err = host.openPolicySettings(ToolPolicy.encodeSessionGrantsJson(sessionGrants));
            } catch (Throwable t) {
                err = "无法打开原生设置页。";
            }
            if (err != null) {
                finishRequest(req, false, ToolErrors.sanitize(err, "无法打开原生设置页。"), true);
            }
            return;
        }

        ToolPolicy.DecisionOutcome outcome = ToolPolicy.evaluate(policy, tool, sessionGrants);
        if (outcome.decision == ToolPolicy.Decision.DENY) {
            host.deliverError(id, outcome.message);
            return;
        }
        if (!ToolCatalog.ASK_USER.equals(tool)) {
            String unavailable = host.runtimeUnavailableMessage();
            if (unavailable != null) {
                host.deliverError(id, ToolErrors.sanitize(unavailable,
                        "Miuin Runtime 暂不可用，请检查 Runtime 是否已安装并激活。"));
                return;
            }
        }
        if (!host.isForegroundForNewApproval()) {
            host.deliverError(id, "应用未处于前台活跃状态，已拒绝工具调用。");
            return;
        }
        if (active.size() >= MAX_INFLIGHT_REQUESTS) {
            host.deliverError(id, "当前工具请求过多，请稍后重试。");
            return;
        }

        if (ToolCatalog.ASK_USER.equals(tool)) {
            if (dialogQueue.size() >= MAX_DIALOG_QUEUE) {
                host.deliverError(id, "弹窗队列已满，请稍后重试。");
                return;
            }
            ActiveRequest req = newRequest(id, tool, false, vr, false);
            req.stage = Stage.ASK_USER;
            active.put(id, req);
            dialogQueue.addLast(req);
            pumpDialogQueue();
            return;
        }

        ActiveRequest req = newRequest(id, tool, false, vr, false);
        if (ToolCatalog.EXPORT_FILE.equals(tool)) {
            Object pathObj = vr.args.get("path");
            req.canonicalPath = pathObj instanceof String ? (String) pathObj : "";
        }
        if (outcome.decision == ToolPolicy.Decision.ALLOW) {
            active.put(id, req);
            proceed(req);
            pumpDialogQueue();
            return;
        }
        if (dialogQueue.size() >= MAX_DIALOG_QUEUE) {
            host.deliverError(id, "审批队列已满，请稍后重试。");
            return;
        }
        req.stage = Stage.APPROVAL;
        active.put(id, req);
        dialogQueue.addLast(req);
        pumpDialogQueue();
    }

    /** Legacy {@code MiuinHost.linux(id, command)} path; never bypasses policy. */
    void handleLegacyLinux(String id, String command) {
        if (destroyed) {
            return;
        }
        if (!ToolCatalog.isValidGeneralId(id)) {
            return;
        }
        if (!LinuxApprovalPolicy.isValidLinuxId(id)) {
            host.deliverError(id, "Linux 请求编号无效，必须以 linux- 开头。");
            return;
        }
        if (active.containsKey(id)) {
            return;
        }
        if (seenIdsInEpoch.contains(id)) {
            host.deliverError(id, "Linux 请求编号已使用，请勿重复提交。");
            return;
        }
        if (++handledThisEpoch > MAX_REQUESTS_PER_EPOCH) {
            host.deliverError(id, "工具调用次数已达本页面上限，请重新加载页面。");
            return;
        }
        LinuxApprovalPolicy.ValidationResult validation =
                LinuxApprovalPolicy.validateCommand(command);
        if (!validation.valid) {
            host.deliverError(id, validation.errorMessage);
            return;
        }
        ToolPolicy.DecisionOutcome outcome =
                ToolPolicy.evaluate(policy, ToolCatalog.LINUX_SHELL, sessionGrants);
        if (outcome.decision == ToolPolicy.Decision.DENY) {
            host.deliverError(id, outcome.message);
            return;
        }
        String unavailable = legacyBackend.quickUnavailableMessage();
        if (unavailable != null) {
            host.deliverError(id, ToolErrors.sanitize(unavailable,
                    "Miuin Runtime 暂不可用，请检查 Runtime 是否已安装并激活。"));
            return;
        }
        if (!host.isForegroundForNewApproval()) {
            host.deliverError(id, "应用未处于前台活跃状态，已拒绝 Linux 命令。");
            return;
        }
        if (active.size() >= MAX_INFLIGHT_REQUESTS) {
            host.deliverError(id, "当前工具请求过多，请稍后重试。");
            return;
        }
        Map<String, Object> args = new LinkedHashMap<String, Object>();
        args.put("command", validation.command);
        ToolArgumentValidator.Result vr = ToolArgumentValidator.Result.ok(args);
        ActiveRequest req = newRequest(id, ToolCatalog.LINUX_SHELL, true, vr, true);
        if (outcome.decision == ToolPolicy.Decision.ALLOW) {
            active.put(id, req);
            proceed(req);
            pumpDialogQueue();
            return;
        }
        if (dialogQueue.size() >= MAX_DIALOG_QUEUE) {
            host.deliverError(id, "审批队列已满，请稍后重试。");
            return;
        }
        req.stage = Stage.APPROVAL;
        active.put(id, req);
        dialogQueue.addLast(req);
        pumpDialogQueue();
    }

    void handleCancel(String id) {
        if (destroyed || !ToolCatalog.isValidGeneralId(id)) {
            return;
        }
        ActiveRequest req = active.get(id);
        if (req == null || req.settled) {
            return;
        }
        if (req.stage == Stage.EXECUTING) {
            cancelTransportOrLegacy(req);
        }
        String msg;
        if (req.legacy) {
            msg = req.stage == Stage.APPROVAL
                    ? "已取消 Linux 命令审批。"
                    : "已取消本次 Linux 命令执行。";
        } else if (req.stage == Stage.ASK_USER) {
            msg = "已取消本次提问。";
        } else if (req.stage == Stage.APPROVAL) {
            msg = "已取消本次工具调用审批。";
        } else if (req.stage == Stage.SAF_IMPORT || req.stage == Stage.SAF_EXPORT) {
            msg = "已取消本次文件操作。";
        } else if (req.stage == Stage.POLICY_SETTINGS) {
            msg = "已取消设置操作。";
        } else {
            msg = "已取消本次工具执行。";
        }
        finishRequest(req, false, msg, true);
        pumpDialogQueue();
    }

    /** MainActivity calls this after reading and validating a SAF import selection. */
    void onImportPicked(String id, String fileName, String text) {
        if (destroyed || id == null) {
            return;
        }
        ActiveRequest req = active.get(id);
        if (req == null || req.settled || req.stage != Stage.SAF_IMPORT
                || req.epoch != sessionEpoch || req.legacy
                || !ToolCatalog.IMPORT_FILE.equals(req.tool)) {
            return;
        }
        if (fileName == null || !ToolArgumentValidator.isValidPath(fileName, false)) {
            finishRequest(req, false, "导入文件名无效。", true);
            return;
        }
        if (text == null) {
            finishRequest(req, false, "无法读取所选文件。", true);
            return;
        }
        int bytes = ToolArgumentValidator.utf8Size(text);
        if (bytes < 0) {
            finishRequest(req, false, "所选文件不是有效的 UTF-8 文本。", true);
            return;
        }
        if (bytes > ToolArgumentValidator.MAX_TEXT_UTF8_BYTES) {
            finishRequest(req, false, "所选文件超过 64 KiB UTF-8 限制。", true);
            return;
        }
        if (!host.isForegroundForActiveDialog()) {
            finishRequest(req, false, "应用已离开前台，已取消导入文件。", true);
            return;
        }
        if (!hasExecutionSlot()) {
            finishRequest(req, false, "同时运行的工具过多，请稍后重试。", true);
            return;
        }
        Map<String, Object> writeArgs = new LinkedHashMap<String, Object>();
        writeArgs.put("path", fileName);
        writeArgs.put("text", text);
        req.canonicalPath = fileName;
        req.canonicalArgsJson = MiniJson.stringify(writeArgs);
        req.args = writeArgs;
        req.importFile = true;
        req.importSize = bytes;
        startExecution(req);
    }

    void onSafCancelled(String id, String message) {
        if (destroyed || id == null) {
            return;
        }
        ActiveRequest req = active.get(id);
        if (req == null || req.settled) {
            return;
        }
        if (req.stage == Stage.SAF_IMPORT) {
            finishRequest(req, false,
                    ToolErrors.sanitize(message, "已取消选择文件。"), true);
            pumpDialogQueue();
        } else if (req.stage == Stage.SAF_EXPORT) {
            finishRequest(req, false,
                    ToolErrors.sanitize(message, "已取消导出文件。"), true);
            pumpDialogQueue();
        }
    }

    void onExportSafFinished(String id, boolean success, String errorMessage) {
        if (destroyed || id == null) {
            return;
        }
        ActiveRequest req = active.get(id);
        if (req == null || req.settled || req.stage != Stage.SAF_EXPORT
                || req.epoch != sessionEpoch) {
            return;
        }
        if (success) {
            finishRequest(req, true,
                    "{\"path\":" + MiniJson.quote(req.canonicalPath) + "}", true);
        } else {
            finishRequest(req, false,
                    ToolErrors.sanitize(errorMessage, "写入导出文件失败，请重试。"), true);
        }
        pumpDialogQueue();
    }

    /** MainActivity calls this from {@code onActivityResult} for manage_policy settings. */
    void onPolicySettingsClosed(String revokedSessionToolsCsv, boolean clearAllSession) {
        if (destroyed) {
            return;
        }
        policy = loadPolicySafe();
        if (clearAllSession) {
            sessionGrants.clear();
        } else if (revokedSessionToolsCsv != null && !revokedSessionToolsCsv.trim().isEmpty()) {
            String[] parts = revokedSessionToolsCsv.split(",");
            for (int i = 0; i < parts.length; i++) {
                String tool = parts[i].trim();
                if (!tool.isEmpty()) {
                    sessionGrants.remove(tool);
                }
            }
        }
        ActiveRequest req = findActiveByTool(ToolCatalog.MANAGE_POLICY);
        if (req != null && !req.settled && req.stage == Stage.POLICY_SETTINGS) {
            finishRequest(req, true, buildPolicyJson(), true);
        }
        pumpDialogQueue();
    }

    void onActivityPaused() {
        if (destroyed) {
            return;
        }
        List<ActiveRequest> snapshot = new ArrayList<ActiveRequest>(active.values());
        for (ActiveRequest req : snapshot) {
            if (!isActive(req) || req.settled) {
                continue;
            }
            if (req.stage == Stage.SAF_IMPORT || req.stage == Stage.SAF_EXPORT
                    || req.stage == Stage.POLICY_SETTINGS) {
                continue;
            }
            if (req.stage == Stage.EXECUTING) {
                cancelTransportOrLegacy(req);
            }
            String msg;
            if (req.legacy) {
                msg = "应用已离开前台，已取消本次 Linux 命令操作。";
            } else if (req.stage == Stage.ASK_USER) {
                msg = "应用已离开前台，已取消本次提问。";
            } else if (req.stage == Stage.APPROVAL) {
                msg = "应用已离开前台，已取消本次工具调用审批。";
            } else {
                msg = "应用已离开前台，已取消本次工具操作。";
            }
            finishRequest(req, false, msg, true);
        }
        pumpDialogQueue();
    }

    void onPageNavigationOrReset() {
        if (destroyed) {
            return;
        }
        sessionEpoch++;
        seenIdsInEpoch.clear();
        handledThisEpoch = 0;
        sessionGrants.clear();
        List<ActiveRequest> snapshot = new ArrayList<ActiveRequest>(active.values());
        for (ActiveRequest req : snapshot) {
            if (req.settled) {
                continue;
            }
            if (req.stage == Stage.EXECUTING) {
                cancelTransportOrLegacy(req);
            }
            finishRequest(req, false, null, false);
        }
        active.clear();
        dialogQueue.clear();
        if (currentDialog != null) {
            DialogHandle h = currentDialog.dialog;
            currentDialog.dialog = null;
            currentDialog = null;
            dismissQuietly(h);
        }
    }

    void onActivityDestroyed() {
        if (destroyed) {
            return;
        }
        destroyed = true;
        sessionEpoch++;
        seenIdsInEpoch.clear();
        sessionGrants.clear();
        List<ActiveRequest> snapshot = new ArrayList<ActiveRequest>(active.values());
        for (ActiveRequest req : snapshot) {
            if (req.settled) {
                continue;
            }
            if (req.stage == Stage.EXECUTING) {
                cancelTransportOrLegacy(req);
            }
            finishRequest(req, false, null, false);
        }
        active.clear();
        dialogQueue.clear();
        if (currentDialog != null) {
            DialogHandle h = currentDialog.dialog;
            currentDialog.dialog = null;
            currentDialog = null;
            dismissQuietly(h);
        }
    }

    void onHostResumed() {
        if (destroyed) {
            return;
        }
        policy = loadPolicySafe();
        pumpDialogQueue();
    }

    // -------------------------------------------------------------------------
    // Introspection for host/settings/tests
    // -------------------------------------------------------------------------

    ToolPolicy policySnapshot() {
        return policy;
    }

    int activeRequestCount() {
        return active.size();
    }

    String sessionGrantsJson() {
        return ToolPolicy.encodeSessionGrantsJson(sessionGrants);
    }

    // -------------------------------------------------------------------------
    // Dialog serialization
    // -------------------------------------------------------------------------

    private void pumpDialogQueue() {
        if (destroyed) {
            return;
        }
        while (currentDialog == null) {
            ActiveRequest req = dialogQueue.pollFirst();
            if (req == null) {
                return;
            }
            if (!isActive(req) || req.settled) {
                continue;
            }
            if (req.stage != Stage.APPROVAL && req.stage != Stage.ASK_USER) {
                continue;
            }
            if (!host.isForegroundForActiveDialog()) {
                finishRequest(req, false,
                        req.legacy
                                ? "应用未处于前台活跃状态，已取消 Linux 命令审批。"
                                : "应用未处于前台活跃状态，已取消工具调用审批。",
                        true);
                continue;
            }
            currentDialog = req;
            if (req.stage == Stage.ASK_USER) {
                showAskUserDialog(req);
            } else {
                showApprovalDialog(req);
            }
            if (currentDialog != null) {
                return;
            }
        }
    }

    private void showApprovalDialog(final ActiveRequest req) {
        ToolApprovalPresenter.ApprovalContent content =
                ToolApprovalPresenter.present(req.tool, req.args, policy, req.legacy);
        final long token = req.token;
        Runnable onOnce = new Runnable() {
            @Override
            public void run() {
                onDialogChoice(req, token, null);
            }
        };
        Runnable onSession = new Runnable() {
            @Override
            public void run() {
                onDialogChoice(req, token, ToolPolicy.Grant.SESSION);
            }
        };
        Runnable onPermanent = new Runnable() {
            @Override
            public void run() {
                onDialogChoice(req, token, ToolPolicy.Grant.PERMANENT);
            }
        };
        Runnable onReject = new Runnable() {
            @Override
            public void run() {
                onDialogRejected(req, token);
            }
        };
        Runnable onCancel = new Runnable() {
            @Override
            public void run() {
                onDialogCancelled(req, token);
            }
        };
        DialogHandle handle;
        try {
            handle = host.showApprovalDialog(content, onOnce, onSession, onPermanent,
                    onReject, onCancel);
        } catch (Throwable t) {
            handle = null;
        }
        if (!isActive(req)) {
            dismissQuietly(handle);
            if (currentDialog == req) {
                currentDialog = null;
            }
            return;
        }
        if (currentDialog != req) {
            dismissQuietly(handle);
            return;
        }
        if (handle == null) {
            currentDialog = null;
            finishRequest(req, false, ToolErrors.mapDialogFailure(req.legacy), true);
            return;
        }
        req.dialog = handle;
    }

    private void showAskUserDialog(final ActiveRequest req) {
        String question = stringArg(req.args, "question", "");
        List<String> options = stringListArg(req.args, "options");
        final long token = req.token;
        AskUserCallback callback = new AskUserCallback() {
            @Override
            public void onAnswered(String answer) {
                onAskUserAnswered(req, token, answer);
            }

            @Override
            public void onCancelled() {
                onAskUserCancelled(req, token);
            }
        };
        DialogHandle handle;
        try {
            handle = host.showAskUserDialog(question, options, callback);
        } catch (Throwable t) {
            handle = null;
        }
        if (!isActive(req)) {
            dismissQuietly(handle);
            if (currentDialog == req) {
                currentDialog = null;
            }
            return;
        }
        if (currentDialog != req) {
            dismissQuietly(handle);
            return;
        }
        if (handle == null) {
            currentDialog = null;
            finishRequest(req, false, "无法显示原生提问弹窗。", true);
            return;
        }
        req.dialog = handle;
    }

    private boolean isCurrentDialog(ActiveRequest req) {
        return req != null && req == currentDialog && !req.settled
                && active.get(req.id) == req;
    }

    private void onDialogChoice(ActiveRequest req, long token, ToolPolicy.Grant grant) {
        if (destroyed || req == null || req.token != token || !isCurrentDialog(req)) {
            return;
        }
        if (!host.isForegroundForActiveDialog()) {
            finishCurrentDialog(req, false,
                    req.legacy
                            ? "应用已离开前台，已取消 Linux 命令审批。"
                            : "应用已离开前台，已取消工具调用审批。");
            pumpDialogQueue();
            return;
        }
        DialogHandle handle = req.dialog;
        req.dialog = null;
        currentDialog = null;
        if (grant != null && !ToolCatalog.isAlwaysConfirm(req.tool)) {
            if (grant == ToolPolicy.Grant.SESSION) {
                sessionGrants.put(req.tool, ToolPolicy.Grant.SESSION);
            } else if (grant == ToolPolicy.Grant.PERMANENT) {
                policy = policy.withPermanentGrant(req.tool);
                savePolicySafe(policy);
            }
        }
        dismissQuietly(handle);
        proceed(req);
        pumpDialogQueue();
    }

    private void onDialogRejected(ActiveRequest req, long token) {
        if (destroyed || req == null || req.token != token || !isCurrentDialog(req)) {
            return;
        }
        finishCurrentDialog(req, false,
                req.legacy ? "用户已拒绝执行该 Linux 命令。" : ToolErrors.REJECTED_ERROR);
        pumpDialogQueue();
    }

    private void onDialogCancelled(ActiveRequest req, long token) {
        if (destroyed || req == null || req.token != token || !isCurrentDialog(req)) {
            return;
        }
        finishCurrentDialog(req, false,
                req.legacy ? "已取消 Linux 命令审批。" : "已取消本次工具调用审批。");
        pumpDialogQueue();
    }

    private void onAskUserAnswered(ActiveRequest req, long token, String answer) {
        if (destroyed || req == null || req.token != token || !isCurrentDialog(req)) {
            return;
        }
        if (answer == null) {
            finishCurrentDialog(req, false, "已取消回答。");
            pumpDialogQueue();
            return;
        }
        int bytes = ToolArgumentValidator.utf8Size(answer);
        if (bytes < 0 || bytes > MAX_ANSWER_UTF8_BYTES) {
            finishCurrentDialog(req, false, "回答内容过长或编码无效。");
            pumpDialogQueue();
            return;
        }
        DialogHandle handle = req.dialog;
        req.dialog = null;
        currentDialog = null;
        dismissQuietly(handle);
        finishRequest(req, true, "{\"answer\":" + MiniJson.quote(answer) + "}", true);
        pumpDialogQueue();
    }

    private void onAskUserCancelled(ActiveRequest req, long token) {
        if (destroyed || req == null || req.token != token || !isCurrentDialog(req)) {
            return;
        }
        finishCurrentDialog(req, false, "已取消回答。");
        pumpDialogQueue();
    }

    private void finishCurrentDialog(ActiveRequest req, boolean success, String payload) {
        DialogHandle handle = req.dialog;
        req.dialog = null;
        currentDialog = null;
        dismissQuietly(handle);
        finishRequest(req, success, payload, true);
    }

    // -------------------------------------------------------------------------
    // Execution
    // -------------------------------------------------------------------------

    private ActiveRequest newRequest(String id, String tool, boolean legacy,
                                     ToolArgumentValidator.Result vr, boolean legacyFlag) {
        int timeout = legacyFlag
                ? Math.min(policy.timeoutSeconds, LinuxApprovalPolicy.TIMEOUT_SECONDS)
                : policy.timeoutSeconds;
        return new ActiveRequest(id, tool, legacy, vr.args, vr.canonicalArgsJson,
                ++nextToken, sessionEpoch, timeout);
    }

    private void proceed(final ActiveRequest req) {
        if (!isActive(req) || req.settled) {
            return;
        }
        if (!req.legacy && ToolCatalog.IMPORT_FILE.equals(req.tool)) {
            req.stage = Stage.SAF_IMPORT;
            String err;
            try {
                err = host.launchSafImport(req.id);
            } catch (Throwable t) {
                err = "无法打开系统文件选择器。";
            }
            if (err != null) {
                finishRequest(req, false,
                        ToolErrors.sanitize(err, "无法打开系统文件选择器。"), true);
            }
            return;
        }
        if (!hasExecutionSlot()) {
            finishRequest(req, false, "同时运行的工具过多，请稍后重试。", true);
            return;
        }
        startExecution(req);
    }

    private boolean hasExecutionSlot() {
        int count = 0;
        for (ActiveRequest req : active.values()) {
            if (!req.settled && req.stage == Stage.EXECUTING) {
                count++;
            }
        }
        return count < MAX_CONCURRENT_EXECUTIONS;
    }

    private void startExecution(final ActiveRequest req) {
        req.stage = Stage.EXECUTING;
        long graceSeconds = req.legacy
                ? LEGACY_TIMEOUT_GRACE_SECONDS
                : WORKSPACE_TIMEOUT_GRACE_SECONDS;
        long delayMs = (req.timeoutSeconds + graceSeconds) * 1000L;
        try {
            req.timeout = host.schedule(delayMs, new Runnable() {
                @Override
                public void run() {
                    onTimeout(req);
                }
            });
        } catch (Throwable ignored) {
            req.timeout = null;
        }
        try {
            host.executeBackground(new Runnable() {
                @Override
                public void run() {
                    runWorker(req);
                }
            });
        } catch (Throwable t) {
            finishRequest(req, false, "无法启动工具后台任务，请重试。", true);
            pumpDialogQueue();
        }
    }

    private void runWorker(ActiveRequest req) {
        String resultJson = null;
        Throwable error = null;
        try {
            if (req.legacy) {
                legacyBackend.ensureEnvironment();
                Object commandObj = req.args.get("command");
                String command = commandObj instanceof String ? (String) commandObj : "";
                String raw = legacyBackend.runCommand(command, req.timeoutSeconds);
                String capped = LinuxApprovalPolicy.capOutputUtf8PreserveTail(
                        raw, LinuxApprovalPolicy.MAX_OUTPUT_UTF8_BYTES);
                resultJson = MiniJson.quote(capped);
            } else if (req.importFile) {
                resultJson = transport.workspace(
                        req.id, ToolCatalog.WRITE_FILE, req.canonicalArgsJson,
                        req.timeoutSeconds);
            } else if (ToolCatalog.EXPORT_FILE.equals(req.tool)) {
                String readArgs = buildExportReadArgs(req.canonicalPath);
                resultJson = transport.workspace(
                        req.id, ToolCatalog.READ_FILE, readArgs, req.timeoutSeconds);
            } else {
                resultJson = transport.workspace(
                        req.id, req.tool, req.canonicalArgsJson, req.timeoutSeconds);
            }
        } catch (Throwable t) {
            error = t;
        }
        final String finalResult = resultJson;
        final Throwable finalError = error;
        host.postToMain(new Runnable() {
            @Override
            public void run() {
                onWorkerFinished(req, finalResult, finalError);
            }
        });
    }

    private static String buildExportReadArgs(String path) {
        Map<String, Object> args = new LinkedHashMap<String, Object>();
        args.put("path", path);
        args.put("offset", Integer.valueOf(0));
        args.put("limit", Integer.valueOf(ToolArgumentValidator.MAX_READ_LIMIT));
        return MiniJson.stringify(args);
    }

    private void onWorkerFinished(ActiveRequest req, String resultJson, Throwable error) {
        if (!isActive(req) || req.settled || req.stage != Stage.EXECUTING) {
            return;
        }
        if (error != null) {
            finishRequest(req, false,
                    ToolErrors.mapExecutionError(error, false), true);
            pumpDialogQueue();
            return;
        }
        if (req.legacy) {
            if (resultJson == null) {
                finishRequest(req, false, "Linux 命令执行失败，请重试。", true);
            } else {
                finishRequest(req, true, resultJson, true);
            }
            pumpDialogQueue();
            return;
        }
        Map<String, Object> resultObj;
        try {
            resultObj = MiniJson.parseObject(resultJson == null ? "" : resultJson);
        } catch (MiniJson.JsonException e) {
            finishRequest(req, false, "Miuin Runtime 返回了无效的工具结果。", true);
            pumpDialogQueue();
            return;
        }
        if (req.importFile) {
            Map<String, Object> value = new LinkedHashMap<String, Object>();
            value.put("path", req.canonicalPath);
            value.put("size", Integer.valueOf(req.importSize));
            finishRequest(req, true, MiniJson.stringify(value), true);
            pumpDialogQueue();
            return;
        }
        if (ToolCatalog.EXPORT_FILE.equals(req.tool)) {
            handleExportReadFinished(req, resultObj);
            pumpDialogQueue();
            return;
        }
        String canonical;
        try {
            canonical = MiniJson.stringify(resultObj);
        } catch (Throwable t) {
            finishRequest(req, false, "工具结果序列化失败。", true);
            pumpDialogQueue();
            return;
        }
        if (ToolArgumentValidator.utf8Bytes(canonical) > MAX_RESULT_JSON_UTF8_BYTES) {
            finishRequest(req, false, "工具结果过大，已拒绝。", true);
            pumpDialogQueue();
            return;
        }
        finishRequest(req, true, canonical, true);
        pumpDialogQueue();
    }

    private void handleExportReadFinished(ActiveRequest req, Map<String, Object> readObj) {
        Object textObj = readObj.get("text");
        if (!(textObj instanceof String)) {
            finishRequest(req, false, "无法读取待导出文件。", true);
            return;
        }
        String text = (String) textObj;
        int bytes = ToolArgumentValidator.utf8Size(text);
        if (readObj.get("nextOffset") != null
                || bytes < 0
                || bytes > ToolArgumentValidator.MAX_TEXT_UTF8_BYTES) {
            finishRequest(req, false,
                    "待导出文件超过 64 KiB UTF-8 限制或内容无效，已取消导出。", true);
            return;
        }
        cancelTimeout(req);
        req.stage = Stage.SAF_EXPORT;
        String suggested = suggestedExportName(req.canonicalPath);
        String err;
        try {
            err = host.launchSafExport(req.id, suggested, text);
        } catch (Throwable t) {
            err = "无法打开系统保存面板。";
        }
        if (err != null) {
            finishRequest(req, false,
                    ToolErrors.sanitize(err, "无法打开系统保存面板。"), true);
        }
    }

    private static String suggestedExportName(String workspacePath) {
        if (workspacePath == null) {
            return "export.txt";
        }
        int slash = workspacePath.lastIndexOf('/');
        String base = slash >= 0 ? workspacePath.substring(slash + 1) : workspacePath;
        StringBuilder sb = new StringBuilder(base.length());
        for (int i = 0; i < base.length(); i++) {
            char c = base.charAt(i);
            if (c < 0x20 || c == 0x7F || c == '/' || c == '\\' || c == ':' || c == '*'
                    || c == '?' || c == '"' || c == '<' || c == '>' || c == '|') {
                sb.append('_');
            } else {
                sb.append(c);
            }
        }
        String safe = sb.toString().trim();
        if (safe.isEmpty() || safe.startsWith(".")) {
            return "export.txt";
        }
        if (safe.length() > 120) {
            safe = safe.substring(0, 120);
        }
        return safe;
    }

    private void onTimeout(ActiveRequest req) {
        if (!isActive(req) || req.settled || req.stage != Stage.EXECUTING) {
            return;
        }
        req.cancelled = true;
        cancelTransportOrLegacy(req);
        String msg = req.legacy
                ? "Linux 命令执行超时（超过 60 秒），已终止进程。"
                : "工具执行超时（超过 " + req.timeoutSeconds + " 秒），已请求取消。";
        finishRequest(req, false, msg, true);
        pumpDialogQueue();
    }

    // -------------------------------------------------------------------------
    // Settlement & helpers
    // -------------------------------------------------------------------------

    private boolean isActive(ActiveRequest req) {
        return req != null && active.get(req.id) == req && !req.settled;
    }

    private void finishRequest(ActiveRequest req, boolean success, String payload,
                               boolean deliver) {
        if (req == null || req.settled) {
            return;
        }
        req.settled = true;
        cancelTimeout(req);
        DialogHandle handle = req.dialog;
        req.dialog = null;
        if (currentDialog == req) {
            currentDialog = null;
        }
        dialogQueue.remove(req);
        active.remove(req.id);
        if (handle != null) {
            dismissQuietly(handle);
        }
        recordSeenId(req.id, req.epoch);
        if (deliver && !destroyed && req.epoch == sessionEpoch) {
            if (success) {
                host.deliverSuccess(req.id, payload == null ? "{}" : payload);
            } else {
                host.deliverError(req.id,
                        ToolErrors.sanitize(payload, ToolErrors.DEFAULT_APPROVAL_ERROR));
            }
        }
    }

    private void cancelTimeout(ActiveRequest req) {
        if (req.timeout != null) {
            try {
                req.timeout.cancel();
            } catch (Throwable ignored) {
            }
            req.timeout = null;
        }
    }

    private void cancelTransportOrLegacy(ActiveRequest req) {
        if (req.legacy) {
            try {
                legacyBackend.cancelActiveCommand();
            } catch (Throwable ignored) {
            }
        } else {
            try {
                transport.cancelWorkspace(req.id);
            } catch (Throwable ignored) {
            }
        }
    }

    private ActiveRequest findActiveByTool(String tool) {
        for (ActiveRequest req : active.values()) {
            if (!req.settled && req.tool.equals(tool)) {
                return req;
            }
        }
        return null;
    }

    private void recordSeenId(String id, long requestEpoch) {
        if (id == null || requestEpoch != sessionEpoch) {
            return;
        }
        seenIdsInEpoch.remove(id);
        seenIdsInEpoch.add(id);
        while (seenIdsInEpoch.size() > MAX_SEEN_IDS_PER_EPOCH) {
            Iterator<String> it = seenIdsInEpoch.iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
            } else {
                break;
            }
        }
    }

    private ToolPolicy loadPolicySafe() {
        try {
            ToolPolicy loaded = repository.load();
            return loaded != null ? loaded : ToolPolicy.defaults();
        } catch (Throwable t) {
            return ToolPolicy.defaults();
        }
    }

    private void savePolicySafe(ToolPolicy next) {
        try {
            repository.save(next);
        } catch (Throwable ignored) {
        }
    }

    private String buildPolicyJson() {
        return ToolPolicy.toPublicJson(policy, sessionGrants, host.isRuntimeReady());
    }

    private static void dismissQuietly(DialogHandle handle) {
        if (handle != null) {
            try {
                handle.dismiss();
            } catch (Throwable ignored) {
            }
        }
    }

    private static String stringArg(Map<String, Object> args, String key, String fallback) {
        if (args == null) {
            return fallback;
        }
        Object value = args.get(key);
        return value instanceof String ? (String) value : fallback;
    }

    @SuppressWarnings("unchecked")
    private static List<String> stringListArg(Map<String, Object> args, String key) {
        if (args == null) {
            return null;
        }
        Object value = args.get(key);
        if (!(value instanceof List)) {
            return null;
        }
        List<Object> raw = (List<Object>) value;
        List<String> out = new ArrayList<String>(raw.size());
        for (Object item : raw) {
            if (item instanceof String) {
                out.add((String) item);
            }
        }
        return out;
    }
}
