package tictactoe;

import java.util.*;

/**
 * One online match. The server is the single source of truth: clients only send intents
 * (join, move, pause, resign, draw offers, chat, emotes...) and receive full state snapshots, so a modified
 * client cannot cheat.
 *
 * Lifecycle: WAITING (seats filling) -> ACTIVE <-> PAUSED -> FINISHED (-> rematch -> ACTIVE ...)
 *
 * Every public method is synchronized on the room; outbound messages are queued per connection, so
 * holding the lock never blocks on network I/O.
 */
public final class Room {
    public enum Status { WAITING, ACTIVE, PAUSED, FINISHED }

    static final class Seat {
        String account;          // login name
        String display;          // name shown in the UI (unique inside the room)
        WsSession session;       // null while disconnected
        boolean connected;
        boolean active = true;   // false once the player forfeited / resigned
        long disconnectedAt;
        int timeouts;            // consecutive missed turns
    }

    public static final Set<String> EMOTES = Set.of("gg", "wow", "oops", "think", "fire", "clap", "laugh", "hurry", "hi", "sad");

    public final String code;
    public final int size, win, n;
    public final String hostAccount;
    public final long turnMs;              // 0 = no turn timer
    public final boolean isPrivate;        // private rooms are not shown in the lobby
    public final long createdAt = System.currentTimeMillis();

    private final String[] syms;
    private final Seat[] seats;
    private final List<WsSession> spectators = new ArrayList<>();
    private final RoomManager mgr;
    private final Store store;
    private final Metrics metrics;

    private String[] board;
    private int turn;
    private int startSeat = 0;
    private Status status = Status.WAITING;
    private int winnerSeat = -1;
    private boolean draw;
    private int[] line;
    private String endReason = "";
    private int lastMove = -1;
    private int gameNo = 1;
    private final List<Map<String, Object>> moveLog = new ArrayList<>();
    private Map<String, Integer> eloDelta = new LinkedHashMap<>();
    private long deadline;
    private long pausedRemainingMs;
    private long turnSeq;
    private long lastActivity = System.currentTimeMillis();

    private int drawOfferBy = -1;                       // seat that opened the pending draw offer, -1 = none
    private final Set<Integer> drawVotes = new TreeSet<>();
    private int[] drawOffersUsed;

    Room(RoomManager mgr, Store store, Metrics metrics, String code, int players, int win, String host, long turnMs, boolean isPrivate) {
        this.mgr = mgr;
        this.store = store;
        this.metrics = metrics;
        this.code = code;
        this.n = players;
        this.size = Game.boardSizeFor(players);
        this.win = win;
        this.hostAccount = host;
        this.turnMs = Math.max(0, turnMs);
        this.isPrivate = isPrivate;
        this.syms = Game.symbolsFor(players);
        this.seats = new Seat[players];
        this.board = Game.emptyBoard(size);
        this.drawOffersUsed = new int[players];
    }

    // ================================================================ joining
    public synchronized void join(WsSession s, boolean spectator) {
        touch();
        if (s.room == this) {                                   // already here: just resend
            send(s, joinedMessage(s));
            broadcastState();
            return;
        }
        if (spectator) {
            spectators.add(s);
            s.room = this;
            s.seat = -1;
            send(s, joinedMessage(s));
            notifyAll(s.user + " is now spectating.");
            broadcastState();
            return;
        }

        int idx = findReclaimableSeat(s.user);
        if (idx == -2) { error(s, "join", "You are already connected to this room from another window."); return; }
        if (idx >= 0) {                                         // reconnect to own seat
            Seat st = seats[idx];
            if (!st.active) { error(s, "join", "You forfeited this match. You can spectate it instead."); return; }
            WsSession old = st.session;
            if (old != null) {                                  // take over a half-dead connection
                old.room = null;
                old.seat = -1;
                old.send(Json.stringify(Json.obj("type", "kicked", "message", "You signed in to this room from another window.")));
                old.close(1000, "replaced");
            }
            st.session = s;
            st.connected = true;
            st.timeouts = 0;
            s.room = this;
            s.seat = idx;
            send(s, joinedMessage(s));
            notifyAll(st.display + " reconnected.");
            broadcastState();
            return;
        }
        if (status != Status.WAITING) {
            error(s, "join", status == Status.FINISHED ? "That match has finished. You can spectate it." : "That match has already started. You can spectate it.");
            return;
        }
        for (int i = 0; i < n; i++) {
            if (seats[i] == null) { idx = i; break; }
        }
        if (idx < 0) { error(s, "join", "Room is full. You can spectate it."); return; }

        Seat st = new Seat();
        st.account = s.user;
        st.display = uniqueDisplay(s.user);
        st.session = s;
        st.connected = true;
        seats[idx] = st;
        s.room = this;
        s.seat = idx;
        send(s, joinedMessage(s));
        notifyAll(st.display + " joined (" + seated() + "/" + n + ").");
        if (seated() == n) startGame();
        broadcastState();
    }

