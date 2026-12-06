package tictactoe;

import java.nio.file.Path;
import java.util.List;

/**
 * One-shot connectivity check for the Gemini integration:  ./check-gemini.sh
 * Sends a real request with the key from .env / environment and reports exactly what happened.
 */
public final class GeminiCheck {
    public static void main(String[] args) {
        Config cfg = new Config(Path.of(".env"));
        Gemini g = new Gemini(cfg.get("GEMINI_API_KEY", ""), cfg.get("GEMINI_BASE_URL", ""),
                cfg.get("GEMINI_MODEL", ""), cfg.getInt("GEMINI_TIMEOUT_SECONDS", 12));
        if (!g.configured()) {
            System.out.println("FAIL: GEMINI_API_KEY is not set (put it in .env or the environment).");
            System.exit(2);
        }
        String[] board = {"X", "X", " ", " ", "O", " ", " ", " ", " "};     // O to move, must block cell 2
        String[] syms = Game.symbolsFor(2);
        Engine.Tactics t = Engine.tactics(board, 3, 3, syms, 1);
        List<Integer> top = Engine.topCells(board, 3, 3, syms, 1, 5);
        try {
            Gemini.Hint h = g.suggest(board, 3, 3, syms, 1, t, top);
            System.out.println("Gemini replied using model '" + h.model + "'");
            System.out.println("  suggested cell : " + h.move + "   (correct answer is 2 - O must block X)");
            System.out.println("  reasoning      : " + h.reasoning);
            boolean ok = Gemini.acceptable(h, board, t);
            System.out.println(ok ? "OK: Gemini is working and its answer passes the engine's safety check."
                                  : "WORKING, but this answer would be rejected by the safety check (the game would use the local engine for it).");
            System.exit(0);
        } catch (Gemini.GeminiException e) {
            System.out.println("FAIL: " + e.getMessage());
            System.out.println("  Common causes: wrong/revoked key (HTTP 400/403), quota exhausted (429), no internet / firewall.");
            System.exit(1);
        }
    }
}
