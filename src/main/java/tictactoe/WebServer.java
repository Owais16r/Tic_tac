package tictactoe;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A small HTTP/1.1 + WebSocket server written directly on java.net.ServerSocket.
 *
 *   accept loop  -> one worker thread per TCP connection
 *   HTTP         -> request line + headers + Content-Length body parsed by hand, one request per connection
 *   WebSocket    -> "Upgrade: websocket" on /ws is answered with the RFC 6455 handshake (101) and the
 *                   connection is handed to the {@link WsHandler}.
 */
public final class WebServer {
    public interface Handler { Response handle(Request req) throws Exception; }
    public interface WsHandler { void handle(WsSession session); }

    private static final int MAX_HEADER_BYTES = 16 * 1024;
    private static final int MAX_BODY_BYTES = 1_000_000;
    private static final int MAX_CONNECTIONS = 1500;

    private final int port;
    private final Path webDir;
    private final WsHandler wsHandler;
    private final boolean trustProxy;
    private final Metrics metrics;
    private final Map<String, Handler> routes = new HashMap<>();
    private final AtomicInteger active = new AtomicInteger();
    private ServerSocket server;
    private ExecutorService pool;
    private volatile boolean running;

    public WebServer(int port, Path webDir, WsHandler wsHandler, boolean trustProxy, Metrics metrics) {
        this.metrics = metrics;
        this.port = port;
        this.webDir = webDir.toAbsolutePath().normalize();
        this.wsHandler = wsHandler;
        this.trustProxy = trustProxy;
    }

    public void route(String method, String path, Handler h) { routes.put(method + " " + path, h); }

    public boolean trustProxy() { return trustProxy; }

