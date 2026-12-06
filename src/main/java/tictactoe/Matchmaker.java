package tictactoe;

import java.util.*;

/**
 * Quick Match: players queue for an N-player game and are grouped by similar ELO. The accepted rating gap
 * starts at +/-100 and widens by 25 for every second a player has been waiting, so nobody waits forever.
 */
public final class Matchmaker {
    private static final class Entry {
        final WsSession session;
        final String account;
        final int elo, players;
        final long since;
        Entry(WsSession s, String account, int elo, int players) {
            this.session = s; this.account = account; this.elo = elo; this.players = players; this.since = System.currentTimeMillis();
        }
    }

    private final RoomManager rooms;
    private final Store store;
    private final List<Entry> queue = new ArrayList<>();
    private final long baseWindow, widenPerSecond;

    public Matchmaker(RoomManager rooms, Store store) { this(rooms, store, 100, 25); }

    public Matchmaker(RoomManager rooms, Store store, long baseWindow, long widenPerSecond) {
        this.rooms = rooms;
        this.store = store;
        this.baseWindow = baseWindow;
        this.widenPerSecond = widenPerSecond;
        rooms.scheduler.scheduleWithFixedDelay(this::tick, 1, 1, java.util.concurrent.TimeUnit.SECONDS);
    }

    /** @return null on success, otherwise an error message for the player. */
    public synchronized String enqueue(WsSession s, int players) {
        if (players < Game.MIN_PLAYERS || players > Game.MAX_PLAYERS) return "Players must be between 2 and 6.";
        if (s.room != null) return "Leave your current room before searching for a match.";
        for (Entry e : queue) {
            if (e.session == s) return "You are already searching.";
            if (e.account.equalsIgnoreCase(s.user)) return "You are already searching from another window.";
        }
        Store.User u = store.findUser(s.user);
        queue.add(new Entry(s, s.user, u == null ? 1200 : u.elo, players));
        s.send(Json.stringify(Json.obj("type", "queue_status", "state", "searching", "players", players, "waiting", countFor(players))));
        tryMatch(players);
        return null;
    }

    public synchronized boolean cancel(WsSession s) {
        boolean removed = queue.removeIf(e -> e.session == s);
        if (removed) s.send("{\"type\":\"queue_status\",\"state\":\"idle\"}");
        return removed;
    }

    /** Silent removal (disconnect). */
    public synchronized void drop(WsSession s) { queue.removeIf(e -> e.session == s); }

    public synchronized int size() { return queue.size(); }

    private int countFor(int players) {
        int c = 0;
        for (Entry e : queue) if (e.players == players) c++;
        return c;
    }

    private synchronized void tick() {
        queue.removeIf(e -> e.session.isClosed());
        for (int n = Game.MIN_PLAYERS; n <= Game.MAX_PLAYERS; n++) tryMatch(n);
    }

    private void tryMatch(int n) {
        long now = System.currentTimeMillis();
        List<Entry> pool = new ArrayList<>();
        for (Entry e : queue) if (e.players == n && !e.session.isClosed()) pool.add(e);
        pool.sort(Comparator.comparingLong(e -> e.since));        // oldest first
        for (Entry anchor : pool) {
            long window = baseWindow + widenPerSecond * ((now - anchor.since) / 1000);
            List<Entry> near = new ArrayList<>();
            for (Entry e : pool) if (e != anchor && Math.abs(e.elo - anchor.elo) <= window) near.add(e);
            if (near.size() < n - 1) continue;
            near.sort(Comparator.comparingInt(e -> Math.abs(e.elo - anchor.elo)));
            List<Entry> group = new ArrayList<>();
            group.add(anchor);
            group.addAll(near.subList(0, n - 1));
            launch(group, n);
            return;                                               // pool changed; next tick continues
        }
    }

    private void launch(List<Entry> group, int n) {
        Room r = rooms.create(n, Game.defaultWin(n), group.get(0).account, rooms.turnMs, true);   // private: not in the lobby
        if (r == null) return;
        queue.removeAll(group);
        for (Entry e : group) {
            e.session.send(Json.stringify(Json.obj("type", "queue_status", "state", "found", "players", n)));
            r.join(e.session, false);
        }
    }
}
