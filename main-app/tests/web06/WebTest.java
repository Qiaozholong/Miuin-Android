package dev.miuin.app;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;

public final class WebTest {
    private static void check(boolean b) { if(!b) throw new AssertionError(); }
    private static String read(String raw) throws Exception {
        return WebHttp.read(new ByteArrayInputStream(raw.getBytes(StandardCharsets.UTF_8)),64);
    }
    public static void main(String[] args) throws Exception {
        for(String bad:new String[]{"http://example.org","https://localhost","https://192.168.1.10",
                "https://a.example.org:8080/","https://x@example.org","https://abc.local/","https://example.org/\r\n"}) {
            if (bad.endsWith("\n")) bad+="x";
            try { WebUrl.parse(bad); throw new AssertionError(bad); } catch(WebException ok) { }
        }
        for(String bad:new String[]{"127.0.0.1","::1","169.254.169.254","192.168.0.1","10.0.0.1","fd00::1","0.0.0.0"})
            check(!WebAddress.isPublic(InetAddress.getByName(bad)));
        check(WebAddress.isPublic(InetAddress.getByName("1.1.1.1")));
        String ok="HTTP/1.1 200 OK\r\n";
        check(read(ok+"Transfer-Encoding: chunked\r\n\r\n2\r\n42\r\n0\r\n\r\n").equals("42"));
        for(String bad:new String[]{"HTTP/1.1 302 Found\r\n",ok+"Content-Length: 100\r\n\r\n",
                ok+"Content-Type: image/jpeg\r\n\r\n",ok+"Content-Length: 2\r\n\r\n1"}) {
            try { read(bad); throw new AssertionError(); } catch(IOException expected) { }
        }
        String source="https://example.org/info";
        String html="<a class=\"result__a\" href=\"//duckduckgo.com/l/?uddg=https%3A%2F%2Fexample.org%2Finfo&amp;v=1\">测试</a><a class=\"result__snippet\">说明</a>";
        String result=MiniJson.stringify(WebText.search(html,false));
        check(result.contains(source)&&result.contains("说明"));
        check(MiniJson.stringify(WebText.search("{\"web\":{\"results\":[{\"title\":\"test\",\"url\":\""+source+"\"}]}}",true)).contains(source));
        check(WebText.clean("<style>abc</style><p>hi</p><script>bad</script>").equals("hi"));
        check(WebText.page(WebUrl.parse(source),"if (a < b) a++;").get("text").equals("if (a < b) a++;"));
        System.out.println("PASS public URL, DNS, response limits, HTML, DuckDuckGo and Brave fixtures");
    }
}
