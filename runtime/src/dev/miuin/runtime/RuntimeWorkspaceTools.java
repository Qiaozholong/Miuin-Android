package dev.miuin.runtime;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java dispatcher for the typed Runtime workspace tools (zero {@code android.*} imports).
 *
 * <p>Parses strict JSON arguments, validates every field and size bound, delegates filesystem
 * operations to {@link RuntimeWorkspace}, and executes generated Python scripts or single-line
 * shell commands through an injected {@link CommandExecutor} without any host interpolation.
 * Execution output is capped at 32 KiB UTF-8 (tail-preserving, including the final
 * {@code [exit code: N]} line); larger output is additionally saved to a bounded workspace log.
 */
final class RuntimeWorkspaceTools {

    interface CommandExecutor {
        String run(String guestCommand, int timeoutSeconds) throws IOException;

        void cancel();
    }

    interface EnvironmentProbe {
        boolean environmentInstalled();

        String runtimeVersion();
    }

    static final int MAX_PYTHON_CODE_UTF8_BYTES = 12 * 1024;
    static final int MAX_SHELL_COMMAND_UTF8_BYTES = 2048;
    static final int MAX_EXEC_OUTPUT_UTF8_BYTES = 32 * 1024;
    static final int MAX_TIMEOUT_SECONDS = 600;
    static final String OUTPUT_TRUNCATED_PREFIX = "[输出超过 32 KiB，已截断并保留末尾内容]\n";
    static final String ENVIRONMENT_INIT_GUIDANCE =
            "离线 Linux 环境未就绪或启动失败，请先在 Miuin Runtime 中完成初始化。";

    private static final Pattern EXIT_PATTERN = Pattern.compile("\\[exit code: (-?\\d+)\\]\\s*$");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final RuntimeWorkspace workspace;
    private final File guestTmpHostDir;
    private final CommandExecutor executor;
    private final EnvironmentProbe probe;

    RuntimeWorkspaceTools(
            RuntimeWorkspace workspace,
            File guestTmpHostDir,
            CommandExecutor executor,
            EnvironmentProbe probe
    ) {
        if (workspace == null) {
            throw new IllegalArgumentException("workspace must not be null");
        }
        this.workspace = workspace;
        this.guestTmpHostDir = guestTmpHostDir;
        this.executor = executor;
        this.probe = probe;
    }

    String handle(String tool, String argsJson, int timeoutSeconds,
                  RuntimeWorkspace.CancelSignal signal) throws WorkspaceToolException {
        if (tool == null || tool.isEmpty() || !isKnownTool(tool)) {
            throw WorkspaceToolException.error("不支持的工具。");
        }
        if (argsJson == null) {
            throw WorkspaceToolException.error("参数格式无效。");
        }
        Map<String, Object> args;
        try {
            args = WorkspaceJson.parseObject(argsJson);
        } catch (WorkspaceJson.ParseException e) {
            throw WorkspaceToolException.error("参数格式无效。");
        }
        int timeout = timeoutSeconds < 1 ? 1 : Math.min(timeoutSeconds, MAX_TIMEOUT_SECONDS);
        Map<String, Object> result;
        if ("list_directory".equals(tool)) {
            allowOnly(args, "path", "offset");
            String path = requireString(args, "path");
            Long offset = optionalNonNegativeInteger(args, "offset");
            result = workspace.listDirectory(path, offset == null ? 0L : offset.longValue());
        } else if ("read_file".equals(tool)) {
            allowOnly(args, "path", "offset", "limit");
            String path = requireString(args, "path");
            Long offset = optionalNonNegativeInteger(args, "offset");
            int limit = optionalReadLimit(args);
            result = workspace.readFile(path, offset == null ? 0L : offset.longValue(), limit);
        } else if ("file_info".equals(tool)) {
            allowOnly(args, "path");
            result = workspace.fileInfo(requireString(args, "path"));
        } else if ("search_files".equals(tool)) {
            allowOnly(args, "path", "query");
            result = workspace.searchFiles(
                    requireString(args, "path"), requireString(args, "query"), signal);
        } else if ("grep".equals(tool)) {
            allowOnly(args, "path", "query");
            result = workspace.grep(
                    requireString(args, "path"), requireString(args, "query"), signal);
        } else if ("write_file".equals(tool)) {
            allowOnly(args, "path", "text");
            result = workspace.writeFile(
                    requireString(args, "path"), requireString(args, "text"), signal);
        } else if ("edit_file".equals(tool)) {
            allowOnly(args, "path", "oldText", "newText");
            result = workspace.editFile(
                    requireString(args, "path"),
                    requireString(args, "oldText"),
                    requireString(args, "newText"),
                    signal);
        } else if ("move_file".equals(tool)) {
            allowOnly(args, "path", "to");
            result = workspace.moveFile(
                    requireString(args, "path"), requireString(args, "to"), signal);
        } else if ("delete_file".equals(tool)) {
            allowOnly(args, "path");
            result = workspace.deleteFile(requireString(args, "path"), signal);
        } else if ("execute_python".equals(tool)) {
            allowOnly(args, "code");
            result = executePython(requireString(args, "code"), timeout, signal);
        } else if ("linux_shell".equals(tool)) {
            allowOnly(args, "command");
            result = executeShell(requireString(args, "command"), timeout, signal);
        } else if ("get_environment".equals(tool)) {
            allowOnly(args);
            result = getEnvironment();
        } else {
            throw WorkspaceToolException.error("不支持的工具。");
        }
        return WorkspaceJson.stringify(result);
    }