    /** -1: no seat; -2: ambiguous / already connected; otherwise a seat index. */
    private int findReclaimableSeat(String account) {
        int disconnected = -1, connectedMatch = -1, connectedCount = 0;
        for (int i = 0; i < n; i++) {
            Seat st = seats[i];
            if (st == null || !st.account.equalsIgnoreCase(account)) continue;
            if (!st.connected) { if (disconnected < 0) disconnected = i; }
            else { connectedCount++; connectedMatch = i; }
        }
        if (disconnected >= 0) return disconnected;
        if (connectedCount == 0) return -1;
        // Same account in two windows. While waiting that is a legitimate second seat (playing yourself);
        // once the match has started a single connected seat is taken over (silent network drop).
        if (status == Status.WAITING) return -1;
        return connectedCount == 1 ? connectedMatch : -2;
    }

    private String uniqueDisplay(String account) {
        String name = account;
        int k = 2;
        while (displayTaken(name)) name = account + " (" + k++ + ")";
        return name;
    }

    private boolean displayTaken(String name) {
        for (Seat st : seats) if (st != null && st.display.equals(name)) return true;
        return false;
    }

    private int seated() {
        int c = 0;
        for (Seat st : seats) if (st != null) c++;
        return c;
    }

    // ================================================================ leaving
    /** Voluntary leave (the player clicked End Game / left the room). */
    public synchronized void leave(WsSession s) {
        if (s.room != this) return;
        touch();
        int idx = s.seat;
        s.room = null;
        s.seat = -1;
        if (idx < 0) {
            spectators.remove(s);
            broadcastState();
            return;
        }
        Seat st = seats[idx];
        if (st == null) return;
        st.session = null;
        st.connected = false;
        switch (status) {
            case WAITING:
                seats[idx] = null;
                notifyAll(st.display + " left the room.");
                break;
            case ACTIVE:
            case PAUSED:
                forfeit(idx, "left the match");
                if (status == Status.ACTIVE) armTimer();
                break;
            default:
                notifyAll(st.display + " left the room.");
        }
        broadcastState();
    }

    /** The socket closed (tab closed, network drop). Seats get a grace period to reconnect. */
    public synchronized void disconnect(WsSession s) {
        if (s.room != this) return;
        touch();
        int idx = s.seat;
        s.room = null;
        s.seat = -1;
        if (idx < 0) {
            spectators.remove(s);
            broadcastState();
            return;
        }
        Seat st = seats[idx];
        if (st == null || st.session != s) return;
        st.session = null;
        st.connected = false;
        st.disconnectedAt = System.currentTimeMillis();
        switch (status) {
            case WAITING:
                seats[idx] = null;
                notifyAll(st.display + " disconnected.");
                break;
            case ACTIVE:
            case PAUSED:
                long stamp = st.disconnectedAt;
                notifyAll(st.display + " disconnected. They have " + (mgr.graceMs / 1000) + "s to come back.");
                mgr.later(() -> graceExpired(idx, stamp), mgr.graceMs);
                break;
            default:
        }
        broadcastState();
    }

    private synchronized void graceExpired(int idx, long stamp) {
        Seat st = seats[idx];
        if (st == null || st.connected || !st.active || st.disconnectedAt != stamp) return;
        if (status != Status.ACTIVE && status != Status.PAUSED) return;
        forfeit(idx, "did not reconnect");
        if (status == Status.ACTIVE) armTimer();
        broadcastState();
    }

