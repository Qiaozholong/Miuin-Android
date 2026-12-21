package dev.miuin.runtime;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Pure-Java PRoot command execution engine (zero {@code android.*} imports).
 *
 * <p>Handles PRoot argument/environment construction, minimal host bindings (no phone shared
 * storage), clean guest environment via {@code /usr/bin/env -i}, side-effect-free seccomp
 * compatibility detection without retrying user commands, bounded drained output, strict timeout
 * enforcement, non-blocking cancellation, and safe process-tree teardown.
 */
final class LinuxProcessEngine {

    /** Controls PRoot seccomp compatibility handling. */
    enum SeccompMode {
        /**
         * Probes once with a side-effect-free guest command ({@code /usr/bin/env true}); if the
         * device kernel rejects PRoot seccomp, caches {@code PROOT_NO_SECCOMP=1} before running
         * the user command once. User commands are never retried.
         */
        AUTO,
        /** Always leaves {@code PROOT_NO_SECCOMP} unset. */
        ENABLED,
        /** Always sets {@code PROOT_NO_SECCOMP=1}. */
        DISABLED
    }

    static final int DEFAULT_MAX_OUTPUT_BYTES = 256 * 1024;
    static final int MAX_COMMAND_BYTES = 64 * 1024;
    static final int MAX_TIMEOUT_SECONDS = 86_400;
    static final long DEFAULT_PROBE_TIMEOUT_MS = 5_000L;
    static final long DEFAULT_DRAIN_JOIN_MS = 1_500L;
    static final long DEFAULT_WAITER_JOIN_MS = 500L;

    static final String GUEST_WORKSPACE_DIR = "/workspace";
    static final String GUEST_PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin";
    static final String SECCOMP_PROBE_COMMAND = "/usr/bin/env true";

    private static final int READ_BUFFER_SIZE = 8192;
    private static final int PROBE_MAX_OUTPUT_BYTES = 4096;
    private static final int DIAGNOSTIC_SNIPPET_CHARS = 240;

    private static final AtomicLong RUN_COUNTER = new AtomicLong(0L);
    private static final SecureRandom RANDOM = new SecureRandom();

    /** Launches an OS process for a given argv, environment, and host working directory. */
    interface ProcessStarter {
        Process start(List<String> argv, Map<String, String> env, File hostWorkingDir) throws IOException;
    }

    /** Immutable runtime paths and operational limits. */
    static final class Config {
        final File prootExec;
        final File prootLoader;
        final File rootfsDir;
        final File workspaceHostDir;
        final File prootTmpBaseDir;
        final int maxOutputBytes;
        final long probeTimeoutMs;
        final boolean validateRootfsLayout;

        Config(
                File prootExec,
                File prootLoader,
                File rootfsDir,
                File workspaceHostDir,
                File prootTmpBaseDir,
                int maxOutputBytes,
                long probeTimeoutMs,
                boolean validateRootfsLayout
        ) {
            this.prootExec = prootExec;
            this.prootLoader = prootLoader;
            this.rootfsDir = rootfsDir;
            this.workspaceHostDir = workspaceHostDir;
            this.prootTmpBaseDir = prootTmpBaseDir;
            this.maxOutputBytes = Math.max(16, maxOutputBytes);
            this.probeTimeoutMs = Math.max(200L, probeTimeoutMs);
            this.validateRootfsLayout = validateRootfsLayout;
        }
    }

    /** Default starter backed by {@link ProcessBuilder} with merged stderr and clean env. */
    static final class DefaultProcessStarter implements ProcessStarter {
        @Override
        public Process start(List<String> argv, Map<String, String> env, File hostWorkingDir) throws IOException {
            ProcessBuilder pb = new ProcessBuilder(argv);
            pb.redirectErrorStream(true);
            if (hostWorkingDir != null && hostWorkingDir.isDirectory()) {
                pb.directory(hostWorkingDir);
            }
            Map<String, String> pbEnv = pb.environment();
            pbEnv.clear();
            pbEnv.putAll(env);
            return pb.start();
        }
    }

    private final Config config;
    private final ProcessStarter processStarter;
    private final LinuxProcessTree.ProcessControl processControl;

    private final Object runLock = new Object();
    private ActiveRun activeRun;

