package tn.supcom.smartparking.frontendtools;

import org.graalvm.polyglot.Value;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Réservations de la fausse API (contrat §2.8) : créer, lister, consulter, annuler, payer (simulé).
 * Tout est en mémoire. Les changements d'état (arrivée, départ, expiration) sont appliqués par {@link #sync()}
 * à partir de l'état des places.
 *
 * Json.LOCK et le verrou de cet objet ne sont jamais pris dans l'ordre « Json.LOCK puis this ».
 */
final class ReservationRoutes {

    private static final String ROUTE = "/api/reservations";
    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 100;
    private static final int MINUTES_PER_QUARTER = 15;
    private static final String CURRENCY = "TND";

    private static final class Reservation {
        final String id;
        final String userId;
        final String spot;
        final Instant createdAt;
        final Instant expiresAt;
        String state = "active";
        Instant start;
        Instant end;
        Double amount;          // null tant que la réservation n'est pas payée
        Instant paidAt;
        String receipt;

        Reservation(String id, String userId, String spot, Instant createdAt, Instant expiresAt) {
            this.id = id;
            this.userId = userId;
            this.spot = spot;
            this.createdAt = createdAt;
            this.expiresAt = expiresAt;
        }

        boolean open() {
            return state.equals("active") || state.equals("in_progress");
        }
    }

    private final FakeServer server;
    private final Auth auth;
    private final Parking parking;
    private final AdminRoutes admin;
    private final List<Reservation> all = new ArrayList<>(); // de la plus ancienne à la plus récente
    Clock clock = Clock.systemUTC(); // remplacée par les tests (expiration)

    ReservationRoutes(FakeServer server, Auth auth, Parking parking, AdminRoutes admin) {
        this.server = server;
        this.auth = auth;
        this.parking = parking;
        this.admin = admin;
    }

    /** true si la route est traitée ici (une réponse a été envoyée). */
    boolean handle(HttpConnection conn) throws IOException {
        if (!conn.path.equals(ROUTE) && !conn.path.startsWith(ROUTE + "/")) return false;
        String role = auth.tokenRole(conn.bearerToken());
        if (role == null) {
            conn.sendError(401, "unauthenticated", "JWT absent, invalide ou expiré : reconnectez-vous.");
            return true;
        }
        String id = conn.path.length() > ROUTE.length() ? conn.path.substring(ROUTE.length() + 1) : null;
        boolean payment = id != null && id.endsWith("/payment");
        if (payment) id = id.substring(0, id.length() - "/payment".length());
        boolean write = conn.method.equals("POST") || conn.method.equals("DELETE");
        if (write && !role.equals("DRIVER")) {
            conn.sendError(403, "forbidden", "Seul un conducteur peut réserver ou annuler.");
            return true;
        }
        Auth.User user = caller(conn);
        sync();
        if (conn.method.equals("GET") && id == null) list(conn, role, user);
        else if (conn.method.equals("GET")) get(conn, role, user, id);
        else if (conn.method.equals("POST") && payment) pay(conn, user, id);
        else if (conn.method.equals("POST") && id == null) create(conn, user);
        else if (conn.method.equals("DELETE") && id != null) cancel(conn, user, id);
        else conn.sendError(404, "not_found", "Route inconnue de la fausse API : " + conn.path);
        return true;
    }

    /** Le compte du jeton ; le jeton de test « driver » est celui du conducteur de test. */
    private Auth.User caller(HttpConnection conn) {
        Map<String, Object> payload;
        synchronized (Json.LOCK) {
            payload = auth.readToken(conn.bearerToken());
        }
        if (payload != null) return auth.userById((String) payload.get("sub"));
        return "driver".equalsIgnoreCase(conn.bearerToken()) ? auth.users.get("conducteur@exemple.tn") : null;
    }

