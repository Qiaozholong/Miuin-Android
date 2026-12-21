package dev.miuin.app;

import java.util.Map;

public final class ProfileTest {
    private static void check(boolean value) { if (!value) throw new AssertionError(); }
    public static void main(String[] args) throws Exception {
        check(ModelProfile.parseUnit("",0,2,"Temperature")==null);
        ModelProfile p=new ModelProfile.Builder().id("default").name("助手").temperature(0.2)
                .topP(0.8).reasoningEffort("low").includeUsage(true).maxCompletionTokens(true).build();
        p=ModelProfile.fromMap(MiniJson.parseObject(MiniJson.stringify(p.toMap())));
        String base="https://example.org/v1";
        check(ModelDirectory.endpoint(base+"/chat/completions").equals(base+"/models"));
        check(ModelDirectory.parse("{\"data\":[{\"id\":\"test\"},{\"id\":\"test\"}]}").length==1);
        ModelClient.Config config=new ModelClient.Config(base,"test",555,p);
        Map<String,Object> out=ModelClient.buildOpenAiRequest(
                "{\"messages\":[{\"role\":\"user\",\"content\":\"test\"}],\"tools\":[]}",config);
        check(out.get("temperature").equals(0.2) && out.get("top_p").equals(0.8));
        check(out.containsKey("stream_options") && out.get("reasoning_effort").equals("low"));
        check(out.get("max_completion_tokens").equals(555) && !out.containsKey("max_tokens"));
        try { p.toBuilder().temperature(3.0).build();throw new AssertionError(); }
        catch(IllegalArgumentException ok) { }
        System.out.println("PASS model parameters, profile round trip, model directory and bounds");
    }
}