    private volatile SeccompMode seccompMode;
    private volatile Boolean autoResolvedNoSeccomp;

    LinuxProcessEngine(
            Config config,
            ProcessStarter processStarter,
            LinuxProcessTree.ProcessControl processControl,
            SeccompMode initialSeccompMode
    ) {
        if (config == null) {
            throw new IllegalArgumentException("config must not be null");
        }
        this.config = config;
        this.processStarter = processStarter != null ? processStarter : new DefaultProcessStarter();
        this.processControl = processControl != null ? processControl : LinuxProcessTree.ProcessControl.noop();
        this.seccompMode = initialSeccompMode != null ? initialSeccompMode : SeccompMode.AUTO;
    }

    void setSeccompMode(SeccompMode mode) {
        if (mode == null) {
            throw new IllegalArgumentException("seccompMode must not be null");
        }
        this.seccompMode = mode;
        this.autoResolvedNoSeccomp = null;
    }

    SeccompMode getSeccompMode() {
        return this.seccompMode;
    }

    boolean isUsingNoSeccomp() {
        SeccompMode mode = this.seccompMode;
        if (mode == SeccompMode.DISABLED) {
            return true;
        }
        if (mode == SeccompMode.ENABLED) {
            return false;
        }
        Boolean resolved = this.autoResolvedNoSeccomp;
        return resolved != null && resolved.booleanValue();
    }

    /**
     * Thread-safe, non-blocking cancellation of the currently active command (if any).
     * Calling when idle is a no-op and does not affect subsequent {@link #run} calls.
     */
    void cancel() {
        final ActiveRun target;
        synchronized (runLock) {
            target = activeRun;
        }
        if (target != null) {
            target.requestCancelNonBlocking();
        }
    }

    /**
     * Executes {@code command} once inside the PRoot guest and returns combined stdout/stderr
     * including the exit code line. Never logs or echoes the user command in exceptions, and never
     * retries the user command.
     */
    String run(String command, int timeoutSeconds) throws IOException {
        validateCommandAndTimeout(command, timeoutSeconds);
        validateAndPrepareHostPaths();

        final ActiveRun run = new ActiveRun();
        synchronized (runLock) {
            if (activeRun != null) {
                throw new IOException("Another Linux command is already running");
            }
            activeRun = run;
        }

        File runTmpDir = null;
        try {
            runTmpDir = createPerRunTmpDir();
            long effectiveTimeoutSeconds = Math.min((long) timeoutSeconds, (long) MAX_TIMEOUT_SECONDS);
            long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(effectiveTimeoutSeconds);

            boolean noSeccomp = resolveNoSeccomp(run, runTmpDir, deadlineNanos, timeoutSeconds);
            if (run.isCancelled()) {
                throw new IOException("Command cancelled");
            }

            ExecutionResult result = executeSubprocessOnce(
                    run,
                    runTmpDir,
                    command,
                    noSeccomp,
                    config.maxOutputBytes,
                    deadlineNanos,
                    timeoutSeconds,
                    true
            );
            return formatOutput(
                    result.output,
                    result.truncated,
                    result.discardedBytes,
                    config.maxOutputBytes,
                    result.exitCode
            );
        } finally {
            synchronized (runLock) {
                if (activeRun == run) {
                    activeRun = null;
                }
            }
            if (runTmpDir != null) {
                deleteRecursivelyNoFollow(runTmpDir);
            }
        }
    }

    /**
     * Builds the PRoot argv list without any host shell interpolation. The user command is passed
     * as a single discrete argument after {@code /bin/sh -c --}.
     */
    static List<String> buildProotCommand(Config config, String guestCommand) {
        List<String> argv = new ArrayList<String>(28);
        argv.add(config.prootExec.getAbsolutePath());
        argv.add("--root-id");
        argv.add("--link2symlink");
        argv.add("--kill-on-exit");
        argv.add("-r");
        argv.add(config.rootfsDir.getAbsolutePath());
        argv.add("-w");
        argv.add(GUEST_WORKSPACE_DIR);
        argv.add("-b");
        argv.add("/dev");
        argv.add("-b");
        argv.add("/proc");
        argv.add("-b");
        argv.add("/sys");
        argv.add("-b");
        argv.add(config.workspaceHostDir.getAbsolutePath() + ":" + GUEST_WORKSPACE_DIR);
        argv.add("/usr/bin/env");
        argv.add("-i");
        argv.add("HOME=/root");
        argv.add("USER=root");
        argv.add("LOGNAME=root");
        argv.add("TERM=xterm-256color");
        argv.add("LANG=C.UTF-8");
        argv.add("LC_ALL=C.UTF-8");
        argv.add("PATH=" + GUEST_PATH);
        argv.add("TMPDIR=/tmp");
        argv.add("/bin/sh");
        argv.add("-c");
        argv.add("--");
        argv.add(guestCommand);
        return Collections.unmodifiableList(argv);
    }

