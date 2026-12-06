package tictactoe;

import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/** Password hashing (PBKDF2), JWT (HS256) and the WebSocket handshake digest - all from the JDK. */
public final class Crypto {
    private Crypto() {}

    private static final SecureRandom RNG = new SecureRandom();
    private static final int PBKDF2_ITERATIONS = 120_000;
    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    // ---------------------------------------------------------------- passwords
    public static String hashPassword(String password) {
        byte[] salt = new byte[16];
        RNG.nextBytes(salt);
        byte[] h = pbkdf2(password.toCharArray(), salt, PBKDF2_ITERATIONS);
        return "pbkdf2$" + PBKDF2_ITERATIONS + "$" + b64(salt) + "$" + b64(h);
    }

    public static boolean verifyPassword(String password, String stored) {
        try {
            String[] p = stored.split("\\$");
            if (p.length != 4 || !p[0].equals("pbkdf2")) return false;
            int it = Integer.parseInt(p[1]);
            byte[] salt = Base64.getDecoder().decode(p[2]);
            byte[] expected = Base64.getDecoder().decode(p[3]);
            byte[] actual = pbkdf2(password.toCharArray(), salt, it);
            return MessageDigest.isEqual(expected, actual);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static byte[] pbkdf2(char[] pw, byte[] salt, int iterations) {
        try {
            SecretKeyFactory f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            return f.generateSecret(new PBEKeySpec(pw, salt, iterations, 256)).getEncoded();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // --------------------------------------------------------------------- JWT
    public static String jwtSign(String subject, long ttlSeconds, byte[] secret) {
        long now = System.currentTimeMillis() / 1000;
        Map<String, Object> header = new LinkedHashMap<>();
        header.put("alg", "HS256");
        header.put("typ", "JWT");
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("sub", subject);
        claims.put("iat", now);
        claims.put("exp", now + ttlSeconds);
        String h = b64url(Json.stringify(header).getBytes(StandardCharsets.UTF_8));
        String c = b64url(Json.stringify(claims).getBytes(StandardCharsets.UTF_8));
        String sig = b64url(hmac(secret, (h + "." + c).getBytes(StandardCharsets.UTF_8)));
        return h + "." + c + "." + sig;
    }

    /** Returns the subject if the token is authentic and unexpired, otherwise null. */
    public static String jwtVerify(String token, byte[] secret) {
        try {
            if (token == null) return null;
            String[] p = token.split("\\.");
            if (p.length != 3) return null;
            Map<String, Object> header = Json.parseObject(new String(Base64.getUrlDecoder().decode(p[0]), StandardCharsets.UTF_8));
            if (!"HS256".equals(header.get("alg"))) return null;           // rejects alg=none and algorithm confusion
            byte[] expected = hmac(secret, (p[0] + "." + p[1]).getBytes(StandardCharsets.UTF_8));
            byte[] given = Base64.getUrlDecoder().decode(p[2]);
            if (!MessageDigest.isEqual(expected, given)) return null;
            Map<String, Object> claims = Json.parseObject(new String(Base64.getUrlDecoder().decode(p[1]), StandardCharsets.UTF_8));
            Object exp = claims.get("exp");
            if (!(exp instanceof Number) || ((Number) exp).longValue() < System.currentTimeMillis() / 1000) return null;
            Object sub = claims.get("sub");
            return sub instanceof String ? (String) sub : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    public static byte[] hmac(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // --------------------------------------------------------------- WebSocket
    /** RFC 6455 section 4.2.2: base64(SHA-1(key + GUID)). */
    public static String wsAccept(String clientKey) {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            return Base64.getEncoder().encodeToString(sha1.digest((clientKey + WS_GUID).getBytes(StandardCharsets.US_ASCII)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ----------------------------------------------------------------- helpers
    public static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        RNG.nextBytes(b);
        return b;
    }

    public static SecureRandom rng() { return RNG; }

    public static String b64(byte[] b) { return Base64.getEncoder().encodeToString(b); }

    public static String b64url(byte[] b) { return Base64.getUrlEncoder().withoutPadding().encodeToString(b); }
}
