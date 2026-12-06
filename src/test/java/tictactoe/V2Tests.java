package tictactoe;

import java.util.*;

import static tictactoe.IntegrationTests.*;
import static tictactoe.TestKit.*;

/** Matchmaking, room options, resign/draw offers, emotes, achievements, profiles, review, metrics, headers. */
final class V2Tests {
    static final String X = Game.SYMBOLS[0], O = Game.SYMBOLS[1], T = Game.SYMBOLS[2];

    static Map<String, Object> findMatch(int players) { return Json.obj("type", "find_match", "players", players); }

    static boolean seenType(Ws w, String type) { return w.has(m -> type.equals(m.get("type"))); }

    static void run() throws Exception {
        quickMatch();
        roomOptions();
        resignDrawEmotes();
        progression();
        review();
        opsAndSecurity();
    }

    // ------------------------------------------------------------------ Quick Match
    static void quickMatch() throws Exception {
        section("Quick Match (ELO-based matchmaking)");
        try (Env env = new Env(Map.of("MATCH_BASE_ELO_WINDOW", "60", "MATCH_WIDEN_PER_SECOND", "0"), null, null)) {
            test("two similar-rated players are paired instantly into a private room and the match starts", () -> {
                try (Ws a = env.ws(env.register("qm_a")); Ws b = env.ws(env.register("qm_b"))) {
                    a.send(findMatch(2));
                    eq("searching", a.next("queue_status", 2000).get("state"), "queued");
                    b.send(findMatch(2));
                    eq("found", a.next(m -> "queue_status".equals(m.get("type")) && "found".equals(m.get("state")), 2000).get("state"), "found");
                    a.next("room_joined", 2000); b.next("room_joined", 2000);
                    Map<String, Object> st = a.awaitState(s -> "active".equals(s.get("status")), 3000);
                    eq(true, st.get("private"), "quick-match rooms are private");
                    check(env.get("/rooms", null).list().stream().noneMatch(r -> s(Json.map(r).get("room")).equals(st.get("room"))), "not shown in the lobby");
                }
            });
            test("players far apart in ELO are NOT paired; cancel works; a close player is matched instead", () -> {
                String tLo = env.register("qm_lo"), tHi = env.register("qm_hi"), tLo2 = env.register("qm_lo2");
                env.app.store.recordResult("qm_hi", 300, 1, null);                   // 1500 vs 1200: far outside +/-60
                try (Ws hi = env.ws(tHi); Ws lo = env.ws(tLo); Ws lo2 = env.ws(tLo2)) {
                    hi.send(findMatch(2)); lo.send(findMatch(2));
                    Thread.sleep(2600);
                    check(!seenType(hi, "room_joined") && !seenType(lo, "room_joined"), "a 300-point gap must not match with a 60-point window");
                    hi.send(Json.obj("type", "cancel_match"));
                    check(hi.next(m -> "queue_status".equals(m.get("type")) && "idle".equals(m.get("state")), 2000) != null, "cancel acknowledged");
                    lo2.send(findMatch(2));
                    lo.next("room_joined", 4000); lo2.next("room_joined", 4000);
                    check(!seenType(hi, "room_joined"), "the cancelled player was not pulled into the match");
                }
            });
            test("queue rules: no double search, none while in a room, bad player count rejected, disconnect leaves the queue", () -> {
                try (Ws a = env.ws(env.register("qm_r1")); Ws b = env.ws(env.register("qm_r2"))) {
                    a.send(findMatch(4)); a.next("queue_status", 2000);
                    a.send(findMatch(4)); check(isErr(a.next("error", 2000), "already searching"), "double search");
                    b.send(findMatch(9)); check(isErr(b.next("error", 2000), "between 2 and 6"), "bad count");
                    b.send(Json.obj("type", "create_room", "players", 2)); b.next("room_joined", 2000);
                    b.send(findMatch(2)); check(isErr(b.next("error", 2000), "Leave your current room"), "in a room");
                    a.abruptClose();
                    Thread.sleep(300);
                    check(env.app.matchmaker.size() == 0, "queue entry removed when the socket dies, size=" + env.app.matchmaker.size());
                }
            });
            test("three queued players form a 3-player 5x5 match", () -> {
                Ws[] w = new Ws[3];
                try {
                    for (int k = 0; k < 3; k++) w[k] = env.ws(env.register("qm_t" + k));
                    for (Ws x : w) x.send(findMatch(3));
                    for (Ws x : w) x.next("room_joined", 4000);
                    Map<String, Object> st = w[0].awaitState(s -> "active".equals(s.get("status")), 3000);
                    eq(5, i(st.get("size")), "5x5"); eq(3, i(st.get("players")), "3 players");
                } finally { for (Ws x : w) if (x != null) x.close(); }
            });
        }
        try (Env env = new Env(Map.of("MATCH_BASE_ELO_WINDOW", "10", "MATCH_WIDEN_PER_SECOND", "400"), null, null)) {
            test("the accepted rating gap widens with waiting time, so nobody waits forever", () -> {
                String tLo = env.register("qw_lo"), tHi = env.register("qw_hi");
                env.app.store.recordResult("qw_hi", 300, 1, null);
                try (Ws hi = env.ws(tHi); Ws lo = env.ws(tLo)) {
                    hi.send(findMatch(2)); lo.send(findMatch(2));
                    check(!seenType(lo, "room_joined"), "not instantly");
                    lo.next("room_joined", 6000); hi.next("room_joined", 3000);
                }
            });
        }
    }

