package tn.supcom.smartparking.frontendtools;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests du faux serveur (FakeServer), qui remplace fake_api.py + fake_realtime.py : fichiers
 * statiques, polygones (contrat §2.10), authentification (§2.5), GET /api/spots et WebSocket
 * (§1.4/§2.6). Repris de test_fake_api.py et test_fake_realtime.py.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
final class FakeServerTest {

    private static final List<String> SPOT_IDS = List.of("A1", "A2", "A3", "A4", "B1", "B2", "B3", "B4");
    private static final String VALID = "{\"parking\":\"P1\",\"resolution\":[640,480],\"spots\":["
        + "{\"id\":\"A1\",\"type\":\"accessible\",\"max_duration_min\":120,"
        + "\"polygon\":[[40,60],[130,60],[130,200],[40,200]]},"
        + "{\"id\":\"B4\",\"type\":\"electric\",\"max_duration_min\":60,"
        + "\"polygon\":[[340,280],[430,280],[430,420],[340,420]]}],"
        + "\"forbidden_zones\":[{\"id\":\"allee1\","
        + "\"polygon\":[[500,210],[639,210],[639,280],[500,280]]}]}";

    private static FakeServer server;
    private static String base;
    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    @TempDir
    static Path tempDir;

    @BeforeAll
    static void startServer() throws IOException {
        Path frontendDir = Path.of("..").toAbsolutePath().normalize();
        server = new FakeServer(frontendDir, tempDir.resolve("polygons.json"), 1L);
        server.start(0);
        base = "http://127.0.0.1:" + server.port();
        server.startBroadcast(0.2, msg -> {
        });
    }

    @AfterAll
    static void stopServer() throws IOException {
        server.stop();
    }