    // ================================================================ gameplay
    private void startGame() {
        board = Game.emptyBoard(size);
        moveLog.clear();
        winnerSeat = -1;
        draw = false;
        line = null;
        endReason = "";
        lastMove = -1;
        eloDelta = new LinkedHashMap<>();
        drawOffersUsed = new int[n];
        clearDrawOffer();
        for (Seat st : seats) if (st != null) { st.timeouts = 0; st.active = true; }   // everyone still connected plays again (also after a resign)
        turn = startSeat;
        status = Status.ACTIVE;
        notifyAll("All " + n + " players are in. " + seats[turn].display + " (" + syms[turn] + ") moves first. "
                + win + " in a row wins on the " + size + "x" + size + " board.");
        armTimer();
    }

    public synchronized void move(WsSession s, int idx) {
        touch();
        if (s.room != this || s.seat < 0) { error(s, "move", "Spectators cannot make moves."); return; }
        if (status == Status.PAUSED) { error(s, "move", "The game is paused."); return; }
        if (status != Status.ACTIVE) { error(s, "move", "The match is not in progress."); return; }
        if (s.seat != turn) { error(s, "move", "It is not your turn."); return; }
        if (idx < 0 || idx >= board.length || !Game.EMPTY.equals(board[idx])) { error(s, "move", "That cell is not available."); return; }

        int seat = turn;
        board[idx] = syms[seat];
        lastMove = idx;
        moveLog.add(Json.obj("index", idx, "symbol", syms[seat], "seat", seat));
        seats[seat].timeouts = 0;
        clearDrawOffer();                                      // a draw offer is only valid for the position it was made in

        if (Game.winsAt(board, size, win, idx)) {
            finish(seat, false, Game.winLine(board, size, win, idx), "completed " + win + " in a row", 0);
        } else if (Game.isFull(board)) {
            finish(-1, true, null, "the board is full", 0);
        } else {
            advanceTurn();
            armTimer();
            broadcastState();
        }
    }

    private void advanceTurn() {
        clearDrawOffer();
        for (int k = 1; k <= n; k++) {
            int i = (turn + k) % n;
            if (seats[i] != null && seats[i].active) { turn = i; break; }
        }
        if (status == Status.PAUSED) pausedRemainingMs = turnMs;
    }

    private void armTimer() {
        if (status != Status.ACTIVE) return;
        turnSeq++;
        if (turnMs <= 0) { deadline = 0; return; }             // untimed room
        final long seq = turnSeq;
        deadline = System.currentTimeMillis() + turnMs;
        mgr.later(() -> onTimeout(seq), turnMs + 30);
    }

    private synchronized void onTimeout(long seq) {
        if (status != Status.ACTIVE || seq != turnSeq) return;     // stale timer
        Seat st = seats[turn];
        st.timeouts++;
        if (st.timeouts >= 3) {
            forfeit(turn, "was inactive for 3 turns");
        } else {
            notifyAll(st.display + " ran out of time. Turn skipped.");
            advanceTurn();
        }
        if (status == Status.ACTIVE) armTimer();
        broadcastState();
    }

    public synchronized void togglePause(WsSession s) {
        touch();
        if (s.room != this || s.seat < 0) { error(s, "pause", "Only players can pause the game."); return; }
        String who = seats[s.seat].display;
        if (status == Status.ACTIVE) {
            pausedRemainingMs = turnMs <= 0 ? 0 : Math.max(1000, deadline - System.currentTimeMillis());
            status = Status.PAUSED;
            turnSeq++;                                              // invalidates the running timer
            notifyAll(who + " paused the game.");
        } else if (status == Status.PAUSED) {
            status = Status.ACTIVE;
            turnSeq++;
            if (turnMs > 0) {
                final long seq = turnSeq;
                deadline = System.currentTimeMillis() + pausedRemainingMs;
                mgr.later(() -> onTimeout(seq), pausedRemainingMs + 30);
            }
            notifyAll(who + " resumed the game.");
        } else {
            error(s, "pause", "There is no running match to pause.");
            return;
        }
        broadcastState();
    }