    // ---------------------------------------------------------------- Room options
    static void roomOptions() throws Exception {
        section("Room options: turn timer, private rooms, lobby of live matches");
        try (Env env = new Env(Map.of("TURN_SECONDS", "1"), null, null)) {
            test("an untimed room (turnSeconds=0) never skips turns", () -> {
                try (Ws a = env.ws(env.register("ro_a")); Ws b = env.ws(env.register("ro_b"))) {
                    a.send(Json.obj("type", "create_room", "players", 2, "turnSeconds", 0));
                    String code = s(a.next("room_joined", 2000).get("room"));
                    b.send(Json.obj("type", "join_room", "room", code)); b.next("room_joined", 2000);
                    Map<String, Object> st = a.awaitState(s -> "active".equals(s.get("status")), 3000);
                    eq(0, i(st.get("turnSeconds")), "reported as untimed"); eq(0, i(st.get("timeLeft")), "no countdown");
                    Thread.sleep(2500);
                    eq(0, i(a.state().get("turn")), "still alice's turn after 2.5 s (default timer would have skipped)");
                    check(!a.has(m -> "notification".equals(m.get("type")) && s(m.get("message")).contains("ran out of time")), "no timeout notifications");
                }
            });
            test("turnSeconds is validated: allowed values are kept, others fall back to the server default", () -> {
                try (Ws a = env.ws(env.register("ro_c"))) {
                    a.send(Json.obj("type", "create_room", "players", 2, "turnSeconds", 30));
                    eq(30, i(a.next("room_joined", 2000).get("turnSeconds")), "30 allowed");
                    a.send(Json.obj("type", "create_room", "players", 2, "turnSeconds", 7));
                    eq(1, i(a.next("room_joined", 2000).get("turnSeconds")), "7 is not offered -> default (1 s in this test server)");
                    a.send(Json.obj("type", "create_room", "players", 2, "turnSeconds", 100000));
                    eq(1, i(a.next("room_joined", 2000).get("turnSeconds")), "absurd value -> default");
                }
            });
            test("private rooms are hidden from the lobby but joinable by code; public live matches can be watched", () -> {
                try (Ws a = env.ws(env.register("ro_d")); Ws b = env.ws(env.register("ro_e")); Ws c = env.ws(env.register("ro_f"))) {
                    a.send(Json.obj("type", "create_room", "players", 2, "private", true, "turnSeconds", 60));
                    String priv = s(a.next("room_joined", 2000).get("room"));
                    eq(true, a.awaitState(s -> true, 2000).get("private"), "state says private");
                    check(env.get("/rooms", null).list().stream().noneMatch(r -> priv.equals(Json.map(r).get("room"))), "hidden while waiting");
                    b.send(Json.obj("type", "join_room", "room", priv)); b.next("room_joined", 2000);
                    a.awaitState(s -> "active".equals(s.get("status")), 3000);
                    check(env.get("/rooms", null).list().stream().noneMatch(r -> priv.equals(Json.map(r).get("room"))), "hidden while live");

                    c.send(Json.obj("type", "create_room", "players", 2, "turnSeconds", 60));
                    String pub = s(c.next("room_joined", 2000).get("room"));
                    Map<String, Object> e = env.get("/rooms", null).list().stream().map(Json::map).filter(r -> pub.equals(r.get("room"))).findFirst().orElse(null);
                    check(e != null && "waiting".equals(e.get("status")) && Boolean.TRUE.equals(e.get("open")), "public waiting room listed as open");
                }
            });
        }
    }

