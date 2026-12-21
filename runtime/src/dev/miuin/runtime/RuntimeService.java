package dev.miuin.runtime;

import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.Build;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Exported Binder service of the optional Miuin Runtime package.
 *
 * <p>Security invariants:
 * <ul>
 *   <li>Zero {@code uses-permission}: no INTERNET, no storage, no background keep-alive.</li>
 *   <li>Android enforces the manifest signature permission at bind time.
 *       Every protocol transaction verifies {@link Binder#getCallingUid()} against the
 *       single same-signature {@code dev.miuin.app} package via {@link SignatureTrust}.</li>
 *   <li>Never accepts commands from Intents; only authenticated Binder transactions.</li>
 *   <li>Single-flight execution, non-blocking cancel, legacy 60s timeout/8 KiB output contract,
 *       plus negotiated typed workspace tools (minor version 1, workspace feature bit).</li>
 *   <li>Workspace tools are pure-Java, path-confined to {@code filesDir/linux/workspace}, bounded,
 *       and serialized with the UI runner through {@link RuntimeExecutionGate}.</li>
 *   <li>Never initiates model or network requests; has no network permission at all.</li>
 *   <li>All data lives under this package's own {@code filesDir/linux}; never touches or migrates
 *       any other package's workspace (including preview02's {@code dev.miuin.linuxlab}).</li>
 * </ul>
 */
public final class RuntimeService extends Service {

    private final Object runLock = new Object();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile String activeRequestId = null;
    private volatile CancelFlag activeCancelFlag = null;
    private volatile LinuxRunner runner;
    private volatile RuntimeWorkspaceTools workspaceTools;
    private Binder binder;

    /** Mutable cancel flag shared with the in-flight run before/while it launches. */
    private static final class CancelFlag {
        volatile boolean cancelRequested = false;
    }

    private final class AndroidCommandExecutor implements RuntimeWorkspaceTools.CommandExecutor {
        private final LinuxRunner target;

        AndroidCommandExecutor(LinuxRunner target) {
            this.target = target;
        }

        @Override
        public String run(String guestCommand, int timeoutSeconds) throws java.io.IOException {
            LinuxRunner r = target;
            if (r == null) {
                throw new java.io.IOException("runner unavailable");
            }
            return r.run(guestCommand, timeoutSeconds);
        }

