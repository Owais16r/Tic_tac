package tictactoe;

import java.util.*;
import java.util.regex.Pattern;

/** All REST endpoints (names kept from the first version of the app so the UI keeps working). */
public final class Api {
    private static final Pattern USERNAME = Pattern.compile("^[A-Za-z0-9_.-]{3,20}$");
    private static final long TOKEN_TTL_SECONDS = 24 * 3600;

    private final Store store;
    private final Gemini gemini;
    private final RoomManager rooms;
    private final Metrics metrics;
    private final byte[] jwtSecret;
    private final String adminName;
    private final boolean trustProxy;
    private final RateLimiter limiter = new RateLimiter();
    private final long startedAt = System.currentTimeMillis();
    private final Random rnd = new Random();

    public Api(Store store, Gemini gemini, RoomManager rooms, Metrics metrics, byte[] jwtSecret, String adminName, boolean trustProxy) {
        this.metrics = metrics;
        this.store = store;
        this.gemini = gemini;
        this.rooms = rooms;
        this.jwtSecret = jwtSecret;
        this.adminName = adminName;
        this.trustProxy = trustProxy;
    }

    public void register(WebServer ws) {
        ws.route("GET", "/health", this::health);
        ws.route("POST", "/register", this::register);
        ws.route("POST", "/login", this::login);
        ws.route("GET", "/me", this::me);
        ws.route("GET", "/history", this::history);
        ws.route("GET", "/leaderboard", this::leaderboard);
        ws.route("GET", "/rooms", this::openRooms);
        ws.route("GET", "/profile", this::profile);
        ws.route("GET", "/achievements", this::achievementCatalog);
        ws.route("POST", "/review", this::review);
        ws.route("GET", "/admin/dashboard", this::adminDashboard);
        ws.route("POST", "/save_match", this::saveMatch);
        ws.route("POST", "/ai_move", this::aiMove);
        ws.route("POST", "/get_heatmap", this::heatmap);
        ws.route("POST", "/ai_hint", this::aiHint);
    }

    // ------------------------------------------------------------------ helpers
    private String ip(Request r) { return r.clientIp(trustProxy); }

    /** Canonical username from a valid Bearer token, or null. */
    private String authUser(Request r) {
        String h = r.header("authorization");
        if (h == null || !h.regionMatches(true, 0, "Bearer ", 0, 7)) return null;
        String sub = Crypto.jwtVerify(h.substring(7).trim(), jwtSecret);
        Store.User u = sub == null ? null : store.findUser(sub);
        return u == null ? null : u.username;
    }

    private Map<String, Object> body(Request r) {
        try {
            return Json.parseObject(r.bodyString());
        } catch (Json.JsonException e) {
            return null;
        }
    }

    private Response tooMany() { return Response.error(429, "Too many requests. Please slow down."); }

    private static Map<String, Object> userView(Store.User u) {
        return Json.obj("username", u.username, "elo", u.elo, "tier", Achievements.tier(u.elo),
                "wins", u.wins, "losses", u.losses, "draws", u.draws, "streak", u.streak, "best_streak", u.bestStreak,
                "achievements_unlocked", u.achievements.size());
    }

    // ------------------------------------------------------------------- health
    private Response health(Request r) {
        return Response.ok(Json.obj("status", "ok", "uptime_seconds", (System.currentTimeMillis() - startedAt) / 1000,
                "rooms", rooms.count(), "users", store.userCount(), "matches", store.matchCount(),
                "ws_active", metrics.wsActive.get(),
                "gemini", Json.obj("configured", gemini.configured(), "model", gemini.activeModel(), "last_error", gemini.lastError())));
    }

