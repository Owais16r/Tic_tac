package tictactoe;

import java.util.*;

/** Rank tiers (pure function of ELO) and the achievement catalogue + rules. */
public final class Achievements {
    private Achievements() {}

    // ------------------------------------------------------------------ tiers
    private static final String[] TIER_NAMES = {"Bronze", "Silver", "Gold", "Platinum", "Diamond", "Master"};
    private static final String[] TIER_ICONS = {"\uD83E\uDD49", "\uD83E\uDD48", "\uD83E\uDD47", "\uD83D\uDC8E", "\uD83D\uDCA0", "\uD83D\uDC51"}; // 🥉🥈🥇💎💠👑
    private static final int[] TIER_MIN = {0, 1100, 1250, 1400, 1550, 1700};

    public static Map<String, Object> tier(int elo) {
        int t = 0;
        for (int i = 0; i < TIER_MIN.length; i++) if (elo >= TIER_MIN[i]) t = i;
        Integer next = t + 1 < TIER_MIN.length ? TIER_MIN[t + 1] : null;
        return Json.obj("name", TIER_NAMES[t], "icon", TIER_ICONS[t], "level", t, "min", TIER_MIN[t], "next", next);
    }

    // ----------------------------------------------------------- achievements
    public static final class Def {
        public final String id, name, description, icon;
        Def(String id, String name, String description, String icon) { this.id = id; this.name = name; this.description = description; this.icon = icon; }
    }

    /** Everything the rules need to know about the game that just ended. */
    public static final class Context {
        public final String mode;        // online | ai
        public final String difficulty;  // ai only (may be null)
        public final int players, size, outcome /* 1 win, 0 draw, -1 loss */, ownMoves;
        public Context(String mode, String difficulty, int players, int size, int outcome, int ownMoves) {
            this.mode = mode; this.difficulty = difficulty; this.players = players; this.size = size; this.outcome = outcome; this.ownMoves = ownMoves;
        }
    }

    public static final List<Def> CATALOG = List.of(
            new Def("first_win", "First Blood", "Win your first match", "\uD83C\uDFC6"),
            new Def("hat_trick", "Hat Trick", "Win 3 matches in a row", "\uD83D\uDD25"),
            new Def("unstoppable", "Unstoppable", "Win 5 matches in a row", "\u26A1"),
            new Def("ai_slayer", "AI Slayer", "Beat the Hard AI", "\uD83E\uDD16"),
            new Def("online_debut", "Going Online", "Finish an online match", "\uD83C\uDF10"),
            new Def("arena_victor", "Arena Victor", "Win an online match", "\uD83E\uDD47"),
            new Def("crowd_pleaser", "Crowd Pleaser", "Finish a match with 4 or more players", "\uD83D\uDC65"),
            new Def("big_board", "Big Board Energy", "Win on a 7x7 board", "\uD83E\uDDE9"),
            new Def("lightning", "Lightning", "Win a 3x3 game in just 3 of your own moves", "\u23F1\uFE0F"),
            new Def("peacemaker", "Peacemaker", "Finish a match in a draw", "\uD83E\uDD1D"),
            new Def("veteran", "Veteran", "Play 10 matches", "\uD83C\uDF96\uFE0F"),
            new Def("rising_star", "Rising Star", "Reach 1300 ELO", "\u2B50"),
            new Def("elite", "Elite", "Reach 1500 ELO", "\uD83D\uDC8E"));

    public static List<Object> catalogView() {
        List<Object> out = new ArrayList<>();
        for (Def d : CATALOG) out.add(Json.obj("id", d.id, "name", d.name, "description", d.description, "icon", d.icon));
        return out;
    }

    /** Achievement ids that the (already updated) user qualifies for right now, in catalogue order. */
    static List<String> qualifying(Store.User u, Context c) {
        List<String> ids = new ArrayList<>();
        boolean win = c.outcome > 0;
        int games = u.wins + u.losses + u.draws;
        if (win) ids.add("first_win");
        if (u.streak >= 3) ids.add("hat_trick");
        if (u.streak >= 5) ids.add("unstoppable");
        if (win && "ai".equals(c.mode) && "hard".equalsIgnoreCase(c.difficulty)) ids.add("ai_slayer");
        if ("online".equals(c.mode)) ids.add("online_debut");
        if (win && "online".equals(c.mode)) ids.add("arena_victor");
        if (c.players >= 4) ids.add("crowd_pleaser");
        if (win && c.size == 7) ids.add("big_board");
        if (win && c.size == 3 && c.ownMoves == 3) ids.add("lightning");
        if (c.outcome == 0) ids.add("peacemaker");
        if (games >= 10) ids.add("veteran");
        if (u.elo >= 1300) ids.add("rising_star");
        if (u.elo >= 1500) ids.add("elite");
        return ids;
    }
}
