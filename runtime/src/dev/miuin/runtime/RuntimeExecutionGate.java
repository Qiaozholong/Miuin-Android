package dev.miuin.runtime;

import java.util.concurrent.locks.ReentrantLock;

/**
 * Process-wide non-blocking gate that serializes PRoot-backed command execution and workspace
 * operations across the Binder service and the Runtime UI runner where feasible.
 *
 * <p>The lock is reentrant so a service operation may hold the gate for its whole transaction and
 * then call {@code LinuxRunner.run}, which enters the gate again on the same thread.
 */
final class RuntimeExecutionGate {

    private static final ReentrantLock LOCK = new ReentrantLock();

    private RuntimeExecutionGate() {
    }

    /** Non-blocking attempt to enter the gate. Callers must pair a {@code true} with {@link #exit()}. */
    static boolean tryEnter() {
        return LOCK.tryLock();
    }

    static void exit() {
        if (LOCK.isHeldByCurrentThread()) {
            LOCK.unlock();
        }
    }

    static boolean isBusy() {
        return LOCK.isLocked();
    }
}