    /**
     * Builds the minimal host-side environment required by PRoot. Guest processes receive a clean
     * environment via {@code /usr/bin/env -i}.
     */
    static Map<String, String> buildProotEnvironment(Config config, File runTmpDir, boolean noSeccomp) {
        Map<String, String> env = new LinkedHashMap<String, String>();
        env.put("PROOT_LOADER", config.prootLoader.getAbsolutePath());
        env.put("PROOT_TMP_DIR", runTmpDir.getAbsolutePath());
        env.put("TMPDIR", runTmpDir.getAbsolutePath());
        env.put("PATH", "/system/bin:/system/xbin");
        if (noSeccomp) {
            env.put("PROOT_NO_SECCOMP", "1");
        }
        return Collections.unmodifiableMap(env);
    }

    static String formatOutput(
            String capturedOutput,
            boolean truncated,
            long discardedBytes,
            int maxOutputBytes,
            int exitCode
    ) {
        StringBuilder sb = new StringBuilder(capturedOutput.length() + 96);
        if (!capturedOutput.isEmpty()) {
            sb.append(capturedOutput);
            if (capturedOutput.charAt(capturedOutput.length() - 1) != '\n') {
                sb.append('\n');
            }
        }
        if (truncated) {
            sb.append("[output truncated at ")
                    .append(maxOutputBytes)
                    .append(" bytes; ")
                    .append(discardedBytes)
                    .append(" bytes discarded]\n");
        }
        sb.append("[exit code: ").append(exitCode).append(']');
        return sb.toString();
    }

    private void validateCommandAndTimeout(String command, int timeoutSeconds) throws IOException {
        if (command == null || command.trim().isEmpty()) {
            throw new IOException("Command must not be empty");
        }
        if (command.indexOf('\0') >= 0) {
            throw new IOException("Command contains an invalid NUL character");
        }
        int byteLen = command.getBytes(StandardCharsets.UTF_8).length;
        if (byteLen > MAX_COMMAND_BYTES) {
            throw new IOException("Command exceeds maximum UTF-8 byte limit (" + MAX_COMMAND_BYTES + ")");
        }
        if (timeoutSeconds <= 0) {
            throw new IOException("Timeout must be a positive number of seconds");
        }
    }

    private void validateAndPrepareHostPaths() throws IOException {
        if (config.prootExec == null || !config.prootExec.isFile()) {
            throw new IOException("PRoot executable is missing (libproot_exec.so)");
        }
        if (!config.prootExec.canExecute()) {
            throw new IOException("PRoot executable is not executable (libproot_exec.so)");
        }
        if (config.prootLoader == null || !config.prootLoader.isFile()) {
            throw new IOException("PRoot loader is missing (libproot_loader.so)");
        }
        if (config.rootfsDir == null || !config.rootfsDir.isDirectory()) {
            throw new IOException("Linux rootfs directory is not installed");
        }
        if (config.validateRootfsLayout) {
            Path rootPath = config.rootfsDir.toPath();
            boolean hasEnv = Files.exists(rootPath.resolve("usr/bin/env"), LinkOption.NOFOLLOW_LINKS);
            boolean hasSh = Files.exists(rootPath.resolve("bin/sh"), LinkOption.NOFOLLOW_LINKS)
                    || Files.exists(rootPath.resolve("usr/bin/sh"), LinkOption.NOFOLLOW_LINKS);
            if (!hasEnv || !hasSh) {
                throw new IOException("Linux rootfs is incomplete (missing /usr/bin/env or /bin/sh)");
            }
        }
        ensureDirectory(config.workspaceHostDir, "Linux workspace directory");
        ensureMountpointDirectory(new File(config.rootfsDir, "workspace"), "guest /workspace mountpoint");
        ensureMountpointDirectory(new File(config.rootfsDir, "tmp"), "guest /tmp directory");
        ensureDirectory(config.prootTmpBaseDir, "PRoot temporary base directory");
    }

