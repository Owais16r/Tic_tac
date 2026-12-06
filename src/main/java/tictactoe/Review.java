package tictactoe;

import java.util.*;

/**
 * Post-game analysis. Every move of a finished game is rated:
 *  - 2 players on 3x3: exact minimax (move compared with perfect play) -> best / mistake / blunder
 *  - everything else: missed win / missed block are blunders, otherwise the move is ranked by positional score
 *    -> best / good / inaccuracy / mistake / blunder
 */
public final class Review {
    private Review() {}

    public static final class MoveEval {
        public int number, index, seat, best;
        public String symbol, quality, note;
        public Map<String, Object> toMap() {
            return Json.obj("number", number, "index", index, "symbol", symbol, "seat", seat, "quality", quality, "best", best, "note", note);
        }
    }

    public static final class Result {
        public final List<MoveEval> moves = new ArrayList<>();
        public double[] accuracy;             // percent per seat (NaN-free; 0 if the seat made no move)
        public int[][] counts;                // [seat][qualityOrdinal]
        public boolean exact;                 // true when moves were compared with perfect play
        public int turningPoint = -1;         // index into moves of the first costly error, or -1
    }

    public static final String[] QUALITIES = {"best", "good", "inaccuracy", "mistake", "blunder"};
    private static final double[] WEIGHT = {100, 85, 60, 30, 0};

    public static Result analyze(List<Object> log, int size, int win, int players) {
        String[] syms = Game.symbolsFor(players);
        String[] b = Game.emptyBoard(size);
        Result r = new Result();
        r.exact = players == 2 && size == 3;
        Map<String, Integer> memo = new HashMap<>();
        int number = 0;
        for (Object o : log) {
            Map<String, Object> m = Json.map(o);
            if (m == null) break;
            int idx = Json.integer(m, "index", -1);
            String sym = Json.str(m, "symbol", "");
            int seat = Arrays.asList(syms).indexOf(sym);
            if (seat < 0 || idx < 0 || idx >= b.length || !Game.EMPTY.equals(b[idx])) break;

            MoveEval ev = new MoveEval();
            ev.number = ++number; ev.index = idx; ev.symbol = sym; ev.seat = seat;
            if (r.exact) rateExact(b, size, win, syms, seat, idx, ev, memo);
            else rateHeuristic(b, size, win, syms, seat, idx, ev);
            r.moves.add(ev);

            b[idx] = sym;
            if (Game.winsAt(b, size, win, idx)) break;     // game over; ignore anything after
        }

        r.accuracy = new double[players];
        r.counts = new int[players][QUALITIES.length];
        double[] sum = new double[players];
        int[] n = new int[players];
        for (int i = 0; i < r.moves.size(); i++) {
            MoveEval ev = r.moves.get(i);
            int q = Arrays.asList(QUALITIES).indexOf(ev.quality);
            r.counts[ev.seat][q]++;
            sum[ev.seat] += WEIGHT[q];
            n[ev.seat]++;
            if (r.turningPoint < 0 && q >= 3) r.turningPoint = i;
        }
        for (int s = 0; s < players; s++) r.accuracy[s] = n[s] == 0 ? 0 : Math.round(sum[s] / n[s] * 10) / 10.0;
        return r;
    }

    // ----------------------------------------------------- exact (3x3, 2 players)
    private static int value(String[] b, int p, String[] syms, Map<String, Integer> memo) {
        String key = String.join("", b) + p;
        Integer cached = memo.get(key);
        if (cached != null) return cached;
        int best = -2;
        boolean any = false;
        for (int m = 0; m < b.length; m++) {
            if (!Game.EMPTY.equals(b[m])) continue;
            any = true;
            b[m] = syms[p];
            int v = Game.winsAt(b, 3, 3, m) ? 1 : -value(b, 1 - p, syms, memo);
            b[m] = Game.EMPTY;
            if (v > best) best = v;
            if (best == 1) break;
        }
        int res = any ? best : 0;
        memo.put(key, res);
        return res;
    }

