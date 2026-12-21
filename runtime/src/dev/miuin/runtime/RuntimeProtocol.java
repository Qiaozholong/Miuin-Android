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
 *   <li>Strict size limits on request IDs, commands, tool arguments, and returned output.</li>
 *   <li>Typed workspace tools are an additional negotiated feature (minor version 1).</li>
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
    static final int PROTOCOL_MINOR = 1;
    static final int FEATURE_NONE = 0;
    static final int FEATURE_SSE_NONE = 0;
    static final int FEATURE_WORKSPACE = 1 << 0;
    static final int SERVER_FEATURES = FEATURE_WORKSPACE;

    static final int TX_HANDSHAKE = android.os.IBinder.FIRST_CALL_TRANSACTION + 0;
    static final int TX_RUN = android.os.IBinder.FIRST_CALL_TRANSACTION + 1;
    static final int TX_CANCEL = android.os.IBinder.FIRST_CALL_TRANSACTION + 2;
    static final int TX_WORKSPACE = android.os.IBinder.FIRST_CALL_TRANSACTION + 3;

    static final int MAX_REQUEST_ID_CHARS = 64;
    static final int MAX_TOOL_NAME_CHARS = 32;
    static final int MAX_COMMAND_UTF8_BYTES = 2048;
    static final int MAX_OUTPUT_UTF8_BYTES = 8192;
    static final int MAX_TIMEOUT_SECONDS = 60;
    static final int MAX_WORKSPACE_TIMEOUT_SECONDS = 600;
    static final int MAX_WORKSPACE_ARGS_UTF8_BYTES = 400 * 1024;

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

    static boolean isValidToolName(String tool) {
        if (tool == null || tool.isEmpty() || tool.length() > MAX_TOOL_NAME_CHARS) {
            return false;
        }
        for (int i = 0; i < tool.length(); i++) {
            char c = tool.charAt(i);
            boolean lower = c >= 'a' && c <= 'z';
            boolean other = c >= '0' && c <= '9' || c == '_';
            if (i == 0) {
                if (!lower) {
                    return false;
                }
            } else if (!lower && !other) {
                return false;
            }
        }
        return true;
    }

    static boolean isMajorCompatible(int clientMajor) {
        return clientMajor == PROTOCOL_MAJOR;
    }

    static boolean isWorkspaceSupported(int serverMinor, int serverFeatures) {
        return serverMinor >= 1 && (serverFeatures & FEATURE_WORKSPACE) != 0;
    }

    static int clampTimeoutSeconds(int seconds) {
        if (seconds < 1) {
            return 1;
        }
        return Math.min(seconds, MAX_TIMEOUT_SECONDS);
    }

    static int clampWorkspaceTimeoutSeconds(int seconds) {
        if (seconds < 1) {
            return 1;
        }
        return Math.min(seconds, MAX_WORKSPACE_TIMEOUT_SECONDS);
    }

    private RuntimeProtocol() {
    }
}
