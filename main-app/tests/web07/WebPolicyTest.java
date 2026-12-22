package dev.miuin.app;

public final class WebPolicyTest {
    private static void check(boolean value) {
        if (!value) throw new AssertionError();
    }
    public static void main(String[] args) throws Exception {
        String official = "https://api.deepseek.com/v1";
        String model = "deepseek-flash";
        for (String url : new String[]{"https://api.deepseek.com", official + "/",
                official + "/chat/completions", "https://API.DEEPSEEK.COM:443/v1"}) {
            check(WebPolicy.supports(url, model));
        }
        for (String url : new String[]{"http://api.deepseek.com", official + "?alt",
                "https://api.deepseek.com.example.org", "https://api.deepseek.com:444/v1",
                "https://api.deepseek.com@other.org", "https://api.deepseek.com/beta", ""}) {
            check(!WebPolicy.supports(url, model));
        }
        int count=0;
        for(int m=0;m<3;m++) for(int p=0;p<3;p++) for(int flags=0;flags<32;flags++) {
            boolean disabled=(flags&1)!=0, deny=(flags&2)!=0, ready=(flags&4)!=0;
            WebPolicy state=new WebPolicy(m,p,disabled,deny,ready,
                    (flags&8)!=0 ? official : "https://example.org",
                    (flags&16)!=0 ? model : "other");
            boolean expected=flags==28 && p==2 && m==2;
            check(state.nativeWeb==expected);
            check(state.enabled==(expected || (!disabled && p!=2 && m!=0)));
            check(!state.json().contains("https://"));
            // The native gate, not any flags supplied by the web page, chooses the wire format.
            String base = (flags&8)!=0 ? official : "https://example.org";
            String id = (flags&16)!=0 ? model : "other";
            ModelClient.Config config = new ModelClient.Config(base,id,1024,null,state.nativeWeb);
            String request = "{\"messages\":[{\"role\":\"user\",\"content\":\"test\"}],"
                    + "\"nativeWeb\":true,\"web_search_options\":{},\"tools\":[]}";
            String json = MiniJson.stringify(ModelClient.buildOpenAiRequest(request,config));
            check(json.contains("deepseek_web_search")==expected);
            check(json.contains("deepseek_read_url")==expected);
            check(!json.contains("web_search_options"));
            count++;
        }
        System.out.println("PASS " + count + " web permission combinations and exact endpoints");
    }
}
