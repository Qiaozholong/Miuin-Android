package dev.miuin.runtime;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Pure-Java process-tree discovery and safe multi-stage termination for PRoot guests.
 *
 * <p>Uses {@code /proc/<pid>/stat} and {@code /proc/<pid>/status} to discover guest descendants
 * by both parent-child ({@code PPid}) and ptrace ({@code TracerPid}) relationships, while
 * strictly verifying UID, start time, and self-PID exclusions to avoid signalling unrelated
 * processes or recycled PIDs.
 */
final class LinuxProcessTree {

    static final int SIGNAL_TERM = 15;
    static final int SIGNAL_KILL = 9;

    static final long DEFAULT_GRACE_PERIOD_MS = 250L;
    static final long DEFAULT_FORCE_WAIT_MS = 500L;

    private static final int MAX_PROC_FILE_BYTES = 16 * 1024;

    private LinuxProcessTree() {
    }

    /** Signal delivery abstraction (wired to {@code android.system.Os.kill} on Android). */
    interface SignalSender {
        boolean sendSignal(int pid, int signal);
    }

    /** Process metadata reader abstraction (wired to {@code /proc} on Linux/Android). */
    interface ProcReader {
        ProcEntry readProcess(int pid);

        Map<Integer, ProcEntry> snapshotAll();
    }

    /** Parsed subset of {@code /proc/<pid>/stat} and {@code /proc/<pid>/status}. */
    static final class ProcEntry {
        final int pid;
        final int ppid;
        final int tracerPid;
        final int uid;
        final long startTime;
        final char state;

        ProcEntry(int pid, int ppid, int tracerPid, int uid, long startTime, char state) {
            this.pid = pid;
            this.ppid = ppid;
            this.tracerPid = tracerPid;
            this.uid = uid;
            this.startTime = startTime;
            this.state = state;
        }
    }

    /** Verified descendant target with start-time identity and tree depth. */
    static final class VerifiedTarget {
        final int pid;
        final long startTime;
        final int depth;

        VerifiedTarget(int pid, long startTime, int depth) {
            this.pid = pid;
            this.startTime = startTime;
            this.depth = depth;
        }
    }

    /** Host-specific process control wiring. */
    static final class ProcessControl {
        final ProcReader procReader;
        final SignalSender signalSender;
        final int selfPid;
        final int ownerUid;
        final long gracePeriodMs;
        final long forceWaitMs;

        ProcessControl(
                ProcReader procReader,
                SignalSender signalSender,
                int selfPid,
                int ownerUid,
                long gracePeriodMs,
                long forceWaitMs
        ) {
            this.procReader = procReader;
            this.signalSender = signalSender;
            this.selfPid = selfPid;
            this.ownerUid = ownerUid;
            this.gracePeriodMs = Math.max(0L, gracePeriodMs);
            this.forceWaitMs = Math.max(50L, forceWaitMs);
        }

        static ProcessControl noop() {
            return new ProcessControl(null, null, -1, -1, DEFAULT_GRACE_PERIOD_MS, DEFAULT_FORCE_WAIT_MS);
        }
    }

    /** Reads process metadata from a Linux {@code /proc}-compatible directory. */
    static final class ProcFsReader implements ProcReader {
        private final File procRoot;

        ProcFsReader(File procRoot) {
            this.procRoot = procRoot;
        }

        @Override
        public ProcEntry readProcess(int pid) {
            if (pid <= 0 || procRoot == null) {
                return null;
            }
            File pidDir = new File(procRoot, Integer.toString(pid));
            return readProcessDir(pid, pidDir);
        }

        @Override
        public Map<Integer, ProcEntry> snapshotAll() {
            Map<Integer, ProcEntry> result = new HashMap<Integer, ProcEntry>();
            if (procRoot == null || !procRoot.isDirectory()) {
                return result;
            }
            String[] names;
            try {
                names = procRoot.list();
            } catch (SecurityException e) {
                return result;
            }
            if (names == null) {
                return result;
            }
            for (int i = 0; i < names.length; i++) {
                int pid = parsePositiveInt(names[i]);
                if (pid <= 1) {
                    continue;
                }
                ProcEntry entry = readProcessDir(pid, new File(procRoot, names[i]));
                if (entry != null) {
                    result.put(pid, entry);
                }
            }
            return result;
        }

        private static ProcEntry readProcessDir(int expectedPid, File pidDir) {
            String statText = readSmallUtf8(new File(pidDir, "stat"));
            if (statText == null) {
                return null;
            }
            String statusText = readSmallUtf8(new File(pidDir, "status"));
            if (statusText == null) {
                return null;
            }
            return parseProcEntry(expectedPid, statText, statusText);
        }
    }

