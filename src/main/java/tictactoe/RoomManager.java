package tictactoe;

import java.util.*;
import java.util.concurrent.*;

/** Creates rooms with unguessable codes, lists open/live rooms and cleans up abandoned ones. */
public final class RoomManager {
    private static final String ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";   // no 0/O/1/I
    private static final int MAX_ROOMS = 500;
    /** Turn limits a client may choose (seconds); 0 = no timer. */
    public static final Set<Integer> ALLOWED_TURN_SECONDS = Set.of(0, 5, 10, 15, 20, 30, 60);

    final Store store;
    final Metrics metrics;
    final long turnMs;                 // server default
    final long graceMs;
    final ScheduledExecutorService scheduler;
    private final Map<String, Room> rooms = new ConcurrentHashMap<>();

    public RoomManager(Store store, Metrics metrics, int turnSeconds, int graceSeconds) {
        this.store = store;
        this.metrics = metrics;
        this.turnMs = Math.max(1, turnSeconds) * 1000L;
        this.graceMs = Math.max(1, graceSeconds) * 1000L;
        this.scheduler = Executors.newScheduledThreadPool(2, r -> {
            Thread t = new Thread(r, "room-scheduler");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(this::sweep, 30, 30, TimeUnit.SECONDS);
    }

    public int turnSeconds() { return (int) (turnMs / 1000); }

    /** Schedules work; silently ignored if the server is shutting down. */
    public void later(Runnable task, long delayMs) {
        try {
            scheduler.schedule(task, delayMs, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) {
            // shutting down
        }
    }

    /** turnSeconds < 0 or not allowed -> server default. Returns milliseconds (0 = untimed). */
    public long normalizeTurnMs(int turnSeconds) {
        if (turnSeconds >= 0 && ALLOWED_TURN_SECONDS.contains(turnSeconds)) return turnSeconds * 1000L;
        return turnMs;
    }

    /** Returns null if the server is at capacity. */
    public Room create(int players, int win, String host, long turnLimitMs, boolean isPrivate) {
        if (rooms.size() >= MAX_ROOMS) return null;
        for (int attempt = 0; attempt < 50; attempt++) {
            String code = randomCode();
            Room r = new Room(this, store, metrics, code, players, win, host, turnLimitMs, isPrivate);
            if (rooms.putIfAbsent(code, r) == null) return r;
        }
        return null;
    }

    public Room create(int players, int win, String host) { return create(players, win, host, turnMs, false); }

    public Room get(String code) {
        return code == null ? null : rooms.get(code.trim().toUpperCase(Locale.ROOT));
    }

    public int count() { return rooms.size(); }

    /** Public lobby: rooms waiting for players first, then matches in progress that can be watched. */
    public List<Map<String, Object>> lobby() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Room r : rooms.values()) {
            Map<String, Object> e = r.listing(false);
            if (e != null) out.add(e);
        }
        out.sort(Comparator.<Map<String, Object>, Integer>comparing(m -> "waiting".equals(m.get("status")) ? 0 : 1)
                .thenComparing(m -> String.valueOf(m.get("room"))));
        return out;
    }

    /** Every room including private ones (admin monitor). */
    public List<Map<String, Object>> allRooms() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Room r : rooms.values()) out.add(r.listing(true));
        return out;
    }

    private void sweep() {
        long now = System.currentTimeMillis();
        rooms.values().removeIf(r -> r.isIdle(now));
    }

    private static String randomCode() {
        StringBuilder sb = new StringBuilder(5);
        for (int i = 0; i < 5; i++) sb.append(ALPHABET.charAt(Crypto.rng().nextInt(ALPHABET.length())));
        return sb.toString();
    }

    public void shutdown() { scheduler.shutdownNow(); }
}
