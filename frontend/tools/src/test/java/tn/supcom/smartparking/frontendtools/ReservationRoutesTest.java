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
import java.time.Clock;
import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Réservations de la fausse API (contrat §2.8) et fichiers de la coquille du front office. */
class ReservationRoutesTest {

    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    @TempDir
    Path tempDir;
    private FakeServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = new FakeServer(Path.of("..").toAbsolutePath().normalize(), tempDir.resolve("polygons.json"), 1L);
        server.start(0);
        for (String id : FakeServer.PLAN_IDS) server.parking.setState(id, "free");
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

    private static String read(HttpResponse<String> response, String expr) {
        synchronized (Json.LOCK) {
            return Json.CTX.eval("js", "(r) => String(" + expr + ")").execute(Json.parse(response.body())).asString();
        }
    }

    private static void assertRefused(int status, String error, HttpResponse<String> response) {
        assertEquals(status, response.statusCode(), response.body());
        assertEquals(error, read(response, "r.error"));
    }

    private HttpResponse<String> book(String spot, String token) throws Exception {
        return call("POST", "/api/reservations", "{\"spot\":\"" + spot + "\"}", token);
    }

    private String secondDriver() throws Exception {
        server.auth.createUser("Deux", "deux@exemple.tn", "motdepasse8", "DRIVER");
        return read(call("POST", "/api/auth/login",
            "{\"email\":\"deux@exemple.tn\",\"password\":\"motdepasse8\"}", null), "r.access_token");
    }

    @Test
    void reserverBloqueLaPlacePuisAnnulerLaLibere() throws Exception {
        var created = book("A2", "driver");
        assertEquals(201, created.statusCode(), created.body());
        assertEquals("A2 active 15 null", read(created,
            "[r.spot, r.state, (Date.parse(r.expires_at) - Date.parse(r.created_at)) / 60000, String(r.amount)].join(' ')"));
        assertEquals("reserved", server.parking.spotState("A2"));

        String id = read(created, "r.id");
        assertEquals("1 A2", read(call("GET", "/api/reservations", null, "driver"), "r.length + ' ' + r[0].spot"));
        var cancelled = call("DELETE", "/api/reservations/" + id, null, "driver");
        assertEquals("cancelled", read(cancelled, "r.state"), cancelled.body());
        assertEquals("free", server.parking.spotState("A2"));
        assertRefused(409, "cancellation_not_allowed", call("DELETE", "/api/reservations/" + id, null, "driver"));
    }

    @Test
    void refus() throws Exception {
        assertRefused(401, "unauthenticated", call("GET", "/api/reservations", null, null));
        assertRefused(403, "forbidden", book("A2", "operator"));
        assertRefused(400, "invalid_request", call("POST", "/api/reservations", "{}", "driver"));
        assertRefused(404, "not_found", book("Z9", "driver"));
        assertRefused(403, "permission_required", book("A1", "driver"));
        server.parking.setState("A3", "occupied");
        assertRefused(409, "spot_unavailable", book("A3", "driver"));
        assertEquals(201, book("A2", "driver").statusCode());
        assertRefused(409, "reservation_already_active", book("A4", "driver"));
        assertRefused(409, "spot_unavailable", book("A2", secondDriver()));
    }

    @Test
    void placeSpecialeAvecAutorisation() throws Exception {
        server.auth.users.get("conducteur@exemple.tn").permissions
            .add(new Auth.Permission("perm_1", "accessible", "2026-01-01", null));
        assertEquals(201, book("A1", "driver").statusCode());
    }

    @Test
    void chacunNeVoitQueSesReservations() throws Exception {
        String id = read(book("A2", "driver"), "r.id");
        String other = secondDriver();
        assertEquals("0", read(call("GET", "/api/reservations", null, other), "r.length"));
        assertRefused(404, "not_found", call("GET", "/api/reservations/" + id, null, other));
        assertRefused(404, "not_found", call("DELETE", "/api/reservations/" + id, null, other));
        assertEquals("1", read(call("GET", "/api/reservations", null, "operator"), "r.length"));
    }

