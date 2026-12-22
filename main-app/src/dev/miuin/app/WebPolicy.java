package dev.miuin.app;

import java.util.LinkedHashMap;
import java.util.Map;

/** Pure routing policy. No JS-provided flags can opt a request into server tools. */
final class WebPolicy {
    static final int OFF = 0, ASK = 1, AUTO = 2;
    static final int DUCK = 0, BRAVE = 1, DEEPSEEK = 2;
    final int mode;
    final int provider;
    final String reason;
    final boolean blocked;
    final boolean enabled;
    final boolean nativeWeb;

    WebPolicy(int mode, int provider, boolean disabled, boolean hasDeniedDomains,
              boolean modelReady, String baseUrl, String model) {
        this.mode = mode;
        this.provider = provider;
        String error = "";
        if (disabled) error = "工具已全局禁用，请先调整工具权限。";
        else if (mode < OFF || mode > AUTO || provider < DUCK || provider > DEEPSEEK)
            error = "请重新选择联网模式和搜索服务。";
        else if (mode != OFF && provider == DEEPSEEK) {
            if (mode != AUTO) error = "逐次询问请使用 DuckDuckGo 或 Brave。";
            else if (hasDeniedDomains) error = "域名拒绝列表已生效，请使用客户端搜索。";
            else if (!modelReady || !supports(baseUrl, model))
                error = "原生联网需要启用官方 DeepSeek 服务与 deepseek-flash 模型。";
        }
        reason = error;
        blocked = !error.isEmpty();
        enabled = !blocked && mode != OFF;
        nativeWeb = enabled && provider == DEEPSEEK;
    }

    static boolean supports(String baseUrl, String model) {
        return DeepSeekWebTools.isAllowedTarget(baseUrl, model);
    }

    String json() {
        Map<String,Object> m = new LinkedHashMap<>();
        m.put("enabled", enabled);
        m.put("mode", mode == AUTO ? "auto" : mode == ASK ? "ask" : "off");
        m.put("provider", provider == DEEPSEEK ? "deepseek" : provider == BRAVE ? "brave" : "duckduckgo");
        m.put("nativeWeb", nativeWeb);
        m.put("blocked", blocked);
        m.put("reason", reason);
        return MiniJson.stringify(m);
    }
}