    static boolean isKnownTool(String tool) {
        return "list_directory".equals(tool)
                || "read_file".equals(tool)
                || "file_info".equals(tool)
                || "search_files".equals(tool)
                || "grep".equals(tool)
                || "write_file".equals(tool)
                || "edit_file".equals(tool)
                || "move_file".equals(tool)
                || "delete_file".equals(tool)
                || "execute_python".equals(tool)
                || "linux_shell".equals(tool)
                || "get_environment".equals(tool);
    }

    // -------------------------------------------------------------------------
    // Execution tools
    // -------------------------------------------------------------------------

    private Map<String, Object> executePython(
            String code, int timeoutSeconds, RuntimeWorkspace.CancelSignal signal)
            throws WorkspaceToolException {
        if (code == null || code.trim().isEmpty()) {
            throw WorkspaceToolException.error("Python 代码不能为空。");
        }
        if (code.indexOf('\0') >= 0) {
            throw WorkspaceToolException.error("Python 代码不能包含空字符。");
        }
        byte[] codeBytes = RuntimeWorkspace.encodeUtf8(
                code, MAX_PYTHON_CODE_UTF8_BYTES, "Python 代码", "12 KiB");
        RuntimeWorkspace.checkCancelled(signal);
        if (executor == null) {
            throw WorkspaceToolException.error(ENVIRONMENT_INIT_GUIDANCE);
        }
        Path tmpDir = prepareGuestTmpDir();
        String name = "miuin_py_" + randomHex(16) + ".py";
        Path script = tmpDir.resolve(name);
        boolean created = false;
        try {
            RuntimeWorkspace.writeBytesExclusiveNew(script, codeBytes);
            created = true;
            RuntimeWorkspace.checkCancelled(signal);
            String command = "python3 /tmp/" + name;
            return runExecution(command, timeoutSeconds, signal);
        } catch (FileAlreadyExistsException e) {
            throw WorkspaceToolException.error("执行环境临时目录异常，请重试。");
        } catch (IOException e) {
            throw WorkspaceToolException.error("无法准备 Python 脚本，请重试。");
        } finally {
            if (created) {
                try {
                    Files.deleteIfExists(script);
                } catch (IOException ignored) {
                    // Best effort cleanup.
                }
            }
        }
    }

