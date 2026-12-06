package tictactoe;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;

/**
 * Google Gemini client used for the "AI Hint". Plain HTTPS via java.net.http.
 *
 * Design for reliability:
 *  - the API key is sent in the x-goog-api-key header (never in the URL, so it cannot leak into logs);
 *  - the prompt includes the local engine's tactical analysis (forced wins / forced blocks);
 *  - the caller validates Gemini's answer ({@link #acceptable}) and falls back to the local engine;
 *  - identical positions are cached, and auth / quota errors trip a short circuit-breaker.
 */
public final class Gemini {
    public static final class Hint {
        public final int move;
        public final String reasoning;
        public final String model;
        Hint(int move, String reasoning, String model) { this.move = move; this.reasoning = reasoning; this.model = model; }
    }

    public static final class GeminiException extends Exception {
        private static final long serialVersionUID = 1L;
        public GeminiException(String m) { super(m); }
    }

    private final String apiKey;
    private final String baseUrl;
    private final List<String> models = new ArrayList<>();
    private final HttpClient http;
    private final Duration requestTimeout;
    private volatile String activeModel;
    private volatile long disabledUntil = 0;
    private volatile String lastError = null;
    private final Map<String, Hint> cache = Collections.synchronizedMap(new LinkedHashMap<String, Hint>() {
        private static final long serialVersionUID = 1L;
        @Override protected boolean removeEldestEntry(Map.Entry<String, Hint> e) { return size() > 300; }
    });
    private final Map<String, String> textCache = Collections.synchronizedMap(new LinkedHashMap<String, String>() {
        private static final long serialVersionUID = 1L;
        @Override protected boolean removeEldestEntry(Map.Entry<String, String> e) { return size() > 100; }
    });

