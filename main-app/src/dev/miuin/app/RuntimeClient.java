package dev.miuin.app;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.TransactionTooLargeException;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Main-app client for the optional Miuin Runtime Binder service.
 *
 * <p>Security invariants:
 * <ul>
 *   <li>Verifies Runtime package existence, enabled/stopped state, and pinned signature before
 *       binding; never binds arbitrary packages.</li>
 *   <li>Uses an explicit ComponentName + dedicated action; never an implicit intent.</li>
 *   <li>Performs a protocol major/minor handshake and fails closed on mismatch.</li>
 *   <li>Handles not-installed, incompatible, denied, disabled/stopped, binder death, and
 *       bind/handshake/run timeouts with user-safe messages.</li>
 *   <li>Cancel is dispatched off the main thread; no automatic retry or command replay.</li>
 * </ul>
 */
final class RuntimeClient {

    interface StatusObserver {
        void onStatus(RuntimeStatus status);
    }

    static final class RuntimeStatus {
        final String state; // ready, not_installed, incompatible, disabled, stopped, timeout, denied, dead, error
        final String message;
        final boolean installed;
        final boolean compatible;
        final boolean ready;
        final boolean environmentInstalled;
        final String versionName;
        final int versionCode;
        final int protocolMajor;
        final int protocolMinor;
        final String rootfsShaPrefix;

        RuntimeStatus(
                String state,
                String message,
                boolean installed,
                boolean compatible,
                boolean ready,
                boolean environmentInstalled,
                String versionName,
                int versionCode,
                int protocolMajor,
                int protocolMinor,
                String rootfsShaPrefix
        ) {
            this.state = state;
            this.message = message;
            this.installed = installed;
            this.compatible = compatible;
            this.ready = ready;
            this.environmentInstalled = environmentInstalled;
            this.versionName = versionName == null ? "" : versionName;
            this.versionCode = versionCode;
            this.protocolMajor = protocolMajor;
            this.protocolMinor = protocolMinor;
            this.rootfsShaPrefix = rootfsShaPrefix == null ? "" : rootfsShaPrefix;
        }

