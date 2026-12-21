package dev.miuin.app;

import java.io.*;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.*;
import javax.net.ssl.HttpsURLConnection;

final class ModelDirectory {
    static String endpoint(String base) {
        String url=ModelEndpoint.buildChatCompletionsUrl(base);
        return url.substring(0,url.length()-"/chat/completions".length())+"/models";
    }
    static String[] parse(String json) throws Exception {
        Object data=MiniJson.parseObject(json).get("data");
        Set<String> ids=new TreeSet<>();
        if(data instanceof List) for(Object row:(List<?>)data) {
            if(!(row instanceof Map)) continue;
            Object id=((Map<?,?>)row).get("id");
            if(id instanceof String && ModelEndpoint.isValidModelName((String)id)) ids.add((String)id);
            if(ids.size()>=500)break;
        }
        if(ids.isEmpty()) throw new IOException();
        return ids.toArray(new String[0]);
    }
    static String[] fetch(String base,String key) throws Exception {
        ModelConfigStore.validateKey(key);
        HttpsURLConnection c=(HttpsURLConnection)new URL(endpoint(base)).openConnection();
        c.setConnectTimeout(8000);c.setReadTimeout(12000);
        c.setInstanceFollowRedirects(false);c.setUseCaches(false);
        c.setRequestProperty("Authorization","Bearer "+key);
        c.setRequestProperty("Accept","application/json");
        try {
            if(c.getResponseCode()!=200) throw new IOException();
            try(InputStream in=c.getInputStream()) {
                ByteArrayOutputStream bytes=new ByteArrayOutputStream();
                byte[] buf=new byte[4096];
                int n;
                while((n=in.read(buf))!=-1) {
                    if(bytes.size()+n>512*1024)throw new IOException();
                    bytes.write(buf,0,n);
                }
                return parse(new String(bytes.toByteArray(),StandardCharsets.UTF_8));
            }
        } finally { c.disconnect(); }
    }
}
