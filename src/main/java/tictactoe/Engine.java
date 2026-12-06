package tictactoe;

import java.util.*;

/**
 * Local AI engine: tactics (win / block), line-potential heuristics, alpha-beta minimax for
 * two-player games, Monte-Carlo win probabilities and a cell "heat map".
 * Used as the AI opponent, as the validator of Gemini's suggestions and as Gemini's fallback.
 */
public final class Engine {
    private Engine() {}

    public enum Difficulty {
        EASY, MEDIUM, HARD;
        public static Difficulty parse(String s) {
            if (s == null) return MEDIUM;
            switch (s.trim().toLowerCase()) {
                case "easy": return EASY;
                case "hard": return HARD;
                default: return MEDIUM;
            }
        }
    }

    public static final class Choice {
        public final int move;
        public final String reasoning;
        public Choice(int move, String reasoning) { this.move = move; this.reasoning = reasoning; }
    }

    public static final class Tactics {
        /** Cells where the player to move wins immediately. */
        public final List<Integer> wins = new ArrayList<>();
        /** Cells that stop an opponent from winning on their next turn (nearest opponent first). */
        public final List<Integer> blocks = new ArrayList<>();
        /** Seat index of the opponent threatened by blocks.get(i). */
        public final List<Integer> blockedSeat = new ArrayList<>();
    }

    private static final int WIN_SCORE = 1000;

    // ---------------------------------------------------------------- tactics
    public static Tactics tactics(String[] board, int size, int win, String[] syms, int turn) {
        String[] b = board.clone();
        int n = syms.length;
        Tactics t = new Tactics();
        List<Integer> empt = Game.empties(b);
        for (int idx : empt) {
            b[idx] = syms[turn];
            if (Game.winsAt(b, size, win, idx)) t.wins.add(idx);
            b[idx] = Game.EMPTY;
        }
        for (int k = 1; k < n; k++) {
            int opp = (turn + k) % n;
            for (int idx : empt) {
                b[idx] = syms[opp];
                boolean w = Game.winsAt(b, size, win, idx);
                b[idx] = Game.EMPTY;
                if (w && !t.blocks.contains(idx)) { t.blocks.add(idx); t.blockedSeat.add(opp); }
            }
        }
        return t;
    }

    // -------------------------------------------------------------- heuristic
    /**
     * Score every empty cell by the line potential it creates for {@code turn} and the potential
     * of opponents it destroys (blocking). Non-empty cells score 0.
     */
    public static double[] cellScores(String[] b, int size, int win, String[] syms, int turn) {
        int n = syms.length;
        double[] score = new double[b.length];
        int[] cnt = new int[n];
        for (int[] w : Game.windows(size, win)) {
            Arrays.fill(cnt, 0);
            int empt = 0, foreign = 0;
            for (int idx : w) {
                String c = b[idx];
                if (Game.EMPTY.equals(c)) { empt++; continue; }
                int seat = seatOf(syms, c);
                if (seat < 0) foreign++; else cnt[seat]++;
            }
            if (foreign > 0 || empt == 0) continue;
            int distinct = 0, owner = -1;
            for (int k = 0; k < n; k++) if (cnt[k] > 0) { distinct++; owner = k; }
            if (distinct > 1) continue; // contested window: dead for everyone
            double value;
            if (distinct == 0) {
                value = 0.3; // open window: mild preference for well-connected cells (centre)
            } else {
                int c = cnt[owner];
                double weight = owner == turn ? 1.0 : Math.pow(0.85, (owner - turn + n) % n);
                value = weight * Math.pow(8, c);
                if (c == win - 1) value *= 40; // one move from completing a line
            }
            for (int idx : w) if (Game.EMPTY.equals(b[idx])) score[idx] += value;
        }
        return score;
    }

    private static int seatOf(String[] syms, String s) {
        for (int i = 0; i < syms.length; i++) if (syms[i].equals(s)) return i;
        return -1;
    }

    /** Static evaluation for two-player search: my potential minus the opponent's. */
    private static int evaluate(String[] b, int size, int win, String[] syms, int me) {
        String mine = syms[me], theirs = syms[1 - me];
        double total = 0;
        for (int[] w : Game.windows(size, win)) {
            int m = 0, o = 0;
            for (int idx : w) {
                String c = b[idx];
                if (mine.equals(c)) m++; else if (theirs.equals(c)) o++;
            }
            if (m > 0 && o == 0) total += Math.pow(8, m);
            else if (o > 0 && m == 0) total -= Math.pow(8, o);
        }
        return (int) Math.max(-(WIN_SCORE - 100), Math.min(WIN_SCORE - 100, total));
    }

    // ---------------------------------------------------------------- minimax
    private static int negamax(String[] b, int size, int win, String[] syms, int p, int depth, int alpha, int beta, int ply) {
        List<Integer> moves = Game.empties(b);
        if (moves.isEmpty()) return 0;
        if (depth == 0) return evaluate(b, size, win, syms, p);
        int best = Integer.MIN_VALUE + 1;
        for (int m : moves) {
            b[m] = syms[p];
            int val = Game.winsAt(b, size, win, m)
                    ? WIN_SCORE - ply
                    : -negamax(b, size, win, syms, 1 - p, depth - 1, -beta, -alpha, ply + 1);
            b[m] = Game.EMPTY;
            if (val > best) best = val;
            if (best > alpha) alpha = best;
            if (alpha >= beta) break;
        }
        return best;
    }

