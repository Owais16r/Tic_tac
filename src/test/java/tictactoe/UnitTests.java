package tictactoe;

import java.nio.file.*;
import java.util.*;
import static tictactoe.TestKit.*;

final class UnitTests {
    static void run() throws Exception {
        section("Json");
        test("round trip with unicode, escapes, nesting", () -> {
            Map<String, Object> o = Json.obj("a", 1, "b", "x\"y\\z\n\t\u25B3\u2605", "c", List.of(1, 2.5, true, false), "d", null,
                    "e", Json.obj("f", new int[]{1, 2}));
            Map<String, Object> back = Json.parseObject(Json.stringify(o));
            eq("x\"y\\z\n\t\u25B3\u2605", back.get("b"), "string survives");
            eq(1L, back.get("a"), "integer parsed as Long");
            eq(2.5, ((List<?>) back.get("c")).get(1), "double");
            check(back.containsKey("d") && back.get("d") == null, "null kept");
        });
        test("parses \\u escapes and surrogate pairs", () -> eq("A\uD83D\uDE00", Json.parse("\"\\u0041\\ud83d\\ude00\""), "escape"));
        test("rejects malformed JSON", () -> {
            for (String bad : new String[]{"{", "{\"a\":}", "[1,]", "{'a':1}", "tru", "\"abc", "{\"a\":1} x", "{\"a\":\"\u0001\"}"}) {
                try { Json.parse(bad); throw new AssertionError("accepted: " + bad); } catch (Json.JsonException expected) { }
            }
        });
        test("deep nesting is rejected instead of overflowing the stack", () -> {
            String deep = "[".repeat(5000) + "]".repeat(5000);
            try { Json.parse(deep); throw new AssertionError("accepted"); } catch (Json.JsonException expected) { }
        });

        section("Crypto");
        test("WebSocket accept matches the RFC 6455 example", () ->
                eq("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", Crypto.wsAccept("dGhlIHNhbXBsZSBub25jZQ=="), "Sec-WebSocket-Accept"));
        test("password hashing: verify ok / wrong / salted differently", () -> {
            String h1 = Crypto.hashPassword("hunter22"), h2 = Crypto.hashPassword("hunter22");
            check(Crypto.verifyPassword("hunter22", h1), "correct password");
            check(!Crypto.verifyPassword("hunter23", h1), "wrong password");
            check(!h1.equals(h2), "random salt");
            check(!Crypto.verifyPassword("x", "garbage"), "garbage hash");
        });
        test("JWT: valid, tampered, wrong secret, expired, alg=none", () -> {
            byte[] sec = "0123456789abcdef-secret".getBytes();
            String t = Crypto.jwtSign("alice", 60, sec);
            eq("alice", Crypto.jwtVerify(t, sec), "valid token");
            String[] p = t.split("\\.");
            String forged = p[0] + "." + Crypto.b64url("{\"sub\":\"admin\",\"exp\":9999999999}".getBytes()) + "." + p[2];
            check(Crypto.jwtVerify(forged, sec) == null, "tampered payload");
            check(Crypto.jwtVerify(t, "another-secret-value".getBytes()) == null, "wrong secret");
            check(Crypto.jwtVerify(Crypto.jwtSign("alice", -5, sec), sec) == null, "expired");
            String none = Crypto.b64url("{\"alg\":\"none\"}".getBytes()) + "." + p[1] + ".";
            check(Crypto.jwtVerify(none, sec) == null, "alg none");
            check(Crypto.jwtVerify(null, sec) == null && Crypto.jwtVerify("a.b", sec) == null, "garbage");
        });

        section("Game rules");
        test("board size / win length rules per player count", () -> {
            eq(3, Game.boardSizeFor(2), "2p"); eq(5, Game.boardSizeFor(3), "3p"); eq(5, Game.boardSizeFor(4), "4p");
            eq(7, Game.boardSizeFor(5), "5p"); eq(7, Game.boardSizeFor(6), "6p"); eq(-1, Game.boardSizeFor(7), "7p");
            check(Game.validWin(2, 3) && !Game.validWin(2, 4), "2p win");
            check(Game.validWin(3, 4) && Game.validWin(4, 5) && !Game.validWin(4, 6), "3-4p win");
            check(Game.validWin(5, 6) && Game.validWin(6, 4) && !Game.validWin(6, 3), "5-6p win");
        });
        test("win detection: rows, columns, both diagonals, on every board size", () -> {
            for (int size : new int[]{3, 5, 7}) {
                int win = size == 3 ? 3 : 4;
                for (int r = 0; r < size; r++) for (int c = 0; c <= size - win; c++) {
                    String[] b = Game.emptyBoard(size); for (int k = 0; k < win; k++) b[r * size + c + k] = "X";
                    check(Game.hasWin(b, size, win, "X"), "row " + size);
                }
                for (int c = 0; c < size; c++) for (int r = 0; r <= size - win; r++) {
                    String[] b = Game.emptyBoard(size); for (int k = 0; k < win; k++) b[(r + k) * size + c] = "O";
                    check(Game.hasWin(b, size, win, "O"), "col " + size);
                }
                for (int r = 0; r <= size - win; r++) for (int c = 0; c <= size - win; c++) {
                    String[] b = Game.emptyBoard(size); for (int k = 0; k < win; k++) b[(r + k) * size + c + k] = "X";
                    check(Game.hasWin(b, size, win, "X"), "diag \\ " + size);
                    String[] d = Game.emptyBoard(size); for (int k = 0; k < win; k++) d[(r + k) * size + (c + win - 1 - k)] = "X";
                    check(Game.hasWin(d, size, win, "X"), "diag / " + size);
                }
            }
        });
        test("no false positives: broken line, mixed symbols, win length - 1", () -> {
            String[] b = {"X", "X", "O", " ", " ", " ", " ", " ", " "};
            check(!Game.hasWin(b, 3, 3, "X"), "two in a row");
            String[] c = Game.emptyBoard(5); c[0] = "X"; c[1] = "X"; c[2] = "O"; c[3] = "X"; c[4] = "X";
            check(!Game.hasWin(c, 5, 4, "X"), "line split by O");
            String[] d = Game.emptyBoard(5); d[4] = "X"; d[5] = "X"; d[6] = "X"; d[7] = "X";   // wraps across rows
            check(!Game.hasWin(d, 5, 4, "X"), "must not wrap around the row end");
        });
        test("winLine returns the whole run through the last move", () -> {
            String[] b = Game.emptyBoard(5); for (int i = 5; i < 10; i++) b[i] = "O";
            eq(List.of(5, 6, 7, 8, 9), toList(Game.winLine(b, 5, 4, 7)), "run of five");
        });

        section("ELO");
        test("duel between equals: +16 / -16", () -> { eq(16, Elo.duel(1200, 1200, 1.0), "win"); eq(-16, Elo.duel(1200, 1200, 0.0), "loss"); eq(0, Elo.duel(1200, 1200, 0.5), "draw"); });
        test("upset pays more than expected win", () -> check(Elo.duel(1000, 1400, 1.0) > Elo.duel(1400, 1000, 1.0), "upset"));
        test("multiplayer ELO is (almost) zero-sum and winner gains", () -> {
            for (int n = 2; n <= 6; n++) {
                int[] r = new int[n]; Arrays.fill(r, 1200);
                int[] d = Elo.multiplayer(r, 0); int sum = 0; for (int x : d) sum += x;
                check(Math.abs(sum) <= n, "zero-sum for n=" + n + " sum=" + sum);
                check(d[0] > 0 && d[1] < 0, "winner up, loser down n=" + n);
                int[] dr = Elo.multiplayer(r, -1); for (int x : dr) check(x == 0, "equal-rated draw is neutral");
            }
        });

        section("AI engine");
        test("takes an immediate win and blocks a threat (all difficulties except random slips use tactics)", () -> {
            String[] syms = Game.symbolsFor(2);
            String[] win = {"X", "X", " ", "O", "O", " ", " ", " ", " "};
            eq(2, Engine.bestMove(win, 3, 3, syms, 0, Engine.Difficulty.HARD, new Random(1)).move, "X completes top row");
            String[] block = {"X", "X", " ", " ", "O", " ", " ", " ", " "};
            eq(2, Engine.bestMove(block, 3, 3, syms, 1, Engine.Difficulty.HARD, new Random(1)).move, "O blocks");
            Engine.Tactics t = Engine.tactics(block, 3, 3, syms, 1);
            eq(List.of(2), t.blocks, "block list");
        });
        test("HARD never loses on 3x3 (600 games vs random/easy opponents, both seats)", () -> {
            Random r = new Random(7);
            for (int i = 0; i < 300; i++) {
                check(playGame(Engine.Difficulty.EASY, Engine.Difficulty.HARD, r) != 0, "hard as O lost");
                check(playGame(Engine.Difficulty.HARD, Engine.Difficulty.EASY, r) != 1, "hard as X lost");
            }
        });
        test("HARD vs HARD is always a draw (perfect play)", () -> {
            Random r = new Random(3);
            for (int i = 0; i < 50; i++) eq(-1, playGame(Engine.Difficulty.HARD, Engine.Difficulty.HARD, r), "draw");
        });
        test("multi-player games on 5x5 and 7x7 always terminate with legal moves", () -> {
            Random r = new Random(11);
            for (int players = 3; players <= 6; players++) {
                int size = Game.boardSizeFor(players), win = Game.defaultWin(players);
                String[] syms = Game.symbolsFor(players), b = Game.emptyBoard(size);
                int turn = 0, moves = 0;
                while (!Game.isFull(b)) {
                    int m = Engine.bestMove(b, size, win, syms, turn, Engine.Difficulty.HARD, r).move;
                    check(m >= 0 && Game.EMPTY.equals(b[m]), "legal move");
                    b[m] = syms[turn]; moves++;
                    if (Game.winsAt(b, size, win, m)) break;
                    turn = (turn + 1) % players;
                }
                check(moves > 0, "played");
            }
        });
        test("win probabilities are sane and sum to ~100%", () -> {
            double[] p = Engine.winProbabilities(Game.emptyBoard(3), 3, 3, 2, 0, 1500, new Random(5));
            check(Math.abs(p[0] + p[1] + p[2] - 100) < 0.5, "sum " + (p[0] + p[1] + p[2]));
            check(p[0] > p[1], "first mover favoured under greedy playouts");
            String[] almost = {"X", "X", " ", "O", "O", " ", " ", " ", " "};
            check(Engine.winProbabilities(almost, 3, 3, 2, 0, 200, new Random(5))[0] > 99, "X to move with a winning cell");
        });
        test("heatmap highlights the forced block and ignores occupied cells", () -> {
            String[] b = {"X", "X", " ", " ", "O", " ", " ", " ", " "};
            double[] h = Engine.heatmap(b, 3, 3, Game.symbolsFor(2), 1);
            eq(0.0, h[0], "occupied"); eq(1.0, Arrays.stream(h).max().getAsDouble(), "max normalised to 1");
        });

        section("Store, RateLimiter, API helpers");
        test("store persists users, ELO and matches across restarts", () -> {
            Path dir = Files.createTempDirectory("ttt-store");
            Store s = new Store(dir);
            check(s.createUser("Alice", "h") != null, "create");
            check(s.createUser("alice", "h") == null, "case-insensitive uniqueness");
            s.applyResult("alice", 16, 1);
            Store.Match m = new Store.Match(); m.size = 3; m.players = 2; m.winner = "Player 1 (X)"; m.mode = "online";
            m.participants = new ArrayList<>(List.of("Alice", "Bob")); m.moveLog = new ArrayList<>(List.of(Json.obj("index", 4, "symbol", "X")));
            long id = s.addMatch(m);
            Store s2 = new Store(dir);
            eq(1216, s2.findUser("ALICE").elo, "elo persisted"); eq(1, s2.findUser("alice").wins, "wins persisted");
            eq(1, s2.recentFor("bob", 5).size(), "match persisted, found by participant");
            check(s2.addMatch(new Store.Match()) > id, "ids keep increasing after reload");
        });
        test("rate limiter blocks after the limit and recovers after the window", () -> {
            RateLimiter l = new RateLimiter();
            for (int i = 0; i < 3; i++) check(l.allow("k", 3, 200), "allowed " + i);
            check(!l.allow("k", 3, 200), "blocked"); check(l.allow("other", 3, 200), "separate key");
            Thread.sleep(250); check(l.allow("k", 3, 200), "window passed");
        });
        test("move-log verification: valid win, forged continuation, reused cell, bad symbol", () -> {
            List<Object> ok = log("X0", "O3", "X1", "O4", "X2");
            eq(0, Api.verifyLog(ok, 3, 3, 2), "X wins");
            eq(-2, Api.verifyLog(log("X0", "O3", "X1", "O4", "X2", "O5"), 3, 3, 2), "move after win");
            eq(-2, Api.verifyLog(log("X0", "O0"), 3, 3, 2), "cell reused");
            eq(-2, Api.verifyLog(log("Z0"), 3, 3, 2), "unknown symbol");
            eq(-1, Api.verifyLog(log("X0", "O1"), 3, 3, 2), "unfinished = no winner");
        });
        test("Gemini acceptance rule enforces legality and forced tactics", () -> {
            String[] b = {"X", "X", " ", " ", "O", " ", " ", " ", " "};
            Engine.Tactics t = Engine.tactics(b, 3, 3, Game.symbolsFor(2), 1);          // O must block at 2
            check(Gemini.acceptable(hint(2), b, t), "block accepted");
            check(!Gemini.acceptable(hint(8), b, t), "ignores forced block");
            check(!Gemini.acceptable(hint(0), b, t), "occupied cell");
            check(!Gemini.acceptable(hint(99), b, t), "out of range");
            check(!Gemini.acceptable(hint(-1), b, t), "negative");
        });
        test("Gemini prompt carries the board, symbols and the engine's tactics", () -> {
            String[] b = {"X", "X", " ", " ", "O", " ", " ", " ", " "};
            String p = Gemini.buildPrompt(b, 3, 3, Game.symbolsFor(2), 1, Engine.tactics(b, 3, 3, Game.symbolsFor(2), 1), List.of(2, 6));
            check(p.contains("X O") || p.contains("X, O"), "symbols"); check(p.contains("blocks") || p.contains("block"), "block info");
            check(p.contains("[2]"), "forced block cell listed"); check(p.contains("X occupies: [0, 1]"), "occupancy");
        });

        section("Ranks, achievements, streaks, review");
        test("rank tiers follow the ELO boundaries", () -> {
            int[][] cases = {{0, 0}, {1099, 0}, {1100, 1}, {1249, 1}, {1250, 2}, {1399, 2}, {1400, 3}, {1549, 3}, {1550, 4}, {1700, 5}, {2400, 5}};
            for (int[] c : cases) eq(c[1], Json.integer(Achievements.tier(c[0]), "level", -1), "elo " + c[0]);
            eq("Silver", Achievements.tier(1200).get("name"), "new players start in Silver");
            eq(null, Achievements.tier(1800).get("next"), "top tier has no next");
        });
        test("store: streaks, badges, history cap and persistence", () -> {
            Path dir = Files.createTempDirectory("ttt-prog");
            Store st = new Store(dir);
            st.createUser("hero", "h");
            Achievements.Context win = new Achievements.Context("online", null, 2, 3, 1, 4);
            eq(List.of("first_win", "online_debut", "arena_victor"), st.recordResult("hero", 16, 1, win), "first win badges");
            eq(List.of(), st.recordResult("hero", 16, 1, win), "nothing new on the 2nd win");
            check(st.recordResult("hero", 16, 1, win).contains("hat_trick"), "3rd win in a row -> Hat Trick");
            st.recordResult("hero", -16, -1, new Achievements.Context("online", null, 2, 3, -1, 4));
            eq(0, st.findUser("hero").streak, "a loss resets the streak"); eq(3, st.findUser("hero").bestStreak, "best streak kept");
            for (int k = 0; k < 6; k++) st.recordResult("hero", 0, 0, new Achievements.Context("online", null, 2, 3, 0, 4));
            check(st.findUser("hero").achievements.containsKey("peacemaker") && st.findUser("hero").achievements.containsKey("veteran"), "draw + 10 games");
            for (int k = 0; k < 80; k++) st.recordResult("hero", 1, 1, null);
            eq(60, st.findUser("hero").eloHistory.size(), "history capped at 60 points");
            check(st.findUser("hero").elo >= 1300, "rating climbed past 1300: " + st.findUser("hero").elo);
            check(st.recordResult("hero", 1, 1, win).contains("rising_star"), "ELO badge unlocks with the next real result");
            Store again = new Store(dir);
            eq(st.findUser("hero").achievements.keySet(), again.findUser("hero").achievements.keySet(), "badges persisted");
            eq(st.findUser("hero").bestStreak, again.findUser("hero").bestStreak, "best streak persisted"); eq(60, again.findUser("hero").eloHistory.size(), "history persisted");
        });
        test("achievement rules: Big Board, Lightning, Crowd Pleaser, AI Slayer only when earned", () -> {
            Store st = new Store(Files.createTempDirectory("ttt-ach"));
            st.createUser("p", "h");
            check(!st.recordResult("p", 0, 1, new Achievements.Context("ai", "easy", 2, 3, 1, 4)).contains("ai_slayer"), "easy AI win is not AI Slayer");
            List<String> big = st.recordResult("p", 0, 1, new Achievements.Context("online", null, 6, 7, 1, 9));
            check(big.contains("big_board") && big.contains("crowd_pleaser"), "7x7 win with 6 players: " + big);
            check(!big.contains("lightning"), "lightning is 3x3 only");
            check(st.recordResult("p", 0, 1, new Achievements.Context("ai", "hard", 2, 3, 1, 3)).containsAll(List.of("ai_slayer", "lightning")), "hard AI in 3 moves");
        });
        test("review: exact minimax grades moves; heuristic grades multi-player moves", () -> {
            Review.Result perfect = Review.analyze(log("X4", "O0", "X2", "O6", "X3", "O5", "X7", "O1", "X8"), 3, 3, 2);
            check(perfect.exact && perfect.moves.size() == 9, "9 moves analysed"); for (Review.MoveEval m : perfect.moves) eq("best", m.quality, "move " + m.number);
            Review.Result bad = Review.analyze(log("X0", "O3", "X1", "O4", "X8"), 3, 3, 2);
            eq("blunder", bad.moves.get(4).quality, "missed win"); eq(2, bad.moves.get(4).best, "the winning cell");
            check(bad.accuracy[0] < 100 && bad.turningPoint >= 0, "accuracy + turning point");
            Review.Result stops = Review.analyze(log("X0", "O3", "X1", "O4", "X2", "O5"), 3, 3, 2);
            eq(5, stops.moves.size(), "analysis stops at the winning move");
            Review.Result junk = Review.analyze(log("X0", "X0"), 3, 3, 2);
            eq(1, junk.moves.size(), "stops at the first illegal move");
            check(Review.templateSummary(bad, 2).contains("accuracy"), "template summary mentions accuracy");
        });
    }

    // ---- helpers
    static Gemini.Hint hint(int move) {
        try {
            var c = Gemini.Hint.class.getDeclaredConstructor(int.class, String.class, String.class);
            c.setAccessible(true);
            return c.newInstance(move, "why", "m");
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    static List<Object> log(String... moves) {
        List<Object> l = new ArrayList<>();
        for (String m : moves) l.add(Json.obj("symbol", m.substring(0, 1), "index", Integer.parseInt(m.substring(1))));
        return l;
    }

    static List<Integer> toList(int[] a) { List<Integer> l = new ArrayList<>(); for (int x : a) l.add(x); return l; }

    /** 0 = X wins, 1 = O wins, -1 = draw */
    static int playGame(Engine.Difficulty xd, Engine.Difficulty od, Random r) {
        String[] syms = Game.symbolsFor(2), b = Game.emptyBoard(3);
        int turn = 0;
        while (true) {
            int m = Engine.bestMove(b, 3, 3, syms, turn, turn == 0 ? xd : od, r).move;
            b[m] = syms[turn];
            if (Game.winsAt(b, 3, 3, m)) return turn;
            if (Game.isFull(b)) return -1;
            turn = 1 - turn;
        }
    }
}
