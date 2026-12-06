package tictactoe;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Base64;

/** Wires every component together. Used by {@link Main} and by the integration tests. */
public final class App {
    public final Config config;
    public final Store store;
    public final Gemini gemini;
    public final RoomManager rooms;
    public final Matchmaker matchmaker;
    public final Metrics metrics;
    public final WebServer server;
    public final String adminName;

    public App(Config cfg) throws IOException {
        this.config = cfg;
        Path dataDir = Path.of(cfg.get("DATA_DIR", "data"));
        Path webDir = Path.of(cfg.get("WEB_DIR", "web"));
        this.store = new Store(dataDir);
        byte[] jwtSecret = loadJwtSecret(cfg, dataDir);
        this.adminName = cfg.get("ADMIN_USERNAME", "admin");
        seedAdmin(cfg);

        this.gemini = new Gemini(cfg.get("GEMINI_API_KEY", ""), cfg.get("GEMINI_BASE_URL", ""),
                cfg.get("GEMINI_MODEL", ""), cfg.getInt("GEMINI_TIMEOUT_SECONDS", 12));
        this.metrics = new Metrics();
        this.rooms = new RoomManager(store, metrics, cfg.getInt("TURN_SECONDS", 10), cfg.getInt("RECONNECT_GRACE_SECONDS", 30));
        this.matchmaker = new Matchmaker(rooms, store, cfg.getInt("MATCH_BASE_ELO_WINDOW", 100), cfg.getInt("MATCH_WIDEN_PER_SECOND", 25));
        Realtime realtime = new Realtime(store, rooms, matchmaker, jwtSecret);
        boolean trustProxy = cfg.getBool("TRUST_PROXY", false);
        this.server = new WebServer(cfg.getInt("PORT", 5000), webDir, realtime, trustProxy, metrics);
        new Api(store, gemini, rooms, metrics, jwtSecret, adminName, trustProxy).register(server);
    }

    public void start() throws IOException { server.start(); }

    public void stop() {
        server.stop();
        rooms.shutdown();
    }

    private static byte[] loadJwtSecret(Config cfg, Path dataDir) throws IOException {
        String s = cfg.get("JWT_SECRET_KEY", null);
        if (s != null && s.length() >= 16) return s.getBytes(StandardCharsets.UTF_8);
        Path f = dataDir.resolve("jwt.secret");                   // generated once, then reused across restarts
        if (Files.isRegularFile(f)) return Base64.getDecoder().decode(Files.readString(f).trim());
        byte[] k = Crypto.randomBytes(32);
        Files.writeString(f, Base64.getEncoder().encodeToString(k));
        try {
            Files.setPosixFilePermissions(f, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException ignored) {}
        return k;
    }

    private void seedAdmin(Config cfg) {
        if (store.findUser(adminName) != null) return;
        String pw = cfg.get("ADMIN_PASSWORD", null);
        boolean generated = false;
        if (pw == null || pw.length() < 6) {
            pw = Base64.getUrlEncoder().withoutPadding().encodeToString(Crypto.randomBytes(9));
            generated = true;
        }
        store.createUser(adminName, Crypto.hashPassword(pw));
        System.out.println("[admin] created admin account '" + adminName + "'"
                + (generated ? " with generated password: " + pw + "   (set ADMIN_PASSWORD in .env to choose your own)" : ""));
    }
}
