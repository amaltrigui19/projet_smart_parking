package tn.supcom.smartparking.frontendtools;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Routes d'exploitation de la fausse API (AdminRoutes) : configuration (contrat §2.10) et comptes (§2.11),
 * et fichiers de la coquille du back office. Un serveur neuf par test : les tests ne dépendent pas de leur ordre.
 */
class AdminRoutesTest {

    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    @TempDir
    Path tempDir;
    private FakeServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = new FakeServer(Path.of("..").toAbsolutePath().normalize(), tempDir.resolve("polygons.json"), 1L);
        server.start(0);
    }

    @AfterEach
    void stopServer() throws IOException {
        server.stop();
    }

    private HttpResponse<String> call(String method, String path, String body, String token) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
            .timeout(Duration.ofSeconds(10))
            .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (token != null) b.header("Authorization", "Bearer " + token);
        return CLIENT.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> operator(String method, String path, String body) throws Exception {
        return call(method, path, body, "operator");
    }

    /** Évalue une expression JS sur la réponse (nommée r), par exemple "r.spots.length". */
    private static String read(HttpResponse<String> response, String expr) {
        synchronized (Json.LOCK) {
            return Json.CTX.eval("js", "(r) => String(" + expr + ")").execute(Json.parse(response.body())).asString();
        }
    }

    private static void assertRefused(int status, String error, HttpResponse<String> response) {
        assertEquals(status, response.statusCode(), response.body());
        assertEquals(error, read(response, "r.error"));
    }

    private String login(String email, String password) throws Exception {
        var r = call("POST", "/api/auth/login", "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}", null);
        assertEquals(200, r.statusCode(), r.body());
        return read(r, "r.access_token");
    }

    private String userId(String email) throws Exception {
        return read(operator("GET", "/api/users", null), "r.find((u) => u.email === '" + email + "').id");
    }

    // ---------- Droits ----------

    @Test
    void reserveAuxOperateurs() throws Exception {
        for (String path : new String[]{"/api/config/layout", "/api/config/settings", "/api/users"}) {
            assertRefused(401, "unauthenticated", call("GET", path, null, null));
            assertRefused(403, "forbidden", call("GET", path, null, "driver"));
        }
        assertRefused(403, "forbidden", call("PATCH", "/api/config/spots/A1", "{\"max_duration_min\":5}", "driver"));
        assertEquals(200, call("GET", "/api/parking", null, "driver").statusCode()); // le plan sert aussi aux conducteurs
    }

    // ---------- Configuration ----------

    @Test
    void planInitialDuContrat() throws Exception {
        var r = operator("GET", "/api/config/layout", null);
        assertEquals("8 45,30 10,0,6,10 28,20,6,10 14 13", read(r, "[r.spots.length, r.dimensions_cm, r.spots[0].rect_cm, "
            + "r.spots[7].rect_cm, r.graph.nodes.length, r.graph.edges.length].join(' ')"));
        // Le plan de départ respecte ses propres règles : il peut être renvoyé tel quel.
        assertEquals(200, operator("PUT", "/api/config/layout", r.body()).statusCode());
    }

    @Test
    void modifierUnePlaceChangeAussiLesPlacesEtLePlan() throws Exception {
        var r = operator("PATCH", "/api/config/spots/A2", "{\"type\":\"electric\",\"max_duration_min\":2}");
        assertEquals(200, r.statusCode(), r.body());
        assertEquals("electric 2", read(r, "r.type + ' ' + r.max_duration_min"));
        // Même objet que dans GET /api/spots, et en mémoire seulement : aucun fichier de polygones n'est écrit.
        assertEquals(read(operator("GET", "/api/spots", null), "JSON.stringify(r.spots[1])"), read(r, "JSON.stringify(r)"));
        assertFalse(Files.exists(tempDir.resolve("polygons.json")));
        assertEquals("electric 2", read(operator("GET", "/api/spots", null), "r.spots[1].type + ' ' + r.spots[1].max_duration_min"));
        assertEquals("electric", read(operator("GET", "/api/config/layout", null), "r.spots[1].type"));
    }

    @Test
    void placeInconnueOuInvalide() throws Exception {
        assertRefused(404, "not_found", operator("PATCH", "/api/config/spots/Z9", "{\"max_duration_min\":5}"));
        assertRefused(400, "invalid_config", operator("PATCH", "/api/config/spots/A2", "{\"max_duration_min\":0}"));
        assertRefused(400, "invalid_config", operator("PATCH", "/api/config/spots/A2", "{\"type\":\"vip\"}"));
    }

    @Test
    void planRefuse() throws Exception {
        String plan = operator("GET", "/api/config/layout", null).body();
        assertRefused(400, "invalid_config", operator("PUT", "/api/config/layout", plan.replace("[37,10,8,10]", "[38,10,8,10]")));
        assertRefused(400, "invalid_config", operator("PUT", "/api/config/layout", plan.replace("\"id\":\"E\"", "\"id\":\"X\"")));
        assertRefused(400, "invalid_config",
            operator("PUT", "/api/config/layout", plan.replace("{\"from\":\"E\",\"to\":\"I1\",\"length_cm\":13},", "")));
        assertRefused(400, "invalid_config", operator("PUT", "/api/config/layout", "{\"parking\":\"P1\"}"));
        assertEquals(plan, operator("GET", "/api/config/layout", null).body()); // rien n'a changé
    }

    @Test
    void reglages() throws Exception {
        var r = operator("PATCH", "/api/config/settings", "{\"hourly_rate\":2.25,\"lock_min\":5}");
        assertEquals(200, r.statusCode(), r.body());
        assertEquals("2.25 TND 5 60", read(operator("GET", "/api/config/settings", null),
            "[r.hourly_rate, r.currency, r.lock_min, r.arrival_confirmation_s].join(' ')"));
        assertRefused(400, "invalid_request", operator("PATCH", "/api/config/settings", "{\"lock_min\":0}"));
        assertRefused(400, "invalid_request", operator("PATCH", "/api/config/settings", "{\"inconnu\":1}"));
    }

    // ---------- Comptes ----------

    @Test
    void creerUnCompteEtSeConnecter() throws Exception {
        String body = "{\"name\":\"Agent Accueil\",\"email\":\"Agent@exemple.tn\",\"password\":\"motdepasse8\",\"role\":\"OPERATOR\"}";
        var r = operator("POST", "/api/users", body);
        assertEquals(201, r.statusCode(), r.body());
        assertEquals("agent@exemple.tn OPERATOR true 0", read(r, "[r.email, r.role, r.active, r.permissions.length].join(' ')"));
        assertFalse(r.body().contains("password"));
        assertRefused(409, "email_already_exists", operator("POST", "/api/users", body));
        assertRefused(400, "invalid_request", operator("POST", "/api/users", body.replace("motdepasse8", "court")));
        assertEquals(200, call("GET", "/api/users", null, login("agent@exemple.tn", "motdepasse8")).statusCode());
        assertEquals("1", read(operator("GET", "/api/users?role=DRIVER&active=true", null), "r.length"));
    }

    @Test
    void unCompteDesactiveNePeutPlusRienFaire() throws Exception {
        String token = login("conducteur@exemple.tn", "conducteur123");
        String id = userId("conducteur@exemple.tn");
        assertEquals(200, operator("PATCH", "/api/users/" + id, "{\"active\":false}").statusCode());
        assertRefused(401, "unauthenticated", call("GET", "/api/spots", null, token));
        assertRefused(401, "unauthenticated", call("GET", "/api/auth/me", null, token));
        assertRefused(403, "account_disabled", call("POST", "/api/auth/login",
            "{\"email\":\"conducteur@exemple.tn\",\"password\":\"conducteur123\"}", null));
    }

    @Test
    void unOperateurNePeutPasSeRetirerSesDroits() throws Exception {
        String token = login("operateur@exemple.tn", "operateur123");
        String path = "/api/users/" + userId("operateur@exemple.tn");
        assertRefused(409, "action_not_allowed", call("PATCH", path, "{\"active\":false}", token));
        assertRefused(409, "action_not_allowed", call("PATCH", path, "{\"role\":\"DRIVER\"}", token));
        assertEquals("Amira", read(call("PATCH", path, "{\"name\":\"Amira\"}", token), "r.name"));
    }

    @Test
    void emailEtMotDePasseNeSontPasModifiables() throws Exception {
        String path = "/api/users/" + userId("conducteur@exemple.tn");
        assertRefused(400, "invalid_request", operator("PATCH", path, "{\"name\":\"X\",\"email\":\"x@exemple.tn\"}"));
        assertRefused(400, "invalid_request", operator("PATCH", path, "{\"password\":\"nouveaumdp8\"}"));
        assertRefused(400, "invalid_request", operator("PATCH", path, "{\"active\":\"non\"}"));
        login("conducteur@exemple.tn", "conducteur123"); // rien n'a changé
    }

    @Test
    void autorisationExpireeOuPassee() throws Exception {
        String id = userId("operateur@exemple.tn"); // permis aussi pour un opérateur
        String path = "/api/users/" + id + "/permissions";
        assertRefused(400, "invalid_request", operator("POST", path, "{\"type\":\"accessible\",\"end\":\"2026-01-01\"}"));
        assertRefused(400, "invalid_request", operator("POST", path, "{\"type\":\"accessible\",\"end\":5}"));
        server.auth.userById(id).permissions.add(new Auth.Permission("perm_old", "accessible", "2025-01-01", "2025-06-30"));
        assertEquals(201, operator("POST", path, "{\"type\":\"accessible\"}").statusCode());
        assertRefused(409, "permission_already_exists", operator("POST", path, "{\"type\":\"accessible\"}"));
        assertEquals(201, operator("POST", path, "{\"type\":\"electric\"}").statusCode()); // autre type
    }

    @Test
    void autorisations() throws Exception {
        String path = "/api/users/" + userId("conducteur@exemple.tn") + "/permissions";
        var r = operator("POST", path, "{\"type\":\"accessible\",\"end\":null}");
        assertEquals(201, r.statusCode(), r.body());
        assertEquals("accessible null", read(r, "r.type + ' ' + r.end"));
        assertRefused(409, "permission_already_exists", operator("POST", path, "{\"type\":\"accessible\",\"end\":\"2099-06-30\"}"));
        assertRefused(400, "invalid_request", operator("POST", path, "{\"type\":\"electric\",\"end\":\"30/06/2099\"}"));

        String driver = login("conducteur@exemple.tn", "conducteur123");
        assertEquals("accessible", read(call("GET", "/api/auth/me", null, driver), "r.permissions[0].type"));

        String permission = path + "/" + read(r, "r.id");
        assertEquals(204, operator("DELETE", permission, null).statusCode());
        assertRefused(404, "not_found", operator("DELETE", permission, null));
        assertRefused(404, "not_found", operator("POST", "/api/users/u_inconnu/permissions", "{\"type\":\"electric\"}"));
    }

    // ---------- Coquille du back office ----------

    /** Un seul fichier absent de SHELL et cache.addAll échoue : le service worker ne s'installe plus. */
    @Test
    void tousLesFichiersDuServiceWorkerExistent() throws Exception {
        String sw = Files.readString(Path.of("..", "back-office", "service-worker.js"));
        Matcher files = Pattern.compile("^ {2}'(/[^']*)',$", Pattern.MULTILINE).matcher(sw);
        int count = 0;
        while (files.find()) {
            assertEquals(200, call("GET", files.group(1), null, null).statusCode(), files.group(1));
            count += 1;
        }
        assertTrue(count > 20, "liste SHELL non lue");
        assertTrue(sw.contains("'/admin/config.html'") && sw.contains("'/admin/users.html'"));
    }
}
