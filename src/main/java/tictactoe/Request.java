package tictactoe;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** A parsed HTTP/1.1 request. */
public final class Request {
    public final String method;
    public final String path;
    public final Map<String, String> query;
    public final Map<String, String> headers;   // lower-case names
    public final byte[] body;
    public final String remoteIp;

    public Request(String method, String target, Map<String, String> headers, byte[] body, String remoteIp) {
        this.method = method;
        int q = target.indexOf('?');
        this.path = q < 0 ? target : target.substring(0, q);
        this.query = parseQuery(q < 0 ? "" : target.substring(q + 1));
        this.headers = headers;
        this.body = body;
        this.remoteIp = remoteIp;
    }

    public String header(String name) { return headers.get(name.toLowerCase(Locale.ROOT)); }

    public String bodyString() { return new String(body, StandardCharsets.UTF_8); }

    /** The caller's IP; honours X-Forwarded-For only when the server runs behind a trusted proxy. */
    public String clientIp(boolean trustProxy) {
        if (trustProxy) {
            String xff = header("x-forwarded-for");
            if (xff != null && !xff.isBlank()) return xff.split(",")[0].trim();
        }
        return remoteIp;
    }

    private static Map<String, String> parseQuery(String qs) {
        Map<String, String> m = new LinkedHashMap<>();
        if (qs.isEmpty()) return m;
        for (String pair : qs.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            try {
                String k = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
                String v = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                m.put(k, v);
            } catch (IllegalArgumentException ignored) {}
        }
        return m;
    }
}
