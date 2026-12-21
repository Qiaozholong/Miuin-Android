package dev.miuin.runtime;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure JVM test suite for {@link LinuxProcessEngine} and {@link LinuxProcessTree}.
 * Covers PRoot argv/env invariants, no host interpolation, no user command logging,
 * strict no-retry semantics, seccomp probing, bounded drained output with UTF-8 safety,
 * real-subprocess timeout/cancellation/recovery, and safe /proc descendant termination.
 */
public final class LinuxRunnerTest {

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
            throw new AssertionError("FAILED: " + name + " expected=<" + expected + "> actual=<" + actual + ">");
        }
        passed++;
    }

    private static void assertContains(String name, String haystack, String needle) {
        if (haystack == null || !haystack.contains(needle)) {
            throw new AssertionError("FAILED: " + name + " expected to contain <" + needle + "> in <" + haystack + ">");
        }
        passed++;
    }

    private static void assertNotContains(String name, String haystack, String needle) {
        if (haystack != null && haystack.contains(needle)) {
            throw new AssertionError("FAILED: " + name + " must NOT contain <" + needle + "> in <" + haystack + ">");
        }
        passed++;
    }

    /** Child JVM helper entry point for real-process timeout, cancel, stdin EOF, and big output tests. */
    public static final class ChildWorker {
        public static void main(String[] args) throws Exception {
            if (args.length == 0) {
                System.out.println("ok");
                return;
            }
            String mode = args[0];
            if ("echo_both".equals(mode)) {
                System.out.println("stdout-line");
                System.err.println("stderr-line");
                System.out.flush();
                System.err.flush();
            } else if ("no_newline_nonzero".equals(mode)) {
                System.out.print("partial-error");
                System.out.flush();
                System.exit(42);
            } else if ("empty_zero".equals(mode)) {
                System.exit(0);
            } else if ("sleep".equals(mode)) {
                long ms = args.length > 1 ? Long.parseLong(args[1]) : 10_000L;
                System.out.println("sleeping");
                System.out.flush();
                Thread.sleep(ms);
                System.out.println("woke");
            } else if ("big_output".equals(mode)) {
                int totalBytes = args.length > 1 ? Integer.parseInt(args[1]) : 1024 * 1024;
                byte[] chunk = new byte[4096];
                Arrays.fill(chunk, (byte) 'A');
                int remaining = totalBytes;
                while (remaining > 0) {
                    int n = Math.min(remaining, chunk.length);
                    System.out.write(chunk, 0, n);
                    remaining -= n;
                }
                System.out.flush();
            } else if ("read_stdin".equals(mode)) {
                int b = System.in.read();
                System.out.println("stdin_eof=" + (b == -1));
                System.out.flush();
            } else if ("utf8_flood".equals(mode)) {
                // 3-byte Chinese chars + 4-byte emoji repeated past a small output cap.
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < 40; i++) {
                    sb.append("你好🚀");
                }
                byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
                System.out.write(bytes);
                System.out.flush();
            }
        }
    }

    private static final class TestEnv {
        final File baseDir;
        final File prootExec;
        final File prootLoader;
        final File rootfsDir;
        final File workspaceDir;
        final File tmpBaseDir;

        TestEnv() throws IOException {
            this.baseDir = Files.createTempDirectory("miuin-runner-test-").toFile();
            File nativeLib = new File(baseDir, "nativeLib");
            this.prootExec = new File(nativeLib, "libproot_exec.so");
            this.prootLoader = new File(nativeLib, "libproot_loader.so");
            this.rootfsDir = new File(baseDir, "files/linux/rootfs");
            this.workspaceDir = new File(baseDir, "files/linux/workspace");
            this.tmpBaseDir = new File(baseDir, "files/linux/tmp");

            assertTrue("mkdir nativeLib", nativeLib.mkdirs());
            writeBytes(prootExec, new byte[] { 0x7f, 'E', 'L', 'F' });
            prootExec.setExecutable(true);
            writeBytes(prootLoader, new byte[] { 0x7f, 'E', 'L', 'F' });

            File usrBin = new File(rootfsDir, "usr/bin");
            File binDir = new File(rootfsDir, "bin");
            assertTrue("mkdir rootfs/usr/bin", usrBin.mkdirs());
            assertTrue("mkdir rootfs/bin", binDir.mkdirs());
            writeBytes(new File(usrBin, "env"), new byte[] { 1 });
            writeBytes(new File(binDir, "sh"), new byte[] { 1 });
            assertTrue("mkdir workspace", workspaceDir.mkdirs());
            writeBytes(new File(workspaceDir, "keep-me.txt"), "persistent-data".getBytes(StandardCharsets.UTF_8));
        }

        LinuxProcessEngine.Config config(int maxOutputBytes, long probeTimeoutMs) {
            return new LinuxProcessEngine.Config(
                    prootExec,
                    prootLoader,
                    rootfsDir,
                    workspaceDir,
                    tmpBaseDir,
                    maxOutputBytes,
                    probeTimeoutMs,
                    true
            );
        }

        void cleanup() {
            deleteTree(baseDir);
        }
    }

    private static void writeBytes(File f, byte[] data) throws IOException {
        File parent = f.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        FileOutputStream out = new FileOutputStream(f);
        try {
            out.write(data);
        } finally {
            out.close();
        }
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (int i = 0; i < children.length; i++) {
                    deleteTree(children[i]);
                }
            }
        }
        f.delete();
    }

    /** Synthetic in-memory Process for deterministic unit tests. */
    private static final class FakeProcess extends Process {
        private final InputStream stdout;
        private final InputStream stderr = new ByteArrayInputStream(new byte[0]);
        private final OutputStream stdin = new ByteArrayOutputStream();
        private final CountDownLatch exitLatch = new CountDownLatch(1);
        private final AtomicBoolean alive = new AtomicBoolean(true);
        private final AtomicBoolean destroyed = new AtomicBoolean(false);
        private final AtomicBoolean forciblyDestroyed = new AtomicBoolean(false);
        private volatile int exitCode;
        private final boolean autoComplete;

        FakeProcess(byte[] outputBytes, int exitCode, boolean autoComplete) {
            this.stdout = new ByteArrayInputStream(outputBytes != null ? outputBytes : new byte[0]);
            this.exitCode = exitCode;
            this.autoComplete = autoComplete;
            if (autoComplete) {
                this.alive.set(false);
                this.exitLatch.countDown();
            }
        }

        void complete(int code) {
            this.exitCode = code;
            this.alive.set(false);
            this.exitLatch.countDown();
        }

        @Override
        public OutputStream getOutputStream() {
            return stdin;
        }

        @Override
        public InputStream getInputStream() {
            return stdout;
        }

        @Override
        public InputStream getErrorStream() {
            return stderr;
        }

        @Override
        public int waitFor() throws InterruptedException {
            exitLatch.await();
            return exitCode;
        }

        @Override
        public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            return exitLatch.await(timeout, unit);
        }

        @Override
        public int exitValue() {
            if (alive.get()) {
                throw new IllegalThreadStateException("still running");
            }
            return exitCode;
        }

        @Override
        public void destroy() {
            destroyed.set(true);
            if (!autoComplete) {
                complete(143);
            }
        }

        @Override
        public Process destroyForcibly() {
            forciblyDestroyed.set(true);
            complete(137);
            return this;
        }

        @Override
        public boolean isAlive() {
            return alive.get();
        }
    }

    /** Fake process that ignores SIGTERM (destroy) and only exits on SIGKILL (destroyForcibly). */
    private static final class StubbornFakeProcess extends Process {
        private final CountDownLatch exitLatch = new CountDownLatch(1);
        private final AtomicBoolean alive = new AtomicBoolean(true);
        private final AtomicBoolean termCalled = new AtomicBoolean(false);
        private final AtomicBoolean killCalled = new AtomicBoolean(false);
        private final int syntheticPid;

        StubbornFakeProcess(int syntheticPid) {
            this.syntheticPid = syntheticPid;
        }

        @Override
        public OutputStream getOutputStream() {
            return new ByteArrayOutputStream();
        }

        @Override
        public InputStream getInputStream() {
            return new ByteArrayInputStream(new byte[0]);
        }

        @Override
        public InputStream getErrorStream() {
            return new ByteArrayInputStream(new byte[0]);
        }

        @Override
        public int waitFor() throws InterruptedException {
            exitLatch.await();
            return 137;
        }

        @Override
        public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            return exitLatch.await(timeout, unit);
        }

        @Override
        public int exitValue() {
            if (alive.get()) {
                throw new IllegalThreadStateException();
            }
            return 137;
        }

        @Override
        public void destroy() {
            termCalled.set(true);
            // Intentionally ignores SIGTERM to test Stage 2 SIGKILL escalation.
        }

        @Override
        public Process destroyForcibly() {
            killCalled.set(true);
            alive.set(false);
            exitLatch.countDown();
            return this;
        }

        @Override
        public boolean isAlive() {
            return alive.get();
        }
    }

    private static LinuxProcessEngine.ProcessStarter realChildStarter(final String workerMode, final String... extraArgs) {
        final String javaBin = new File(System.getProperty("java.home"), "bin/java").getAbsolutePath();
        final String classpath = System.getProperty("java.class.path");
        return new LinuxProcessEngine.ProcessStarter() {
            @Override
            public Process start(List<String> argv, Map<String, String> env, File hostWorkingDir) throws IOException {
                List<String> cmd = new ArrayList<String>();
                cmd.add(javaBin);
                cmd.add("-cp");
                cmd.add(classpath);
                cmd.add(ChildWorker.class.getName());
                cmd.add(workerMode);
                for (int i = 0; i < extraArgs.length; i++) {
                    cmd.add(extraArgs[i]);
                }
                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.redirectErrorStream(true);
                if (hostWorkingDir != null && hostWorkingDir.isDirectory()) {
                    pb.directory(hostWorkingDir);
                }
                return pb.start();
            }
        };
    }

    private static void testArgvEnvAndNoInterpolation() throws Exception {
        TestEnv env = new TestEnv();
        try {
            LinuxProcessEngine.Config cfg = env.config(LinuxProcessEngine.DEFAULT_MAX_OUTPUT_BYTES, 5000L);
            String nastyCmd = "-x; $(rm -rf /); `id` && echo \"a 'b' $HOME\"\nsecond-line";
            List<String> argv = LinuxProcessEngine.buildProotCommand(cfg, nastyCmd);

            assertEquals("argv[0] is proot exec", env.prootExec.getAbsolutePath(), argv.get(0));
            assertTrue("has --root-id", argv.contains("--root-id"));
            assertTrue("has --link2symlink", argv.contains("--link2symlink"));
            assertTrue("has --kill-on-exit", argv.contains("--kill-on-exit"));

            int rIdx = argv.indexOf("-r");
            assertTrue("has -r", rIdx > 0);
            assertEquals("-r rootfs", env.rootfsDir.getAbsolutePath(), argv.get(rIdx + 1));

            int wIdx = argv.indexOf("-w");
            assertTrue("has -w", wIdx > 0);
            assertEquals("-w /workspace", "/workspace", argv.get(wIdx + 1));

            // Collect all -b bindings and verify minimal set with zero phone shared storage.
            List<String> binds = new ArrayList<String>();
            for (int i = 0; i < argv.size() - 1; i++) {
                if ("-b".equals(argv.get(i))) {
                    binds.add(argv.get(i + 1));
                }
            }
            assertEquals("exactly 4 minimal bindings", 4, binds.size());
            assertTrue("bind /dev", binds.contains("/dev"));
            assertTrue("bind /proc", binds.contains("/proc"));
            assertTrue("bind /sys", binds.contains("/sys"));
            assertTrue("bind workspace", binds.contains(env.workspaceDir.getAbsolutePath() + ":/workspace"));
            for (int i = 0; i < binds.size(); i++) {
                String b = binds.get(i);
                assertNotContains("no /sdcard binding", b, "/sdcard");
                assertNotContains("no /storage binding", b, "/storage");
                assertNotContains("no /mnt binding", b, "/mnt");
            }

            // Clean guest environment via /usr/bin/env -i
            int envIdx = argv.indexOf("/usr/bin/env");
            assertTrue("has /usr/bin/env", envIdx > 0);
            assertEquals("env -i", "-i", argv.get(envIdx + 1));

            // Exact tail: /bin/sh -c -- <literal command> (no host shell interpolation)
            int n = argv.size();
            assertEquals("sh path", "/bin/sh", argv.get(n - 4));
            assertEquals("sh -c", "-c", argv.get(n - 3));
            assertEquals("sh --", "--", argv.get(n - 2));
            assertEquals("literal command preserved", nastyCmd, argv.get(n - 1));

            // Host environment variables
            File runTmp = new File(env.tmpBaseDir, "r1_abcd");
            Map<String, String> envWithSeccomp = LinuxProcessEngine.buildProotEnvironment(cfg, runTmp, false);
            assertEquals("PROOT_LOADER", env.prootLoader.getAbsolutePath(), envWithSeccomp.get("PROOT_LOADER"));
            assertEquals("PROOT_TMP_DIR", runTmp.getAbsolutePath(), envWithSeccomp.get("PROOT_TMP_DIR"));
            assertEquals("TMPDIR", runTmp.getAbsolutePath(), envWithSeccomp.get("TMPDIR"));
            assertFalse("PROOT_NO_SECCOMP absent when enabled", envWithSeccomp.containsKey("PROOT_NO_SECCOMP"));

            Map<String, String> envNoSeccomp = LinuxProcessEngine.buildProotEnvironment(cfg, runTmp, true);
            assertEquals("PROOT_NO_SECCOMP=1 when disabled", "1", envNoSeccomp.get("PROOT_NO_SECCOMP"));
        } finally {
            env.cleanup();
        }
    }

    private static void testValidationAndNoCommandLogging() throws Exception {
        TestEnv env = new TestEnv();
        try {
            final String secret = "SUPER_SECRET_USER_CMD_991188";
            LinuxProcessEngine.ProcessStarter failingStarter = new LinuxProcessEngine.ProcessStarter() {
                @Override
                public Process start(List<String> argv, Map<String, String> envMap, File cwd) throws IOException {
                    throw new IOException("execve failed (EACCES)");
                }
            };
            LinuxProcessEngine engine = new LinuxProcessEngine(
                    env.config(4096, 2000L),
                    failingStarter,
                    LinuxProcessTree.ProcessControl.noop(),
                    LinuxProcessEngine.SeccompMode.ENABLED
            );

            // Launch failure must throw IOException and NEVER contain the user command.
            try {
                engine.run("echo " + secret, 5);
                assertTrue("launch failure should throw", false);
            } catch (IOException expected) {
                assertNotContains("no command in launch exception", expected.getMessage(), secret);
            }

            // NUL byte rejection without echoing command
            try {
                engine.run(secret + "\0bad", 5);
                assertTrue("NUL command should throw", false);
            } catch (IOException expected) {
                assertNotContains("no command in NUL exception", expected.getMessage(), secret);
            }

            // Empty command / bad timeout
            try {
                engine.run("   ", 5);
                assertTrue("blank command should throw", false);
            } catch (IOException expected) {
                passed++;
            }
            try {
                engine.run("echo ok", 0);
                assertTrue("zero timeout should throw", false);
            } catch (IOException expected) {
                passed++;
            }
            try {
                engine.run("echo ok", -3);
                assertTrue("negative timeout should throw", false);
            } catch (IOException expected) {
                passed++;
            }

            // Oversized command (> 64 KiB)
            StringBuilder huge = new StringBuilder(LinuxProcessEngine.MAX_COMMAND_BYTES + 128);
            huge.append(secret);
            for (int i = 0; i < LinuxProcessEngine.MAX_COMMAND_BYTES; i++) {
                huge.append('x');
            }
            try {
                engine.run(huge.toString(), 5);
                assertTrue("oversized command should throw", false);
            } catch (IOException expected) {
                assertNotContains("no command in oversized exception", expected.getMessage(), secret);
            }

            // Missing rootfs / missing proot exec
            LinuxProcessEngine.Config missingRootfs = new LinuxProcessEngine.Config(
                    env.prootExec,
                    env.prootLoader,
                    new File(env.baseDir, "nonexistent-rootfs"),
                    env.workspaceDir,
                    env.tmpBaseDir,
                    4096,
                    2000L,
                    true
            );
            LinuxProcessEngine brokenEngine = new LinuxProcessEngine(
                    missingRootfs,
                    failingStarter,
                    LinuxProcessTree.ProcessControl.noop(),
                    LinuxProcessEngine.SeccompMode.ENABLED
            );
            try {
                brokenEngine.run(secret, 5);
                assertTrue("missing rootfs should throw", false);
            } catch (IOException expected) {
                assertNotContains("no command in missing rootfs exception", expected.getMessage(), secret);
            }

            // Verify persistent workspace file was never wiped
            assertTrue("workspace file preserved", new File(env.workspaceDir, "keep-me.txt").isFile());
        } finally {
            env.cleanup();
        }
    }

    private static void testSeccompAutoProbeAndStrictNoRetries() throws Exception {
        TestEnv env = new TestEnv();
        try {
            // Case A: Seccomp probe fails (exit 159 / SIGSYS), PROOT_NO_SECCOMP=1 probe succeeds.
            final List<String> recordedCommands = new CopyOnWriteArrayList<String>();
            final List<Boolean> recordedNoSeccomp = new CopyOnWriteArrayList<Boolean>();

            LinuxProcessEngine.ProcessStarter seccompBrokenStarter = new LinuxProcessEngine.ProcessStarter() {
                @Override
                public Process start(List<String> argv, Map<String, String> envMap, File cwd) {
                    String cmd = argv.get(argv.size() - 1);
                    boolean noSeccomp = "1".equals(envMap.get("PROOT_NO_SECCOMP"));
                    recordedCommands.add(cmd);
                    recordedNoSeccomp.add(noSeccomp);
                    if (LinuxProcessEngine.SECCOMP_PROBE_COMMAND.equals(cmd)) {
                        return noSeccomp
                                ? new FakeProcess(new byte[0], 0, true)
                                : new FakeProcess("seccomp SIGSYS".getBytes(StandardCharsets.UTF_8), 159, true);
                    }
                    // User command intentionally returns non-zero exit code 159 to verify NO RETRY!
                    if ("failing-user-cmd".equals(cmd)) {
                        return new FakeProcess("user-fail".getBytes(StandardCharsets.UTF_8), 159, true);
                    }
                    return new FakeProcess("ok-out\n".getBytes(StandardCharsets.UTF_8), 0, true);
                }
            };

            LinuxProcessEngine engine = new LinuxProcessEngine(
                    env.config(4096, 2000L),
                    seccompBrokenStarter,
                    LinuxProcessTree.ProcessControl.noop(),
                    LinuxProcessEngine.SeccompMode.AUTO
            );

            String res1 = engine.run("first-cmd", 10);
            assertEquals("first result", "ok-out\n[exit code: 0]", res1);
            assertTrue("engine switched to noSeccomp", engine.isUsingNoSeccomp());
            assertEquals("3 spawns: probe(seccomp), probe(noSeccomp), userCmd", 3, recordedCommands.size());
            assertEquals("spawn 0 is probe", LinuxProcessEngine.SECCOMP_PROBE_COMMAND, recordedCommands.get(0));
            assertEquals("spawn 0 seccomp on", Boolean.FALSE, recordedNoSeccomp.get(0));
            assertEquals("spawn 1 is probe", LinuxProcessEngine.SECCOMP_PROBE_COMMAND, recordedCommands.get(1));
            assertEquals("spawn 1 noSeccomp", Boolean.TRUE, recordedNoSeccomp.get(1));
            assertEquals("spawn 2 is user cmd", "first-cmd", recordedCommands.get(2));
            assertEquals("spawn 2 noSeccomp", Boolean.TRUE, recordedNoSeccomp.get(2));

            // Second command must skip probe and NEVER retry even when exiting 159!
            String res2 = engine.run("failing-user-cmd", 10);
            assertEquals("non-zero user cmd returned without retry", "user-fail\n[exit code: 159]", res2);
            assertEquals("strictly 1 additional spawn (no probe, no retry)", 4, recordedCommands.size());
            assertEquals("spawn 3 is failing-user-cmd", "failing-user-cmd", recordedCommands.get(3));

            // Case B: Both probes fail -> user command MUST NOT execute (0 times) and no command logged.
            final AtomicInteger userExecCount = new AtomicInteger(0);
            LinuxProcessEngine.ProcessStarter bothFailStarter = new LinuxProcessEngine.ProcessStarter() {
                @Override
                public Process start(List<String> argv, Map<String, String> envMap, File cwd) {
                    String cmd = argv.get(argv.size() - 1);
                    if (!LinuxProcessEngine.SECCOMP_PROBE_COMMAND.equals(cmd)) {
                        userExecCount.incrementAndGet();
                    }
                    return new FakeProcess("proot fatal".getBytes(StandardCharsets.UTF_8), 127, true);
                }
            };
            LinuxProcessEngine brokenEngine = new LinuxProcessEngine(
                    env.config(4096, 2000L),
                    bothFailStarter,
                    LinuxProcessTree.ProcessControl.noop(),
                    LinuxProcessEngine.SeccompMode.AUTO
            );
            try {
                brokenEngine.run("NEVER_RUN_SECRET_CMD", 10);
                assertTrue("both probes failing must throw", false);
            } catch (IOException expected) {
                assertEquals("user cmd never executed", 0, userExecCount.get());
                assertNotContains("user cmd not in probe error", expected.getMessage(), "NEVER_RUN_SECRET_CMD");
            }

            // Per-run tmp subdirs cleaned up
            String[] leftoverTmp = env.tmpBaseDir.list();
            assertEquals("no leftover per-run tmp dirs", 0, leftoverTmp == null ? 0 : leftoverTmp.length);
        } finally {
            env.cleanup();
        }
    }

    private static void testRealSubprocessOutputAndBoundedDrain() throws Exception {
        TestEnv env = new TestEnv();
        try {
            // 1. Combined stdout + stderr
            LinuxProcessEngine echoEngine = new LinuxProcessEngine(
                    env.config(64 * 1024, 2000L),
                    realChildStarter("echo_both"),
                    LinuxProcessTree.ProcessControl.noop(),
                    LinuxProcessEngine.SeccompMode.DISABLED
            );
            String out = echoEngine.run("dummy", 15);
            assertContains("has stdout", out, "stdout-line");
            assertContains("has stderr", out, "stderr-line");
            assertContains("has exit code 0", out, "[exit code: 0]");

            // 2. Non-zero exit without trailing newline
            LinuxProcessEngine nonzeroEngine = new LinuxProcessEngine(
                    env.config(64 * 1024, 2000L),
                    realChildStarter("no_newline_nonzero"),
                    LinuxProcessTree.ProcessControl.noop(),
                    LinuxProcessEngine.SeccompMode.DISABLED
            );
            assertEquals("formatted non-zero", "partial-error\n[exit code: 42]", nonzeroEngine.run("dummy", 15));

            // 3. Empty output exit 0
            LinuxProcessEngine emptyEngine = new LinuxProcessEngine(
                    env.config(64 * 1024, 2000L),
                    realChildStarter("empty_zero"),
                    LinuxProcessTree.ProcessControl.noop(),
                    LinuxProcessEngine.SeccompMode.DISABLED
            );
            assertEquals("empty output", "[exit code: 0]", emptyEngine.run("dummy", 15));

            // 4. Stdin closed immediately (EOF instead of hanging)
            LinuxProcessEngine stdinEngine = new LinuxProcessEngine(
                    env.config(64 * 1024, 2000L),
                    realChildStarter("read_stdin"),
                    LinuxProcessTree.ProcessControl.noop(),
                    LinuxProcessEngine.SeccompMode.DISABLED
            );
            String stdinOut = stdinEngine.run("dummy", 15);
            assertContains("stdin gets immediate EOF", stdinOut, "stdin_eof=true");
            assertContains("stdin exit 0", stdinOut, "[exit code: 0]");

            // 5. Large 1 MiB output drained completely with 1024-byte memory cap!
            int totalBytes = 1024 * 1024;
            int cap = 1024;
            LinuxProcessEngine bigEngine = new LinuxProcessEngine(
                    env.config(cap, 2000L),
                    realChildStarter("big_output", Integer.toString(totalBytes)),
                    LinuxProcessTree.ProcessControl.noop(),
                    LinuxProcessEngine.SeccompMode.DISABLED
            );
            String bigOut = bigEngine.run("dummy", 20);
            assertContains("truncation notice", bigOut, "[output truncated at 1024 bytes; " + (totalBytes - cap) + " bytes discarded]");
            assertContains("drained process exited 0", bigOut, "[exit code: 0]");

            // 6. Multi-byte UTF-8 boundary truncation (3-byte CJK + 4-byte emoji, cut at 11 bytes = mid emoji!)
            LinuxProcessEngine utf8Engine = new LinuxProcessEngine(
                    env.config(16, 2000L), // cap=16: "你好🚀" is 10 bytes, second "你好🚀" is 6+4=10 -> byte 16 cuts inside second '好' (bytes 13..15) or '🚀' (bytes 16..19)
                    realChildStarter("utf8_flood"),
                    LinuxProcessTree.ProcessControl.noop(),
                    LinuxProcessEngine.SeccompMode.DISABLED
            );
            String utf8Out = utf8Engine.run("dummy", 15);
            assertNotContains("no replacement char from mid-codepoint cut", utf8Out, "\uFFFD");
            assertContains("utf8 truncation notice", utf8Out, "[output truncated at 16 bytes;");
            assertContains("utf8 exit 0", utf8Out, "[exit code: 0]");

            // Direct trimIncompleteTrailingUtf8Length checks for every cut offset of 3-byte & 4-byte chars
            byte[] threeByte = "你好".getBytes(StandardCharsets.UTF_8); // 6 bytes
            assertEquals("3-byte cut at 4 -> 3", 3, LinuxProcessEngine.trimIncompleteTrailingUtf8Length(threeByte, 4));
            assertEquals("3-byte cut at 5 -> 3", 3, LinuxProcessEngine.trimIncompleteTrailingUtf8Length(threeByte, 5));
            assertEquals("3-byte complete at 6 -> 6", 6, LinuxProcessEngine.trimIncompleteTrailingUtf8Length(threeByte, 6));
            byte[] fourByte = "a🚀".getBytes(StandardCharsets.UTF_8); // 1 + 4 = 5 bytes
            assertEquals("4-byte cut at 2 -> 1", 1, LinuxProcessEngine.trimIncompleteTrailingUtf8Length(fourByte, 2));
            assertEquals("4-byte cut at 3 -> 1", 1, LinuxProcessEngine.trimIncompleteTrailingUtf8Length(fourByte, 3));
            assertEquals("4-byte cut at 4 -> 1", 1, LinuxProcessEngine.trimIncompleteTrailingUtf8Length(fourByte, 4));
            assertEquals("4-byte complete at 5 -> 5", 5, LinuxProcessEngine.trimIncompleteTrailingUtf8Length(fourByte, 5));
        } finally {
            env.cleanup();
        }
    }

    private static void testTimeoutCancelBusyAndRecovery() throws Exception {
        TestEnv env = new TestEnv();
        try {
            final AtomicReference<String> nextMode = new AtomicReference<String>("sleep");
            final AtomicReference<Process> lastStarted = new AtomicReference<Process>();
            final CountDownLatch startedLatch = new CountDownLatch(1);
            final AtomicInteger startCount = new AtomicInteger(0);

            LinuxProcessEngine.ProcessStarter switchableStarter = new LinuxProcessEngine.ProcessStarter() {
                @Override
                public Process start(List<String> argv, Map<String, String> envMap, File cwd) throws IOException {
                    startCount.incrementAndGet();
                    String mode = nextMode.get();
                    Process p = realChildStarter(mode, "20000").start(argv, envMap, cwd);
                    lastStarted.set(p);
                    if ("sleep".equals(mode)) {
                        startedLatch.countDown();
                    }
                    return p;
                }
            };

            final LinuxProcessEngine engine = new LinuxProcessEngine(
                    env.config(64 * 1024, 2000L),
                    switchableStarter,
                    LinuxProcessTree.ProcessControl.noop(),
                    LinuxProcessEngine.SeccompMode.DISABLED
            );

            // 1. Cancel when idle is a no-op and does not poison next run
            engine.cancel();
            nextMode.set("echo_both");
            String idleAfterCancel = engine.run("echo hi", 15);
            assertContains("idle cancel did not poison next run", idleAfterCancel, "[exit code: 0]");

            // 2. Timeout kills child and allows immediate recovery without retrying
            nextMode.set("sleep");
            int beforeTimeoutStarts = startCount.get();
            try {
                engine.run("SECRET_SLEEP_TIMEOUT", 1);
                assertTrue("timeout should throw IOException", false);
            } catch (IOException expected) {
                assertContains("timeout message", expected.getMessage().toLowerCase(), "timed out");
                assertNotContains("no command in timeout error", expected.getMessage(), "SECRET_SLEEP_TIMEOUT");
            }
            assertEquals("timeout did not retry command", beforeTimeoutStarts + 1, startCount.get());
            assertFalse("timed-out child process is dead", lastStarted.get().isAlive());

            // Immediate recovery after timeout
            nextMode.set("echo_both");
            String afterTimeout = engine.run("echo recovered", 15);
            assertContains("recovered after timeout", afterTimeout, "stdout-line");

            // 3. Non-blocking cancel from another thread + concurrent busy rejection + immediate recovery
            final CountDownLatch sleepRunning = new CountDownLatch(1);
            LinuxProcessEngine.ProcessStarter cancelStarter = new LinuxProcessEngine.ProcessStarter() {
                @Override
                public Process start(List<String> argv, Map<String, String> envMap, File cwd) throws IOException {
                    String mode = nextMode.get();
                    Process p = realChildStarter(mode, "30000").start(argv, envMap, cwd);
                    lastStarted.set(p);
                    if ("sleep".equals(mode)) {
                        sleepRunning.countDown();
                    }
                    return p;
                }
            };
            final LinuxProcessEngine cancelEngine = new LinuxProcessEngine(
                    env.config(64 * 1024, 2000L),
                    cancelStarter,
                    LinuxProcessTree.ProcessControl.noop(),
                    LinuxProcessEngine.SeccompMode.DISABLED
            );

            nextMode.set("sleep");
            final AtomicReference<Throwable> runError = new AtomicReference<Throwable>();
            final CountDownLatch runFinished = new CountDownLatch(1);
            Thread runnerThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        cancelEngine.run("SECRET_CANCEL_CMD", 30);
                    } catch (Throwable t) {
                        runError.set(t);
                    } finally {
                        runFinished.countDown();
                    }
                }
            }, "test-runner-thread");
            runnerThread.start();

            assertTrue("sleep child started", sleepRunning.await(10, TimeUnit.SECONDS));

            // Concurrent run must be rejected with busy IOException without disturbing active run
            try {
                cancelEngine.run("concurrent-cmd", 5);
                assertTrue("concurrent run must fail busy", false);
            } catch (IOException busy) {
                assertContains("busy error", busy.getMessage().toLowerCase(), "already running");
            }

            // Call cancel() and measure non-blocking latency
            long t0 = System.nanoTime();
            cancelEngine.cancel();
            long cancelElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertTrue("cancel() returned non-blocking (<200ms), was " + cancelElapsedMs + "ms", cancelElapsedMs < 200L);

            assertTrue("run() aborted promptly on cancel", runFinished.await(10, TimeUnit.SECONDS));
            assertTrue("run() threw IOException", runError.get() instanceof IOException);
            assertContains("cancel message", runError.get().getMessage().toLowerCase(), "cancelled");
            assertNotContains("no command in cancel error", runError.get().getMessage(), "SECRET_CANCEL_CMD");
            assertFalse("cancelled child is dead", lastStarted.get().isAlive());

            // Immediate recovery after cancel
            nextMode.set("echo_both");
            String afterCancel = cancelEngine.run("echo after-cancel", 15);
            assertContains("recovered after cancel", afterCancel, "[exit code: 0]");

            // Verify workspace persistent file untouched throughout all runs
            assertEquals(
                    "workspace content intact",
                    "persistent-data",
                    new String(Files.readAllBytes(new File(env.workspaceDir, "keep-me.txt").toPath()), StandardCharsets.UTF_8)
            );
        } finally {
            env.cleanup();
        }
    }

    private static String makeStatLine(int pid, String comm, char state, int ppid, long startTime) {
        // Fields: 1:pid 2:(comm) 3:state 4:ppid 5..21:zeros 22:starttime 23:vsize
        StringBuilder sb = new StringBuilder();
        sb.append(pid).append(" (").append(comm).append(") ").append(state).append(' ').append(ppid);
        for (int f = 5; f <= 21; f++) {
            sb.append(" 0");
        }
        sb.append(' ').append(startTime).append(" 1024\n");
        return sb.toString();
    }

    private static String makeStatusText(int ppid, int tracerPid, int uid) {
        return "Name:\ttest\nPPid:\t" + ppid + "\nTracerPid:\t" + tracerPid
                + "\nUid:\t" + uid + "\t" + uid + "\t" + uid + "\t" + uid + "\n";
    }

    private static void testProcParsingAndSafeDescendantTermination() throws Exception {
        // 1. Parse /proc/<pid>/stat with spaces and nested parentheses in comm
        String weirdStat = makeStatLine(205, "my (nested) comm", 'S', 100, 5555L);
        String weirdStatus = makeStatusText(100, 100, 10123);
        LinuxProcessTree.ProcEntry parsed = LinuxProcessTree.parseProcEntry(205, weirdStat, weirdStatus);
        assertTrue("parsed weird comm", parsed != null);
        assertEquals("pid", 205, parsed.pid);
        assertEquals("ppid", 100, parsed.ppid);
        assertEquals("tracerPid", 100, parsed.tracerPid);
        assertEquals("uid", 10123, parsed.uid);
        assertEquals("startTime", 5555L, parsed.startTime);
        assertEquals("state", 'S', parsed.state);

        // 2. Real ProcFsReader on synthetic temp /proc tree
        File fakeProc = Files.createTempDirectory("miuin-fake-proc-").toFile();
        try {
            writeBytes(new File(fakeProc, "100/stat"), makeStatLine(100, "libproot_exec.so", 'S', 50, 1000L).getBytes(StandardCharsets.UTF_8));
            writeBytes(new File(fakeProc, "100/status"), makeStatusText(50, 0, 10123).getBytes(StandardCharsets.UTF_8));
            writeBytes(new File(fakeProc, "202/stat"), makeStatLine(202, "sleep", 'S', 1, 1015L).getBytes(StandardCharsets.UTF_8));
            writeBytes(new File(fakeProc, "202/status"), makeStatusText(1, 100, 10123).getBytes(StandardCharsets.UTF_8));
            writeBytes(new File(fakeProc, "300/stat"), makeStatLine(300, "unrelated-app", 'S', 50, 1050L).getBytes(StandardCharsets.UTF_8));
            writeBytes(new File(fakeProc, "300/status"), makeStatusText(50, 0, 10123).getBytes(StandardCharsets.UTF_8));

            LinuxProcessTree.ProcFsReader fsReader = new LinuxProcessTree.ProcFsReader(fakeProc);
            Map<Integer, LinuxProcessTree.ProcEntry> snap = fsReader.snapshotAll();
            assertEquals("proc snapshot size", 3, snap.size());
            List<LinuxProcessTree.VerifiedTarget> fromFs = LinuxProcessTree.findDescendants(snap, 100, 1000L, 10123, 50);
            assertEquals("only tracee 202 found", 1, fromFs.size());
            assertEquals("tracee pid", 202, fromFs.get(0).pid);
        } finally {
            deleteTree(fakeProc);
        }

        // 3. Full graph discovery: PPid + TracerPid + unrelated PID exclusion + deepest-first ordering
        final int selfPid = 50;
        final int ownerUid = 10123;
        final int rootPid = 100;
        final long rootStart = 1000L;

        Map<Integer, LinuxProcessTree.ProcEntry> table = new HashMap<Integer, LinuxProcessTree.ProcEntry>();
        table.put(1, new LinuxProcessTree.ProcEntry(1, 0, 0, 0, 1L, 'S'));
        table.put(selfPid, new LinuxProcessTree.ProcEntry(selfPid, 1, 0, ownerUid, 500L, 'S'));
        table.put(rootPid, new LinuxProcessTree.ProcEntry(rootPid, selfPid, 0, ownerUid, rootStart, 'S'));
        // Direct child shell
        table.put(200, new LinuxProcessTree.ProcEntry(200, rootPid, rootPid, ownerUid, 1005L, 'S'));
        // Grandchild subshell
        table.put(201, new LinuxProcessTree.ProcEntry(201, 200, rootPid, ownerUid, 1010L, 'S'));
        // Double-forked daemon reparented to init (ppid=1) but traced by proot (tracerPid=100)
        table.put(202, new LinuxProcessTree.ProcEntry(202, 1, rootPid, ownerUid, 1015L, 'S'));
        // Child of double-forked daemon (ppid=202, tracerPid=0)
        table.put(203, new LinuxProcessTree.ProcEntry(203, 202, 0, ownerUid, 1020L, 'S'));
        // Unrelated sibling process in same app UID (MUST NOT BE KILLED)
        table.put(300, new LinuxProcessTree.ProcEntry(300, selfPid, 0, ownerUid, 1050L, 'S'));
        // Different UID process (MUST NOT BE KILLED)
        table.put(400, new LinuxProcessTree.ProcEntry(400, rootPid, rootPid, 10999, 1050L, 'S'));
        // Process older than rootStart (MUST NOT BE KILLED)
        table.put(500, new LinuxProcessTree.ProcEntry(500, rootPid, rootPid, ownerUid, 900L, 'S'));

        List<LinuxProcessTree.VerifiedTarget> found = LinuxProcessTree.findDescendants(
                table, rootPid, rootStart, ownerUid, selfPid
        );
        Set<Integer> foundPids = new HashSet<Integer>();
        for (int i = 0; i < found.size(); i++) {
            foundPids.add(found.get(i).pid);
        }
        assertEquals("exactly 4 verified descendants", 4, found.size());
        assertTrue("found 200", foundPids.contains(200));
        assertTrue("found 201", foundPids.contains(201));
        assertTrue("found 202 (double-forked tracee)", foundPids.contains(202));
        assertTrue("found 203 (child of tracee)", foundPids.contains(203));
        assertFalse("excluded selfPid", foundPids.contains(selfPid));
        assertFalse("excluded unrelated sibling 300", foundPids.contains(300));
        assertFalse("excluded different UID 400", foundPids.contains(400));
        assertFalse("excluded older startTime 500", foundPids.contains(500));

        // Verify deepest-first ordering (depth 2: 201 & 203 come before depth 1: 200 & 202)
        assertEquals("first two are depth 2", 2, found.get(0).depth);
        assertEquals("second is depth 2", 2, found.get(1).depth);
        assertEquals("third is depth 1", 1, found.get(2).depth);

        // 4. Multi-stage terminateTree with PID-reuse protection AND newly forked grandchild in grace window!
        final Map<Integer, LinuxProcessTree.ProcEntry> liveProc = new HashMap<Integer, LinuxProcessTree.ProcEntry>(table);
        final List<String> signalLog = new ArrayList<String>();
        final AtomicInteger snapshotCount = new AtomicInteger(0);

        LinuxProcessTree.ProcReader dynamicReader = new LinuxProcessTree.ProcReader() {
            @Override
            public LinuxProcessTree.ProcEntry readProcess(int pid) {
                return liveProc.get(pid);
            }

            @Override
            public Map<Integer, LinuxProcessTree.ProcEntry> snapshotAll() {
                int call = snapshotCount.incrementAndGet();
                if (call == 2) {
                    // During grace period:
                    // - 201 exited and its PID 201 was IMMEDIATELY REUSED by unrelated proc (startTime=9999)!
                    liveProc.put(201, new LinuxProcessTree.ProcEntry(201, 1, 0, ownerUid, 9999L, 'S'));
                    // - 200 spawned a new grandchild 204 during grace window!
                    liveProc.put(204, new LinuxProcessTree.ProcEntry(204, 200, rootPid, ownerUid, 1080L, 'S'));
                }
                return new HashMap<Integer, LinuxProcessTree.ProcEntry>(liveProc);
            }
        };

        LinuxProcessTree.SignalSender mockSender = new LinuxProcessTree.SignalSender() {
            @Override
            public boolean sendSignal(int pid, int signal) {
                signalLog.add(pid + ":" + signal);
                if (signal == LinuxProcessTree.SIGNAL_KILL) {
                    liveProc.remove(pid);
                }
                return true;
            }
        };

        LinuxProcessTree.ProcessControl ctrl = new LinuxProcessTree.ProcessControl(
                dynamicReader,
                mockSender,
                selfPid,
                ownerUid,
                30L,
                100L
        );

        StubbornFakeProcess stubbornRoot = new StubbornFakeProcess(rootPid);
        LinuxProcessTree.terminateTree(stubbornRoot, rootPid, rootStart, ctrl);

        assertTrue("SIGTERM sent to 201 before reuse", signalLog.contains("201:15"));
        assertFalse("SIGKILL NEVER sent to reused PID 201!", signalLog.contains("201:9"));
        assertTrue("SIGKILL sent to stubborn 202", signalLog.contains("202:9"));
        assertTrue("SIGKILL sent to newly forked 204", signalLog.contains("204:9"));
        assertTrue("SIGKILL sent to root 100", signalLog.contains("100:9"));
        assertFalse("NEVER signalled selfPid 50", signalLog.contains("50:15") || signalLog.contains("50:9"));
        assertFalse("NEVER signalled unrelated 300", signalLog.contains("300:15") || signalLog.contains("300:9"));
        assertFalse("NEVER signalled other UID 400", signalLog.contains("400:15") || signalLog.contains("400:9"));
        assertFalse("NEVER signalled older 500", signalLog.contains("500:15") || signalLog.contains("500:9"));
        assertTrue("stubborn root forcibly destroyed", stubbornRoot.killCalled.get());
        assertFalse("stubborn root no longer alive", stubbornRoot.isAlive());

        // 5. Root PID reuse defense: if rootPid was already reused (different startTime), NEVER signal it!
        signalLog.clear();
        liveProc.clear();
        liveProc.put(rootPid, new LinuxProcessTree.ProcEntry(rootPid, 1, 0, ownerUid, 88888L, 'S'));
        liveProc.put(777, new LinuxProcessTree.ProcEntry(777, rootPid, 0, ownerUid, 88890L, 'S'));
        StubbornFakeProcess reusedRootProc = new StubbornFakeProcess(rootPid);
        LinuxProcessTree.terminateTree(reusedRootProc, rootPid, rootStart, ctrl);
        assertEquals("zero OS signals sent when root PID was reused", 0, signalLog.size());
    }

    private static void testRaceCancelInterruptProbeFallbackAndOrphanPipe() throws Exception {
        TestEnv env = new TestEnv();
        try {
            // 1. Cancel racing inside ProcessStarter.start() (before attachProcess)
            final AtomicReference<LinuxProcessEngine> engineRef = new AtomicReference<LinuxProcessEngine>();
            final AtomicReference<FakeProcess> raceProcRef = new AtomicReference<FakeProcess>();
            LinuxProcessEngine raceEngine = new LinuxProcessEngine(
                    env.config(4096, 2000L),
                    new LinuxProcessEngine.ProcessStarter() {
                        @Override
                        public Process start(List<String> argv, Map<String, String> envMap, File cwd) {
                            FakeProcess fp = new FakeProcess(new byte[0], 0, false);
                            raceProcRef.set(fp);
                            engineRef.get().cancel();
                            return fp;
                        }
                    },
                    LinuxProcessTree.ProcessControl.noop(),
                    LinuxProcessEngine.SeccompMode.DISABLED
            );
            engineRef.set(raceEngine);
            try {
                raceEngine.run("SECRET_RACE_CMD", 10);
                assertTrue("pre-attach cancel must throw", false);
            } catch (IOException expected) {
                assertContains("pre-attach cancel msg", expected.getMessage().toLowerCase(), "cancelled");
                assertNotContains("no cmd in pre-attach cancel", expected.getMessage(), "SECRET_RACE_CMD");
            }
            assertTrue("pre-attach cancelled process terminated", raceProcRef.get().destroyed.get() || !raceProcRef.get().isAlive());

            // 2. Cancel during AUTO seccomp probe aborts probe, never executes user cmd, leaves runner recoverable
            final CountDownLatch probeStarted = new CountDownLatch(1);
            final AtomicInteger userExecs = new AtomicInteger(0);
            final AtomicBoolean probeShouldBlock = new AtomicBoolean(true);
            final LinuxProcessEngine probeCancelEngine = new LinuxProcessEngine(
                    env.config(4096, 5000L),
                    new LinuxProcessEngine.ProcessStarter() {
                        @Override
                        public Process start(List<String> argv, Map<String, String> envMap, File cwd) {
                            String cmd = argv.get(argv.size() - 1);
                            if (LinuxProcessEngine.SECCOMP_PROBE_COMMAND.equals(cmd)) {
                                if (probeShouldBlock.get()) {
                                    probeStarted.countDown();
                                    return new FakeProcess(new byte[0], 0, false);
                                }
                                return new FakeProcess(new byte[0], 0, true);
                            }
                            userExecs.incrementAndGet();
                            return new FakeProcess("recovered-ok\n".getBytes(StandardCharsets.UTF_8), 0, true);
                        }
                    },
                    LinuxProcessTree.ProcessControl.noop(),
                    LinuxProcessEngine.SeccompMode.AUTO
            );
            final AtomicReference<Throwable> probeCancelErr = new AtomicReference<Throwable>();
            final CountDownLatch probeCancelDone = new CountDownLatch(1);
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        probeCancelEngine.run("USER_CMD_SHOULD_NOT_RUN", 15);
                    } catch (Throwable err) {
                        probeCancelErr.set(err);
                    } finally {
                        probeCancelDone.countDown();
                    }
                }
            });
            t.start();
            assertTrue("probe started", probeStarted.await(5, TimeUnit.SECONDS));
            probeCancelEngine.cancel();
            assertTrue("probe cancel finished", probeCancelDone.await(5, TimeUnit.SECONDS));
            assertTrue("probe cancel threw IOException", probeCancelErr.get() instanceof IOException);
            assertEquals("user cmd never executed during cancelled probe", 0, userExecs.get());
            assertFalse("seccomp decision not poisoned", probeCancelEngine.isUsingNoSeccomp());

            // Recover immediately on next run
            probeShouldBlock.set(false);
            assertEquals("recovered after probe cancel", "recovered-ok\n[exit code: 0]", probeCancelEngine.run("ok-cmd", 10));
            assertEquals("user cmd executed once after recovery", 1, userExecs.get());

            // 3. Seccomp probe hangs (hits probeTimeoutMs) -> falls back to PROOT_NO_SECCOMP=1 cleanly!
            LinuxProcessEngine probeHangEngine = new LinuxProcessEngine(
                    env.config(4096, 250L),
                    new LinuxProcessEngine.ProcessStarter() {
                        @Override
                        public Process start(List<String> argv, Map<String, String> envMap, File cwd) {
                            String cmd = argv.get(argv.size() - 1);
                            boolean noSeccomp = "1".equals(envMap.get("PROOT_NO_SECCOMP"));
                            if (LinuxProcessEngine.SECCOMP_PROBE_COMMAND.equals(cmd)) {
                                return noSeccomp
                                        ? new FakeProcess(new byte[0], 0, true)
                                        : new FakeProcess(new byte[0], 0, false); // hangs until probeTimeoutMs
                            }
                            return new FakeProcess(("noSeccomp=" + noSeccomp + "\n").getBytes(StandardCharsets.UTF_8), 0, true);
                        }
                    },
                    LinuxProcessTree.ProcessControl.noop(),
                    LinuxProcessEngine.SeccompMode.AUTO
            );
            String hangFallbackRes = probeHangEngine.run("real-cmd", 5);
            assertEquals("fell back to noSeccomp after probe hang", "noSeccomp=true\n[exit code: 0]", hangFallbackRes);
            assertTrue("cached noSeccomp=true", probeHangEngine.isUsingNoSeccomp());

            // 4. Thread.interrupt() on running thread kills child, preserves interrupt flag, and allows recovery
            final CountDownLatch interruptRunning = new CountDownLatch(1);
            final AtomicReference<Process> interruptChild = new AtomicReference<Process>();
            final AtomicBoolean useSleep = new AtomicBoolean(true);
            final LinuxProcessEngine interruptEngine = new LinuxProcessEngine(
                    env.config(4096, 2000L),
                    new LinuxProcessEngine.ProcessStarter() {
                        @Override
                        public Process start(List<String> argv, Map<String, String> envMap, File cwd) throws IOException {
                            Process p = useSleep.get()
                                    ? realChildStarter("sleep", "20000").start(argv, envMap, cwd)
                                    : realChildStarter("echo_both").start(argv, envMap, cwd);
                            interruptChild.set(p);
                            if (useSleep.get()) {
                                interruptRunning.countDown();
                            }
                            return p;
                        }
                    },
                    LinuxProcessTree.ProcessControl.noop(),
                    LinuxProcessEngine.SeccompMode.DISABLED
            );
            final AtomicBoolean flagPreserved = new AtomicBoolean(false);
            final AtomicReference<Throwable> interruptErr = new AtomicReference<Throwable>();
            final CountDownLatch interruptDone = new CountDownLatch(1);
            Thread interruptTarget = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        interruptEngine.run("SECRET_INTERRUPT_CMD", 20);
                    } catch (Throwable err) {
                        interruptErr.set(err);
                        flagPreserved.set(Thread.currentThread().isInterrupted());
                    } finally {
                        interruptDone.countDown();
                    }
                }
            });
            interruptTarget.start();
            assertTrue("interrupt child started", interruptRunning.await(10, TimeUnit.SECONDS));
            interruptTarget.interrupt();
            assertTrue("interrupt run finished", interruptDone.await(10, TimeUnit.SECONDS));
            assertTrue("interrupt threw IOException", interruptErr.get() instanceof IOException);
            assertTrue("interrupt flag preserved", flagPreserved.get());
            assertNotContains("no cmd in interrupt error", interruptErr.get().getMessage(), "SECRET_INTERRUPT_CMD");
            assertFalse("interrupted child is dead", interruptChild.get().isAlive());
            useSleep.set(false);
            assertContains("recovered after interrupt", interruptEngine.run("after-int", 15), "[exit code: 0]");

            // 5. Orphan holding stdout pipe open after process exits does not hang run() forever
            LinuxProcessEngine orphanPipeEngine = new LinuxProcessEngine(
                    env.config(4096, 2000L),
                    new LinuxProcessEngine.ProcessStarter() {
                        @Override
                        public Process start(List<String> argv, Map<String, String> envMap, File cwd) {
                            final AtomicBoolean closed = new AtomicBoolean(false);
                            final InputStream blockingStream = new InputStream() {
                                private boolean sentFirst = false;

                                @Override
                                public int read() throws IOException {
                                    byte[] one = new byte[1];
                                    int n = read(one, 0, 1);
                                    return n == -1 ? -1 : (one[0] & 0xFF);
                                }

                                @Override
                                public int read(byte[] b, int off, int len) throws IOException {
                                    if (!sentFirst) {
                                        sentFirst = true;
                                        byte[] msg = "before-orphan\n".getBytes(StandardCharsets.UTF_8);
                                        int n = Math.min(len, msg.length);
                                        System.arraycopy(msg, 0, b, off, n);
                                        return n;
                                    }
                                    synchronized (this) {
                                        while (!closed.get()) {
                                            try {
                                                wait(500L);
                                            } catch (InterruptedException e) {
                                                return -1;
                                            }
                                        }
                                    }
                                    return -1;
                                }

                                @Override
                                public void close() {
                                    closed.set(true);
                                    synchronized (this) {
                                        notifyAll();
                                    }
                                }
                            };
                            return new Process() {
                                @Override public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
                                @Override public InputStream getInputStream() { return blockingStream; }
                                @Override public InputStream getErrorStream() { return new ByteArrayInputStream(new byte[0]); }
                                @Override public int waitFor() { return 0; }
                                @Override public boolean waitFor(long timeout, TimeUnit unit) { return true; }
                                @Override public int exitValue() { return 0; }
                                @Override public void destroy() {}
                                @Override public Process destroyForcibly() { return this; }
                                @Override public boolean isAlive() { return false; }
                            };
                        }
                    },
                    LinuxProcessTree.ProcessControl.noop(),
                    LinuxProcessEngine.SeccompMode.DISABLED
            );
            String orphanRes = orphanPipeEngine.run("bg-orphan", 5);
            assertEquals("returned cleanly despite orphan pipe holder", "before-orphan\n[exit code: 0]", orphanRes);
        } finally {
            env.cleanup();
        }
    }

    public static void main(String[] args) throws Exception {
        testArgvEnvAndNoInterpolation();
        testValidationAndNoCommandLogging();
        testSeccompAutoProbeAndStrictNoRetries();
        testRealSubprocessOutputAndBoundedDrain();
        testTimeoutCancelBusyAndRecovery();
        testProcParsingAndSafeDescendantTermination();
        testRaceCancelInterruptProbeFallbackAndOrphanPipe();
        System.out.println("[PASS] LinuxRunnerTest: " + passed + " assertions passed.");
    }
}