    /** Arrivée (occupied), départ (free) et expiration des réservations ouvertes. */
    synchronized void sync() {
        Instant now = now();
        for (Reservation r : all) {
            if (!r.open()) continue;
            String state = parking.spotState(r.spot);
            if (r.state.equals("active") && "occupied".equals(state)) {
                r.state = "in_progress";
                r.start = now;
            } else if (r.state.equals("in_progress") && !"occupied".equals(state)) {
                r.state = "completed";
                r.end = now;
                parking.unhold(r.spot);
            } else if (r.state.equals("active") && !now.isBefore(r.expiresAt)) {
                release(r, "expired");
            }
        }
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.SECONDS);
    }

    private void release(Reservation r, String state) {
        r.state = state;
        parking.unhold(r.spot);
        if ("reserved".equals(parking.spotState(r.spot))) parking.setState(r.spot, "free");
    }

    private void create(HttpConnection conn, Auth.User user) throws IOException {
        String spot;
        synchronized (Json.LOCK) {
            Value data = server.parseOrNull(conn);
            if (data == null) return;
            spot = FakeServer.stringField(data, "spot");
        }
        if (spot.isEmpty()) {
            conn.sendError(400, "invalid_request", "Le champ spot est obligatoire.");
            return;
        }
        String type = parking.spotType(spot);
        if (type == null) {
            conn.sendError(404, "not_found", "Place inconnue : " + spot);
            return;
        }
        if (user == null) {
            conn.sendError(401, "unauthenticated", "Compte introuvable : reconnectez-vous.");
            return;
        }
        if (!type.equals("standard") && !permitted(user, type)) {
            conn.sendError(403, "permission_required", "Cette place demande une autorisation "
                + (type.equals("accessible") ? "PMR" : "véhicule électrique") + ".");
            return;
        }
        String json = null;
        String error = null;
        String message = null;
        synchronized (this) { // vérification et blocage de la place d'un seul tenant
            if (all.stream().anyMatch(r -> r.open() && r.userId.equals(user.id))) {
                error = "reservation_already_active";
                message = "Vous avez déjà une réservation en cours.";
            } else if (!"free".equals(parking.spotState(spot))) {
                error = "spot_unavailable";
                message = "La place " + spot + " n'est plus libre.";
            } else {
                Instant now = now();
                Reservation r = new Reservation("r_" + Auth.randomHex(4), user.id, spot, now,
                    now.plus(Duration.ofMinutes(admin.setting("reservation_timeout_min"))));
                all.add(r);
                parking.hold(spot);
                parking.setState(spot, "reserved");
                json = json(r);
            }
        }
        if (json == null) conn.sendError(409, error, message);
        else conn.sendJson(201, json);
    }

    private static boolean permitted(Auth.User user, String type) {
        String today = LocalDate.now(ZoneOffset.UTC).toString();
        return user.permissions.stream().anyMatch(p -> p.type().equals(type)
            && p.start().compareTo(today) <= 0 && (p.end() == null || p.end().compareTo(today) >= 0));
    }

    private void list(HttpConnection conn, String role, Auth.User user) throws IOException {
        String state = FakeServer.queryParam(conn.query, "state");
        String wanted = FakeServer.queryParam(conn.query, "user");
        String limitText = FakeServer.queryParam(conn.query, "limit");
        int limit = DEFAULT_LIMIT;
        if (!limitText.isEmpty()) {
            if (!limitText.matches("\\d{1,4}") || Integer.parseInt(limitText) < 1) {
                conn.sendError(400, "invalid_request", "limit doit être un entier entre 1 et " + MAX_LIMIT + ".");
                return;
            }
            limit = Math.min(Integer.parseInt(limitText), MAX_LIMIT);
        }
        boolean operator = role.equals("OPERATOR");
        List<String> out = new ArrayList<>();
        synchronized (this) {
            for (Reservation r : all.reversed()) {
                if (out.size() >= limit) break;
                if (!operator && (user == null || !r.userId.equals(user.id))) continue;
                if (operator && !wanted.isEmpty() && !r.userId.equals(wanted)) continue;
                if (!state.isEmpty() && !r.state.equals(state)) continue;
                out.add(json(r));
            }
        }
        conn.sendJson(200, "[" + String.join(",", out) + "]");
    }

    /** La réservation demandée, si elle existe et que l'appelant a le droit de la voir ; sinon null. */
    private synchronized Reservation visible(String role, Auth.User user, String id) {
        return all.stream()
            .filter(r -> r.id.equals(id))
            .filter(r -> role.equals("OPERATOR") || (user != null && r.userId.equals(user.id)))
            .findFirst().orElse(null);
    }

    private void get(HttpConnection conn, String role, Auth.User user, String id) throws IOException {
        Reservation r = visible(role, user, id);
        if (r == null) conn.sendError(404, "not_found", "Réservation introuvable.");
        else conn.sendJson(200, json(r));
    }

    private void cancel(HttpConnection conn, Auth.User user, String id) throws IOException {
        Reservation r = visible("DRIVER", user, id);
        if (r == null) {
            conn.sendError(404, "not_found", "Réservation introuvable.");
            return;
        }
        String json = null;
        synchronized (this) {
            if (r.state.equals("active")) {
                release(r, "cancelled");
                json = json(r);
            }
        }
        if (json == null) {
            conn.sendError(409, "cancellation_not_allowed", "Cette réservation ne peut plus être annulée.");
        } else {
            conn.sendJson(200, json);
        }
    }

    /** POST /api/reservations/{id}/payment : paiement SIMULÉ, aucune donnée bancaire (contrat §2.8). */
    private void pay(HttpConnection conn, Auth.User user, String id) throws IOException {
        Reservation r = visible("DRIVER", user, id);
        if (r == null) {
            conn.sendError(404, "not_found", "Réservation introuvable.");
            return;
        }
        String json = null;
        String error = null;
        String message = null;
        synchronized (this) {
            if (r.state.equals("paid")) {
                error = "already_paid";
                message = "Cette réservation est déjà payée.";
            } else if (!r.state.equals("in_progress") && !r.state.equals("completed")) {
                error = "payment_not_allowed";
                message = "Cette réservation ne peut pas être payée.";
            } else {
                Instant now = now();
                if (r.state.equals("in_progress")) {
                    r.end = now;                      // paiement avant le départ : durée jusqu'au paiement
                    release(r, "completed");
                }
                r.amount = amountFor(r, now);
                r.paidAt = now;
                r.receipt = "RECU-" + now.atZone(ZoneOffset.UTC).getYear() + "-" + Auth.randomHex(3).toUpperCase();
                r.state = "paid";
                json = json(r);
            }
        }
        if (json == null) conn.sendError(409, error, message);
        else conn.sendJson(200, json);
    }

    /** Tarif horaire × durée arrondie au quart d'heure supérieur, un quart d'heure au minimum. */
    private double amountFor(Reservation r, Instant now) {
        Instant start = r.start == null ? r.createdAt : r.start;
        Instant end = r.end == null ? now : r.end;
        long minutes = Math.max(0, Duration.between(start, end).toMinutes());
        long quarters = Math.max(1, (minutes + MINUTES_PER_QUARTER - 1) / MINUTES_PER_QUARTER);
        double rate = admin.setting("hourly_rate", 1.5);
        return Math.round(quarters * (rate / 4) * 100) / 100.0;
    }

    private static String json(Reservation r) {
        return "{\"id\":" + Json.quote(r.id) + ",\"spot\":" + Json.quote(r.spot) + ",\"state\":" + Json.quote(r.state)
            + ",\"created_at\":" + instant(r.createdAt) + ",\"expires_at\":" + instant(r.expiresAt)
            + ",\"start\":" + instant(r.start) + ",\"end\":" + instant(r.end)
            + ",\"amount\":" + (r.amount == null ? "null" : r.amount)
            + ",\"currency\":" + Json.quote(CURRENCY)
            + ",\"payment\":" + payment(r) + "}";
    }

    private static String payment(Reservation r) {
        if (r.receipt == null) return "null";
        return "{\"method\":\"simulated\",\"paid_at\":" + instant(r.paidAt)
            + ",\"receipt\":" + Json.quote(r.receipt) + "}";
    }

    private static String instant(Instant i) {
        return i == null ? "null" : Json.quote(i.toString());
    }
}
