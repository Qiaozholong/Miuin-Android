package dev.miuin.preview;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import android.webkit.ValueCallback;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Asynchronous host-side client for executing untrusted JS in {@link SandboxService}
 * (an {@code isolatedProcess="true"} Android service).
 *
 * Thread-safe and non-blocking: safe to call from the UI thread or WebView {@code @JavascriptInterface}
 * threads. All {@link ValueCallback} results are delivered on the Android main looper at most once.
 */
public final class SandboxClient {

    private static final long HOST_WATCHDOG_SLACK_MS = 600L;
    private static final long BIND_TIMEOUT_MS = 5_000L;

    private enum ConnectionState {
        DISCONNECTED,
        BINDING,
        CONNECTED
    }

    private final Context appContext;
    private final Handler mainHandler;
    private final ExecutorService ipcExecutor;
    private final ScheduledExecutorService watchdogExecutor;

    private final Object lock = new Object();
    private boolean closed = false;
    private ConnectionState connState = ConnectionState.DISCONNECTED;
    private SandboxConnection currentConnection;
    private IBinder serviceBinder;
    private ScheduledFuture<?> bindWatchdogFuture;
    private PendingTask activeTask;
    private final ArrayDeque<PendingTask> queue = new ArrayDeque<PendingTask>();
    private final Map<String, PendingTask> allPendingById = new HashMap<String, PendingTask>();

    public SandboxClient(Context context) {
        if (context == null) {
            throw new IllegalArgumentException("context must not be null");
        }
        Context app = context.getApplicationContext();
        this.appContext = app != null ? app : context;
        this.mainHandler = new Handler(Looper.getMainLooper());
        this.ipcExecutor = Executors.newSingleThreadExecutor(
                new DaemonThreadFactory("miuin-sandbox-ipc")
        );
        this.watchdogExecutor = Executors.newSingleThreadScheduledExecutor(
                new DaemonThreadFactory("miuin-sandbox-watchdog")
        );
    }

    /**
     * Runs a restricted ES5/JS function body asynchronously inside the isolated sandbox service.
     *
     * @param id        ASCII task identifier matching {@code ^[A-Za-z0-9_-]{1,64}$}.
     * @param code      JS function body taking {@code input} and explicitly returning a JSON value.
     * @param inputJson JSON string passed as parsed {@code input}; {@code null} is treated as {@code "null"}.
     * @param callback  Receives the complete result JSON envelope ({@code {"ok":true,"value":...}} or
     *                  {@code {"ok":false,"error":"..."}}).
     */
    public void run(String id, String code, String inputJson, ValueCallback<String> callback) {
        if (!SandboxLimits.isValidTaskId(id)) {
            deliverCallback(callback, SandboxResult.errorEnvelopeJson("任务编号格式无效"));
            return;
        }
        if (code == null || code.trim().isEmpty()) {
            deliverCallback(callback, SandboxResult.errorEnvelopeJson("脚本代码不能为空"));
            return;
        }
        if (SandboxLimits.exceedsUtf8Bytes(code, SandboxLimits.MAX_CODE_BYTES)) {
            deliverCallback(callback, SandboxResult.errorEnvelopeJson("脚本代码超过 8 KiB 限制"));
            return;
        }
        String normalizedInput = inputJson == null ? "null" : inputJson;
        if (SandboxLimits.exceedsUtf8Bytes(normalizedInput, SandboxLimits.MAX_INPUT_BYTES)) {
            deliverCallback(callback, SandboxResult.errorEnvelopeJson("输入 JSON 超过 64 KiB 限制"));
            return;
        }

        final PendingTask task = new PendingTask(
                id,
                code,
                normalizedInput,
                SandboxLimits.DEFAULT_TIMEOUT_MS,
                callback
        );

        String immediateError = null;
        synchronized (lock) {
            if (closed) {
                immediateError = "沙盒已关闭";
            } else if (allPendingById.containsKey(id)) {
                immediateError = "任务编号重复";
            } else if (allPendingById.size() >= SandboxLimits.MAX_PENDING_TASKS) {
                immediateError = "沙盒任务队列已满，请稍后重试";
            } else {
                allPendingById.put(id, task);
                queue.addLast(task);
            }
        }

        if (immediateError != null) {
            deliverOnce(task, SandboxResult.errorEnvelopeJson(immediateError));
            return;
        }

        pumpQueueAsync();
    }

