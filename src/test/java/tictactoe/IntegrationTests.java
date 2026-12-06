package tictactoe;

import com.sun.net.httpserver.HttpServer;

import java.io.*;
import java.net.*;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import static tictactoe.TestKit.*;

/** Boots the real server and talks to it over real TCP sockets (HTTP + hand-rolled WebSocket client). */
final class IntegrationTests {

    // ====================================================================== environment
    static final AtomicInteger IP_SEQ = new AtomicInteger(1);

    static final class Env implements AutoCloseable {
        final App app;
        final int port;
        final Path dir;
        final MockGemini mock;
        final String base;

        Env(Map<String, String> extra, MockGemini mock, Path existingDir) throws Exception {
            this.dir = existingDir != null ? existingDir : Files.createTempDirectory("ttt-int");
            this.mock = mock;
            StringBuilder env = new StringBuilder();
            env.append("PORT=0\nDATA_DIR=").append(dir.resolve("data")).append("\nWEB_DIR=").append(Path.of("web").toAbsolutePath()).append('\n');
            env.append("TRUST_PROXY=true\nADMIN_PASSWORD=adminpass1\nTURN_SECONDS=10\nRECONNECT_GRACE_SECONDS=30\n");
            if (mock != null) env.append("GEMINI_API_KEY=test-key-123\nGEMINI_BASE_URL=http://127.0.0.1:").append(mock.port()).append('\n');
            Map<String, String> m = new LinkedHashMap<>(extra);
            for (Map.Entry<String, String> e : m.entrySet()) env.append(e.getKey()).append('=').append(e.getValue()).append('\n');
            Path envFile = dir.resolve(".env." + System.nanoTime());
            Files.writeString(envFile, env.toString());
            app = new App(new Config(envFile));
            app.start();
            port = app.server.port();
            base = "http://127.0.0.1:" + port;
        }

        Env() throws Exception { this(Map.of(), null, null); }

        String register(String name) throws Exception {
            String ip = nextIp();
            Res r = http("POST", base + "/register", Json.obj("username", name, "password", "secret-" + name), null, ip);
            eq(200, r.status, "register " + name + ": " + r.raw);
            Res l = http("POST", base + "/login", Json.obj("username", name, "password", "secret-" + name), null, ip);
            eq(200, l.status, "login " + name + ": " + l.raw);
            return (String) l.map().get("access_token");
        }

        Res get(String path, String token) throws Exception { return http("GET", base + path, null, token, nextIp()); }
        Res post(String path, Object body, String token) throws Exception { return http("POST", base + path, body, token, nextIp()); }

        Ws ws(String token) throws Exception {
            Ws w = new Ws(port);
            w.send(Json.obj("type", "auth", "token", token));
            w.next(m -> "auth_ok".equals(m.get("type")), 3000);
            return w;
        }

        @Override public void close() { app.stop(); if (mock != null) mock.stop(); }
    }

    static String nextIp() { return "10.1." + (IP_SEQ.get() / 250) + "." + (IP_SEQ.getAndIncrement() % 250 + 1); }

    // ====================================================================== HTTP helpers
    static final HttpClient HTTP = HttpClient.newHttpClient();

    static final class Res {
        final int status; final String raw; Object parsed;
        Res(int s, String raw) { status = s; this.raw = raw; }
        Map<String, Object> map() { return Json.parseObject(raw); }
        @SuppressWarnings("unchecked") List<Object> list() { return (List<Object>) Json.parse(raw); }
    }

