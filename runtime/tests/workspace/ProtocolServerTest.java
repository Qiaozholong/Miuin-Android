package dev.miuin.runtime;

/** Desktop contract checks for the server-side RuntimeProtocol copy. */
public final class ProtocolServerTest {

    private ProtocolServerTest() {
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
        check(RuntimeProtocol.PROTOCOL_MINOR >= 1, "protocol minor >= 1");
        check(RuntimeProtocol.FEATURE_WORKSPACE != 0, "workspace feature bit");
        check((RuntimeProtocol.SERVER_FEATURES & RuntimeProtocol.FEATURE_WORKSPACE) != 0,
                "server advertises workspace feature");
        eq(RuntimeProtocol.TX_CANCEL + 1, RuntimeProtocol.TX_WORKSPACE, "tx workspace");
        eq(2048, RuntimeProtocol.MAX_COMMAND_UTF8_BYTES, "legacy command limit");
        eq(8192, RuntimeProtocol.MAX_OUTPUT_UTF8_BYTES, "legacy output limit");
        eq(60, RuntimeProtocol.MAX_TIMEOUT_SECONDS, "legacy timeout");
        eq(60, RuntimeProtocol.clampTimeoutSeconds(600), "legacy timeout clamp");
        eq(1, RuntimeProtocol.clampWorkspaceTimeoutSeconds(0), "workspace clamp low");
        eq(60, RuntimeProtocol.clampWorkspaceTimeoutSeconds(60), "workspace clamp mid");
        eq(600, RuntimeProtocol.clampWorkspaceTimeoutSeconds(900), "workspace clamp high");
        check(!RuntimeProtocol.isWorkspaceSupported(0, 0), "old runtime unsupported");
        check(!RuntimeProtocol.isWorkspaceSupported(0, RuntimeProtocol.FEATURE_WORKSPACE),
                "minor 0 unsupported");
        check(!RuntimeProtocol.isWorkspaceSupported(1, 0), "feature missing unsupported");
        check(RuntimeProtocol.isWorkspaceSupported(1, RuntimeProtocol.FEATURE_WORKSPACE),
                "workspace supported");
        check(RuntimeProtocol.isValidRequestId("tool-abc_123"), "request id valid");
        check(!RuntimeProtocol.isValidRequestId(""), "empty id");
        check(!RuntimeProtocol.isValidRequestId("a b"), "space id");
        StringBuilder longId = new StringBuilder();
        for (int i = 0; i < 65; i++) {
            longId.append('a');
        }
        check(!RuntimeProtocol.isValidRequestId(longId.toString()), "long id");
        check(RuntimeProtocol.isValidToolName("execute_python"), "tool name");
        check(RuntimeProtocol.isValidToolName("get_environment"), "env tool name");
        check(!RuntimeProtocol.isValidToolName("Execute"), "uppercase tool");
        check(!RuntimeProtocol.isValidToolName("a-b"), "hyphen tool");
        check(!RuntimeProtocol.isValidToolName(""), "empty tool");
        StringBuilder longTool = new StringBuilder();
        for (int i = 0; i < 33; i++) {
            longTool.append('a');
        }
        check(!RuntimeProtocol.isValidToolName(longTool.toString()), "long tool");
        check(RuntimeProtocol.isMajorCompatible(1), "major compatible");
        check(!RuntimeProtocol.isMajorCompatible(2), "major mismatch");
        System.out.println("[PASS] ProtocolServerTest");
    }
}