    /**
     * Cancels a queued or currently executing task by ID.
     * If the task is actively running, the isolated service is recycled so runaway scripts cannot
     * block subsequent runs.
     */
    public void cancel(String id) {
        if (!SandboxLimits.isValidTaskId(id)) {
            return;
        }

        final PendingTask target;
        final boolean wasActive;
        final IBinder staleBinder;
        final SandboxConnection staleConn;

        synchronized (lock) {
            target = allPendingById.remove(id);
            if (target == null) {
                return;
            }
            if (target == activeTask) {
                activeTask = null;
                wasActive = true;
                cancelFutureQuietly(target.timeoutFuture);
                staleBinder = serviceBinder;
                staleConn = currentConnection;
                serviceBinder = null;
                currentConnection = null;
                connState = ConnectionState.DISCONNECTED;
                cancelFutureQuietly(bindWatchdogFuture);
                bindWatchdogFuture = null;
            } else {
                queue.remove(target);
                wasActive = false;
                staleBinder = null;
                staleConn = null;
            }
        }

        deliverOnce(target, SandboxResult.errorEnvelopeJson("脚本执行已取消"));

        if (wasActive) {
            submitIpc(new Runnable() {
                @Override
                public void run() {
                    if (staleBinder != null) {
                        try {
                            SandboxProtocol.sendCancel(staleBinder, target.id);
                        } catch (RemoteException | RuntimeException ignored) {
                        }
                        try {
                            SandboxProtocol.sendTerminate(staleBinder);
                        } catch (RemoteException | RuntimeException ignored) {
                        }
                    }
                    unlinkAndUnbindQuietly(staleBinder, staleConn);
                    pumpQueueOnIpcThread();
                }
            });
        }
    }

    /**
     * Closes this client, cancels all pending/active tasks, unbinds {@link SandboxService},
     * and releases background threads. Idempotent.
     */
    public void close() {
        final List<PendingTask> cancelled = new ArrayList<PendingTask>();
        final boolean hadActiveTask;
        final IBinder staleBinder;
        final SandboxConnection staleConn;

        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            cancelFutureQuietly(bindWatchdogFuture);
            bindWatchdogFuture = null;

            hadActiveTask = activeTask != null;
            if (activeTask != null) {
                cancelFutureQuietly(activeTask.timeoutFuture);
                cancelled.add(activeTask);
                activeTask = null;
            }
            while (!queue.isEmpty()) {
                PendingTask t = queue.pollFirst();
                cancelFutureQuietly(t.timeoutFuture);
                cancelled.add(t);
            }
            allPendingById.clear();

            staleBinder = serviceBinder;
            staleConn = currentConnection;
            serviceBinder = null;
            currentConnection = null;
            connState = ConnectionState.DISCONNECTED;
        }

        String closedJson = SandboxResult.errorEnvelopeJson("沙盒已关闭");
        for (PendingTask task : cancelled) {
            deliverOnce(task, closedJson);
        }

