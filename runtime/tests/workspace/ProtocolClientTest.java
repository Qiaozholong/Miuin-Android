package dev.miuin.app;

/** Desktop contract checks for the client-side RuntimeProtocol copy. */
public final class ProtocolClientTest {

    private ProtocolClientTest() {
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void eq(long expected, long actual, String message) {
        if (expected != actual) {
            throw new AssertionError(message + ": expected " + expected + " got " + actual);
        }
    }

    public static void main(String[] args) {
        eq(1, RuntimeProtocol.PROTOCOL_MAJOR, "protocol major");
        eq(1, RuntimeProtocol.PROTOCOL_MINOR, "protocol minor");
        check(RuntimeProtocol.FEATURE_WORKSPACE != 0, "workspace feature bit");
        check((RuntimeProtocol.CLIENT_FEATURES & RuntimeProtocol.FEATURE_WORKSPACE) != 0,
                "client requests workspace feature");
        eq(RuntimeProtocol.TX_CANCEL + 1, RuntimeProtocol.TX_WORKSPACE, "tx workspace");
        eq(60, RuntimeProtocol.MAX_TIMEOUT_SECONDS, "legacy timeout");
        eq(60, RuntimeProtocol.clampTimeoutSeconds(600), "legacy timeout clamp");
        eq(1, RuntimeProtocol.clampWorkspaceTimeoutSeconds(0), "workspace clamp low");
        eq(600, RuntimeProtocol.clampWorkspaceTimeoutSeconds(900), "workspace clamp high");
        check(!RuntimeProtocol.isWorkspaceSupported(0, 0), "old runtime unsupported");
        check(!RuntimeProtocol.isWorkspaceSupported(1, 0), "feature missing unsupported");
        check(RuntimeProtocol.isWorkspaceSupported(1, RuntimeProtocol.FEATURE_WORKSPACE),
                "workspace supported");
        check(RuntimeProtocol.BIND_TIMEOUT_MS > 0L, "bind timeout");
        check(RuntimeProtocol.HANDSHAKE_TIMEOUT_MS > 0L, "handshake timeout");
        check(RuntimeProtocol.WORKSPACE_TIMEOUT_GRACE_SECONDS > 0L, "workspace grace");
        check(RuntimeProtocol.isValidRequestId("tool-abc_123"), "request id valid");
        check(!RuntimeProtocol.isValidRequestId("dir/../x"), "request id slash");
        check(RuntimeProtocol.isValidToolName("execute_python"), "tool name");
        check(!RuntimeProtocol.isValidToolName("Linux_Shell"), "uppercase tool");
        check(!RuntimeProtocol.isValidToolName("a b"), "space tool");
        check(RuntimeProtocol.isMajorCompatible(1), "major compatible");
        check(!RuntimeProtocol.isMajorCompatible(0), "major mismatch");
        System.out.println("[PASS] ProtocolClientTest");
    }
}