    // --------------------------------------------------------------------- auth
    private Response register(Request r) {
        if (!limiter.allow("register|" + ip(r), 30, 60_000)) return tooMany();
        Map<String, Object> d = body(r);
        if (d == null) return Response.error(400, "Invalid JSON.");
        String username = Json.str(d, "username", "").strip();
        String password = Json.str(d, "password", "");
        if (username.isEmpty() || password.isEmpty()) return Response.error(400, "Username and password cannot be empty.");
        if (username.length() < 3) return Response.error(400, "Username must be at least 3 characters long.");
        if (!USERNAME.matcher(username).matches())
            return Response.error(400, "Username may only contain letters, digits, '_', '.' and '-' (max 20 characters).");
        if (password.length() < 6) return Response.error(400, "Password must be at least 6 characters long.");
        if (password.length() > 128) return Response.error(400, "Password is too long.");
        if (username.equalsIgnoreCase(adminName)) return Response.error(400, "That username is reserved.");
        if (store.createUser(username, Crypto.hashPassword(password)) == null) return Response.error(400, "Username already exists.");
        System.out.println("[auth] registered '" + username + "'");
        return Response.ok(Json.obj("success", true, "message", "User registered successfully"));
    }

    private Response login(Request r) {
        if (!limiter.allow("loginip|" + ip(r), 200, 60_000)) return tooMany();
        Map<String, Object> d = body(r);
        if (d == null) return Response.error(400, "Invalid JSON.");
        String username = Json.str(d, "username", "").strip();
        String password = Json.str(d, "password", "");
        // Brute-force guard per account+IP (many students may share one NAT address, so not per IP alone).
        if (!limiter.allow("login|" + ip(r) + "|" + username.toLowerCase(Locale.ROOT), 8, 60_000)) return tooMany();
        if (username.isEmpty() || password.isEmpty()) return Response.error(400, "Please provide credentials.");
        Store.User u = store.findUser(username);
        // Always run a hash comparison so response time does not reveal whether the user exists.
        boolean ok = Crypto.verifyPassword(password, u != null ? u.passwordHash : "pbkdf2$120000$AAAAAAAAAAAAAAAAAAAAAA==$AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=");
        if (u != null && ok) {
            System.out.println("[auth] login '" + u.username + "'");
            return Response.ok(Json.obj("success", true, "access_token", Crypto.jwtSign(u.username, TOKEN_TTL_SECONDS, jwtSecret),
                    "username", u.username, "elo", u.elo));
        }
        System.out.println("[auth] failed login for '" + username.replaceAll("[^A-Za-z0-9_.-]", "?") + "'");
        return Response.error(401, "Invalid username or password.");
    }

    private Response me(Request r) {
        String user = authUser(r);
        if (user == null) return Response.error(401, "Unauthorized");
        Map<String, Object> v = userView(store.findUser(user));
        v.put("success", true);
        v.put("admin", user.equalsIgnoreCase(adminName));
        return Response.ok(v);
    }

    // ------------------------------------------------------------------ queries
    private Response history(Request r) {
        String user = authUser(r);
        if (user == null) return Response.error(401, "Unauthorized");
        List<Object> out = new ArrayList<>();
        for (Store.Match m : store.recentFor(user, 5)) {
            out.add(Json.obj("id", m.id, "size", m.size, "players", m.players, "win", m.win, "winner", m.winner,
                    "mode", m.mode, "timestamp", m.timestamp, "move_log", m.moveLog));
        }
        return Response.ok(out);
    }

    private Response leaderboard(Request r) {
        List<Object> out = new ArrayList<>();
        for (Store.User u : store.topUsers(10)) {
            if (u.username.equalsIgnoreCase(adminName)) continue;
            out.add(userView(u));
        }
        return Response.ok(out);
    }

    private Response openRooms(Request r) {
        return Response.ok(rooms.lobby());
    }

