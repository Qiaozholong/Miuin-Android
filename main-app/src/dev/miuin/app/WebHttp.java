package dev.miuin.app;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import javax.net.ssl.*;

// Resolve once, validate every answer, connect to that exact address. No proxy,
// cookies, shared HTTP cache, implicit redirects or retries.
final class WebHttp {
    private volatile Socket socket;
    volatile boolean cancelled;
    void cancel() {
        cancelled = true;
        try { Socket s = socket; if (s != null) s.close(); } catch (IOException ignored) { }
    }

    String get(WebUrl url, String braveKey, int limit) throws IOException {
        InetAddress[] addresses = InetAddress.getAllByName(url.host);
        for (InetAddress ip : addresses) {
            if (!WebAddress.isPublic(ip)) throw new WebException("已阻止访问非公网地址。");
        }
        if (addresses.length == 0) throw new WebException("域名解析失败。");
        try (Socket raw = new Socket(Proxy.NO_PROXY)) {
            socket = raw;
            if (cancelled) throw new InterruptedIOException();
            raw.connect(new InetSocketAddress(addresses[0], 443), 8500);
            raw.setSoTimeout(10000);
            SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
            try (SSLSocket tls = (SSLSocket) factory.createSocket(raw, url.host, 443, true)) {
                SSLParameters params = tls.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("HTTPS");
                tls.setSSLParameters(params);
                tls.setSoTimeout(10000);
                tls.startHandshake();
                if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(url.host, tls.getSession()))
                    throw new WebException("HTTPS 主机验证失败。");
                String auth = "";
                if (braveKey != null) {
                    if (!url.host.equals("api.search.brave.com") || !braveKey.matches("[!-~]{1,512}"))
                        throw new WebException("请检查 Brave Search 密钥。");
                    auth = "X-Subscription-Token: " + braveKey + "\r\n";
                }
                String query = "GET " + url.pathAndQuery + " HTTP/1.1\r\nHost: " + url.host
                        + "\r\nUser-Agent: Mozilla/5.0 (Linux; Android 16) Miuin/0.9\r\n"
                        + "Accept: " + (braveKey == null ? "*/*" : "application/json")
                        + "\r\nAccept-Encoding: identity\r\n" + auth + "Connection: close\r\n\r\n";
                if (cancelled) throw new InterruptedIOException();
                tls.getOutputStream().write(query.getBytes(StandardCharsets.US_ASCII));
                return read(new BufferedInputStream(tls.getInputStream()), limit);
            }
        }
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder s = new StringBuilder();
        while (s.length() < 8192) {
            int c = in.read();
            if (c < 0) throw new EOFException();
            if (c == '\n') return s.toString().trim();
            s.append((char)c);
        }
        throw new WebException("网站响应头过长。");
    }

    static String read(InputStream in, int limit) throws IOException {
        String status = line(in);
        if (!status.matches("HTTP/1\\.[01] 200( .*)?")) {
            String code = status.matches("HTTP/1\\.[01] [0-9]{3}( .*)?") ? status.substring(9,12) : "";
            throw new WebException("网站未返回正文（HTTP " + code + "）。不跟随重定向，请检查网址、额度或验证要求。");
        }
        Map<String,String> headers = new HashMap<>();
        for (int i=0; ; i++) {
            String h = line(in);
            if (h.isEmpty()) break;
            int p = h.indexOf(':');
            if (p < 1 || i >= 100) throw new IOException();
            headers.put(h.substring(0,p).trim().toLowerCase(Locale.ROOT), h.substring(p+1).trim().toLowerCase(Locale.ROOT));
        }
        String type = headers.getOrDefault("content-type", "text/plain").split(";",2)[0].trim();
        if (!(type.startsWith("text/") || type.endsWith("json") || type.endsWith("xml")
                || type.equals("application/javascript") || type.equals("application/octet-stream")))
            throw new WebException("仅支持 UTF-8 文本。");
        String encoding = headers.getOrDefault("content-encoding","identity");
        if (!encoding.equals("identity")) throw new WebException("此网站不支持未压缩的文本响应。");
        String transfer = headers.getOrDefault("transfer-encoding","");
        boolean chunked = transfer.equals("chunked");
        if (!transfer.isEmpty() && !chunked) throw new IOException();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        try {
            for (int chunks=0;;chunks++) {
                if (chunks > 8192) throw new IOException();
                boolean eof = !chunked && !headers.containsKey("content-length");
                long left = chunked ? Long.parseLong(line(in).split(";",2)[0],16)
                        : eof ? limit + 1L : Long.parseLong(headers.get("content-length"));
                if (left < 0 || (!eof && left > limit - out.size())) throw new WebException("网页或文件超出大小限制。");
                if (left == 0) break;
                while (left > 0) {
                    int n = in.read(buf,0,(int)Math.min(left,buf.length));
                    if (n < 0 && eof) break;
                    if (n < 0) throw new EOFException();
                    if (n > limit - out.size()) throw new WebException("网页或文件超出大小限制。");
                    out.write(buf,0,n);
                    left -= n;
                }
                if (!chunked) break;
                if (!line(in).isEmpty()) throw new IOException();
            }
        } catch (NumberFormatException e) { throw new IOException(); }
        String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(out.toByteArray())).toString();
        if (text.indexOf('\0') >= 0) throw new WebException("仅支持 UTF-8 文本。");
        return text;
    }
}
