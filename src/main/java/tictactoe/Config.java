package tictactoe;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Reads configuration from real environment variables first, then from a .env file. */
public final class Config {
    private final Map<String, String> file = new HashMap<>();

    public Config(Path envFile) {
        if (envFile != null && Files.isRegularFile(envFile)) {
            try {
                for (String line : Files.readAllLines(envFile, StandardCharsets.UTF_8)) {
                    line = line.strip();
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    if (line.startsWith("export ")) line = line.substring(7).strip();
                    int eq = line.indexOf('=');
                    if (eq <= 0) continue;
                    String k = line.substring(0, eq).strip();
                    String v = line.substring(eq + 1).strip();
                    if (v.length() >= 2 && ((v.startsWith("\"") && v.endsWith("\"")) || (v.startsWith("'") && v.endsWith("'"))))
                        v = v.substring(1, v.length() - 1);
                    file.put(k, v);
                }
            } catch (IOException e) {
                System.err.println("[config] could not read " + envFile + ": " + e.getMessage());
            }
        }
    }

    public String get(String key, String def) {
        String v = System.getenv(key);
        if (v == null || v.isBlank()) v = file.get(key);
        return (v == null || v.isBlank()) ? def : v.trim();
    }

    public int getInt(String key, int def) {
        try { return Integer.parseInt(get(key, String.valueOf(def))); } catch (NumberFormatException e) { return def; }
    }

    public boolean getBool(String key, boolean def) {
        String v = get(key, null);
        return v == null ? def : v.equalsIgnoreCase("true") || v.equals("1") || v.equalsIgnoreCase("yes");
    }
}
