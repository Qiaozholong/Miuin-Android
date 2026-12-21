package dev.miuin.app;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure JVM tests for ToolApprovalPresenter: disclosures, edit old/new preview, delete/import/
 * export forced confirmation, button sets and timeout disclosure.
 */
public final class ToolApprovalPresenterTest {

    private static int passed = 0;

    private static void assertTrue(String name, boolean cond) {
        if (!cond) {
            throw new AssertionError("FAILED: " + name);
        }
        passed++;
    }

    private static void assertFalse(String name, boolean cond) {
        assertTrue(name, !cond);
    }

    private static void assertEquals(String name, Object expected, Object actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAILED: " + name + " expected=[" + expected
                    + "] actual=[" + actual + "]");
        }
        passed++;
    }

    private static Map<String, Object> args(Object... kv) {
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            map.put((String) kv[i], kv[i + 1]);
        }
        return map;
    }

    private static List<String> actions(ToolApprovalPresenter.ApprovalContent c) {
        return ToolApprovalPresenter.buttonActions(c);
    }

    private static boolean hasSection(ToolApprovalPresenter.ApprovalContent c, String text) {
        for (ToolApprovalPresenter.Section s : c.sections) {
            if (s.text.equals(text)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasWarningContaining(ToolApprovalPresenter.ApprovalContent c,
                                                String needle) {
        for (String w : c.warnings) {
            if (w.contains(needle)) {
                return true;
            }
        }
        return false;
    }

    public static void main(String[] args) throws Exception {
        ToolPolicy strict = ToolPolicy.defaults();
        testReadTools(strict);
        testWriteEditMove(strict);
        testExecTools(strict);
        testAlwaysConfirmTools(strict);
        testButtons(strict);
        testTimeoutDisclosure();
        testLegacyLinux(strict);
        System.out.println("ToolApprovalPresenterTest PASSED: " + passed + " assertions.");
    }

    private static void testReadTools(ToolPolicy policy) {
        ToolApprovalPresenter.ApprovalContent read = ToolApprovalPresenter.present(
                "read_file", args("path", "notes/a.txt"), policy, false);
        assertEquals("read title", "确认读取工作区文件", read.title);
        assertEquals("read badge", "只读访问", read.badge);
        assertTrue("read path shown", hasSection(read, "notes/a.txt"));
        assertTrue("model share disclosure", hasWarningContaining(read, "模型服务商"));
        assertTrue("read not always confirm", !read.isAlwaysConfirm());

        ToolApprovalPresenter.ApprovalContent list = ToolApprovalPresenter.present(
                "list_directory", args("path", ""), policy, false);
        assertTrue("list root label shown",
                hasSection(list, "（工作区根目录）"));
        ToolApprovalPresenter.ApprovalContent listSub = ToolApprovalPresenter.present(
                "list_directory", args("path", "sub"), policy, false);
        assertTrue("list sub shown", hasSection(listSub, "sub"));

        ToolApprovalPresenter.ApprovalContent info = ToolApprovalPresenter.present(
                "file_info", args("path", "a.txt"), policy, false);
        assertTrue("file_info path shown", hasSection(info, "a.txt"));

        ToolApprovalPresenter.ApprovalContent search = ToolApprovalPresenter.present(
                "search_files", args("path", "", "query", "report"), policy, false);
        assertTrue("search query shown", hasSection(search, "report"));
        ToolApprovalPresenter.ApprovalContent grep = ToolApprovalPresenter.present(
                "grep", args("path", "src", "query", "TODO"), policy, false);
        assertTrue("grep query shown", hasSection(grep, "TODO"));
        assertTrue("grep path shown", hasSection(grep, "src"));

        ToolApprovalPresenter.ApprovalContent env = ToolApprovalPresenter.present(
                "get_environment", args(), policy, false);
        assertTrue("env title", env.title.contains("环境"));
        assertTrue("env description", env.allText().contains("Python"));
        assertFalse("env not always confirm", env.isAlwaysConfirm());
    }

    private static void testWriteEditMove(ToolPolicy policy) {
        ToolApprovalPresenter.ApprovalContent write = ToolApprovalPresenter.present(
                "write_file", args("path", "out.txt", "text", "abc"), policy, false);
        assertEquals("write title", "确认创建文件", write.title);
        assertTrue("write path", hasSection(write, "out.txt"));
        assertTrue("write size warning", hasWarningContaining(write, "3 字节"));
        assertTrue("write no overwrite note", hasWarningContaining(write, "不覆盖"));

        ToolApprovalPresenter.ApprovalContent edit = ToolApprovalPresenter.present(
                "edit_file", args("path", "a.txt", "oldText", "old line",
                        "newText", "new line"), policy, false);
        assertEquals("edit title", "确认修改文件", edit.title);
        assertTrue("edit path", hasSection(edit, "a.txt"));
        assertTrue("edit old text shown", hasSection(edit, "old line"));
        assertTrue("edit new text shown", hasSection(edit, "new line"));
        boolean oldLabel = false;
        boolean newLabel = false;
        for (ToolApprovalPresenter.Section s : edit.sections) {
            if (s.label.contains("旧文本")) {
                oldLabel = true;
                assertTrue("old section monospace", s.monospace);
            }
            if (s.label.contains("新文本")) {
                newLabel = true;
                assertTrue("new section monospace", s.monospace);
            }
        }
        assertTrue("edit old label", oldLabel);
        assertTrue("edit new label", newLabel);
        assertTrue("edit unique warning", hasWarningContaining(edit, "唯一"));
        assertTrue("edit model share warning", hasWarningContaining(edit, "模型服务商"));

        ToolApprovalPresenter.ApprovalContent move = ToolApprovalPresenter.present(
                "move_file", args("path", "a.txt", "to", "b.txt"), policy, false);
        assertEquals("move title", "确认移动文件", move.title);
        assertTrue("move source", hasSection(move, "a.txt"));
        assertTrue("move destination", hasSection(move, "b.txt"));
        assertTrue("move no clobber warning", hasWarningContaining(move, "不会覆盖"));
    }

    private static void testExecTools(ToolPolicy policy) {
        String command = "python3 -c \"print(6*7)\"";
        ToolApprovalPresenter.ApprovalContent shell = ToolApprovalPresenter.present(
                "linux_shell", args("command", command), policy, false);
        assertEquals("shell title", "确认执行 Shell 命令", shell.title);
        assertTrue("shell exact command shown", hasSection(shell, command));
        assertTrue("shell arbitrary warning", hasWarningContaining(shell, "任意"));
        assertTrue("shell runtime warning", hasWarningContaining(shell, "Miuin Runtime"));
        assertTrue("shell shared uid warning", hasWarningContaining(shell, "共享 Android UID"));
        assertTrue("shell private data warning", hasWarningContaining(shell, "私有数据"));
        assertTrue("shell model share warning", hasWarningContaining(shell, "模型服务商"));
        assertTrue("shell timeout warning", hasWarningContaining(shell, "60 秒"));
        assertTrue("shell output bound warning", hasWarningContaining(shell, "32 KiB"));
        assertTrue("shell no retry warning", hasWarningContaining(shell, "不自动重试"));
        assertTrue("shell grantable buttons", !shell.isAlwaysConfirm());
        boolean mono = false;
        for (ToolApprovalPresenter.Section s : shell.sections) {
            if (s.text.equals(command)) {
                mono = s.monospace;
            }
        }
        assertTrue("shell section monospace", mono);

        String code = "import os\nprint(os.getcwd())\n";
        ToolApprovalPresenter.ApprovalContent py = ToolApprovalPresenter.present(
                "execute_python", args("code", code), policy, false);
        assertEquals("python title", "确认执行 Python 代码", py.title);
        assertTrue("python exact code shown", hasSection(py, code));
        assertTrue("python arbitrary warning", hasWarningContaining(py, "任意"));
        assertTrue("python runtime warning", hasWarningContaining(py, "Miuin Runtime"));
        assertTrue("python model share warning", hasWarningContaining(py, "模型服务商"));
        assertTrue("python timeout warning", hasWarningContaining(py, "60 秒"));
    }

    private static void testAlwaysConfirmTools(ToolPolicy policy) {
        ToolApprovalPresenter.ApprovalContent del = ToolApprovalPresenter.present(
                "delete_file", args("path", "victim.txt"), policy, false);
        assertEquals("delete title", "确认删除文件", del.title);
        assertTrue("delete badge high risk", del.badge.contains("高危"));
        assertTrue("delete path shown", hasSection(del, "victim.txt"));
        assertTrue("delete irreversible warning", hasWarningContaining(del, "无法恢复"));
        assertTrue("delete always warning", hasWarningContaining(del, "始终"));
        assertTrue("delete always confirm", del.isAlwaysConfirm());
        assertEquals("delete no session button",
                false, actions(del).contains(ToolApprovalPresenter.ACTION_SESSION));
        assertEquals("delete no permanent button",
                false, actions(del).contains(ToolApprovalPresenter.ACTION_PERMANENT));
        assertTrue("delete confirm label",
                del.hasAction(ToolApprovalPresenter.ACTION_ONCE));
        boolean confirmDelete = false;
        for (ToolApprovalPresenter.ButtonSpec b : del.buttons) {
            if (ToolApprovalPresenter.ACTION_ONCE.equals(b.action)) {
                confirmDelete = "确认删除".equals(b.label);
            }
        }
        assertTrue("delete button label", confirmDelete);
        assertTrue("delete model share warning", hasWarningContaining(del, "模型服务商"));

        ToolApprovalPresenter.ApprovalContent imp = ToolApprovalPresenter.present(
                "import_file", args(), policy, false);
        assertEquals("import title", "确认导入文件到工作区", imp.title);
        assertTrue("import picker warning", hasWarningContaining(imp, "系统文件选择"));
        assertTrue("import 64KiB warning", hasWarningContaining(imp, "64 KiB"));
        assertTrue("import create only warning", hasWarningContaining(imp, "不覆盖"));
        assertTrue("import always confirm", imp.isAlwaysConfirm());
        assertTrue("import no session button",
                !actions(imp).contains(ToolApprovalPresenter.ACTION_SESSION));
        assertTrue("import model share warning", hasWarningContaining(imp, "模型服务商"));

        ToolApprovalPresenter.ApprovalContent exp = ToolApprovalPresenter.present(
                "export_file", args("path", "secret.txt"), policy, false);
        assertEquals("export title", "确认导出工作区文件", exp.title);
        assertTrue("export path shown", hasSection(exp, "secret.txt"));
        assertTrue("export no auto warning", hasWarningContaining(exp, "不会自动"));
        assertTrue("export prevent exfil warning", hasWarningContaining(exp, "外泄"));
        assertTrue("export always confirm", exp.isAlwaysConfirm());
        assertTrue("export no permanent button",
                !actions(exp).contains(ToolApprovalPresenter.ACTION_PERMANENT));
        assertTrue("export model share warning", hasWarningContaining(exp, "模型服务商"));
    }

    private static void testButtons(ToolPolicy policy) {
        ToolApprovalPresenter.ApprovalContent read = ToolApprovalPresenter.present(
                "read_file", args("path", "a.txt"), policy, false);
        List<String> a = actions(read);
        assertTrue("normal buttons once", a.contains(ToolApprovalPresenter.ACTION_ONCE));
        assertTrue("normal buttons session", a.contains(ToolApprovalPresenter.ACTION_SESSION));
        assertTrue("normal buttons permanent",
                a.contains(ToolApprovalPresenter.ACTION_PERMANENT));
        assertTrue("normal buttons reject", a.contains(ToolApprovalPresenter.ACTION_REJECT));
        assertEquals("normal buttons count", 4, a.size());
        assertTrue("allText includes title", read.allText().contains(read.title));
        assertTrue("allText includes warning", read.allText().contains("模型服务商"));
        assertEquals("known actions size", 4, ToolApprovalPresenter.knownActions().size());
        assertTrue("warningLines matches", !ToolApprovalPresenter.warningLines(read).isEmpty());
        assertTrue("null warningLines empty",
                ToolApprovalPresenter.warningLines(null).isEmpty());
        assertEquals("null buttonActions empty",
                0, ToolApprovalPresenter.buttonActions(null).size());
        // Unknown tool still builds a safe dialog with disclosures.
        ToolApprovalPresenter.ApprovalContent unknown = ToolApprovalPresenter.present(
                "mystery", args(), policy, false);
        assertTrue("unknown title", unknown.title.contains("确认"));
        assertTrue("unknown model warning",
                hasWarningContaining(unknown, "模型服务商"));
    }

    private static void testTimeoutDisclosure() {
        ToolPolicy p = ToolPolicy.defaults().withBudgets(600, 24, 16);
        assertEquals("normal effective timeout", 600,
                ToolApprovalPresenter.effectiveTimeoutSeconds(p, false));
        assertEquals("legacy effective timeout capped 60", 60,
                ToolApprovalPresenter.effectiveTimeoutSeconds(p, true));
        ToolApprovalPresenter.ApprovalContent shell = ToolApprovalPresenter.present(
                "linux_shell", args("command", "echo hi"), p, false);
        assertTrue("600s disclosure", hasWarningContaining(shell, "600 秒"));
        ToolPolicy low = ToolPolicy.defaults().withBudgets(90, 24, 16);
        assertEquals("legacy capped with 90", 60,
                ToolApprovalPresenter.effectiveTimeoutSeconds(low, true));
        ToolApprovalPresenter.ApprovalContent py = ToolApprovalPresenter.present(
                "execute_python", args("code", "print(1)"), low, false);
        assertTrue("90s disclosure", hasWarningContaining(py, "90 秒"));
        assertEquals("legacy helper null policy", 60,
                ToolApprovalPresenter.effectiveTimeoutSeconds(null, true));
        assertEquals("normal helper null policy", 60,
                ToolApprovalPresenter.effectiveTimeoutSeconds(null, false));
    }

    private static void testLegacyLinux(ToolPolicy policy) {
        String cmd = "sleep 30";
        ToolApprovalPresenter.ApprovalContent legacy = ToolApprovalPresenter.present(
                "linux_shell", args("command", cmd), policy, true);
        assertEquals("legacy title", "确认执行 Linux 命令", legacy.title);
        assertEquals("legacy badge", "Linux 命令", legacy.badge);
        assertTrue("legacy command shown", hasSection(legacy, cmd));
        assertTrue("legacy warning arbitrary", hasWarningContaining(legacy, "任意"));
        assertTrue("legacy warning model share",
                hasWarningContaining(legacy, "模型服务商"));
        boolean onceLabel = false;
        for (ToolApprovalPresenter.ButtonSpec b : legacy.buttons) {
            if (ToolApprovalPresenter.ACTION_ONCE.equals(b.action)) {
                onceLabel = "仅本次执行".equals(b.label);
            }
        }
        assertTrue("legacy once label", onceLabel);
        assertFalse("legacy not always confirm", legacy.isAlwaysConfirm());
    }
}