    /** Active player gives up but stays in the room to watch. */
    public synchronized void resign(WsSession s) {
        touch();
        if (s.room != this || s.seat < 0) { error(s, "resign", "Only players can resign."); return; }
        if (status != Status.ACTIVE && status != Status.PAUSED) { error(s, "resign", "There is no running match to resign from."); return; }
        if (!seats[s.seat].active) { error(s, "resign", "You are already out of this match."); return; }
        forfeit(s.seat, "resigned");
        if (status == Status.ACTIVE) armTimer();
        broadcastState();
    }

    private void forfeit(int idx, String why) {
        Seat st = seats[idx];
        if (st == null || !st.active) return;
        st.active = false;
        clearDrawOffer();
        notifyAll(st.display + " " + why + " and is out of the match.");
        if (status != Status.ACTIVE && status != Status.PAUSED) return;
        int remaining = 0, last = -1;
        for (int i = 0; i < n; i++) if (seats[i] != null && seats[i].active) { remaining++; last = i; }
        if (remaining == 1) {
            finish(last, false, null, "all opponents left", n);
        } else if (remaining == 0) {
            finish(-1, false, null, "everyone left", n);
        } else if (turn == idx) {
            advanceTurn();
        }
    }

    // ------------------------------------------------------------ draw offers
    public synchronized void offerDraw(WsSession s) {
        touch();
        if (!canDraw(s)) return;
        int me = s.seat;
        if (drawOfferBy >= 0) { voteDraw(me, true); return; }      // an offer is already open: offering again = accepting
        if (drawOffersUsed[me] >= 3) { error(s, "draw", "You have used all your draw offers for this game."); return; }
        drawOffersUsed[me]++;
        drawOfferBy = me;
        drawVotes.clear();
        drawVotes.add(me);
        notifyAll(seats[me].display + " offers a draw.");
        if (!allActiveVoted()) broadcastState(); else finishDraw();
    }

    public synchronized void respondDraw(WsSession s, boolean accept) {
        touch();
        if (!canDraw(s)) return;
        if (drawOfferBy < 0) { error(s, "draw", "There is no draw offer to answer."); return; }
        voteDraw(s.seat, accept);
    }

    private boolean canDraw(WsSession s) {
        if (s.room != this || s.seat < 0) { error(s, "draw", "Only players can offer or answer draws."); return false; }
        if (status != Status.ACTIVE) { error(s, "draw", "Draws can only be agreed during a running match."); return false; }
        if (!seats[s.seat].active) { error(s, "draw", "You are already out of this match."); return false; }
        return true;
    }

    private void voteDraw(int me, boolean accept) {
        if (!accept) {
            notifyAll(seats[me].display + " declined the draw offer.");
            clearDrawOffer();
            broadcastState();
            return;
        }
        if (drawVotes.add(me)) notifyAll(seats[me].display + " accepts the draw.");
        if (allActiveVoted()) finishDraw(); else broadcastState();
    }

    private boolean allActiveVoted() {
        for (int i = 0; i < n; i++) if (seats[i] != null && seats[i].active && !drawVotes.contains(i)) return false;
        return true;
    }

    private void finishDraw() { finish(-1, true, null, "draw by agreement", 2 * n); }

    private void clearDrawOffer() { drawOfferBy = -1; drawVotes.clear(); }

    // ------------------------------------------------------------------ rematch
    public synchronized void rematch(WsSession s) {
        touch();
        if (s.room != this || s.seat < 0) { error(s, "rematch", "Only players can start a rematch."); return; }
        if (status != Status.FINISHED) { error(s, "rematch", "The match is still running."); return; }
        for (Seat st : seats) {
            if (st == null || !st.connected) { error(s, "rematch", "Every player must still be in the room for a rematch."); return; }
        }
        startSeat = (startSeat + 1) % n;
        gameNo++;
        notifyAll(seats[s.seat].display + " started a rematch.");
        startGame();
        broadcastState();
    }

