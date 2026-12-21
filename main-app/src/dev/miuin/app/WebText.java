package dev.miuin.app;

import java.util.*;
import java.util.regex.*;

final class WebText {
    static boolean isInvisibleFormat(char c) {
        return Character.getType(c) == Character.FORMAT || c == '\u2028' || c == '\u2029';
    }
    static String cap(String text, int max) {
        if (text.length() <= max) return text;
        return text.substring(0,Character.isHighSurrogate(text.charAt(max-1)) ? max-1 : max);
    }
    static String clean(String html) {
        String lower = html.toLowerCase(Locale.US);
        StringBuilder out = new StringBuilder();
        for (int i=0; i<html.length();) {
            if (html.charAt(i)!='<') { out.append(html.charAt(i++)); continue; }
            int end = html.indexOf('>',i);
            if (end < 0) break;
            String tag = html.substring(i+1,end).trim().split("\\s",2)[0].toLowerCase(Locale.US);
            i = end+1;
            if (tag.equals("script") || tag.equals("style") || tag.equals("noscript")) {
                int j = lower.indexOf("</"+tag+">",i);
                if (j < 0) break;
                i = j+tag.length()+3;
            }
            out.append(' ');
        }
        return entities(out.toString()).replaceAll("\\s+"," ").trim();
    }
    private static String entities(String s) {
        return s.replace("&quot;","\"").replace("&#39;","'").replace("&#x27;","'")
                .replace("&lt;","<").replace("&gt;",">").replace("&nbsp;"," ").replace("&amp;","&");
    }
    static String field(String s, String tag) {
        Matcher m=Pattern.compile("(?is)<"+tag+"\\b[^>]*>(.*?)</"+tag+">").matcher(s);
        return m.find()?cap(clean(m.group(1)),180):"";
    }
    static Map<String,Object> page(WebUrl url, String s) {
        boolean html=Pattern.compile("(?i)<(?:html|body|title|p|div|article|script)\\b").matcher(s).find();
        String body=html?clean(s):s;
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("title",html?field(s,"title"):url.host);
        result.put("url",url.normalized);
        result.put("text",cap(body,7000));
        result.put("truncated",body.length()>7000);
        return result;
    }
    private static void add(List<Object> list, String href, String title, String snippet) {
        try {
            WebUrl u=WebUrl.parse(href);
            Map<String,Object> item=new LinkedHashMap<>();
            item.put("url",u.normalized);
            item.put("title",cap(clean(title),140));
            item.put("snippet",cap(clean(snippet),300));
            list.add(item);
        } catch (WebException ignored) { }
    }
    static Map<String,Object> search(String body, boolean brave) throws Exception {
        List<Object> results=new ArrayList<>();
        if (brave) {
            Object web=MiniJson.parseObject(body).get("web");
            Object rows=web instanceof Map ? ((Map<?,?>)web).get("results"):null;
            if (rows instanceof List) for (Object item:(List<?>)rows) {
                if (!(item instanceof Map)) continue;
                Map<?,?> m=(Map<?,?>)item;
                add(results,String.valueOf(m.get("url")),String.valueOf(m.get("title")),
                        m.get("description") instanceof String?(String)m.get("description"):"");
                if (results.size()>=6) break;
            }
        } else {
            Matcher link=Pattern.compile("(?is)<a\\s+([^>]{1,4096})>").matcher(body);
            Pattern href=Pattern.compile("(?i)\\bhref=[\"']([^\"']+)[\"']");
            while (link.find() && results.size()<6) {
                if (!link.group(1).contains("result__a")) continue;
                Matcher attr=href.matcher(link.group(1));
                if (!attr.find()) continue;
                String url=entities(attr.group(1));
                if (url.startsWith("//")) url="https:"+url;
                if (url.startsWith("https://duckduckgo.com/l/") || url.startsWith("/l/")) {
                    Matcher m=Pattern.compile("[?&]uddg=([^&]+)").matcher(url);
                    if (!m.find()) continue;
                    url=WebUrl.decodeQueryValue(m.group(1));
                }
                int end=body.indexOf("</a>",link.end());
                if (end<0) break;
                String next=body.substring(end,Math.min(end+4096,body.length()));
                Matcher snippet=Pattern.compile("(?is)result__snippet[^>]*>(.*?)</a>").matcher(next);
                add(results,url,body.substring(link.end(),end),snippet.find()?snippet.group(1):"");
            }
        }
        if (results.isEmpty()) throw new WebException("没有可用结果，可能是服务限流或验证页面。可换关键词或切换搜索服务。");
        return Collections.singletonMap("results",results);
    }
}