    private static void ensureDirectory(File dir, String label) throws IOException {
        if (dir == null) {
            throw new IOException("Missing " + label);
        }
        if (dir.isDirectory()) {
            return;
        }
        if (dir.exists()) {
            throw new IOException("Expected directory for " + label + " but found non-directory");
        }
        if (!dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("Failed to create " + label);
        }
    }

    private static void ensureMountpointDirectory(File dir, String label) throws IOException {
        Path path = dir.toPath();
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            if (!dir.isDirectory()) {
                throw new IOException("Expected directory for " + label);
            }
            return;
        }
        if (!dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("Failed to create " + label);
        }
    }

    private File createPerRunTmpDir() throws IOException {
        long seq = RUN_COUNTER.incrementAndGet();
        int suffix = RANDOM.nextInt(0xFFFF);
        String name = String.format(Locale.US, "r%d_%04x", seq, suffix);
        File dir = new File(config.prootTmpBaseDir, name);
        if (!dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("Failed to create per-run PRoot temporary directory");
        }
        return dir;
    }

    private boolean resolveNoSeccomp(
            ActiveRun run,
            File runTmpDir,
            long overallDeadlineNanos,
            int overallTimeoutSeconds
    ) throws IOException {
        SeccompMode mode = this.seccompMode;
        if (mode == SeccompMode.ENABLED) {
            return false;
        }
        if (mode == SeccompMode.DISABLED) {
            return true;
        }
        Boolean cached = this.autoResolvedNoSeccomp;
        if (cached != null) {
            return cached.booleanValue();
        }

        long firstProbeDeadline = Math.min(
                overallDeadlineNanos,
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(config.probeTimeoutMs)
        );
        ExecutionResult firstResult;
        try {
            firstResult = executeSubprocessOnce(
                    run,
                    runTmpDir,
                    SECCOMP_PROBE_COMMAND,
                    false,
                    PROBE_MAX_OUTPUT_BYTES,
                    firstProbeDeadline,
                    overallTimeoutSeconds,
                    false
            );
        } catch (ProbeTimeoutException e) {
            // If overall deadline expired, surface normal timeout; otherwise try PROOT_NO_SECCOMP=1.
            if (System.nanoTime() >= overallDeadlineNanos) {
                throw new IOException("Command timed out after " + overallTimeoutSeconds + "s");
            }
            firstResult = new ExecutionResult(-1, "probe timed out with seccomp", false, 0L);
        }

        if (run.isCancelled()) {
            throw new IOException("Command cancelled");
        }
        if (firstResult.exitCode == 0) {
            this.autoResolvedNoSeccomp = Boolean.FALSE;
            return false;
        }

        if (System.nanoTime() >= overallDeadlineNanos) {
            throw new IOException("Command timed out after " + overallTimeoutSeconds + "s");
        }

        long fallbackDeadline = Math.min(
                overallDeadlineNanos,
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(config.probeTimeoutMs)
        );
        ExecutionResult fallbackResult;
        try {
            fallbackResult = executeSubprocessOnce(
                    run,
                    runTmpDir,
                    SECCOMP_PROBE_COMMAND,
                    true,
                    PROBE_MAX_OUTPUT_BYTES,
                    fallbackDeadline,
                    overallTimeoutSeconds,
                    false
            );
        } catch (ProbeTimeoutException e) {
            throw new IOException("Command timed out after " + overallTimeoutSeconds + "s");
        }

        if (run.isCancelled()) {
            throw new IOException("Command cancelled");
        }
        if (fallbackResult.exitCode == 0) {
            this.autoResolvedNoSeccomp = Boolean.TRUE;
            return true;
        }

        String detail = sanitizeDiagnosticSnippet(fallbackResult.output);
        String msg = "PRoot environment probe failed (seccomp exit " + firstResult.exitCode
                + ", no-seccomp exit " + fallbackResult.exitCode + ")";
        if (!detail.isEmpty()) {
            msg = msg + ": " + detail;
        }
        throw new IOException(msg);
    }

    private ExecutionResult executeSubprocessOnce(
            final ActiveRun run,
            File runTmpDir,
            String guestCommand,
            boolean noSeccomp,
            int maxOutputBytes,
            long deadlineNanos,
            int overallTimeoutSeconds,
            boolean isUserCommand
    ) throws IOException {
        if (run.isCancelled()) {
            throw new IOException("Command cancelled");
        }
        if (System.nanoTime() >= deadlineNanos) {
            if (isUserCommand) {
                throw new IOException("Command timed out after " + overallTimeoutSeconds + "s");
            }
            throw new ProbeTimeoutException();
        }

        List<String> argv = buildProotCommand(config, guestCommand);
        Map<String, String> env = buildProotEnvironment(config, runTmpDir, noSeccomp);

        final Process process;
        try {
            process = processStarter.start(argv, env, config.workspaceHostDir);
        } catch (IOException e) {
            throw new IOException("Failed to launch PRoot process", e);
        } catch (RuntimeException e) {
            throw new IOException("Failed to launch PRoot process", e);
        }

        int pid = LinuxProcessTree.extractPid(process);
        long startTime = LinuxProcessTree.captureStartTime(processControl, pid);

        boolean cancelledBeforeAttach = run.attachProcess(process, pid, startTime);
        if (cancelledBeforeAttach) {
            closeStreamQuietly(process.getOutputStream());
            LinuxProcessTree.terminateTree(process, pid, startTime, processControl);
            closeStreamQuietly(process.getInputStream());
            closeStreamQuietly(process.getErrorStream());
            run.detachProcess(process);
            throw new IOException("Command cancelled");
        }

        // Close stdin immediately so commands reading stdin receive EOF rather than hanging.
        closeStreamQuietly(process.getOutputStream());

        final BoundedOutputDrainer drainer = new BoundedOutputDrainer(process.getInputStream(), maxOutputBytes);
        Thread drainerThread = new Thread(drainer, "miuin-linux-drain");
        drainerThread.setDaemon(true);
        drainerThread.start();

        final ProcessExitBox exitBox = new ProcessExitBox();
        Thread waiterThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    int code = process.waitFor();
                    exitBox.complete(code);
                } catch (InterruptedException e) {
                    exitBox.markInterrupted();
                } finally {
                    run.notifyWaiters();
                }
            }
        }, "miuin-linux-wait");
        waiterThread.setDaemon(true);
        waiterThread.start();

        boolean timedOut = false;
        boolean interrupted = false;
        try {
            synchronized (run.waitLock) {
                while (!exitBox.isDone() && !run.isCancelled()) {
                    long remainingNanos = deadlineNanos - System.nanoTime();
                    if (remainingNanos <= 0L) {
                        timedOut = true;
                        break;
                    }
                    long waitMs = (remainingNanos + 999_999L) / 1_000_000L;
                    try {
                        run.waitLock.wait(Math.max(1L, waitMs));
                    } catch (InterruptedException e) {
                        interrupted = true;
                        break;
                    }
                }
            }

            if (interrupted) {
                run.requestCancelNonBlocking();
                terminateAndCleanup(process, pid, startTime, drainerThread, waiterThread);
                Thread.currentThread().interrupt();
                throw new IOException("Command cancelled (interrupted)");
            }

            if (run.isCancelled()) {
                terminateAndCleanup(process, pid, startTime, drainerThread, waiterThread);
                throw new IOException("Command cancelled");
            }

            if (timedOut) {
                terminateAndCleanup(process, pid, startTime, drainerThread, waiterThread);
                if (isUserCommand) {
                    throw new IOException("Command timed out after " + overallTimeoutSeconds + "s");
                }
                throw new ProbeTimeoutException();
            }

            // Process exited normally. Wait boundedly for buffered pipe output to finish draining.
            long remainingMs = Math.max(200L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
            long drainJoinMs = Math.min(DEFAULT_DRAIN_JOIN_MS, remainingMs);
            joinThreadQuietly(drainerThread, drainJoinMs);
            if (drainerThread.isAlive()) {
                // An orphaned child kept the stdout/stderr pipe FD open; close pipe and interrupt drainer.
                closeStreamQuietly(process.getInputStream());
                drainerThread.interrupt();
                joinThreadQuietly(drainerThread, 300L);
            }

            if (run.isCancelled()) {
                throw new IOException("Command cancelled");
            }

            return drainer.buildResult(exitBox.getExitCode());
        } finally {
            if (process.isAlive()) {
                LinuxProcessTree.terminateTree(process, pid, startTime, processControl);
            }
            closeStreamQuietly(process.getInputStream());
            closeStreamQuietly(process.getErrorStream());
            if (waiterThread.isAlive()) {
                waiterThread.interrupt();
                joinThreadQuietly(waiterThread, DEFAULT_WAITER_JOIN_MS);
            }
            if (drainerThread.isAlive()) {
                drainerThread.interrupt();
                joinThreadQuietly(drainerThread, 300L);
            }
            run.detachProcess(process);
        }
    }

    private void terminateAndCleanup(
            Process process,
            int pid,
            long startTime,
            Thread drainerThread,
            Thread waiterThread
    ) {
        LinuxProcessTree.terminateTree(process, pid, startTime, processControl);
        closeStreamQuietly(process.getInputStream());
        closeStreamQuietly(process.getErrorStream());
        if (drainerThread.isAlive()) {
            drainerThread.interrupt();
            joinThreadQuietly(drainerThread, 400L);
        }
        if (waiterThread.isAlive()) {
            waiterThread.interrupt();
            joinThreadQuietly(waiterThread, DEFAULT_WAITER_JOIN_MS);
        }
    }

    private static void joinThreadQuietly(Thread thread, long timeoutMs) {
        if (thread == null || !thread.isAlive() || timeoutMs <= 0L) {
            return;
        }
        boolean interrupted = false;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        try {
            while (thread.isAlive()) {
                long remainingMs = (deadline - System.nanoTime() + 999_999L) / 1_000_000L;
                if (remainingMs <= 0L) {
                    break;
                }
                try {
                    thread.join(remainingMs);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void closeStreamQuietly(InputStream in) {
        if (in != null) {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static void closeStreamQuietly(OutputStream out) {
        if (out != null) {
            try {
                out.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static void deleteRecursivelyNoFollow(File target) {
        if (target == null) {
            return;
        }
        Path path = target.toPath();
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (!Files.isSymbolicLink(path) && target.isDirectory()) {
            File[] children = target.listFiles();
            if (children != null) {
                for (int i = 0; i < children.length; i++) {
                    deleteRecursivelyNoFollow(children[i]);
                }
            }
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException | SecurityException ignored) {
        }
    }

    private static String sanitizeDiagnosticSnippet(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String collapsed = raw.replace('\r', ' ').replace('\n', ' ').trim();
        if (collapsed.length() > DIAGNOSTIC_SNIPPET_CHARS) {
            return collapsed.substring(0, DIAGNOSTIC_SNIPPET_CHARS) + "...";
        }
        return collapsed;
    }

    /**
     * Trims a trailing incomplete UTF-8 multi-byte sequence cut off by a byte budget boundary.
     */
    static int trimIncompleteTrailingUtf8Length(byte[] data, int length) {
        if (data == null || length <= 0) {
            return 0;
        }
        int last = data[length - 1] & 0xFF;
        if ((last & 0x80) == 0) {
            return length;
        }

        int contBytes = 0;
        int idx = length - 1;
        while (idx >= 0 && contBytes < 3 && (data[idx] & 0xC0) == 0x80) {
            contBytes++;
            idx--;
        }
        if (idx < 0) {
            return length;
        }
        int lead = data[idx] & 0xFF;
        int expectedLen;
        if ((lead & 0xE0) == 0xC0) {
            expectedLen = 2;
        } else if ((lead & 0xF0) == 0xE0) {
            expectedLen = 3;
        } else if ((lead & 0xF8) == 0xF0) {
            expectedLen = 4;
        } else {
            return length;
        }
        int actualLen = length - idx;
        if (actualLen < expectedLen) {
            return idx;
        }
        return length;
    }

    static String decodeUtf8Safe(byte[] data, int length) {
        if (data == null || length <= 0) {
            return "";
        }
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);
        try {
            CharBuffer chars = decoder.decode(ByteBuffer.wrap(data, 0, length));
            return chars.toString();
        } catch (IOException e) {
            return new String(data, 0, length, StandardCharsets.UTF_8);
        }
    }

    private static final class ProbeTimeoutException extends IOException {
        private static final long serialVersionUID = 1L;
    }

    private static final class ProcessExitBox {
        private volatile boolean done = false;
        private volatile int exitCode = -1;

        void complete(int code) {
            this.exitCode = code;
            this.done = true;
        }

        void markInterrupted() {
            this.exitCode = -1;
            this.done = true;
        }

        boolean isDone() {
            return done;
        }

        int getExitCode() {
            return exitCode;
        }
    }

    private static final class ActiveRun {
        final Object waitLock = new Object();
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        Process currentProcess;
        int currentPid = -1;
        long currentStartTime = -1L;

        boolean isCancelled() {
            return cancelled.get();
        }

        boolean attachProcess(Process process, int pid, long startTime) {
            synchronized (waitLock) {
                if (cancelled.get()) {
                    return true;
                }
                this.currentProcess = process;
                this.currentPid = pid;
                this.currentStartTime = startTime;
                return false;
            }
        }

        void detachProcess(Process process) {
            synchronized (waitLock) {
                if (this.currentProcess == process) {
                    this.currentProcess = null;
                    this.currentPid = -1;
                    this.currentStartTime = -1L;
                }
            }
        }

        void requestCancelNonBlocking() {
            cancelled.set(true);
            synchronized (waitLock) {
                waitLock.notifyAll();
            }
        }

        void notifyWaiters() {
            synchronized (waitLock) {
                waitLock.notifyAll();
            }
        }
    }

    private static final class ExecutionResult {
        final int exitCode;
        final String output;
        final boolean truncated;
        final long discardedBytes;

        ExecutionResult(int exitCode, String output, boolean truncated, long discardedBytes) {
            this.exitCode = exitCode;
            this.output = output;
            this.truncated = truncated;
            this.discardedBytes = discardedBytes;
        }
    }

    /**
     * Drains an input stream to EOF while keeping buffered memory strictly bounded.
     */
    private static final class BoundedOutputDrainer implements Runnable {
        private final InputStream input;
        private final int maxBytes;
        private final ByteArrayOutputStream buffer;
        private boolean truncated;
        private long discardedBytes;

        BoundedOutputDrainer(InputStream input, int maxBytes) {
            this.input = input;
            this.maxBytes = maxBytes;
            this.buffer = new ByteArrayOutputStream(Math.min(maxBytes, 4096));
        }

        @Override
        public void run() {
            byte[] scratch = new byte[READ_BUFFER_SIZE];
            try {
                int n;
                while ((n = input.read(scratch)) != -1) {
                    if (n <= 0) {
                        continue;
                    }
                    synchronized (this) {
                        int remaining = maxBytes - buffer.size();
                        if (remaining > 0) {
                            int toCopy = Math.min(n, remaining);
                            buffer.write(scratch, 0, toCopy);
                            int overflow = n - toCopy;
                            if (overflow > 0) {
                                truncated = true;
                                discardedBytes += overflow;
                            }
                        } else {
                            truncated = true;
                            discardedBytes += n;
                        }
                    }
                }
            } catch (IOException ignored) {
                // Stream closed during cancellation/timeout or process exit.
            }
        }

        synchronized ExecutionResult buildResult(int exitCode) {
            byte[] raw = buffer.toByteArray();
            int validLen = raw.length;
            long totalDiscarded = discardedBytes;
            if (truncated) {
                int trimmed = trimIncompleteTrailingUtf8Length(raw, raw.length);
                if (trimmed < raw.length) {
                    totalDiscarded += (raw.length - trimmed);
                    validLen = trimmed;
                }
            }
            String text = decodeUtf8Safe(raw, validLen);
            return new ExecutionResult(exitCode, text, truncated, totalDiscarded);
        }
    }
}
