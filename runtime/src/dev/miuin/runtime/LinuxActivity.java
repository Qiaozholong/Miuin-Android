package dev.miuin.runtime;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Native Chinese programmatic Android UI launcher for Miuin Linux Lab (offline PRoot preview).
 *
 * Security & lifecycle invariants:
 * - Zero permissions, zero WebView exposure, zero external command execution via Intents.
 * - Zero android.util.Log calls (no sensitive command/output/path logging).
 * - Opens dev.miuin.runtime.MainActivity only via explicit Intent.
 * - Configures edge-to-edge & IME insets strictly after setContentView without getInsetsController().
 * - Serializes background LinuxInstaller.ensure() and LinuxRunner.run() with strict busy/cancel/lifecycle guards.
 */
public class LinuxActivity extends Activity {

    static final String RESERVED_SELFCHECK_FILE = "/workspace/.miuin_linux_lab_selfcheck.json";
    static final String LONG_TASK_COMMAND = "sleep 60";

    static final int MANUAL_TIMEOUT_SECONDS = 60;
    static final int SELFCHECK_TIMEOUT_SECONDS = 45;
    static final int LONG_TASK_TIMEOUT_SECONDS = 90;

    static final int MAX_COMMAND_CHARS = 8192;
    static final int MAX_OUTPUT_CHARS = 32768;
    static final int MAX_PROGRESS_CHARS = 240;
    static final int MAX_ERROR_CHARS = 300;

    private static final String STATE_COMMAND_INPUT = "linux_ui_command_input";
    private static final String TRUNCATED_HEADER = "[输出较长，已截断并保留最新内容]\n";

    // Miuin dark blue-violet & mint palette (matches AppTheme #10182B)
    private static final int COLOR_BG_DEEP = 0xFF0E1628;
    private static final int COLOR_TOPBAR = 0xFF151F38;
    private static final int COLOR_CARD = 0xFF18223C;
    private static final int COLOR_INFO_CARD = 0xFF131C33;
    private static final int COLOR_TERMINAL_BG = 0xFF09101E;
    private static final int COLOR_INPUT_BG = 0xFF0B1222;

    private static final int COLOR_BORDER = 0xFF2B3B63;
    private static final int COLOR_BORDER_MINT = 0xFF2D6E62;
    private static final int COLOR_BORDER_VIOLET = 0xFF4F5BA8;
    private static final int COLOR_BORDER_WARN = 0xFF7D6230;
    private static final int COLOR_BORDER_DANGER = 0xFF8C3E53;

    private static final int COLOR_TEXT_PRIMARY = 0xFFF1F7FF;
    private static final int COLOR_TEXT_SECONDARY = 0xFFAFC2DD;
    private static final int COLOR_TEXT_MUTED = 0xFF8096B8;
    private static final int COLOR_TEXT_TERMINAL = 0xFFDCE9FF;

    private static final int COLOR_MINT = 0xFF61DEC1;
    private static final int COLOR_MINT_SOFT = 0xFF123633;
    private static final int COLOR_MINT_TEXT_DARK = 0xFF0A2422;

    private static final int COLOR_VIOLET_BG = 0xFF26315D;
    private static final int COLOR_VIOLET_TEXT = 0xFFE6EAFF;

    private static final int COLOR_SLATE_BTN = 0xFF223054;
    private static final int COLOR_WARN_BG = 0xFF332818;
    private static final int COLOR_WARN_TEXT = 0xFFFFD89B;

    private static final int COLOR_DANGER_BG = 0xFF3B1E2B;
    private static final int COLOR_DANGER_TEXT = 0xFFFF9FB4;

    private static final int COLOR_DISABLED_BG = 0xFF1B243A;
    private static final int COLOR_DISABLED_TEXT = 0xFF647594;