    public void start() throws IOException {
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(port));
        pool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "conn");
            t.setDaemon(true);
            return t;
        });
        running = true;
        Thread acceptor = new Thread(this::acceptLoop, "acceptor");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    public int port() { return server.getLocalPort(); }

    public void stop() {
        running = false;
        try { server.close(); } catch (IOException ignored) {}
        if (pool != null) pool.shutdownNow();
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket s = server.accept();
                if (active.get() >= MAX_CONNECTIONS) { s.close(); continue; }
                active.incrementAndGet();
                pool.execute(() -> {
                    try { serve(s); } finally { active.decrementAndGet(); }
                });
            } catch (IOException e) {
                if (running) System.err.println("[server] accept failed: " + e.getMessage());
            } catch (RejectedExecutionException e) {
                return;
            }
        }
    }

    // -------------------------------------------------------------- per-connection
    private void serve(Socket socket) {
        boolean handedOver = false;
        try {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(15_000);
            InputStream in = new BufferedInputStream(socket.getInputStream(), 8192);
            OutputStream out = new BufferedOutputStream(socket.getOutputStream(), 8192);
            String ip = socket.getInetAddress().getHostAddress();

            Request req;
            try {
                req = readRequest(in, ip);
            } catch (HttpError e) {
                writeResponse(out, Response.error(e.status, e.getMessage()));
                return;
            }
            if (req == null) return;

            if (req.path.equals("/ws") && "websocket".equalsIgnoreCase(String.valueOf(req.header("upgrade")))) {
                handedOver = true;
                upgrade(socket, in, out, req);
                return;
            }

            Response res;
            try {
                res = dispatch(req);
            } catch (Exception e) {
                System.err.println("[server] handler error on " + req.method + " " + req.path + ": " + e);
                res = Response.error(500, "Internal server error");
            }
            writeResponse(out, res);
        } catch (SocketTimeoutException ignored) {
        } catch (IOException ignored) {
        } finally {
            if (!handedOver) try { socket.close(); } catch (IOException ignored) {}
        }
    }

    private Response dispatch(Request req) throws Exception {
        metrics.httpRequests.incrementAndGet();
        if (req.method.equals("OPTIONS")) return new Response(204, null, null);
        Handler h = routes.get(req.method + " " + req.path);
        if (h != null) return h.handle(req);
        if (req.method.equals("GET")) {
            if (req.path.equals("/")) return serveFile("index.html");
            if (req.path.equals("/favicon.ico")) return serveFile("static/icon.svg");
            if (req.path.equals("/manifest.webmanifest")) return serveFile("manifest.webmanifest");
            if (req.path.startsWith("/static/")) return serveFile("static/" + req.path.substring(8));
        }
        for (String k : routes.keySet()) {            // right path, wrong method -> 405
            if (k.endsWith(" " + req.path)) return Response.error(405, "Method not allowed");
        }
        return Response.error(404, "Not found");
    }

    // --------------------------------------------------------------- static files
    private Response serveFile(String rel) throws IOException {
        Path p = webDir.resolve(rel).normalize();
        if (!p.startsWith(webDir)) return Response.error(403, "Forbidden");     // path traversal guard
        if (!Files.isRegularFile(p)) return Response.error(404, "Not found");
        Response r = new Response(200, contentType(p.getFileName().toString()), Files.readAllBytes(p));
        r.headers.put("Cache-Control", "no-cache");
        return r;
    }

    private static String contentType(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".html")) return "text/html; charset=utf-8";
        if (n.endsWith(".css")) return "text/css; charset=utf-8";
        if (n.endsWith(".js")) return "application/javascript; charset=utf-8";
        if (n.endsWith(".json")) return "application/json; charset=utf-8";
        if (n.endsWith(".webmanifest")) return "application/manifest+json; charset=utf-8";
        if (n.endsWith(".svg")) return "image/svg+xml";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".ico")) return "image/x-icon";
        if (n.endsWith(".woff2")) return "font/woff2";
        return "application/octet-stream";
    }

    // ------------------------------------------------------------- HTTP parsing
    private static final class HttpError extends IOException {
        private static final long serialVersionUID = 1L;
        final int status;
        HttpError(int status, String m) { super(m); this.status = status; }
    }

    private Request readRequest(InputStream in, String ip) throws IOException {
        String line = readLine(in, 8192);
        if (line == null) return null;
        while (line.isEmpty()) { line = readLine(in, 8192); if (line == null) return null; } // tolerate leading CRLF
        String[] parts = line.split(" ");
        if (parts.length != 3 || !parts[2].startsWith("HTTP/1.")) throw new HttpError(400, "Malformed request line");

        Map<String, String> headers = new HashMap<>();
        int total = line.length();
        while (true) {
            String h = readLine(in, 8192);
            if (h == null) throw new HttpError(400, "Unexpected end of headers");
            if (h.isEmpty()) break;
            total += h.length();
            if (total > MAX_HEADER_BYTES) throw new HttpError(431, "Headers too large");
            int c = h.indexOf(':');
            if (c <= 0) throw new HttpError(400, "Malformed header");
            headers.put(h.substring(0, c).trim().toLowerCase(Locale.ROOT), h.substring(c + 1).trim());
        }
        if (headers.containsKey("transfer-encoding")) throw new HttpError(501, "Chunked bodies are not supported");
        byte[] body = new byte[0];
        String cl = headers.get("content-length");
        if (cl != null) {
            int len;
            try { len = Integer.parseInt(cl); } catch (NumberFormatException e) { throw new HttpError(400, "Bad Content-Length"); }
            if (len < 0) throw new HttpError(400, "Bad Content-Length");
            if (len > MAX_BODY_BYTES) throw new HttpError(413, "Body too large");
            body = in.readNBytes(len);
            if (body.length != len) throw new HttpError(400, "Truncated body");
        }
        return new Request(parts[0].toUpperCase(Locale.ROOT), parts[1], headers, body, ip);
    }

    private static String readLine(InputStream in, int max) throws IOException {
        StringBuilder sb = new StringBuilder();
        while (true) {
            int b = in.read();
            if (b < 0) return sb.length() == 0 ? null : sb.toString();
            if (b == '\n') {
                int n = sb.length();
                if (n > 0 && sb.charAt(n - 1) == '\r') sb.setLength(n - 1);
                return sb.toString();
            }
            sb.append((char) (b & 0xFF));
            if (sb.length() > max) throw new HttpError(431, "Line too long");
        }
    }

    // ---------------------------------------------------------------- responses
    private void writeResponse(OutputStream out, Response r) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(r.status).append(' ').append(Response.reason(r.status)).append("\r\n");
        Map<String, String> h = new LinkedHashMap<>(r.headers);
        h.put("Content-Length", String.valueOf(r.body.length));
        h.put("Connection", "close");
        h.put("Access-Control-Allow-Origin", "*");
        h.put("Access-Control-Allow-Headers", "Content-Type, Authorization");
        h.put("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        h.put("X-Content-Type-Options", "nosniff");
        h.put("Referrer-Policy", "no-referrer");
        h.put("X-Frame-Options", "DENY");
        h.put("Permissions-Policy", "camera=(), microphone=(), geolocation=()");
        h.put("Content-Security-Policy", "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
                + "img-src 'self' data:; connect-src 'self' ws: wss:; font-src 'self'; object-src 'none'; base-uri 'none'; "
                + "form-action 'self'; frame-ancestors 'none'");
        for (Map.Entry<String, String> e : h.entrySet()) sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
        sb.append("\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (r.status != 204) out.write(r.body);
        out.flush();
    }

    // ---------------------------------------------------------------- WebSocket
    private void upgrade(Socket socket, InputStream in, OutputStream out, Request req) throws IOException {
        String key = req.header("sec-websocket-key");
        String conn = String.valueOf(req.header("connection")).toLowerCase(Locale.ROOT);
        if (key == null || !conn.contains("upgrade") || !"13".equals(req.header("sec-websocket-version"))) {
            writeResponse(out, Response.error(400, "Bad WebSocket handshake"));
            socket.close();
            return;
        }
        String resp = "HTTP/1.1 101 Switching Protocols\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + Crypto.wsAccept(key.trim()) + "\r\n\r\n";
        out.write(resp.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
        socket.setSoTimeout(120_000);                       // clients ping every ~20 s
        WsSession session = new WsSession(socket, in, out, req.clientIp(trustProxy), metrics);
        metrics.wsConnectionsTotal.incrementAndGet();
        metrics.wsActive.incrementAndGet();
        try {
            wsHandler.handle(session);                      // blocks until the connection ends
        } finally {
            metrics.wsActive.decrementAndGet();
            session.close(1000, "");
        }
    }
}