    // ------------------------------------------------- resign / draw offers / emotes
    static void resignDrawEmotes() throws Exception {
        section("Resign, draw offers, emotes, latency probe");
        try (Env env = new Env()) {
            test("resign after a real game start: opponent wins, ELO moves, resigner keeps watching, both get achievements", () -> {
                Object[] d = startDuel(env, "rs_a", "rs_b");
                try (Ws a = (Ws) d[0]; Ws b = (Ws) d[1]) {
                    play(a, b, 0, 1); play(b, a, 3, 2);
                    a.send(Json.obj("type", "resign"));
                    Map<String, Object> fin = b.awaitState(s -> "finished".equals(s.get("status")), 3000);
                    eq(1, i(fin.get("winner")), "bob wins"); check(s(fin.get("reason")).contains("all opponents left"), "reason");
                    eq(16, i(Json.map(fin.get("elo")).get("rs_b")), "winner ELO"); eq(-16, i(Json.map(fin.get("elo")).get("rs_a")), "resigner ELO");
                    check(a.awaitState(s -> "finished".equals(s.get("status")), 3000) != null, "the resigner still receives updates");
                    check(a.has(m -> "notification".equals(m.get("type")) && s(m.get("message")).contains("resigned")), "resignation announced");
                    List<Object> bIds = lst(b.next("achievements", 3000).get("ids"));
                    check(bIds.containsAll(List.of("first_win", "online_debut", "arena_victor")), "winner badges: " + bIds);
                    List<Object> aIds = lst(a.next("achievements", 3000).get("ids"));
                    eq(List.of("online_debut"), aIds, "loser still gets the debut badge");
                    a.send(Json.obj("type", "resign")); check(isErr(a.next("error", 2000), "no running match"), "cannot resign twice");
                }
            });
            test("a player who resigned can still take part in the rematch", () -> {
                Object[] d = startDuel(env, "rm_a", "rm_b");
                try (Ws a = (Ws) d[0]; Ws b = (Ws) d[1]) {
                    a.send(Json.obj("type", "resign"));
                    b.awaitState(s -> "finished".equals(s.get("status")), 3000);
                    b.send(Json.obj("type", "rematch"));
                    for (Ws w : new Ws[]{a, b}) w.awaitState(s -> "active".equals(s.get("status")) && i(s.get("game")) == 2, 3000);
                    eq(true, Json.map(lst(a.state().get("seats")).get(0)).get("active"), "resigned seat is active again");
                    eq(1, i(a.state().get("turn")), "starter rotates to seat 1");
                    play(b, a, 4, 1);
                }
            });
            test("resigning before anyone has moved is unrated (farming protection)", () -> {
                Object[] d = startDuel(env, "rs_c", "rs_d");
                try (Ws a = (Ws) d[0]; Ws b = (Ws) d[1]) {
                    a.send(Json.obj("type", "resign"));
                    Map<String, Object> fin = b.awaitState(s -> "finished".equals(s.get("status")), 3000);
                    check(Json.map(fin.get("elo")).isEmpty(), "no ELO");
                    check(!seenType(b, "achievements"), "no achievements either");
                }
            });
            test("draw offers: spectators cannot offer; decline clears it; a move cancels it; three offers max", () -> {
                Object[] d = startDuel(env, "dr_a", "dr_b");
                try (Ws a = (Ws) d[0]; Ws b = (Ws) d[1]; Ws c = env.ws(env.register("dr_c"))) {
                    c.send(Json.obj("type", "join_room", "room", d[2], "spectator", true)); c.next("room_joined", 2000);
                    c.send(Json.obj("type", "offer_draw")); check(isErr(c.next("error", 2000), "Only players"), "spectator refused");
                    a.send(Json.obj("type", "respond_draw", "accept", true)); check(isErr(a.next("error", 2000), "no draw offer"), "nothing to answer");
                    for (int k = 0; k < 3; k++) {
                        a.send(Json.obj("type", "offer_draw"));
                        // wait on the ordered notification, not on "latest snapshot" (which can still be the previous round's)
                        b.next(m -> "notification".equals(m.get("type")) && s(m.get("message")).contains("offers a draw"), 2000);
                        c.next(m -> "notification".equals(m.get("type")) && s(m.get("message")).contains("offers a draw"), 2000);
                        b.send(Json.obj("type", "respond_draw", "accept", false));
                        // the notification is sent only after the server has processed the decline (a state snapshot could be stale)
                        a.next(m -> "notification".equals(m.get("type")) && s(m.get("message")).contains("declined"), 2000);
                    }
                    a.send(Json.obj("type", "offer_draw")); check(isErr(a.next("error", 2000), "used all your draw offers"), "limit of 3 per game");
                    check(b.has(m -> "notification".equals(m.get("type")) && s(m.get("message")).contains("declined")), "decline announced");
                    // an offer made by bob is cancelled by the next move
                    b.send(Json.obj("type", "offer_draw")); a.awaitState(s -> i(s.get("drawOffer")) == 1, 2000);
                    a.send(mv(4)); a.awaitState(s -> i(s.get("moves")) == 1 && i(s.get("drawOffer")) == -1, 2000);
                }
            });
            test("agreed draw after enough moves is rated (draws counted, achievement); an instant agreed draw is not", () -> {
                Object[] d = startDuel(env, "dg_a", "dg_b");
                try (Ws a = (Ws) d[0]; Ws b = (Ws) d[1]) {
                    play(a, b, 0, 1); play(b, a, 4, 2); play(a, b, 1, 3); play(b, a, 2, 4);    // X0 O4 X1 O2: no win
                    a.send(Json.obj("type", "offer_draw")); b.awaitState(s -> i(s.get("drawOffer")) == 0, 2000);
                    b.send(Json.obj("type", "respond_draw", "accept", true));
                    Map<String, Object> fin = a.awaitState(s -> "finished".equals(s.get("status")), 3000);
                    eq(true, fin.get("draw"), "draw"); eq("draw by agreement", fin.get("reason"), "reason");
                    eq(2, Json.map(fin.get("elo")).size(), "rated draw lists both players (equal ratings -> 0 change)");
                    eq(1, i(env.get("/me", (String) d[3]).map().get("draws")), "draw counted");
                    check(lst(a.next("achievements", 3000).get("ids")).contains("peacemaker"), "Peacemaker badge");
                }
                Object[] d2 = startDuel(env, "dg_c", "dg_d");
                try (Ws a = (Ws) d2[0]; Ws b = (Ws) d2[1]) {
                    a.send(Json.obj("type", "offer_draw")); b.send(Json.obj("type", "respond_draw", "accept", true));
                    Map<String, Object> fin = a.awaitState(s -> "finished".equals(s.get("status")), 3000);
                    eq(true, fin.get("draw"), "draw"); check(Json.map(fin.get("elo")).isEmpty(), "pre-agreed instant draw is unrated");
                }
            });
            test("emotes reach everyone including spectators; unknown ids refused; spam is dropped", () -> {
                Object[] d = startDuel(env, "em_a", "em_b");
                try (Ws a = (Ws) d[0]; Ws b = (Ws) d[1]; Ws c = env.ws(env.register("em_c"))) {
                    c.send(Json.obj("type", "join_room", "room", d[2], "spectator", true)); c.next("room_joined", 2000);
                    a.send(Json.obj("type", "emote", "id", "fire"));
                    for (Ws w : new Ws[]{a, b, c}) { Map<String, Object> m = w.next("emote", 2000); eq("fire", m.get("id"), "id"); eq("em_a", m.get("from"), "sender"); }
                    a.send(Json.obj("type", "emote", "id", "<script>")); check(isErr(a.next("error", 2000), "Unknown emote"), "allow-list");
                    Thread.sleep(800);
                    a.send(Json.obj("type", "emote", "id", "gg")); a.send(Json.obj("type", "emote", "id", "wow")); a.send(Json.obj("type", "emote", "id", "clap"));
                    Thread.sleep(400);
                    long delivered = b.log.stream().filter(m -> "emote".equals(m.get("type"))).count();
                    eq(2L, delivered, "fire + exactly one of the burst");
                    c.send(Json.obj("type", "emote", "id", "hi")); b.next(m -> "emote".equals(m.get("type")) && "em_c".equals(m.get("from")), 2000);
                }
            });
            test("ping echoes the client timestamp (round-trip time measurement)", () -> {
                try (Ws w = env.ws(env.register("lat_a"))) {
                    long t = System.currentTimeMillis();
                    w.send(Json.obj("type", "ping", "t", t));
                    Map<String, Object> pong = w.next("pong", 2000);
                    eq(t, ((Number) pong.get("t")).longValue(), "timestamp echoed");
                    check(((Number) pong.get("server")).longValue() >= t - 5, "server time included");
                }
            });
        }
    }