    private Response adminDashboard(Request r) {
        String user = authUser(r);
        if (user == null) return Response.error(401, "Unauthorized");
        if (!user.equalsIgnoreCase(adminName)) return Response.error(403, "Access denied. Admin rights required.");
        List<Object> users = new ArrayList<>();
        for (Store.User u : store.allUsers()) users.add(userView(u));
        List<Object> matches = new ArrayList<>();
        for (Store.Match m : store.allMatches())
            matches.add(Json.obj("id", m.id, "size", m.size, "players", m.players, "winner", m.winner, "mode", m.mode, "participants", m.participants));
        return Response.ok(Json.obj("success", true, "total_users", users.size(), "users", users,
                "total_matches", matches.size(), "match_history", matches, "active_rooms", rooms.count(),
                "metrics", metrics.snapshot(), "rooms", rooms.allRooms()));
    }

    // --------------------------------------------------------------- save match
    /** Records a finished AI or local match played in the browser. Online matches are recorded by the server itself. */
    private Response saveMatch(Request r) {
        if (!limiter.allow("save|" + ip(r), 120, 60_000)) return tooMany();
        Map<String, Object> d = body(r);
        if (d == null) return Response.error(400, "Invalid JSON.");
        String user = authUser(r);                                     // optional
        String mode = Json.str(d, "mode", "local");
        if (!mode.equals("ai") && !mode.equals("local")) return Response.error(400, "Online matches are recorded by the server.");
        int players = Json.integer(d, "players", 2);
        if (players < Game.MIN_PLAYERS || players > Game.MAX_PLAYERS) return Response.error(400, "Invalid player count.");
        int size = Game.boardSizeFor(players);
        int win = Json.integer(d, "win", Game.defaultWin(players));
        if (!Game.validWin(players, win)) win = Game.defaultWin(players);
        String winner = Json.str(d, "winner", "Unknown");
        if (winner.length() > 40) winner = winner.substring(0, 40);
        String difficulty = Json.str(d, "difficulty", "medium");

        List<Object> rawLog = Json.list(d, "move_log");
        List<Object> log = new ArrayList<>();
        if (rawLog != null) {
            for (Object o : rawLog) {
                Map<String, Object> m = Json.map(o);
                if (m == null || log.size() >= size * size) continue;
                log.add(Json.obj("index", Json.integer(m, "index", -1), "symbol", Json.str(m, "symbol", "")));
            }
        }

        Store.Match m = new Store.Match();
        m.size = size; m.players = players; m.win = win; m.winner = winner; m.mode = mode; m.moveLog = log;
        if (user != null) m.participants.add(user);
        int verifiedSeat = verifyLog(log, size, win, players);            // -2 invalid, -1 draw, else winning seat
        boolean verified = verifiedSeat != -2 && claimMatches(winner, verifiedSeat);
        if (verified && verifiedSeat >= 0) m.winnerName = (mode.equals("ai") && verifiedSeat == 0) ? user : null;
        store.addMatch(m);

        Map<String, Object> resp = Json.obj("success", true, "verified", verified);
        if (user != null && mode.equals("ai") && players == 2 && verified) {
            if (!limiter.allow("rated|" + user, 4, 60_000)) {
                resp.put("elo_delta", 0);
            } else {
                Store.User u = store.findUser(user);
                int aiRating = difficulty.equalsIgnoreCase("easy") ? 1000 : difficulty.equalsIgnoreCase("hard") ? 1400 : 1200;
                double score = verifiedSeat == 0 ? 1.0 : verifiedSeat == 1 ? 0.0 : 0.5;
                int delta = Elo.duel(u.elo, aiRating, score);
                int outcome = verifiedSeat == 0 ? 1 : verifiedSeat == 1 ? -1 : 0;
                int own = 0;
                for (Object o : log) if (symbolsOf(o).equals(Game.SYMBOLS[0])) own++;
                List<String> unlocked = store.recordResult(user, delta, outcome,
                        new Achievements.Context("ai", difficulty.toLowerCase(Locale.ROOT), 2, 3, outcome, own));
                resp.put("elo_delta", delta);
                resp.put("new_achievements", unlocked);
            }
            resp.put("elo", store.findUser(user).elo);
        }
        return Response.ok(resp);
    }

