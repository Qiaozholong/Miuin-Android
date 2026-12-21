package dev.miuin.app;

import java.io.IOException;
import java.util.Locale;

/**
 * Pure sanitisation and mapping for native tool errors. Never logs, never echoes raw arguments,
 * commands, file contents, or paths, and caps every message to the bridge error limit.
 */
final class ToolErrors {

    static final String UPGRADE_GUIDANCE =
            "当前 Miuin Runtime 版本过旧或未提供工作区工具支持，请升级并安装与本应用匹配的新版 Miuin Runtime 后重试。";
    static final String DEFAULT_TOOL_ERROR = "工具执行失败，请重试。";
    static final String DEFAULT_APPROVAL_ERROR = "工具调用未完成，请稍后重试。";
    static final String CANCELLED_ERROR = "已取消本次工具调用。";
    static final String REJECTED_ERROR = "用户已拒绝本次工具调用。";

    private ToolErrors() {
    }

    /** Trims, removes control/line-break characters, caps length, and falls back when blank. */
    static String sanitize(String raw, String fallback) {
        String source = raw == null ? "" : raw.trim();
        if (source.isEmpty()) {
            source = fallback == null ? DEFAULT_APPROVAL_ERROR : fallback;
        }
        StringBuilder sb = new StringBuilder(Math.min(source.length(), 320));
        for (int i = 0; i < source.length() && sb.length() < 300; i++) {
            char c = source.charAt(i);
            if (c < 0x20 || c == 0x7F || (c >= 0x80 && c <= 0x9F)) {
                if (sb.length() > 0 && sb.charAt(sb.length() - 1) != ' ') {
                    sb.append(' ');
                }
            } else {
                sb.append(c);
            }
        }
        String cleaned = sb.toString().trim();
        if (cleaned.length() > 300) {
            cleaned = cleaned.substring(0, 300);
        }
        if (cleaned.isEmpty()) {
            cleaned = fallback == null ? DEFAULT_APPROVAL_ERROR : fallback;
        }
        return cleaned;
    }

    static String mapExecutionError(Throwable error, boolean cancelled) {
        if (cancelled) {
            return CANCELLED_ERROR;
        }
        if (error instanceof RuntimeRemoteException) {
            RuntimeRemoteException r = (RuntimeRemoteException) error;
            if (isUpgradeCode(r.code) || mentionsUpgrade(r.userMessage)) {
                return UPGRADE_GUIDANCE;
            }
            return sanitize(r.userMessage, DEFAULT_TOOL_ERROR);
        }
        if (error instanceof IOException) {
            String msg = error.getMessage();
            if (mentionsUpgrade(msg)) {
                return UPGRADE_GUIDANCE;
            }
            if (msg != null) {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (lower.contains("cancel") || msg.contains("取消")) {
                    return CANCELLED_ERROR;
                }
                if (lower.contains("timeout") || lower.contains("timed out") || msg.contains("超时")) {
                    return "工具执行超时，已请求取消。";
                }
            }
            return "Miuin Runtime 暂不可用或连接已断开，请重试。";
        }
        return DEFAULT_TOOL_ERROR;
    }

    static String mapDialogFailure(boolean legacy) {
        return legacy
                ? "无法显示原生审批弹窗，已拒绝本次 Linux 命令。"
                : "无法显示原生审批弹窗，已拒绝本次工具调用。";
    }

    static boolean isUpgradeCode(String code) {
        if (code == null) {
            return false;
        }
        String upper = code.toUpperCase(Locale.ROOT);
        return upper.contains("UNSUPPORTED")
                || upper.contains("UPGRADE")
                || upper.contains("INCOMPATIBLE")
                || upper.contains("NOT_SUPPORTED")
                || upper.contains("PROTOCOL");
    }

    static boolean mentionsUpgrade(String message) {
        if (message == null) {
            return false;
        }
        return message.contains("升级")
                || message.contains("过旧")
                || message.contains("不支持")
                || message.contains("协议版本不兼容");
    }
}
