package dev.miuin.app;

import java.io.IOException;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure-Java single-flight state machine for per-invocation native Linux command approval and
 * execution (zero {@code android.*} dependencies).
 *
 * <p>All public lifecycle and UI methods must be invoked on the host's main thread. Background
 * work runs exclusively through {@link HostBridge#executeBackground(Runnable)} and posts its
 * completion back via {@link HostBridge#postToMain(Runnable)}.
 *
 * <p>Security &amp; concurrency invariants:
 * <ul>
 *   <li>Single-flight: at most one Linux request may be awaiting approval, preparing, running,
 *       or cancelling at any time.</li>
 *   <li>Strict foreground fail-closed: requests arriving when the host is not foreground/focused
 *       are rejected without showing a dialog; pausing, destroying, or navigating cancels any
 *       active approval or running command immediately.</li>
 *   <li>No auto-approve, no retry, no persistence: every valid request requires a fresh explicit
 *       user approval click.</li>
 *   <li>Request ID &amp; stale callback guarding: duplicate active IDs are ignored without
 *       disturbing the in-flight request; previously settled IDs within the same page epoch are
 *       rejected; monotonic request tokens and page epochs drop stale dialog and worker
 *       callbacks.</li>
 * </ul>
 */
final class LinuxApprovalController {

    private static final int MAX_SEEN_IDS_PER_EPOCH = 512;

    enum State {
        IDLE,
        AWAITING_APPROVAL,
        PREPARING,
        RUNNING,
        CANCELLING
    }

    interface DialogHandle {
        void dismiss();
    }

    interface HostBridge {
        /**
         * Returns {@code true} only when the Activity is resumed, visible, focused, not finishing
         * or destroyed, has an active WebView, and has no competing system dialog in flight.
         */
        boolean isForegroundForNewApproval();

        /**
         * Returns {@code true} only when the Activity is still resumed, not finishing or
         * destroyed, and has an active WebView while the approval dialog itself holds focus.
         */
        boolean isForegroundForActiveDialog();

        /**
         * Shows the native modal approval dialog for {@code exactCommand}. Returns {@code null}
         * (or throws) if the dialog cannot be displayed, which fails closed.
         */
        DialogHandle showApprovalDialog(
                String exactCommand,
                int utf8Bytes,
                Runnable onApprove,
                Runnable onReject,
                Runnable onCancel
        );

        void deliverSuccess(String id, String output);

        void deliverError(String id, String errorMessage);

        void postToMain(Runnable task);

        void executeBackground(Runnable task);
    }

    interface LinuxBackend {
        void ensureEnvironment() throws IOException;

        String runCommand(String command, int timeoutSeconds) throws IOException;

        void cancelActiveCommand();
    }

    private static final class ActiveRequest {
        final String requestId;
        final String command;
        final long token;
        final long sessionEpoch;
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        DialogHandle dialogHandle;
        boolean settled;

        ActiveRequest(String requestId, String command, long token, long sessionEpoch) {
            this.requestId = requestId;
            this.command = command;
            this.token = token;
            this.sessionEpoch = sessionEpoch;
        }
    }

    private final HostBridge host;
    private final LinuxBackend backend;

    private State state = State.IDLE;
    private ActiveRequest activeRequest = null;
    private long sessionEpoch = 1L;
    private long nextToken = 0L;
    private boolean destroyed = false;

    private final LinkedHashSet<String> seenIdsInEpoch = new LinkedHashSet<String>();

    LinuxApprovalController(HostBridge host, LinuxBackend backend) {
        if (host == null) {
            throw new IllegalArgumentException("host must not be null");
        }
        if (backend == null) {
            throw new IllegalArgumentException("backend must not be null");
        }
        this.host = host;
        this.backend = backend;
    }

    State getState() {
        return state;
    }

    String getActiveRequestId() {
        return activeRequest != null ? activeRequest.requestId : null;
    }

    long getSessionEpoch() {
        return sessionEpoch;
    }

    /**
     * Handles an incoming {@code MiuinHost.linux(id, command)} call on the main thread.
     */
    void submitRequest(String id, String command) {
        if (destroyed) {
            return;
        }
        if (!LinuxApprovalPolicy.isValidGeneralId(id)) {
            return;
        }
        if (!LinuxApprovalPolicy.isValidLinuxId(id)) {
            host.deliverError(id, "Linux 请求编号无效，必须以 linux- 开头。");
            return;
        }

        // Guard active request ID before delivering any error so a duplicate submit with the
        // currently active ID can never spoof or abort the in-flight request.
        if (activeRequest != null && id.equals(activeRequest.requestId)) {
            return;
        }

        if (seenIdsInEpoch.contains(id)) {
            host.deliverError(id, "Linux 请求编号已使用，请勿重复提交。");
            return;
        }

        LinuxApprovalPolicy.ValidationResult validation =
                LinuxApprovalPolicy.validateCommand(command);
        if (!validation.valid) {
            host.deliverError(id, validation.errorMessage);
            return;
        }

        if (!host.isForegroundForNewApproval()) {
            host.deliverError(id, "应用未处于前台活跃状态，已拒绝 Linux 命令审批。");
            return;
        }

        if (state != State.IDLE || activeRequest != null) {
            if (state == State.CANCELLING) {
                host.deliverError(id, "上一条 Linux 命令正在停止，请稍后再试。");
            } else {
                host.deliverError(id, "已有 Linux 命令正在审批或执行中，请等待当前任务完成。");
            }
            return;
        }

        final long token = ++nextToken;
        final ActiveRequest req =
                new ActiveRequest(id, validation.command, token, sessionEpoch);
        activeRequest = req;
        state = State.AWAITING_APPROVAL;

        final Runnable approveAction = new Runnable() {
            @Override
            public void run() {
                onUserApproved(token);
            }
        };
        final Runnable rejectAction = new Runnable() {
            @Override
            public void run() {
                onUserRejected(token);
            }
        };
        final Runnable cancelAction = new Runnable() {
            @Override
            public void run() {
                onDialogCancelled(token);
            }
        };

        DialogHandle handle = null;
        try {
            handle = host.showApprovalDialog(
                    req.command,
                    validation.utf8Bytes,
                    approveAction,
                    rejectAction,
                    cancelAction
            );
        } catch (Throwable ignored) {
            handle = null;
        }

        // Handle synchronous callback or failure to display dialog.
        if (activeRequest != req || state != State.AWAITING_APPROVAL) {
            if (handle != null && req.dialogHandle == null) {
                dismissQuietly(handle);
            }
            return;
        }

        if (handle == null) {
            req.settled = true;
            recordSeenId(req.requestId, req.sessionEpoch);
            activeRequest = null;
            state = State.IDLE;
            if (!destroyed && req.sessionEpoch == sessionEpoch) {
                host.deliverError(req.requestId, "无法显示原生审批弹窗，已拒绝本次 Linux 命令。");
            }
            return;
        }

        req.dialogHandle = handle;
    }

    void onUserApproved(long token) {
        if (destroyed || activeRequest == null || activeRequest.token != token) {
            return;
        }
        if (state != State.AWAITING_APPROVAL || activeRequest.settled) {
            return;
        }
        final ActiveRequest req = activeRequest;
        if (req.sessionEpoch != sessionEpoch) {
            dismissAndClearApproval(req);
            return;
        }
        if (!host.isForegroundForActiveDialog()) {
            cancelActiveInternal("应用已离开前台，已取消 Linux 命令审批。", true);
            return;
        }

        DialogHandle handle = req.dialogHandle;
        req.dialogHandle = null;
        state = State.PREPARING;
        dismissQuietly(handle);

        try {
            host.executeBackground(new Runnable() {
                @Override
                public void run() {
                    runApprovedCommandOnWorker(req);
                }
            });
        } catch (Throwable ignored) {
            req.cancelled.set(true);
            req.settled = true;
            recordSeenId(req.requestId, req.sessionEpoch);
            activeRequest = null;
            state = State.IDLE;
            if (!destroyed && req.sessionEpoch == sessionEpoch) {
                host.deliverError(req.requestId, "无法启动 Linux 后台执行任务，请重试。");
            }
        }
    }

    void onUserRejected(long token) {
        if (destroyed || activeRequest == null || activeRequest.token != token) {
            return;
        }
        if (state != State.AWAITING_APPROVAL || activeRequest.settled) {
            return;
        }
        final ActiveRequest req = activeRequest;
        boolean shouldDeliver = req.sessionEpoch == sessionEpoch;
        req.cancelled.set(true);
        req.settled = true;
        DialogHandle handle = req.dialogHandle;
        req.dialogHandle = null;
        recordSeenId(req.requestId, req.sessionEpoch);
        activeRequest = null;
        state = State.IDLE;
        dismissQuietly(handle);

        if (shouldDeliver) {
            host.deliverError(req.requestId, "用户已拒绝执行该 Linux 命令。");
        }
    }

    void onDialogCancelled(long token) {
        if (activeRequest == null || activeRequest.token != token) {
            return;
        }
        if (state != State.AWAITING_APPROVAL || activeRequest.settled) {
            return;
        }
        cancelActiveInternal("已取消 Linux 命令审批。", true);
    }

    /**
     * Cancels the active Linux request if its ID matches {@code id}. Unknown or stale IDs are
     * safely ignored.
     */
    void cancelById(String id) {
        if (destroyed || !LinuxApprovalPolicy.isValidLinuxId(id)) {
            return;
        }
        if (activeRequest == null || !id.equals(activeRequest.requestId)) {
            return;
        }
        if (state == State.AWAITING_APPROVAL) {
            cancelActiveInternal("已取消 Linux 命令审批。", true);
        } else {
            cancelActiveInternal("已取消本次 Linux 命令执行。", true);
        }
    }

    /**
     * Called when the host Activity leaves the foreground (onPause / onStop). Fails closed by
     * cancelling any pending approval dialog or running Linux command.
     */
    void onActivityPaused() {
        if (activeRequest == null) {
            return;
        }
        if (state == State.AWAITING_APPROVAL) {
            cancelActiveInternal("应用已离开前台，已取消 Linux 命令审批。", true);
        } else if (state == State.PREPARING || state == State.RUNNING) {
            cancelActiveInternal("应用已离开前台，已取消本次 Linux 命令执行。", true);
        }
    }

    /**
     * Called when the WebView navigates, reloads, or crashes/recreates. Advances the session
     * epoch, cancels any active approval or execution, and suppresses stale callbacks.
     */
    void onPageNavigationOrReset() {
        sessionEpoch++;
        seenIdsInEpoch.clear();
        if (activeRequest != null) {
            cancelActiveInternal(null, false);
        }
    }

    /**
     * Called on Activity destruction. Dismisses any dialog, cancels any active Linux command,
     * and permanently blocks future submissions and callbacks.
     */
    void onActivityDestroyed() {
        destroyed = true;
        sessionEpoch++;
        seenIdsInEpoch.clear();
        if (activeRequest != null) {
            cancelActiveInternal(null, false);
        }
    }

    private void runApprovedCommandOnWorker(final ActiveRequest req) {
        if (req.cancelled.get() || Thread.currentThread().isInterrupted()) {
            postWorkerFinished(req.token, null, null, true, false);
            return;
        }

        try {
            backend.ensureEnvironment();
        } catch (Throwable t) {
            postWorkerFinished(req.token, null, t, false, true);
            return;
        }

        if (req.cancelled.get() || Thread.currentThread().isInterrupted()) {
            postWorkerFinished(req.token, null, null, true, false);
            return;
        }

        host.postToMain(new Runnable() {
            @Override
            public void run() {
                if (!destroyed
                        && activeRequest == req
                        && state == State.PREPARING
                        && !req.cancelled.get()) {
                    state = State.RUNNING;
                }
            }
        });

        String cappedOutput = null;
        Throwable runError = null;
        try {
            String rawOutput = backend.runCommand(req.command, LinuxApprovalPolicy.TIMEOUT_SECONDS);
            cappedOutput = LinuxApprovalPolicy.capOutputUtf8PreserveTail(
                    rawOutput,
                    LinuxApprovalPolicy.MAX_OUTPUT_UTF8_BYTES
            );
        } catch (Throwable t) {
            runError = t;
        }

        postWorkerFinished(req.token, cappedOutput, runError, false, false);
    }

    private void postWorkerFinished(
            final long token,
            final String cappedOutput,
            final Throwable error,
            final boolean abortedBeforeRun,
            final boolean isInstallError
    ) {
        try {
            host.postToMain(new Runnable() {
                @Override
                public void run() {
                    onBackgroundFinished(token, cappedOutput, error, abortedBeforeRun, isInstallError);
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private void onBackgroundFinished(
            long token,
            String cappedOutput,
            Throwable error,
            boolean abortedBeforeRun,
            boolean isInstallError
    ) {
        if (activeRequest == null || activeRequest.token != token) {
            return;
        }
        final ActiveRequest req = activeRequest;
        activeRequest = null;
        state = State.IDLE;
        recordSeenId(req.requestId, req.sessionEpoch);

        if (req.settled || destroyed || req.sessionEpoch != sessionEpoch) {
            return;
        }
        req.settled = true;

        if (abortedBeforeRun || req.cancelled.get()) {
            host.deliverError(req.requestId, "已取消本次 Linux 命令执行。");
            return;
        }
        if (error != null) {
            String errMsg;
            if (error instanceof RuntimeRemoteException) {
                errMsg = ((RuntimeRemoteException) error).userMessage;
            } else {
                errMsg = isInstallError
                        ? LinuxApprovalPolicy.mapInstallError(error, false)
                        : LinuxApprovalPolicy.mapExecutionError(error, false);
            }
            host.deliverError(req.requestId, errMsg);
            return;
        }
        host.deliverSuccess(req.requestId, cappedOutput != null ? cappedOutput : "");
    }

    private void cancelActiveInternal(String errorMessage, boolean deliverToCurrentEpoch) {
        final ActiveRequest req = activeRequest;
        if (req == null) {
            return;
        }

        if (state == State.AWAITING_APPROVAL) {
            req.cancelled.set(true);
            DialogHandle handle = req.dialogHandle;
            req.dialogHandle = null;
            boolean shouldDeliver = deliverToCurrentEpoch
                    && errorMessage != null
                    && !req.settled
                    && !destroyed
                    && req.sessionEpoch == sessionEpoch;
            req.settled = true;
            recordSeenId(req.requestId, req.sessionEpoch);
            activeRequest = null;
            state = State.IDLE;
            dismissQuietly(handle);

            if (shouldDeliver) {
                host.deliverError(req.requestId, errorMessage);
            }
            return;
        }

        if (state == State.PREPARING || state == State.RUNNING) {
            req.cancelled.set(true);
            boolean shouldDeliver = deliverToCurrentEpoch
                    && errorMessage != null
                    && !req.settled
                    && !destroyed
                    && req.sessionEpoch == sessionEpoch;
            req.settled = true;
            recordSeenId(req.requestId, req.sessionEpoch);

            if (destroyed) {
                activeRequest = null;
                state = State.IDLE;
            } else {
                state = State.CANCELLING;
            }

            try {
                backend.cancelActiveCommand();
            } catch (Throwable ignored) {
            }

            if (shouldDeliver) {
                host.deliverError(req.requestId, errorMessage);
            }
            return;
        }

        if (state == State.CANCELLING) {
            req.cancelled.set(true);
            req.settled = true;
            if (destroyed) {
                activeRequest = null;
                state = State.IDLE;
            }
            try {
                backend.cancelActiveCommand();
            } catch (Throwable ignored) {
            }
        }
    }

    private void dismissAndClearApproval(ActiveRequest req) {
        req.cancelled.set(true);
        req.settled = true;
        DialogHandle handle = req.dialogHandle;
        req.dialogHandle = null;
        if (activeRequest == req) {
            activeRequest = null;
            state = State.IDLE;
        }
        dismissQuietly(handle);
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

    private static void dismissQuietly(DialogHandle handle) {
        if (handle != null) {
            try {
                handle.dismiss();
            } catch (Throwable ignored) {
            }
        }
    }
}