    /**
     * Replays a client-reported move log. Returns the winning seat, -1 for a full-board draw (or an
     * unfinished log), or -2 if the log is impossible (bad index, reused cell, moves after a win).
     */
    static int verifyLog(List<Object> log, int size, int win, int players) {
        String[] syms = Game.symbolsFor(players);
        String[] b = Game.emptyBoard(size);
        int winner = -1;
        for (Object o : log) {
            Map<String, Object> m = Json.map(o);
            int idx = Json.integer(m, "index", -1);
            String sym = Json.str(m, "symbol", "");
            int seat = Arrays.asList(syms).indexOf(sym);
            if (winner >= 0 || seat < 0 || idx < 0 || idx >= b.length || !Game.EMPTY.equals(b[idx])) return -2;
            b[idx] = sym;
            if (Game.winsAt(b, size, win, idx)) winner = seat;
        }
        return winner;
    }

    private static String symbolsOf(Object o) {
        Map<String, Object> m = Json.map(o);
        return m == null ? "" : Json.str(m, "symbol", "");
    }

    private static boolean claimMatches(String claim, int seat) {
        if (claim.equalsIgnoreCase("Draw")) return seat == -1;
        if (seat < 0) return false;
        return claim.startsWith("Player " + (seat + 1) + " ");
    }

    // ----------------------------------------------------------------- AI endpoints
    /** Parsed + validated position shared by /ai_move, /get_heatmap and /ai_hint. */
    private static final class Position {
        String[] board;
        int size, win, players, turn;
        String[] syms;
        String error;
    }

    private Position position(Map<String, Object> d) {
        Position p = new Position();
        List<Object> raw = Json.list(d, "board");
        if (raw == null) { p.error = "Missing board."; return p; }
        p.board = new String[raw.size()];
        for (int i = 0; i < p.board.length; i++) {
            Object c = raw.get(i);
            String s = c == null ? "" : String.valueOf(c);
            p.board[i] = s.isBlank() ? Game.EMPTY : s;
        }
        p.size = Game.sizeOf(p.board);
        if (p.size < 0) { p.error = "Board must have 9, 25 or 49 cells."; return p; }
        p.players = Json.integer(d, "players", 2);
        if (p.players < Game.MIN_PLAYERS || p.players > Game.MAX_PLAYERS) { p.error = "Players must be between 2 and 6."; return p; }
        p.win = Json.integer(d, "win", Math.min(Game.defaultWin(p.players), p.size));
        if (p.win < 3 || p.win > p.size) { p.error = "Invalid winning length."; return p; }
        p.syms = Game.symbolsFor(p.players);
        int filled = 0;
        for (String c : p.board) if (!Game.EMPTY.equals(c)) filled++;
        p.turn = Json.integer(d, "turn", filled % p.players);
        if (p.turn < 0 || p.turn >= p.players) { p.error = "Invalid turn."; return p; }
        return p;
    }

    private Response aiMove(Request r) {
        if (!limiter.allow("ai|" + ip(r), 900, 60_000)) return tooMany();
        Map<String, Object> d = body(r);
        if (d == null) return Response.error(400, "Invalid JSON.");
        Position p = position(d);
        if (p.error != null) return Response.error(400, p.error);
        if (Game.empties(p.board).isEmpty()) return Response.ok(Json.obj("success", true, "move", -1));
        Engine.Difficulty diff = Engine.Difficulty.parse(Json.str(d, "difficulty", "medium"));
        Engine.Choice c = Engine.bestMove(p.board, p.size, p.win, p.syms, p.turn, diff, rnd);
        double[] prob = Engine.winProbabilities(p.board, p.size, p.win, p.players, p.turn, 300, rnd);
        return Response.ok(Json.obj("success", true, "move", c.move, "reasoning", c.reasoning,
                "difficulty", diff.name().toLowerCase(Locale.ROOT), "probability", Math.round(prob[p.turn])));
    }

