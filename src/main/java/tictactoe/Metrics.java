package tictactoe;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** Live server counters, exposed by /health and the admin monitor (handy for demonstrating the network layer). */
public final class Metrics {
    public final long startedAt = System.currentTimeMillis();
    public final AtomicLong httpRequests = new AtomicLong();
    public final AtomicLong wsConnectionsTotal = new AtomicLong();
    public final AtomicInteger wsActive = new AtomicInteger();
    public final AtomicLong wsMessagesIn = new AtomicLong();
    public final AtomicLong wsMessagesOut = new AtomicLong();
    public final AtomicLong wsBytesIn = new AtomicLong();
    public final AtomicLong wsBytesOut = new AtomicLong();
    public final AtomicLong matchesPlayed = new AtomicLong();

    public Map<String, Object> snapshot() {
        return Json.obj("uptime_seconds", (System.currentTimeMillis() - startedAt) / 1000,
                "http_requests", httpRequests.get(),
                "ws_active", wsActive.get(), "ws_connections_total", wsConnectionsTotal.get(),
                "ws_messages_in", wsMessagesIn.get(), "ws_messages_out", wsMessagesOut.get(),
                "ws_bytes_in", wsBytesIn.get(), "ws_bytes_out", wsBytesOut.get(),
                "matches_played", matchesPlayed.get());
    }
}