    @Test
    void sansArriveeLaReservationExpire() throws Exception {
        assertEquals(201, book("A2", "driver").statusCode());
        server.reservations.clock = Clock.offset(Clock.systemUTC(), Duration.ofMinutes(16));
        assertEquals("expired", read(call("GET", "/api/reservations", null, "driver"), "r[0].state"));
        assertEquals("free", server.parking.spotState("A2"));
        assertEquals(201, book("A2", "driver").statusCode());
    }

    @Test
    void arriveePuisDepart() throws Exception {
        String id = read(book("A2", "driver"), "r.id");
        server.parking.setState("A2", "occupied");
        assertEquals("in_progress", read(call("GET", "/api/reservations/" + id, null, "driver"), "r.state"));
        assertRefused(409, "cancellation_not_allowed", call("DELETE", "/api/reservations/" + id, null, "driver"));
        server.parking.setState("A2", "free");
        assertEquals("completed true", read(call("GET", "/api/reservations/" + id, null, "driver"),
            "r.state + ' ' + (r.end !== null)"));
    }

    @Test
    void payerUnStationnementTermine() throws Exception {
        String id = read(book("A2", "driver"), "r.id");
        server.parking.setState("A2", "occupied");          // arrivée
        call("GET", "/api/reservations/" + id, null, "driver");
        server.reservations.clock = Clock.offset(Clock.systemUTC(), Duration.ofMinutes(79));
        server.parking.setState("A2", "free");              // départ
        assertEquals("completed", read(call("GET", "/api/reservations/" + id, null, "driver"), "r.state"));

        var paid = call("POST", "/api/reservations/" + id + "/payment", "{\"method\":\"simulated\"}", "driver");
        assertEquals(200, paid.statusCode(), paid.body());
        // Tarif de 1,5 TND/h, 79 min = 6 quarts d'heure => 2,25 TND (contrat §2.8).
        assertEquals("paid 2.25 TND simulated", read(paid,
            "[r.state, r.amount, r.currency, r.payment.method].join(' ')"));
        assertTrue(read(paid, "r.payment.receipt").startsWith("RECU-"), paid.body());
        assertRefused(409, "already_paid", call("POST", "/api/reservations/" + id + "/payment", "{}", "driver"));
    }

    @Test
    void payerAvantLeDepartArreteLeCompteur() throws Exception {
        String id = read(book("A2", "driver"), "r.id");
        server.parking.setState("A2", "occupied");
        call("GET", "/api/reservations/" + id, null, "driver");
        var paid = call("POST", "/api/reservations/" + id + "/payment", "{}", "driver");
        assertEquals("paid true", read(paid, "r.state + ' ' + (r.end !== null)"), paid.body());
    }

    @Test
    void refusDePaiement() throws Exception {
        String id = read(book("A2", "driver"), "r.id");
        // Voiture pas encore arrivée : rien à payer.
        assertRefused(409, "payment_not_allowed", call("POST", "/api/reservations/" + id + "/payment", "{}", "driver"));
        assertRefused(404, "not_found", call("POST", "/api/reservations/r_inconnu/payment", "{}", "driver"));
        assertRefused(404, "not_found", call("POST", "/api/reservations/" + id + "/payment", "{}", secondDriver()));
        assertRefused(403, "forbidden", call("POST", "/api/reservations/" + id + "/payment", "{}", "operator"));
    }

    @Test
    void chaqueFichierDeLaCoquilleDuFrontOfficeExiste() throws IOException {
        Path frontend = Path.of("..");
        String worker = Files.readString(frontend.resolve("front-office/service-worker.js"));
        String shell = worker.substring(worker.indexOf("const SHELL"), worker.indexOf("];"));
        Matcher entry = Pattern.compile("'(/[^']*)'").matcher(shell);
        int count = 0;
        while (entry.find()) {
            String url = entry.group(1);
            Path file = url.startsWith("/shared/") ? frontend.resolve(url.substring(1))
                : frontend.resolve("front-office").resolve(url.equals("/") ? "index.html" : url.substring(1));
            assertTrue(Files.isRegularFile(file), url);
            count += 1;
        }
        assertTrue(count > 20, "coquille lue : " + count);
    }
}