    private HttpResponse<String> call(String method, String path, String body, String token) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(5));
        if (token != null) b.header("Authorization", "Bearer " + token);
        HttpRequest.BodyPublisher publisher = body == null
            ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8);
        switch (method) {
            case "GET" -> b.GET();
            case "POST" -> b.POST(publisher);
            case "PUT" -> b.PUT(publisher);
            default -> throw new IllegalArgumentException(method);
        }
        return CLIENT.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String field(String json, String key) {
        synchronized (Json.LOCK) {
            var value = Json.parse(json).getMember(key);
            return value.isString() ? value.asString() : String.valueOf(value);
        }
    }

    // ---------- Fichiers statiques : même disposition que WildFly ----------

    @Test
    @Order(1)
    void frontOfficeAtRoot() throws Exception {
        var r = call("GET", "/login.html", null, null);
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("data-app=\"front-office\""));
    }

    @Test
    @Order(2)
    void backOfficeUnderAdmin() throws Exception {
        var r = call("GET", "/admin/", null, null);
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("Connexion opérateur"));
        var r2 = call("GET", "/admin/calibration.html", null, null);
        assertEquals(200, r2.statusCode());
        assertTrue(r2.body().contains("data-app=\"back-office\""));
    }

    @Test
    @Order(3)
    void sharedFiles() throws Exception {
        var r = call("GET", "/shared/js/session.js", null, null);
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("export async function login"));
    }

    @Test
    @Order(4)
    void adminWithoutSlashRedirects() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + "/admin")).GET().build();
        HttpClient noRedirect = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        var r = noRedirect.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(301, r.statusCode());
    }

    @Test
    @Order(5)
    void backOfficeNotServedAtRoot() throws Exception {
        var r = call("GET", "/calibration.html", null, null);
        assertEquals(404, r.statusCode());
    }

    // ---------- Polygones ----------

    @Test
    @Order(6)
    void nothingSaved404() throws Exception {
        var r = call("GET", "/api/config/polygons", null, "operator");
        assertEquals(404, r.statusCode());
        assertEquals("not_found", field(r.body(), "error"));
    }

    @Test
    @Order(7)
    void noToken401() throws Exception {
        var r = call("PUT", "/api/config/polygons", VALID, null);
        assertEquals(401, r.statusCode());
        assertEquals("unauthenticated", field(r.body(), "error"));
    }

    @Test
    @Order(8)
    void driver403() throws Exception {
        var r = call("PUT", "/api/config/polygons", VALID, "driver");
        assertEquals(403, r.statusCode());
        assertEquals("forbidden", field(r.body(), "error"));
    }

    @Test
    @Order(9)
    void invalidConfig400() throws Exception {
        String invalid = VALID
            .replace("\"id\":\"B4\"", "\"id\":\"A1\"")
            .replaceFirst("\"max_duration_min\":120", "\"max_duration_min\":0");
        var r = call("PUT", "/api/config/polygons", invalid, "operator");
        assertEquals(400, r.statusCode());
        assertEquals("invalid_config", field(r.body(), "error"));
        assertTrue(r.body().contains("en double"));
        assertTrue(r.body().contains("durée maximale"));
    }

    @Test
    @Order(10)
    void spotOutsidePlan400() throws Exception {
        String invalid = VALID.replace("\"id\":\"A1\"", "\"id\":\"P9\"");
        var r = call("PUT", "/api/config/polygons", invalid, "operator");
        assertEquals(400, r.statusCode());
        assertTrue(r.body().contains("n'existe pas dans le plan"));
    }

    @Test
    @Order(11)
    void malformedJson400() throws Exception {
        var r = call("PUT", "/api/config/polygons", "{pas du json", "operator");
        assertEquals(400, r.statusCode());
        assertEquals("invalid_request", field(r.body(), "error"));
    }

    @Test
    @Order(12)
    void saveThenReadBack() throws Exception {
        var put = call("PUT", "/api/config/polygons", VALID, "operator");
        assertEquals(200, put.statusCode());
        var get = call("GET", "/api/config/polygons", null, "operator");
        assertEquals(200, get.statusCode());
    }

    // ---------- Authentification (contrat §2.5) ----------

    private Map<String, Object> login(String email, String password) throws Exception {
        String body = "{\"email\":" + Json.quote(email) + ",\"password\":" + Json.quote(password) + "}";
        var r = call("POST", "/api/auth/login", body, null);
        Map<String, Object> out = new LinkedHashMap<>();
        synchronized (Json.LOCK) {
            var v = Json.parse(r.body());
            out.put("status", r.statusCode());
            out.put("json", v);
        }
        return out;
    }

    @Test
    @Order(13)
    void operatorLogin() throws Exception {
        var r = login("operateur@exemple.tn", "operateur123");
        assertEquals(200, r.get("status"));
        var json = (org.graalvm.polyglot.Value) r.get("json");
        String token;
        synchronized (Json.LOCK) {
            assertEquals("Bearer", json.getMember("type").asString());
            assertEquals(3600, json.getMember("expires_in").asInt());
            token = json.getMember("access_token").asString();
            String role = json.getMember("user").getMember("role").asString();
            assertEquals("OPERATOR", role);
        }
        // Les appels HTTP suivants ne doivent jamais se faire en tenant Json.LOCK : le serveur en
        // a besoin pour traiter la requête (sinon blocage mutuel, ce thread attendant la réponse
        // HTTP et le thread du serveur attendant ce même verrou).
        var me = call("GET", "/api/auth/me", null, token);
        assertEquals(200, me.statusCode());
        assertEquals("operateur@exemple.tn", field(me.body(), "email"));

        var put = call("PUT", "/api/config/polygons", VALID, token);
        assertEquals(200, put.statusCode());
    }

    @Test
    @Order(14)
    void driverLoginCannotSavePolygons() throws Exception {
        var r = login("conducteur@exemple.tn", "conducteur123");
        assertEquals(200, r.get("status"));
        var json = (org.graalvm.polyglot.Value) r.get("json");
        String token;
        synchronized (Json.LOCK) {
            assertEquals("DRIVER", json.getMember("user").getMember("role").asString());
            token = json.getMember("access_token").asString();
        }
        var put = call("PUT", "/api/config/polygons", VALID, token);
        assertEquals(403, put.statusCode());
        assertEquals("forbidden", field(put.body(), "error"));
    }

    @Test
    @Order(15)
    void wrongPassword401() throws Exception {
        var r1 = login("operateur@exemple.tn", "mauvais-mdp");
        assertEquals(401, r1.get("status"));
        var r2 = login("inconnu@exemple.tn", "mauvais-mdp");
        assertEquals(401, r2.get("status"));
        synchronized (Json.LOCK) {
            var j1 = (org.graalvm.polyglot.Value) r1.get("json");
            var j2 = (org.graalvm.polyglot.Value) r2.get("json");
            assertEquals(j1.getMember("message").asString(), j2.getMember("message").asString());
        }
    }

    @Test
    @Order(16)
    void registerThenLogin() throws Exception {
        String body = "{\"name\":\"Sara Ben Ali\",\"email\":\"Sara@Exemple.tn\","
            + "\"password\":\"motdepasse8\",\"role\":\"OPERATOR\"}";
        var r = call("POST", "/api/auth/register", body, null);
        assertEquals(201, r.statusCode());
        assertEquals("DRIVER", field(r.body(), "role")); // "role" ignoré
        assertEquals("sara@exemple.tn", field(r.body(), "email"));

        var dup = call("POST", "/api/auth/register", body, null);
        assertEquals(409, dup.statusCode());
        assertEquals("email_already_exists", field(dup.body(), "error"));

        var login = login("sara@exemple.tn", "motdepasse8");
        assertEquals(200, login.get("status"));
        synchronized (Json.LOCK) {
            var json = (org.graalvm.polyglot.Value) login.get("json");
            assertEquals("Sara Ben Ali", json.getMember("user").getMember("name").asString());
        }
    }

    @Test
    @Order(17)
    void invalidRegistration400() throws Exception {
        String body = "{\"name\":\"X\",\"email\":\"x@exemple.tn\",\"password\":\"court\"}";
        var r = call("POST", "/api/auth/register", body, null);
        assertEquals(400, r.statusCode());
        assertEquals("invalid_request", field(r.body(), "error"));
    }

    @Test
    @Order(18)
    void meWithoutTokenOrBadToken401() throws Exception {
        for (String token : new String[]{null, "bidon", "a.b.c"}) {
            var r = call("GET", "/api/auth/me", null, token);
            assertEquals(401, r.statusCode());
            assertEquals("unauthenticated", field(r.body(), "error"));
        }
    }

    // ---------- Temps réel (contrat §1.4 et §2.6) ----------

    @Test
    @Order(19)
    void spotsWithoutToken401() throws Exception {
        var r = call("GET", "/api/spots", null, null);
        assertEquals(401, r.statusCode());
        assertEquals("unauthenticated", field(r.body(), "error"));
    }

    @Test
    @Order(20)
    void spotsContractFormat() throws Exception {
        for (String token : new String[]{"driver", "operator"}) {
            var r = call("GET", "/api/spots", null, token);
            assertEquals(200, r.statusCode());
            synchronized (Json.LOCK) {
                var json = Json.parse(r.body());
                var spots = json.getMember("spots");
                assertEquals(SPOT_IDS.size(), spots.getArraySize());
                for (int i = 0; i < SPOT_IDS.size(); i++) {
                    assertEquals(SPOT_IDS.get(i), spots.getArrayElement(i).getMember("id").asString());
                }
                var summary = json.getMember("summary");
                assertEquals(8, summary.getMember("total").asInt());
                int total = summary.getMember("free").asInt() + summary.getMember("occupied").asInt()
                    + summary.getMember("reserved").asInt();
                assertEquals(8, total);
                assertEquals("accessible", spots.getArrayElement(0).getMember("type").asString());
                assertTrue(spots.getArrayElement(0).getMember("since").asString().endsWith("Z"));
            }
        }
    }

    @Test
    @Order(21)
    void websocketWithoutTokenRefused() throws Exception {
        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            handshakeRequest(socket, null);
            String status = readLine(socket.getInputStream());
            assertTrue(status.contains(" 401 "));
        }
    }

    @Test
    @Order(22)
    void websocketReceivesChanges() throws Exception {
        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            String key = handshakeRequest(socket, "operator");
            InputStream in = socket.getInputStream();
            String status = readLine(in);
            assertEquals("HTTP/1.1 101 Switching Protocols", status);
            Map<String, String> headers = readHeaders(in);
            assertEquals(WebSocketFrame.acceptKey(key), headers.get("sec-websocket-accept"));

            WebSocketFrame frame = WebSocketFrame.read(in);
            assertEquals(1, frame.opcode);
            String payload = new String(frame.data, StandardCharsets.UTF_8);
            String spotId;
            String since;
            synchronized (Json.LOCK) {
                var message = Json.parse(payload);
                spotId = message.getMember("spot").asString();
                since = message.getMember("since").asString();
                assertTrue(List.of("free", "occupied", "reserved").contains(message.getMember("state").asString()));
            }

            var r = call("GET", "/api/spots", null, "driver");
            boolean found = false;
            synchronized (Json.LOCK) {
                var spots = Json.parse(r.body()).getMember("spots");
                for (long i = 0; i < spots.getArraySize(); i++) {
                    var s = spots.getArrayElement(i);
                    if (s.getMember("id").asString().equals(spotId)) {
                        found = true;
                        assertTrue(s.getMember("since").asString().compareTo(since) >= 0);
                    }
                }
            }
            assertTrue(found);

            // Fermeture propre : le serveur confirme.
            OutputStream out = socket.getOutputStream();
            out.write(clientFrame(8, new byte[]{0x03, (byte) 0xe8}));
            out.flush();
            WebSocketFrame close;
            do {
                close = WebSocketFrame.read(in);
            } while (close != null && close.opcode != 8);
            assertEquals(8, close.opcode);
        }
    }

    @Test
    @Order(23)
    void acceptKeyRfc6455() {
        // Exemple de la RFC 6455, §1.3
        assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", WebSocketFrame.acceptKey("dGhlIHNhbXBsZSBub25jZQ=="));
    }

    private static String handshakeRequest(Socket socket, String token) throws IOException {
        byte[] keyBytes = new byte[16];
        new SecureRandom().nextBytes(keyBytes);
        String key = Base64.getEncoder().encodeToString(keyBytes);
        String path = "/api/ws/spots" + (token != null ? "?token=" + token : "");
        socket.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\n"
            + "Connection: Upgrade\r\nSec-WebSocket-Key: " + key + "\r\nSec-WebSocket-Version: 13\r\n\r\n")
            .getBytes(StandardCharsets.US_ASCII));
        socket.getOutputStream().flush();
        return key;
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder line = new StringBuilder();
        int c;
        while ((c = in.read()) != -1 && c != '\n') {
            if (c != '\r') line.append((char) c);
        }
        return line.toString();
    }

    private static Map<String, String> readHeaders(InputStream in) throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        String line;
        while (!(line = readLine(in)).isEmpty()) {
            int colon = line.indexOf(':');
            if (colon < 0) continue;
            headers.put(line.substring(0, colon).trim().toLowerCase(java.util.Locale.ROOT), line.substring(colon + 1).trim());
        }
        return headers;
    }

    private static byte[] clientFrame(int opcode, byte[] data) {
        byte[] mask = new byte[4];
        new SecureRandom().nextBytes(mask);
        byte[] out = new byte[2 + 4 + data.length];
        out[0] = (byte) (0x80 | opcode);
        out[1] = (byte) (0x80 | data.length);
        System.arraycopy(mask, 0, out, 2, 4);
        for (int i = 0; i < data.length; i++) {
            out[6 + i] = (byte) (data[i] ^ mask[i % 4]);
        }
        return out;
    }
}
