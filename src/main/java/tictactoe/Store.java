package tictactoe;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Durable storage without external dependencies.
 *   data/users.json    - all accounts (rewritten atomically on change)
 *   data/matches.jsonl - one JSON object per finished match (append-only)
 * Everything is also held in memory; all access is synchronized.
 */
public final class Store {
    public static final class User {
        public String username;
        public String passwordHash;
        public int elo = 1200;
        public int wins, losses, draws;
        public int streak, bestStreak;                                   // current / best win streak
        public long createdAt;
        public final Map<String, Long> achievements = new LinkedHashMap<>();   // id -> unlocked at (ms)
        public final List<long[]> eloHistory = new ArrayList<>();        // [timestamp, elo] after each rated game (capped)
    }

    public static final class Match {
        public long id;
        public int size, players, win;
        public String winner;            // "Player 2 (O)" or "Draw" (display string, as in the original app)
        public String winnerName;        // account name of the winner, if known
        public String mode;              // ai | local | online
        public List<String> participants = new ArrayList<>();
        public List<Object> moveLog = new ArrayList<>();
        public long timestamp;
    }

    private final Path dir;
    private final Path usersFile;
    private final Path matchesFile;
    private final Map<String, User> users = new LinkedHashMap<>();   // key: lower-case username
    private final List<Match> matches = new ArrayList<>();
    private long nextMatchId = 1;

    public Store(Path dir) throws IOException {
        this.dir = dir;
        Files.createDirectories(dir);
        this.usersFile = dir.resolve("users.json");
        this.matchesFile = dir.resolve("matches.jsonl");
        load();
    }

    // ------------------------------------------------------------------ users
    public synchronized User createUser(String username, String passwordHash) {
        String key = username.toLowerCase(Locale.ROOT);
        if (users.containsKey(key)) return null;
        User u = new User();
        u.username = username;
        u.passwordHash = passwordHash;
        u.createdAt = System.currentTimeMillis();
        u.eloHistory.add(new long[]{u.createdAt, u.elo});
        users.put(key, u);
        saveUsers();
        return u;
    }

    public synchronized User findUser(String username) {
        return username == null ? null : users.get(username.toLowerCase(Locale.ROOT));
    }

    /** Applies an ELO delta and W/L/D counter; outcome: 1 = win, 0 = draw, -1 = loss. */
    public synchronized void applyResult(String username, int eloDelta, int outcome) {
        recordResult(username, eloDelta, outcome, null);
    }

    /**
     * Applies the result, updates streaks and ELO history, and (when a context is given) unlocks achievements.
     * @return ids of achievements unlocked by this result (never null)
     */
    public synchronized List<String> recordResult(String username, int eloDelta, int outcome, Achievements.Context ctx) {
        User u = findUser(username);
        if (u == null) return List.of();
        u.elo = Math.max(100, u.elo + eloDelta);
        if (outcome > 0) { u.wins++; u.streak++; u.bestStreak = Math.max(u.bestStreak, u.streak); }
        else if (outcome < 0) { u.losses++; u.streak = 0; }
        else u.draws++;
        u.eloHistory.add(new long[]{System.currentTimeMillis(), u.elo});
        while (u.eloHistory.size() > 60) u.eloHistory.remove(0);
        List<String> unlocked = new ArrayList<>();
        if (ctx != null) {
            for (String id : Achievements.qualifying(u, ctx)) {
                if (!u.achievements.containsKey(id)) { u.achievements.put(id, System.currentTimeMillis()); unlocked.add(id); }
            }
        }
        saveUsers();
        return unlocked;
    }

    public synchronized List<User> topUsers(int limit) {
        List<User> l = new ArrayList<>(users.values());
        l.sort((a, b) -> b.elo != a.elo ? Integer.compare(b.elo, a.elo) : a.username.compareToIgnoreCase(b.username));
        return new ArrayList<>(l.subList(0, Math.min(limit, l.size())));
    }

    public synchronized List<User> allUsers() { return new ArrayList<>(users.values()); }

    public synchronized int userCount() { return users.size(); }