    private Response heatmap(Request r) {
        if (!limiter.allow("heat|" + ip(r), 1200, 60_000)) return tooMany();
        Map<String, Object> d = body(r);
        if (d == null) return Response.error(400, "Invalid JSON.");
        Position p = position(d);
        if (p.error != null) return Response.error(400, p.error);
        double[] heat = Engine.heatmap(p.board, p.size, p.win, p.syms, p.turn);
        double[] prob = Engine.winProbabilities(p.board, p.size, p.win, p.players, p.turn, 400, rnd);
        double[] perSeat = Arrays.copyOf(prob, p.players);
        return Response.ok(Json.obj("success", true, "heatmap", heat, "probabilities", perSeat, "draw", prob[p.players], "turn", p.turn));
    }

    /**
     * AI coach. Gemini proposes a move + explanation; the local engine checks it (legal? respects forced
     * win / forced block?) and replaces it if it is not acceptable or Gemini is unavailable.
     */
    private Response aiHint(Request r) {
        String user = authUser(r);
        if (user == null) return Response.error(401, "Please log in to use the AI coach.");
        if (!limiter.allow("hint|" + user, 15, 60_000)) return tooMany();
        Map<String, Object> d = body(r);
        if (d == null) return Response.error(400, "Invalid JSON.");
        Position p = position(d);
        if (p.error != null) return Response.error(400, p.error);
        List<Integer> empt = Game.empties(p.board);
        if (empt.isEmpty()) return Response.error(400, "The board is full.");

        Engine.Tactics t = Engine.tactics(p.board, p.size, p.win, p.syms, p.turn);
        List<Integer> candidates = Engine.topCells(p.board, p.size, p.win, p.syms, p.turn, 5);
        Map<String, Object> resp = Json.obj("success", true, "gemini_configured", gemini.configured());
        String fallbackReason = null;

        if (gemini.configured()) {
            try {
                Gemini.Hint h = gemini.suggest(p.board, p.size, p.win, p.syms, p.turn, t, candidates);
                if (Gemini.acceptable(h, p.board, t)) {
                    resp.put("move", h.move);
                    resp.put("reasoning", h.reasoning.isEmpty() ? "Gemini recommends this cell." : h.reasoning);
                    resp.put("source", "gemini");
                    resp.put("model", h.model);
                    return Response.ok(resp);
                }
                fallbackReason = "Gemini suggested a move that fails the engine's safety check";
            } catch (Gemini.GeminiException e) {
                fallbackReason = e.getMessage();
                System.err.println("[gemini] " + e.getMessage());
            }
        } else {
            fallbackReason = "GEMINI_API_KEY is not configured on the server";
        }

        Engine.Choice c = Engine.bestMove(p.board, p.size, p.win, p.syms, p.turn, Engine.Difficulty.HARD, rnd);
        resp.put("move", c.move);
        resp.put("reasoning", c.reasoning);
        resp.put("source", "local");
        resp.put("fallback_reason", fallbackReason);
        return Response.ok(resp);
    }

    // ------------------------------------------------------------ profiles / achievements
    private Response achievementCatalog(Request r) { return Response.ok(Achievements.catalogView()); }

