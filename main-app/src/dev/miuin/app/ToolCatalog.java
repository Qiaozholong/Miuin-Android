package dev.miuin.app;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure catalog of native tool names, bridge ID/session rules, and security categories.
 * No {@code android.*} dependencies.
 */
final class ToolCatalog {

    static final String TOOL_ID_PREFIX = "tool-";
    static final int MAX_ID_CHARS = 64;
    static final int MAX_SESSION_ID_CHARS = 96;

    static final String LIST_DIRECTORY = "list_directory";
    static final String READ_FILE = "read_file";
    static final String FILE_INFO = "file_info";
    static final String SEARCH_FILES = "search_files";
    static final String GREP = "grep";
    static final String WRITE_FILE = "write_file";
    static final String EDIT_FILE = "edit_file";
    static final String MOVE_FILE = "move_file";
    static final String DELETE_FILE = "delete_file";
    static final String EXECUTE_PYTHON = "execute_python";
    static final String LINUX_SHELL = "linux_shell";
    static final String GET_ENVIRONMENT = "get_environment";
    static final String IMPORT_FILE = "import_file";
    static final String EXPORT_FILE = "export_file";
    static final String ASK_USER = "ask_user";
    static final String TOOL_POLICY = "tool_policy";
    static final String MANAGE_POLICY = "manage_policy";
    static final String SESSION_CHANGED = "session_changed";

    /** Tools delegated to {@code RuntimeClient.workspace(...)}. */
    static final Set<String> DELEGATED_TOOLS = unmodifiableSet(
            LIST_DIRECTORY, READ_FILE, FILE_INFO, SEARCH_FILES, GREP,
            WRITE_FILE, EDIT_FILE, MOVE_FILE, DELETE_FILE,
            EXECUTE_PYTHON, LINUX_SHELL, GET_ENVIRONMENT);

    /** Read-only tools allowed without confirmation in {@code readonly} mode. */
    static final Set<String> SAFE_READ_TOOLS = unmodifiableSet(
            LIST_DIRECTORY, READ_FILE, FILE_INFO, SEARCH_FILES, GREP, GET_ENVIRONMENT);

    /** Native-only tools that never execute through the Runtime workspace transport. */
    static final Set<String> NATIVE_ONLY_TOOLS = unmodifiableSet(
            IMPORT_FILE, EXPORT_FILE, ASK_USER, TOOL_POLICY, MANAGE_POLICY, SESSION_CHANGED);

    /** Control actions that must remain available regardless of tool mode or grants. */
    static final Set<String> CONTROL_TOOLS = unmodifiableSet(
            TOOL_POLICY, MANAGE_POLICY, SESSION_CHANGED);

    /** Tools that always require a fresh native user confirmation (never auto-allowed). */
    static final Set<String> ALWAYS_CONFIRM_TOOLS = unmodifiableSet(
            DELETE_FILE, IMPORT_FILE, EXPORT_FILE);

    /** Tools that execute arbitrary code inside the Runtime. */
    static final Set<String> EXEC_TOOLS = unmodifiableSet(EXECUTE_PYTHON, LINUX_SHELL);

    /** Tools that can create or modify workspace state. */
    static final Set<String> MUTATING_TOOLS = unmodifiableSet(
            WRITE_FILE, EDIT_FILE, MOVE_FILE, DELETE_FILE,
            EXECUTE_PYTHON, LINUX_SHELL, IMPORT_FILE);

    /** Tools whose per-tool ask/allow/block rule and grants can be configured. */
    static final List<String> CONFIGURABLE_TOOLS = Collections.unmodifiableList(Arrays.asList(
            LIST_DIRECTORY, READ_FILE, FILE_INFO, SEARCH_FILES, GREP,
            WRITE_FILE, EDIT_FILE, MOVE_FILE, DELETE_FILE,
            EXECUTE_PYTHON, LINUX_SHELL, GET_ENVIRONMENT,
            IMPORT_FILE, EXPORT_FILE, ASK_USER));

    static final Set<String> CONFIGURABLE_TOOL_SET =
            Collections.unmodifiableSet(new LinkedHashSet<String>(CONFIGURABLE_TOOLS));

    static final Set<String> ALL_TOOLS = allTools();

    private ToolCatalog() {
    }

    private static Set<String> allTools() {
        LinkedHashSet<String> s = new LinkedHashSet<String>(CONFIGURABLE_TOOLS);
        s.addAll(CONTROL_TOOLS);
        return Collections.unmodifiableSet(s);
    }

    private static Set<String> unmodifiableSet(String... names) {
        return Collections.unmodifiableSet(new LinkedHashSet<String>(Arrays.asList(names)));
    }

    static boolean isValidGeneralId(String id) {
        if (id == null || id.isEmpty() || id.length() > MAX_ID_CHARS) {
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

    static boolean isValidToolId(String id) {
        return isValidGeneralId(id)
                && id.length() > TOOL_ID_PREFIX.length()
                && id.startsWith(TOOL_ID_PREFIX);
    }

    static boolean isValidSessionId(String id) {
        if (id == null || id.isEmpty() || id.length() > MAX_SESSION_ID_CHARS) {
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

    static boolean isKnownTool(String tool) {
        return tool != null && ALL_TOOLS.contains(tool);
    }

    static boolean isConfigurableTool(String tool) {
        return tool != null && CONFIGURABLE_TOOL_SET.contains(tool);
    }

    static boolean isDelegatedTool(String tool) {
        return tool != null && DELEGATED_TOOLS.contains(tool);
    }

    static boolean isSafeRead(String tool) {
        return tool != null && SAFE_READ_TOOLS.contains(tool);
    }

    static boolean isExecTool(String tool) {
        return tool != null && EXEC_TOOLS.contains(tool);
    }

    static boolean isAlwaysConfirm(String tool) {
        return tool != null && ALWAYS_CONFIRM_TOOLS.contains(tool);
    }

    static boolean isControlTool(String tool) {
        return tool != null && CONTROL_TOOLS.contains(tool);
    }

    static String label(String tool) {
        if (tool == null) {
            return "工具";
        }
        if (LIST_DIRECTORY.equals(tool)) return "列出目录";
        if (READ_FILE.equals(tool)) return "读取文件";
        if (FILE_INFO.equals(tool)) return "查看文件信息";
        if (SEARCH_FILES.equals(tool)) return "搜索文件名";
        if (GREP.equals(tool)) return "查找文件内容";
        if (WRITE_FILE.equals(tool)) return "创建文件";
        if (EDIT_FILE.equals(tool)) return "修改文件";
        if (MOVE_FILE.equals(tool)) return "移动文件";
        if (DELETE_FILE.equals(tool)) return "删除文件";
        if (EXECUTE_PYTHON.equals(tool)) return "执行 Python 代码";
        if (LINUX_SHELL.equals(tool)) return "执行 Shell 命令";
        if (GET_ENVIRONMENT.equals(tool)) return "读取环境信息";
        if (IMPORT_FILE.equals(tool)) return "导入文件";
        if (EXPORT_FILE.equals(tool)) return "导出文件";
        if (ASK_USER.equals(tool)) return "向用户提问";
        if (TOOL_POLICY.equals(tool)) return "查看工具权限";
        if (MANAGE_POLICY.equals(tool)) return "管理工具权限";
        if (SESSION_CHANGED.equals(tool)) return "切换会话";
        return "工具";
    }
}
