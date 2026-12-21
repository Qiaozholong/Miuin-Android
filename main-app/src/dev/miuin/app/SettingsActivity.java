package dev.miuin.app;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Native model settings page. The API key is entered only here (native EditText, never WebView)
 * and protected with Android Keystore via {@link ModelConfigStore}. Never logs or displays key
 * material after saving.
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
    private TextView statusView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        buildUi();
        loadConfig();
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

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        card.setBackgroundColor(CARD);
        root.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        baseUrlInput = addField(card, "Base URL（仅 https，例如 https://api.example.com/v1）",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, false);
        modelInput = addField(card, "模型名称（例如 gpt-4o-mini）",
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

    private void handleSave() {
        String baseUrl = baseUrlInput.getText() == null ? "" : baseUrlInput.getText().toString();
        String model = modelInput.getText() == null ? "" : modelInput.getText().toString();
        String key = keyInput.getText() == null ? "" : keyInput.getText().toString();
        String tokensText = maxTokensInput.getText() == null ? "" : maxTokensInput.getText().toString().trim();
        int tokens = ModelConfigStore.DEFAULT_MAX_TOKENS;
        if (!tokensText.isEmpty()) {
            try {
                tokens = Integer.parseInt(tokensText);
            } catch (NumberFormatException e) {
                showStatus("单次输出上限必须是 64–4096 的整数。", true);
                return;
            }
            if (tokens < 64 || tokens > 4096) {
                showStatus("单次输出上限必须在 64–4096 之间。", true);
                return;
            }
        }
        boolean enabled = enabledCheck.isChecked();
        try {
            ModelConfigStore.save(this, baseUrl, model, tokens, enabled, key.isEmpty() ? null : key);
            keyInput.setText("");
            ModelConfigStore.Config c = ModelConfigStore.load(this);
            if (c.hasKey) {
                keyInput.setHint("已保存密钥（留空保持不变）");
            }
            showStatus(enabled ? "已保存并启用模型服务。" : "已保存；当前保持默认离线 Mock。", false);
        } catch (IllegalArgumentException e) {
            showStatus(e.getMessage() == null ? "设置无效。" : e.getMessage(), true);
        } catch (Throwable t) {
            showStatus("保存设置失败，请重试。", true);
        }
    }

    private void handleClearKey() {
        try {
            ModelConfigStore.Config c = ModelConfigStore.load(this);
            ModelConfigStore.clearKey(this);
            ModelConfigStore.save(this, c.baseUrl, c.model, c.maxTokens, false, null);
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