    public Gemini(String apiKey, String baseUrl, String preferredModel, int timeoutSeconds) {
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.baseUrl = (baseUrl == null || baseUrl.isBlank() ? "https://generativelanguage.googleapis.com" : baseUrl).replaceAll("/+$", "");
        LinkedHashSet<String> m = new LinkedHashSet<>();
        if (preferredModel != null && !preferredModel.isBlank()) m.add(preferredModel.trim());
        m.addAll(List.of("gemini-3.7-flash", "gemini-3.5-flash", "gemini-2.5-flash", "gemini-2.0-flash"));
        models.addAll(m);
        this.requestTimeout = Duration.ofSeconds(Math.max(2, timeoutSeconds));
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    public boolean configured() { return !apiKey.isEmpty(); }

    public String lastError() { return lastError; }

    public String activeModel() { return activeModel != null ? activeModel : models.get(0); }

    // ------------------------------------------------------------------- API
    /** Asks Gemini for a move suggestion for the player to move. Results are cached per position. */
    public Hint suggest(String[] board, int size, int win, String[] syms, int turn, Engine.Tactics tactics, List<Integer> candidates)
            throws GeminiException {
        String cacheKey = size + "|" + win + "|" + turn + "|" + String.join(",", board) + "|" + syms.length;
        Hint cached = cache.get(cacheKey);
        if (cached != null) return cached;
        Generated text = generate("You are a concise coach for an N-player Tic-Tac-Toe style game. Always answer with the requested JSON only.",
                buildPrompt(board, size, win, syms, turn, tactics, candidates), 2048, 0.2, true);
        Hint h = parseHint(text.model, text.text);
        cache.put(cacheKey, h);
        return h;
    }

    /** Short friendly post-game commentary (plain text). Cached by prompt. */
    public String commentary(String prompt) throws GeminiException {
        String cached = textCache.get(prompt);
        if (cached != null) return cached;
        Generated g = generate("You are an upbeat, concise game coach. Reply with 2-3 short sentences of plain text, no markdown, no lists.",
                prompt, 1024, 0.7, false);
        String t = g.text.strip();
        if (t.length() > 600) t = t.substring(0, 600);
        if (t.isEmpty()) throw new GeminiException("Gemini returned empty commentary");
        textCache.put(prompt, t);
        return t;
    }

    private static final class Generated {
        final String model, text;
        Generated(String model, String text) { this.model = model; this.text = text; }
    }

    /**
     * One hardened request path shared by hints and commentary: model fallback on 404, circuit-breaker on
     * auth/quota errors, key only in the header, thought-parts skipped.
     */
    private Generated generate(String system, String prompt, int maxTokens, double temperature, boolean json) throws GeminiException {
        if (!configured()) throw new GeminiException("GEMINI_API_KEY is not configured");
        long now = System.currentTimeMillis();
        if (now < disabledUntil) throw new GeminiException("Gemini temporarily disabled: " + lastError);

        Map<String, Object> genCfg = Json.obj("temperature", temperature, "maxOutputTokens", maxTokens);
        if (json) genCfg.put("responseMimeType", "application/json");
        String body = Json.stringify(Json.obj(
                "systemInstruction", Json.obj("parts", List.of(Json.obj("text", system))),
                "contents", List.of(Json.obj("role", "user", "parts", List.of(Json.obj("text", prompt)))),
                "generationConfig", genCfg));

        List<String> order = new ArrayList<>();
        if (activeModel != null) order.add(activeModel);
        for (String m : models) if (!order.contains(m)) order.add(m);

        String failure = "no model responded";
        for (String model : order) {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/v1beta/models/" + model + ":generateContent"))
                        .timeout(requestTimeout)
                        .header("Content-Type", "application/json")
                        .header("x-goog-api-key", apiKey)
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build();
                HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
                int sc = res.statusCode();
                if (sc == 200) {
                    String text = extractText(res.body());
                    activeModel = model;
                    lastError = null;
                    return new Generated(model, text);
                }
                String msg = errorMessage(res.body());
                failure = "HTTP " + sc + " from " + model + (msg.isEmpty() ? "" : ": " + msg);
                if (sc == 404 || (sc == 400 && msg.toLowerCase(Locale.ROOT).contains("model"))) continue; // try next model name
                if (sc == 401 || sc == 403) disabledUntil = now + 5 * 60_000L;   // bad / unauthorised key
                else if (sc == 429) disabledUntil = now + 60_000L;               // quota - back off a minute
                break;
            } catch (java.io.IOException | InterruptedException e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                failure = "network error calling " + model + ": " + e.getClass().getSimpleName();
                break;
            } catch (GeminiException e) {
                failure = e.getMessage();
                break;
            }
        }
        lastError = failure;
        throw new GeminiException(failure);
    }

    /** A Gemini move is accepted only if it is legal and respects forced tactics. */
    public static boolean acceptable(Hint h, String[] board, Engine.Tactics t) {
        if (h == null || h.move < 0 || h.move >= board.length || !Game.EMPTY.equals(board[h.move])) return false;
        if (!t.wins.isEmpty()) return t.wins.contains(h.move);
        if (!t.blocks.isEmpty()) return t.blocks.contains(h.move);
        return true;
    }

