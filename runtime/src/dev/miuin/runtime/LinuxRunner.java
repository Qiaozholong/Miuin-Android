package dev.miuin.runtime;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import java.io.File;
import java.io.IOException;

/**
 * Reusable Android PRoot runner for executing shell commands inside the app-private Linux rootfs.
 *
 * <p>Uses {@code libproot_exec.so} and {@code libproot_loader.so} extracted into
 * {@link ApplicationInfo#nativeLibraryDir}, isolates guest environment with
 * {@code /usr/bin/env -i}, binds only {@code /dev}, {@code /proc}, {@code /sys}, and the
 * persistent app-private {@code filesDir/linux/workspace} directory at {@code /workspace} (never
 * phone shared storage), bounds and drains output, enforces timeouts, and safely terminates guest
 * descendants on cancel without affecting unrelated PIDs.
 *
 * <p>Shared contract:
 * <ul>
 *   <li>{@code new LinuxRunner(Context)} — reusable instance holding application context.</li>
 *   <li>{@code run(String command, int timeoutSeconds)} — blocking background call returning
 *       combined stdout/stderr including exit code, throwing {@link IOException} on cancel,
 *       timeout, or launch failure.</li>
 *   <li>{@code cancel()} — thread-safe, non-blocking cancellation of the active run.</li>
 * </ul>
 */
public final class LinuxRunner {

    static final String PROOT_EXEC_LIB_NAME = "libproot_exec.so";
    static final String PROOT_LOADER_LIB_NAME = "libproot_loader.so";

    private final LinuxProcessEngine engine;

    /**
     * Creates a reusable {@code LinuxRunner} using default compatibility mode
     * ({@link LinuxProcessEngine.SeccompMode#AUTO}).
     */
    public LinuxRunner(Context context) {
        this(context, LinuxProcessEngine.SeccompMode.AUTO);
    }

    /**
     * Creates a reusable {@code LinuxRunner} with an explicit seccomp compatibility mode.
     */
    LinuxRunner(Context context, LinuxProcessEngine.SeccompMode seccompMode) {
        if (context == null) {
            throw new IllegalArgumentException("context must not be null");
        }
        Context appContext = context.getApplicationContext();
        Context resolved = appContext != null ? appContext : context;

        File filesDir = resolved.getFilesDir();
        if (filesDir == null) {
            throw new IllegalStateException("Context.getFilesDir() returned null");
        }

        ApplicationInfo appInfo = resolved.getApplicationInfo();
        String nativeLibDirPath = appInfo != null ? appInfo.nativeLibraryDir : null;
        File nativeLibDir = (nativeLibDirPath != null && !nativeLibDirPath.isEmpty())
                ? new File(nativeLibDirPath)
                : null;

        File prootExec = nativeLibDir != null ? new File(nativeLibDir, PROOT_EXEC_LIB_NAME) : null;
        File prootLoader = nativeLibDir != null ? new File(nativeLibDir, PROOT_LOADER_LIB_NAME) : null;

        File linuxDir = new File(filesDir, "linux");
        File rootfsDir = new File(linuxDir, "rootfs");
        File workspaceDir = new File(linuxDir, "workspace");
        File tmpBaseDir = new File(linuxDir, "tmp");

        LinuxProcessEngine.Config config = new LinuxProcessEngine.Config(
                prootExec,
                prootLoader,
                rootfsDir,
                workspaceDir,
                tmpBaseDir,
                LinuxProcessEngine.DEFAULT_MAX_OUTPUT_BYTES,
                LinuxProcessEngine.DEFAULT_PROBE_TIMEOUT_MS,
                true
        );

        LinuxProcessTree.ProcessControl processControl = new LinuxProcessTree.ProcessControl(
                new LinuxProcessTree.ProcFsReader(new File("/proc")),
                new AndroidSignalSender(),
                Process.myPid(),
                Process.myUid(),
                LinuxProcessTree.DEFAULT_GRACE_PERIOD_MS,
                LinuxProcessTree.DEFAULT_FORCE_WAIT_MS
        );

        this.engine = new LinuxProcessEngine(
                config,
                new LinuxProcessEngine.DefaultProcessStarter(),
                processControl,
                seccompMode != null ? seccompMode : LinuxProcessEngine.SeccompMode.AUTO
        );
    }

    /**
     * Executes a shell command inside the Linux guest with {@code /workspace} as working directory.
     *
     * <p>Blocking call intended for a background thread. Returns combined stdout and stderr text
     * ending with {@code [exit code: N]}. Never retries the user command and never logs it.
     *
     * @param command        Shell command passed literally to guest {@code /bin/sh -c --}.
     * @param timeoutSeconds Positive timeout in seconds.
     * @return Combined stdout/stderr text including exit code.
     * @throws IOException On cancel, timeout, invalid arguments, busy runner, or launch failure.
     */
    public String run(String command, int timeoutSeconds) throws IOException {
        if (!RuntimeExecutionGate.tryEnter()) {
            throw new IOException("Another Linux command is already running");
        }
        try {
            return engine.run(command, timeoutSeconds);
        } finally {
            RuntimeExecutionGate.exit();
        }
    }

    /**
     * Cancels the currently running command, if any. Thread-safe and non-blocking.
     */
    public void cancel() {
        engine.cancel();
    }

    /**
     * Explicitly forces or disables {@code PROOT_NO_SECCOMP=1} compatibility mode for subsequent
     * commands.
     */
    public void setForceNoSeccomp(boolean forceNoSeccomp) {
        engine.setSeccompMode(
                forceNoSeccomp
                        ? LinuxProcessEngine.SeccompMode.DISABLED
                        : LinuxProcessEngine.SeccompMode.ENABLED
        );
    }

    /**
     * Restores automatic one-time seccomp compatibility probing for subsequent commands.
     */
    public void resetSeccompAutoDetect() {
        engine.setSeccompMode(LinuxProcessEngine.SeccompMode.AUTO);
    }

    /**
     * Returns {@code true} if subsequent runs will set {@code PROOT_NO_SECCOMP=1}.
     */
    public boolean isUsingNoSeccomp() {
        return engine.isUsingNoSeccomp();
    }

    private static final class AndroidSignalSender implements LinuxProcessTree.SignalSender {
        @Override
        public boolean sendSignal(int pid, int signal) {
            if (pid <= 1 || pid == Process.myPid()) {
                return false;
            }
            int osSignal;
            if (signal == LinuxProcessTree.SIGNAL_TERM) {
                osSignal = OsConstants.SIGTERM;
            } else if (signal == LinuxProcessTree.SIGNAL_KILL) {
                osSignal = OsConstants.SIGKILL;
            } else {
                return false;
            }
            try {
                Os.kill(pid, osSignal);
                return true;
            } catch (ErrnoException e) {
                return false;
            } catch (RuntimeException e) {
                return false;
            }
        }
    }
}
