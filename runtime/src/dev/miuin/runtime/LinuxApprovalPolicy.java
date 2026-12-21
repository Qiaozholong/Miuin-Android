package dev.miuin.runtime;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Pure-Java validation, output tail-capping, and error-sanitization policy for native Linux tool
 * approval and execution (zero {@code android.*} dependencies).
 *
 * <p>Security invariants:
 * <ul>
 *   <li>All validation runs natively without trusting WebView JS input.</li>
 *   <li>Linux request IDs must match {@code ^linux-[A-Za-z0-9_-]{1,58}$} (prefix {@code linux-}
 *       within the existing {@code ID_PATTERN}).</li>
 *   <li>Commands must be non-empty single-line text within 2048 UTF-8 bytes, with zero control
 *       characters (including CR/LF/TAB/NUL/ESC/C1/U+2028/U+2029) and zero bidi/zero-width/format
 *       override characters.</li>
 *   <li>Commands are never mutated/trimmed after validation so the approved text matches the
 *       executed command byte-for-byte.</li>
 *   <li>No command text, raw output, or host paths are ever logged or echoed in error messages.</li>
 *   <li>Outputs are capped at 8 KiB UTF-8 including the final {@code [exit code: N]} status line,
 *       preserving the tail cleanly on Unicode code-point boundaries.</li>
 * </ul>
 */
final class LinuxApprovalPolicy {

    static final String LINUX_ID_PREFIX = "linux-";
    static final int MAX_ID_LENGTH = 64;
    static final int MAX_COMMAND_UTF8_BYTES = 2048;
    static final int TIMEOUT_SECONDS = 60;
    static final int MAX_OUTPUT_UTF8_BYTES = 8 * 1024;

    static final String OUTPUT_TRUNCATED_PREFIX = "[输出超过 8 KiB，已截断并保留末尾内容]\n";

    static final Pattern GENERAL_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    static final Pattern LINUX_ID_PATTERN = Pattern.compile("^linux-[A-Za-z0-9_-]{1,58}$");

    private LinuxApprovalPolicy() {
    }

    static final class ValidationResult {
        final boolean valid;
        final String command;
        final int utf8Bytes;
        final String errorMessage;

        private ValidationResult(boolean valid, String command, int utf8Bytes, String errorMessage) {
            this.valid = valid;
            this.command = command;
            this.utf8Bytes = utf8Bytes;
            this.errorMessage = errorMessage;
        }

        static ValidationResult ok(String exactCommand, int utf8Bytes) {
            return new ValidationResult(true, exactCommand, utf8Bytes, null);
        }

        static ValidationResult error(String errorMessage) {
            return new ValidationResult(false, null, 0, errorMessage);
        }
    }

    static boolean isValidGeneralId(String id) {
        return id != null && GENERAL_ID_PATTERN.matcher(id).matches();
    }

    static boolean isValidLinuxId(String id) {
        return id != null && LINUX_ID_PATTERN.matcher(id).matches();
    }

    /**
     * Validates a single-line Linux command natively. Never modifies the command string and never
     * includes the command text in any error message.
     */
    static ValidationResult validateCommand(String command) {
        if (command == null || command.isEmpty()) {
            return ValidationResult.error("Linux 命令不能为空。");
        }

        final int len = command.length();
        int utf8Bytes = 0;
        boolean hasNonWhitespace = false;

        int i = 0;
        while (i < len) {
            char c = command.charAt(i);
            int cp;
            int step;

            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= len || !Character.isLowSurrogate(command.charAt(i + 1))) {
                    return ValidationResult.error("Linux 命令包含无效的字符编码。");
                }
                cp = Character.toCodePoint(c, command.charAt(i + 1));
                step = 2;
            } else if (Character.isLowSurrogate(c)) {
                return ValidationResult.error("Linux 命令包含无效的字符编码。");
            } else {
                cp = c;
                step = 1;
            }

            if (isDisallowedControlOrLineBreak(cp)) {
                return ValidationResult.error("Linux 命令仅支持单行文本，禁止包含换行符或控制字符。");
            }

            if (isDisallowedBidiOrZeroWidth(cp)) {
                return ValidationResult.error("Linux 命令包含禁止的双向控制字符或零宽不可见字符。");
            }

            if (!Character.isWhitespace(cp) && !Character.isSpaceChar(cp)) {
                hasNonWhitespace = true;
            }

            utf8Bytes += utf8ByteLengthOfCodePoint(cp);
            if (utf8Bytes > MAX_COMMAND_UTF8_BYTES) {
                return ValidationResult.error("Linux 命令超过 2048 字节 UTF-8 上限。");
            }

