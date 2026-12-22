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
        return state().enabled;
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
    static Set<String> domains(String input) throws WebException {
        Set<String> hosts=new TreeSet<>();
        for(String s:input.split("[,，\\s]+")) if(!s.isEmpty()) hosts.add(WebUrl.parseHostInput(s));
        return hosts;
    }
    void settings() {
        if (current == null && !closed) WebSettingsDialog.show(host, () -> {
            pause();
            ((MainActivity)host).evaluateWebSettingsChange();
        });
    }

    static WebPolicy state(Activity host, ModelConfigStore.Config cfg) {
        android.content.SharedPreferences prefs=host.getSharedPreferences("web06",0);
        return new WebPolicy(prefs.getInt("mode",1),prefs.getInt("provider",0),
                PolicyStore.load(host).mode==ToolPolicy.Mode.DISABLED,
                !prefs.getString("deny","").isEmpty(), cfg.enabled && cfg.hasKey, cfg.baseUrl, cfg.model);
    }

    WebPolicy state() { return state(host, ModelConfigStore.load(host)); }

    void toggle() {
        if (closed || current != null) return;
        WebPolicy previous = state();
        if (previous.mode != WebPolicy.OFF) {
            settings.edit().putInt("previousMode",previous.mode).putInt("mode",WebPolicy.OFF).apply();
            pause();
        } else if (!previous.blocked) {
            int restore = settings.getInt("previousMode",WebPolicy.ASK);
            if (restore == WebPolicy.AUTO || previous.provider == WebPolicy.DEEPSEEK) {
                AlertDialog d = new AlertDialog.Builder(host)
                        .setTitle("恢复自动联网？")
                        .setMessage(previous.provider == WebPolicy.DEEPSEEK
                                ? "DeepSeek 将自行搜索和阅读链接，无法逐次确认。可能产生额外模型用量。"
                                : "客户端会按已保存的规则联网，可能向搜索服务发送查询内容。")
                        .setPositiveButton("开启",(dialog,which)->{
                            if (closed || host.isFinishing()) return;
                            settings.edit().putInt("mode",WebPolicy.AUTO).apply();
                            ((MainActivity)host).evaluateWebSettingsChange();
                        }).setNegativeButton("取消",null).show();
                d.getButton(-1).setFilterTouchesWhenObscured(true);
                return;
            }
            settings.edit().putInt("mode",WebPolicy.ASK).apply();
        } else Toast.makeText(host,previous.reason,Toast.LENGTH_LONG).show();
        ((MainActivity)host).evaluateWebSettingsChange();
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
            WebPolicy route = state();
            if (!route.enabled || route.nativeWeb || (download && (policy.mode==ToolPolicy.Mode.READONLY
                    || policy.ruleFor("write_file")==ToolPolicy.Rule.BLOCK)))
                throw new WebException("当前权限不允许此联网操作。");
            Map<String,Object> args=MiniJson.parseObject(json);
            boolean brave=search && route.provider==WebPolicy.BRAVE;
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