        try {
            ipcExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    if (hadActiveTask && staleBinder != null) {
                        try {
                            SandboxProtocol.sendTerminate(staleBinder);
                        } catch (RemoteException | RuntimeException ignored) {
                        }
                    }
                    unlinkAndUnbindQuietly(staleBinder, staleConn);
                }
            });
        } catch (RejectedExecutionException ignored) {
            unlinkAndUnbindQuietly(staleBinder, staleConn);
        } finally {
            ipcExecutor.shutdown();
            watchdogExecutor.shutdownNow();
        }
    }

    private void pumpQueueAsync() {
        submitIpc(new Runnable() {
            @Override
            public void run() {
                pumpQueueOnIpcThread();
            }
        });
    }

    private void pumpQueueOnIpcThread() {
        final PendingTask taskToRun;
        final IBinder binderToUse;
        final SandboxConnection connToBind;

        synchronized (lock) {
            if (closed || activeTask != null || queue.isEmpty()) {
                return;
            }
            if (connState == ConnectionState.CONNECTED && serviceBinder != null) {
                taskToRun = queue.pollFirst();
                activeTask = taskToRun;
                binderToUse = serviceBinder;
                connToBind = null;
                taskToRun.timeoutFuture = scheduleHostWatchdog(taskToRun);
            } else if (connState == ConnectionState.DISCONNECTED) {
                taskToRun = null;
                binderToUse = null;
                connToBind = new SandboxConnection();
                currentConnection = connToBind;
                connState = ConnectionState.BINDING;
                bindWatchdogFuture = scheduleBindWatchdog(connToBind);
            } else {
                // Already binding; onServiceConnected or bindWatchdog will resume pumping.
                return;
            }
        }

        if (connToBind != null) {
            boolean bound = false;
            try {
                Intent intent = new Intent(appContext, SandboxService.class);
                bound = appContext.bindService(intent, connToBind, Context.BIND_AUTO_CREATE);
            } catch (SecurityException | IllegalArgumentException | IllegalStateException ignored) {
                bound = false;
            }
            if (!bound) {
                handleBindFailure(connToBind, "无法启动沙盒隔离服务");
            }
            return;
        }

        if (taskToRun != null && binderToUse != null) {
            IBinder callbackBinder = createResultCallbackBinder(taskToRun);
            try {
                SandboxProtocol.sendRun(
                        binderToUse,
                        taskToRun.id,
                        taskToRun.code,
                        taskToRun.inputJson,
                        taskToRun.timeoutMs,
                        callbackBinder
                );
            } catch (RemoteException | RuntimeException e) {
                handleDispatchFailure(taskToRun, binderToUse);
            }
        }
    }

    private IBinder createResultCallbackBinder(final PendingTask expectedTask) {
        return new Binder() {
            @Override
            protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
                if (code == SandboxProtocol.CB_ON_RESULT) {
                    data.enforceInterface(SandboxProtocol.CALLBACK_DESCRIPTOR);
                    String id = data.readString();
                    String resultJson = data.readString();
                    boolean fatalProcessError = data.readInt() != 0;
                    handleServiceResult(expectedTask, id, resultJson, fatalProcessError);
                    return true;
                }
                return super.onTransact(code, data, reply, flags);
            }
        };
    }

    private void handleServiceResult(
            PendingTask expectedTask,
            String id,
            String resultJson,
            boolean fatalProcessError
    ) {
        final IBinder staleBinder;
        final SandboxConnection staleConn;

        synchronized (lock) {
            if (activeTask != expectedTask || id == null || !id.equals(expectedTask.id)) {
                return;
            }
            activeTask = null;
            allPendingById.remove(expectedTask.id);
            cancelFutureQuietly(expectedTask.timeoutFuture);

            if (fatalProcessError) {
                staleBinder = serviceBinder;
                staleConn = currentConnection;
                serviceBinder = null;
                currentConnection = null;
                connState = ConnectionState.DISCONNECTED;
                cancelFutureQuietly(bindWatchdogFuture);
                bindWatchdogFuture = null;
            } else {
                staleBinder = null;
                staleConn = null;
            }
        }

        String safeJson = (resultJson != null && !resultJson.isEmpty())
                ? resultJson
                : SandboxResult.errorEnvelopeJson("沙盒返回结果无效");
        deliverOnce(expectedTask, safeJson);

        if (fatalProcessError) {
            submitIpc(new Runnable() {
                @Override
                public void run() {
                    unlinkAndUnbindQuietly(staleBinder, staleConn);
                    pumpQueueOnIpcThread();
                }
            });
        } else {
            pumpQueueAsync();
        }
    }

    private void handleDispatchFailure(PendingTask failedTask, IBinder failedBinder) {
        final SandboxConnection staleConn;
        final boolean matched;

        synchronized (lock) {
            if (activeTask == failedTask) {
                activeTask = null;
                allPendingById.remove(failedTask.id);
                cancelFutureQuietly(failedTask.timeoutFuture);
                matched = true;
            } else {
                matched = false;
            }

            if (serviceBinder == failedBinder) {
                staleConn = currentConnection;
                serviceBinder = null;
                currentConnection = null;
                connState = ConnectionState.DISCONNECTED;
                cancelFutureQuietly(bindWatchdogFuture);
                bindWatchdogFuture = null;
            } else {
                staleConn = null;
            }
        }

        if (staleConn != null) {
            unlinkAndUnbindQuietly(failedBinder, staleConn);
        }
        if (matched) {
            deliverOnce(failedTask, SandboxResult.errorEnvelopeJson("沙盒连接异常，请重试"));
        }
        pumpQueueAsync();
    }

    private ScheduledFuture<?> scheduleHostWatchdog(final PendingTask task) {
        long deadlineMs = task.timeoutMs + HOST_WATCHDOG_SLACK_MS;
        try {
            return watchdogExecutor.schedule(new Runnable() {
                @Override
                public void run() {
                    handleHostTimeout(task);
                }
            }, deadlineMs, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) {
            return null;
        }
    }

    private void handleHostTimeout(final PendingTask task) {
        final IBinder staleBinder;
        final SandboxConnection staleConn;

        synchronized (lock) {
            if (activeTask != task) {
                return;
            }
            activeTask = null;
            allPendingById.remove(task.id);
            staleBinder = serviceBinder;
            staleConn = currentConnection;
            serviceBinder = null;
            currentConnection = null;
            connState = ConnectionState.DISCONNECTED;
            cancelFutureQuietly(bindWatchdogFuture);
            bindWatchdogFuture = null;
        }

        deliverOnce(task, SandboxResult.errorEnvelopeJson("脚本执行超时"));

        submitIpc(new Runnable() {
            @Override
            public void run() {
                if (staleBinder != null) {
                    try {
                        SandboxProtocol.sendTerminate(staleBinder);
                    } catch (RemoteException | RuntimeException ignored) {
                    }
                }
                unlinkAndUnbindQuietly(staleBinder, staleConn);
                pumpQueueOnIpcThread();
            }
        });
    }

    private ScheduledFuture<?> scheduleBindWatchdog(final SandboxConnection conn) {
        try {
            return watchdogExecutor.schedule(new Runnable() {
                @Override
                public void run() {
                    handleBindFailure(conn, "启动沙盒隔离服务超时");
                }
            }, BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) {
            return null;
        }
    }

    private void handleBindFailure(final SandboxConnection conn, String errorMessage) {
        final List<PendingTask> failedTasks = new ArrayList<PendingTask>();
        final boolean matched;

        synchronized (lock) {
            if (currentConnection != conn || connState != ConnectionState.BINDING) {
                matched = false;
            } else {
                matched = true;
                currentConnection = null;
                serviceBinder = null;
                connState = ConnectionState.DISCONNECTED;
                cancelFutureQuietly(bindWatchdogFuture);
                bindWatchdogFuture = null;
                while (!queue.isEmpty()) {
                    PendingTask t = queue.pollFirst();
                    allPendingById.remove(t.id);
                    cancelFutureQuietly(t.timeoutFuture);
                    failedTasks.add(t);
                }
            }
        }

        if (!matched) {
            return;
        }

        submitIpc(new Runnable() {
            @Override
            public void run() {
                unlinkAndUnbindQuietly(null, conn);
            }
        });

        String errorJson = SandboxResult.errorEnvelopeJson(errorMessage);
        for (PendingTask t : failedTasks) {
            deliverOnce(t, errorJson);
        }
    }

    private void handleConnectionLost(final SandboxConnection conn) {
        final PendingTask failedTask;
        final IBinder staleBinder;
        final boolean matched;

        synchronized (lock) {
            if (currentConnection != conn) {
                return;
            }
            matched = true;
            staleBinder = serviceBinder;
            serviceBinder = null;
            currentConnection = null;
            connState = ConnectionState.DISCONNECTED;
            cancelFutureQuietly(bindWatchdogFuture);
            bindWatchdogFuture = null;

            failedTask = activeTask;
            if (failedTask != null) {
                activeTask = null;
                allPendingById.remove(failedTask.id);
                cancelFutureQuietly(failedTask.timeoutFuture);
            }
        }

        if (!matched) {
            return;
        }

        submitIpc(new Runnable() {
            @Override
            public void run() {
                unlinkAndUnbindQuietly(staleBinder, conn);
                pumpQueueOnIpcThread();
            }
        });

        if (failedTask != null) {
            deliverOnce(failedTask, SandboxResult.errorEnvelopeJson("沙盒隔离进程异常退出，请重试"));
        }
    }

    private void submitIpc(Runnable runnable) {
        try {
            ipcExecutor.execute(runnable);
        } catch (RejectedExecutionException ignored) {
            // Client already closed.
        }
    }

    private void unlinkAndUnbindQuietly(IBinder binder, SandboxConnection conn) {
        if (binder != null && conn != null) {
            try {
                binder.unlinkToDeath(conn, 0);
            } catch (RuntimeException ignored) {
            }
        }
        if (conn != null) {
            try {
                appContext.unbindService(conn);
            } catch (IllegalArgumentException | SecurityException | IllegalStateException ignored) {
            }
        }
    }

    private void deliverOnce(final PendingTask task, final String resultJson) {
        if (task == null || !task.completed.compareAndSet(false, true)) {
            return;
        }
        deliverCallback(task.callback, resultJson);
    }

    private void deliverCallback(final ValueCallback<String> callback, final String resultJson) {
        if (callback == null) {
            return;
        }
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                callback.onReceiveValue(resultJson);
            }
        });
    }

    private static void cancelFutureQuietly(ScheduledFuture<?> future) {
        if (future != null) {
            future.cancel(false);
        }
    }

    private static final class PendingTask {
        final String id;
        final String code;
        final String inputJson;
        final long timeoutMs;
        final ValueCallback<String> callback;
        final AtomicBoolean completed = new AtomicBoolean(false);
        ScheduledFuture<?> timeoutFuture;

        PendingTask(
                String id,
                String code,
                String inputJson,
                long timeoutMs,
                ValueCallback<String> callback
        ) {
            this.id = id;
            this.code = code;
            this.inputJson = inputJson;
            this.timeoutMs = timeoutMs;
            this.callback = callback;
        }
    }

    private final class SandboxConnection implements ServiceConnection, IBinder.DeathRecipient {
        @Override
        public void onServiceConnected(ComponentName name, final IBinder service) {
            boolean accepted;
            synchronized (lock) {
                if (closed || currentConnection != this) {
                    accepted = false;
                } else {
                    accepted = true;
                    serviceBinder = service;
                    connState = ConnectionState.CONNECTED;
                    cancelFutureQuietly(bindWatchdogFuture);
                    bindWatchdogFuture = null;
                }
            }

            if (!accepted) {
                submitIpc(new Runnable() {
                    @Override
                    public void run() {
                        unlinkAndUnbindQuietly(null, SandboxConnection.this);
                    }
                });
                return;
            }

            try {
                service.linkToDeath(this, 0);
            } catch (RemoteException e) {
                handleConnectionLost(this);
                return;
            }

            pumpQueueAsync();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            handleConnectionLost(this);
        }

        @Override
        public void onBindingDied(ComponentName name) {
            handleConnectionLost(this);
        }

        @Override
        public void onNullBinding(ComponentName name) {
            handleBindFailure(this, "沙盒隔离服务拒绝绑定");
        }

        @Override
        public void binderDied() {
            handleConnectionLost(this);
        }
    }

    private static final class DaemonThreadFactory implements ThreadFactory {
        private final String name;

        DaemonThreadFactory(String name) {
            this.name = name;
        }

        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        }
    }
}