    private static Choice minimaxRoot(String[] board, int size, int win, String[] syms, int turn, Random rnd) {
        String[] b = board.clone();
        List<Integer> moves = Game.empties(b);
        int empt = moves.size();
        int depth = empt <= 9 ? 9 : (empt <= 25 ? 4 : 3);
        int bestVal = Integer.MIN_VALUE;
        List<Integer> best = new ArrayList<>();
        for (int m : moves) {
            b[m] = syms[turn];
            int val = Game.winsAt(b, size, win, m)
                    ? WIN_SCORE
                    : -negamax(b, size, win, syms, 1 - turn, depth - 1, -WIN_SCORE * 2, WIN_SCORE * 2, 1);
            b[m] = Game.EMPTY;
            if (val > bestVal) { bestVal = val; best.clear(); best.add(m); }
            else if (val == bestVal) best.add(m);
        }
        int move = best.get(rnd.nextInt(best.size()));
        String why = bestVal >= WIN_SCORE - 20 ? "Minimax found a forced win from here."
                : bestVal <= -(WIN_SCORE - 20) ? "Minimax sees a loss against perfect play; this move resists longest."
                : bestVal == 0 ? "Minimax: this move keeps the position balanced (best result is a draw with correct play)."
                : "Minimax search picked the move with the strongest long-term outcome.";
        return new Choice(move, why);
    }

    // ------------------------------------------------------------ move choice
    public static Choice bestMove(String[] board, int size, int win, String[] syms, int turn, Difficulty diff, Random rnd) {
        List<Integer> empt = Game.empties(board);
        if (empt.isEmpty()) return new Choice(-1, "The board is full.");
        int n = syms.length;

        if (diff == Difficulty.EASY && rnd.nextDouble() < 0.60) return new Choice(empt.get(rnd.nextInt(empt.size())), "Picked a free cell (easy mode).");
        if (diff == Difficulty.MEDIUM && rnd.nextDouble() < 0.15) return new Choice(empt.get(rnd.nextInt(empt.size())), "Picked a free cell.");

        Tactics t = tactics(board, size, win, syms, turn);
        if (!t.wins.isEmpty()) return new Choice(t.wins.get(rnd.nextInt(t.wins.size())), "Completes a winning line right now.");
        if (!t.blocks.isEmpty()) {
            int seat = t.blockedSeat.get(0);
            return new Choice(t.blocks.get(0), "Blocks " + syms[seat] + " (player " + (seat + 1) + ") from winning next turn.");
        }
        if (n == 2 && diff == Difficulty.HARD) return minimaxRoot(board, size, win, syms, turn, rnd);

        double[] sc = cellScores(board, size, win, syms, turn);
        double best = -1;
        List<Integer> top = new ArrayList<>();
        for (int idx : empt) {
            if (sc[idx] > best + 1e-9) { best = sc[idx]; top.clear(); top.add(idx); }
            else if (Math.abs(sc[idx] - best) <= 1e-9) top.add(idx);
        }
        return new Choice(top.get(rnd.nextInt(top.size())), "Best line potential: builds my own lines while limiting opponents.");
    }

    // ------------------------------------------------- probabilities / heatmap
    /**
     * Monte-Carlo estimate of each player's winning chance from this position.
     * Returns n+1 percentages: one per seat, then draw. Playouts take immediate wins, otherwise move randomly.
     */
    public static double[] winProbabilities(String[] board, int size, int win, int n, int turn, int playouts, Random rnd) {
        String[] syms = Game.symbolsFor(n);
        double[] res = new double[n + 1];
        List<Integer> base = Game.empties(board);
        for (int p = 0; p < playouts; p++) {
            String[] b = board.clone();
            int[] pool = new int[base.size()];
            for (int i = 0; i < pool.length; i++) pool[i] = base.get(i);
            int left = pool.length;
            int cur = turn;
            boolean decided = false;
            while (left > 0 && !decided) {
                int pick = -1;
                for (int i = 0; i < left; i++) {
                    b[pool[i]] = syms[cur];
                    boolean w = Game.winsAt(b, size, win, pool[i]);
                    b[pool[i]] = Game.EMPTY;
                    if (w) { pick = i; break; }
                }
                if (pick < 0) pick = rnd.nextInt(left);
                int cell = pool[pick];
                b[cell] = syms[cur];
                pool[pick] = pool[--left];
                if (Game.winsAt(b, size, win, cell)) { res[cur]++; decided = true; }
                else cur = (cur + 1) % n;
            }
            if (!decided) res[n]++;
        }
        for (int i = 0; i <= n; i++) res[i] = Math.round(res[i] * 1000.0 / playouts) / 10.0;
        return res;
    }

    /** Heat map in [0,1] (1 = most valuable cell for the player to move). */
    public static double[] heatmap(String[] board, int size, int win, String[] syms, int turn) {
        double[] sc = cellScores(board, size, win, syms, turn);
        double max = 0;
        for (double v : sc) max = Math.max(max, v);
        double[] out = new double[sc.length];
        if (max <= 0) return out;
        for (int i = 0; i < sc.length; i++) out[i] = Math.round(sc[i] / max * 100.0) / 100.0;
        return out;
    }

    /** Top-k empty cells by heuristic score (for prompting Gemini). */
    public static List<Integer> topCells(String[] board, int size, int win, String[] syms, int turn, int k) {
        double[] sc = cellScores(board, size, win, syms, turn);
        List<Integer> empt = Game.empties(board);
        empt.sort((a, c) -> Double.compare(sc[c], sc[a]));
        return new ArrayList<>(empt.subList(0, Math.min(k, empt.size())));
    }
}
