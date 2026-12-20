package dev.miuin.preview;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;
import android.os.RemoteException;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Android isolated-process Service that executes untrusted JS inside {@link SandboxEngine}.
 *
 * Declared in {@code AndroidManifest.xml} with {@code android:isolatedProcess="true"} and
 * {@code android:exported="false"}. Runs without filesystem, network, or app-data privileges.
 */
public final class SandboxService extends Service {

    private static final long HARD_KILL_GRACE_MS = 400L;
    private static final long CANCEL_KILL_GRACE_MS = 300L;
    private static final long FATAL_RECYCLE_DELAY_MS = 80L;

    private final SandboxEngine engine = new SandboxEngine();

    private final ExecutorService workerExecutor = Executors.newSingleThreadExecutor(
            new DaemonThreadFactory("miuin-sandbox-worker")
    );

    private final ScheduledExecutorService watchdogExecutor = Executors.newSingleThreadScheduledExecutor(
            new DaemonThreadFactory("miuin-sandbox-svc-watchdog")
    );

    private final Object stateLock = new Object();
    private ActiveExecution activeExecution;

    private final Binder binder = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            switch (code) {
                case SandboxProtocol.TX_RUN: {
                    data.enforceInterface(SandboxProtocol.SERVICE_DESCRIPTOR);
                    final String id = data.readString();
                    final String scriptCode = data.readString();
                    final String inputJson = data.readString();
                    final long timeoutMs = data.readLong();
                    final IBinder callback = data.readStrongBinder();
                    enqueueRun(id, scriptCode, inputJson, timeoutMs, callback);
                    return true;
                }
                case SandboxProtocol.TX_CANCEL: {
                    data.enforceInterface(SandboxProtocol.SERVICE_DESCRIPTOR);
                    final String id = data.readString();
                    handleCancel(id);
                    return true;
                }
                case SandboxProtocol.TX_TERMINATE: {
                    data.enforceInterface(SandboxProtocol.SERVICE_DESCRIPTOR);
                    killSelfNow();
                    return true;
                }
                default:
                    return super.onTransact(code, data, reply, flags);
            }
        }
    };

    private static final class ActiveExecution {
        final String id;
        final SandboxEngine.CancelHandle cancelHandle = new SandboxEngine.CancelHandle();
        final AtomicBoolean finished = new AtomicBoolean(false);
        final AtomicBoolean callbackSent = new AtomicBoolean(false);
        final IBinder callback;
        volatile Thread workerThread;
        ScheduledFuture<?> hardKillFuture;

        ActiveExecution(String id, IBinder callback) {
            this.id = id;
            this.callback = callback;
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

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onDestroy() {
        boolean shouldHardKill = false;
        synchronized (stateLock) {
            if (activeExecution != null && !activeExecution.finished.get()) {
                activeExecution.cancelHandle.cancel();
                Thread t = activeExecution.workerThread;
                if (t != null) {
                    t.interrupt();
                }
                shouldHardKill = true;
            }
        }
        workerExecutor.shutdownNow();
        watchdogExecutor.shutdownNow();
        super.onDestroy();
        if (shouldHardKill) {
            killSelfNow();
        }
    }

    private void enqueueRun(
            final String id,
            final String scriptCode,
            final String inputJson,
            final long timeoutMs,
            final IBinder callback
    ) {
        if (!SandboxLimits.isValidTaskId(id)) {
            deliverResultOnce(
                    new ActiveExecution(id == null ? "" : id, callback),
                    SandboxResult.errorEnvelopeJson("任务编号格式无效"),
                    false
            );
            return;
        }
        final long effectiveTimeout = SandboxLimits.clampTimeoutMs(timeoutMs);
        final ActiveExecution execution = new ActiveExecution(id, callback);

        workerExecutor.execute(new Runnable() {
            @Override
            public void run() {
                executeOnWorker(execution, scriptCode, inputJson, effectiveTimeout);
            }
        });
    }

    private void executeOnWorker(
            final ActiveExecution execution,
            String scriptCode,
            String inputJson,
            long timeoutMs
    ) {
        execution.workerThread = Thread.currentThread();
        // Clear any stale interrupt flag before starting a fresh execution.
        Thread.interrupted();

        ScheduledFuture<?> hardKillFuture = watchdogExecutor.schedule(new Runnable() {
            @Override
            public void run() {
                if (!execution.finished.get()) {
                    execution.cancelHandle.cancel();
                    deliverResultOnce(
                            execution,
                            SandboxResult.errorEnvelopeJson("脚本执行超时"),
                            true
                    );
                    killSelfNow();
                }
            }
        }, timeoutMs + HARD_KILL_GRACE_MS, TimeUnit.MILLISECONDS);

        synchronized (stateLock) {
            execution.hardKillFuture = hardKillFuture;
            activeExecution = execution;
        }

        SandboxResult result;
        try {
            result = engine.execute(scriptCode, inputJson, timeoutMs, execution.cancelHandle);
        } catch (OutOfMemoryError oom) {
            result = SandboxResult.fatalFailure("脚本内存超出限制");
        } catch (Throwable t) {
            result = SandboxResult.failure("脚本执行失败");
        } finally {
            execution.finished.set(true);
            hardKillFuture.cancel(false);
            synchronized (stateLock) {
                if (activeExecution == execution) {
                    activeExecution = null;
                }
            }
            // Clear interrupt status after execution ends.
            Thread.interrupted();
        }

        deliverResultOnce(execution, result.toResultJson(), result.isFatalProcessError());

        if (result.isFatalProcessError()) {
            // Recycle this isolated process after the error callback has been dispatched.
            watchdogExecutor.schedule(new Runnable() {
                @Override
                public void run() {
                    killSelfNow();
                }
            }, FATAL_RECYCLE_DELAY_MS, TimeUnit.MILLISECONDS);
        }
    }

    private void handleCancel(String id) {
        final ActiveExecution target;
        synchronized (stateLock) {
            if (activeExecution != null && (id == null || id.equals(activeExecution.id))) {
                target = activeExecution;
            } else {
                target = null;
            }
        }
        if (target == null) {
            return;
        }

        target.cancelHandle.cancel();
        Thread t = target.workerThread;
        if (t != null) {
            t.interrupt();
        }

        // If the worker is stuck inside native regex/allocation and ignores cooperative cancel,
        // terminate this isolated process so the OS reclaims CPU and memory immediately.
        watchdogExecutor.schedule(new Runnable() {
            @Override
            public void run() {
                if (!target.finished.get()) {
                    deliverResultOnce(
                            target,
                            SandboxResult.errorEnvelopeJson("脚本执行已取消"),
                            true
                    );
                    killSelfNow();
                }
            }
        }, CANCEL_KILL_GRACE_MS, TimeUnit.MILLISECONDS);
    }

    private void deliverResultOnce(ActiveExecution execution, String resultJson, boolean fatalProcessError) {
        if (execution == null || execution.callback == null) {
            return;
        }
        if (!execution.callbackSent.compareAndSet(false, true)) {
            return;
        }
        try {
            SandboxProtocol.sendResult(execution.callback, execution.id, resultJson, fatalProcessError);
        } catch (RemoteException ignored) {
            // Host may have already unbound or timed out this task.
        }
    }

    private static void killSelfNow() {
        try {
            Process.killProcess(Process.myPid());
        } finally {
            Runtime.getRuntime().halt(137);
        }
    }
}