    static Res http(String method, String url, Object body, String token, String ip) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(java.time.Duration.ofSeconds(10));
        if (token != null) b.header("Authorization", "Bearer " + token);
        if (ip != null) b.header("X-Forwarded-For", ip);
        if (body != null) {
            b.header("Content-Type", "application/json");
            b.method(method, HttpRequest.BodyPublishers.ofString(body instanceof String ? (String) body : Json.stringify(body)));
        } else b.method(method, HttpRequest.BodyPublishers.noBody());
        HttpResponse<String> r = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
        return new Res(r.statusCode(), r.body());
    }

    /** Sends raw bytes on a fresh TCP connection and returns everything the server answers until it closes. */
    static String rawHttp(int port, String request) throws Exception {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(5000);
            s.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
            s.getOutputStream().flush();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096]; int n;
            try { while ((n = s.getInputStream().read(buf)) > 0) out.write(buf, 0, n); } catch (SocketTimeoutException ignored) {}
            return out.toString(StandardCharsets.ISO_8859_1);
        }
    }

    // ====================================================================== mock Gemini server
    static final class MockGemini {
        final HttpServer srv;
        volatile String mode = "good";
        volatile int move = 2;
        final List<String> paths = new CopyOnWriteArrayList<>();
        volatile String lastKeyHeader, lastQuery, lastBody;

        MockGemini() throws IOException {
            srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            srv.createContext("/", ex -> {
                paths.add(ex.getRequestURI().getPath());
                lastQuery = ex.getRequestURI().getRawQuery();
                lastKeyHeader = ex.getRequestHeaders().getFirst("x-goog-api-key");
                lastBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                int status = 200; String body;
                String path = ex.getRequestURI().getPath();
                switch (mode) {
                    case "quota": status = 429; body = "{\"error\":{\"message\":\"quota exceeded\"}}"; break;
                    case "badkey": status = 403; body = "{\"error\":{\"message\":\"API key not valid\"}}"; break;
                    case "model404":
                        if (path.contains("gemini-3.7-flash") || path.contains("gemini-3.5-flash")) { status = 404; body = "{\"error\":{\"message\":\"models/x is not found for API version v1beta\"}}"; }
                        else body = ok("{\"move\":" + move + ",\"reasoning\":\"fallback model answer\"}");
                        break;
                    case "fenced": body = ok("Sure! ```json\n{\"move\": \"" + move + "\", \"reasoning\": \"fenced reply\"}\n```"); break;
                    case "garbage": body = ok("I think you should play in the middle."); break;
                    case "commentary": body = ok("Great game! The turning point came on move 2. Next time take the centre early."); break;
                    case "empty": body = "{\"candidates\":[]}"; break;
                    case "thought":
                        body = "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"let me think {not json}\",\"thought\":true},{\"text\":\"{\\\"move\\\":" + move + ",\\\"reasoning\\\":\\\"after thinking\\\"}\"}]}}]}";
                        break;
                    default: body = ok("{\"move\":" + move + ",\"reasoning\":\"Block X's top row.\"}");
                }
                byte[] b = body.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(status, b.length);
                ex.getResponseBody().write(b);
                ex.close();
            });
            srv.start();
        }

        static String ok(String text) {
            return Json.stringify(Json.obj("candidates", List.of(Json.obj("content", Json.obj("parts", List.of(Json.obj("text", text)))))));
        }
        int port() { return srv.getAddress().getPort(); }
        void stop() { srv.stop(0); }
    }

    // ====================================================================== WebSocket test client
    static final class Ws implements AutoCloseable {
        final Socket sock;
        final InputStream in;
        final OutputStream out;
        final List<Map<String, Object>> log = new CopyOnWriteArrayList<>();
        volatile int closeCode = -1;
        volatile boolean closed;
        volatile int pongs = 0;
        int cursor = 0;

        Ws(int port) throws Exception {
            sock = new Socket("127.0.0.1", port);
            in = new BufferedInputStream(sock.getInputStream());
            out = sock.getOutputStream();
            byte[] k = new byte[16]; new Random().nextBytes(k);
            String key = Base64.getEncoder().encodeToString(k);
            out.write(("GET /ws HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: " + key
                    + "\r\nSec-WebSocket-Version: 13\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            StringBuilder head = new StringBuilder();
            while (!head.toString().endsWith("\r\n\r\n")) { int c = in.read(); if (c < 0) throw new IOException("closed during handshake"); head.append((char) c); }
            check(head.toString().startsWith("HTTP/1.1 101"), "handshake status: " + head);
            check(head.toString().contains("Sec-WebSocket-Accept: " + Crypto.wsAccept(key)), "accept header must match key");
            Thread t = new Thread(this::readLoop, "test-ws-reader");
            t.setDaemon(true);
            t.start();
        }

        private void readLoop() {
            try {
                while (true) {
                    int b0 = in.read(); if (b0 < 0) break;
                    int b1 = in.read();
                    long len = b1 & 0x7F;
                    if (len == 126) len = (in.read() << 8) | in.read();
                    else if (len == 127) { len = 0; for (int i = 0; i < 8; i++) len = (len << 8) | in.read(); }
                    check((b1 & 0x80) == 0, "server frames must not be masked");
                    byte[] p = in.readNBytes((int) len);
                    int op = b0 & 0x0F;
                    if (op == 0x1) log.add(Json.parseObject(new String(p, StandardCharsets.UTF_8)));
                    else if (op == 0xA) pongs++;
                    else if (op == 0x8) { closeCode = p.length >= 2 ? ((p[0] & 0xFF) << 8) | (p[1] & 0xFF) : 1005; break; }
                }
            } catch (Throwable ignored) { }
            closed = true;
        }

        synchronized void frame(int first, boolean mask, byte[] payload) throws IOException {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            b.write(first);
            int mbit = mask ? 0x80 : 0;
            if (payload.length < 126) b.write(mbit | payload.length);
            else if (payload.length <= 0xFFFF) { b.write(mbit | 126); b.write(payload.length >> 8); b.write(payload.length); }
            else { b.write(mbit | 127); for (int i = 7; i >= 0; i--) b.write((int) (((long) payload.length >> (8 * i)) & 0xFF)); }
            if (mask) {
                byte[] m = {1, 2, 3, 4};
                b.write(m);
                for (int i = 0; i < payload.length; i++) b.write(payload[i] ^ m[i & 3]);
            } else b.write(payload);
            out.write(b.toByteArray());
            out.flush();
        }

        void send(Map<String, Object> m) throws IOException { frame(0x81, true, Json.stringify(m).getBytes(StandardCharsets.UTF_8)); }

        /** Waits for the next message (after the cursor) satisfying p. */
        Map<String, Object> next(Predicate<Map<String, Object>> p, long ms) throws Exception {
            long end = System.currentTimeMillis() + ms;
            while (System.currentTimeMillis() < end) {
                while (cursor < log.size()) {
                    Map<String, Object> m = log.get(cursor++);
                    if (p.test(m)) return m;
                }
                Thread.sleep(5);
            }
            throw new AssertionError("timed out waiting for message; last messages: " + tail());
        }

        Map<String, Object> next(String type, long ms) throws Exception { return next(m -> type.equals(m.get("type")), ms); }

        Map<String, Object> state() {
            for (int i = log.size() - 1; i >= 0; i--) if ("state".equals(log.get(i).get("type"))) return log.get(i);
            return null;
        }

        Map<String, Object> awaitState(Predicate<Map<String, Object>> p, long ms) throws Exception {
            long end = System.currentTimeMillis() + ms;
            while (System.currentTimeMillis() < end) {
                Map<String, Object> s = state();
                if (s != null && p.test(s)) return s;
                Thread.sleep(5);
            }
            throw new AssertionError("timed out waiting for state; current=" + state() + " tail=" + tail());
        }

        boolean has(Predicate<Map<String, Object>> p) { for (Map<String, Object> m : log) if (p.test(m)) return true; return false; }

        boolean awaitClosed(long ms) throws Exception {
            long end = System.currentTimeMillis() + ms;
            while (!closed && System.currentTimeMillis() < end) Thread.sleep(5);
            return closed;
        }

        String tail() { int n = log.size(); return log.subList(Math.max(0, n - 4), n).toString(); }

        void abruptClose() { try { sock.setSoLinger(true, 0); sock.close(); } catch (IOException ignored) {} }
        @Override public void close() { try { sock.close(); } catch (IOException ignored) {} }
    }

    // ---- small helpers used by many tests
    static String s(Object o) { return String.valueOf(o); }
    static int i(Object o) { return ((Number) o).intValue(); }
    @SuppressWarnings("unchecked") static List<Object> lst(Object o) { return (List<Object>) o; }
    /** Sends a move and waits until the watcher has seen it applied (moves counter reached expectMoves). */
    static void play(Ws sender, Ws watcher, int cell, int expectMoves) throws Exception {
        sender.send(Json.obj("type", "make_move", "index", cell));
        watcher.awaitState(st -> i(st.get("moves")) >= expectMoves, 3000);
    }
    static Map<String, Object> mv(int index) { return Json.obj("type", "make_move", "index", index); }
    static boolean isErr(Map<String, Object> m, String text) { return "error".equals(m.get("type")) && s(m.get("message")).contains(text); }

    /** alice creates a 2-player room, bob joins; returns {alice, bob, roomCode}. */
    static Object[] startDuel(Env env, String a, String b) throws Exception {
        String ta = env.register(a), tb = env.register(b);
        Ws wa = env.ws(ta), wb = env.ws(tb);
        wa.send(Json.obj("type", "create_room", "players", 2));
        Map<String, Object> j = wa.next("room_joined", 3000);
        String code = s(j.get("room"));
        wb.send(Json.obj("type", "join_room", "room", code));
        wb.next("room_joined", 3000);
        wa.awaitState(st -> "active".equals(st.get("status")), 3000);
        wb.awaitState(st -> "active".equals(st.get("status")), 3000);
        return new Object[]{wa, wb, code, ta, tb};
    }

    // ====================================================================== tests
    static void run() throws Exception {
        restApi();
        geminiHints();
        socketProtocol();
        multiplayer();
        timersAndReconnects();
        stress();
        persistence();
        v2Features();
    }

    // ---------------------------------------------------------------- REST
    static void restApi() throws Exception {
        section("HTTP server & REST API (real sockets)");
        try (Env env = new Env()) {
            test("static files are served; traversal, unknown paths and wrong methods are refused", () -> {
                Res idx = env.get("/", null);
                eq(200, idx.status, "index"); check(idx.raw.contains("Tic-Tac-Toe"), "html content");
                check(env.get("/static/script.js", null).raw.contains("WebSocket"), "script served");
                String trav = rawHttp(env.port, "GET /static/../../etc/passwd HTTP/1.1\r\nHost: x\r\n\r\n");
                check(trav.startsWith("HTTP/1.1 403"), "traversal -> 403, got: " + trav.split("\r\n")[0]);
                String enc = rawHttp(env.port, "GET /static/..%2f..%2fetc/passwd HTTP/1.1\r\nHost: x\r\n\r\n");
                check(!enc.contains("root:"), "encoded traversal must not leak files");
                eq(404, env.get("/nope", null).status, "404");
                eq(405, env.get("/register", null).status, "405 for GET on POST route");
            });
            test("malformed HTTP is rejected without crashing the server", () -> {
                check(rawHttp(env.port, "GARBAGE\r\n\r\n").startsWith("HTTP/1.1 400"), "bad request line");
                check(rawHttp(env.port, "POST /login HTTP/1.1\r\nContent-Length: abc\r\n\r\n").startsWith("HTTP/1.1 400"), "bad content-length");
                check(rawHttp(env.port, "POST /login HTTP/1.1\r\nContent-Length: 99999999\r\n\r\n").startsWith("HTTP/1.1 413"), "body too large");
                check(rawHttp(env.port, "POST /login HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n").startsWith("HTTP/1.1 501"), "chunked unsupported");
                check(rawHttp(env.port, "GET / HTTP/1.1\r\nX: " + "a".repeat(20000) + "\r\n\r\n").startsWith("HTTP/1.1 431"), "huge header");
                eq(200, env.get("/health", null).status, "server still healthy");
            });
            test("CORS preflight and security headers", () -> {
                String r = rawHttp(env.port, "OPTIONS /login HTTP/1.1\r\nHost: x\r\nOrigin: http://e.com\r\n\r\n");
                check(r.startsWith("HTTP/1.1 204") && r.contains("Access-Control-Allow-Origin: *"), "preflight: " + r);
                check(rawHttp(env.port, "GET /health HTTP/1.1\r\nHost: x\r\n\r\n").contains("X-Content-Type-Options: nosniff"), "nosniff");
            });
            test("register validation, case-insensitive duplicates, reserved admin name", () -> {
                String[][] bad = {{"ab", "secret1"}, {"<script>alert(1)</script>", "secret1"}, {"has space", "secret1"}, {"gooduser", "123"}, {"Admin", "secret1"}};
                for (String[] b : bad) eq(400, env.post("/register", Json.obj("username", b[0], "password", b[1]), null).status, "should reject " + b[0]);
                eq(200, env.post("/register", Json.obj("username", "Zed", "password", "secret1"), null).status, "valid");
                Res dup = env.post("/register", Json.obj("username", "zed", "password", "secret1"), null);
                eq(400, dup.status, "duplicate"); check(dup.raw.contains("already exists"), "message");
                eq(400, env.post("/register", "{broken", null).status, "invalid json");
            });
            test("login: wrong password 401, unknown user 401, success returns usable JWT", () -> {
                env.register("loginuser");
                eq(401, env.post("/login", Json.obj("username", "loginuser", "password", "WRONG-pass"), null).status, "wrong");
                eq(401, env.post("/login", Json.obj("username", "ghost", "password", "whatever1"), null).status, "unknown");
                Res ok = env.post("/login", Json.obj("username", "LOGINUSER", "password", "secret-loginuser"), null);
                eq(200, ok.status, "case-insensitive login");
                String tok = (String) ok.map().get("access_token");
                eq("loginuser", env.get("/me", tok).map().get("username"), "canonical username from token");
                eq(401, env.get("/me", tok + "x").status, "tampered token");
                eq(401, env.get("/me", null).status, "no token");
            });
            test("rate limiting: registration flood from one IP -> 429; password guessing is limited per account, not per IP", () -> {
                for (int k = 0; k < 30; k++) eq(400, http("POST", env.base + "/register", Json.obj("username", "x", "password", "y"), null, "7.7.7.7").status, "attempt " + k);
                eq(429, http("POST", env.base + "/register", Json.obj("username", "x", "password", "y"), null, "7.7.7.7").status, "limited");
                eq(400, http("POST", env.base + "/register", Json.obj("username", "x", "password", "y"), null, "8.8.8.8").status, "other IP unaffected");
                env.register("victim"); env.register("neighbour");
                for (int k = 0; k < 8; k++) eq(401, http("POST", env.base + "/login", Json.obj("username", "victim", "password", "guess" + k), null, "6.6.6.6").status, "guess " + k);
                eq(429, http("POST", env.base + "/login", Json.obj("username", "victim", "password", "secret-victim"), null, "6.6.6.6").status, "account locked out for the minute, even with the right password");
                eq(200, http("POST", env.base + "/login", Json.obj("username", "neighbour", "password", "secret-neighbour"), null, "6.6.6.6").status, "another student on the same IP can still log in");
            });
            test("admin dashboard: 401 anonymous, 403 normal user, 200 admin", () -> {
                String user = env.register("normaluser");
                eq(401, env.get("/admin/dashboard", null).status, "anon"); eq(403, env.get("/admin/dashboard", user).status, "user");
                String admin = (String) env.post("/login", Json.obj("username", "admin", "password", "adminpass1"), null).map().get("access_token");
                Res r = env.get("/admin/dashboard", admin);
                eq(200, r.status, "admin"); check(((Number) r.map().get("total_users")).intValue() >= 2, "lists users");
            });
            test("/ai_move: blocks, validates input, supports the original request shape", () -> {
                Res r = env.post("/ai_move", Json.obj("board", List.of("X", "X", " ", " ", "O", " ", " ", " ", " "), "difficulty", "hard"), null);
                eq(2, i(r.map().get("move")), "O must block at 2");
                Res orig = env.post("/ai_move", Json.obj("board", Collections.nCopies(9, " "), "size", 3), null);
                eq(200, orig.status, "original payload still works"); check(i(orig.map().get("move")) >= 0, "a move is returned");
                eq(-1, i(env.post("/ai_move", Json.obj("board", List.of("X", "O", "X", "O", "X", "O", "O", "X", "O")), null).map().get("move")), "full board");
                eq(400, env.post("/ai_move", Json.obj("board", List.of(" ", " ")), null).status, "bad shape");
                eq(400, env.post("/ai_move", Json.obj("nothing", 1), null).status, "missing board");
                eq(400, env.post("/ai_move", Json.obj("board", Collections.nCopies(9, " "), "players", 9), null).status, "bad players");
            });
            test("/get_heatmap returns normalised heat + per-player win probabilities", () -> {
                Map<String, Object> m = env.post("/get_heatmap", Json.obj("board", List.of("X", " ", " ", " ", "O", " ", " ", " ", " "), "players", 2), null).map();
                eq(9, lst(m.get("heatmap")).size(), "9 cells"); eq(2, lst(m.get("probabilities")).size(), "2 players");
                double sum = ((Number) lst(m.get("probabilities")).get(0)).doubleValue() + ((Number) lst(m.get("probabilities")).get(1)).doubleValue() + ((Number) m.get("draw")).doubleValue();
                check(Math.abs(sum - 100) < 1, "sums to 100, was " + sum);
            });
            test("/save_match: verified AI win earns ELO; forged logs earn nothing; online mode refused", () -> {
                String t = env.register("grinder");
                List<Object> good = UnitTests.log("X0", "O3", "X1", "O4", "X2");
                Res r = env.post("/save_match", Json.obj("players", 2, "win", 3, "winner", "Player 1 (X)", "mode", "ai", "difficulty", "medium", "move_log", good), t);
                Map<String, Object> m = r.map();
                check(Boolean.TRUE.equals(m.get("verified")), "verified"); eq(16, i(m.get("elo_delta")), "delta vs medium AI"); eq(1216, i(m.get("elo")), "new elo");
                List<Object> forged = UnitTests.log("X0", "O3", "X1", "O4", "X2", "O5");
                Map<String, Object> f = env.post("/save_match", Json.obj("players", 2, "winner", "Player 1 (X)", "mode", "ai", "move_log", forged), t).map();
                check(Boolean.FALSE.equals(f.get("verified")) && !f.containsKey("elo_delta"), "forged log gets no ELO");
                Map<String, Object> lie = env.post("/save_match", Json.obj("players", 2, "winner", "Player 1 (X)", "mode", "ai", "move_log", UnitTests.log("X0", "O1")), t).map();
                check(Boolean.FALSE.equals(lie.get("verified")), "claimed win without a line");
                eq(400, env.post("/save_match", Json.obj("players", 2, "winner", "X", "mode", "online"), t).status, "online refused");
                eq(1216, i(env.get("/me", t).map().get("elo")), "ELO unchanged by forged saves");
                List<Object> hist = env.get("/history", t).list();
                check(hist.size() == 3, "history lists the user's matches, got " + hist.size());
                eq(401, env.get("/history", null).status, "history needs login");
            });
            test("local (pass-and-play) matches are saved to history without touching ELO", () -> {
                String t = env.register("couch");
                Map<String, Object> m = env.post("/save_match", Json.obj("players", 2, "winner", "Player 2 (O)", "mode", "local",
                        "move_log", UnitTests.log("X0", "O3", "X1", "O4", "X8", "O5")), t).map();
                check(!m.containsKey("elo_delta"), "no ELO for local games");
                eq(1200, i(env.get("/me", t).map().get("elo")), "ELO unchanged");
                eq(1, env.get("/history", t).list().size(), "stored");
            });
            test("/health and /rooms respond", () -> {
                eq("ok", env.get("/health", null).map().get("status"), "health"); eq(200, env.get("/rooms", null).status, "rooms");
            });
        }
    }

    // ---------------------------------------------------------------- Gemini
    static void geminiHints() throws Exception {
        section("Gemini AI coach (against a mock Gemini server)");
        final List<String> blockBoard = List.of("X", "X", " ", " ", "O", " ", " ", " ", " ");   // O to move, must block cell 2

        test("good Gemini answer is used; key sent in header (not URL); prompt contains the engine analysis", () -> {
            MockGemini mock = new MockGemini();
            try (Env env = new Env(Map.of(), mock, null)) {
                String t = env.register("coach1");
                Map<String, Object> r = env.post("/ai_hint", Json.obj("board", blockBoard, "players", 2, "turn", 1), t).map();
                eq("gemini", r.get("source"), "source"); eq(2, i(r.get("move")), "move"); check(s(r.get("reasoning")).contains("Block"), "reasoning passed through");
                eq("test-key-123", mock.lastKeyHeader, "x-goog-api-key header");
                check(mock.lastQuery == null || !mock.lastQuery.contains("test-key"), "key must never be in the URL");
                check(mock.paths.get(0).startsWith("/v1beta/models/") && mock.paths.get(0).endsWith(":generateContent"), "endpoint " + mock.paths.get(0));
                check(mock.lastBody.contains("Cells that block") && mock.lastBody.contains("[2]"), "prompt has block analysis");
                check(mock.lastBody.contains("responseMimeType"), "JSON mode requested");
            }
        });
        test("unauthenticated users cannot spend Gemini quota", () -> {
            MockGemini mock = new MockGemini();
            try (Env env = new Env(Map.of(), mock, null)) {
                eq(401, env.post("/ai_hint", Json.obj("board", blockBoard), null).status, "401");
                eq(0, mock.paths.size(), "Gemini must not be called");
            }
        });
        test("replies wrapped in markdown fences / with thought parts / string move numbers are parsed", () -> {
            MockGemini mock = new MockGemini(); mock.mode = "fenced";
            try (Env env = new Env(Map.of(), mock, null)) {
                String t = env.register("coach2");
                Map<String, Object> r = env.post("/ai_hint", Json.obj("board", blockBoard, "turn", 1), t).map();
                eq("gemini", r.get("source"), "fenced"); eq("fenced reply", r.get("reasoning"), "text");
                mock.mode = "thought"; mock.move = 6;                    // O must block X's column at cell 6
                Map<String, Object> r2 = env.post("/ai_hint", Json.obj("board", List.of("X", " ", " ", "X", "O", " ", " ", " ", " "), "turn", 1), t).map();
                eq("gemini", r2.get("source"), "thought part skipped"); eq("after thinking", r2.get("reasoning"), "text");
            }
        });
        test("illegal or tactically wrong Gemini moves are rejected and replaced by the engine", () -> {
            MockGemini mock = new MockGemini(); mock.move = 0;     // occupied
            try (Env env = new Env(Map.of(), mock, null)) {
                String t = env.register("coach3");
                Map<String, Object> r = env.post("/ai_hint", Json.obj("board", blockBoard, "turn", 1), t).map();
                eq("local", r.get("source"), "fallback"); eq(2, i(r.get("move")), "engine blocks"); check(s(r.get("fallback_reason")).contains("safety"), "reason: " + r.get("fallback_reason"));
                mock.move = 8;                                       // legal, but ignores the forced block
                Map<String, Object> r2 = env.post("/ai_hint", Json.obj("board", List.of("X", "X", " ", " ", "O", " ", " ", " ", " "), "turn", 1, "win", 3, "players", 2), t).map();
                eq("local", r2.get("source"), "must not accept a move that ignores the block"); eq(2, i(r2.get("move")), "engine block");
            }
        });
        test("unusable Gemini replies (garbage / empty) fall back to the local engine", () -> {
            MockGemini mock = new MockGemini(); mock.mode = "garbage";
            try (Env env = new Env(Map.of(), mock, null)) {
                String t = env.register("coach4");
                Map<String, Object> r = env.post("/ai_hint", Json.obj("board", blockBoard, "turn", 1), t).map();
                eq("local", r.get("source"), "garbage"); eq(2, i(r.get("move")), "still a good move"); eq(true, r.get("success"), "success flag");
                mock.mode = "empty";
                Map<String, Object> r2 = env.post("/ai_hint", Json.obj("board", List.of(" ", " ", " ", " ", "X", " ", " ", " ", " "), "turn", 1), t).map();
                eq("local", r2.get("source"), "empty candidates");
            }
        });
        test("unknown model name (404) triggers the next fallback model", () -> {
            MockGemini mock = new MockGemini(); mock.mode = "model404";
            try (Env env = new Env(Map.of(), mock, null)) {
                String t = env.register("coach5");
                Map<String, Object> r = env.post("/ai_hint", Json.obj("board", blockBoard, "turn", 1), t).map();
                eq("gemini", r.get("source"), "third model works"); eq("gemini-2.5-flash", r.get("model"), "model used");
                eq(3, mock.paths.size(), "3.7 and 3.5 not found, then 2.5");
                check(mock.paths.get(0).contains("gemini-3.7-flash"), "newest model is tried first");
                env.post("/ai_hint", Json.obj("board", List.of("X", " ", " ", " ", " ", " ", " ", " ", "O"), "turn", 0), t);
                check(mock.paths.get(3).contains("gemini-2.5-flash"), "remembers the working model");
            }
        });
        test("quota errors trip a circuit breaker; identical positions are served from cache", () -> {
            MockGemini mock = new MockGemini();
            try (Env env = new Env(Map.of(), mock, null)) {
                String t = env.register("coach6");
                env.post("/ai_hint", Json.obj("board", blockBoard, "turn", 1), t);
                env.post("/ai_hint", Json.obj("board", blockBoard, "turn", 1), t);
                eq(1, mock.paths.size(), "second identical position is cached");
                mock.mode = "quota";
                Map<String, Object> r = env.post("/ai_hint", Json.obj("board", List.of(" ", " ", " ", " ", "X", " ", " ", " ", " "), "turn", 1), t).map();
                eq("local", r.get("source"), "fallback on 429"); check(s(r.get("fallback_reason")).contains("429"), "reason mentions 429");
                int calls = mock.paths.size();
                env.post("/ai_hint", Json.obj("board", List.of("O", " ", " ", " ", "X", " ", " ", " ", " "), "turn", 1), t);
                eq(calls, mock.paths.size(), "breaker open: no further calls to Gemini");
                Map<String, Object> health = env.get("/health", null).map();
                check(s(Json.map(health.get("gemini")).get("last_error")).contains("429"), "health shows last error");
            }
        });
        test("invalid API key disables Gemini temporarily but the game keeps working", () -> {
            MockGemini mock = new MockGemini(); mock.mode = "badkey";
            try (Env env = new Env(Map.of(), mock, null)) {
                String t = env.register("coach7");
                Map<String, Object> r = env.post("/ai_hint", Json.obj("board", blockBoard, "turn", 1), t).map();
                eq("local", r.get("source"), "fallback"); eq(2, i(r.get("move")), "good move anyway");
            }
        });
        test("without GEMINI_API_KEY the local engine answers and says why", () -> {
            try (Env env = new Env()) {
                String t = env.register("coach8");
                Map<String, Object> r = env.post("/ai_hint", Json.obj("board", blockBoard, "turn", 1), t).map();
                eq("local", r.get("source"), "local"); eq(false, r.get("gemini_configured"), "flag"); check(s(r.get("fallback_reason")).contains("GEMINI_API_KEY"), "reason");
            }
        });
        test("hints work for multi-player 5x5 boards and reject malformed positions", () -> {
            MockGemini mock = new MockGemini(); mock.move = 12;
            try (Env env = new Env(Map.of(), mock, null)) {
                String t = env.register("coach9");
                Map<String, Object> r = env.post("/ai_hint", Json.obj("board", Collections.nCopies(25, " "), "players", 3, "win", 4, "turn", 0), t).map();
                eq("gemini", r.get("source"), "5x5 hint"); eq(12, i(r.get("move")), "centre");
                check(mock.lastBody.contains("3-player") && mock.lastBody.contains("5x5"), "prompt describes the game");
                eq(400, env.post("/ai_hint", Json.obj("board", List.of(" ", " ", " ")), t).status, "bad board");
                eq(400, env.post("/ai_hint", Json.obj("board", List.of("X", "O", "X", "O", "X", "O", "O", "X", "O"), "turn", 0), t).status, "full board");
            }
        });
    }

    // ---------------------------------------------------------------- WebSocket protocol
    static void socketProtocol() throws Exception {
        section("WebSocket protocol (RFC 6455) hardening");
        try (Env env = new Env()) {
            test("handshake is refused without a valid key/version", () -> {
                String r = rawHttp(env.port, "GET /ws HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\n\r\n");
                check(r.startsWith("HTTP/1.1 400"), "missing key: " + r.split("\r\n")[0]);
                String r2 = rawHttp(env.port, "GET /ws HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: abc\r\nSec-WebSocket-Version: 8\r\n\r\n");
                check(r2.startsWith("HTTP/1.1 400"), "wrong version");
            });
            test("every action requires auth; a bad token is refused and the socket closed", () -> {
                try (Ws w = new Ws(env.port)) {
                    w.send(Json.obj("type", "create_room", "players", 2));
                    check(isErr(w.next("error", 2000), "auth"), "needs auth first");
                    w.send(Json.obj("type", "auth", "token", "not.a.token"));
                    check(w.awaitClosed(2000) && w.closeCode == 1008, "closed with 1008, got " + w.closeCode);
                }
                try (Ws w = new Ws(env.port)) {                    // never authenticates -> dropped after 10 s
                    check(w.awaitClosed(12000), "idle unauthenticated socket must be dropped");
                }
            });
            test("ping/pong, fragmented messages, JSON errors and unknown types", () -> {
                try (Ws w = env.ws(env.register("proto1"))) {
                    w.frame(0x89, true, "hi".getBytes());                       // WebSocket-level ping
                    long end = System.currentTimeMillis() + 2000; while (w.pongs == 0 && System.currentTimeMillis() < end) Thread.sleep(5);
                    eq(1, w.pongs, "pong frame");
                    byte[] a = "{\"type\":\"pi".getBytes(), b = "ng\"}".getBytes();
                    w.frame(0x01, true, a); w.frame(0x80, true, b);             // text frame + continuation
                    w.next("pong", 2000);
                    w.frame(0x81, true, "{not json".getBytes()); check(isErr(w.next("error", 2000), "Malformed"), "bad json");
                    w.send(Json.obj("type", "dance")); check(isErr(w.next("error", 2000), "Unknown"), "unknown type");
                    w.send(Json.obj("type", "make_move", "index", 0)); check(isErr(w.next("error", 2000), "not in a room"), "move without room");
                }
            });
            test("protocol violations close the connection: unmasked frame (1002), oversize (1009)", () -> {
                try (Ws w = env.ws(env.register("proto2"))) {
                    w.frame(0x81, false, "{\"type\":\"ping\"}".getBytes());
                    check(w.awaitClosed(2000) && w.closeCode == 1002, "unmasked -> 1002, got " + w.closeCode);
                }
                try (Ws w = env.ws(env.register("proto3"))) {
                    w.frame(0x81, true, ("{\"type\":\"chat\",\"msg\":\"" + "x".repeat(20000) + "\"}").getBytes());
                    check(w.awaitClosed(2000) && w.closeCode == 1009, "oversize -> 1009, got " + w.closeCode);
                }
            });
            test("message flooding gets the connection closed (1008)", () -> {
                try (Ws w = env.ws(env.register("flooder"))) {
                    try { for (int k = 0; k < 400; k++) w.send(Json.obj("type", "ping")); } catch (IOException serverAlreadyHungUp) { /* expected */ }
                    // The server drops the socket; depending on timing the client sees the 1008 close frame or a TCP reset.
                    check(w.awaitClosed(3000) && (w.closeCode == 1008 || w.closeCode == -1), "flood -> dropped, close code " + w.closeCode);
                }
            });
            test("server survives abrupt client death mid-frame", () -> {
                Ws w = env.ws(env.register("dying"));
                w.out.write(new byte[]{(byte) 0x81, (byte) 0xFE, 0x10});     // half a frame header
                w.abruptClose();
                Thread.sleep(100);
                eq(200, env.get("/health", null).status, "still serving");
            });
        }
    }

    // ---------------------------------------------------------------- multiplayer
    static void multiplayer() throws Exception {
        section("Online multiplayer (server-authoritative rooms)");
        try (Env env = new Env(Map.of("RECONNECT_GRACE_SECONDS", "2"), null, null)) {
            test("2-player match: lobby, turns, illegal moves, spectator, chat, win line, ELO, history, rematch, pause", () -> {
                Object[] d = startDuel(env, "alice", "bob");
                try (Ws a = (Ws) d[0]; Ws b = (Ws) d[1]) {
                    String code = (String) d[2];
                    Map<String, Object> st = a.state();
                    eq(3, i(st.get("size")), "3x3"); eq(0, i(a.state().get("you")), "alice seat 0"); eq(1, i(b.state().get("you")), "bob seat 1");
                    eq(0, i(st.get("turn")), "alice first");
                    Map<String, Object> live = env.get("/rooms", null).list().stream().map(Json::map).filter(r -> code.equals(r.get("room"))).findFirst().orElse(null);
                    check(live != null && "active".equals(live.get("status")) && Boolean.FALSE.equals(live.get("open")), "a full room is listed as a live match to watch, not as open");

                    // spectator joins mid-game
                    String tc = env.register("carol");
                    Ws c = env.ws(tc);
                    c.send(Json.obj("type", "join_room", "room", code.toLowerCase(), "spectator", true));   // codes are case-insensitive
                    eq("spectator", c.next("room_joined", 2000).get("role"), "spectator role");
                    c.awaitState(s -> i(s.get("spectators")) == 1 && i(s.get("you")) == -1, 2000);

                    // rule enforcement
                    b.send(mv(4)); check(isErr(b.next("error", 2000), "not your turn"), "out of turn");
                    c.send(mv(4)); check(isErr(c.next("error", 2000), "Spectators"), "spectator cannot move");
                    a.send(mv(99)); check(isErr(a.next("error", 2000), "not available"), "out of range");
                    a.send(mv(0));
                    a.awaitState(s -> i(s.get("moves")) == 1, 2000); b.awaitState(s -> i(s.get("turn")) == 1, 2000);
                    b.send(mv(0)); check(isErr(b.next("error", 2000), "not available"), "occupied cell");
                    play(b, a, 3, 2); play(a, b, 1, 3); play(b, a, 4, 4); a.send(mv(2));   // alice completes the top row

                    for (Ws w : new Ws[]{a, b, c}) {
                        Map<String, Object> fin = w.awaitState(s -> "finished".equals(s.get("status")), 3000);
                        eq(0, i(fin.get("winner")), "alice wins"); eq(List.of(0L, 1L, 2L), lst(fin.get("line")), "winning line");
                        eq(16, i(Json.map(fin.get("elo")).get("alice")), "alice ELO delta"); eq(-16, i(Json.map(fin.get("elo")).get("bob")), "bob ELO delta");
                    }
                    // illegal after the end
                    b.send(mv(5)); check(isErr(b.next("error", 2000), "not in progress"), "no moves after the end");

                    // chat
                    c.send(Json.obj("type", "chat", "msg", "<img src=x onerror=alert(1)>\u0007 gg"));
                    for (Ws w : new Ws[]{a, b, c}) {
                        Map<String, Object> m = w.next("chat", 2000);
                        eq("spectator", m.get("role"), "role"); eq("carol", m.get("username"), "sender");
                        check(s(m.get("msg")).startsWith("<img") && !s(m.get("msg")).contains("\u0007"), "control chars stripped, text delivered verbatim for client-side escaping");
                    }
                    Thread.sleep(450);
                    a.send(Json.obj("type", "chat", "msg", "y".repeat(1000)));
                    eq(300, s(b.next("chat", 2000).get("msg")).length(), "long chat truncated to 300");

                    // persistence of results
                    Res me = env.get("/me", (String) d[3]);
                    eq(1216, i(me.map().get("elo")), "alice ELO persisted"); eq(1, i(me.map().get("wins")), "win counted");
                    eq(1184, i(env.get("/me", (String) d[4]).map().get("elo")), "bob ELO persisted");
                    Map<String, Object> top = Json.map(env.get("/leaderboard", null).list().get(0));
                    eq("alice", top.get("username"), "leaderboard order");
                    List<Object> hist = env.get("/history", (String) d[3]).list();
                    Map<String, Object> h0 = Json.map(hist.get(0));
                    eq("online", h0.get("mode"), "mode"); eq(5, lst(h0.get("move_log")).size(), "move log recorded by the server"); eq("Player 1 (X)", h0.get("winner"), "winner label");
                    eq(1, env.get("/history", (String) d[4]).list().size(), "bob sees it too");

                    // rematch: starter rotates
                    b.send(Json.obj("type", "rematch"));
                    for (Ws w : new Ws[]{a, b, c}) w.awaitState(s -> "active".equals(s.get("status")) && i(s.get("game")) == 2, 2000);
                    eq(1, i(a.state().get("turn")), "bob starts the rematch"); eq(0, i(a.state().get("moves")), "fresh board");
                    a.send(mv(4)); check(isErr(a.next("error", 2000), "not your turn"), "alice must wait");

                    // pause / resume
                    b.send(Json.obj("type", "pause_toggle"));
                    a.awaitState(s -> "paused".equals(s.get("status")), 2000);
                    b.send(mv(4)); check(isErr(b.next("error", 2000), "paused"), "no moves while paused");
                    c.send(Json.obj("type", "pause_toggle")); check(isErr(c.next("error", 2000), "players"), "spectators cannot pause");
                    a.send(Json.obj("type", "pause_toggle"));
                    b.awaitState(s -> "active".equals(s.get("status")), 2000);
                    b.send(mv(4)); a.awaitState(s -> i(s.get("moves")) == 1, 2000);

                    // alice leaves mid-game -> forfeit, bob wins (unrated: too few moves)
                    a.send(Json.obj("type", "leave_room"));
                    Map<String, Object> fin = b.awaitState(s -> "finished".equals(s.get("status")), 3000);
                    eq(1, i(fin.get("winner")), "bob wins by forfeit"); check(s(fin.get("reason")).contains("left"), "reason");
                    check(Json.map(fin.get("elo")).isEmpty(), "no ELO for an early forfeit (farming protection)");
                    eq(1216, i(env.get("/me", (String) d[3]).map().get("elo")), "alice ELO untouched");
                    c.close();
                }
            });
            test("joining: unknown code, full room, started match, double-join", () -> {
                Object[] d = startDuel(env, "pone", "ptwo");
                try (Ws a = (Ws) d[0]; Ws b = (Ws) d[1]; Ws x = env.ws(env.register("pthree"))) {
                    x.send(Json.obj("type", "join_room", "room", "ZZZZZ")); check(isErr(x.next("error", 2000), "not found"), "unknown");
                    x.send(Json.obj("type", "join_room", "room", d[2])); check(isErr(x.next("error", 2000), "already started"), "started match");
                    x.send(Json.obj("type", "create_room", "players", 9)); check(isErr(x.next("error", 2000), "between 2 and 6"), "bad player count");
                }
            });
            test("open-room lobby lists waiting rooms and hides them once full", () -> {
                String t1 = env.register("host1"), t2 = env.register("guest1");
                try (Ws h = env.ws(t1); Ws g = env.ws(t2)) {
                    h.send(Json.obj("type", "create_room", "players", 3, "win", 5));
                    String code = s(h.next("room_joined", 2000).get("room"));
                    Map<String, Object> room = env.get("/rooms", null).list().stream().map(Json::map).filter(r -> code.equals(r.get("room"))).findFirst().orElse(null);
                    check(room != null, "listed"); eq(3, i(room.get("players")), "players"); eq(1, i(room.get("seated")), "seated"); eq(5, i(room.get("win")), "win length");
                    g.send(Json.obj("type", "join_room", "room", code)); g.next("room_joined", 2000);
                    h.awaitState(s -> i(s.get("spectators")) == 0 && "waiting".equals(s.get("status")), 2000);
                    eq("waiting", h.state().get("status"), "still waiting for the 3rd");
                    check(env.get("/rooms", null).list().stream().map(Json::map).anyMatch(r -> code.equals(r.get("room")) && Boolean.TRUE.equals(r.get("open"))), "still open at 2/3");
                    g.send(Json.obj("type", "leave_room"));
                    h.awaitState(s -> Json.map(lst(s.get("seats")).get(1)).get("empty").equals(true), 2000);
                }
            });
            test("3-player 5x5 match with 4-in-a-column: turn order, 3-way ELO", () -> {
                String[] names = {"tri1", "tri2", "tri3"};
                Ws[] w = new Ws[3];
                try {
                    String[] tok = new String[3];
                    for (int k = 0; k < 3; k++) { tok[k] = env.register(names[k]); w[k] = env.ws(tok[k]); }
                    w[0].send(Json.obj("type", "create_room", "players", 3, "win", 4));
                    String code = s(w[0].next("room_joined", 2000).get("room"));
                    for (int k = 1; k < 3; k++) { w[k].send(Json.obj("type", "join_room", "room", code)); w[k].next("room_joined", 2000); }
                    for (Ws x : w) x.awaitState(s -> "active".equals(s.get("status")), 3000);
                    eq(5, i(w[0].state().get("size")), "5x5"); eq(4, i(w[0].state().get("win")), "win 4"); eq(List.of("X", "O", "\u25B3"), lst(w[0].state().get("symbols")), "symbols");
                    int[] order = {0, 1, 2, 5, 6, 7, 10, 11, 12, 15};
                    for (int k = 0; k < order.length; k++) {
                        int seat = k % 3, cell = order[k];
                        w[seat].send(mv(cell));
                        final int expectMoves = k + 1;
                        w[(seat + 1) % 3].awaitState(s -> i(s.get("moves")) == expectMoves, 2000);
                    }
                    Map<String, Object> fin = w[2].awaitState(s -> "finished".equals(s.get("status")), 3000);
                    eq(0, i(fin.get("winner")), "tri1 wins with a column"); eq(List.of(0L, 5L, 10L, 15L), lst(fin.get("line")), "line");
                    Map<String, Object> elo = Json.map(fin.get("elo"));
                    check(i(elo.get("tri1")) > 0 && i(elo.get("tri2")) < 0 && i(elo.get("tri3")) < 0, "winner up, losers down: " + elo);
                    check(Math.abs(i(elo.get("tri1")) + i(elo.get("tri2")) + i(elo.get("tri3"))) <= 2, "~zero-sum");
                } finally { for (Ws x : w) if (x != null) x.close(); }
            });
            test("6-player 7x7 room fills, starts, and rotates turns correctly", () -> {
                Ws[] w = new Ws[6];
                try {
                    for (int k = 0; k < 6; k++) w[k] = env.ws(env.register("six" + k));
                    w[0].send(Json.obj("type", "create_room", "players", 6, "win", 5));
                    String code = s(w[0].next("room_joined", 2000).get("room"));
                    for (int k = 1; k < 6; k++) { w[k].send(Json.obj("type", "join_room", "room", code)); w[k].next("room_joined", 2000); }
                    for (Ws x : w) x.awaitState(s -> "active".equals(s.get("status")), 3000);
                    eq(7, i(w[5].state().get("size")), "7x7"); eq(6, lst(w[5].state().get("seats")).size(), "6 seats");
                    for (int k = 0; k < 12; k++) { w[k % 6].send(mv(k)); final int e = k + 1; w[0].awaitState(s -> i(s.get("moves")) == e, 2000); }
                    eq(0, i(w[0].state().get("turn")), "turn wrapped around after 12 moves");
                } finally { for (Ws x : w) if (x != null) x.close(); }
            });
            test("forfeits in a 3-player game: leaver is skipped, last player standing wins", () -> {
                Ws[] w = new Ws[3];
                try {
                    for (int k = 0; k < 3; k++) w[k] = env.ws(env.register("ff" + k));
                    w[0].send(Json.obj("type", "create_room", "players", 3, "win", 4));
                    String code = s(w[0].next("room_joined", 2000).get("room"));
                    for (int k = 1; k < 3; k++) { w[k].send(Json.obj("type", "join_room", "room", code)); w[k].next("room_joined", 2000); }
                    w[0].awaitState(s -> "active".equals(s.get("status")), 3000);
                    w[0].send(mv(0)); w[1].awaitState(s -> i(s.get("turn")) == 1, 2000);
                    w[1].send(Json.obj("type", "leave_room"));                                    // the player whose turn it is leaves
                    w[0].awaitState(s -> i(s.get("turn")) == 2, 2000);
                    eq("active", w[0].state().get("status"), "game continues with two players");
                    eq(false, Json.map(lst(w[0].state().get("seats")).get(1)).get("active"), "seat 1 marked out");
                    w[2].send(mv(1)); w[0].awaitState(s -> i(s.get("turn")) == 0, 2000);          // turn skips seat 1
                    w[2].abruptClose();                                                             // last opponent drops, never returns
                    Map<String, Object> fin = w[0].awaitState(s -> "finished".equals(s.get("status")), 40000);
                    eq(0, i(fin.get("winner")), "last player standing wins");
                } finally { for (Ws x : w) if (x != null) x.close(); }
            });
            test("same account in two windows: second window takes a second seat while waiting; no ELO farming", () -> {
                String t = env.register("solo");
                try (Ws a = env.ws(t); Ws b = env.ws(t)) {
                    a.send(Json.obj("type", "create_room", "players", 2));
                    String code = s(a.next("room_joined", 2000).get("room"));
                    b.send(Json.obj("type", "join_room", "room", code)); b.next("room_joined", 2000);
                    a.awaitState(s -> "active".equals(s.get("status")), 3000);
                    eq("solo (2)", Json.map(lst(a.state().get("seats")).get(1)).get("name"), "unique display name");
                    int[] seq = {0, 3, 1, 4, 2};
                    for (int k = 0; k < 5; k++) { (k % 2 == 0 ? a : b).send(mv(seq[k])); final int e = k + 1; a.awaitState(s -> i(s.get("moves")) == e, 2000); }
                    Map<String, Object> fin = a.awaitState(s -> "finished".equals(s.get("status")), 3000);
                    check(Json.map(fin.get("elo")).isEmpty(), "self-play is unrated");
                    eq(1200, i(env.get("/me", t).map().get("elo")), "ELO unchanged");
                }
            });
            test("takeover kicks the old connection", () -> {
                Object[] d = startDuel(env, "tk3", "tk4");
                try (Ws a = (Ws) d[0]; Ws b = (Ws) d[1]; Ws a2 = env.ws((String) d[3])) {
                    a2.send(Json.obj("type", "join_room", "room", d[2]));
                    Map<String, Object> j = a2.next("room_joined", 2000);
                    eq("player", j.get("role"), "role"); eq(0, i(j.get("seat")), "same seat");
                    a.next("kicked", 2000);
                    a2.send(mv(4)); b.awaitState(s -> i(s.get("moves")) == 1, 2000);
                }
            });
        }
    }

    // ---------------------------------------------------------------- timers and reconnection
    static void timersAndReconnects() throws Exception {
        section("Turn timer, pause, disconnect grace period (TURN_SECONDS=1, grace=1s)");
        try (Env env = new Env(Map.of("TURN_SECONDS", "1", "RECONNECT_GRACE_SECONDS", "1"), null, null)) {
            test("server enforces the turn timer: idle player's turn is skipped", () -> {
                Object[] d = startDuel(env, "slow1", "slow2");
                try (Ws a = (Ws) d[0]; Ws b = (Ws) d[1]) {
                    eq(1, i(a.state().get("timeLeft")), "countdown starts");
                    b.awaitState(s -> i(s.get("turn")) == 1, 2500);
                    check(a.has(m -> "notification".equals(m.get("type")) && s(m.get("message")).contains("ran out of time")), "players notified");
                    b.send(mv(4)); a.awaitState(s -> i(s.get("moves")) == 1, 2000);
                }
            });
            test("three consecutive timeouts forfeit an inactive player", () -> {
                Object[] d = startDuel(env, "afk1", "afk2");
                try (Ws a = (Ws) d[0]; Ws b = (Ws) d[1]) {
                    Map<String, Object> fin = b.awaitState(s -> "finished".equals(s.get("status")), 9000);
                    check(s(fin.get("reason")).contains("left") || fin.get("winner") != null, "match ended");
                    check(a.has(m -> "notification".equals(m.get("type")) && s(m.get("message")).contains("inactive")), "inactivity announced");
                }
            });
            test("pausing stops the clock; resuming restarts it", () -> {
                Object[] d = startDuel(env, "pz1", "pz2");
                try (Ws a = (Ws) d[0]; Ws b = (Ws) d[1]) {
                    a.send(Json.obj("type", "pause_toggle"));
                    a.awaitState(s -> "paused".equals(s.get("status")), 1500);
                    int turnWhenPaused = i(a.state().get("turn"));
                    Thread.sleep(1800);
                    eq("paused", b.state().get("status"), "still paused after > 1 turn length");
                    eq(turnWhenPaused, i(b.state().get("turn")), "no turn skipped while paused");
                    b.send(Json.obj("type", "pause_toggle"));
                    b.awaitState(s -> "active".equals(s.get("status")), 1500);
                    a.awaitState(s -> i(s.get("turn")) != turnWhenPaused, 2500);
                }
            });
        }
        try (Env env = new Env(Map.of("TURN_SECONDS", "30", "RECONNECT_GRACE_SECONDS", "3"), null, null)) {
            test("reconnect within grace: same seat, board intact, game continues", () -> {
                Object[] d = startDuel(env, "rc1", "rc2");
                try (Ws a = (Ws) d[0]; Ws b = (Ws) d[1]) {
                    a.send(mv(4)); b.awaitState(s -> i(s.get("moves")) == 1, 2000);
                    b.abruptClose();
                    a.next(m -> "notification".equals(m.get("type")) && s(m.get("message")).contains("disconnected"), 2000);
                    a.awaitState(s -> Json.map(lst(s.get("seats")).get(1)).get("connected").equals(false), 2000);
                    try (Ws b2 = env.ws((String) d[4])) {
                        b2.send(Json.obj("type", "join_room", "room", d[2]));
                        Map<String, Object> j = b2.next("room_joined", 2000);
                        eq(1, i(j.get("seat")), "same seat"); eq("player", j.get("role"), "role");
                        Map<String, Object> st = b2.awaitState(s -> true, 2000);
                        eq(1, i(st.get("moves")), "board restored"); eq("X", lst(st.get("board")).get(4), "centre mark still there");
                        a.awaitState(s -> Json.map(lst(s.get("seats")).get(1)).get("connected").equals(true), 2000);
                        b2.send(mv(0)); a.awaitState(s -> i(s.get("moves")) == 2, 2000);
                    }
                }
            });
            test("no reconnect within grace: seat is forfeited, opponent wins", () -> {
                Object[] d = startDuel(env, "gone1", "gone2");
                try (Ws a = (Ws) d[0]; Ws b = (Ws) d[1]) {
                    play(a, b, 0, 1); play(b, a, 1, 2);
                    b.abruptClose();
                    Map<String, Object> fin = a.awaitState(s -> "finished".equals(s.get("status")), 6000);
                    eq(0, i(fin.get("winner")), "alice wins"); check(s(fin.get("reason")).contains("left"), "reason");
                    try (Ws late = env.ws((String) d[4])) {
                        late.send(Json.obj("type", "join_room", "room", d[2]));
                        check(isErr(late.next("error", 2000), "forfeited"), "cannot re-enter after forfeit");
                    }
                }
            });
            test("empty rooms are cleaned up and the code stops working", () -> {
                try (Ws a = env.ws(env.register("lonely"))) {
                    a.send(Json.obj("type", "create_room", "players", 2));
                    String code = s(a.next("room_joined", 2000).get("room"));
                    a.send(Json.obj("type", "leave_room"));
                    a.next("left_room", 2000);
                    check(env.app.rooms.get(code) != null, "room object exists until the janitor sweeps it");
                    check(env.get("/rooms", null).list().stream().noneMatch(r -> code.equals(Json.map(r).get("room"))), "but an empty waiting room is not advertised");
                }
            });
        }
    }

    // ---------------------------------------------------------------- stress
    static void stress() throws Exception {
        section("Concurrency stress");
        try (Env env = new Env()) {
            test("12 simultaneous 2-player rooms (24 sockets) all play full random games to completion", () -> {
                int pairs = 12;
                ExecutorService ex = Executors.newFixedThreadPool(pairs);
                List<Future<String>> fs = new ArrayList<>();
                for (int p = 0; p < pairs; p++) {
                    final int id = p;
                    fs.add(ex.submit(() -> {
                        Random r = new Random(id);
                        String ta = env.register("sa" + id), tb = env.register("sb" + id);
                        try (Ws a = env.ws(ta); Ws b = env.ws(tb)) {
                            a.send(Json.obj("type", "create_room", "players", 2));
                            String code = s(a.next("room_joined", 5000).get("room"));
                            b.send(Json.obj("type", "join_room", "room", code)); b.next("room_joined", 5000);
                            Ws[] cl = {a, b};
                            while (true) {
                                Map<String, Object> st = a.awaitState(s -> true, 5000);
                                if ("finished".equals(st.get("status"))) return s(st.get("reason"));
                                if (!"active".equals(st.get("status"))) { Thread.sleep(5); continue; }
                                int turn = i(st.get("turn")), moves = i(st.get("moves"));
                                List<Integer> free = new ArrayList<>();
                                List<Object> bd = lst(st.get("board"));
                                for (int k = 0; k < bd.size(); k++) if (" ".equals(bd.get(k))) free.add(k);
                                cl[turn].send(mv(free.get(r.nextInt(free.size()))));
                                a.awaitState(s -> i(s.get("moves")) > moves || "finished".equals(s.get("status")), 5000);
                            }
                        }
                    }));
                }
                for (Future<String> f : fs) check(f.get(60, TimeUnit.SECONDS) != null, "game finished");
                ex.shutdown();
                int users = env.app.store.userCount();
                check(env.app.store.matchCount() >= pairs, "every match persisted, got " + env.app.store.matchCount());
                int sum = 0; for (Store.User u : env.app.store.allUsers()) if (u.username.startsWith("s")) sum += u.elo - 1200;
                check(Math.abs(sum) <= 2 * pairs, "ELO is conserved across all concurrent games, drift=" + sum);
                eq(200, env.get("/health", null).status, "server healthy; users=" + users);
            });
        }
    }

    static void v2Features() throws Exception { V2Tests.run(); }

    // ---------------------------------------------------------------- persistence
    static void persistence() throws Exception {
        section("Persistence across server restarts");
        test("accounts, ELO and match history survive a restart; tokens stay valid", () -> {
            Path dir = Files.createTempDirectory("ttt-persist");
            String token;
            try (Env e1 = new Env(Map.of(), null, dir)) {
                token = e1.register("keeper");
                e1.post("/save_match", Json.obj("players", 2, "win", 3, "winner", "Player 1 (X)", "mode", "ai", "difficulty", "hard",
                        "move_log", UnitTests.log("X0", "O3", "X1", "O4", "X2")), token);
                eq(1224, i(e1.get("/me", token).map().get("elo")), "beating the 1400-rated hard AI pays +24 (vs +16 for medium)");
            }
            try (Env e2 = new Env(Map.of(), null, dir)) {
                Res me = e2.get("/me", token);
                eq(200, me.status, "old JWT still valid (secret persisted)"); eq(1224, i(me.map().get("elo")), "ELO persisted");
                eq(1, e2.get("/history", token).list().size(), "history persisted");
                eq(200, e2.post("/login", Json.obj("username", "keeper", "password", "secret-keeper"), null).status, "password hash persisted");
                check(Files.readString(dir.resolve("data/users.json")).contains("pbkdf2$"), "passwords stored hashed");
                check(!Files.readString(dir.resolve("data/users.json")).contains("secret-keeper"), "never plaintext");
            }
        });
    }
}
