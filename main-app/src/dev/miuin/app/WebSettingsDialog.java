package dev.miuin.app;

import android.app.Activity;
import java.util.Collections;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.text.InputType;
import android.view.WindowManager;
import android.widget.*;
import static dev.miuin.app.WebTools.domains;

final class WebSettingsDialog {
    private final Activity host;
    private final SharedPreferences settings;
    private WebSettingsDialog(Activity activity) {
        host = activity;
        settings = activity.getSharedPreferences("web06",0);
    }

    static void show(Activity host, Runnable changed) {
        new WebSettingsDialog(host).open(changed);
    }
    private EditText entry(LinearLayout l, String hint,String text) {
        EditText e=new EditText(host); e.setHint(hint); e.setText(text);
        e.setTextSize(15); l.addView(e); return e;
    }
    private Spinner select(LinearLayout l,String[] names, int selected) {
        Spinner s=new Spinner(host);
        s.setAdapter(new ArrayAdapter<>(host,android.R.layout.simple_spinner_dropdown_item,names));
        s.setSelection(selected);
        l.addView(s);
        return s;
    }
    private void open(Runnable changed) {
        ScrollView scroll=new ScrollView(host);
        LinearLayout l=new LinearLayout(host); l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(44,20,44,24); scroll.addView(l);
        TextView modeLabel=new TextView(host);
        modeLabel.setText("联网权限（不影响普通模型对话）");
        l.addView(modeLabel);
        Spinner mode=select(l,new String[]{"关闭联网","逐次询问","自动联网（包括发送搜索词）"},settings.getInt("mode",1));
        TextView serviceLabel=new TextView(host);
        serviceLabel.setText("搜索服务");
        l.addView(serviceLabel);
        Spinner provider=select(l,new String[]{"DuckDuckGo 网页搜索 · 免密钥","Brave Search API · 自备密钥","DeepSeek 原生 · 复用模型密钥"},settings.getInt("provider",0));
        TextView nativeNote = new TextView(host);
        nativeNote.setText("DeepSeek 原生仅支持官方 deepseek-flash 和自动联网。搜索和阅读在服务端执行，无法逐次询问或限制域名，可能增加模型费用。不会调用单独计费的 Search / Fetch API。");
        l.addView(nativeNote);
        TextView tips=new TextView(host);
        tips.setText("客户端模式下搜索词会发给所选服务，网页内容可能传给模型。免密钥搜索可能受限，不自动切换服务。下载仅支持 64 KiB 内的 UTF-8 文本，每次确认。仅允许 HTTPS，不跟随跳转。");
        l.addView(tips);
        EditText key=entry(l,settings.getBoolean("saved",false)?"已保存 Brave 密钥，留空保留":"Brave Search API Key","");
        key.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);
        key.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO);
        CheckBox clear=new CheckBox(host);clear.setText("清除已保存的搜索密钥");l.addView(clear);
        TextView rules=new TextView(host);
        rules.setText("每行一个完整域名。拒绝优先。信任列表在询问模式下免确认，自动模式允许所有未拒绝的公网域名。");
        l.addView(rules);
        EditText allow=entry(l,"信任域名",settings.getString("allow",""));
        EditText deny=entry(l,"拒绝域名",settings.getString("deny",""));
        provider.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, android.view.View view, int index, long id) {
                boolean nativeWeb = index == WebPolicy.DEEPSEEK;
                int secretVisibility = index == WebPolicy.BRAVE ? android.view.View.VISIBLE : android.view.View.GONE;
                nativeNote.setVisibility(nativeWeb ? android.view.View.VISIBLE : android.view.View.GONE);
                tips.setVisibility(nativeWeb ? android.view.View.GONE : android.view.View.VISIBLE);
                key.setVisibility(secretVisibility);
                clear.setVisibility(secretVisibility);
                allow.setVisibility(nativeWeb ? android.view.View.GONE : android.view.View.VISIBLE);
                rules.setText(nativeWeb ? "拒绝列表有内容时原生联网不可用。如需限制域名，请用客户端搜索。"
                        : "每行一个完整域名。拒绝优先。信任列表在询问模式下免确认，自动模式允许所有未拒绝的公网域名。");
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        AlertDialog dialog=new AlertDialog.Builder(host).setTitle("联网与搜索").setView(scroll)
                .setPositiveButton("保存",null).setNegativeButton("取消",null).create();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
        dialog.getButton(-1).setFilterTouchesWhenObscured(true);
        dialog.getButton(-1).setOnClickListener(v -> {
            try {
                String a=android.text.TextUtils.join("\n",domains(allow.getText().toString()));
                String d=android.text.TextUtils.join("\n",domains(deny.getText().toString()));
                int selected=mode.getSelectedItemPosition();
                int service=provider.getSelectedItemPosition();
                if (service==WebPolicy.DEEPSEEK && selected!=WebPolicy.OFF) {
                    if (selected!=WebPolicy.AUTO || !d.isEmpty()) {
                        Toast.makeText(host,"原生联网需要自动模式且无拒绝域名。逐次询问请选 DuckDuckGo 或 Brave。",Toast.LENGTH_LONG).show();
                        return;
                    }
                }
                String secret=key.getText().toString().trim();
                if (clear.isChecked() || service!=WebPolicy.BRAVE) secret="";
                if (!secret.isEmpty() && !secret.matches("[!-~]{1,512}")) throw new WebException("密钥格式无效。");
                android.content.SharedPreferences.Editor edit=settings.edit();
                if (service==WebPolicy.BRAVE && (!secret.isEmpty() || clear.isChecked())) {
                    HistoryStore.SEARCH.write(host,MiniJson.stringify(Collections.singletonMap("key",secret)));
                    edit.putBoolean("saved",!secret.isEmpty());
                }
                if (selected!=WebPolicy.OFF) edit.putInt("previousMode",selected);
                edit.putInt("mode",selected).putInt("provider",service)
                        .putString("allow",a).putString("deny",d).apply();
                dialog.dismiss();
                changed.run();
            } catch(Exception e) { Toast.makeText(host,"无法保存，请检查域名和密钥。",Toast.LENGTH_LONG).show(); }
        });
    }
}
