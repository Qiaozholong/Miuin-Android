package dev.miuin.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.res.ColorStateList;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Native model settings page. The API key is entered only here (native EditText, never WebView)
 * and protected with Android Keystore via {@link ModelConfigStore}. Never logs or displays key
 * material after saving.
 *
 * <p>Preview04 additions: DeepSeek/OpenAI presets with editable custom endpoint and model ID,
 * explicit confirmation before reusing a saved key with a changed endpoint, and a native
 * "测试连接" button that sends exactly one short non-streaming Chat Completions probe with a
 * fixed hello prompt (no tools, no prior messages, no redirects/retries, never automatic).
 */
public class SettingsActivity extends Activity {

    private static final int BG = 0xFF10182B;
    private static final int CARD = 0xFF17223B;
    private static final int TEXT = 0xFFE8ECFF;
    private static final int MUTED = 0xFF9AA8C7;
    private static final int ACCENT = 0xFF8FF0D6;
    private static final int DANGER = 0xFFFF9A9A;

    private EditText baseUrlInput;
    private EditText modelInput;
    private EditText keyInput;
    private EditText maxTokensInput;
    private CheckBox enabledCheck;
    private Button testConnectionBtn;
    private TextView statusView;

    private final ExecutorService testExecutor = Executors.newSingleThreadExecutor();
    private volatile boolean destroyed = false;
    private volatile boolean testInFlight = false;
    private volatile ModelClient.CancelToken activeTestToken = null;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        buildUi();
        loadConfig();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        ModelClient.CancelToken token = activeTestToken;
        activeTestToken = null;
        if (token != null) {
            try {
                token.cancel();
            } catch (Throwable ignored) {
            }
        }
        testExecutor.shutdownNow();
        super.onDestroy();
    }

    private void loadConfig() {
        ModelConfigStore.Config c = ModelConfigStore.load(this);
        baseUrlInput.setText(c.baseUrl);
        modelInput.setText(c.model);
        maxTokensInput.setText(String.valueOf(c.maxTokens));
        enabledCheck.setChecked(c.enabled);
        keyInput.setText("");
        keyInput.setHint(c.hasKey
                ? "已保存密钥（留空保持不变）"
                : "输入 API Key（以 Android Keystore 加密保存）");
        statusView.setText(c.hasKey
                ? "当前状态：已保存加密密钥；" + (c.enabled ? "模型服务已启用。" : "模型服务未启用（默认离线 Mock）。")
                : "当前状态：未保存密钥；默认离线 Mock。");
        statusView.setTextColor(MUTED);
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(18), dp(18), dp(24));
        scroll.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(this);
        title.setText("模型服务设置（OpenAI 兼容 HTTPS）");
        title.setTextColor(TEXT);
        title.setTextSize(19);
        root.addView(title);

        TextView note = new TextView(this);
        note.setText("凭据仅保存在本应用原生层并由 Android Keystore 加密，不进入 WebView、提示词、工具、日志、备份或 Miuin Runtime。关闭启用则保持默认离线 Mock。");
        note.setTextColor(MUTED);
        note.setTextSize(12);
        note.setPadding(0, dp(6), 0, dp(10));
        root.addView(note);

        LinearLayout presetRow = new LinearLayout(this);
        presetRow.setOrientation(LinearLayout.HORIZONTAL);
        presetRow.setPadding(0, 0, 0, dp(8));
        addPresetButton(presetRow, "DeepSeek 预设", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                baseUrlInput.setText(ModelPresets.DEEPSEEK_BASE_URL);
                modelInput.setText(ModelPresets.DEEPSEEK_MODEL);
                showStatus("已填入 DeepSeek 预设，可修改模型 ID 后保存。", false);
            }
        });
        addPresetButton(presetRow, "OpenAI 预设", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                baseUrlInput.setText(ModelPresets.OPENAI_BASE_URL);
                modelInput.setText(ModelPresets.OPENAI_MODEL);
                showStatus("已填入 OpenAI 预设，可修改模型 ID 后保存。", false);
            }
        });
        addPresetButton(presetRow, "自定义端点", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                baseUrlInput.setText("");
                baseUrlInput.requestFocus();
                showStatus("已切换为自定义端点：请填写 HTTPS Base URL 与模型 ID。", false);
            }
        });
        root.addView(presetRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        card.setBackgroundColor(CARD);
        root.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        baseUrlInput = addField(card, "Base URL（仅 https，自定义端点也在此填写）",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, false);
        baseUrlInput.setHint("https://api.example.com/v1");
        modelInput = addField(card, "模型 ID（可编辑，例如 deepseek-flash / gpt-4o-mini）",
                InputType.TYPE_CLASS_TEXT, false);
        keyInput = addField(card, "API Key",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, true);
        maxTokensInput = addField(card, "单次输出上限（64–4096 tokens）",
                InputType.TYPE_CLASS_NUMBER, false);

        enabledCheck = new CheckBox(this);
        enabledCheck.setText("启用已配置模型服务（关闭则使用离线 Mock）");
        enabledCheck.setTextColor(TEXT);
        enabledCheck.setPadding(0, dp(8), 0, dp(4));
        card.addView(enabledCheck);

        Button saveBtn = new Button(this);
        saveBtn.setText("保存设置");
        saveBtn.setTextColor(BG);
        saveBtn.setBackgroundTintList(ColorStateList.valueOf(ACCENT));
        saveBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                handleSave();
            }
        });
        LinearLayout.LayoutParams saveLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        saveLp.topMargin = dp(8);
        card.addView(saveBtn, saveLp);

        testConnectionBtn = new Button(this);
        testConnectionBtn.setText("测试连接");
        testConnectionBtn.setTextColor(TEXT);
        testConnectionBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                handleTestConnection();
            }
        });
        LinearLayout.LayoutParams testLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        testLp.topMargin = dp(4);
        card.addView(testConnectionBtn, testLp);

        TextView testNote = new TextView(this);
        testNote.setText("测试连接只发送一次固定的问好请求（非流式、无工具、无历史），不会保存设置或显示响应内容。");
        testNote.setTextColor(MUTED);
        testNote.setTextSize(11);
        testNote.setPadding(0, dp(2), 0, dp(6));
        card.addView(testNote);

        Button clearKeyBtn = new Button(this);
        clearKeyBtn.setText("清除已保存的 API Key");
        clearKeyBtn.setTextColor(DANGER);
        clearKeyBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                handleClearKey();
            }
        });
        card.addView(clearKeyBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Button backBtn = new Button(this);
        backBtn.setText("返回");
        backBtn.setTextColor(TEXT);
        backBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        root.addView(backBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        statusView = new TextView(this);
        statusView.setTextColor(MUTED);
        statusView.setTextSize(13);
        statusView.setPadding(0, dp(10), 0, 0);
        root.addView(statusView);

        setContentView(scroll);
    }

    private void addPresetButton(LinearLayout parent, String label, View.OnClickListener listener) {
        Button btn = new Button(this);
        btn.setText(label);
        btn.setTextColor(TEXT);
        btn.setTextSize(13);
        btn.setOnClickListener(listener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(2), 0, dp(2), 0);
        parent.addView(btn, lp);
    }

    private EditText addField(LinearLayout parent, String label, int inputType, boolean secret) {
        TextView lbl = new TextView(this);
        lbl.setText(label);
        lbl.setTextColor(MUTED);
        lbl.setTextSize(13);
        lbl.setPadding(0, dp(8), 0, dp(2));
        parent.addView(lbl);

        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setInputType(inputType);
        input.setTextColor(TEXT);
        input.setHintTextColor(0xFF6F7E9E);
        if (secret) {
            input.setSaveEnabled(false);
            input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        }
        parent.addView(input, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return input;
    }

    private static String textOf(EditText input) {
        return input.getText() == null ? "" : input.getText().toString();
    }

    private void handleSave() {
        final String baseUrl = textOf(baseUrlInput).trim();
        final String model = textOf(modelInput).trim();
        final String key = textOf(keyInput);
        String tokensText = textOf(maxTokensInput).trim();
        final int tokens;
        if (!tokensText.isEmpty()) {
            int parsed;
            try {
                parsed = Integer.parseInt(tokensText);
            } catch (NumberFormatException e) {
                showStatus("单次输出上限必须是 64–4096 的整数。", true);
                return;
            }
            if (parsed < 64 || parsed > 4096) {
                showStatus("单次输出上限必须在 64–4096 之间。", true);
                return;
            }
            tokens = parsed;
        } else {
            tokens = ModelConfigStore.DEFAULT_MAX_TOKENS;
        }
        final boolean enabled = enabledCheck.isChecked();
        ModelConfigStore.Config old = ModelConfigStore.load(this);
        if (ModelConfigPolicy.needsEndpointKeyConfirmation(old.baseUrl, old.hasKey, baseUrl, key)) {
            promptKeyReuse(new Runnable() {
                @Override
                public void run() {
                    performSave(baseUrl, model, tokens, enabled, key, true);
                }
            }, "已取消保存：沿用已保存的 API Key 到新地址需要确认，或请输入新的 API Key。");
            return;
        }
        performSave(baseUrl, model, tokens, enabled, key, false);
    }

    private void performSave(String baseUrl, String model, int tokens, boolean enabled,
                             String key, boolean confirmKeyReuse) {
        try {
            ModelConfigStore.save(this, baseUrl, model, tokens, enabled,
                    key.isEmpty() ? null : key, confirmKeyReuse);
            keyInput.setText("");
            ModelConfigStore.Config c = ModelConfigStore.load(this);
            if (c.hasKey) {
                keyInput.setHint("已保存密钥（留空保持不变）");
            } else {
                keyInput.setHint("输入 API Key（以 Android Keystore 加密保存）");
            }
            showStatus(enabled ? "已保存并启用模型服务。" : "已保存；当前保持默认离线 Mock。", false);
        } catch (IllegalArgumentException e) {
            showStatus(e.getMessage() == null ? "设置无效。" : e.getMessage(), true);
        } catch (Throwable t) {
            showStatus("保存设置失败，请重试。", true);
        }
    }

    private void promptKeyReuse(final Runnable onConfirm, final String cancelledMessage) {
        new AlertDialog.Builder(this)
                .setTitle("确认沿用已保存的 API Key？")
                .setMessage("服务地址已变更。沿用已保存的 API Key 会将该密钥发送到新的服务地址。确认继续？")
                .setPositiveButton("确认沿用", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        onConfirm.run();
                    }
                })
                .setNegativeButton("取消", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        showStatus(cancelledMessage, true);
                    }
                })
                .setOnCancelListener(new DialogInterface.OnCancelListener() {
                    @Override
                    public void onCancel(DialogInterface dialog) {
                        showStatus(cancelledMessage, true);
                    }
                })
                .show();
    }

    private void handleTestConnection() {
        if (testInFlight || destroyed) {
            return;
        }
        final String rawBase = textOf(baseUrlInput).trim();
        final String model = textOf(modelInput).trim();
        final String typedKey = textOf(keyInput).trim();
        if (rawBase.isEmpty()) {
            showStatus("请先填写 HTTPS Base URL。", true);
            return;
        }
        final String normalizedBase;
        try {
            normalizedBase = ModelEndpoint.normalizeBaseUrl(rawBase);
        } catch (IllegalArgumentException e) {
            showStatus(e.getMessage() == null ? "模型服务 Base URL 无效。" : e.getMessage(), true);
            return;
        }
        if (!ModelEndpoint.isValidModelName(model)) {
            showStatus("模型名称无效（不能包含空白或路径字符，最多 128 字符）。", true);
            return;
        }
        if (!typedKey.isEmpty()) {
            try {
                ModelConfigStore.validateKey(typedKey);
            } catch (IllegalArgumentException e) {
                showStatus(e.getMessage() == null ? "API Key 无效。" : e.getMessage(), true);
                return;
            }
            startProbe(normalizedBase, model, typedKey, false);
            return;
        }
        ModelConfigStore.Config old = ModelConfigStore.load(this);
        if (!old.hasKey) {
            showStatus("请先输入或保存 API Key。", true);
            return;
        }
        if (ModelConfigPolicy.needsEndpointKeyConfirmation(old.baseUrl, old.hasKey, rawBase, "")) {
            promptKeyReuse(new Runnable() {
                @Override
                public void run() {
                    startProbe(normalizedBase, model, null, true);
                }
            }, "已取消测试：未确认将已保存密钥发送到新地址。");
            return;
        }
        startProbe(normalizedBase, model, null, true);
    }

    private void startProbe(final String baseUrl, final String model,
                            final String suppliedKey, final boolean readStoredKey) {
        if (destroyed || testInFlight) {
            return;
        }
        testInFlight = true;
        final ModelClient.CancelToken token = new ModelClient.CancelToken();
        activeTestToken = token;
        if (testConnectionBtn != null) {
            testConnectionBtn.setEnabled(false);
            testConnectionBtn.setText("测试中…");
        }
        showStatus("正在测试连接（单次普通请求）…", false);
        final ModelClient.Config cfg = new ModelClient.Config(
                baseUrl, model, ModelClient.PROBE_MAX_TOKENS);
        final ModelClient client = new ModelClient(null, null, 10000, 20000);
        testExecutor.execute(new Runnable() {
            @Override
            public void run() {
                boolean success = false;
                String outcome;
                try {
                    String apiKey = suppliedKey;
                    if (readStoredKey || apiKey == null || apiKey.isEmpty()) {
                        apiKey = ModelConfigStore.readApiKey(SettingsActivity.this);
                    }
                    if (apiKey == null || apiKey.isEmpty()) {
                        outcome = "读取已保存的 API Key 失败，请在设置中重新保存。";
                    } else {
                        client.probe(cfg, apiKey, token);
                        success = true;
                        outcome = "测试连接成功：HTTP 200，模型可正常响应。";
                    }
                } catch (ModelClient.CancelledException e) {
                    return;
                } catch (ModelClient.ModelException e) {
                    String msg = e.userMessage == null ? "" : e.userMessage.trim();
                    outcome = msg.isEmpty() ? "测试连接失败，请稍后重试。" : msg;
                } catch (Throwable t) {
                    outcome = "测试连接失败，请稍后重试。";
                }
                final boolean ok = success;
                final String message = outcome;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed || isFinishing() || isDestroyed()) {
                            return;
                        }
                        testInFlight = false;
                        if (activeTestToken == token) {
                            activeTestToken = null;
                        }
                        if (testConnectionBtn != null) {
                            testConnectionBtn.setEnabled(true);
                            testConnectionBtn.setText("测试连接");
                        }
                        showStatus(ok ? message : "测试连接失败：" + message, !ok);
                    }
                });
            }
        });
    }

    private void handleClearKey() {
        try {
            ModelConfigStore.Config c = ModelConfigStore.load(this);
            ModelConfigStore.clearKey(this);
            ModelConfigStore.save(this, c.baseUrl, c.model, c.maxTokens, false, null, false);
            keyInput.setText("");
            keyInput.setHint("输入 API Key（以 Android Keystore 加密保存）");
            enabledCheck.setChecked(false);
            showStatus("已清除保存的密钥，并切回离线 Mock。", false);
        } catch (Throwable t) {
            showStatus("清除密钥失败，请重试。", true);
        }
    }

    private void showStatus(String text, boolean error) {
        statusView.setText(text);
        statusView.setTextColor(error ? DANGER : ACCENT);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