    // ---------------------------------------------------------------- matches
    public synchronized long addMatch(Match m) {
        m.id = nextMatchId++;
        if (m.timestamp == 0) m.timestamp = System.currentTimeMillis();
        matches.add(m);
        try {
            Files.writeString(matchesFile, Json.stringify(toMap(m)) + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            System.err.println("[store] could not append match: " + e.getMessage());
        }
        return m.id;
    }

    /** Most recent matches the user took part in (newest first). */
    public synchronized List<Match> recentFor(String username, int limit) {
        List<Match> out = new ArrayList<>();
        for (int i = matches.size() - 1; i >= 0 && out.size() < limit; i--) {
            Match m = matches.get(i);
            for (String p : m.participants) {
                if (p.equalsIgnoreCase(username)) { out.add(m); break; }
            }
        }
        return out;
    }

    public synchronized List<Match> allMatches() { return new ArrayList<>(matches); }

    public synchronized int matchCount() { return matches.size(); }

    // ----------------------------------------------------------- persistence
    public static Map<String, Object> toMap(Match m) {
        return Json.obj("id", m.id, "size", m.size, "players", m.players, "win", m.win, "winner", m.winner,
                "winner_name", m.winnerName, "mode", m.mode, "participants", m.participants,
                "move_log", m.moveLog, "timestamp", m.timestamp);
    }

    private void load() throws IOException {
        if (Files.isRegularFile(usersFile)) {
            Map<String, Object> root = Json.parseObject(Files.readString(usersFile, StandardCharsets.UTF_8));
            List<Object> arr = Json.list(root, "users");
            if (arr != null) {
                for (Object o : arr) {
                    Map<String, Object> m = Json.map(o);
                    if (m == null) continue;
                    User u = new User();
                    u.username = Json.str(m, "username", null);
                    u.passwordHash = Json.str(m, "password_hash", "");
                    u.elo = Json.integer(m, "elo", 1200);
                    u.wins = Json.integer(m, "wins", 0);
                    u.losses = Json.integer(m, "losses", 0);
                    u.draws = Json.integer(m, "draws", 0);
                    u.createdAt = ((Number) m.getOrDefault("created_at", 0L)).longValue();
                    u.streak = Json.integer(m, "streak", 0);
                    u.bestStreak = Json.integer(m, "best_streak", 0);
                    Map<String, Object> ach = Json.map(m.get("achievements"));
                    if (ach != null) for (Map.Entry<String, Object> e : ach.entrySet())
                        if (e.getValue() instanceof Number) u.achievements.put(e.getKey(), ((Number) e.getValue()).longValue());
                    List<Object> hist = Json.list(m, "elo_history");
                    if (hist != null) for (Object h : hist) {
                        if (h instanceof List && ((List<?>) h).size() == 2)
                            u.eloHistory.add(new long[]{((Number) ((List<?>) h).get(0)).longValue(), ((Number) ((List<?>) h).get(1)).longValue()});
                    }
                    if (u.eloHistory.isEmpty()) u.eloHistory.add(new long[]{u.createdAt, u.elo});
                    if (u.username != null) users.put(u.username.toLowerCase(Locale.ROOT), u);
                }
            }
        }
        if (Files.isRegularFile(matchesFile)) {
            for (String line : Files.readAllLines(matchesFile, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                try {
                    Map<String, Object> m = Json.parseObject(line);
                    Match x = new Match();
                    x.id = ((Number) m.getOrDefault("id", 0L)).longValue();
                    x.size = Json.integer(m, "size", 3);
                    x.players = Json.integer(m, "players", 2);
                    x.win = Json.integer(m, "win", 3);
                    x.winner = Json.str(m, "winner", "Unknown");
                    x.winnerName = Json.str(m, "winner_name", null);
                    x.mode = Json.str(m, "mode", "local");
                    List<Object> parts = Json.list(m, "participants");
                    if (parts != null) for (Object p : parts) x.participants.add(String.valueOf(p));
                    List<Object> log = Json.list(m, "move_log");
                    if (log != null) x.moveLog = log;
                    x.timestamp = ((Number) m.getOrDefault("timestamp", 0L)).longValue();
                    matches.add(x);
                    nextMatchId = Math.max(nextMatchId, x.id + 1);
                } catch (RuntimeException e) {
                    System.err.println("[store] skipping corrupt match line: " + e.getMessage());
                }
            }
        }
    }

    private void saveUsers() {
        List<Object> arr = new ArrayList<>();
        for (User u : users.values()) {
            arr.add(Json.obj("username", u.username, "password_hash", u.passwordHash, "elo", u.elo,
                    "wins", u.wins, "losses", u.losses, "draws", u.draws, "created_at", u.createdAt,
                    "streak", u.streak, "best_streak", u.bestStreak, "achievements", u.achievements, "elo_history", u.eloHistory));
        }
        try {
            Path tmp = dir.resolve("users.json.tmp");
            Files.writeString(tmp, Json.stringify(Json.obj("users", arr)), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, usersFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, usersFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            System.err.println("[store] could not save users: " + e.getMessage());
        }
    }
}