    private Map<String, Object> executeShell(
            String command, int timeoutSeconds, RuntimeWorkspace.CancelSignal signal)
            throws WorkspaceToolException {
        LinuxApprovalPolicy.ValidationResult validation =
                LinuxApprovalPolicy.validateCommand(command);
        if (!validation.valid) {
            throw WorkspaceToolException.error(validation.errorMessage);
        }
        RuntimeWorkspace.checkCancelled(signal);
        if (executor == null) {
            throw WorkspaceToolException.error(ENVIRONMENT_INIT_GUIDANCE);
        }
        return runExecution(validation.command, timeoutSeconds, signal);
    }

    private Path prepareGuestTmpDir() throws WorkspaceToolException {
        if (guestTmpHostDir == null) {
            throw WorkspaceToolException.error(ENVIRONMENT_INIT_GUIDANCE);
        }
        try {
            Path dir = guestTmpHostDir.toPath().toAbsolutePath().normalize();
            if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(dir);
            }
            BasicFileAttributes attrs = Files.readAttributes(
                    dir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isSymbolicLink() || attrs.isOther() || !attrs.isDirectory()) {
                throw WorkspaceToolException.error(
                        "执行环境临时目录无效，请重新初始化 Miuin Runtime。");
            }
            return dir;
        } catch (WorkspaceToolException e) {
            throw e;
        } catch (IOException e) {
            throw WorkspaceToolException.error("执行环境临时目录无效，请重新初始化 Miuin Runtime。");
        }
    }

    private Map<String, Object> runExecution(
            String command, int timeoutSeconds, RuntimeWorkspace.CancelSignal signal)
            throws WorkspaceToolException {
        if (signal != null && signal.isCancelled()) {
            throw WorkspaceToolException.cancelled("已取消本次命令执行。");
        }
        String raw;
        try {
            raw = executor.run(command, timeoutSeconds);
        } catch (IOException e) {
            throw mapExecutionError(e, timeoutSeconds);
        } catch (RuntimeException e) {
            throw WorkspaceToolException.error("命令执行失败，请重试。");
        }
        if (signal != null && signal.isCancelled()) {
            throw WorkspaceToolException.cancelled("已取消本次命令执行。");
        }
        String normalized = raw == null ? "" : raw;
        int exitCode;
        Matcher matcher = EXIT_PATTERN.matcher(normalized);
        if (matcher.find()) {
            exitCode = parseExitCode(matcher.group(1));
        } else {
            exitCode = -1;
            StringBuilder builder = new StringBuilder(normalized);
            if (builder.length() > 0 && builder.charAt(builder.length() - 1) != '\n') {
                builder.append('\n');
            }
            builder.append("[exit code: -1]");
            normalized = builder.toString();
        }
        String output = normalized;
        String outputPath = null;
        if (normalized.getBytes(StandardCharsets.UTF_8).length > MAX_EXEC_OUTPUT_UTF8_BYTES) {
            String logContent = RuntimeWorkspace.capUtf8PreserveTail(
                    normalized,
                    RuntimeWorkspace.MAX_LOG_UTF8_BYTES,
                    RuntimeWorkspace.LOG_TRUNCATED_PREFIX);
            output = RuntimeWorkspace.capUtf8PreserveTail(
                    normalized, MAX_EXEC_OUTPUT_UTF8_BYTES, OUTPUT_TRUNCATED_PREFIX);
            outputPath = workspace.saveLog(logContent);
        }
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("output", output);
        result.put("exitCode", Long.valueOf(exitCode));
        if (outputPath != null) {
            result.put("outputPath", outputPath);
        }
        return result;
    }

    private static int parseExitCode(String digits) {
        try {
            return Integer.parseInt(digits);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static WorkspaceToolException mapExecutionError(IOException error, int timeoutSeconds) {
        String raw = error == null ? null : error.getMessage();
        String lower = raw == null ? "" : raw.toLowerCase(Locale.ROOT);
        if (lower.contains("cancel")) {
            return WorkspaceToolException.cancelled("已取消本次命令执行。");
        }
        if (lower.contains("timed out") || lower.contains("timeout")) {
            return WorkspaceToolException.timeout(
                    "命令执行超时（超过 " + timeoutSeconds + " 秒），已终止进程。");
        }
        if (lower.contains("already running") || lower.contains("busy")) {
            return WorkspaceToolException.busy("已有 Linux 命令正在执行，请稍后再试。");
        }
        if (lower.contains("rootfs")
                || lower.contains("proot")
                || lower.contains("launch")
                || lower.contains("incomplete")
                || lower.contains("missing")) {
            return WorkspaceToolException.error(ENVIRONMENT_INIT_GUIDANCE);
        }
        return WorkspaceToolException.error("命令执行失败，请重试。");
    }

    private Map<String, Object> getEnvironment() {
        boolean installed = false;
        String version = "";
        if (probe != null) {
            try {
                installed = probe.environmentInstalled();
            } catch (Throwable ignored) {
                installed = false;
            }
            try {
                String value = probe.runtimeVersion();
                version = value == null ? "" : value;
            } catch (Throwable ignored) {
                version = "";
            }
        }
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("platform", "android");
        result.put("python", "Python 3.12");
        result.put("workspace", "/workspace");
        result.put("shell", "/bin/sh");
        result.put("logsDir", RuntimeWorkspace.LOGS_RELATIVE_DIR);
        result.put("environmentInstalled", Boolean.valueOf(installed));
        result.put("runtimeVersion", version);
        return result;
    }

    // -------------------------------------------------------------------------
    // Argument validation
    // -------------------------------------------------------------------------

    private static void allowOnly(Map<String, Object> args, String... allowed)
            throws WorkspaceToolException {
        for (String key : args.keySet()) {
            boolean ok = false;
            for (String candidate : allowed) {
                if (candidate.equals(key)) {
                    ok = true;
                    break;
                }
            }
            if (!ok) {
                throw WorkspaceToolException.error("参数包含未知字段。");
            }
        }
    }

    private static String requireString(Map<String, Object> args, String key)
            throws WorkspaceToolException {
        if (!args.containsKey(key)) {
            throw WorkspaceToolException.error("缺少参数：" + key + "。");
        }
        Object value = args.get(key);
        if (!(value instanceof String)) {
            throw WorkspaceToolException.error("参数 " + key + " 类型无效。");
        }
        return (String) value;
    }

    private static Long optionalNonNegativeInteger(Map<String, Object> args, String key)
            throws WorkspaceToolException {
        if (!args.containsKey(key)) {
            return null;
        }
        Object value = args.get(key);
        if (!(value instanceof Long)) {
            throw WorkspaceToolException.error("参数 " + key + " 必须为整数。");
        }
        long number = ((Long) value).longValue();
        if (number < 0L) {
            throw WorkspaceToolException.error("参数 " + key + " 不能为负数。");
        }
        return Long.valueOf(number);
    }

    private static int optionalReadLimit(Map<String, Object> args) throws WorkspaceToolException {
        if (!args.containsKey("limit")) {
            return RuntimeWorkspace.DEFAULT_READ_LIMIT_BYTES;
        }
        Object value = args.get("limit");
        if (!(value instanceof Long)) {
            throw WorkspaceToolException.error("参数 limit 必须为整数。");
        }
        long number = ((Long) value).longValue();
        if (number <= 0L) {
            throw WorkspaceToolException.error("参数 limit 必须为正整数。");
        }
        if (number > RuntimeWorkspace.MAX_READ_LIMIT_BYTES) {
            return RuntimeWorkspace.MAX_READ_LIMIT_BYTES;
        }
        return (int) number;
    }

    private static String randomHex(int byteCount) {
        byte[] bytes = new byte[byteCount];
        RANDOM.nextBytes(bytes);
        StringBuilder builder = new StringBuilder(byteCount * 2);
        for (int i = 0; i < bytes.length; i++) {
            builder.append(String.format(Locale.US, "%02x", Integer.valueOf(bytes[i] & 0xFF)));
        }
        return builder.toString();
    }
}