    // ------------------------------------------------- progression & profiles
    static void progression() throws Exception {
        section("Profiles, ranks, achievements");
        MockGemini mock = new MockGemini();
        try (Env env = new Env(Map.of(), mock, null)) {
            test("profile has tier, rank, win rate, ELO history and the full 13-badge catalogue", () -> {
                Object[] d = startDuel(env, "pf_a", "pf_b");
                try (Ws a = (Ws) d[0]; Ws b = (Ws) d[1]) {
                    play(a, b, 0, 1); play(b, a, 3, 2); play(a, b, 1, 3); play(b, a, 4, 4); a.send(mv(2));
                    a.awaitState(s -> "finished".equals(s.get("status")), 3000);
                    Thread.sleep(150);
                    Res r = env.get("/profile", (String) d[3]);
                    eq(200, r.status, "own profile"); Map<String, Object> p = r.map();
                    eq("pf_a", p.get("username"), "name"); eq(1216, i(p.get("elo")), "elo"); eq("Silver", Json.map(p.get("tier")).get("name"), "1216 is Silver");
                    eq(1, i(p.get("rank")), "top of the ladder among these players"); eq(100, i(p.get("win_rate")), "win rate"); eq(1, i(p.get("streak")), "streak");
                    eq(13, lst(p.get("achievements")).size(), "full catalogue"); eq(2, lst(p.get("elo_history")).size(), "start point + 1 result");
                    Set<String> unlocked = new TreeSet<>();
                    for (Object o : lst(p.get("achievements"))) if (Boolean.TRUE.equals(Json.map(o).get("unlocked"))) unlocked.add(s(Json.map(o).get("id")));
                    check(unlocked.containsAll(Set.of("first_win", "online_debut", "arena_victor")), "unlocked: " + unlocked);
                    check(unlocked.contains("lightning"), "alice won a 3x3 game with exactly 3 of her own moves -> Lightning");
                }
            });
            test("viewing other players, unknown players and anonymous access", () -> {
                String t = env.register("pf_viewer");
                eq(200, env.get("/profile?user=pf_a", t).status, "other player's profile is public to logged-in users");
                eq(404, env.get("/profile?user=nobody_here", t).status, "unknown");
                eq(401, env.get("/profile?user=pf_a", null).status, "anonymous");
                eq(404, env.get("/profile?user=admin", t).status, "admin account is not browsable");
                eq(13, env.get("/achievements", null).list().size(), "public catalogue");
            });
            test("beating the hard AI in 3 moves unlocks AI Slayer + Lightning + First Blood once", () -> {
                String t = env.register("ai_hero");
                Map<String, Object> body = Json.obj("players", 2, "win", 3, "winner", "Player 1 (X)", "mode", "ai", "difficulty", "hard",
                        "move_log", UnitTests.log("X0", "O3", "X1", "O4", "X2"));
                List<Object> ids = lst(env.post("/save_match", body, t).map().get("new_achievements"));
                check(ids.containsAll(List.of("first_win", "ai_slayer", "lightning")), "unlocked " + ids);
                eq(0, lst(env.post("/save_match", body, t).map().get("new_achievements")).size(), "each badge only once");
                Map<String, Object> me = env.get("/me", t).map();
                eq(2, i(me.get("streak")), "streak counts AI wins");
            });
            test("leaderboard rows carry tier, W/L/D and streak", () -> {
                Map<String, Object> row = Json.map(env.get("/leaderboard", null).list().get(0));
                check(row.containsKey("tier") && row.containsKey("wins") && row.containsKey("best_streak"), "row: " + row);
            });
        }
        mock.stop();
    }