    private static final Pattern MARKER_LINE_PATTERN =
            Pattern.compile("^(SELFCHECK_[A-Z_]+)=(.*)$");
    private static final Pattern EXIT_CODE_LINE_PATTERN =
            Pattern.compile("^(?:\\[)?(?:exit(?:\\s+code)?|exitcode|退出码)\\s*[:=：]\\s*(-?\\d+)(?:\\])?$",
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern TOKEN_PATTERN = Pattern.compile("^[a-z0-9]{6,32}$");
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    // -------------------------------------------------------------------------
    // Pure-Java State Machine & Self-Check Logic (unit-tested in tests/linuxui)
    // -------------------------------------------------------------------------

    enum InitState {
        INITIALIZING,
        READY,
        FAILED
    }

    enum TaskState {
        IDLE,
        RUNNING,
        CANCELLING
    }

    enum TaskKind {
        NONE,
        MANUAL,
        SELF_CHECK,
        LONG_TASK
    }

    static final class UiState {
        private InitState initState = InitState.INITIALIZING;
        private TaskState taskState = TaskState.IDLE;
        private TaskKind activeTaskKind = TaskKind.NONE;
        private int initGeneration = 0;
        private long nextTaskId = 1L;
        private long activeTaskId = 0L;
        private boolean activeTaskCancelled = false;
        private boolean destroyed = false;

        InitState getInitState() {
            return initState;
        }

        TaskState getTaskState() {
            return taskState;
        }

        TaskKind getActiveTaskKind() {
            return activeTaskKind;
        }

        boolean isDestroyed() {
            return destroyed;
        }

        int beginInit() {
            if (destroyed) {
                return -1;
            }
            if (initState == InitState.INITIALIZING && initGeneration > 0) {
                return -1;
            }
            if (taskState != TaskState.IDLE) {
                return -1;
            }
            initState = InitState.INITIALIZING;
            initGeneration++;
            return initGeneration;
        }

        boolean isCurrentInit(int generation) {
            return !destroyed && initState == InitState.INITIALIZING && generation == initGeneration;
        }

        boolean onInitSuccess(int generation) {
            if (!isCurrentInit(generation)) {
                return false;
            }
            initState = InitState.READY;
            return true;
        }

        boolean onInitFailure(int generation) {
            if (!isCurrentInit(generation)) {
                return false;
            }
            initState = InitState.FAILED;
            return true;
        }

        long tryStartTask(TaskKind kind) {
            if (destroyed || kind == null || kind == TaskKind.NONE) {
                return -1L;
            }
            if (initState != InitState.READY || taskState != TaskState.IDLE) {
                return -1L;
            }
            taskState = TaskState.RUNNING;
            activeTaskKind = kind;
            activeTaskCancelled = false;
            activeTaskId = nextTaskId++;
            return activeTaskId;
        }

        boolean requestCancel() {
            if (destroyed || taskState != TaskState.RUNNING) {
                return false;
            }
            taskState = TaskState.CANCELLING;
            activeTaskCancelled = true;
            return true;
        }

        boolean wasActiveTaskCancelled(long taskId) {
            return taskId == activeTaskId && activeTaskCancelled;
        }

        boolean finishTask(long taskId) {
            if (taskId != activeTaskId || taskState == TaskState.IDLE) {
                return false;
            }
            taskState = TaskState.IDLE;
            activeTaskKind = TaskKind.NONE;
            activeTaskId = 0L;
            activeTaskCancelled = false;
            return true;
        }

        void markDestroyed() {
            destroyed = true;
            if (taskState == TaskState.RUNNING) {
                taskState = TaskState.CANCELLING;
                activeTaskCancelled = true;
            }
        }

        boolean canRunCommands() {
            return !destroyed && initState == InitState.READY && taskState == TaskState.IDLE;
        }

        boolean canStop() {
            return !destroyed && taskState == TaskState.RUNNING;
        }

        boolean canRetryInit() {
            return !destroyed && initState == InitState.FAILED && taskState == TaskState.IDLE;
        }

        boolean canOpenMiuin() {
            return !destroyed;
        }
    }

    static final class SelfCheckSpec {
        final int leftOperand;
        final int rightOperand;
        final int addend;
        final int expectedArithmetic;
        final String token;
        final String reservedFile;

        SelfCheckSpec(int leftOperand, int rightOperand, int addend, String token) {
            if (token == null || !TOKEN_PATTERN.matcher(token).matches()) {
                throw new IllegalArgumentException("Invalid self-check token");
            }
            this.leftOperand = leftOperand;
            this.rightOperand = rightOperand;
            this.addend = addend;
            this.expectedArithmetic = leftOperand * rightOperand + addend;
            this.token = token;
            this.reservedFile = RESERVED_SELFCHECK_FILE;
        }
    }

    static final class SelfCheckReport {
        final boolean passed;
        final boolean exitCodeOk;
        final boolean unameOk;
        final boolean ubuntuOk;
        final boolean pythonArithOk;
        final boolean jsonIoOk;
        final int passedCount;
        final Integer detectedExitCode;
        final String unameValue;
        final String ubuntuValue;
        final String pythonVersion;
        final String pythonArithValue;
        final String jsonCwd;
        final String jsonFileValue;
        final SelfCheckSpec spec;

        SelfCheckReport(
                SelfCheckSpec spec,
                boolean exitCodeOk,
                boolean unameOk,
                boolean ubuntuOk,
                boolean pythonArithOk,
                boolean jsonIoOk,
                Integer detectedExitCode,
                String unameValue,
                String ubuntuValue,
                String pythonVersion,
                String pythonArithValue,
                String jsonCwd,
                String jsonFileValue) {
            this.spec = spec;
            this.exitCodeOk = exitCodeOk;
            this.unameOk = unameOk;
            this.ubuntuOk = ubuntuOk;
            this.pythonArithOk = pythonArithOk;
            this.jsonIoOk = jsonIoOk;
            this.passedCount = (unameOk ? 1 : 0)
                    + (ubuntuOk ? 1 : 0)
                    + (pythonArithOk ? 1 : 0)
                    + (jsonIoOk ? 1 : 0);
            this.passed = exitCodeOk && unameOk && ubuntuOk && pythonArithOk && jsonIoOk;
            this.detectedExitCode = detectedExitCode;
            this.unameValue = unameValue;
            this.ubuntuValue = ubuntuValue;
            this.pythonVersion = pythonVersion;
            this.pythonArithValue = pythonArithValue;
            this.jsonCwd = jsonCwd;
            this.jsonFileValue = jsonFileValue;
        }

        String formatBanner() {
            if (passed) {
                return "自检结果：PASS（4/4 项全部通过）";
            }
            return "自检结果：FAIL（" + passedCount + "/4 项通过）";
        }

        String formatDetails() {
            StringBuilder sb = new StringBuilder();
            sb.append(formatBanner()).append('\n');
            sb.append(unameOk ? "[通过] " : "[失败] ")
                    .append("内核 uname：")
                    .append(isBlank(unameValue) ? "未检测到 Linux 内核信息" : unameValue)
                    .append('\n');
            sb.append(ubuntuOk ? "[通过] " : "[失败] ")
                    .append("Ubuntu 版本：")
                    .append(isBlank(ubuntuValue) ? "未检测到 Ubuntu 版本信息" : ubuntuValue)
                    .append('\n');
            sb.append(pythonArithOk ? "[通过] " : "[失败] ")
                    .append("Python3 算术（")
                    .append(spec.leftOperand).append(" * ").append(spec.rightOperand)
                    .append(" + ").append(spec.addend).append(" = ")
                    .append(spec.expectedArithmetic).append("）：");
            if (isBlank(pythonArithValue)) {
                sb.append("未获得计算结果");
            } else {
                sb.append(pythonArithValue);
                if (!isBlank(pythonVersion)) {
                    sb.append("（Python ").append(pythonVersion).append("）");
                }
            }
            sb.append('\n');
            sb.append(jsonIoOk ? "[通过] " : "[失败] ")
                    .append("JSON 读写（").append(spec.reservedFile).append("）：");
            if (jsonIoOk) {
                sb.append("写入并回读校验一致");
                if (!isBlank(jsonCwd)) {
                    sb.append("（cwd=").append(jsonCwd).append("）");
                }
            } else {
                sb.append("读写或校验失败");
            }
            if (!exitCodeOk) {
                sb.append('\n').append("[失败] 退出状态异常：");
                if (detectedExitCode != null && detectedExitCode != 0) {
                    sb.append("exit=").append(detectedExitCode);
                } else {
                    sb.append("未收到完整自检结束标记");
                }
            }
            return sb.toString();
        }
    }

    static SelfCheckSpec createSelfCheckSpec() {
        int left = 13 + SECURE_RANDOM.nextInt(40);
        int right = 11 + SECURE_RANDOM.nextInt(30);
        int addend = 3 + SECURE_RANDOM.nextInt(25);
        byte[] nonce = new byte[4];
        SECURE_RANDOM.nextBytes(nonce);
        StringBuilder hex = new StringBuilder("sc");
        for (int i = 0; i < nonce.length; i++) {
            hex.append(String.format(Locale.US, "%02x", nonce[i] & 0xFF));
        }
        return new SelfCheckSpec(left, right, addend, hex.toString());
    }

    static SelfCheckSpec createSelfCheckSpec(int left, int right, int addend, String token) {
        return new SelfCheckSpec(left, right, addend, token);
    }

    /**
     * Builds the real shell + python3 self-check command.
     * Note: Marker keys are split from '=' in the command text so echoing the command itself
     * can never produce a false-positive PASS.
     */
    static String buildSelfCheckCommand(SelfCheckSpec spec) {
        StringBuilder sb = new StringBuilder();
        sb.append("set -e\n");
        sb.append("u=\"$(uname -srm 2>&1)\"\n");
        sb.append("printf '%s=%s\\n' 'SELFCHECK_UNAME' \"$u\"\n");
        sb.append("os=\"\"\n");
        sb.append("if [ -r /etc/os-release ]; then\n");
        sb.append("  os=\"$( ( . /etc/os-release 2>/dev/null && printf '%s' \"${PRETTY_NAME:-${NAME:-} ${VERSION:-${VERSION_ID:-}}}\" ) || true )\"\n");
        sb.append("elif command -v lsb_release >/dev/null 2>&1; then\n");
        sb.append("  os=\"$(lsb_release -ds 2>/dev/null || true)\"\n");
        sb.append("fi\n");
        sb.append("printf '%s=%s\\n' 'SELFCHECK_UBUNTU' \"$os\"\n");
        sb.append("python3 -c '\n");
        sb.append("import json, os, platform, sys\n");
        sb.append("a, b, c = ").append(spec.leftOperand).append(", ")
                .append(spec.rightOperand).append(", ").append(spec.addend).append('\n');
        sb.append("tok = \"").append(spec.token).append("\"\n");
        sb.append("path = \"").append(spec.reservedFile).append("\"\n");
        sb.append("val = a * b + c\n");
        sb.append("p = \"SELFCHECK_\"\n");
        sb.append("print(p + \"PY_VER=\" + platform.python_version())\n");
        sb.append("print(p + \"PY_ARITH=\" + str(val))\n");
        sb.append("payload = {\"lab\": \"miuin-linux-selfcheck\", \"token\": tok, \"arith\": val, \"cwd\": os.getcwd()}\n");
        sb.append("with open(path, \"w\", encoding=\"utf-8\") as f:\n");
        sb.append("    json.dump(payload, f, ensure_ascii=True, sort_keys=True)\n");
        sb.append("with open(path, \"r\", encoding=\"utf-8\") as f:\n");
        sb.append("    loaded = json.load(f)\n");
        sb.append("ok = (\n");
        sb.append("    isinstance(loaded, dict)\n");
        sb.append("    and loaded.get(\"lab\") == \"miuin-linux-selfcheck\"\n");
        sb.append("    and loaded.get(\"token\") == tok\n");
        sb.append("    and loaded.get(\"arith\") == val\n");
        sb.append("    and os.path.isfile(path)\n");
        sb.append(")\n");
        sb.append("print(p + \"JSON_FILE=\" + path)\n");
        sb.append("print(p + \"JSON_CWD=\" + str(loaded.get(\"cwd\", \"\")))\n");
        sb.append("print(p + \"JSON_TOKEN=\" + str(loaded.get(\"token\", \"\")))\n");
        sb.append("print(p + \"JSON_ARITH=\" + str(loaded.get(\"arith\", \"\")))\n");
        sb.append("print(p + \"JSON_OK=\" + (\"1\" if ok else \"0\"))\n");
        sb.append("if not ok:\n");
        sb.append("    sys.exit(2)\n");
        sb.append("'\n");
        sb.append("printf '%s=%s\\n' 'SELFCHECK_DONE' '0'");
        return sb.toString();
    }

    static SelfCheckReport evaluateSelfCheck(SelfCheckSpec spec, String rawOutput) {
        String normalized = sanitizeOutput(rawOutput);
        Map<String, String> markers = new HashMap<String, String>();
        Integer detectedExitCode = null;

        String[] lines = normalized.split("\n");
        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            Matcher m = MARKER_LINE_PATTERN.matcher(trimmed);
            if (m.matches()) {
                markers.put(m.group(1), m.group(2).trim());
                continue;
            }
            Matcher exitMatcher = EXIT_CODE_LINE_PATTERN.matcher(trimmed);
            if (exitMatcher.matches()) {
                try {
                    detectedExitCode = Integer.valueOf(exitMatcher.group(1));
                } catch (NumberFormatException ignored) {
                }
            }
        }

        String unameVal = markers.get("SELFCHECK_UNAME");
        String ubuntuVal = markers.get("SELFCHECK_UBUNTU");
        String pyVer = markers.get("SELFCHECK_PY_VER");
        String pyArith = markers.get("SELFCHECK_PY_ARITH");
        String jsonFile = markers.get("SELFCHECK_JSON_FILE");
        String jsonCwd = markers.get("SELFCHECK_JSON_CWD");
        String jsonToken = markers.get("SELFCHECK_JSON_TOKEN");
        String jsonArith = markers.get("SELFCHECK_JSON_ARITH");
        String jsonOkFlag = markers.get("SELFCHECK_JSON_OK");
        String doneFlag = markers.get("SELFCHECK_DONE");

        String expectedArithStr = String.valueOf(spec.expectedArithmetic);

        boolean unameOk = !isBlank(unameVal)
                && unameVal.toLowerCase(Locale.US).contains("linux");
        boolean ubuntuOk = !isBlank(ubuntuVal)
                && ubuntuVal.toLowerCase(Locale.US).contains("ubuntu")
                && containsAsciiDigit(ubuntuVal);
        boolean pythonArithOk = expectedArithStr.equals(pyArith);
        boolean jsonIoOk = spec.reservedFile.equals(jsonFile)
                && spec.token.equals(jsonToken)
                && expectedArithStr.equals(jsonArith)
                && "1".equals(jsonOkFlag);
        boolean exitCodeOk = "0".equals(doneFlag)
                && (detectedExitCode == null || detectedExitCode.intValue() == 0);

        return new SelfCheckReport(
                spec,
                exitCodeOk,
                unameOk,
                ubuntuOk,
                pythonArithOk,
                jsonIoOk,
                detectedExitCode,
                unameVal,
                ubuntuVal,
                pyVer,
                pyArith,
                jsonCwd,
                jsonFile);
    }