    /**
     * Parses a {@link ProcEntry} from {@code /proc/<pid>/stat} and {@code /proc/<pid>/status}.
     * Handles process names containing spaces and nested parentheses by locating the last {@code ')'}.
     */
    static ProcEntry parseProcEntry(int expectedPid, String statLine, String statusText) {
        if (statLine == null || statusText == null) {
            return null;
        }
        int closeParen = statLine.lastIndexOf(')');
        if (closeParen <= 0 || closeParen + 2 >= statLine.length()) {
            return null;
        }
        String prefix = statLine.substring(0, closeParen);
        int openParen = prefix.indexOf('(');
        if (openParen <= 0) {
            return null;
        }
        int parsedPid = parsePositiveInt(prefix.substring(0, openParen).trim());
        if (parsedPid <= 0 || (expectedPid > 0 && parsedPid != expectedPid)) {
            return null;
        }

        String tail = statLine.substring(closeParen + 1).trim();
        String[] fields = tail.split("\\s+");
        // After ") ": field[0]=state(3), field[1]=ppid(4), ..., field[19]=starttime(22).
        if (fields.length < 20 || fields[0].isEmpty()) {
            return null;
        }
        char state = fields[0].charAt(0);
        int statPpid = parseNonNegativeInt(fields[1]);
        long startTime = parseNonNegativeLong(fields[19]);
        if (statPpid < 0 || startTime < 0L) {
            return null;
        }

        int statusPpid = -1;
        int tracerPid = 0;
        int uid = -1;

        String[] lines = statusText.split("\\r?\\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.startsWith("PPid:")) {
                statusPpid = parseNonNegativeInt(line.substring(5).trim());
            } else if (line.startsWith("TracerPid:")) {
                int parsedTracer = parseNonNegativeInt(line.substring(10).trim());
                if (parsedTracer >= 0) {
                    tracerPid = parsedTracer;
                }
            } else if (line.startsWith("Uid:")) {
                String rest = line.substring(4).trim();
                String[] parts = rest.split("\\s+");
                if (parts.length > 0) {
                    uid = parseNonNegativeInt(parts[0]);
                }
            }
        }

