package tictactoe;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/** An HTTP response to be serialised by {@link WebServer}. */
public final class Response {
    public final int status;
    public final Map<String, String> headers = new LinkedHashMap<>();
    public final byte[] body;

    public Response(int status, String contentType, byte[] body) {
        this.status = status;
        this.body = body == null ? new byte[0] : body;
        if (contentType != null) headers.put("Content-Type", contentType);
    }

    public static Response json(int status, Object o) {
        return new Response(status, "application/json; charset=utf-8", Json.stringify(o).getBytes(StandardCharsets.UTF_8));
    }

    public static Response ok(Object o) { return json(200, o); }

    public static Response error(int status, String message) {
        return json(status, Json.obj("success", false, "message", message));
    }

    public static Response text(int status, String contentType, String s) {
        return new Response(status, contentType, s.getBytes(StandardCharsets.UTF_8));
    }

    public static String reason(int status) {
        switch (status) {
            case 101: return "Switching Protocols";
            case 200: return "OK";
            case 204: return "No Content";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 408: return "Request Timeout";
            case 413: return "Payload Too Large";
            case 429: return "Too Many Requests";
            case 431: return "Request Header Fields Too Large";
            case 500: return "Internal Server Error";
            case 501: return "Not Implemented";
            default: return "Status";
        }
    }
}
