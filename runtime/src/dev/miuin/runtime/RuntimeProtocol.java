package dev.miuin.runtime;

/**
 * Shared contract constants for the Miuin Runtime Binder service (server side copy).
 *
 * <p>Security invariants enforced by the service:
 * <ul>
 *   <li>Only the same-signature {@code dev.miuin.app} package may bind or transact.</li>
 *   <li>Every transaction re-verifies the kernel-provided calling UID.</li>
 *   <li>Protocol major version mismatch fails closed.</li>
 *   <li>Single-flight execution with non-blocking cancel; no retry or replay.</li>
 *   <li>Strict size limits on request IDs, commands, and returned output.</li>
 * </ul>
 */
final class RuntimeProtocol {

    static final String RUNTIME_PACKAGE = "dev.miuin.runtime";
    static final String CLIENT_PACKAGE = "dev.miuin.app";
    static final String SERVICE_CLASS = "dev.miuin.runtime.RuntimeService";
    static final String ACTION_BIND = "dev.miuin.runtime.action.BIND_RUNTIME";
    static final String PERMISSION_BIND = "dev.miuin.runtime.permission.BIND_RUNTIME";
    static final String DESCRIPTOR = "dev.miuin.runtime.IRuntimeService";

    static final String ROOTFS_ENTRY = "miuin/rootfs.gz";
    static final String ROOTFS_SHA256_ENTRY = "miuin/rootfs.sha256";

    static final int PROTOCOL_MAJOR = 1;
    static final int PROTOCOL_MINOR = 0;
    static final int FEATURE_SSE_NONE = 0;

    static final int TX_HANDSHAKE = android.os.IBinder.FIRST_CALL_TRANSACTION + 0;
    static final int TX_RUN = android.os.IBinder.FIRST_CALL_TRANSACTION + 1;
    static final int TX_CANCEL = android.os.IBinder.FIRST_CALL_TRANSACTION + 2;

    static final int MAX_REQUEST_ID_CHARS = 64;
    static final int MAX_COMMAND_UTF8_BYTES = 2048;
    static final int MAX_OUTPUT_UTF8_BYTES = 8192;
    static final int MAX_TIMEOUT_SECONDS = 60;

    // Handshake result
    static final int HANDSHAKE_OK = 0;
    static final int HANDSHAKE_MAJOR_MISMATCH = 1;
    static final int HANDSHAKE_DENIED = 2;

    // Run result status
    static final int STATUS_OK = 0;
    static final int STATUS_CANCELLED = 1;
    static final int STATUS_TIMEOUT = 2;
    static final int STATUS_ERROR = 3;
    static final int STATUS_BUSY = 4;
    static final int STATUS_DENIED = 5;

    static boolean isValidRequestId(String id) {
        if (id == null || id.isEmpty() || id.length() > MAX_REQUEST_ID_CHARS) {
            return false;
        }
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '_' || c == '-';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    static boolean isMajorCompatible(int clientMajor) {
        return clientMajor == PROTOCOL_MAJOR;
    }

    static int clampTimeoutSeconds(int seconds) {
        if (seconds < 1) {
            return 1;
        }
        return Math.min(seconds, MAX_TIMEOUT_SECONDS);
    }

    private RuntimeProtocol() {
    }
}
