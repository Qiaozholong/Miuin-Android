package dev.miuin.app;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Pure builder for native approval dialog content. The Android dialog only renders this model
 * and forwards button clicks; every security disclosure, edit old/new preview, and button set
 * is decided here and covered by JVM tests.
 */
final class ToolApprovalPresenter {

    static final String ACTION_REJECT = "reject";
    static final String ACTION_ONCE = "once";
    static final String ACTION_SESSION = "session";
    static final String ACTION_PERMANENT = "permanent";

    static final String MODEL_SHARE_WARNING =
            "工具调用内容与结果可能发送给已配置的模型服务商，请勿处理敏感信息。";

    static final class Section {
        final String label;
        final String text;
        final boolean monospace;

        Section(String label, String text, boolean monospace) {
            this.label = label;
            this.text = text == null ? "" : text;
            this.monospace = monospace;
        }
    }

    static final class ButtonSpec {
        final String action;
        final String label;
        final boolean danger;
        final boolean primary;

        ButtonSpec(String action, String label, boolean danger, boolean primary) {
            this.action = action;
            this.label = label;
            this.danger = danger;
            this.primary = primary;
        }
    }

    static final class ApprovalContent {
        final String tool;
        final String title;
        final String badge;
        final List<String> warnings;
        final List<Section> sections;
        final List<ButtonSpec> buttons;

        ApprovalContent(String tool, String title, String badge, List<String> warnings,
                        List<Section> sections, List<ButtonSpec> buttons) {
            this.tool = tool;
            this.title = title;
            this.badge = badge;
            this.warnings = Collections.unmodifiableList(warnings);
            this.sections = Collections.unmodifiableList(sections);
            this.buttons = Collections.unmodifiableList(buttons);
        }

        boolean hasAction(String action) {
            for (ButtonSpec b : buttons) {
                if (b.action.equals(action)) {
                    return true;
                }
            }
            return false;
        }

        boolean isAlwaysConfirm() {
            return hasAction(ACTION_ONCE) && !hasAction(ACTION_SESSION)
                    && !hasAction(ACTION_PERMANENT);
        }

        String allText() {
            StringBuilder sb = new StringBuilder();
            sb.append(title).append('\n').append(badge).append('\n');
            for (String w : warnings) {
                sb.append(w).append('\n');
            }
            for (Section s : sections) {
                sb.append(s.label).append('\n').append(s.text).append('\n');
            }
            for (ButtonSpec b : buttons) {
                sb.append(b.label).append('\n');
            }
            return sb.toString();
        }
    }

    private ToolApprovalPresenter() {
    }

    static int effectiveTimeoutSeconds(ToolPolicy policy, boolean legacy) {
        int configured = policy == null ? ToolPolicy.DEFAULT_TIMEOUT_SECONDS : policy.timeoutSeconds;
        if (legacy) {
            return Math.min(configured, LinuxApprovalPolicy.TIMEOUT_SECONDS);
        }
        return configured;
    }

