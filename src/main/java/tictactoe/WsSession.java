package tictactoe;

import java.io.*;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * One WebSocket connection (RFC 6455) on top of a raw TCP socket.
 *
 *  reading : the connection's own thread runs {@link #readLoop}, which decodes (masked) client frames;
 *  writing : a dedicated writer thread drains a bounded queue, so game logic never blocks on a slow client.
 */
public final class WsSession {
    private static final int MAX_MESSAGE_BYTES = 16 * 1024;
    private static final byte[] CLOSE_MARKER = new byte[0];

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final BlockingQueue<byte[]> outbound = new LinkedBlockingQueue<>(512);
    private volatile boolean closed = false;

    public final String ip;
    public volatile String user;            // set after the "auth" message
    public volatile Room room;              // room currently attached to (guarded by Room's lock)
    public volatile int seat = -1;          // seat index inside room, -1 for spectators
    public long lastChatAt = 0;             // used by Room for chat rate limiting
    public long lastEmoteAt = 0;            // and for emote rate limiting
    private final Metrics metrics;
    public final long connectedAt = System.currentTimeMillis();

    public WsSession(Socket socket, InputStream in, OutputStream out, String ip, Metrics metrics) {
        this.metrics = metrics;
        this.socket = socket;
        this.in = in;
        this.out = out;
        this.ip = ip;
    }

    public boolean isClosed() { return closed; }

    // ---------------------------------------------------------------- writing
    public void startWriter() {
        Thread t = new Thread(this::writeLoop, "ws-writer-" + ip);
        t.setDaemon(true);
        t.start();
    }

    private void writeLoop() {
        try {
            while (true) {
                byte[] frame = outbound.poll(500, TimeUnit.MILLISECONDS);
                if (frame == null) {
                    if (closed) break;
                    continue;
                }
                if (frame == CLOSE_MARKER) break;
                out.write(frame);
                out.flush();
            }
        } catch (IOException | InterruptedException ignored) {
        } finally {
            closeSocket();
        }
    }

    /** Queues a text message. Returns false (and drops the connection) if the client cannot keep up. */
    public boolean send(String text) {
        if (closed) return false;
        byte[] frame = encode(0x1, text.getBytes(StandardCharsets.UTF_8));
        if (metrics != null) { metrics.wsMessagesOut.incrementAndGet(); metrics.wsBytesOut.addAndGet(frame.length); }
        if (!outbound.offer(frame)) {
            closeNow();
            return false;
        }
        return true;
    }

    /** Graceful close: sends a close frame after everything already queued, then closes the socket. */
    public void close(int code, String reason) {
        if (closed) return;
        closed = true;
        byte[] r = reason == null ? new byte[0] : reason.getBytes(StandardCharsets.UTF_8);
        byte[] payload = new byte[2 + Math.min(r.length, 100)];
        payload[0] = (byte) (code >> 8);
        payload[1] = (byte) code;
        System.arraycopy(r, 0, payload, 2, payload.length - 2);
        if (!outbound.offer(encode(0x8, payload))) closeNow();
        else outbound.offer(CLOSE_MARKER);
    }

    private void closeNow() {
        closed = true;
        closeSocket();
    }

    private void closeSocket() {
        closed = true;
        try { socket.close(); } catch (IOException ignored) {}
    }

    /** Server-to-client frames are never masked. */
    static byte[] encode(int opcode, byte[] payload) {
        int len = payload.length;
        ByteArrayOutputStream b = new ByteArrayOutputStream(len + 10);
        b.write(0x80 | opcode);                     // FIN + opcode
        if (len < 126) {
            b.write(len);
        } else if (len <= 0xFFFF) {
            b.write(126);
            b.write(len >> 8);
            b.write(len);
        } else {
            b.write(127);
            for (int i = 7; i >= 0; i--) b.write((int) (((long) len >> (8 * i)) & 0xFF));
        }
        b.write(payload, 0, len);
        return b.toByteArray();
    }

    // ---------------------------------------------------------------- reading
    /**
     * Blocks, delivering each complete text message to {@code onText}, until the connection ends.
     * Handles fragmentation, ping/pong and the closing handshake.
     */
    public void readLoop(Consumer<String> onText) {
        ByteArrayOutputStream fragments = null;
        try {
            while (!closed) {
                int b0 = in.read();
                if (b0 < 0) return;
                int b1 = in.read();
                if (b1 < 0) return;
                boolean fin = (b0 & 0x80) != 0;
                int opcode = b0 & 0x0F;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7F;
                if (len == 126) len = ((long) readByte() << 8) | readByte();
                else if (len == 127) { len = 0; for (int i = 0; i < 8; i++) len = (len << 8) | readByte(); }
                if (!masked) { close(1002, "client frames must be masked"); return; }
                if (len > MAX_MESSAGE_BYTES) { close(1009, "message too big"); return; }
                byte[] mask = new byte[4];
                readFully(mask);
                byte[] payload = new byte[(int) len];
                readFully(payload);
                for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
                if (metrics != null) { metrics.wsBytesIn.addAndGet(payload.length + 6L); if (opcode == 0x1) metrics.wsMessagesIn.incrementAndGet(); }

                if (opcode >= 0x8) {                       // control frames
                    if (!fin || len > 125) { close(1002, "bad control frame"); return; }
                    if (opcode == 0x8) { close(1000, ""); return; }
                    if (opcode == 0x9 && !closed) outbound.offer(encode(0xA, payload)); // ping -> pong
                    continue;                              // pong / unknown: ignore
                }
                if (opcode == 0x1 || opcode == 0x2) {
                    if (fragments != null) { close(1002, "unexpected new data frame"); return; }
                    if (fin) { if (opcode == 0x1) onText.accept(new String(payload, StandardCharsets.UTF_8)); }
                    else if (opcode == 0x1) { fragments = new ByteArrayOutputStream(); fragments.write(payload); }
                    else { /* binary fragments unsupported: ignore */ }
                } else if (opcode == 0x0) {                // continuation
                    if (fragments == null) { close(1002, "unexpected continuation"); return; }
                    if (fragments.size() + payload.length > MAX_MESSAGE_BYTES) { close(1009, "message too big"); return; }
                    fragments.write(payload);
                    if (fin) {
                        String text = new String(fragments.toByteArray(), StandardCharsets.UTF_8);
                        fragments = null;
                        onText.accept(text);
                    }
                } else {
                    close(1002, "unsupported opcode");
                    return;
                }
            }
        } catch (SocketTimeoutException e) {
            close(1001, "idle timeout");
        } catch (IOException ignored) {
            // connection dropped
        }
    }

    private int readByte() throws IOException {
        int b = in.read();
        if (b < 0) throw new EOFException();
        return b;
    }

    private void readFully(byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int r = in.read(buf, off, buf.length - off);
            if (r < 0) throw new EOFException();
            off += r;
        }
    }
}