        JSONObject toJson() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("state", state);
                obj.put("message", message);
                obj.put("installed", installed);
                obj.put("compatible", compatible);
                obj.put("ready", ready);
                obj.put("environmentInstalled", environmentInstalled);
                obj.put("versionName", versionName);
                obj.put("versionCode", versionCode);
                obj.put("protocolMajor", protocolMajor);
                obj.put("protocolMinor", protocolMinor);
                obj.put("rootfsShaPrefix", rootfsShaPrefix);
            } catch (Exception ignored) {
            }
            return obj;
        }
    }

    private static final class HandshakeInfo {
        final int major;
        final int minor;
        final int features;
        final int versionCode;
        final String versionName;
        final boolean environmentInstalled;
        final String rootfsShaPrefix;

        HandshakeInfo(int major, int minor, int features, int versionCode, String versionName,
                      boolean environmentInstalled, String rootfsShaPrefix) {
            this.major = major;
            this.minor = minor;
            this.features = features;
            this.versionCode = versionCode;
            this.versionName = versionName == null ? "" : versionName;
            this.environmentInstalled = environmentInstalled;
            this.rootfsShaPrefix = rootfsShaPrefix == null ? "" : rootfsShaPrefix;
        }
    }

    private static final class PackageCheck {
        final boolean installed;
        final boolean enabled;
        final boolean stopped;
        final boolean signatureOk;
        final String versionName;
        final int versionCode;

        PackageCheck(boolean installed, boolean enabled, boolean stopped, boolean signatureOk,
                     String versionName, int versionCode) {
            this.installed = installed;
            this.enabled = enabled;
            this.stopped = stopped;
            this.signatureOk = signatureOk;
            this.versionName = versionName == null ? "" : versionName;
            this.versionCode = versionCode;
        }
    }

    private final Context appContext;
    private final Handler mainHandler;
    private final Object connectLock = new Object();
    private final Object bindLock = new Object();
    private final ExecutorService txExecutor;
    private final ExecutorService controlExecutor;
    private final AtomicInteger requestSeq = new AtomicInteger(0);

    private IBinder service;
    private boolean binding;
    private boolean bound;
    private ServiceConnection activeConnection;
    private CountDownLatch bindLatch;
    private boolean bindFailed;
    private String bindFailureCode;
    private String bindFailureMessage;
    private HandshakeInfo handshake;
    private volatile String activeRequestId;
    private volatile IBinder activeBinder;
    private volatile String activeWorkspaceRequestId;
    private volatile IBinder activeWorkspaceBinder;
    private volatile boolean closed;

    RuntimeClient(Context context) {
        Context app = context.getApplicationContext();
        this.appContext = app != null ? app : context;
        this.mainHandler = new Handler(Looper.getMainLooper());
        this.txExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "miuin-runtime-tx");
            t.setDaemon(true);
            return t;
        });
        this.controlExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "miuin-runtime-ctl");
            t.setDaemon(true);
            return t;
        });
    }

    // -------------------------------------------------------------------------
    // Package installation / signature checks
    // -------------------------------------------------------------------------

    private PackageCheck checkPackage() {
        PackageManager pm = appContext.getPackageManager();
        if (pm == null) {
            return new PackageCheck(false, false, false, false, "", 0);
        }
        PackageInfo info;
        try {
            info = pm.getPackageInfo(RuntimeProtocol.RUNTIME_PACKAGE, 0);
        } catch (PackageManager.NameNotFoundException e) {
            return new PackageCheck(false, false, false, false, "", 0);
        } catch (Throwable t) {
            return new PackageCheck(false, false, false, false, "", 0);
        }
        if (info == null) {
            return new PackageCheck(false, false, false, false, "", 0);
        }
        ApplicationInfo ai = info.applicationInfo;
        boolean enabled = ai != null && ai.enabled;
        boolean stopped = ai != null && (ai.flags & ApplicationInfo.FLAG_STOPPED) != 0;
        int versionCode;
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            versionCode = (int) info.getLongVersionCode();
        } else {
            @SuppressWarnings("deprecation")
            int vc = info.versionCode;
            versionCode = vc;
        }
        boolean sigOk = SignatureTrust.isPackageSignedWithAnchor(appContext, RuntimeProtocol.RUNTIME_PACKAGE);
        return new PackageCheck(true, enabled, stopped, sigOk,
                info.versionName == null ? "" : info.versionName, versionCode);
    }

    /**
     * Lightweight synchronous availability check suitable for deciding whether to show approval.
     * Returns {@code null} when the Runtime package is installed and signature-compatible,
     * otherwise a user-facing explanation.
     */
    String quickUnavailableMessage() {
        PackageCheck pc = checkPackage();
        if (!pc.installed) {
            return notInstalledMessage();
        }
        if (!pc.signatureOk) {
            return "已安装的 Miuin Runtime 签名不匹配，请安装与本应用同源同签名的 Miuin Runtime 后重新检测。";
        }
        if (!pc.enabled) {
            return "Miuin Runtime 已被停用，请在系统设置中启用后重新检测。";
        }
        if (pc.stopped) {
            return "Miuin Runtime 处于停止状态，请先打开 Miuin Runtime 完成激活，再回到本应用点「重新检测」。";
        }
        return null;
    }

    /** Ensures the Runtime service is bound and protocol-compatible before a command runs. */
    void ensureReadyForExecution() throws RuntimeRemoteException {
        ensureConnected(RuntimeProtocol.BIND_TIMEOUT_MS);
    }

    private static String notInstalledMessage() {
        return "未安装 Miuin Runtime（dev.miuin.runtime），Linux 工具当前不可用。"
                + "请从与本应用相同的来源获取并安装 Miuin Runtime 后，点击「重新检测」。";
    }

    // -------------------------------------------------------------------------
    // Binding and handshake
    // -------------------------------------------------------------------------

    private final class RuntimeConnection implements ServiceConnection, IBinder.DeathRecipient {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            if (closed) {
                return;
            }
            if (name == null
                    || !RuntimeProtocol.RUNTIME_PACKAGE.equals(name.getPackageName())
                    || !RuntimeProtocol.SERVICE_CLASS.equals(name.getClassName())
                    || binder == null) {
                failConnection(this, "INCOMPATIBLE", "Miuin Runtime 服务组件与预期不一致。", true);
                return;
            }
            try {
                binder.linkToDeath(this, 0);
            } catch (RemoteException e) {
                failConnection(this, "DEAD", "Miuin Runtime 服务已退出，请重新检测。", true);
                return;
            }
            synchronized (bindLock) {
                if (activeConnection != this) {
                    try {
                        binder.unlinkToDeath(this, 0);
                    } catch (Throwable ignored) {
                    }
                    return;
                }
                service = binder;
                binding = false;
                bindFailed = false;
                if (bindLatch != null) {
                    bindLatch.countDown();
                }
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            failConnection(this, "DISCONNECTED", "Miuin Runtime 服务已断开连接，请重新检测后重试。", false);
        }

        @Override
        public void onBindingDied(ComponentName name) {
            failConnection(this, "DEAD", "Miuin Runtime 绑定已失效，请重新检测后重试。", true);
        }

        @Override
        public void onNullBinding(ComponentName name) {
            failConnection(this, "STOPPED",
                    "Miuin Runtime 未正常绑定（可能处于停止状态），请先打开 Miuin Runtime 激活后重新检测。",
                    true);
        }

        @Override
        public void binderDied() {
            failConnection(this, "DEAD", "Miuin Runtime 进程已退出，请重新检测或重试。", true);
        }
    }

    private void failConnection(RuntimeConnection conn, String code, String message, boolean unbind) {
        synchronized (bindLock) {
            if (activeConnection == conn) {
                IBinder old = service;
                if (old != null) {
                    try {
                        old.unlinkToDeath(conn, 0);
                    } catch (Throwable ignored) {
                    }
                }
                service = null;
                activeConnection = null;
                handshake = null;
                binding = false;
                bindFailed = true;
                bindFailureCode = code;
                bindFailureMessage = message;
                if (bindLatch != null) {
                    bindLatch.countDown();
                }
            }
        }
        if (unbind) {
            unbindQuietly(conn);
        }
    }

    private void unbindQuietly(final ServiceConnection conn) {
        mainHandler.post(() -> {
            boolean shouldUnbind;
            synchronized (bindLock) {
                shouldUnbind = bound;
                bound = false;
            }
            if (shouldUnbind && conn != null) {
                try {
                    appContext.unbindService(conn);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private void requestBind() {
        final RuntimeConnection conn;
        synchronized (bindLock) {
            if (binding || service != null) {
                return;
            }
            binding = true;
            bindFailed = false;
            bindFailureCode = null;
            bindFailureMessage = null;
            bindLatch = new CountDownLatch(1);
            conn = new RuntimeConnection();
            activeConnection = conn;
        }
        mainHandler.post(() -> {
            if (closed) {
                failConnection(conn, "CLOSED", "Miuin Runtime 连接已关闭。", false);
                return;
            }
            try {
                Intent intent = new Intent(RuntimeProtocol.ACTION_BIND);
                intent.setClassName(RuntimeProtocol.RUNTIME_PACKAGE, RuntimeProtocol.SERVICE_CLASS);
                boolean ok = appContext.bindService(intent, conn, Context.BIND_AUTO_CREATE);
                if (!ok) {
                    failConnection(conn, "BIND_FAILED",
                            "无法绑定 Miuin Runtime 服务，请打开 Miuin Runtime 激活后重新检测。", false);
                } else {
                    synchronized (bindLock) {
                        if (activeConnection == conn) {
                            bound = true;
                        }
                    }
                }
            } catch (SecurityException e) {
                failConnection(conn, "DENIED",
                        "Miuin Runtime 拒绝了绑定请求（同签名权限或调用方校验未通过）。", false);
            } catch (Throwable t) {
                failConnection(conn, "BIND_FAILED",
                        "无法绑定 Miuin Runtime 服务，请稍后重新检测。", false);
            }
        });
    }

    private IBinder ensureConnected(long timeoutMs) throws RuntimeRemoteException {
        PackageCheck pc = checkPackage();
        if (!pc.installed) {
            throw new RuntimeRemoteException("NOT_INSTALLED", notInstalledMessage());
        }
        if (!pc.signatureOk) {
            throw new RuntimeRemoteException("INCOMPATIBLE",
                    "已安装的 Miuin Runtime 签名不匹配，请安装与本应用同源同签名的 Miuin Runtime 后重新检测。");
        }
        if (!pc.enabled) {
            throw new RuntimeRemoteException("DISABLED", "Miuin Runtime 已被停用，请在系统设置中启用后重新检测。");
        }
        if (pc.stopped) {
            throw new RuntimeRemoteException("STOPPED",
                    "Miuin Runtime 处于停止状态，请先打开 Miuin Runtime 完成激活，再回到本应用点「重新检测」。");
        }

        synchronized (connectLock) {
            if (closed) {
                throw new RuntimeRemoteException("CLOSED", "Miuin Runtime 连接已关闭。");
            }
            IBinder svc = service;
            HandshakeInfo hs = handshake;
            if (svc != null && hs != null && svc.isBinderAlive()) {
                return svc;
            }
            if (svc == null) {
                requestBind();
                CountDownLatch latch;
                synchronized (bindLock) {
                    latch = bindLatch;
                }
                if (latch != null) {
                    boolean completed;
                    try {
                        completed = latch.await(Math.max(1L, timeoutMs), TimeUnit.MILLISECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeRemoteException("INTERRUPTED", "连接 Miuin Runtime 被中断。");
                    }
                    if (!completed) {
                        resetConnection("TIMEOUT", "连接 Miuin Runtime 超时，请重新检测。", true);
                        throw new RuntimeRemoteException("TIMEOUT",
                                "连接 Miuin Runtime 超时，请重新检测；若刚安装，请先打开 Miuin Runtime 完成激活。");
                    }
                }
                String failCode;
                String failMessage;
                synchronized (bindLock) {
                    svc = service;
                    failCode = bindFailureCode;
                    failMessage = bindFailureMessage;
                    if (svc == null && !bindFailed) {
                        failMessage = "Miuin Runtime 服务未连接，请重新检测。";
                    }
                }
                if (svc == null) {
                    throw new RuntimeRemoteException(
                            failCode != null ? failCode : "BIND_FAILED",
                            failMessage != null ? failMessage : "无法连接 Miuin Runtime 服务，请重新检测。");
                }
            }
            if (svc == null || !svc.isBinderAlive()) {
                resetConnection("DEAD", "Miuin Runtime 进程已退出，请重新检测。", true);
                throw new RuntimeRemoteException("DEAD", "Miuin Runtime 进程已退出，请重新检测或重试。");
            }
            HandshakeInfo info = performHandshake(svc);
            synchronized (bindLock) {
                handshake = info;
            }
            return svc;
        }
    }

    private void resetConnection(String code, String message, boolean unbind) {
        RuntimeConnection conn = null;
        synchronized (bindLock) {
            conn = (activeConnection instanceof RuntimeConnection) ? (RuntimeConnection) activeConnection : null;
            IBinder old = service;
            service = null;
            handshake = null;
            activeConnection = null;
            binding = false;
            bindFailed = true;
            bindFailureCode = code;
            bindFailureMessage = message;
            if (old != null && conn != null) {
                try {
                    old.unlinkToDeath(conn, 0);
                } catch (Throwable ignored) {
                }
            }
            if (bindLatch != null) {
                bindLatch.countDown();
            }
        }
        if (unbind) {
            unbindQuietly(conn);
        }
    }

    private HandshakeInfo performHandshake(IBinder svc) throws RuntimeRemoteException {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(RuntimeProtocol.DESCRIPTOR);
            data.writeInt(RuntimeProtocol.PROTOCOL_MAJOR);
            data.writeInt(RuntimeProtocol.PROTOCOL_MINOR);
            data.writeInt(RuntimeProtocol.CLIENT_FEATURES);
            boolean ok = svc.transact(RuntimeProtocol.TX_HANDSHAKE, data, reply, 0);
            if (!ok) {
                throw new RuntimeRemoteException("PROTOCOL_ERROR", "Miuin Runtime 未响应协议握手。");
            }
            int result = reply.readInt();
            int serverMajor = reply.readInt();
            int serverMinor = reply.readInt();
            int features = reply.readInt();
            int versionCode = reply.readInt();
            String versionName = reply.readString();
            int envReady = reply.readInt();
            String shaPrefix = reply.readString();
            if (result == RuntimeProtocol.HANDSHAKE_MAJOR_MISMATCH
                    || !RuntimeProtocol.isMajorCompatible(serverMajor)) {
                resetConnection("INCOMPATIBLE",
                        "Miuin Runtime 协议版本不兼容，请安装与本应用匹配的 Runtime 版本。", true);
                throw new RuntimeRemoteException("INCOMPATIBLE",
                        "Miuin Runtime 协议版本不兼容（Runtime 协议 v" + serverMajor
                                + "，本应用需要 v" + RuntimeProtocol.PROTOCOL_MAJOR
                                + "），请安装同源匹配版本。");
            }
            if (result != RuntimeProtocol.HANDSHAKE_OK) {
                throw new RuntimeRemoteException("DENIED", "Miuin Runtime 拒绝了协议握手。");
            }
            return new HandshakeInfo(serverMajor, serverMinor, features, versionCode,
                    versionName, envReady == 1, shaPrefix);
        } catch (RuntimeRemoteException e) {
            throw e;
        } catch (SecurityException e) {
            throw new RuntimeRemoteException("DENIED",
                    "Miuin Runtime 拒绝了本应用的调用（调用方身份校验未通过）。");
        } catch (android.os.DeadObjectException e) {
            resetConnection("DEAD", "Miuin Runtime 进程已退出，请重新检测或重试。", true);
            throw new RuntimeRemoteException("DEAD", "Miuin Runtime 进程已退出，请重新检测或重试。");
        } catch (RemoteException e) {
            resetConnection("DEAD", "Miuin Runtime 连接异常，请重新检测或重试。", true);
            throw new RuntimeRemoteException("DEAD", "Miuin Runtime 连接异常，请重新检测或重试。");
        } catch (Throwable t) {
            throw new RuntimeRemoteException("PROTOCOL_ERROR", "与 Miuin Runtime 握手失败，请重新检测。");
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    // -------------------------------------------------------------------------
    // Command execution and cancellation
    // -------------------------------------------------------------------------

    String runCommand(final String command, int timeoutSeconds) throws RuntimeRemoteException, java.io.IOException {
        final int timeout = RuntimeProtocol.clampTimeoutSeconds(timeoutSeconds);
        final IBinder svc = ensureConnected(RuntimeProtocol.BIND_TIMEOUT_MS);
        final String requestId = nextRequestId();
        activeRequestId = requestId;
        activeBinder = svc;
        try {
            Future<String> future = txExecutor.submit(() -> transactRun(svc, requestId, command, timeout));
            long grace = 8L;
            try {
                return future.get(timeout + grace, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                cancelActiveCommand();
                future.cancel(true);
                throw new RuntimeRemoteException("TIMEOUT",
                        "Linux 命令执行超时（上限 60 秒），已请求取消。");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                cancelActiveCommand();
                throw new RuntimeRemoteException("INTERRUPTED", "已取消本次 Linux 命令执行。");
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof RuntimeRemoteException) {
                    throw (RuntimeRemoteException) cause;
                }
                if (cause instanceof java.io.IOException) {
                    throw (java.io.IOException) cause;
                }
                throw new RuntimeRemoteException("ERROR", "Linux 命令执行失败，请重试。");
            }
        } finally {
            if (requestId.equals(activeRequestId)) {
                activeRequestId = null;
                activeBinder = null;
            }
        }
    }

    private String transactRun(IBinder svc, String requestId, String command, int timeoutSeconds)
            throws RuntimeRemoteException {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(RuntimeProtocol.DESCRIPTOR);
            data.writeString(requestId);
            data.writeString(command);
            data.writeInt(timeoutSeconds);
            boolean ok = svc.transact(RuntimeProtocol.TX_RUN, data, reply, 0);
            if (!ok) {
                throw new RuntimeRemoteException("ERROR", "Miuin Runtime 未响应命令请求。");
            }
            int status = reply.readInt();
            String payload = reply.readString();
            if (status == RuntimeProtocol.STATUS_OK) {
                return payload == null ? "" : payload;
            }
            if (status == RuntimeProtocol.STATUS_CANCELLED) {
                throw new RuntimeRemoteException("CANCELLED",
                        payload != null && !payload.isEmpty() ? payload : "已取消本次 Linux 命令执行。");
            }
            if (status == RuntimeProtocol.STATUS_TIMEOUT) {
                throw new RuntimeRemoteException("TIMEOUT",
                        payload != null && !payload.isEmpty()
                                ? payload : "Linux 命令执行超时（上限 60 秒），已终止。");
            }
            if (status == RuntimeProtocol.STATUS_BUSY) {
                throw new RuntimeRemoteException("BUSY",
                        payload != null && !payload.isEmpty()
                                ? payload : "已有 Linux 命令正在执行，请稍后再试。");
            }
            if (status == RuntimeProtocol.STATUS_DENIED) {
                throw new RuntimeRemoteException("DENIED",
                        payload != null && !payload.isEmpty() ? payload : "Miuin Runtime 拒绝了本次命令。");
            }
            throw new RuntimeRemoteException("ERROR",
                    payload != null && !payload.isEmpty() ? payload : "Linux 命令执行失败，请重试。");
        } catch (RuntimeRemoteException e) {
            throw e;
        } catch (SecurityException e) {
            throw new RuntimeRemoteException("DENIED",
                    "Miuin Runtime 拒绝了本次命令（调用方身份校验未通过）。");
        } catch (android.os.DeadObjectException e) {
            resetConnection("DEAD", "Miuin Runtime 进程已退出，请重新检测或重试。", true);
            throw new RuntimeRemoteException("PROCESS_DIED",
                    "Miuin Runtime 进程已退出，本次命令结果未知，未自动重放。");
        } catch (RemoteException e) {
            resetConnection("DEAD", "Miuin Runtime 连接异常，请重新检测或重试。", true);
            throw new RuntimeRemoteException("PROCESS_DIED",
                    "Miuin Runtime 连接异常，本次命令结果未知，未自动重放。");
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private String nextRequestId() {
        int seq = requestSeq.incrementAndGet() & 0xFFFF;
        String id = "run-" + Long.toHexString(System.nanoTime()) + "-" + seq;
        if (id.length() > RuntimeProtocol.MAX_REQUEST_ID_CHARS) {
            id = id.substring(0, RuntimeProtocol.MAX_REQUEST_ID_CHARS);
        }
        return id;
    }

    /** Thread-safe, non-blocking cancel of the active Runtime command (dispatched off main). */
    void cancelActiveCommand() {
        final String requestId = activeRequestId;
        final IBinder svc = activeBinder;
        if (requestId == null || svc == null) {
            return;
        }
        controlExecutor.execute(() -> {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(RuntimeProtocol.DESCRIPTOR);
                data.writeString(requestId);
                svc.transact(RuntimeProtocol.TX_CANCEL, data, reply, 0);
                reply.readInt();
            } catch (Throwable ignored) {
            } finally {
                data.recycle();
                reply.recycle();
            }
        });
    }

    // -------------------------------------------------------------------------
    // Typed workspace operations (negotiated protocol minor 1 feature)
    // -------------------------------------------------------------------------

    /**
     * Executes one typed workspace tool through the authenticated Runtime Binder service.
     *
     * <p>Blocking call intended for a background thread. Returns the success JSON object text;
     * failures are thrown as {@link RuntimeRemoteException} (an {@link java.io.IOException}) or
     * another {@link java.io.IOException}. Never retries or replays the operation.
     *
     * @param id             Caller-chosen request ID (also usable with {@link #cancelWorkspace}).
     * @param tool           Exact workspace tool name from the shared contract.
     * @param argsJson       JSON object text with the tool arguments.
     * @param timeoutSeconds Execution timeout in seconds (clamped to 1..600).
     */
    String workspace(
            final String id,
            final String tool,
            final String argsJson,
            int timeoutSeconds
    ) throws java.io.IOException {
        if (!RuntimeProtocol.isValidRequestId(id)) {
            throw new RuntimeRemoteException("INVALID_ID", "请求编号无效。");
        }
        if (!RuntimeProtocol.isValidToolName(tool)) {
            throw new RuntimeRemoteException("INVALID_TOOL", "工具名称无效。");
        }
        final String args = argsJson == null ? "{}" : argsJson;
        if (args.getBytes(StandardCharsets.UTF_8).length
                > RuntimeProtocol.MAX_WORKSPACE_ARGS_UTF8_BYTES) {
            throw new RuntimeRemoteException("ERROR", "参数过大，无法发送到 Miuin Runtime。");
        }
        final int timeout = RuntimeProtocol.clampWorkspaceTimeoutSeconds(timeoutSeconds);
        final IBinder svc = ensureConnected(RuntimeProtocol.BIND_TIMEOUT_MS);
        HandshakeInfo hs;
        synchronized (bindLock) {
            hs = handshake;
        }
        if (hs == null || !RuntimeProtocol.isWorkspaceSupported(hs.minor, hs.features)) {
            throw new RuntimeRemoteException("UNSUPPORTED_WORKSPACE",
                    "当前 Miuin Runtime 版本较旧，不支持工作区工具，请升级 Miuin Runtime 后重新检测。");
        }
        activeWorkspaceRequestId = id;
        activeWorkspaceBinder = svc;
        try {
            Future<String> future = txExecutor.submit(
                    () -> transactWorkspace(svc, id, tool, args, timeout));
            try {
                return future.get(
                        timeout + RuntimeProtocol.WORKSPACE_TIMEOUT_GRACE_SECONDS,
                        TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                cancelWorkspace(id);
                future.cancel(true);
                throw new RuntimeRemoteException("TIMEOUT", "操作执行超时，已请求取消。");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                cancelWorkspace(id);
                throw new RuntimeRemoteException("INTERRUPTED", "已取消本次操作。");
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof RuntimeRemoteException) {
                    throw (RuntimeRemoteException) cause;
                }
                if (cause instanceof java.io.IOException) {
                    throw (java.io.IOException) cause;
                }
                throw new RuntimeRemoteException("ERROR", "工作区操作失败，请重试。");
            }
        } finally {
            if (id.equals(activeWorkspaceRequestId)) {
                activeWorkspaceRequestId = null;
                activeWorkspaceBinder = null;
            }
        }
    }

    /** Thread-safe, non-blocking cancel of a workspace request by ID (dispatched off main). */
    void cancelWorkspace(final String id) {
        if (!RuntimeProtocol.isValidRequestId(id)) {
            return;
        }
        IBinder svc = activeWorkspaceBinder;
        if (svc == null || !svc.isBinderAlive()) {
            synchronized (bindLock) {
                svc = service;
            }
        }
        if (svc == null) {
            return;
        }
        final IBinder target = svc;
        try {
            controlExecutor.execute(() -> {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken(RuntimeProtocol.DESCRIPTOR);
                    data.writeString(id);
                    target.transact(RuntimeProtocol.TX_CANCEL, data, reply, 0);
                    reply.readInt();
                } catch (Throwable ignored) {
                } finally {
                    data.recycle();
                    reply.recycle();
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private String transactWorkspace(
            IBinder svc,
            String requestId,
            String tool,
            String argsJson,
            int timeoutSeconds
    ) throws RuntimeRemoteException {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(RuntimeProtocol.DESCRIPTOR);
            data.writeString(requestId);
            data.writeString(tool);
            data.writeString(argsJson);
            data.writeInt(timeoutSeconds);
            boolean ok = svc.transact(RuntimeProtocol.TX_WORKSPACE, data, reply, 0);
            if (!ok) {
                throw new RuntimeRemoteException("ERROR", "Miuin Runtime 未响应工作区请求。");
            }
            int status = reply.readInt();
            String payload = reply.readString();
            if (status == RuntimeProtocol.STATUS_OK) {
                if (payload == null || payload.isEmpty()) {
                    throw new RuntimeRemoteException("PROTOCOL_ERROR", "Miuin Runtime 返回了空结果。");
                }
                return payload;
            }
            if (status == RuntimeProtocol.STATUS_CANCELLED) {
                throw new RuntimeRemoteException("CANCELLED",
                        payload != null && !payload.isEmpty() ? payload : "已取消本次操作。");
            }
            if (status == RuntimeProtocol.STATUS_TIMEOUT) {
                throw new RuntimeRemoteException("TIMEOUT",
                        payload != null && !payload.isEmpty()
                                ? payload : "操作执行超时，已终止。");
            }
            if (status == RuntimeProtocol.STATUS_BUSY) {
                throw new RuntimeRemoteException("BUSY",
                        payload != null && !payload.isEmpty()
                                ? payload : "已有操作正在执行，请稍后再试。");
            }
            if (status == RuntimeProtocol.STATUS_DENIED) {
                throw new RuntimeRemoteException("DENIED",
                        payload != null && !payload.isEmpty()
                                ? payload : "Miuin Runtime 拒绝了本次调用。");
            }
            throw new RuntimeRemoteException("ERROR",
                    payload != null && !payload.isEmpty()
                            ? payload : "工作区操作失败，请重试。");
        } catch (RuntimeRemoteException e) {
            throw e;
        } catch (SecurityException e) {
            throw new RuntimeRemoteException("DENIED",
                    "Miuin Runtime 拒绝了本次调用（调用方身份校验未通过）。");
        } catch (TransactionTooLargeException e) {
            throw new RuntimeRemoteException("ERROR", "参数过大，无法发送到 Miuin Runtime。");
        } catch (android.os.DeadObjectException e) {
            resetConnection("DEAD", "Miuin Runtime 进程已退出，请重新检测或重试。", true);
            throw new RuntimeRemoteException("PROCESS_DIED",
                    "Miuin Runtime 进程已退出，本次操作结果未知，未自动重放。");
        } catch (RemoteException e) {
            resetConnection("DEAD", "Miuin Runtime 连接异常，请重新检测或重试。", true);
            throw new RuntimeRemoteException("PROCESS_DIED",
                    "Miuin Runtime 连接异常，本次操作结果未知，未自动重放。");
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    // -------------------------------------------------------------------------
    // Probe and lifecycle
    // -------------------------------------------------------------------------

    /** Blocking probe; call on a background thread. Never throws. */
    RuntimeStatus probe() {
        PackageCheck pc = checkPackage();
        if (!pc.installed) {
            return new RuntimeStatus("not_installed", notInstalledMessage(), false, false, false,
                    false, "", 0, 0, 0, "");
        }
        if (!pc.signatureOk) {
            return new RuntimeStatus("incompatible",
                    "已安装的 Miuin Runtime 签名不匹配，请安装与本应用同源同签名的 Miuin Runtime 后重新检测。",
                    true, false, false, false, pc.versionName, pc.versionCode, 0, 0, "");
        }
        if (!pc.enabled) {
            return new RuntimeStatus("disabled", "Miuin Runtime 已被停用，请在系统设置中启用后重新检测。",
                    true, true, false, false, pc.versionName, pc.versionCode, 0, 0, "");
        }
        if (pc.stopped) {
            return new RuntimeStatus("stopped",
                    "Miuin Runtime 处于停止状态，请先打开 Miuin Runtime 完成激活后重新检测。",
                    true, true, false, false, pc.versionName, pc.versionCode, 0, 0, "");
        }
        try {
            ensureConnected(RuntimeProtocol.BIND_TIMEOUT_MS);
            HandshakeInfo hs = handshake;
            if (hs == null) {
                return new RuntimeStatus("error", "Miuin Runtime 握手未完成，请重新检测。",
                        true, true, false, false, pc.versionName, pc.versionCode, 0, 0, "");
            }
            String msg = hs.environmentInstalled
                    ? "Miuin Runtime 已连接，环境已就绪。"
                    : "Miuin Runtime 已连接；首次执行命令或在 Miuin Runtime 中初始化后会准备离线环境。";
            return new RuntimeStatus("ready", msg, true, true, true, hs.environmentInstalled,
                    hs.versionName.isEmpty() ? pc.versionName : hs.versionName,
                    hs.versionCode != 0 ? hs.versionCode : pc.versionCode,
                    hs.major, hs.minor, hs.rootfsShaPrefix);
        } catch (RuntimeRemoteException e) {
            boolean compat = !"INCOMPATIBLE".equals(e.code) && !"DENIED".equals(e.code);
            return new RuntimeStatus(e.code.toLowerCase(), e.userMessage, true, compat, false,
                    false, pc.versionName, pc.versionCode, 0, 0, "");
        } catch (Throwable t) {
            return new RuntimeStatus("error", "检测 Miuin Runtime 状态失败，请重新检测。",
                    true, true, false, false, pc.versionName, pc.versionCode, 0, 0, "");
        }
    }

    void close() {
        closed = true;
        activeRequestId = null;
        activeBinder = null;
        activeWorkspaceRequestId = null;
        activeWorkspaceBinder = null;
        final ServiceConnection conn;
        synchronized (bindLock) {
            IBinder old = service;
            conn = activeConnection;
            if (old != null && conn instanceof IBinder.DeathRecipient) {
                try {
                    old.unlinkToDeath((IBinder.DeathRecipient) conn, 0);
                } catch (Throwable ignored) {
                }
            }
            service = null;
            activeConnection = null;
            handshake = null;
            binding = false;
            bound = false;
            if (bindLatch != null) {
                bindLatch.countDown();
            }
        }
        if (conn != null) {
            try {
                appContext.unbindService(conn);
            } catch (Throwable ignored) {
            }
        }
        txExecutor.shutdownNow();
        controlExecutor.shutdownNow();
    }
}
