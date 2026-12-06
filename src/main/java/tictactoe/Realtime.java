package tictactoe;

import java.util.Map;

/**
 * Handles the WebSocket protocol of the game. Every message is a JSON object with a "type".
 *
 * client -> server: auth, ping{t}, create_room{players,win,turnSeconds,private}, join_room{room,spectator}, leave_room,
 *                   find_match{players}, cancel_match, make_move{index}, pause_toggle, resign, offer_draw,
 *                   respond_draw{accept}, chat{msg}, emote{id}, rematch
 * server -> client: auth_ok, pong{t,server}, room_joined, state, notification, chat, emote, achievements,
 *                   queue_status, error, kicked, left_room
 */
public final class Realtime implements WebServer.WsHandler {
    private final Store store;
    private final RoomManager rooms;
    private final Matchmaker matchmaker;
    private final byte[] jwtSecret;

    public Realtime(Store store, RoomManager rooms, Matchmaker matchmaker, byte[] jwtSecret) {
        this.store = store;
        this.rooms = rooms;
        this.matchmaker = matchmaker;
        this.jwtSecret = jwtSecret;
    }

    @Override
    public void handle(WsSession s) {
        s.startWriter();
        // Unauthenticated sockets are dropped after 10 s so they cannot pile up.
        rooms.later(() -> { if (s.user == null) s.close(1008, "authentication required"); }, 10_000);
        final long[] window = {System.currentTimeMillis(), 0};
        try {
            s.readLoop(text -> {
                long now = System.currentTimeMillis();
                if (now - window[0] > 5000) { window[0] = now; window[1] = 0; }
                if (++window[1] > 80) { s.close(1008, "too many messages"); return; }   // flood guard
                try {
                    onMessage(s, text);
                } catch (RuntimeException e) {
                    System.err.println("[ws] error handling message: " + e);
                    err(s, "internal", "Server error while handling your request.");
                }
            });
        } finally {
            matchmaker.drop(s);
            Room r = s.room;
            if (r != null) r.disconnect(s);
        }
    }

    private void onMessage(WsSession s, String text) {
        Map<String, Object> msg;
        try {
            msg = Json.parseObject(text);
        } catch (Json.JsonException e) {
            err(s, "bad_json", "Malformed message.");
            return;
        }
        String type = Json.str(msg, "type", "");

        if (type.equals("ping")) {                       // echoes the client timestamp so it can measure round-trip time
            Object t = msg.get("t");
            s.send(Json.stringify(Json.obj("type", "pong", "t", t instanceof Number ? t : 0, "server", System.currentTimeMillis())));
            return;
        }

        if (type.equals("auth")) {
            String sub = Crypto.jwtVerify(Json.str(msg, "token", ""), jwtSecret);
            Store.User u = sub == null ? null : store.findUser(sub);
            if (u == null) { err(s, "auth", "Invalid or expired login. Please log in again."); s.close(1008, "auth failed"); return; }
            s.user = u.username;
            s.send(Json.stringify(Json.obj("type", "auth_ok", "username", u.username, "elo", u.elo, "tier", Achievements.tier(u.elo))));
            return;
        }
        if (s.user == null) { err(s, "auth", "Send an auth message first."); return; }

        switch (type) {
            case "create_room": {
                int players = Json.integer(msg, "players", 2);
                if (players < Game.MIN_PLAYERS || players > Game.MAX_PLAYERS) { err(s, "create", "Players must be between 2 and 6."); return; }
                int win = Json.integer(msg, "win", Game.defaultWin(players));
                if (!Game.validWin(players, win)) win = Game.defaultWin(players);
                long turnMs = rooms.normalizeTurnMs(Json.integer(msg, "turnSeconds", -1));
                boolean priv = Json.bool(msg, "private", false);
                matchmaker.drop(s);
                leaveCurrent(s, null);
                Room r = rooms.create(players, win, s.user, turnMs, priv);
                if (r == null) { err(s, "create", "The server is full right now. Try again shortly."); return; }
                r.join(s, false);
                return;
            }
            case "join_room": {
                Room r = rooms.get(Json.str(msg, "room", ""));
                if (r == null) { err(s, "join", "Room not found. Check the code and try again."); return; }
                matchmaker.drop(s);
                leaveCurrent(s, r);
                r.join(s, Json.bool(msg, "spectator", false));
                return;
            }
            case "leave_room": {
                Room r = s.room;
                if (r != null) r.leave(s);
                s.send("{\"type\":\"left_room\"}");
                return;
            }
            case "find_match": {
                String problem = matchmaker.enqueue(s, Json.integer(msg, "players", 2));
                if (problem != null) err(s, "queue", problem);
                return;
            }
            case "cancel_match": {
                if (!matchmaker.cancel(s)) s.send("{\"type\":\"queue_status\",\"state\":\"idle\"}");
                return;
            }
            case "make_move": {
                Room r = s.room;
                if (r == null) { err(s, "move", "You are not in a room."); return; }
                r.move(s, Json.integer(msg, "index", -1));
                return;
            }
            case "pause_toggle": {
                Room r = s.room;
                if (r == null) { err(s, "pause", "You are not in a room."); return; }
                r.togglePause(s);
                return;
            }
            case "resign": {
                Room r = s.room;
                if (r == null) { err(s, "resign", "You are not in a room."); return; }
                r.resign(s);
                return;
            }
            case "offer_draw": {
                Room r = s.room;
                if (r == null) { err(s, "draw", "You are not in a room."); return; }
                r.offerDraw(s);
                return;
            }
            case "respond_draw": {
                Room r = s.room;
                if (r == null) { err(s, "draw", "You are not in a room."); return; }
                r.respondDraw(s, Json.bool(msg, "accept", false));
                return;
            }
            case "rematch": {
                Room r = s.room;
                if (r == null) { err(s, "rematch", "You are not in a room."); return; }
                r.rematch(s);
                return;
            }
            case "chat": {
                Room r = s.room;
                if (r == null) { err(s, "chat", "Join a room to chat."); return; }
                r.chat(s, Json.str(msg, "msg", ""));
                return;
            }
            case "emote": {
                Room r = s.room;
                if (r == null) return;
                r.emote(s, Json.str(msg, "id", ""));
                return;
            }
            default:
                err(s, "unknown", "Unknown message type '" + type + "'.");
        }
    }

    /** Leaves the session's current room (if different from the target) before joining another. */
    private void leaveCurrent(WsSession s, Room target) {
        Room cur = s.room;
        if (cur != null && cur != target) cur.leave(s);
    }

    private static void err(WsSession s, String code, String message) {
        s.send(Json.stringify(Json.obj("type", "error", "code", code, "message", message)));
    }
}
