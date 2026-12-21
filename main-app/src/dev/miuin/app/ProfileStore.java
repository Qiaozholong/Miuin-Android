package dev.miuin.app;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import java.io.File;
import java.math.BigDecimal;
import java.util.*;

final class ProfileStore extends ContextWrapper {
    final String id;
    private final File dir;
    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("model_profiles_v1",0); }
    static String active(Context c) { return prefs(c).getString("active","legacy"); }
    static ProfileStore scope(Context c) {
        if (c instanceof ProfileStore) return (ProfileStore)c;
        return new ProfileStore(c,active(c));
    }
    ProfileStore(Context c,String id) {
        super(c);
        if (!ModelProfile.ID_PATTERN.matcher(id).matches()) throw new IllegalArgumentException("无效的配置编号");
        this.id=id;
        dir=id.equals("legacy")?c.getFilesDir():new File(c.getFilesDir(),"profile-"+id);
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory())
            throw new IllegalStateException("无法打开配置目录");
    }
    @Override public File getFilesDir() { return dir; }
    @Override public boolean deleteFile(String name) { return new File(dir,name).delete(); }
    static String alias(Context c) {
        String id=scope(c).id;
        return ModelConfigStore.KEY_ALIAS+(id.equals("legacy")?"":"_"+id);
    }
    static Set<String> ids(Context c) {
        Set<String> set=new TreeSet<>(prefs(c).getStringSet("ids", Collections.emptySet()));
        set.add("legacy");return set;
    }
    static ModelProfile options(Context c,String id) {
        String raw=prefs(c).getString("options-"+id,"");
        if (!raw.isEmpty()) {
            try {
                ModelProfile p=ModelProfile.fromMap(MiniJson.parseObject(raw));
                if (p!=null && id.equals(p.id)) return p;
            }
            catch (Exception ignored) { }
        }
        return new ModelProfile.Builder().id(id).name(id.equals("legacy")?"默认配置":"新配置")
                .includeUsage(false).build();
    }
    static void save(Context c,ModelProfile p) {
        Set<String> set=ids(c);set.add(p.id);
        prefs(c).edit().putStringSet("ids",set).putString("options-"+p.id,MiniJson.stringify(p.toMap())).apply();
    }
    static void remove(Context c,String id) throws Exception {
        if (id.equals("legacy")) throw new IllegalArgumentException();
        ProfileStore scoped=new ProfileStore(c,id);
        java.security.KeyStore ks=java.security.KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        ks.deleteEntry(alias(scoped));
        for(String name:new String[]{"miuin-model.json","miuin-model-secret.bin"}) {
            File file=new File(scoped.dir,name);
            if (file.exists() && !file.delete()) throw new java.io.IOException();
        }
        Set<String> set=ids(c);set.remove(id);
        SharedPreferences p=prefs(c);
        SharedPreferences.Editor edit=p.edit().putStringSet("ids",set).remove("options-"+id)
                .remove("in-"+id).remove("out-"+id).remove("cost-"+id).putString("active","legacy");
        if (id.equals(p.getString("summary",""))) edit.remove("summary");
        edit.apply();
    }
    static synchronized void account(Context c,ModelProfile profile,ModelClient.Response r) {
        if(!r.usageComplete || profile==null || !ids(c).contains(profile.id)) return;
        String id=profile.id;
        SharedPreferences p=prefs(c);
        SharedPreferences.Editor edit=p.edit().putLong("in-"+id,p.getLong("in-"+id,0)+r.inputTokens)
                .putLong("out-"+id,p.getLong("out-"+id,0)+r.outputTokens);
        if(profile.inputPrice!=null && profile.outputPrice!=null) {
            BigDecimal amount=profile.inputPrice.multiply(BigDecimal.valueOf(r.inputTokens))
                    .add(profile.outputPrice.multiply(BigDecimal.valueOf(r.outputTokens))).movePointLeft(6);
            edit.putString("cost-"+id,new BigDecimal(p.getString("cost-"+id,"0")).add(amount).toPlainString());
        }
        edit.apply();
    }
}
