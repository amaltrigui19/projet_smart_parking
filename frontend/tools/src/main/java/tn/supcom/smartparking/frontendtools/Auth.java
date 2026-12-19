package tn.supcom.smartparking.frontendtools;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

/**
 * Fausse authentification (contrat docs/contrats.md §2.5) : comptes en mémoire, jeton en forme de
 * JWT (en-tête.charge utile.signature) mais JAMAIS signé. Outil de test, jamais à déployer.
 */
final class Auth {

    static final long TOKEN_LIFETIME_S = 3600;
    private static final Pattern VALID_EMAIL = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");
    private static final Map<String, String> TEST_TOKENS = Map.of("operator", "OPERATOR", "driver", "DRIVER");
    private static final SecureRandom RANDOM = new SecureRandom();

    final Map<String, User> users = new ConcurrentHashMap<>(); // email -> utilisateur

    static final class User {
        final String id;
        volatile String name;
        final String email;
        volatile String role;
        volatile boolean active = true;
        final String passwordHash;
        final String createdAt = Parking.now();
        final List<Permission> permissions = new CopyOnWriteArrayList<>();

        User(String id, String name, String email, String role, String passwordHash) {
            this.id = id;
            this.name = name;
            this.email = email;
            this.role = role;
            this.passwordHash = passwordHash;
        }
    }

    /** Autorisation PMR ou électrique (contrat §2.11) ; end = null : sans fin. */
    record Permission(String id, String type, String start, String end) {
    }

    Auth() {
        resetAccounts();
    }

    void resetAccounts() {
        users.clear();
        createUser("Opérateur de test", "operateur@exemple.tn", "operateur123", "OPERATOR");
        createUser("Conducteur de test", "conducteur@exemple.tn", "conducteur123", "DRIVER");
    }

    User createUser(String name, String email, String password, String role) {
        User u = new User("u_" + randomHex(4), name, email, role, hash(password));
        users.put(email, u);
        return u;
    }

    static boolean validEmail(String email) {
        return VALID_EMAIL.matcher(email).matches();
    }

    static String hash(String password) {
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            byte[] digest = sha256.digest(password.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    static String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        StringBuilder hex = new StringBuilder(bytes * 2);
        for (byte x : b) hex.append(String.format("%02x", x));
        return hex.toString();
    }

    /** Jeton en forme de JWT (en-tête.charge utile.signature) mais NON signé : outil de test seulement. */
    String makeToken(User u) {
        long now = System.currentTimeMillis() / 1000;
        Map<String, Object> header = new LinkedHashMap<>();
        header.put("alg", "none");
        header.put("typ", "JWT");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("iss", "fake-api");
        payload.put("sub", u.id);
        payload.put("upn", u.email);
        payload.put("role", u.role);
        payload.put("groups", new String[]{u.role});
        payload.put("iat", now);
        payload.put("exp", now + TOKEN_LIFETIME_S);
        return b64(headerJson(header)) + "." + b64(payloadJson(payload)) + ".not-signed";
    }

    private static String headerJson(Map<String, Object> h) {
        return "{\"alg\":\"none\",\"typ\":\"JWT\"}";
    }

    private static String payloadJson(Map<String, Object> p) {
        return "{\"iss\":\"fake-api\",\"sub\":" + Json.quote((String) p.get("sub"))
            + ",\"upn\":" + Json.quote((String) p.get("upn"))
            + ",\"role\":" + Json.quote((String) p.get("role"))
            + ",\"groups\":[" + Json.quote(((String[]) p.get("groups"))[0]) + "]"
            + ",\"iat\":" + p.get("iat") + ",\"exp\":" + p.get("exp") + "}";
    }

    private static String b64(String json) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    /** Charge utile si le jeton vient de cette fausse API et n'est pas expiré, sinon null. */
    Map<String, Object> readToken(String token) {
        if (token == null) return null;
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3) return null;
        try {
            String json = new String(Base64.getUrlDecoder().decode(pad(parts[1])), StandardCharsets.UTF_8);
            var value = Json.parse(json);
            if (value.isNull() || !value.hasMembers()) return null;
            long exp = value.hasMember("exp") ? value.getMember("exp").asLong() : 0;
            if (exp <= System.currentTimeMillis() / 1000) return null;
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("sub", value.hasMember("sub") ? value.getMember("sub").asString() : null);
            out.put("role", value.hasMember("role") ? value.getMember("role").asString() : null);
            return out;
        } catch (RuntimeException e) {
            return null; // base64/JSON invalide : jeton refusé, pas une erreur serveur
        }
    }

    private static String pad(String base64url) {
        int rem = base64url.length() % 4;
        return rem == 0 ? base64url : base64url + "=".repeat(4 - rem);
    }

    /** Rôle d'un jeton : jeton de test (« operator », « driver ») ou jeton de la fausse connexion. null si invalide. */
    String tokenRole(String token) {
        if (token == null || token.isEmpty()) return null;
        String test = TEST_TOKENS.get(token.toLowerCase(java.util.Locale.ROOT));
        if (test != null) return test;
        Map<String, Object> payload;
        synchronized (Json.LOCK) {
            payload = readToken(token);
        }
        if (payload == null) return null;
        User u = userById((String) payload.get("sub"));
        if (u != null) return u.active ? u.role : null; // compte désactivé : jetons en cours refusés (§2.11)
        return (String) payload.get("role");
    }

    User userById(String id) {
        return users.values().stream().filter(u -> u.id.equals(id)).findFirst().orElse(null);
    }
}