    // ------------------------------------------------------------------- review
    static void review() throws Exception {
        section("AI Match Review");
        MockGemini mock = new MockGemini();
        mock.mode = "commentary";
        try (Env env = new Env(Map.of(), mock, null)) {
            test("exact analysis on 3x3: perfect play is all 'best' with 100% accuracy", () -> {
                List<Object> log = UnitTests.log("X4", "O0", "X2", "O6", "X3", "O5", "X7", "O1", "X8");
                Map<String, Object> r = env.post("/review", Json.obj("players", 2, "move_log", log), null).map();
                eq(true, r.get("exact"), "exact mode");
                for (Object m : lst(r.get("moves"))) eq("best", Json.map(m).get("quality"), "move " + Json.map(m).get("number"));
                eq(100.0, ((Number) lst(r.get("accuracy")).get(0)).doubleValue(), "X accuracy"); eq(100.0, ((Number) lst(r.get("accuracy")).get(1)).doubleValue(), "O accuracy");
                eq(-1, i(r.get("turning_point")), "no turning point"); eq("engine", r.get("summary_source"), "no commentary requested");
            });
            test("a missed forced win is a blunder, an adjacent-edge reply to a corner is a mistake", () -> {
                Map<String, Object> r = env.post("/review", Json.obj("players", 2, "move_log", UnitTests.log("X0", "O3", "X1", "O4", "X8")), null).map();
                Map<String, Object> last = Json.map(lst(r.get("moves")).get(4));
                eq("blunder", last.get("quality"), "X8 instead of the winning X2"); check(s(last.get("note")).contains("cell 3"), "points at the winning cell 3: " + last.get("note"));
                eq(2, i(last.get("best")), "best cell index"); check(((Number) lst(r.get("accuracy")).get(0)).doubleValue() < 100, "accuracy reflects it");
                Map<String, Object> r2 = env.post("/review", Json.obj("players", 2, "move_log", UnitTests.log("X0", "O1", "X4")), null).map();
                eq("mistake", Json.map(lst(r2.get("moves")).get(1)).get("quality"), "O1 after X0 loses by force");
                eq(1, i(r2.get("turning_point")), "turning point is that move");
            });
            test("multi-player boards use tactics: a missed block is flagged", () -> {
                List<Object> log = new ArrayList<>();
                int[] cells = {0, 1, 2, 5, 6, 7, 10, 11};                      // X owns 0,5,10 (a column threat at 15) and O ignores it
                String[] who = {X, O, T, X, O, T, X, O};
                for (int k = 0; k < cells.length; k++) log.add(Json.obj("symbol", who[k], "index", cells[k]));
                Map<String, Object> r = env.post("/review", Json.obj("players", 3, "win", 4, "move_log", log), null).map();
                eq(false, r.get("exact"), "heuristic mode");
                Map<String, Object> m8 = Json.map(lst(r.get("moves")).get(7));
                eq("blunder", m8.get("quality"), "O should have blocked"); check(s(m8.get("note")).contains("block"), "note: " + m8.get("note")); eq(15, i(m8.get("best")), "block cell");
            });
            test("Gemini commentary is used when requested, logged in and configured; otherwise the engine summary with a reason", () -> {
                String t = env.register("rv_user");
                Map<String, Object> body = Json.obj("players", 2, "commentary", true, "move_log", UnitTests.log("X0", "O3", "X1", "O4", "X8"));
                Map<String, Object> g = env.post("/review", body, t).map();
                eq("gemini", g.get("summary_source"), "source"); check(s(g.get("summary")).contains("Great game"), "commentary text");
                check(mock.lastBody.contains("Engine review of each move") && mock.lastBody.contains("blunder"), "prompt contains the engine's verdicts");
                Map<String, Object> anon = env.post("/review", body, null).map();
                eq("engine", anon.get("summary_source"), "anonymous users get the engine summary"); check(s(anon.get("fallback_reason")).contains("Log in"), "reason");
                check(s(anon.get("summary")).contains("accuracy"), "template summary: " + anon.get("summary"));
                mock.mode = "quota";
                Map<String, Object> q = env.post("/review", Json.obj("players", 2, "commentary", true, "move_log", UnitTests.log("X0", "O1")), t).map();
                eq("engine", q.get("summary_source"), "fallback on 429"); check(s(q.get("fallback_reason")).contains("429"), "reason");
            });
            test("review input validation", () -> {
                eq(400, env.post("/review", Json.obj("players", 2, "move_log", List.of()), null).status, "empty log");
                eq(400, env.post("/review", Json.obj("players", 9, "move_log", UnitTests.log("X0")), null).status, "bad players");
                eq(400, env.post("/review", Json.obj("players", 2, "move_log", UnitTests.log("Z0")), null).status, "unknown symbol -> not a valid game");
                Map<String, Object> prefix = env.post("/review", Json.obj("players", 2, "move_log", UnitTests.log("X0", "O0")), null).map();
                eq(1, lst(prefix.get("moves")).size(), "a log that breaks the rules is reviewed up to the last legal move");
            });
        }
        try (Env env = new Env()) {
            test("without a Gemini key the review still works and explains why there is no AI commentary", () -> {
                String t = env.register("rv_nokey");
                Map<String, Object> r = env.post("/review", Json.obj("players", 2, "commentary", true, "move_log", UnitTests.log("X0", "O3", "X1", "O4", "X2")), t).map();
                eq("engine", r.get("summary_source"), "engine"); check(s(r.get("fallback_reason")).contains("GEMINI_API_KEY"), "reason");
            });
        }
        mock.stop();
    }

