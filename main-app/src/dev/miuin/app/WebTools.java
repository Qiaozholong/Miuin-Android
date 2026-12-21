package dev.miuin.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.view.WindowManager;
import android.widget.*;
import java.util.*;
import java.util.concurrent.*;
import java.nio.charset.StandardCharsets;

final class WebTools {
    interface Callback { void success(String id,String jsonObject); void error(String id,String safeMessage); }
    private final Activity host;
    private final RuntimeClient runtime;
    private final Callback cb;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final ExecutorService network=Executors.newSingleThreadExecutor();
    private final Set<String> used=new HashSet<>();
    private final ArrayDeque<Long> recent=new ArrayDeque<>();
    private volatile boolean closed;
    private volatile WebHttp current;
    private String currentId;
    private AlertDialog approval;
    private final android.content.SharedPreferences settings;
    private String cachedUrl, cachedResult;
    private long cachedAt;

    WebTools(Activity activity, RuntimeClient runtime, Callback cb) {
        host=activity; this.runtime=runtime; this.cb=cb;
        settings=activity.getSharedPreferences("web06",0);
    }
    boolean enabled() {
        return settings.getInt("mode",1)!=0 && PolicyStore.load(host).mode!=ToolPolicy.Mode.DISABLED;
    }
    void cancel(String id) {
        if (id==null || !id.equals(currentId)) return;
        WebHttp call=current;
        current=null;
        currentId=null;
        if (approval!=null) { approval.dismiss(); approval=null; }
        if (call!=null) call.cancel();
        runtime.cancelWorkspace(id);
        cb.error(id,"联网操作已取消。");
    }
    void pause() { cancel(currentId); cachedUrl=null; cachedResult=null; }
    void close() { closed=true; pause(); network.shutdownNow(); }
    private void fail(String id,String message) {
        if (!id.equals(currentId)) return;
        currentId=null; current=null; approval=null;
        cb.error(id,message);
    }
    private static Set<String> domains(String input) throws WebException {
        Set<String> hosts=new TreeSet<>();
        for(String s:input.split("[,，\\s]+")) if(!s.isEmpty()) hosts.add(WebUrl.parseHostInput(s));
        return hosts;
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
    void settings() {
        if (current!=null || closed) return;
        ScrollView scroll=new ScrollView(host);
        LinearLayout l=new LinearLayout(host); l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(44,20,44,24); scroll.addView(l);
        Spinner mode=select(l,new String[]{"关闭联网","逐次询问","自动联网（包括发送搜索词）"},settings.getInt("mode",1));
        Spinner provider=select(l,new String[]{"DuckDuckGo 网页搜索 · 免密钥","Brave Search API · 自备密钥"},settings.getInt("provider",0));
        TextView tips=new TextView(host);
        tips.setText("搜索词会发给所选服务，网页内容可能传给模型。免密钥搜索可能受限，不自动切换服务。下载仅支持 64 KiB 内的 UTF-8 文本，每次确认。仅允许 HTTPS，不跟随跳转。");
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
        AlertDialog dialog=new AlertDialog.Builder(host).setTitle("联网与搜索").setView(scroll)
                .setPositiveButton("保存",null).setNegativeButton("取消",null).create();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
        dialog.getButton(-1).setFilterTouchesWhenObscured(true);
        dialog.getButton(-1).setOnClickListener(v -> {
            try {
                String a=android.text.TextUtils.join("\n",domains(allow.getText().toString()));
                String d=android.text.TextUtils.join("\n",domains(deny.getText().toString()));
                String secret=key.getText().toString().trim();
                if (clear.isChecked()) secret="";
                if (!secret.isEmpty() && !secret.matches("[!-~]{1,512}")) throw new WebException("密钥格式无效。");
                android.content.SharedPreferences.Editor edit=settings.edit();
                if (!secret.isEmpty() || clear.isChecked()) {
                    HistoryStore.SEARCH.write(host,MiniJson.stringify(Collections.singletonMap("key",secret)));
                    edit.putBoolean("saved",!secret.isEmpty());
                }
                edit.putInt("mode",mode.getSelectedItemPosition()).putInt("provider",provider.getSelectedItemPosition())
                        .putString("allow",a).putString("deny",d).apply();
                cachedUrl=null;cachedResult=null;
                dialog.dismiss();
                ((MainActivity)host).evaluateWebSettingsChange();
            } catch(Exception e) { Toast.makeText(host,"无法保存，请检查域名和密钥。",Toast.LENGTH_LONG).show(); }
        });
    }
    private String string(Map<String,Object> args,String key) throws WebException {
        Object v=args.get(key);
        if (!(v instanceof String) || ((String)v).trim().isEmpty()
                || ((String)v).matches("(?s).*[\\p{Cc}\\p{Cf}].*")) throw new WebException("联网参数无效。");
        return (String)v;
    }
    void request(String id,String session,String tool,String json) {
        if (closed || current!=null || used.size()>=2048 || !used.add(id)) {
            cb.error(id,"联网任务繁忙或请求重复。");return;
        }
        boolean search="web_search".equals(tool), download="download_file".equals(tool);
        try {
            ToolPolicy policy=PolicyStore.load(host);
            if (!enabled() || (download && (policy.mode==ToolPolicy.Mode.READONLY
                    || policy.ruleFor("write_file")==ToolPolicy.Rule.BLOCK)))
                throw new WebException("当前权限不允许此联网操作。");
            Map<String,Object> args=MiniJson.parseObject(json);
            boolean brave=search && settings.getInt("provider",0)==1;
            String q=search?string(args,"query"):"";
            if (q.length()>256) throw new WebException("搜索词过长。");
            String path=download?string(args,"path"):"";
            if (download && !ToolArgumentValidator.isValidPath(path,false)) throw new WebException("工作区路径无效。");
            String base=brave?"https://api.search.brave.com/res/v1/web/search?count=6&q=":"https://html.duckduckgo.com/html/?q=";
            WebUrl url=WebUrl.parse(search?base+WebUrl.encodeQueryValue(q):string(args,"url"));
            if (domains(settings.getString("deny","")).contains(url.host)) throw new WebException("该域名已被拒绝。");
            boolean ask=download || (settings.getInt("mode",1)==1 &&
                    !domains(settings.getString("allow","")).contains(url.host));
            currentId=id;
            WebHttp call=new WebHttp();current=call;
            Runnable start=()->start(id,call,url,search,brave,download,path);
            if (!ask) { start.run(); return; }
            String message=(search?"搜索词\n"+q+"\n发送至 "+url.host:url.normalized)
                    +(download?"\n新建 /workspace/"+path+"（UTF-8，最大 64 KiB）":"")
                    +"\n结果可能发给当前模型服务。";
            approval=new AlertDialog.Builder(host).setTitle(download?"允许下载到工作区？":search?"允许联网搜索？":"允许读取网页？")
                    .setMessage(message).setPositiveButton("仅本次允许",(d,w)->start.run())
                    .setNegativeButton("拒绝",(d,w)->fail(id,"已拒绝联网请求。"))
                    .setOnCancelListener(d->fail(id,"已取消联网请求。")).show();
            approval.getButton(-1).setFilterTouchesWhenObscured(true);
        } catch(Exception e) {
            if(id.equals(currentId)){current=null;currentId=null;}
            cb.error(id,e instanceof WebException?e.getMessage():"联网参数无效。");
        }
    }
    private void start(String id,WebHttp call,WebUrl url,boolean search,boolean brave,boolean download,String path) {
        if (current!=call || closed) return;
        approval=null;
        long now=SystemClock.elapsedRealtime();
        while (!recent.isEmpty() && now-recent.peekFirst()>60000) recent.removeFirst();
        if (recent.size()>=20) {fail(id,"每分钟最多 20 次联网操作。");return;}
        recent.add(now);
        String cacheKey=(search?"search:":"fetch:")+url.normalized;
        if (!download && cacheKey.equals(cachedUrl) && now-cachedAt<60000) {
            current=null; currentId=null; cb.success(id,cachedResult);return;
        }
        main.postDelayed(()->{if(current==call)cancel(id);},30000);
        network.execute(()->{
            try {
                String key=null;
                if (brave) {
                    String data=HistoryStore.SEARCH.read(host);
                    if (!data.isEmpty()) key=(String)MiniJson.parseObject(data).get("key");
                    if (key==null || key.isEmpty()) throw new WebException("请在联网设置填写 Brave Search 密钥。");
                }
                String body=call.get(url,key,download?65536:1048576);
                if (call.cancelled) return;
                Map<String,Object> output;
                if (download) {
                    Map<String,Object> args=new LinkedHashMap<>();args.put("path",path);args.put("text",body);
                    if (call.cancelled) return;
                    runtime.workspace(id,"write_file",MiniJson.stringify(args),25);
                    output=new LinkedHashMap<>();output.put("path",path);output.put("size",body.getBytes(StandardCharsets.UTF_8).length);
                } else output=search?WebText.search(body,brave):WebText.page(url,body);
                String result=MiniJson.stringify(output);
                if (result.getBytes(StandardCharsets.UTF_8).length>32768) throw new WebException("联网结果过大，请缩小范围。");
                main.post(()->{
                    if (current!=call) return;
                    current=null;currentId=null;
                    if (!download) {cachedUrl=cacheKey;cachedAt=SystemClock.elapsedRealtime();cachedResult=result;}
                    cb.success(id,result);
                });
            } catch(Exception e) {
                String message=e instanceof WebException?e.getMessage():download?"下载失败，请检查网络、文本编码、Runtime 和目标路径。":"联网失败，请检查网络、网址或搜索服务。";
                main.post(()->fail(id,message));
            }
        });
    }
}