        if (uid < 0) {
            return null;
        }
        int effectivePpid = statusPpid >= 0 ? statusPpid : statPpid;
        return new ProcEntry(parsedPid, effectivePpid, tracerPid, uid, startTime, state);
    }

    /**
     * Discovers all verified guest descendants and PRoot tracees rooted at {@code rootPid},
     * sorted deepest-first so leaf processes are signalled before intermediate parents.
     */
    static List<VerifiedTarget> findDescendants(
            Map<Integer, ProcEntry> snapshot,
            int rootPid,
            long rootStartTime,
            int ownerUid,
            int selfPid
    ) {
        if (snapshot == null || snapshot.isEmpty() || rootPid <= 1 || ownerUid < 0) {
            return Collections.emptyList();
        }

        Map<Integer, Integer> depths = new HashMap<Integer, Integer>();
        depths.put(rootPid, 0);

        Map<Integer, Long> matchedStartTimes = new LinkedHashMap<Integer, Long>();
        boolean changed = true;
        while (changed) {
            changed = false;
            for (ProcEntry entry : snapshot.values()) {
                if (entry == null) {
                    continue;
                }
                int pid = entry.pid;
                if (pid <= 1 || pid == selfPid || pid == rootPid || depths.containsKey(pid)) {
                    continue;
                }
                if (entry.uid != ownerUid) {
                    continue;
                }
                if (rootStartTime >= 0L && entry.startTime < rootStartTime) {
                    continue;
                }

                Integer parentDepth = null;
                if (entry.tracerPid > 1 && depths.containsKey(entry.tracerPid)) {
                    parentDepth = depths.get(entry.tracerPid);
                }
                if (entry.ppid > 1 && depths.containsKey(entry.ppid)) {
                    Integer ppidDepth = depths.get(entry.ppid);
                    if (parentDepth == null || ppidDepth.intValue() > parentDepth.intValue()) {
                        parentDepth = ppidDepth;
                    }
                }
                if (parentDepth != null) {
                    depths.put(pid, parentDepth.intValue() + 1);
                    matchedStartTimes.put(pid, entry.startTime);
                    changed = true;
                }
            }
        }

        List<VerifiedTarget> targets = new ArrayList<VerifiedTarget>(matchedStartTimes.size());
        for (Map.Entry<Integer, Long> e : matchedStartTimes.entrySet()) {
            int pid = e.getKey().intValue();
            int depth = depths.get(pid).intValue();
            targets.add(new VerifiedTarget(pid, e.getValue().longValue(), depth));
        }
        Collections.sort(targets, new Comparator<VerifiedTarget>() {
            @Override
            public int compare(VerifiedTarget a, VerifiedTarget b) {
                if (a.depth != b.depth) {
                    return Integer.compare(b.depth, a.depth);
                }
                return Integer.compare(b.pid, a.pid);
            }
        });
        return targets;
    }

    /**
     * Captures the process start time from {@code /proc} right after launch for PID-reuse verification.
     */
    static long captureStartTime(ProcessControl control, int pid) {
        if (control == null || control.procReader == null || pid <= 1) {
            return -1L;
        }
        ProcEntry entry = control.procReader.readProcess(pid);
        if (entry == null) {
            return -1L;
        }
        if (control.ownerUid >= 0 && entry.uid != control.ownerUid) {
            return -1L;
        }
        return entry.startTime;
    }

    /**
     * Safely terminates a PRoot process and its verified guest descendants/tracees.
     *
     * <p>Snapshots tracees before killing PRoot so double-forked guest processes cannot escape
     * after PRoot detaches; sends {@code SIGTERM} first (allowing {@code --kill-on-exit} clean
     * shutdown), waits a bounded grace period, then re-snapshots and sends {@code SIGKILL} only
     * to PIDs whose UID and {@code starttime} still match.
     */
    static void terminateTree(Process process, int rootPid, long rootStartTime, ProcessControl control) {
        if (process == null) {
            return;
        }
        ProcessControl ctrl = control != null ? control : ProcessControl.noop();
        boolean canInspectProc = ctrl.procReader != null
                && ctrl.signalSender != null
                && rootPid > 1
                && rootPid != ctrl.selfPid
                && ctrl.ownerUid >= 0;

        Map<Integer, VerifiedTarget> knownDescendants = new LinkedHashMap<Integer, VerifiedTarget>();

        // Stage 1: Snapshot descendants while PRoot is still alive, then send SIGTERM.
        if (canInspectProc && isSameLiveProcess(ctrl, rootPid, rootStartTime)) {
            mergeTargets(
                    knownDescendants,
                    findDescendants(ctrl.procReader.snapshotAll(), rootPid, rootStartTime, ctrl.ownerUid, ctrl.selfPid)
            );
            signalVerifiedDescendants(ctrl, knownDescendants, SIGNAL_TERM);
            signalVerifiedRoot(ctrl, rootPid, rootStartTime, SIGNAL_TERM);
        }

        try {
            process.destroy();
        } catch (RuntimeException ignored) {
        }

        boolean rootExited = waitForExitQuietly(process, ctrl.gracePeriodMs);

        // Stage 2: Re-snapshot if still alive, then SIGKILL remaining verified descendants and root.
        boolean anyDescendantAlive = canInspectProc && hasLiveVerifiedDescendant(ctrl, knownDescendants);
        if (!rootExited || anyDescendantAlive) {
            if (canInspectProc && isSameLiveProcess(ctrl, rootPid, rootStartTime)) {
                mergeTargets(
                        knownDescendants,
                        findDescendants(ctrl.procReader.snapshotAll(), rootPid, rootStartTime, ctrl.ownerUid, ctrl.selfPid)
                );
            }
            if (canInspectProc) {
                signalVerifiedDescendants(ctrl, knownDescendants, SIGNAL_KILL);
                signalVerifiedRoot(ctrl, rootPid, rootStartTime, SIGNAL_KILL);
            }
            try {
                process.destroyForcibly();
            } catch (RuntimeException ignored) {
            }
            waitForExitQuietly(process, ctrl.forceWaitMs);
        }

        // Stage 3: Final sweep for any verified descendant that survived root teardown.
        if (canInspectProc && !knownDescendants.isEmpty()) {
            signalVerifiedDescendants(ctrl, knownDescendants, SIGNAL_KILL);
        }
    }

    private static void mergeTargets(
            Map<Integer, VerifiedTarget> targetMap,
            List<VerifiedTarget> freshTargets
    ) {
        for (int i = 0; i < freshTargets.size(); i++) {
            VerifiedTarget t = freshTargets.get(i);
            VerifiedTarget existing = targetMap.get(t.pid);
            if (existing == null || existing.startTime == t.startTime) {
                targetMap.put(t.pid, t);
            }
        }
    }

    private static boolean hasLiveVerifiedDescendant(
            ProcessControl ctrl,
            Map<Integer, VerifiedTarget> targets
    ) {
        for (VerifiedTarget target : targets.values()) {
            if (isSameLiveProcess(ctrl, target.pid, target.startTime)) {
                return true;
            }
        }
        return false;
    }

    private static void signalVerifiedDescendants(
            ProcessControl ctrl,
            Map<Integer, VerifiedTarget> targets,
            int signal
    ) {
        List<VerifiedTarget> ordered = new ArrayList<VerifiedTarget>(targets.values());
        Collections.sort(ordered, new Comparator<VerifiedTarget>() {
            @Override
            public int compare(VerifiedTarget a, VerifiedTarget b) {
                if (a.depth != b.depth) {
                    return Integer.compare(b.depth, a.depth);
                }
                return Integer.compare(b.pid, a.pid);
            }
        });
        Set<Integer> signalled = new HashSet<Integer>();
        for (int i = 0; i < ordered.size(); i++) {
            VerifiedTarget target = ordered.get(i);
            if (target.pid <= 1 || target.pid == ctrl.selfPid || !signalled.add(target.pid)) {
                continue;
            }
            if (isSameLiveProcess(ctrl, target.pid, target.startTime)) {
                ctrl.signalSender.sendSignal(target.pid, signal);
            }
        }
    }

    private static void signalVerifiedRoot(
            ProcessControl ctrl,
            int rootPid,
            long rootStartTime,
            int signal
    ) {
        if (rootPid <= 1 || rootPid == ctrl.selfPid) {
            return;
        }
        if (isSameLiveProcess(ctrl, rootPid, rootStartTime)) {
            ctrl.signalSender.sendSignal(rootPid, signal);
        }
    }

    static boolean isSameLiveProcess(ProcessControl ctrl, int pid, long expectedStartTime) {
        if (ctrl == null || ctrl.procReader == null || pid <= 1 || pid == ctrl.selfPid) {
            return false;
        }
        ProcEntry current = ctrl.procReader.readProcess(pid);
        if (current == null) {
            return false;
        }
        if (current.state == 'Z' || current.state == 'X') {
            return false;
        }
        if (ctrl.ownerUid >= 0 && current.uid != ctrl.ownerUid) {
            return false;
        }
        if (expectedStartTime >= 0L && current.startTime != expectedStartTime) {
            return false;
        }
        return true;
    }

    private static boolean waitForExitQuietly(Process process, long timeoutMs) {
        if (timeoutMs <= 0L) {
            return !process.isAlive();
        }
        boolean interrupted = false;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        try {
            while (true) {
                long remainingNs = deadline - System.nanoTime();
                if (remainingNs <= 0L) {
                    return !process.isAlive();
                }
                try {
                    return process.waitFor(remainingNs, TimeUnit.NANOSECONDS);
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

    /**
     * Best-effort extraction of an OS process ID on Java 8 / Android API 26-35.
     * Returns {@code -1} if the process implementation does not expose a positive integer PID.
     */
    static int extractPid(Process process) {
        if (process == null) {
            return -1;
        }
        // Try Java 9+ Process.pid() via reflection (safe on Java 8 / Android API 26-33).
        try {
            Method pidMethod = Process.class.getMethod("pid");
            Object result = pidMethod.invoke(process);
            if (result instanceof Number) {
                long val = ((Number) result).longValue();
                if (val > 0L && val <= Integer.MAX_VALUE) {
                    return (int) val;
                }
            }
        } catch (Throwable ignored) {
        }

        // Fall back to declared field "pid" (Android UNIXProcess / ProcessImpl).
        Class<?> cls = process.getClass();
        while (cls != null && cls != Object.class) {
            try {
                Field pidField = cls.getDeclaredField("pid");
                pidField.setAccessible(true);
                Object val = pidField.get(process);
                if (val instanceof Number) {
                    long num = ((Number) val).longValue();
                    if (num > 0L && num <= Integer.MAX_VALUE) {
                        return (int) num;
                    }
                }
                return -1;
            } catch (NoSuchFieldException e) {
                cls = cls.getSuperclass();
            } catch (Throwable ignored) {
                return -1;
            }
        }
        return -1;
    }

    private static String readSmallUtf8(File file) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(file);
            ByteArrayOutputStream out = new ByteArrayOutputStream(256);
            byte[] buf = new byte[512];
            int total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                int toWrite = Math.min(n, MAX_PROC_FILE_BYTES - total);
                if (toWrite > 0) {
                    out.write(buf, 0, toWrite);
                    total += toWrite;
                }
                if (total >= MAX_PROC_FILE_BYTES) {
                    break;
                }
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException | SecurityException e) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static int parsePositiveInt(String text) {
        int value = parseNonNegativeInt(text);
        return value > 0 ? value : -1;
    }

    private static int parseNonNegativeInt(String text) {
        if (text == null || text.isEmpty()) {
            return -1;
        }
        long val = 0L;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
            val = val * 10L + (c - '0');
            if (val > Integer.MAX_VALUE) {
                return -1;
            }
        }
        return (int) val;
    }

    private static long parseNonNegativeLong(String text) {
        if (text == null || text.isEmpty()) {
            return -1L;
        }
        long val = 0L;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') {
                return -1L;
            }
            if (val > (Long.MAX_VALUE - (c - '0')) / 10L) {
                return -1L;
            }
            val = val * 10L + (c - '0');
        }
        return val;
    }
}
