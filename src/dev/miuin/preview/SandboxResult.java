package dev.miuin.preview;

/**
 * Immutable execution result returned by {@link SandboxEngine}.
 * Always formats into the strict envelope:
 * {@code {"ok":true,"value":<json>}} or {@code {"ok":false,"error":"<safe chinese message>"}}.
 */
public final class SandboxResult {

    private final boolean ok;
    private final String valueJson;
    private final String error;
    private final boolean fatalProcessError;

    private SandboxResult(boolean ok, String valueJson, String error, boolean fatalProcessError) {
        this.ok = ok;
        this.valueJson = valueJson;
        this.error = error;
        this.fatalProcessError = fatalProcessError;
    }

    public static SandboxResult success(String valueJson) {
        if (valueJson == null || valueJson.isEmpty()) {
            throw new IllegalArgumentException("valueJson must not be empty");
        }
        return new SandboxResult(true, valueJson, null, false);
    }

    public static SandboxResult failure(String safeChineseMessage) {
        String msg = (safeChineseMessage == null || safeChineseMessage.trim().isEmpty())
                ? "脚本执行失败"
                : safeChineseMessage.trim();
        return new SandboxResult(false, null, msg, false);
    }

    public static SandboxResult fatalFailure(String safeChineseMessage) {
        String msg = (safeChineseMessage == null || safeChineseMessage.trim().isEmpty())
                ? "沙盒运行环境异常"
                : safeChineseMessage.trim();
        return new SandboxResult(false, null, msg, true);
    }

    public boolean isOk() {
        return ok;
    }

    public String getValueJson() {
        return valueJson;
    }

    public String getError() {
        return error;
    }

    public boolean isFatalProcessError() {
        return fatalProcessError;
    }

    /**
     * Serializes the entire result envelope as strict JSON.
     */
    public String toResultJson() {
        if (ok) {
            return "{\"ok\":true,\"value\":" + valueJson + "}";
        }
        return "{\"ok\":false,\"error\":" + SandboxJson.quoteString(error) + "}";
    }

    /**
     * Helper for building an error envelope directly without instantiating a result object.
     */
    public static String errorEnvelopeJson(String safeChineseMessage) {
        return failure(safeChineseMessage).toResultJson();
    }
}