    static ApprovalContent present(String tool, Map<String, Object> args, ToolPolicy policy,
                                   boolean legacy) {
        String t = tool == null ? "" : tool;
        String path = stringArg(args, "path", "");
        String query = stringArg(args, "query", "");
        List<String> warnings = new ArrayList<String>();
        List<Section> sections = new ArrayList<Section>();
        String title;
        String badge = "单次审批";
        int timeout = effectiveTimeoutSeconds(policy, legacy);

        if (legacy) {
            title = "确认执行 Linux 命令";
            badge = "Linux 命令";
            String command = stringArg(args, "command", "");
            addExecWarning(warnings, "Shell/Linux 命令", timeout);
            sections.add(new Section(
                    "完整命令（逐字执行，共 "
                            + ToolArgumentValidator.utf8Bytes(command)
                            + " / " + LinuxApprovalPolicy.MAX_COMMAND_UTF8_BYTES
                            + " 字节 UTF-8）",
                    command, true));
        } else if (ToolCatalog.READ_FILE.equals(t)) {
            title = "确认读取工作区文件";
            badge = "只读访问";
            sections.add(new Section("文件路径", path, true));
        } else if (ToolCatalog.LIST_DIRECTORY.equals(t)) {
            title = "确认查看工作区目录";
            badge = "只读访问";
            sections.add(new Section("目录路径",
                    path.isEmpty() ? "（工作区根目录）" : path, true));
        } else if (ToolCatalog.FILE_INFO.equals(t)) {
            title = "确认查看工作区文件信息";
            badge = "只读访问";
            sections.add(new Section("路径", path.isEmpty() ? "（工作区根目录）" : path, true));
        } else if (ToolCatalog.SEARCH_FILES.equals(t)) {
            title = "确认搜索工作区文件名";
            badge = "只读访问";
            sections.add(new Section("搜索路径", path.isEmpty() ? "（工作区根目录）" : path, true));
            sections.add(new Section("查找内容", query, false));
        } else if (ToolCatalog.GREP.equals(t)) {
            title = "确认在工作区查找文本";
            badge = "只读访问";
            sections.add(new Section("搜索路径", path.isEmpty() ? "（工作区根目录）" : path, true));
            sections.add(new Section("查找内容", query, false));
        } else if (ToolCatalog.GET_ENVIRONMENT.equals(t)) {
            title = "确认读取运行环境信息";
            badge = "只读访问";
            sections.add(new Section("内容", "平台、Python 版本、工作区路径等只读环境信息。", false));
        } else if (ToolCatalog.WRITE_FILE.equals(t)) {
            title = "确认创建文件";
            badge = "写入工作区";
            String text = stringArg(args, "text", "");
            warnings.add("将在工作区创建新文件（仅创建，不覆盖已有文件），内容共 "
                    + ToolArgumentValidator.utf8Bytes(text) + " 字节 UTF-8。");
            sections.add(new Section("目标路径", path, true));
        } else if (ToolCatalog.EDIT_FILE.equals(t)) {
            title = "确认修改文件";
            badge = "写入工作区";
            warnings.add("请逐字核对旧文本与新文本：仅当旧文本在文件中唯一匹配时才会替换。"
                    + "修改会写入工作区并可能发送给模型服务商。");
            sections.add(new Section("文件路径", path, true));
            sections.add(new Section("旧文本（将被替换）", stringArg(args, "oldText", ""), true));
            sections.add(new Section("新文本（替换为）", stringArg(args, "newText", ""), true));
        } else if (ToolCatalog.MOVE_FILE.equals(t)) {
            title = "确认移动文件";
            badge = "写入工作区";
            warnings.add("移动不会覆盖已存在的目标文件。");
            sections.add(new Section("源路径", path, true));
            sections.add(new Section("目标路径", stringArg(args, "to", ""), true));
        } else if (ToolCatalog.DELETE_FILE.equals(t)) {
            title = "确认删除文件";
            badge = "高危操作";
            warnings.add("高危：将永久删除该工作区文件，且无法恢复。删除始终需要您单独确认，"
                    + "不会自动执行，也不能通过授权跳过确认。");
            sections.add(new Section("文件路径", path, true));
        } else if (ToolCatalog.EXECUTE_PYTHON.equals(t)) {
            title = "确认执行 Python 代码";
            badge = "任意代码执行";
            String code = stringArg(args, "code", "");
            addExecWarning(warnings, "Python 代码", timeout);
            sections.add(new Section(
                    "完整代码（共 " + ToolArgumentValidator.utf8Bytes(code) + " 字节 UTF-8）",
                    code, true));
        } else if (ToolCatalog.LINUX_SHELL.equals(t)) {
            title = "确认执行 Shell 命令";
            badge = "任意命令执行";
            String command = stringArg(args, "command", "");
            addExecWarning(warnings, "Shell 命令", timeout);
            sections.add(new Section(
                    "完整命令（逐字执行，共 "
                            + ToolArgumentValidator.utf8Bytes(command)
                            + " / " + LinuxApprovalPolicy.MAX_COMMAND_UTF8_BYTES
                            + " 字节 UTF-8）",
                    command, true));
        } else if (ToolCatalog.IMPORT_FILE.equals(t)) {
            title = "确认导入文件到工作区";
            badge = "系统文件选择";
            warnings.add("接下来将打开系统文件选择器。只有您亲自选择 UTF-8 文本文件"
                    + "（不超过 64 KiB）后，内容才会写入工作区（仅创建，不覆盖已有文件）。");
            sections.add(new Section("说明",
                    "不会自动读取或上传任何文件；所选文件仅保存在 Miuin Runtime 的 /workspace 中。",
                    false));
        } else if (ToolCatalog.EXPORT_FILE.equals(t)) {
            title = "确认导出工作区文件";
            badge = "防止自动外泄";
            warnings.add("防止自动外泄：导出绝不会自动执行。仅当您确认并亲自在系统保存面板中选择"
                    + "位置后，文件内容才会写出。请勿导出敏感信息。");
            sections.add(new Section("文件路径", path, true));
        } else {
            title = "确认工具调用";
            sections.add(new Section("工具", ToolCatalog.label(t), false));
        }

        warnings.add(MODEL_SHARE_WARNING);

        List<ButtonSpec> buttons = new ArrayList<ButtonSpec>();
        if (ToolCatalog.isAlwaysConfirm(t)) {
            String confirmLabel;
            if (ToolCatalog.DELETE_FILE.equals(t)) {
                confirmLabel = "确认删除";
            } else if (ToolCatalog.IMPORT_FILE.equals(t)) {
                confirmLabel = "确认导入";
            } else {
                confirmLabel = "确认导出";
            }
            buttons.add(new ButtonSpec(ACTION_ONCE, confirmLabel, false, true));
            buttons.add(new ButtonSpec(ACTION_REJECT, "取消", true, false));
        } else {
            buttons.add(new ButtonSpec(ACTION_ONCE,
                    legacy ? "仅本次执行" : "仅本次允许", false, true));
            buttons.add(new ButtonSpec(ACTION_SESSION, "本会话允许", false, false));
            buttons.add(new ButtonSpec(ACTION_PERMANENT, "始终允许", false, false));
            buttons.add(new ButtonSpec(ACTION_REJECT, "拒绝", true, false));
        }
        return new ApprovalContent(
                t,
                title,
                badge,
                Collections.unmodifiableList(warnings),
                Collections.unmodifiableList(sections),
                Collections.unmodifiableList(buttons));
    }

    private static void addExecWarning(List<String> warnings, String kind, int timeoutSeconds) {
        warnings.add("高危：" + kind + "由 Miuin Runtime 执行，可以任意读写工作区文件并访问 Runtime "
                + "的私有数据（与 Runtime 共享 Android UID），可能产生任意副作用。请逐字检查内容。");
        warnings.add("本次最长运行 " + timeoutSeconds + " 秒，输出上限 32 KiB，不自动重试。");
    }

    private static String stringArg(Map<String, Object> args, String key, String fallback) {
        if (args == null) {
            return fallback;
        }
        Object value = args.get(key);
        return value instanceof String ? (String) value : fallback;
    }

    static List<String> buttonActions(ApprovalContent content) {
        List<String> out = new ArrayList<String>();
        if (content != null) {
            for (ButtonSpec b : content.buttons) {
                out.add(b.action);
            }
        }
        return out;
    }

    static List<String> warningLines(ApprovalContent content) {
        return content == null
                ? Collections.<String>emptyList()
                : content.warnings;
    }

    static List<String> knownActions() {
        return Arrays.asList(ACTION_REJECT, ACTION_ONCE, ACTION_SESSION, ACTION_PERMANENT);
    }
}
