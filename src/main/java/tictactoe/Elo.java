package tictactoe;

/** ELO rating maths. Multiplayer games are treated as the set of all pairwise duels. */
public final class Elo {
    private Elo() {}

    public static final int K = 32;

    private static double expected(int ra, int rb) {
        return 1.0 / (1.0 + Math.pow(10.0, (rb - ra) / 400.0));
    }

    /** Rating change for a single duel. score: 1 win, 0.5 draw, 0 loss. */
    public static int duel(int rating, int opponent, double score) {
        return (int) Math.round(K * (score - expected(rating, opponent)));
    }

    /**
     * Rating deltas for an N-player free-for-all.
     * winner = seat index, or -1 for a draw. Winner beats everyone; everyone else ties with each other.
     */
    public static int[] multiplayer(int[] ratings, int winner) {
        int n = ratings.length;
        int[] delta = new int[n];
        if (n < 2) return delta;
        for (int i = 0; i < n; i++) {
            double sum = 0;
            for (int j = 0; j < n; j++) {
                if (i == j) continue;
                double s;
                if (winner < 0) s = 0.5;
                else if (i == winner) s = 1.0;
                else if (j == winner) s = 0.0;
                else s = 0.5;
                sum += s - expected(ratings[i], ratings[j]);
            }
            delta[i] = (int) Math.round(K * sum / (n - 1));
        }
        return delta;
    }
}