    // -------------------------------------------------------------- chat / emotes
    public synchronized void chat(WsSession s, String raw) {
        if (s.room != this) return;
        long now = System.currentTimeMillis();
        if (now - s.lastChatAt < 400) { error(s, "chat", "You are sending messages too fast."); return; }
        s.lastChatAt = now;
        StringBuilder clean = new StringBuilder();
        for (char c : raw.toCharArray()) if (c >= 0x20 && c != 0x7F) clean.append(c);
        String msg = clean.toString().strip();
        if (msg.isEmpty()) return;
        if (msg.length() > 300) msg = msg.substring(0, 300);
        touch();
        String name = s.seat >= 0 && seats[s.seat] != null ? seats[s.seat].display : s.user;
        String json = Json.stringify(Json.obj("type", "chat", "username", name,
                "role", s.seat >= 0 ? "player" : "spectator", "msg", msg, "ts", now));
        for (WsSession t : attached()) t.send(json);
    }

    public synchronized void emote(WsSession s, String id) {
        if (s.room != this) return;
        if (!EMOTES.contains(id)) { error(s, "emote", "Unknown emote."); return; }
        long now = System.currentTimeMillis();
        if (now - s.lastEmoteAt < 700) return;                      // silently drop spam
        s.lastEmoteAt = now;
        String name = s.seat >= 0 && seats[s.seat] != null ? seats[s.seat].display : s.user;
        String json = Json.stringify(Json.obj("type", "emote", "from", name, "seat", s.seat, "id", id));
        for (WsSession t : attached()) t.send(json);
    }

    // ================================================================ finishing
    /**
     * @param minMovesForRating the match only counts for ELO / achievements if at least this many moves were
     *        played (stops farming via instant forfeits or pre-agreed draws between two accounts)
     */
    private void finish(int winner, boolean isDraw, int[] winLine, String reason, int minMovesForRating) {
        status = Status.FINISHED;
        turnSeq++;
        winnerSeat = winner;
        draw = isDraw;
        line = winLine;
        endReason = reason;
        clearDrawOffer();

        // ELO is only awarded for a real result between distinct accounts.
        boolean distinct = true;
        Set<String> accounts = new HashSet<>();
        for (Seat st : seats) if (st != null && !accounts.add(st.account.toLowerCase(Locale.ROOT))) distinct = false;
        boolean rated = distinct && moveLog.size() >= minMovesForRating && (winner >= 0 || isDraw);
        eloDelta = new LinkedHashMap<>();
        if (rated) {
            int[] ratings = new int[n];
            for (int i = 0; i < n; i++) {
                Store.User u = store.findUser(seats[i].account);
                ratings[i] = u == null ? 1200 : u.elo;
            }
            int[] d = Elo.multiplayer(ratings, isDraw ? -1 : winner);
            for (int i = 0; i < n; i++) {
                int outcome = isDraw ? 0 : (i == winner ? 1 : -1);
                int own = 0;
                for (Map<String, Object> mv : moveLog) if (((Number) mv.get("seat")).intValue() == i) own++;
                Achievements.Context ctx = new Achievements.Context("online", null, n, size, outcome, own);
                List<String> unlocked = store.recordResult(seats[i].account, d[i], outcome, ctx);
                eloDelta.put(seats[i].display, d[i]);
                if (!unlocked.isEmpty() && seats[i].session != null)
                    seats[i].session.send(Json.stringify(Json.obj("type", "achievements", "ids", unlocked)));
            }
        }

        if (!moveLog.isEmpty()) {
            Store.Match m = new Store.Match();
            m.size = size;
            m.players = n;
            m.win = win;
            m.mode = "online";
            m.winner = isDraw ? "Draw" : winner >= 0 ? "Player " + (winner + 1) + " (" + syms[winner] + ")" : "Abandoned";
            m.winnerName = winner >= 0 ? seats[winner].account : null;
            for (Seat st : seats) if (st != null) m.participants.add(st.account);
            for (Map<String, Object> mv : moveLog) m.moveLog.add(Json.obj("index", mv.get("index"), "symbol", mv.get("symbol")));
            store.addMatch(m);
            if (metrics != null) metrics.matchesPlayed.incrementAndGet();
        }

        String result = isDraw ? "The match ended in a draw." : winner >= 0
                ? seats[winner].display + " (" + syms[winner] + ") wins: " + reason + "." : "The match was abandoned.";
        notifyAll(result);
        broadcastState();
    }