    private Response profile(Request r) {
        String me = authUser(r);
        if (me == null) return Response.error(401, "Please log in to view profiles.");
        String name = r.query.getOrDefault("user", me);
        Store.User u = store.findUser(name);
        if (u == null || u.username.equalsIgnoreCase(adminName) && !me.equalsIgnoreCase(adminName))
            return Response.error(404, "No such player.");
        int games = u.wins + u.losses + u.draws;
        List<Object> ach = new ArrayList<>();
        for (Achievements.Def d : Achievements.CATALOG) {
            Long at = u.achievements.get(d.id);
            ach.add(Json.obj("id", d.id, "name", d.name, "description", d.description, "icon", d.icon,
                    "unlocked", at != null, "at", at));
        }
        List<Object> hist = new ArrayList<>();
        for (long[] h : u.eloHistory) hist.add(List.of(h[0], h[1]));
        List<Object> recent = new ArrayList<>();
        for (Store.Match m : store.recentFor(u.username, 5)) {
            String result = "played";
            if ("Draw".equals(m.winner)) result = "draw";
            else if ("online".equals(m.mode)) result = m.winnerName == null ? "abandoned" : m.winnerName.equalsIgnoreCase(u.username) ? "win" : "loss";
            else if ("ai".equals(m.mode)) result = m.winner != null && m.winner.startsWith("Player 1") ? "win" : "loss";
            recent.add(Json.obj("mode", m.mode, "players", m.players, "size", m.size, "result", result, "timestamp", m.timestamp));
        }
        int rank = 1;
        for (Store.User o : store.allUsers()) if (!o.username.equalsIgnoreCase(adminName) && o.elo > u.elo) rank++;
        Map<String, Object> v = userView(u);
        v.put("success", true);
        v.put("games", games);
        v.put("win_rate", games == 0 ? 0 : Math.round(u.wins * 100.0 / games));
        v.put("rank", rank);
        v.put("member_since", u.createdAt);
        v.put("achievements", ach);
        v.put("elo_history", hist);
        v.put("recent", recent);
        v.put("is_me", u.username.equalsIgnoreCase(me));
        return Response.ok(v);
    }

    // ----------------------------------------------------------------- game review
    /** Move-by-move analysis of a finished game, with optional Gemini commentary (engine summary as fallback). */
    private Response review(Request r) {
        if (!limiter.allow("review|" + ip(r), 90, 60_000)) return tooMany();
        Map<String, Object> d = body(r);
        if (d == null) return Response.error(400, "Invalid JSON.");
        int players = Json.integer(d, "players", 2);
        if (players < Game.MIN_PLAYERS || players > Game.MAX_PLAYERS) return Response.error(400, "Invalid player count.");
        int size = Game.boardSizeFor(players);
        int win = Json.integer(d, "win", Game.defaultWin(players));
        if (!Game.validWin(players, win)) win = Game.defaultWin(players);
        List<Object> raw = Json.list(d, "move_log");
        List<Object> log = new ArrayList<>();
        if (raw != null) for (Object o : raw) {
            Map<String, Object> m = Json.map(o);
            if (m == null || log.size() >= size * size) continue;
            log.add(Json.obj("index", Json.integer(m, "index", -1), "symbol", Json.str(m, "symbol", "")));
        }
        if (log.isEmpty()) return Response.error(400, "There are no moves to review.");
        Review.Result res = Review.analyze(log, size, win, players);
        if (res.moves.isEmpty()) return Response.error(400, "The move log is not a valid game.");

        List<Object> moves = new ArrayList<>();
        for (Review.MoveEval ev : res.moves) moves.add(ev.toMap());
        String summary = Review.templateSummary(res, players);
        String source = "engine";
        String fallback = null;
        if (Json.bool(d, "commentary", false)) {
            String user = authUser(r);
            if (user == null) fallback = "Log in to get AI commentary.";
            else if (!gemini.configured()) fallback = "GEMINI_API_KEY is not configured on the server";
            else if (!limiter.allow("commentary|" + user, 8, 60_000)) fallback = "Too many commentary requests - slow down.";
            else {
                try {
                    summary = gemini.commentary(Review.commentaryPrompt(res, players, size, win));
                    source = "gemini";
                } catch (Gemini.GeminiException e) {
                    fallback = e.getMessage();
                    System.err.println("[gemini] commentary: " + e.getMessage());
                }
            }
        }
        Map<String, Object> out = Json.obj("success", true, "exact", res.exact, "moves", moves, "accuracy", res.accuracy,
                "counts", res.counts, "qualities", Review.QUALITIES, "turning_point", res.turningPoint,
                "summary", summary, "summary_source", source);
        if (fallback != null) out.put("fallback_reason", fallback);
        return Response.ok(out);
    }
}