    // ------------------------------------------------------- metrics & headers
    static void opsAndSecurity() throws Exception {
        section("Server monitor, metrics and security headers");
        try (Env env = new Env()) {
            test("/health and the admin dashboard expose live network metrics; admin sees private rooms", () -> {
                try (Ws a = env.ws(env.register("op_a")); Ws b = env.ws(env.register("op_b"))) {
                    a.send(Json.obj("type", "create_room", "players", 2, "private", true));
                    String code = s(a.next("room_joined", 2000).get("room"));
                    b.send(Json.obj("type", "ping", "t", 1)); b.next("pong", 2000);
                    Map<String, Object> h = env.get("/health", null).map();
                    check(i(h.get("ws_active")) >= 2, "ws_active reflects open sockets: " + h.get("ws_active"));
                    String admin = (String) env.post("/login", Json.obj("username", "admin", "password", "adminpass1"), null).map().get("access_token");
                    Map<String, Object> dash = env.get("/admin/dashboard", admin).map();
                    Map<String, Object> m = Json.map(dash.get("metrics"));
                    check(i(m.get("ws_active")) >= 2 && ((Number) m.get("ws_messages_in")).longValue() > 0 && ((Number) m.get("ws_bytes_out")).longValue() > 0
                            && ((Number) m.get("http_requests")).longValue() > 0, "metrics: " + m);
                    check(lst(dash.get("rooms")).stream().anyMatch(r -> code.equals(Json.map(r).get("room")) && Boolean.TRUE.equals(Json.map(r).get("private"))), "private room visible to admin");
                }
            });
            test("responses carry a strict Content-Security-Policy and anti-framing headers", () -> {
                String raw = rawHttp(env.port, "GET / HTTP/1.1\r\nHost: x\r\n\r\n");
                check(raw.contains("Content-Security-Policy:") && raw.contains("script-src 'self'") && raw.contains("frame-ancestors 'none'"), "CSP missing");
                check(raw.contains("X-Frame-Options: DENY") && raw.contains("Permissions-Policy:"), "framing/permissions headers");
                check(!raw.contains("script-src 'self' 'unsafe-inline'") && !raw.contains("unsafe-eval"), "no inline/eval script allowance");
            });
        }
    }
}