    static String validateManualCommand(String rawInput) {
        if (rawInput == null) {
            return null;
        }
        String trimmed = rawInput.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > MAX_COMMAND_CHARS) {
            return null;
        }
        return trimmed;
    }

    static String manualCommandError(String rawInput) {
        if (rawInput == null || rawInput.trim().isEmpty()) {
            return "请输入要执行的 Linux 命令。";
        }
        if (rawInput.trim().length() > MAX_COMMAND_CHARS) {
            return "命令过长（上限 " + MAX_COMMAND_CHARS + " 字符），请精简后重试。";
        }
        return null;
    }

    static String sanitizeOutput(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '\0') {
                continue;
            }
            if (ch == '\r') {
                if (i + 1 < text.length() && text.charAt(i + 1) == '\n') {
                    continue;
                }
                sb.append('\n');
            } else {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    static String sanitizeSingleLine(String text, int maxChars) {
        if (text == null || maxChars <= 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder(Math.min(text.length(), maxChars));
        boolean lastSpace = false;
        boolean truncated = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '\0') {
                continue;
            }
            boolean isWs = (ch == '\n' || ch == '\r' || ch == '\t' || ch == ' '
                    || Character.isISOControl(ch));
            if (sb.length() >= maxChars) {
                if (!isWs) {
                    truncated = true;
                    break;
                }
                continue;
            }
            if (isWs) {
                if (!lastSpace && sb.length() > 0) {
                    sb.append(' ');
                    lastSpace = true;
                }
            } else {
                sb.append(ch);
                lastSpace = false;
            }
        }
        String result = sb.toString().trim();
        if (truncated && result.length() > 1) {
            return result.substring(0, result.length() - 1) + "…";
        }
        return result;
    }

    static String capOutputBuffer(String existing, String addition, int maxChars) {
        String safeExisting = existing == null ? "" : existing;
        String safeAdd = sanitizeOutput(addition);
        if (safeAdd.isEmpty()) {
            return safeExisting;
        }
        String combined = safeExisting.isEmpty() ? safeAdd : (safeExisting + safeAdd);
        if (combined.length() <= maxChars) {
            return combined;
        }
        int keep = Math.max(64, maxChars - TRUNCATED_HEADER.length());
        if (combined.length() <= keep) {
            return combined;
        }
        int start = combined.length() - keep;
        int nextNewline = combined.indexOf('\n', start);
        if (nextNewline > start && nextNewline - start < 200 && nextNewline + 1 < combined.length()) {
            start = nextNewline + 1;
        }
        return TRUNCATED_HEADER + combined.substring(start);
    }

    static String formatFailureMessage(Throwable error, boolean wasCancelled) {
        if (wasCancelled) {
            return "任务已由用户停止。";
        }
        String raw = error == null ? null : error.getMessage();
        String clean = sanitizeSingleLine(raw, MAX_ERROR_CHARS);
        if (clean.isEmpty()) {
            return "执行失败（未返回详细原因）。";
        }
        String lower = clean.toLowerCase(Locale.US);
        if (lower.contains("cancel")) {
            return "任务已停止：" + clean;
        }
        if (lower.contains("timeout") || lower.contains("timed out")) {
            return "命令执行超时：" + clean;
        }
        return "执行失败：" + clean;
    }

    static Intent createOpenMiuinIntent(Context context) {
        Intent intent = new Intent();
        intent.setClassName("dev.miuin.app", "dev.miuin.app.MainActivity");
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return intent;
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    private static boolean containsAsciiDigit(String value) {
        if (value == null) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c >= '0' && c <= '9') {
                return true;
            }
        }
        return false;
    }

    // -------------------------------------------------------------------------
    // Activity Runtime State & Views
    // -------------------------------------------------------------------------

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService workerExecutor = Executors.newSingleThreadExecutor();
    private final UiState uiState = new UiState();

    private LinuxRunner linuxRunner;
    private String outputBuffer = "";

    private LinearLayout rootContainer;
    private ScrollView mainScrollView;
    private TextView statusBadgeView;
    private TextView statusMessageView;
    private ProgressBar progressBar;
    private Button openMiuinButton;
    private Button retryInitButton;
    private Button selfCheckButton;
    private Button longTaskButton;
    private Button stopButton;
    private TextView selfCheckBannerView;
    private EditText commandInput;
    private Button executeButton;
    private Button copyOutputButton;
    private Button clearOutputButton;
    private ScrollView outputScrollView;
    private TextView outputTextView;

    // -------------------------------------------------------------------------
    // Lifecycle
    // -------------------------------------------------------------------------

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Intentionally ignore any incoming Intent data/extras (no external command execution).

        configureSoftInputMode();

        buildUi();
        setContentView(rootContainer);
        configureInsets(rootContainer);

        if (savedInstanceState != null) {
            String restoredCmd = savedInstanceState.getString(STATE_COMMAND_INPUT, "");
            if (restoredCmd != null && !restoredCmd.isEmpty() && restoredCmd.length() <= MAX_COMMAND_CHARS) {
                commandInput.setText(restoredCmd);
            }
        }

        linuxRunner = new LinuxRunner(getApplicationContext());
        refreshUiControls();
        startInitialization();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        // Intentionally ignore external intents and never read/run commands from them.
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (commandInput != null && commandInput.getText() != null) {
            String text = commandInput.getText().toString();
            if (text.length() <= MAX_COMMAND_CHARS) {
                outState.putString(STATE_COMMAND_INPUT, text);
            }
        }
    }

    @Override
    protected void onPause() {
        if (isFinishing() && linuxRunner != null) {
            linuxRunner.cancel();
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        uiState.markDestroyed();
        mainHandler.removeCallbacksAndMessages(null);
        if (linuxRunner != null) {
            try {
                linuxRunner.cancel();
            } catch (Throwable ignored) {
            }
        }
        workerExecutor.shutdownNow();
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    private void configureSoftInputMode() {
        getWindow().setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                        | WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
    }

    @SuppressWarnings("deprecation")
    private void configureInsets(View target) {
        if (Build.VERSION.SDK_INT >= 30) {
            // AppTheme controls status/navigation bar icon contrast; never call getInsetsController().
            getWindow().setDecorFitsSystemWindows(false);
            target.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
                @Override
                public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                    Insets sys = insets.getInsets(
                            WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                    Insets ime = insets.getInsets(WindowInsets.Type.ime());
                    int bottom = Math.max(sys.bottom, ime.bottom);
                    v.setPadding(sys.left, sys.top, sys.right, bottom);
                    return WindowInsets.CONSUMED;
                }
            });
            target.requestApplyInsets();
        } else {
            target.setFitsSystemWindows(true);
        }
    }

    // -------------------------------------------------------------------------
    // Programmatic UI Construction
    // -------------------------------------------------------------------------

    private void buildUi() {
        rootContainer = new LinearLayout(this);
        rootContainer.setOrientation(LinearLayout.VERTICAL);
        rootContainer.setBackgroundColor(COLOR_BG_DEEP);

        // 1. Compact Top Bar
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackgroundColor(COLOR_TOPBAR);
        topBar.setPadding(dp(12), dp(8), dp(12), dp(8));

        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams titleBoxLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        titleBoxLp.rightMargin = dp(8);

        TextView titleView = new TextView(this);
        titleView.setText("Miuin Linux 实验台");
        titleView.setTextColor(COLOR_TEXT_PRIMARY);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        titleBox.addView(titleView);

        TextView subtitleView = new TextView(this);
        subtitleView.setText("离线 PRoot · 零权限 · /workspace");
        subtitleView.setTextColor(COLOR_MINT);
        subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        subtitleView.setSingleLine(true);
        subtitleView.setEllipsize(TextUtils.TruncateAt.END);
        titleBox.addView(subtitleView);

        topBar.addView(titleBox, titleBoxLp);

        openMiuinButton = createButton("打开 Miuin", COLOR_VIOLET_BG, COLOR_BORDER_VIOLET,
                COLOR_VIOLET_TEXT, 10, 36);
        openMiuinButton.setPadding(dp(12), dp(4), dp(12), dp(4));
        openMiuinButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openMiuinMainActivity();
            }
        });
        topBar.addView(openMiuinButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        rootContainer.addView(topBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View topDivider = new View(this);
        topDivider.setBackgroundColor(COLOR_BORDER);
        rootContainer.addView(topDivider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        // 2. Main Scrollable Container (guarantees full readability on short screens & IME open)
        mainScrollView = new ScrollView(this);
        mainScrollView.setFillViewport(true);
        mainScrollView.setVerticalScrollBarEnabled(true);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(12), dp(10), dp(12), dp(12));

        // 2a. Init & Runtime Status Card
        LinearLayout statusCard = createCard(COLOR_CARD, COLOR_BORDER, 10);
        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);

        statusBadgeView = new TextView(this);
        statusBadgeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        statusBadgeView.setTypeface(Typeface.DEFAULT_BOLD);
        statusBadgeView.setPadding(dp(8), dp(3), dp(8), dp(3));
        statusBadgeView.setSingleLine(true);
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        badgeLp.rightMargin = dp(8);
        statusRow.addView(statusBadgeView, badgeLp);

        statusMessageView = new TextView(this);
        statusMessageView.setText("正在后台初始化离线 Ubuntu 环境…");
        statusMessageView.setTextColor(COLOR_TEXT_PRIMARY);
        statusMessageView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        statusMessageView.setLineSpacing(dp(2), 1.0f);
        LinearLayout.LayoutParams msgLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        statusRow.addView(statusMessageView, msgLp);

        retryInitButton = createButton("重试初始化", COLOR_WARN_BG, COLOR_BORDER_WARN,
                COLOR_WARN_TEXT, 8, 34);
        retryInitButton.setPadding(dp(10), dp(4), dp(10), dp(4));
        retryInitButton.setVisibility(View.GONE);
        retryInitButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startInitialization();
            }
        });
        LinearLayout.LayoutParams retryLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        retryLp.leftMargin = dp(8);
        statusRow.addView(retryInitButton, retryLp);

        statusCard.addView(statusRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setIndeterminate(true);
        progressBar.setIndeterminateTintList(ColorStateList.valueOf(COLOR_MINT));
        LinearLayout.LayoutParams progLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(4));
        progLp.topMargin = dp(6);
        statusCard.addView(progressBar, progLp);

        content.addView(statusCard, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 2b. Offline & PRoot Same-UID Boundary Notice
        LinearLayout infoCard = createCard(COLOR_INFO_CARD, COLOR_BORDER, 8);
        TextView infoText = new TextView(this);
        infoText.setText(
                "离线与边界说明：本实验台纯离线运行（零网络/存储权限），通过用户态 PRoot 加载安装包内置 Ubuntu rootfs，并将应用私有目录持久挂载为 /workspace。"
                + "PRoot 运行在当前应用相同的 Android UID 与沙盒内，并非内核级虚拟化或独立安全容器，请勿执行不受信任的命令。");
        infoText.setTextColor(COLOR_TEXT_SECONDARY);
        infoText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        infoText.setLineSpacing(dp(2), 1.05f);
        infoCard.addView(infoText, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout.LayoutParams infoLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        infoLp.topMargin = dp(8);
        content.addView(infoCard, infoLp);

        // 2c. Quick Action Row: 自检 / 长任务 / 停止
        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);

        selfCheckButton = createButton("自检", COLOR_MINT_SOFT, COLOR_BORDER_MINT,
                COLOR_MINT, 10, 42);
        selfCheckButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                runSelfCheck();
            }
        });
        LinearLayout.LayoutParams btnLp1 = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        btnLp1.rightMargin = dp(6);
        actionRow.addView(selfCheckButton, btnLp1);

        longTaskButton = createButton("长任务", COLOR_SLATE_BTN, COLOR_BORDER,
                COLOR_TEXT_PRIMARY, 10, 42);
        longTaskButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                runLongTask();
            }
        });
        LinearLayout.LayoutParams btnLp2 = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        btnLp2.rightMargin = dp(6);
        actionRow.addView(longTaskButton, btnLp2);

        stopButton = createButton("停止", COLOR_DANGER_BG, COLOR_BORDER_DANGER,
                COLOR_DANGER_TEXT, 10, 42);
        stopButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                requestStopCurrentTask();
            }
        });
        LinearLayout.LayoutParams btnLp3 = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        actionRow.addView(stopButton, btnLp3);

        LinearLayout.LayoutParams actionRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actionRowLp.topMargin = dp(8);
        content.addView(actionRow, actionRowLp);

        // 2d. Self-check Verdict Banner (hidden until self-check runs; PASS only when verified)
        selfCheckBannerView = new TextView(this);
        selfCheckBannerView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        selfCheckBannerView.setLineSpacing(dp(2), 1.05f);
        selfCheckBannerView.setPadding(dp(10), dp(8), dp(10), dp(8));
        selfCheckBannerView.setTextIsSelectable(true);
        selfCheckBannerView.setVisibility(View.GONE);
        LinearLayout.LayoutParams bannerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bannerLp.topMargin = dp(8);
        content.addView(selfCheckBannerView, bannerLp);

        // 2e. Manual Command Input & Execute Card
        LinearLayout cmdCard = createCard(COLOR_CARD, COLOR_BORDER, 10);
        TextView cmdLabel = new TextView(this);
        cmdLabel.setText("手动命令（默认目录 /workspace，超时 " + MANUAL_TIMEOUT_SECONDS + " 秒）");
        cmdLabel.setTextColor(COLOR_TEXT_SECONDARY);
        cmdLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        cmdCard.addView(cmdLabel, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout inputRow = new LinearLayout(this);
        inputRow.setOrientation(LinearLayout.HORIZONTAL);
        inputRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams inputRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        inputRowLp.topMargin = dp(6);

        commandInput = new EditText(this);
        commandInput.setHint("输入命令，如：uname -a && ls -la /workspace");
        commandInput.setHintTextColor(COLOR_TEXT_MUTED);
        commandInput.setTextColor(COLOR_TEXT_PRIMARY);
        commandInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        commandInput.setTypeface(Typeface.MONOSPACE);
        commandInput.setInputType(
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        commandInput.setHorizontallyScrolling(false);
        commandInput.setMaxLines(3);
        commandInput.setMinHeight(dp(42));
        commandInput.setPadding(dp(10), dp(8), dp(10), dp(8));
        commandInput.setBackground(makeRoundedBg(COLOR_INPUT_BG, COLOR_BORDER, 8));
        commandInput.setImeOptions(EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        commandInput.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
                if (actionId == EditorInfo.IME_ACTION_SEND
                        || actionId == EditorInfo.IME_ACTION_GO
                        || actionId == EditorInfo.IME_ACTION_DONE
                        || (event != null
                                && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                                && event.getAction() == KeyEvent.ACTION_DOWN)) {
                    runManualCommand();
                    return true;
                }
                return false;
            }
        });
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        inputLp.rightMargin = dp(8);
        inputRow.addView(commandInput, inputLp);

        executeButton = createButton("执行", COLOR_MINT, COLOR_MINT,
                COLOR_MINT_TEXT_DARK, 10, 42);
        executeButton.setPadding(dp(16), dp(6), dp(16), dp(6));
        executeButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                runManualCommand();
            }
        });
        inputRow.addView(executeButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        cmdCard.addView(inputRow, inputRowLp);

        LinearLayout.LayoutParams cmdCardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cmdCardLp.topMargin = dp(8);
        content.addView(cmdCard, cmdCardLp);

        // 2f. Scrollable Selectable Output Card (weight=1 with guaranteed minHeight for short screens)
        LinearLayout outputCard = createCard(COLOR_CARD, COLOR_BORDER, 10);
        outputCard.setMinimumHeight(dp(200));

        LinearLayout outputHeader = new LinearLayout(this);
        outputHeader.setOrientation(LinearLayout.HORIZONTAL);
        outputHeader.setGravity(Gravity.CENTER_VERTICAL);

        TextView outputTitle = new TextView(this);
        outputTitle.setText("终端输出（可滚动与长按选择）");
        outputTitle.setTextColor(COLOR_TEXT_SECONDARY);
        outputTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        outputHeader.addView(outputTitle, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));

        copyOutputButton = createButton("复制", COLOR_SLATE_BTN, COLOR_BORDER,
                COLOR_TEXT_SECONDARY, 8, 30);
        copyOutputButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        copyOutputButton.setPadding(dp(10), dp(2), dp(10), dp(2));
        copyOutputButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                copyOutputToClipboard();
            }
        });
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        copyLp.rightMargin = dp(6);
        outputHeader.addView(copyOutputButton, copyLp);

        clearOutputButton = createButton("清空", COLOR_SLATE_BTN, COLOR_BORDER,
                COLOR_TEXT_SECONDARY, 8, 30);
        clearOutputButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        clearOutputButton.setPadding(dp(10), dp(2), dp(10), dp(2));
        clearOutputButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                outputBuffer = "";
                outputTextView.setText("输出已清空。");
                selfCheckBannerView.setVisibility(View.GONE);
            }
        });
        outputHeader.addView(clearOutputButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        outputCard.addView(outputHeader, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        outputScrollView = new ScrollView(this);
        outputScrollView.setBackground(makeRoundedBg(COLOR_TERMINAL_BG, COLOR_BORDER, 8));
        outputScrollView.setFillViewport(true);
        outputScrollView.setMinimumHeight(dp(156));
        outputScrollView.setVerticalScrollBarEnabled(true);
        outputScrollView.setOnTouchListener(new View.OnTouchListener() {
            private float lastY = 0f;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    lastY = event.getY();
                    boolean canScroll = v.canScrollVertically(1) || v.canScrollVertically(-1);
                    if (canScroll && v.getParent() != null) {
                        v.getParent().requestDisallowInterceptTouchEvent(true);
                    }
                } else if (action == MotionEvent.ACTION_MOVE) {
                    float dy = event.getY() - lastY;
                    lastY = event.getY();
                    boolean allowInner = (dy < 0 && v.canScrollVertically(1))
                            || (dy > 0 && v.canScrollVertically(-1));
                    if (v.getParent() != null) {
                        v.getParent().requestDisallowInterceptTouchEvent(allowInner);
                    }
                } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    if (v.getParent() != null) {
                        v.getParent().requestDisallowInterceptTouchEvent(false);
                    }
                }
                return false;
            }
        });

        outputTextView = new TextView(this);
        outputTextView.setText("等待离线 Linux 环境初始化…");
        outputTextView.setTextColor(COLOR_TEXT_TERMINAL);
        outputTextView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        outputTextView.setTypeface(Typeface.MONOSPACE);
        outputTextView.setLineSpacing(dp(2), 1.15f);
        outputTextView.setPadding(dp(10), dp(8), dp(10), dp(8));
        outputTextView.setTextIsSelectable(true);
        outputScrollView.addView(outputTextView, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout.LayoutParams outScrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f);
        outScrollLp.topMargin = dp(6);
        outputCard.addView(outputScrollView, outScrollLp);

        LinearLayout.LayoutParams outCardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f);
        outCardLp.topMargin = dp(8);
        content.addView(outputCard, outCardLp);

        mainScrollView.addView(content, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        rootContainer.addView(mainScrollView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f));
    }

    private LinearLayout createCard(int bgColor, int borderColor, int paddingDp) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(makeRoundedBg(bgColor, borderColor, 12));
        int p = dp(paddingDp);
        card.setPadding(p, p, p, p);
        return card;
    }

    private Button createButton(String text, int bgColor, int borderColor, int textColor,
            int radiusDp, int minHeightDp) {
        Button btn = new Button(this);
        btn.setText(text);
        btn.setAllCaps(false);
        btn.setTextColor(textColor);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setMinHeight(dp(minHeightDp));
        btn.setMinimumHeight(dp(minHeightDp));
        btn.setMinWidth(0);
        btn.setMinimumWidth(0);
        btn.setPadding(dp(10), dp(6), dp(10), dp(6));
        btn.setBackground(makeRoundedBg(bgColor, borderColor, radiusDp));
        return btn;
    }

    private GradientDrawable makeRoundedBg(int fillColor, int strokeColor, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fillColor);
        d.setCornerRadius(dp(radiusDp));
        d.setStroke(dp(1), strokeColor);
        return d;
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
    }

    // -------------------------------------------------------------------------
    // Auto-Init & Retry Flow
    // -------------------------------------------------------------------------

    private void startInitialization() {
        final int generation = uiState.beginInit();
        if (generation < 0) {
            return;
        }
        updateStatus("初始化中", "正在后台校验并准备离线 Ubuntu rootfs…",
                COLOR_WARN_BG, COLOR_BORDER_WARN, COLOR_WARN_TEXT);
        appendOutput("[初始化] 开始准备离线 Ubuntu rootfs 与 /workspace…\n");
        refreshUiControls();

        final Context appContext = getApplicationContext();
        try {
            workerExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        LinuxInstaller.ensure(appContext, new Consumer<String>() {
                            @Override
                            public void accept(String progress) {
                                final String clean = sanitizeSingleLine(progress, MAX_PROGRESS_CHARS);
                                if (clean.isEmpty()) {
                                    return;
                                }
                                mainHandler.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (!uiState.isCurrentInit(generation)) {
                                            return;
                                        }
                                        statusMessageView.setText(clean);
                                        appendOutput("[进度] " + clean + "\n");
                                    }
                                });
                            }
                        });
                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (!uiState.onInitSuccess(generation)) {
                                    return;
                                }
                                updateStatus("已就绪", "离线 Ubuntu 环境已就绪（工作目录 /workspace）",
                                        COLOR_MINT_SOFT, COLOR_BORDER_MINT, COLOR_MINT);
                                appendOutput("[就绪] 离线 Linux 环境已准备完成，可执行命令或点击「自检」。\n");
                                refreshUiControls();
                            }
                        });
                    } catch (final Throwable err) {
                        final String reason = sanitizeSingleLine(
                                err.getMessage(), MAX_ERROR_CHARS);
                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (!uiState.onInitFailure(generation)) {
                                    return;
                                }
                                String detail = reason.isEmpty() ? "请检查安装包资源后重试" : reason;
                                updateStatus("初始化失败", "环境初始化失败：" + detail,
                                        COLOR_DANGER_BG, COLOR_BORDER_DANGER, COLOR_DANGER_TEXT);
                                appendOutput("[初始化失败] " + detail + "\n");
                                refreshUiControls();
                            }
                        });
                    }
                }
            });
        } catch (Throwable rejected) {
            if (uiState.onInitFailure(generation)) {
                updateStatus("初始化失败", "后台任务调度不可用，请重试。",
                        COLOR_DANGER_BG, COLOR_BORDER_DANGER, COLOR_DANGER_TEXT);
                refreshUiControls();
            }
        }
    }

    // -------------------------------------------------------------------------
    // Command Execution, Self-Check, Long Task & Stop
    // -------------------------------------------------------------------------

    private void runManualCommand() {
        if (!checkReadyAndIdleForAction()) {
            return;
        }
        String raw = commandInput.getText() == null ? "" : commandInput.getText().toString();
        String err = manualCommandError(raw);
        if (err != null) {
            statusMessageView.setText(err);
            return;
        }
        final String command = validateManualCommand(raw);
        if (command == null) {
            return;
        }
        hideSoftKeyboard();
        startCommandTask(TaskKind.MANUAL, command, MANUAL_TIMEOUT_SECONDS,
                "正在执行手动命令…", "$ " + command, null);
    }

    private void runSelfCheck() {
        if (!checkReadyAndIdleForAction()) {
            return;
        }
        hideSoftKeyboard();
        final SelfCheckSpec spec = createSelfCheckSpec();
        final String command = buildSelfCheckCommand(spec);
        selfCheckBannerView.setVisibility(View.VISIBLE);
        selfCheckBannerView.setBackground(makeRoundedBg(COLOR_WARN_BG, COLOR_BORDER_WARN, 10));
        selfCheckBannerView.setTextColor(COLOR_WARN_TEXT);
        selfCheckBannerView.setText("正在执行自检（uname / Ubuntu / Python3 算术 / JSON 读写）…");

        startCommandTask(TaskKind.SELF_CHECK, command, SELFCHECK_TIMEOUT_SECONDS,
                "正在执行真实环境自检…",
                "[自检] 执行 uname、Ubuntu 版本、Python3 算术及 " + RESERVED_SELFCHECK_FILE + " 读写校验",
                spec);
    }

    private void runLongTask() {
        if (!checkReadyAndIdleForAction()) {
            return;
        }
        hideSoftKeyboard();
        startCommandTask(TaskKind.LONG_TASK, LONG_TASK_COMMAND, LONG_TASK_TIMEOUT_SECONDS,
                "长任务运行中（sleep 60），可点击「停止」测试中断…",
                "$ " + LONG_TASK_COMMAND + "  # 可点击「停止」测试取消",
                null);
    }

    private boolean checkReadyAndIdleForAction() {
        if (uiState.isDestroyed()) {
            return false;
        }
        if (uiState.getInitState() == InitState.INITIALIZING) {
            statusMessageView.setText("环境正在初始化，请稍候完成后再执行。");
            return false;
        }
        if (uiState.getInitState() == InitState.FAILED) {
            statusMessageView.setText("环境尚未就绪，请先点击「重试初始化」。");
            return false;
        }
        if (uiState.getTaskState() != TaskState.IDLE) {
            statusMessageView.setText("已有任务正在执行，请等待完成或先点击「停止」。");
            return false;
        }
        return true;
    }

    private void startCommandTask(
            final TaskKind kind,
            final String command,
            final int timeoutSeconds,
            final String runningStatus,
            final String logHeader,
            final SelfCheckSpec selfCheckSpec) {
        final long taskId = uiState.tryStartTask(kind);
        if (taskId < 0L) {
            checkReadyAndIdleForAction();
            return;
        }

        updateStatus("执行中", runningStatus,
                COLOR_WARN_BG, COLOR_BORDER_WARN, COLOR_WARN_TEXT);
        appendOutput("\n" + logHeader + "\n");
        refreshUiControls();

        final LinuxRunner runner = linuxRunner;
        try {
            workerExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    String result = null;
                    Throwable failure = null;
                    try {
                        if (runner == null) {
                            throw new IOException("LinuxRunner 未初始化");
                        }
                        result = runner.run(command, timeoutSeconds);
                    } catch (Throwable err) {
                        failure = err;
                    }

                    final String finalResult = result;
                    final Throwable finalFailure = failure;
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (uiState.isDestroyed()) {
                                return;
                            }
                            boolean wasCancelled = uiState.wasActiveTaskCancelled(taskId);
                            if (!uiState.finishTask(taskId)) {
                                return;
                            }
                            onCommandTaskFinished(kind, selfCheckSpec, finalResult, finalFailure, wasCancelled);
                        }
                    });
                }
            });
        } catch (Throwable rejected) {
            if (uiState.finishTask(taskId)) {
                updateStatus("已就绪", "任务提交失败，请重试。",
                        COLOR_DANGER_BG, COLOR_BORDER_DANGER, COLOR_DANGER_TEXT);
                if (kind == TaskKind.SELF_CHECK) {
                    showSelfCheckFailedBanner("自检结果：FAIL（任务未能启动）");
                }
                refreshUiControls();
            }
        }
    }

    private void onCommandTaskFinished(
            TaskKind kind,
            SelfCheckSpec selfCheckSpec,
            String rawOutput,
            Throwable failure,
            boolean wasCancelled) {
        if (failure != null) {
            String msg = formatFailureMessage(failure, wasCancelled);
            appendOutput("[结果] " + msg + "\n");
            if (wasCancelled) {
                updateStatus("已停止", "当前任务已停止，可执行新命令。",
                        COLOR_SLATE_BTN, COLOR_BORDER, COLOR_TEXT_SECONDARY);
                if (kind == TaskKind.SELF_CHECK) {
                    showSelfCheckFailedBanner("自检结果：FAIL（用户已停止，未完成校验）");
                }
            } else {
                updateStatus("执行异常", msg,
                        COLOR_DANGER_BG, COLOR_BORDER_DANGER, COLOR_DANGER_TEXT);
                if (kind == TaskKind.SELF_CHECK) {
                    showSelfCheckFailedBanner("自检结果：FAIL（" + msg + "）");
                }
            }
            refreshUiControls();
            return;
        }

        String safeOut = sanitizeOutput(rawOutput);
        if (safeOut.isEmpty()) {
            appendOutput("(无输出)\n");
        } else {
            appendOutput(safeOut.endsWith("\n") ? safeOut : (safeOut + "\n"));
        }

        if (kind == TaskKind.SELF_CHECK && selfCheckSpec != null) {
            if (wasCancelled) {
                showSelfCheckFailedBanner("自检结果：FAIL（自检过程中已请求停止）");
                updateStatus("已停止", "自检已停止。",
                        COLOR_SLATE_BTN, COLOR_BORDER, COLOR_TEXT_SECONDARY);
            } else {
                SelfCheckReport report = evaluateSelfCheck(selfCheckSpec, safeOut);
                selfCheckBannerView.setVisibility(View.VISIBLE);
                if (report.passed) {
                    selfCheckBannerView.setBackground(
                            makeRoundedBg(COLOR_MINT_SOFT, COLOR_BORDER_MINT, 10));
                    selfCheckBannerView.setTextColor(COLOR_MINT);
                    updateStatus("自检通过", report.formatBanner(),
                            COLOR_MINT_SOFT, COLOR_BORDER_MINT, COLOR_MINT);
                } else {
                    selfCheckBannerView.setBackground(
                            makeRoundedBg(COLOR_DANGER_BG, COLOR_BORDER_DANGER, 10));
                    selfCheckBannerView.setTextColor(COLOR_DANGER_TEXT);
                    updateStatus("自检未通过", report.formatBanner(),
                            COLOR_DANGER_BG, COLOR_BORDER_DANGER, COLOR_DANGER_TEXT);
                }
                selfCheckBannerView.setText(report.formatDetails());
                appendOutput("[自检结论] " + report.formatBanner() + "\n");
            }
        } else if (wasCancelled) {
            updateStatus("已停止", "任务已停止。",
                    COLOR_SLATE_BTN, COLOR_BORDER, COLOR_TEXT_SECONDARY);
        } else {
            updateStatus("已就绪", "命令执行完成。",
                    COLOR_MINT_SOFT, COLOR_BORDER_MINT, COLOR_MINT);
        }

        refreshUiControls();
    }

    private void showSelfCheckFailedBanner(String text) {
        selfCheckBannerView.setVisibility(View.VISIBLE);
        selfCheckBannerView.setBackground(
                makeRoundedBg(COLOR_DANGER_BG, COLOR_BORDER_DANGER, 10));
        selfCheckBannerView.setTextColor(COLOR_DANGER_TEXT);
        selfCheckBannerView.setText(text);
    }

    private void requestStopCurrentTask() {
        if (!uiState.requestCancel()) {
            return;
        }
        updateStatus("停止中", "正在停止当前任务…",
                COLOR_DANGER_BG, COLOR_BORDER_DANGER, COLOR_DANGER_TEXT);
        appendOutput("[停止] 已发送取消信号…\n");
        refreshUiControls();
        if (linuxRunner != null) {
            try {
                linuxRunner.cancel();
            } catch (Throwable ignored) {
            }
        }
    }

    private void openMiuinMainActivity() {
        if (!uiState.canOpenMiuin()) {
            return;
        }
        try {
            startActivity(createOpenMiuinIntent(this));
        } catch (ActivityNotFoundException | SecurityException err) {
            statusMessageView.setText("无法打开 Miuin 主界面：" + sanitizeSingleLine(err.getMessage(), 120));
        }
    }

    // -------------------------------------------------------------------------
    // UI Helpers
    // -------------------------------------------------------------------------

    private void updateStatus(String badgeText, String message, int bg, int border, int fg) {
        statusBadgeView.setText(badgeText);
        statusBadgeView.setTextColor(fg);
        statusBadgeView.setBackground(makeRoundedBg(bg, border, 99));
        statusMessageView.setText(message);
    }

    private void refreshUiControls() {
        boolean canRun = uiState.canRunCommands();
        boolean canStop = uiState.canStop();
        boolean canRetry = uiState.canRetryInit();
        boolean showProgress = uiState.getInitState() == InitState.INITIALIZING
                || uiState.getTaskState() != TaskState.IDLE;

        progressBar.setVisibility(showProgress ? View.VISIBLE : View.INVISIBLE);

        retryInitButton.setVisibility(canRetry ? View.VISIBLE : View.GONE);
        retryInitButton.setEnabled(canRetry);

        applyButtonState(selfCheckButton, canRun,
                COLOR_MINT_SOFT, COLOR_BORDER_MINT, COLOR_MINT);
        applyButtonState(longTaskButton, canRun,
                COLOR_SLATE_BTN, COLOR_BORDER, COLOR_TEXT_PRIMARY);
        applyButtonState(executeButton, canRun,
                COLOR_MINT, COLOR_MINT, COLOR_MINT_TEXT_DARK);

        stopButton.setText(uiState.getTaskState() == TaskState.CANCELLING ? "停止中…" : "停止");
        applyButtonState(stopButton, canStop,
                COLOR_DANGER_BG, COLOR_BORDER_DANGER, COLOR_DANGER_TEXT);

        openMiuinButton.setEnabled(uiState.canOpenMiuin());
    }

    private void applyButtonState(Button btn, boolean enabled, int bg, int border, int fg) {
        btn.setEnabled(enabled);
        if (enabled) {
            btn.setBackground(makeRoundedBg(bg, border, 10));
            btn.setTextColor(fg);
        } else {
            btn.setBackground(makeRoundedBg(COLOR_DISABLED_BG, COLOR_BORDER, 10));
            btn.setTextColor(COLOR_DISABLED_TEXT);
        }
    }

    private void appendOutput(String chunk) {
        outputBuffer = capOutputBuffer(outputBuffer, chunk, MAX_OUTPUT_CHARS);
        outputTextView.setText(outputBuffer);
        outputScrollView.post(new Runnable() {
            @Override
            public void run() {
                if (!uiState.isDestroyed()) {
                    outputScrollView.fullScroll(View.FOCUS_DOWN);
                }
            }
        });
    }

    private void copyOutputToClipboard() {
        String text = outputBuffer == null ? "" : outputBuffer.trim();
        if (text.isEmpty()) {
            statusMessageView.setText("当前没有可复制的输出内容。");
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("miuin-linux-output", text));
            statusMessageView.setText("已复制终端输出到剪贴板。");
        }
    }

    private void hideSoftKeyboard() {
        if (commandInput == null) {
            return;
        }
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.hideSoftInputFromWindow(commandInput.getWindowToken(), 0);
        }
    }
}
