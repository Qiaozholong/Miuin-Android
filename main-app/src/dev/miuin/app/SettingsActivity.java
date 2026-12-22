package dev.miuin.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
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

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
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

    static final String EXTRA_FOCUS_POLICY = "focus_policy";
    static final String EXTRA_SESSION_GRANTS_JSON = "session_grants_json";
    static final String EXTRA_REVOKED_SESSION_TOOLS = "revoked_session_tools";
    static final String EXTRA_CLEAR_SESSION_GRANTS = "clear_session_grants";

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

    private final Set<String> sessionGrants = new LinkedHashSet<String>();
    private final Set<String> revokedSession = new LinkedHashSet<String>();
    private boolean clearAllSession = false;
    private boolean resultPrepared = false;
    private ScrollView rootScroll;
    private LinearLayout policyCard;
    private TextView policyModeView;
    private EditText policyTimeoutInput;
    private EditText policyModelCallsInput;
    private EditText policyToolCallsInput;
    private LinearLayout policyRulesContainer;
    private LinearLayout policyGrantsContainer;
    private TextView policyStatusView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        loadSessionGrantsFromIntent();
        buildUi();
        loadConfig();
        if (getIntent() != null && getIntent().getBooleanExtra(EXTRA_FOCUS_POLICY, false)
                && rootScroll != null && policyCard != null) {
            rootScroll.post(new Runnable() {
                @Override
                public void run() {
                    if (policyCard != null) {
                        rootScroll.smoothScrollTo(0, policyCard.getTop());
                    }
                }
            });
        }
    }

    @Override
    public void finish() {
        preparePolicyResult();
        super.finish();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        finish();
    }

    private void preparePolicyResult() {
        if (resultPrepared) {
            return;
        }
        resultPrepared = true;
        Intent data = new Intent();
        StringBuilder sb = new StringBuilder();
        for (String tool : revokedSession) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(tool);
        }
        data.putExtra(EXTRA_REVOKED_SESSION_TOOLS, sb.toString());
        data.putExtra(EXTRA_CLEAR_SESSION_GRANTS, clearAllSession);
        setResult(RESULT_OK, data);
    }

    private void loadSessionGrantsFromIntent() {
        String json = getIntent() == null
                ? null : getIntent().getStringExtra(EXTRA_SESSION_GRANTS_JSON);
        Set<String> decoded = ToolPolicy.decodeGrantToolList(json);
        sessionGrants.addAll(decoded);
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

    private EditText profileName, temperature, topP, effort, priceIn, priceOut;
    private CheckBox usage, completion;
    private TextView stats;
    private String editingId;
    private void profiles(LinearLayout root) {
        LinearLayout row=new LinearLayout(this);
        addPresetButton(row,"切换配置",v->choose(false));
        addPresetButton(row,"新增",v->{
            if(testInFlight)return;
            String id=java.util.UUID.randomUUID().toString().replace("-","").substring(0,16);
            ProfileStore.save(this,new ModelProfile.Builder().id(id).name("新配置 "+(ProfileStore.ids(this).size()+1))
                    .includeUsage(false).build());
            activate(id);
        });
        addPresetButton(row,"删除",v->{
            if(testInFlight)return;
            if("legacy".equals(editingId)){showStatus("默认配置保留，可清除密钥。",true);return;}
            final String id=editingId;
            new AlertDialog.Builder(this).setTitle("删除当前配置及其密钥？")
                    .setMessage("将切换回默认配置。").setNegativeButton("取消",null)
                    .setPositiveButton("删除",(d,w)->{
                        try { ProfileStore.remove(this,id);loadConfig(); }
                        catch(Exception e){showStatus("删除未完成，请检查配置。",true);}
                    }).show();
        });
        root.addView(row);
        profileName=addField(root,"当前配置名称（切换前请保存）",InputType.TYPE_CLASS_TEXT,false);
        stats=new TextView(this);stats.setTextColor(MUTED);root.addView(stats);
        LinearLayout secondary=new LinearLayout(this);
        addPresetButton(secondary,"选择摘要模型",v->choose(true));
        addPresetButton(secondary,"获取模型列表",v->listModels());
        root.addView(secondary);
    }
    private void activate(String id) {
        ProfileStore.prefs(this).edit().putString("active",id).apply();
        loadConfig();
    }
    private void choose(boolean summary) {
        if(testInFlight)return;
        java.util.List<String> ids=new java.util.ArrayList<>(ProfileStore.ids(this));
        if(summary)ids.add(0,"");
        String[] labels=new String[ids.size()];
        for(int i=0;i<labels.length;i++){
            String id=ids.get(i);
            labels[i]=id.isEmpty()?"跟随当前模型":ProfileStore.options(this,id).name+" · "+
                    ModelConfigStore.load(new ProfileStore(this,id)).model;
        }
        new AlertDialog.Builder(this).setTitle(summary?"手动生成摘要使用的配置":"切换配置，未保存的修改会丢失")
                .setItems(labels,(d,i)->{
                    if(summary){
                        ProfileStore.prefs(this).edit().putString("summary",ids.get(i)).apply();
                        renderStats();
                    } else activate(ids.get(i));
                }).show();
    }
    private void renderStats() {
        android.content.SharedPreferences p=ProfileStore.prefs(this);
        String sid=p.getString("summary","");
        stats.setText("摘要模型 · "+(sid.isEmpty()?"跟随当前模型":ProfileStore.options(this,sid).name)
                +"\n累计输入 "+p.getLong("in-"+editingId,0)+" / 输出 "+p.getLong("out-"+editingId,0)
                +" tokens · 已计价估算 "+p.getString("cost-"+editingId,"—")
                +"\n仅统计服务返回的完整用量。计价需填写两项单价。");
    }
    private void advanced(LinearLayout card) {
        Button expand=new Button(this); expand.setText("高级参数与计价 ▾");card.addView(expand);
        LinearLayout extra=new LinearLayout(this);extra.setOrientation(LinearLayout.VERTICAL);
        extra.setVisibility(View.GONE);card.addView(extra);
        expand.setOnClickListener(v->extra.setVisibility(extra.getVisibility()==View.GONE?View.VISIBLE:View.GONE));
        int number=InputType.TYPE_CLASS_NUMBER|InputType.TYPE_NUMBER_FLAG_DECIMAL;
        temperature=addField(extra,"Temperature · 0–2（留空使用服务默认值）",number,false);
        topP=addField(extra,"Top P · 0–1",number,false);
        effort=addField(extra,"推理强度 reasoning_effort · 留空或 low / medium / high",InputType.TYPE_CLASS_TEXT,false);
        completion=new CheckBox(this);completion.setText("使用 max_completion_tokens");completion.setTextColor(TEXT);extra.addView(completion);
        usage=new CheckBox(this);usage.setText("请求流式用量（需服务支持）");usage.setTextColor(TEXT);extra.addView(usage);
        priceIn=addField(extra,"百万输入 Token 单价",number,false);
        priceOut=addField(extra,"百万输出 Token 单价",number,false);
    }
    private ModelProfile readOptions(){
        return new ModelProfile.Builder().id(editingId).name(textOf(profileName))
                .temperature(ModelProfile.parseUnit(textOf(temperature),0,2,"Temperature"))
                .topP(ModelProfile.parseUnit(textOf(topP),0,1,"Top P")).reasoningEffort(textOf(effort))
                .includeUsage(usage.isChecked()).maxCompletionTokens(completion.isChecked())
                .inputPrice(ModelProfile.parsePrice(textOf(priceIn),"输入"))
                .outputPrice(ModelProfile.parsePrice(textOf(priceOut),"输出")).build();
    }
    private void loadOptions(ModelProfile p) {
        editingId=p.id;
        profileName.setText(p.name);
        temperature.setText(p.temperature==null?"":p.temperature.toString());
        topP.setText(p.topP==null?"":p.topP.toString());
        effort.setText(p.reasoningEffort);
        completion.setChecked(p.maxCompletionTokens);
        usage.setChecked(p.includeUsage);
        priceIn.setText(p.inputPrice==null?"":p.inputPrice.toPlainString());
        priceOut.setText(p.outputPrice==null?"":p.outputPrice.toPlainString());
        renderStats();
    }
    private void listModels() {
        if(testInFlight)return;
        final String base;
        try { base=ModelEndpoint.normalizeBaseUrl(textOf(baseUrlInput)); }
        catch(IllegalArgumentException e){showStatus("请先填写有效的 HTTPS 地址。",true);return;}
        final String typed=textOf(keyInput);
        ModelConfigStore.Config config=ModelConfigStore.load(this);
        if(typed.isEmpty() && (!config.hasKey || !config.baseUrl.equals(base))){
            showStatus("请填写当前地址对应的密钥。",true);return;
        }
        new AlertDialog.Builder(this).setTitle("使用密钥获取模型列表？").setMessage(ModelDirectory.endpoint(base))
                .setNegativeButton("取消",null).setPositiveButton("获取",(d,w)->{
                    testInFlight=true;
                    testExecutor.execute(()->{
                        try {
                            String key=typed.isEmpty()?ModelConfigStore.keyFor(this,config):typed;
                            String[] names=ModelDirectory.fetch(base,key);
                            runOnUiThread(()->{
                                testInFlight=false;
                                if(!destroyed && !isFinishing())new AlertDialog.Builder(this).setTitle("选择模型")
                                        .setItems(names,(dialog,i)->modelInput.setText(names[i])).show();
                            });
                        } catch(Exception ex){
                            runOnUiThread(()->{testInFlight=false;if(!destroyed)showStatus("模型列表不可用，请检查服务与密钥，或手动填写。",true);});
                        }
                    });
                }).show();
    }


    private void loadConfig() {
        ModelConfigStore.Config c = ModelConfigStore.load(this);
        loadOptions(c.profile);
        refreshPolicyUi();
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
        rootScroll = scroll;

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
        profiles(root);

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

        advanced(card);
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

        buildPolicySection(root);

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

    // -------------------------------------------------------------------------
    // Native tool policy & budget settings (separate from model configuration)
    // -------------------------------------------------------------------------

    private void buildPolicySection(LinearLayout root) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        card.setBackgroundColor(CARD);
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.topMargin = dp(18);
        root.addView(card, cardLp);
        policyCard = card;

        TextView title = new TextView(this);
        title.setText("工具权限与预算（原生设置）");
        title.setTextColor(TEXT);
        title.setTextSize(17);
        card.addView(title);

        TextView note = new TextView(this);
        note.setText("权限规则只能在此原生页面由您修改，WebView 与模型无法自行提权。默认严格模式；"
                + "删除、导入、导出始终单独确认；自动模式需明确风险确认。授权分为仅本次、本会话"
                + "（切换会话、页面重置或进程结束后清除）与始终允许（仅可在此页撤销）。");
        note.setTextColor(MUTED);
        note.setTextSize(11);
        note.setPadding(0, dp(4), 0, dp(8));
        card.addView(note);

        policyModeView = new TextView(this);
        policyModeView.setTextColor(TEXT);
        policyModeView.setTextSize(13);
        policyModeView.setPadding(0, dp(4), 0, dp(6));
        card.addView(policyModeView);

        Button modeBtn = new Button(this);
        modeBtn.setText("修改权限模式");
        modeBtn.setTextColor(TEXT);
        modeBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showModeDialog();
            }
        });
        card.addView(modeBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Button webSettings = new Button(this);
        webSettings.setText("联网权限与搜索服务");
        webSettings.setTextColor(TEXT);
        webSettings.setOnClickListener(v -> WebSettingsDialog.show(this, this::refreshPolicyUi));
        card.addView(webSettings);

        policyTimeoutInput = addField(card, "工具超时时间（60–600 秒）",
                InputType.TYPE_CLASS_NUMBER, false);
        policyModelCallsInput = addField(card, "每回合模型调用上限（1–24）",
                InputType.TYPE_CLASS_NUMBER, false);
        policyToolCallsInput = addField(card, "每回合工具调用上限（1–16）",
                InputType.TYPE_CLASS_NUMBER, false);

        Button saveBudgetBtn = new Button(this);
        saveBudgetBtn.setText("保存预算");
        saveBudgetBtn.setTextColor(TEXT);
        saveBudgetBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                handlePolicyBudgetSave();
            }
        });
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sbLp.topMargin = dp(6);
        card.addView(saveBudgetBtn, sbLp);

        TextView rulesTitle = new TextView(this);
        rulesTitle.setText("按工具权限（点按可设置默认 / 询问 / 允许 / 禁止）");
        rulesTitle.setTextColor(MUTED);
        rulesTitle.setTextSize(12);
        rulesTitle.setPadding(0, dp(12), 0, dp(4));
        card.addView(rulesTitle);

        policyRulesContainer = new LinearLayout(this);
        policyRulesContainer.setOrientation(LinearLayout.VERTICAL);
        card.addView(policyRulesContainer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView grantsTitle = new TextView(this);
        grantsTitle.setText("已授权工具（可列表查看并撤销）");
        grantsTitle.setTextColor(MUTED);
        grantsTitle.setTextSize(12);
        grantsTitle.setPadding(0, dp(12), 0, dp(4));
        card.addView(grantsTitle);

        policyGrantsContainer = new LinearLayout(this);
        policyGrantsContainer.setOrientation(LinearLayout.VERTICAL);
        card.addView(policyGrantsContainer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Button revokeAllBtn = new Button(this);
        revokeAllBtn.setText("撤销全部许可（始终允许与本会话）");
        revokeAllBtn.setTextColor(DANGER);
        revokeAllBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmRevokeAllGrants();
            }
        });
        LinearLayout.LayoutParams raLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        raLp.topMargin = dp(8);
        card.addView(revokeAllBtn, raLp);

        Button resetBtn = new Button(this);
        resetBtn.setText("恢复默认权限与预算");
        resetBtn.setTextColor(DANGER);
        resetBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmResetPolicy();
            }
        });
        card.addView(resetBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        policyStatusView = new TextView(this);
        policyStatusView.setTextColor(MUTED);
        policyStatusView.setTextSize(13);
        policyStatusView.setPadding(0, dp(8), 0, 0);
        card.addView(policyStatusView);

        updatePolicyBudgetFields(PolicyStore.load(this));
        refreshPolicyUi();
    }

    private void updatePolicyBudgetFields(ToolPolicy policy) {
        ToolPolicy p = policy == null ? ToolPolicy.defaults() : policy;
        if (policyTimeoutInput != null) {
            policyTimeoutInput.setText(String.valueOf(p.timeoutSeconds));
        }
        if (policyModelCallsInput != null) {
            policyModelCallsInput.setText(String.valueOf(p.maxModelCalls));
        }
        if (policyToolCallsInput != null) {
            policyToolCallsInput.setText(String.valueOf(p.maxToolCalls));
        }
    }

    private void refreshPolicyUi() {
        ToolPolicy p = PolicyStore.load(this);
        if (policyModeView != null) {
            WebPolicy web = WebTools.state(this, ModelConfigStore.load(this));
            String mode = web.blocked ? web.reason : !web.enabled ? "关闭"
                    : web.nativeWeb ? "DeepSeek 原生 · 自动"
                    : (web.provider == WebPolicy.BRAVE ? "Brave" : "DuckDuckGo")
                    + (web.mode == WebPolicy.ASK ? " · 逐次询问" : " · 自动");
            policyModeView.setText("当前模式：" + p.mode.label + "（" + p.mode.wire + "）"
                    + "\n联网权限 · " + mode);
        }
        if (policyRulesContainer != null) {
            policyRulesContainer.removeAllViews();
            for (final String tool : ToolCatalog.CONFIGURABLE_TOOLS) {
                ToolPolicy.Rule rule = p.ruleFor(tool);
                String ruleText = rule == null ? "默认（跟随模式）" : rule.label;
                StringBuilder text = new StringBuilder();
                text.append(ToolCatalog.label(tool)).append("（").append(tool).append("）：")
                        .append(ruleText);
                if (p.hasPermanentGrant(tool)) {
                    text.append("；始终允许");
                }
                if (sessionGrants.contains(tool)) {
                    text.append("；本会话允许");
                }
                Button btn = new Button(this);
                btn.setText(text.toString());
                btn.setAllCaps(false);
                btn.setTextColor(TEXT);
                btn.setTextSize(12);
                btn.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        showRuleDialog(tool);
                    }
                });
                policyRulesContainer.addView(btn, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
        }
        if (policyGrantsContainer != null) {
            policyGrantsContainer.removeAllViews();
            int rows = 0;
            for (final String tool : ToolCatalog.CONFIGURABLE_TOOLS) {
                final boolean permanent = p.hasPermanentGrant(tool);
                final boolean session = sessionGrants.contains(tool);
                if (permanent) {
                    Button btn = new Button(this);
                    btn.setText("撤销 " + ToolCatalog.label(tool) + "（始终允许）");
                    btn.setTextColor(DANGER);
                    btn.setTextSize(12);
                    btn.setOnClickListener(new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            revokePermanentGrant(tool);
                        }
                    });
                    policyGrantsContainer.addView(btn, new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT));
                    rows++;
                }
                if (session) {
                    Button btn = new Button(this);
                    btn.setText("撤销 " + ToolCatalog.label(tool) + "（本会话允许）");
                    btn.setTextColor(DANGER);
                    btn.setTextSize(12);
                    btn.setOnClickListener(new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            revokeSessionGrant(tool);
                        }
                    });
                    policyGrantsContainer.addView(btn, new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT));
                    rows++;
                }
            }
            if (rows == 0) {
                TextView empty = new TextView(this);
                empty.setText("暂无已授权工具。");
                empty.setTextColor(MUTED);
                empty.setTextSize(12);
                policyGrantsContainer.addView(empty);
            }
        }
    }

    private void showModeDialog() {
        final ToolPolicy.Mode current = PolicyStore.load(this).mode;
        final ToolPolicy.Mode[] modes = ToolPolicy.Mode.values();
        String[] labels = new String[modes.length];
        int checked = 0;
        for (int i = 0; i < modes.length; i++) {
            labels[i] = modeOptionLabel(modes[i]);
            if (modes[i] == current) {
                checked = i;
            }
        }
        new AlertDialog.Builder(this)
                .setTitle("选择权限模式")
                .setSingleChoiceItems(labels, checked, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        dialog.dismiss();
                        selectMode(modes[which]);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private static String modeOptionLabel(ToolPolicy.Mode mode) {
        switch (mode) {
            case STRICT:
                return "严格（strict）：未经授权时每次确认";
            case READONLY:
                return "只读（readonly）：只允许安全读取类工具";
            case STANDARD:
                return "标准（standard）：自动读取与创建/编辑，移动/导入/Shell/Python 仍确认";
            case AUTO:
                return "自动（auto）：不再逐次确认，需明确风险确认";
            case DISABLED:
                return "禁用（disabled）：禁止全部工具";
            default:
                return mode.label;
        }
    }

    private void selectMode(final ToolPolicy.Mode mode) {
        if (mode == ToolPolicy.Mode.AUTO) {
            new AlertDialog.Builder(this)
                    .setTitle("启用自动模式？")
                    .setMessage("自动模式将不再逐次确认安全读取、创建/编辑、移动、导入文件以及 "
                            + "Shell/Python 执行。Shell/Python 可在 Miuin Runtime 内任意执行代码，"
                            + "能够读写工作区并访问 Runtime 私有数据；工具内容与结果可能发送给已配置的"
                            + "模型服务商。删除、导入、导出仍会单独确认。请仅在充分了解风险后启用。")
                    .setPositiveButton("我了解风险，启用自动模式",
                            new DialogInterface.OnClickListener() {
                                @Override
                                public void onClick(DialogInterface dialog, int which) {
                                    applyMode(mode);
                                }
                            })
                    .setNegativeButton("取消", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            showPolicyStatus("已取消启用自动模式。", true);
                        }
                    })
                    .setOnCancelListener(new DialogInterface.OnCancelListener() {
                        @Override
                        public void onCancel(DialogInterface dialog) {
                            showPolicyStatus("已取消启用自动模式。", true);
                        }
                    })
                    .show();
            return;
        }
        applyMode(mode);
    }

    private void applyMode(ToolPolicy.Mode mode) {
        try {
            ToolPolicy p = PolicyStore.load(this);
            PolicyStore.save(this, p.withMode(mode));
            refreshPolicyUi();
            showPolicyStatus("已切换权限模式：" + mode.label + "（" + mode.wire + "）。", false);
        } catch (Throwable t) {
            showPolicyStatus("保存权限模式失败，请重试。", true);
        }
    }

    private void handlePolicyBudgetSave() {
        int timeout;
        int modelCalls;
        int toolCalls;
        try {
            timeout = Integer.parseInt(textOf(policyTimeoutInput).trim());
            modelCalls = Integer.parseInt(textOf(policyModelCallsInput).trim());
            toolCalls = Integer.parseInt(textOf(policyToolCallsInput).trim());
        } catch (NumberFormatException e) {
            showPolicyStatus("预算必须是整数。", true);
            return;
        }
        String err = ToolPolicy.validateBudgets(timeout, modelCalls, toolCalls);
        if (err != null) {
            showPolicyStatus(err, true);
            return;
        }
        try {
            ToolPolicy p = PolicyStore.load(this);
            ToolPolicy next = p.withBudgets(timeout, modelCalls, toolCalls);
            PolicyStore.save(this, next);
            updatePolicyBudgetFields(next);
            refreshPolicyUi();
            showPolicyStatus("已保存工具权限与预算。", false);
        } catch (Throwable t) {
            showPolicyStatus("保存预算失败，请重试。", true);
        }
    }

    private void showRuleDialog(final String tool) {
        final ToolPolicy.Rule current = PolicyStore.load(this).ruleFor(tool);
        final ToolPolicy.Rule[] choices = new ToolPolicy.Rule[] {
                null, ToolPolicy.Rule.ASK, ToolPolicy.Rule.ALLOW, ToolPolicy.Rule.BLOCK
        };
        final String[] labels = new String[] {
                "默认（跟随模式）", "询问（每次都确认）", "允许（不逐次确认）", "禁止（始终拒绝）"
        };
        int checked = 0;
        if (current == ToolPolicy.Rule.ASK) {
            checked = 1;
        } else if (current == ToolPolicy.Rule.ALLOW) {
            checked = 2;
        } else if (current == ToolPolicy.Rule.BLOCK) {
            checked = 3;
        }
        new AlertDialog.Builder(this)
                .setTitle("设置工具权限：" + ToolCatalog.label(tool))
                .setSingleChoiceItems(labels, checked, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        dialog.dismiss();
                        selectRule(tool, choices[which]);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void selectRule(final String tool, final ToolPolicy.Rule rule) {
        if (rule == ToolPolicy.Rule.ALLOW && ToolCatalog.isExecTool(tool)) {
            new AlertDialog.Builder(this)
                    .setTitle("允许任意代码执行？")
                    .setMessage("允许 " + ToolCatalog.label(tool) + " 后，模型可无需逐次确认执行任意 "
                            + "Shell/Python 代码，能够读写工作区文件并访问 Miuin Runtime 的私有数据。"
                            + "工具结果可能发送给模型服务商。确认允许？")
                    .setPositiveButton("我了解风险，允许", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            applyRule(tool, rule);
                        }
                    })
                    .setNegativeButton("取消", null)
                    .show();
            return;
        }
        if (rule == ToolPolicy.Rule.ALLOW && ToolCatalog.isAlwaysConfirm(tool)) {
            new AlertDialog.Builder(this)
                    .setTitle("该工具始终需要确认")
                    .setMessage("删除、导入、导出始终需要您单独确认，“允许”规则不会跳过确认；"
                            + "如需拒绝请选择“禁止”。仍要保存此规则？")
                    .setPositiveButton("仍然设置允许", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            applyRule(tool, rule);
                        }
                    })
                    .setNegativeButton("取消", null)
                    .show();
            return;
        }
        applyRule(tool, rule);
    }

    private void applyRule(String tool, ToolPolicy.Rule rule) {
        try {
            ToolPolicy p = PolicyStore.load(this);
            ToolPolicy next = p.withRule(tool, rule);
            PolicyStore.save(this, next);
            refreshPolicyUi();
            String label = rule == null ? "默认（跟随模式）" : rule.label;
            showPolicyStatus("已更新 " + ToolCatalog.label(tool) + " 规则：" + label + "。", false);
        } catch (Throwable t) {
            showPolicyStatus("保存工具规则失败，请重试。", true);
        }
    }

    private void revokePermanentGrant(String tool) {
        try {
            ToolPolicy p = PolicyStore.load(this);
            PolicyStore.save(this, p.revokePermanentGrant(tool));
            refreshPolicyUi();
            showPolicyStatus("已撤销始终允许：" + ToolCatalog.label(tool) + "。", false);
        } catch (Throwable t) {
            showPolicyStatus("撤销许可失败，请重试。", true);
        }
    }

    private void revokeSessionGrant(String tool) {
        sessionGrants.remove(tool);
        revokedSession.add(tool);
        refreshPolicyUi();
        showPolicyStatus("已撤销本会话许可，关闭设置页后生效。", false);
    }

    private void confirmRevokeAllGrants() {
        new AlertDialog.Builder(this)
                .setTitle("撤销全部许可？")
                .setMessage("将撤销所有“始终允许”许可，并清除当前会话的全部许可。")
                .setPositiveButton("撤销全部", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        try {
                            ToolPolicy p = PolicyStore.load(SettingsActivity.this);
                            PolicyStore.save(SettingsActivity.this,
                                    p.revokeAllPermanentGrants());
                            revokedSession.addAll(sessionGrants);
                            sessionGrants.clear();
                            clearAllSession = true;
                            refreshPolicyUi();
                            showPolicyStatus("已撤销全部许可。", false);
                        } catch (Throwable t) {
                            showPolicyStatus("撤销全部许可失败，请重试。", true);
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void confirmResetPolicy() {
        new AlertDialog.Builder(this)
                .setTitle("恢复默认权限与预算？")
                .setMessage("将恢复严格模式、超时 60 秒、每回合模型 24 次 / 工具 16 次，"
                        + "并清除全部单独规则、始终允许许可与当前会话许可。")
                .setPositiveButton("恢复默认", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        try {
                            ToolPolicy defaults = ToolPolicy.defaults();
                            PolicyStore.save(SettingsActivity.this, defaults);
                            revokedSession.addAll(sessionGrants);
                            sessionGrants.clear();
                            clearAllSession = true;
                            updatePolicyBudgetFields(defaults);
                            refreshPolicyUi();
                            showPolicyStatus("已恢复默认权限与预算。", false);
                        } catch (Throwable t) {
                            showPolicyStatus("恢复默认设置失败，请重试。", true);
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showPolicyStatus(String text, boolean error) {
        if (policyStatusView != null) {
            policyStatusView.setText(text);
            policyStatusView.setTextColor(error ? DANGER : ACCENT);
        }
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
            ModelProfile profile = readOptions();
            ModelConfigStore.save(this, baseUrl, model, tokens, enabled,
                    key.isEmpty() ? null : key, confirmKeyReuse);
            ProfileStore.save(this, profile);
            refreshPolicyUi();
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