    // ----------------------------------------------------------------- prompt
    static String buildPrompt(String[] b, int size, int win, String[] syms, int turn, Engine.Tactics t, List<Integer> candidates) {
        StringBuilder sb = new StringBuilder();
        sb.append("Game: ").append(syms.length).append("-player Tic-Tac-Toe on a ").append(size).append("x").append(size)
                .append(" board. A player wins by getting ").append(win).append(" of their symbol in a straight line ")
                .append("(row, column or diagonal). Players move in this order: ").append(String.join(", ", syms)).append(".\n");
        sb.append("Cells are numbered 0..").append(b.length - 1).append(" row by row (index = row*").append(size).append(" + column).\n\n");
        sb.append("Board ('.' = empty):\n");
        for (int r = 0; r < size; r++) {
            for (int c = 0; c < size; c++) {
                String cell = b[r * size + c];
                sb.append(Game.EMPTY.equals(cell) ? "." : cell);
                if (c < size - 1) sb.append(' ');
            }
            sb.append('\n');
        }
        sb.append('\n');
        for (String s : syms) {
            List<Integer> cells = new ArrayList<>();
            for (int i = 0; i < b.length; i++) if (s.equals(b[i])) cells.add(i);
            sb.append(s).append(" occupies: ").append(cells.isEmpty() ? "none" : cells.toString()).append('\n');
        }
        sb.append("Empty (legal) cells: ").append(Game.empties(b)).append("\n\n");
        sb.append("You are coaching the player whose symbol is ").append(syms[turn]).append(" (it is their move).\n");
        sb.append("Engine analysis:\n");
        sb.append("- Cells that win immediately for ").append(syms[turn]).append(": ").append(t.wins.isEmpty() ? "none" : t.wins.toString()).append('\n');
        sb.append("- Cells that block an opponent's immediate win: ").append(t.blocks.isEmpty() ? "none" : t.blocks.toString()).append('\n');
        sb.append("- Strongest cells by positional score: ").append(candidates).append("\n\n");
        sb.append("Rules for your answer: if an immediate winning cell exists you MUST pick one. Otherwise, if a blocking cell exists you MUST pick one. ")
                .append("Otherwise choose the cell that creates the most winning potential while limiting opponents; prefer the strongest cells listed.\n");
        sb.append("Reply with ONLY this JSON and nothing else: {\"move\": <cell index>, \"reasoning\": \"<one or two short sentences explaining why>\"}");
        return sb.toString();
    }

    // ---------------------------------------------------------------- parsing
    private static String extractText(String responseBody) throws GeminiException {
        try {
            Map<String, Object> root = Json.parseObject(responseBody);
            List<Object> cands = Json.list(root, "candidates");
            if (cands == null || cands.isEmpty()) throw new GeminiException("Gemini returned no candidates (blocked or empty)");
            Map<String, Object> content = Json.map(Json.map(cands.get(0)).get("content"));
            if (content == null) throw new GeminiException("Gemini candidate has no content");
            List<Object> parts = Json.list(content, "parts");
            if (parts == null) throw new GeminiException("Gemini candidate has no parts");
            StringBuilder text = new StringBuilder();
            for (Object p : parts) {
                Map<String, Object> pm = Json.map(p);
                if (pm == null || Boolean.TRUE.equals(pm.get("thought"))) continue;
                Object t = pm.get("text");
                if (t instanceof String) text.append((String) t);
            }
            return text.toString();
        } catch (Json.JsonException e) {
            throw new GeminiException("Could not parse Gemini reply: " + e.getMessage());
        }
    }

    private static Hint parseHint(String model, String s) throws GeminiException {
        try {
            int a = s.indexOf('{'), z = s.lastIndexOf('}');
            if (a < 0 || z <= a) throw new GeminiException("Gemini reply did not contain JSON");
            Map<String, Object> obj = Json.parseObject(s.substring(a, z + 1));
            if (!(obj.get("move") instanceof Number) && !(obj.get("move") instanceof String))
                throw new GeminiException("Gemini JSON has no move");
            int move = Json.integer(obj, "move", -1);
            String why = Json.str(obj, "reasoning", "").strip();
            if (why.length() > 400) why = why.substring(0, 400);
            return new Hint(move, why, model);
        } catch (Json.JsonException e) {
            throw new GeminiException("Could not parse Gemini reply: " + e.getMessage());
        }
    }

    private static String errorMessage(String body) {
        try {
            Map<String, Object> root = Json.parseObject(body);
            Map<String, Object> err = Json.map(root.get("error"));
            if (err != null) {
                String m = Json.str(err, "message", "");
                return m.length() > 160 ? m.substring(0, 160) : m;
            }
        } catch (RuntimeException ignored) {}
        return "";
    }
}