    // ================================================================ messaging
    private List<WsSession> attached() {
        List<WsSession> l = new ArrayList<>();
        for (Seat st : seats) if (st != null && st.session != null && st.connected) l.add(st.session);
        l.addAll(spectators);
        return l;
    }

    private Map<String, Object> snapshot() {
        List<Object> seatList = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Seat st = seats[i];
            if (st == null) seatList.add(Json.obj("empty", true, "symbol", syms[i]));
            else {
                Store.User u = store.findUser(st.account);
                int elo = u == null ? 1200 : u.elo;
                seatList.add(Json.obj("empty", false, "name", st.display, "account", st.account, "symbol", syms[i],
                        "connected", st.connected, "active", st.active, "elo", elo, "tier", Achievements.tier(elo).get("icon")));
            }
        }
        long left = 0;
        if (status == Status.ACTIVE && turnMs > 0) left = Math.max(0, (deadline - System.currentTimeMillis() + 999) / 1000);
        else if (status == Status.PAUSED && turnMs > 0) left = (pausedRemainingMs + 999) / 1000;
        return Json.obj("type", "state", "room", code, "size", size, "win", win, "players", n, "symbols", syms,
                "seats", seatList, "spectators", spectators.size(), "board", board, "turn", turn,
                "status", status.name().toLowerCase(Locale.ROOT), "timeLeft", left, "turnSeconds", turnMs / 1000,
                "lastMove", lastMove, "moves", moveLog.size(), "winner", winnerSeat, "draw", draw, "line", line,
                "reason", endReason, "elo", eloDelta, "host", hostAccount, "game", gameNo,
                "private", isPrivate, "drawOffer", drawOfferBy, "drawVotes", new ArrayList<>(drawVotes));
    }

    private void broadcastState() {
        String base = Json.stringify(snapshot());
        String head = base.substring(0, base.length() - 1);
        for (int i = 0; i < n; i++) {
            Seat st = seats[i];
            if (st != null && st.session != null && st.connected) st.session.send(head + ",\"you\":" + i + "}");
        }
        for (WsSession sp : spectators) sp.send(head + ",\"you\":-1}");
    }

    private String joinedMessage(WsSession s) {
        return Json.stringify(Json.obj("type", "room_joined", "room", code, "role", s.seat >= 0 ? "player" : "spectator",
                "seat", s.seat, "size", size, "win", win, "players", n, "turnSeconds", turnMs / 1000, "private", isPrivate));
    }

    private void notifyAll(String msg) {
        String json = Json.stringify(Json.obj("type", "notification", "message", msg));
        for (WsSession t : attached()) t.send(json);
    }

    private void send(WsSession s, String json) { s.send(json); }

    private void error(WsSession s, String code, String message) {
        s.send(Json.stringify(Json.obj("type", "error", "code", code, "message", message)));
    }

    // ================================================================ housekeeping
    private void touch() { lastActivity = System.currentTimeMillis(); }

    synchronized boolean isIdle(long now) {
        if (!attached().isEmpty()) return false;
        long quiet = now - lastActivity;
        return status == Status.FINISHED || status == Status.WAITING ? quiet > 60_000 : quiet > 5 * 60_000;
    }

    /** Lobby entry, or null if the room should not be advertised (private, finished, or an empty waiting room). */
    synchronized Map<String, Object> listing(boolean includeAll) {
        boolean waiting = status == Status.WAITING;
        if (!includeAll) {
            if (isPrivate) return null;
            if (status == Status.FINISHED) return null;
            if (waiting && seated() == 0) return null;
        }
        return Json.obj("room", code, "host", hostAccount, "players", n, "seated", seated(), "size", size, "win", win,
                "status", status.name().toLowerCase(Locale.ROOT), "open", waiting && seated() < n,
                "spectators", spectators.size(), "turnSeconds", turnMs / 1000, "private", isPrivate, "moves", moveLog.size());
    }

    synchronized Status status() { return status; }
}