        @Override
        public void cancel() {
            LinuxRunner r = target;
            if (r != null) {
                try {
                    r.cancel();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        runner = new LinuxRunner(getApplicationContext());
        RuntimeWorkspaceTools tools = null;
        try {
            RuntimeWorkspace workspace = new RuntimeWorkspace(
                    LinuxInstaller.getWorkspaceDir(getApplicationContext()));
            File guestTmp = new File(
                    LinuxInstaller.getRootfsDir(getApplicationContext()), "tmp");
            tools = new RuntimeWorkspaceTools(
                    workspace,
                    guestTmp,
                    new AndroidCommandExecutor(runner),
                    new RuntimeWorkspaceTools.EnvironmentProbe() {
                        @Override
                        public boolean environmentInstalled() {
                            try {
                                return LinuxInstaller.isInstalled(getApplicationContext());
                            } catch (Throwable t) {
                                return false;
                            }
                        }

                        @Override
                        public String runtimeVersion() {
                            return getRuntimeVersionName() + " (" + getRuntimeVersionCode() + ")";
                        }
                    });
        } catch (Throwable t) {
            tools = null;
        }
        workspaceTools = tools;
        binder = new ServiceBinder();
    }

    @Override
    public IBinder onBind(Intent intent) {
        // Lifecycle callback on our main thread, not the client's Binder transaction.
        // Calling UID here would be our own. Authenticate in onTransact before dispatch.
        if (intent == null || !RuntimeProtocol.ACTION_BIND.equals(intent.getAction())) {
            return null;
        }
        return binder;
    }

    @Override
    public void onDestroy() {
        try {
            synchronized (runLock) {
                CancelFlag flag = activeCancelFlag;
                if (flag != null) {
                    flag.cancelRequested = true;
                }
            }
            LinuxRunner r = runner;
            if (r != null) {
                r.cancel();
            }
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    private void verifyCaller() {
        int uid = Binder.getCallingUid();
        if (!SignatureTrust.verifyCallerUid(this, uid, RuntimeProtocol.CLIENT_PACKAGE)) {
            throw new SecurityException("Caller is not the trusted Miuin app");
        }
    }

    private final class ServiceBinder extends Binder {

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            if (code != RuntimeProtocol.TX_HANDSHAKE && code != RuntimeProtocol.TX_RUN
                    && code != RuntimeProtocol.TX_CANCEL
                    && code != RuntimeProtocol.TX_WORKSPACE) {
                return super.onTransact(code, data, reply, flags);
            }
            verifyCaller();
            if (data == null || reply == null) {
                return false;
            }
            try {
                if (code == RuntimeProtocol.TX_HANDSHAKE) {
                    handleHandshake(data, reply);
                    return true;
                }
                if (code == RuntimeProtocol.TX_RUN) {
                    handleRun(data, reply);
                    return true;
                }
                if (code == RuntimeProtocol.TX_CANCEL) {
                    handleCancel(data, reply);
                    return true;
                }
                if (code == RuntimeProtocol.TX_WORKSPACE) {
                    handleWorkspace(data, reply);
                    return true;
                }
            } catch (SecurityException e) {
                throw e;
            } catch (Throwable t) {
                try {
                    reply.writeInt(RuntimeProtocol.STATUS_ERROR);
                    reply.writeString("Runtime 内部错误，请稍后重试。");
                } catch (Throwable ignored) {
                }
                return true;
            }
            return false;
        }
    }

    private void handleHandshake(Parcel data, Parcel reply) {
        data.enforceInterface(RuntimeProtocol.DESCRIPTOR);
        int clientMajor = data.readInt();
        int clientMinor = data.readInt();
        int clientFeatures = data.readInt();
        int result;
        if (!RuntimeProtocol.isMajorCompatible(clientMajor)) {
            result = RuntimeProtocol.HANDSHAKE_MAJOR_MISMATCH;
        } else {
            result = RuntimeProtocol.HANDSHAKE_OK;
        }
        reply.writeInt(result);
        reply.writeInt(RuntimeProtocol.PROTOCOL_MAJOR);
        reply.writeInt(RuntimeProtocol.PROTOCOL_MINOR);
        reply.writeInt(RuntimeProtocol.SERVER_FEATURES);
        reply.writeInt(getRuntimeVersionCode());
        reply.writeString(getRuntimeVersionName());
        reply.writeInt(isEnvironmentInstalled() ? 1 : 0);
        String shaPrefix = bundledRootfsShaPrefix();
        reply.writeString(shaPrefix == null ? "" : shaPrefix);
    }

    private void handleRun(Parcel data, Parcel reply) {
        data.enforceInterface(RuntimeProtocol.DESCRIPTOR);
        String requestId = data.readString();
        String command = data.readString();
        int timeoutSeconds = data.readInt();

        if (!RuntimeProtocol.isValidRequestId(requestId)) {
            reply.writeInt(RuntimeProtocol.STATUS_ERROR);
            reply.writeString("请求编号无效。");
            return;
        }
        LinuxApprovalPolicy.ValidationResult validation =
                LinuxApprovalPolicy.validateCommand(command);
        if (!validation.valid) {
            reply.writeInt(RuntimeProtocol.STATUS_ERROR);
            reply.writeString(validation.errorMessage);
            return;
        }
        final int timeout = RuntimeProtocol.clampTimeoutSeconds(timeoutSeconds);

        final CancelFlag flag = new CancelFlag();
        synchronized (runLock) {
            if (running.get() || activeRequestId != null) {
                reply.writeInt(RuntimeProtocol.STATUS_BUSY);
                reply.writeString("已有 Linux 命令正在执行中，请等待完成或先取消。");
                return;
            }
            running.set(true);
            activeRequestId = requestId;
            activeCancelFlag = flag;
        }

        int status;
        String payload;
        try {
            boolean installed = false;
            String installError = null;
            try {
                LinuxInstaller.ensure(getApplicationContext(), null);
                installed = true;
            } catch (Throwable t) {
                installError = LinuxApprovalPolicy.mapInstallError(t, false);
            }
            if (!installed) {
                status = RuntimeProtocol.STATUS_ERROR;
                payload = installError;
            } else if (flag.cancelRequested) {
                status = RuntimeProtocol.STATUS_CANCELLED;
                payload = "已取消本次 Linux 命令执行。";
            } else {
                try {
                    LinuxRunner r = runner;
                    if (r == null) {
                        throw new java.io.IOException("runner unavailable");
                    }
                    String raw = r.run(validation.command, timeout);
                    payload = LinuxApprovalPolicy.capOutputUtf8PreserveTail(
                            raw, RuntimeProtocol.MAX_OUTPUT_UTF8_BYTES);
                    status = RuntimeProtocol.STATUS_OK;
                } catch (Throwable runError) {
                    String mapped = LinuxApprovalPolicy.mapExecutionError(runError, false);
                    String lower = (runError != null && runError.getMessage() != null)
                            ? runError.getMessage().toLowerCase(Locale.ROOT) : "";
                    if (lower.contains("cancel")) {
                        status = RuntimeProtocol.STATUS_CANCELLED;
                        payload = "已取消本次 Linux 命令执行。";
                    } else if (lower.contains("timed out") || lower.contains("timeout")) {
                        status = RuntimeProtocol.STATUS_TIMEOUT;
                        payload = mapped;
                    } else if (lower.contains("already running") || lower.contains("busy")) {
                        status = RuntimeProtocol.STATUS_BUSY;
                        payload = mapped;
                    } else {
                        status = RuntimeProtocol.STATUS_ERROR;
                        payload = mapped;
                    }
                }
            }
        } finally {
            synchronized (runLock) {
                running.set(false);
                activeRequestId = null;
                if (activeCancelFlag == flag) {
                    activeCancelFlag = null;
                }
            }
        }
        reply.writeInt(status);
        reply.writeString(payload == null ? "" : payload);
    }

    private void handleWorkspace(Parcel data, Parcel reply) {
        data.enforceInterface(RuntimeProtocol.DESCRIPTOR);
        String requestId = data.readString();
        String tool = data.readString();
        String argsJson = data.readString();
        int timeoutSeconds = data.readInt();

        if (!RuntimeProtocol.isValidRequestId(requestId)) {
            reply.writeInt(RuntimeProtocol.STATUS_ERROR);
            reply.writeString("请求编号无效。");
            return;
        }
        if (!RuntimeProtocol.isValidToolName(tool)) {
            reply.writeInt(RuntimeProtocol.STATUS_ERROR);
            reply.writeString("工具名称无效。");
            return;
        }
        if (argsJson == null) {
            reply.writeInt(RuntimeProtocol.STATUS_ERROR);
            reply.writeString("参数格式无效。");
            return;
        }
        if (argsJson.getBytes(StandardCharsets.UTF_8).length
                > RuntimeProtocol.MAX_WORKSPACE_ARGS_UTF8_BYTES) {
            reply.writeInt(RuntimeProtocol.STATUS_ERROR);
            reply.writeString("参数过大。");
            return;
        }
        final int timeout = RuntimeProtocol.clampWorkspaceTimeoutSeconds(timeoutSeconds);
        final RuntimeWorkspaceTools tools = workspaceTools;
        if (tools == null) {
            reply.writeInt(RuntimeProtocol.STATUS_ERROR);
            reply.writeString("工作区初始化失败，请重新打开 Miuin Runtime 后重试。");
            return;
        }
        final boolean executionTool =
                "execute_python".equals(tool) || "linux_shell".equals(tool);

        final CancelFlag flag = new CancelFlag();
        synchronized (runLock) {
            if (running.get() || activeRequestId != null) {
                reply.writeInt(RuntimeProtocol.STATUS_BUSY);
                reply.writeString("已有操作正在执行中，请等待完成或先取消。");
                return;
            }
            running.set(true);
            activeRequestId = requestId;
            activeCancelFlag = flag;
        }

        int status = RuntimeProtocol.STATUS_OK;
        String payload = "";
        boolean gateEntered = false;
        try {
            if (!RuntimeExecutionGate.tryEnter()) {
                status = RuntimeProtocol.STATUS_BUSY;
                payload = "已有 Linux 命令正在执行中，请稍后再试。";
            } else {
                gateEntered = true;
                if (flag.cancelRequested) {
                    status = RuntimeProtocol.STATUS_CANCELLED;
                    payload = "已取消本次操作。";
                } else {
                    String preError = null;
                    if (executionTool) {
                        try {
                            LinuxInstaller.ensure(getApplicationContext(), null);
                        } catch (Throwable installError) {
                            preError = LinuxApprovalPolicy.mapInstallError(installError, false);
                        }
                    }
                    if (preError != null) {
                        status = RuntimeProtocol.STATUS_ERROR;
                        payload = preError;
                    } else if (flag.cancelRequested) {
                        status = RuntimeProtocol.STATUS_CANCELLED;
                        payload = executionTool ? "已取消本次命令执行。" : "已取消本次操作。";
                    } else {
                        try {
                            payload = tools.handle(
                                    tool,
                                    argsJson,
                                    timeout,
                                    new RuntimeWorkspace.CancelSignal() {
                                        @Override
                                        public boolean isCancelled() {
                                            return flag.cancelRequested;
                                        }
                                    });
                            status = RuntimeProtocol.STATUS_OK;
                        } catch (WorkspaceToolException e) {
                            status = mapWorkspaceStatus(e.kind);
                            payload = e.getMessage();
                        } catch (Throwable t) {
                            status = RuntimeProtocol.STATUS_ERROR;
                            payload = "工作区操作失败，请稍后重试。";
                        }
                    }
                }
            }
        } finally {
            if (gateEntered) {
                RuntimeExecutionGate.exit();
            }
            synchronized (runLock) {
                running.set(false);
                activeRequestId = null;
                if (activeCancelFlag == flag) {
                    activeCancelFlag = null;
                }
            }
        }
        reply.writeInt(status);
        reply.writeString(payload == null ? "" : payload);
    }

    private static int mapWorkspaceStatus(WorkspaceToolException.Kind kind) {
        if (kind == WorkspaceToolException.Kind.CANCELLED) {
            return RuntimeProtocol.STATUS_CANCELLED;
        }
        if (kind == WorkspaceToolException.Kind.TIMEOUT) {
            return RuntimeProtocol.STATUS_TIMEOUT;
        }
        if (kind == WorkspaceToolException.Kind.BUSY) {
            return RuntimeProtocol.STATUS_BUSY;
        }
        return RuntimeProtocol.STATUS_ERROR;
    }

    private void handleCancel(Parcel data, Parcel reply) {
        data.enforceInterface(RuntimeProtocol.DESCRIPTOR);
        String requestId = data.readString();
        boolean matched = false;
        synchronized (runLock) {
            if (requestId != null && requestId.equals(activeRequestId)) {
                matched = true;
                CancelFlag flag = activeCancelFlag;
                if (flag != null) {
                    flag.cancelRequested = true;
                }
            }
        }
        if (matched) {
            try {
                LinuxRunner r = runner;
                if (r != null) {
                    r.cancel();
                }
            } catch (Throwable ignored) {
            }
        }
        reply.writeInt(matched ? 1 : 0);
    }

    private int getRuntimeVersionCode() {
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                return (int) getPackageManager().getPackageInfo(
                        getPackageName(), 0).getLongVersionCode();
            }
            @SuppressWarnings("deprecation")
            int code = getPackageManager().getPackageInfo(getPackageName(), 0).versionCode;
            return code;
        } catch (PackageManager.NameNotFoundException e) {
            return 0;
        }
    }

    private String getRuntimeVersionName() {
        try {
            String name = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            return name == null ? "" : name;
        } catch (PackageManager.NameNotFoundException e) {
            return "";
        }
    }

    private boolean isEnvironmentInstalled() {
        try {
            return LinuxInstaller.isInstalled(getApplicationContext());
        } catch (Throwable t) {
            return false;
        }
    }

    private String bundledRootfsShaPrefix() {
        try {
            String sha = LinuxInstaller.getBundledRootfsSha256(getApplicationContext());
            if (sha == null || sha.length() < 12) {
                return "";
            }
            return sha.substring(0, 12);
        } catch (Throwable t) {
            return "";
        }
    }
}