    private static void rateExact(String[] b, int size, int win, String[] syms, int seat, int idx, MoveEval ev, Map<String, Integer> memo) {
        int[] cls = new int[b.length];
        Arrays.fill(cls, -9);
        int best = -2;
        for (int m = 0; m < b.length; m++) {
            if (!Game.EMPTY.equals(b[m])) continue;
            b[m] = syms[seat];
            cls[m] = Game.winsAt(b, 3, 3, m) ? 1 : -value(b, 1 - seat, syms, memo);
            b[m] = Game.EMPTY;
            best = Math.max(best, cls[m]);
        }
        int bestCell = -1;
        for (int m : new int[]{4, 0, 2, 6, 8, 1, 3, 5, 7}) if (cls[m] == best) { bestCell = m; break; }
        for (int m = 0; m < b.length && bestCell < 0; m++) if (cls[m] == best) bestCell = m;
        ev.best = bestCell;
        int played = cls[idx];
        int diff = best - played;
        ev.quality = diff == 0 ? "best" : diff == 1 ? "mistake" : "blunder";
        if (diff == 0) {
            ev.note = played == 1 ? "A winning move." : (best == 0 ? "Holds the draw." : "Best available try.");
        } else if (best == 1) {
            ev.note = "Missed a forced win - cell " + (bestCell + 1) + " was winning.";
        } else if (played == -1) {
            ev.note = "This loses against best play. Cell " + (bestCell + 1) + " held the draw.";
        } else {
            ev.note = "Cell " + (bestCell + 1) + " was stronger.";
        }
    }

    // ------------------------------------------------------------- heuristic
    private static void rateHeuristic(String[] b, int size, int win, String[] syms, int seat, int idx, MoveEval ev) {
        Engine.Tactics t = Engine.tactics(b, size, win, syms, seat);
        double[] sc = Engine.cellScores(b, size, win, syms, seat);
        double max = 0;
        int bestCell = -1;
        for (int i = 0; i < b.length; i++) if (Game.EMPTY.equals(b[i]) && sc[i] > max) { max = sc[i]; bestCell = i; }
        if (!t.wins.isEmpty()) {
            ev.best = t.wins.get(0);
            if (t.wins.contains(idx)) { ev.quality = "best"; ev.note = "A winning move."; }
            else { ev.quality = "blunder"; ev.note = "Missed a win at cell " + (ev.best + 1) + "."; }
            return;
        }
        if (!t.blocks.isEmpty()) {
            ev.best = t.blocks.get(0);
            if (t.blocks.contains(idx)) { ev.quality = "best"; ev.note = "Blocked a winning threat."; }
            else { ev.quality = "blunder"; ev.note = "Did not block the threat at cell " + (ev.best + 1) + "."; }
            return;
        }
        ev.best = bestCell < 0 ? idx : bestCell;
        double ratio = max <= 0 ? 1 : sc[idx] / max;
        if (ratio >= 0.9) { ev.quality = "best"; ev.note = "Strong, well-placed move."; }
        else if (ratio >= 0.65) { ev.quality = "good"; ev.note = "Solid move."; }
        else if (ratio >= 0.35) { ev.quality = "inaccuracy"; ev.note = "Cell " + (ev.best + 1) + " was more useful."; }
        else { ev.quality = "mistake"; ev.note = "Weak placement - cell " + (ev.best + 1) + " built more potential."; }
    }

    // ---------------------------------------------------------------- summaries
    /** Plain-text summary used when Gemini is unavailable. */
    public static String templateSummary(Result r, int players) {
        String[] syms = Game.symbolsFor(players);
        StringBuilder sb = new StringBuilder();
        for (int s = 0; s < players; s++) {
            int total = 0;
            for (int c : r.counts[s]) total += c;
            if (total == 0) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append("Player ").append(s + 1).append(" (").append(syms[s]).append("): ").append((int) Math.round(r.accuracy[s])).append("% accuracy");
            int errors = r.counts[s][3] + r.counts[s][4];
            sb.append(errors == 0 ? ", no serious errors." : ", " + errors + " serious error" + (errors > 1 ? "s." : "."));
        }
        if (r.turningPoint >= 0) {
            MoveEval ev = r.moves.get(r.turningPoint);
            sb.append(" Turning point: move ").append(ev.number).append(" (").append(ev.symbol).append(") - ").append(ev.note);
        }
        return sb.toString().strip();
    }

    /** Prompt for Gemini commentary. */
    public static String commentaryPrompt(Result r, int players, int size, int win) {
        String[] syms = Game.symbolsFor(players);
        StringBuilder sb = new StringBuilder();
        sb.append("A ").append(players).append("-player Tic-Tac-Toe game was just played on a ").append(size).append("x").append(size)
                .append(" board (").append(win).append(" in a row wins). Engine review of each move:\n");
        for (MoveEval ev : r.moves) {
            sb.append(ev.number).append(". ").append(ev.symbol).append(" at cell ").append(ev.index + 1).append(" - ").append(ev.quality)
                    .append(" (").append(ev.note).append(")\n");
        }
        for (int s = 0; s < players; s++) sb.append(syms[s]).append(" accuracy: ").append((int) Math.round(r.accuracy[s])).append("%\n");
        sb.append("Write 2-3 short, encouraging sentences: say how the game went, name the turning point if there was one, ")
                .append("and give one concrete tip to the weaker player.");
        return sb.toString();
    }
}