            i += step;
        }

        if (!hasNonWhitespace) {
            return ValidationResult.error("Linux 命令不能为空。");
        }

        return ValidationResult.ok(command, utf8Bytes);
    }

    static boolean isDisallowedControlOrLineBreak(int cp) {
        if (cp <= 0x1F || cp == 0x7F || (cp >= 0x80 && cp <= 0x9F)) {
            return true;
        }
        if (cp == 0x2028 || cp == 0x2029) {
            return true;
        }
        int type = Character.getType(cp);
        return type == Character.CONTROL
                || type == Character.LINE_SEPARATOR
                || type == Character.PARAGRAPH_SEPARATOR;
    }

    static boolean isDisallowedBidiOrZeroWidth(int cp) {
        // Explicit Bidi overrides, embeddings, isolates, and directional marks
        if (cp == 0x061C
                || cp == 0x200E
                || cp == 0x200F
                || (cp >= 0x202A && cp <= 0x202E)
                || (cp >= 0x2066 && cp <= 0x2069)) {
            return true;
        }
        // Zero-width, invisible format, annotation, and Unicode Tag characters
        if (cp == 0x00AD
                || cp == 0x034F
                || cp == 0x180E
                || (cp >= 0x200B && cp <= 0x200D)
                || (cp >= 0x2060 && cp <= 0x2064)
                || (cp >= 0x206A && cp <= 0x206F)
                || cp == 0xFEFF
                || (cp >= 0xFFF9 && cp <= 0xFFFB)
                || (cp >= 0xE0000 && cp <= 0xE007F)) {
            return true;
        }
        return Character.getType(cp) == Character.FORMAT;
    }

    static int utf8ByteLengthOfCodePoint(int cp) {
        if (cp < 0x80) {
            return 1;
        }
        if (cp < 0x800) {
            return 2;
        }
        if (cp < 0x10000) {
            return 3;
        }
        return 4;
    }

    static int utf8ByteLength(String text) {
        return text == null ? 0 : text.getBytes(StandardCharsets.UTF_8).length;
    }

    /**
     * Caps Linux command output to at most {@code maxUtf8Bytes} UTF-8 bytes while preserving the
     * tail (including the final {@code [exit code: N]} status line) on clean Unicode code-point
     * boundaries.
     */
    static String capOutputUtf8PreserveTail(String output, int maxUtf8Bytes) {
        if (output == null || output.isEmpty() || maxUtf8Bytes <= 0) {
            return "";
        }
        if (utf8ByteLength(output) <= maxUtf8Bytes) {
            return output;
        }

        String prefix = OUTPUT_TRUNCATED_PREFIX;
        int prefixBytes = utf8ByteLength(prefix);
        int tailBudget;
        if (prefixBytes < maxUtf8Bytes) {
            tailBudget = maxUtf8Bytes - prefixBytes;
        } else {
            prefix = "";
            tailBudget = maxUtf8Bytes;
        }

        int startIdx = output.length();
        int keptBytes = 0;
        int i = output.length();
        while (i > 0) {
            int cpStart;
            int cpBytes;
            char c = output.charAt(i - 1);
            if (Character.isLowSurrogate(c)
                    && i - 2 >= 0
                    && Character.isHighSurrogate(output.charAt(i - 2))) {
                cpStart = i - 2;
                cpBytes = 4;
            } else if (Character.isSurrogate(c)) {
                // Conservative upper bound for unpaired surrogates.
                cpStart = i - 1;
                cpBytes = 3;
            } else if (c < 0x80) {
                cpStart = i - 1;
                cpBytes = 1;
            } else if (c < 0x800) {
                cpStart = i - 1;
                cpBytes = 2;
            } else {
                cpStart = i - 1;
                cpBytes = 3;
            }

            if (keptBytes + cpBytes > tailBudget) {
                break;
            }
            keptBytes += cpBytes;
            startIdx = cpStart;
            i = cpStart;
        }

        return prefix + output.substring(startIdx);
    }

    /**
     * Maps {@link LinuxInstaller#ensure} failures to a concise Chinese error message without
     * leaking internal paths or sensitive data.
     */
    static String mapInstallError(Throwable error, boolean wasCancelled) {
        if (wasCancelled) {
            return "已取消本次 Linux 命令执行。";
        }
        return "离线 Linux 环境初始化失败，请先在实验台检查环境状态。";
    }

    /**
     * Maps {@link LinuxRunner#run} failures to a concise Chinese error message without leaking
     * user commands, raw output, or internal paths.
     */
    static String mapExecutionError(Throwable error, boolean wasCancelled) {
        if (wasCancelled) {
            return "已取消本次 Linux 命令执行。";
        }
        String raw = error != null ? error.getMessage() : null;
        if (raw != null) {
            String lower = raw.toLowerCase(Locale.ROOT);
            if (lower.contains("cancel")) {
                return "已取消本次 Linux 命令执行。";
            }
            if (lower.contains("timed out") || lower.contains("timeout")) {
                return "Linux 命令执行超时（超过 60 秒），已终止进程。";
            }
            if (lower.contains("already running") || lower.contains("busy")) {
                return "已有 Linux 命令正在执行，请稍后再试。";
            }
            if (lower.contains("rootfs") || lower.contains("proot") || lower.contains("launch")) {
                return "离线 Linux 环境未就绪或启动失败，请先在实验台检查初始化状态。";
            }
        }
        return "Linux 命令执行失败，请重试。";
    }
}
