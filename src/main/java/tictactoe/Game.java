package tictactoe;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pure game rules, shared by the REST API, the AI engine and the multiplayer rooms.
 * A board is a flat String[size*size]; empty cells hold {@link #EMPTY}.
 */
public final class Game {
    private Game() {}

    public static final String EMPTY = " ";
    public static final String[] SYMBOLS = {"X", "O", "\u25B3", "\u25A1", "\u2605", "\u2665"}; // X O △ □ ★ ♥
    public static final int MIN_PLAYERS = 2;
    public static final int MAX_PLAYERS = 6;

    // ------------------------------------------------------------------ rules
    /** 2 players -> 3x3, 3-4 -> 5x5, 5-6 -> 7x7. */
    public static int boardSizeFor(int players) {
        if (players == 2) return 3;
        if (players == 3 || players == 4) return 5;
        if (players == 5 || players == 6) return 7;
        return -1;
    }

    public static int defaultWin(int players) {
        return players == 2 ? 3 : (players <= 4 ? 4 : 5);
    }

    public static boolean validWin(int players, int win) {
        switch (players) {
            case 2: return win == 3;
            case 3: case 4: return win == 4 || win == 5;
            case 5: case 6: return win >= 4 && win <= 6;
            default: return false;
        }
    }

    public static String[] symbolsFor(int players) {
        return Arrays.copyOf(SYMBOLS, players);
    }

    public static String[] emptyBoard(int size) {
        String[] b = new String[size * size];
        Arrays.fill(b, EMPTY);
        return b;
    }

    // ---------------------------------------------------------- win detection
    private static final int[][] DIRS = {{0, 1}, {1, 0}, {1, 1}, {1, -1}};

    /** True if the symbol at idx is part of a run of at least {@code win} equal symbols. */
    public static boolean winsAt(String[] b, int size, int win, int idx) {
        String s = b[idx];
        if (s == null || s.equals(EMPTY)) return false;
        int r = idx / size, c = idx % size;
        for (int[] d : DIRS) {
            int count = 1;
            for (int k = 1; ; k++) {
                int rr = r + d[0] * k, cc = c + d[1] * k;
                if (rr < 0 || rr >= size || cc < 0 || cc >= size || !s.equals(b[rr * size + cc])) break;
                count++;
            }
            for (int k = 1; ; k++) {
                int rr = r - d[0] * k, cc = c - d[1] * k;
                if (rr < 0 || rr >= size || cc < 0 || cc >= size || !s.equals(b[rr * size + cc])) break;
                count++;
            }
            if (count >= win) return true;
        }
        return false;
    }

    /** The winning run through idx (cell indices), or null. */
    public static int[] winLine(String[] b, int size, int win, int idx) {
        String s = b[idx];
        if (s == null || s.equals(EMPTY)) return null;
        int r = idx / size, c = idx % size;
        for (int[] d : DIRS) {
            Deque<Integer> run = new ArrayDeque<>();
            run.add(idx);
            for (int k = 1; ; k++) {
                int rr = r + d[0] * k, cc = c + d[1] * k;
                if (rr < 0 || rr >= size || cc < 0 || cc >= size || !s.equals(b[rr * size + cc])) break;
                run.addLast(rr * size + cc);
            }
            for (int k = 1; ; k++) {
                int rr = r - d[0] * k, cc = c - d[1] * k;
                if (rr < 0 || rr >= size || cc < 0 || cc >= size || !s.equals(b[rr * size + cc])) break;
                run.addFirst(rr * size + cc);
            }
            if (run.size() >= win) {
                int[] out = new int[run.size()];
                int i = 0;
                for (int x : run) out[i++] = x;
                return out;
            }
        }
        return null;
    }

    public static boolean hasWin(String[] b, int size, int win, String sym) {
        for (int i = 0; i < b.length; i++) if (sym.equals(b[i]) && winsAt(b, size, win, i)) return true;
        return false;
    }

    public static boolean isFull(String[] b) {
        for (String c : b) if (EMPTY.equals(c)) return false;
        return true;
    }

    public static List<Integer> empties(String[] b) {
        List<Integer> l = new ArrayList<>();
        for (int i = 0; i < b.length; i++) if (EMPTY.equals(b[i])) l.add(i);
        return l;
    }

    /** All winLength-long line windows (rows, columns, both diagonals) on a size x size board. */
    private static final Map<Integer, int[][]> WINDOW_CACHE = new ConcurrentHashMap<>();

    public static int[][] windows(int size, int win) {
        return WINDOW_CACHE.computeIfAbsent(size * 100 + win, key -> {
            List<int[]> out = new ArrayList<>();
            for (int r = 0; r < size; r++) {
                for (int c = 0; c < size; c++) {
                    for (int[] d : DIRS) {
                        int er = r + d[0] * (win - 1), ec = c + d[1] * (win - 1);
                        if (er < 0 || er >= size || ec < 0 || ec >= size) continue;
                        int[] w = new int[win];
                        for (int k = 0; k < win; k++) w[k] = (r + d[0] * k) * size + (c + d[1] * k);
                        out.add(w);
                    }
                }
            }
            return out.toArray(new int[0][]);
        });
    }

    /** Validates API input and returns the board size, or -1 if the board shape is unusable. */
    public static int sizeOf(String[] board) {
        int n = board.length;
        for (int s = 3; s <= 7; s += 2) if (n == s * s) return s;
        return -1;
    }
}
