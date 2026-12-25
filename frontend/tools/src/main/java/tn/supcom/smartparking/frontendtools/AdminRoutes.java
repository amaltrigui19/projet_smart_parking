package tn.supcom.smartparking.frontendtools;

import org.graalvm.polyglot.Value;

import java.io.IOException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Routes d'exploitation de la fausse API : configuration (contrat §2.10, sauf les polygones) et comptes
 * (§2.11), plus GET /api/parking (§2.6). Tout est en mémoire : un redémarrage remet les valeurs de départ.
 *
 * Les commentaires « PROVISOIRE » signalent les comportements que le contrat ne précise pas : choisis ici pour
 * avancer, à valider avec le serveur (Amal) avant de les considérer comme définitifs.
 *
 * Json.LOCK et le verrou des comptes (auth) ne sont jamais tenus en même temps : pas de blocage mutuel.
 */
final class AdminRoutes {

    private static final List<String> SPOT_TYPES = List.of("standard", "accessible", "electric");
    private static final List<String> PERMISSION_TYPES = List.of("accessible", "electric");
    private static final List<String> ROLES = List.of("DRIVER", "OPERATOR");

    private final FakeServer server;
    private final Auth auth;
    private final Parking parking;

    private String layout = initialLayout(); // protégé par Json.LOCK
    private final Map<String, Number> settings = new LinkedHashMap<>(); // protégé par lui-même

    AdminRoutes(FakeServer server, Auth auth, Parking parking) {
        this.server = server;
        this.auth = auth;
        this.parking = parking;
        settings.put("hourly_rate", 1.5);
        settings.put("lock_min", 3);
        settings.put("arrival_confirmation_s", 60);
        settings.put("reservation_timeout_min", 15);
        settings.put("end_warning_min", 10);
        settings.put("pi_offline_min", 3);
    }

    /** true si la route est traitée ici (une réponse a été envoyée). */
    boolean handle(HttpConnection conn) throws IOException {
        String[] p = conn.path.split("/"); // "/api/users/u_1" -> "", "api", "users", "u_1"
        String route = conn.method + " " + conn.path;
        if (route.equals("GET /api/parking")) {
            if (auth.tokenRole(conn.bearerToken()) == null) {
                conn.sendError(401, "unauthenticated", "JWT absent, invalide ou expiré : reconnectez-vous.");
            } else {
                getLayout(conn);
            }
            return true;
        }
        boolean spot = p.length == 5 && conn.path.startsWith("/api/config/spots/") && conn.method.equals("PATCH");
        boolean users = p.length >= 3 && p[1].equals("api") && p[2].equals("users");
        boolean config = List.of("GET /api/config/layout", "PUT /api/config/layout",
            "GET /api/config/settings", "PATCH /api/config/settings").contains(route);
        if (!spot && !users && !config) return false;
        if (!server.requireRole(conn, "OPERATOR")) return true;

        if (spot) {
            patchSpot(conn, p[4]);
        } else if (config) {
            switch (route) {
                case "GET /api/config/layout" -> getLayout(conn);
                case "PUT /api/config/layout" -> putLayout(conn);
                case "GET /api/config/settings" -> conn.sendJson(200, settingsJson());
                default -> patchSettings(conn);
            }
        } else {
            users(conn, p);
        }
        return true;
    }

    // ---------- Plan (contrat §4.3) ----------

    private void getLayout(HttpConnection conn) throws IOException {
        String json;
        synchronized (Json.LOCK) {
            json = layout;
        }
        conn.sendJson(200, json);
    }

    private void putLayout(HttpConnection conn) throws IOException {
        Map<String, String> types = new LinkedHashMap<>();
        String saved;
        synchronized (Json.LOCK) {
            Value data = server.parseOrNull(conn);
            if (data == null) return;
            List<String> errors;
            try {
                errors = layoutErrors(data, types);
            } catch (RuntimeException e) { // champ absent ou du mauvais type
                errors = List.of("le plan n'a pas le format attendu");
            }
            if (!errors.isEmpty()) {
                conn.sendError(400, "invalid_config", String.join(" ; ", errors));
                return;
            }
            layout = Json.stringify(data);
            saved = layout;
        }
        types.forEach((id, type) -> parking.configureSpot(id, type, null));
        conn.sendJson(200, saved);
    }

    /** Règles du §2.10 : graphe connexe, un nœud par place, entrée E ; zones dans le plan. Tenir Json.LOCK. */
    private static List<String> layoutErrors(Value data, Map<String, String> types) {
        List<String> errors = new ArrayList<>();
        Value graph = data.getMember("graph");
        Map<String, Set<String>> neighbours = new HashMap<>();
        for (Value node : items(graph.getMember("nodes"))) {
            neighbours.put(node.getMember("id").asString(), new HashSet<>());
        }
        for (Value edge : items(graph.getMember("edges"))) {
            String from = edge.getMember("from").asString();
            String to = edge.getMember("to").asString();
            if (!neighbours.containsKey(from) || !neighbours.containsKey(to)) {
                errors.add("arête " + from + " – " + to + " : nœud inconnu");
                continue;
            }
            neighbours.get(from).add(to);
            neighbours.get(to).add(from);
        }
        if (!neighbours.containsKey("E")) {
            errors.add("le nœud E (entrée) manque");
        } else {
            Set<String> reached = new HashSet<>(Set.of("E"));
            Deque<String> todo = new ArrayDeque<>(reached);
            while (!todo.isEmpty()) {
                for (String next : neighbours.get(todo.pop())) {
                    if (reached.add(next)) todo.push(next);
                }
            }
            if (reached.size() < neighbours.size()) errors.add("le graphe n'est pas connexe");
        }
        for (Value spot : items(data.getMember("spots"))) {
            String id = spot.getMember("id").asString();
            String type = spot.getMember("type").asString();
            if (!SPOT_TYPES.contains(type)) errors.add(id + " : type inconnu");
            if (!neighbours.containsKey(spot.getMember("node").asString())) errors.add(id + " : la place n'a pas de nœud");
            types.put(id, type);
        }
        Value size = data.getMember("dimensions_cm");
        Set<String> ids = new HashSet<>(types.keySet());
        for (Value zone : items(data.getMember("forbidden_zones"))) {
            String id = zone.getMember("id").asString();
            if (!ids.add(id)) errors.add(id + " : identifiant en double");
            Value r = zone.getMember("rect_cm");
            int x = r.getArrayElement(0).asInt();
            int y = r.getArrayElement(1).asInt();
            int w = r.getArrayElement(2).asInt();
            int h = r.getArrayElement(3).asInt();
            if (x < 0 || y < 0 || w < 1 || h < 1
                || x + w > size.getArrayElement(0).asInt() || y + h > size.getArrayElement(1).asInt()) {
                errors.add(id + " : la zone sort du plan");
            }
        }
        return errors;
    }

    private static List<Value> items(Value array) {
        List<Value> out = new ArrayList<>();
        for (long i = 0; i < array.getArraySize(); i++) out.add(array.getArrayElement(i));
        return out;
    }

    /**
     * PROVISOIRE (§2.10 ne le précise pas) : valeur invalide → 400 invalid_config ; réponse 200 = la place au format
     * de GET /api/spots (id, type, state, since, max_duration_min) ; changement gardé en mémoire seulement
     * (ni places.json modifié, ni publication au Pi).
     */
    private void patchSpot(HttpConnection conn, String id) throws IOException {
        String type = null;
        Integer minutes = null;
        synchronized (Json.LOCK) {
            Value data = server.parseOrNull(conn);
            if (data == null) return;
            if (data.hasMember("type")) {
                type = FakeServer.stringField(data, "type");
                if (!SPOT_TYPES.contains(type)) {
                    conn.sendError(400, "invalid_config", "Type de place inconnu.");
                    return;
                }
            }
            if (data.hasMember("max_duration_min")) {
                Value v = data.getMember("max_duration_min");
                if (!v.fitsInInt() || v.asInt() < 1) {
                    conn.sendError(400, "invalid_config", "max_duration_min doit être un entier ≥ 1.");
                    return;
                }
                minutes = v.asInt();
            }
        }
        String spot = parking.configureSpot(id, type, minutes);
        if (spot == null) {
            conn.sendError(404, "not_found", "Place inconnue : " + id);
            return;
        }
        if (type != null) {
            synchronized (Json.LOCK) { // le plan porte aussi le type (§4.3)
                Value plan = Json.parse(layout);
                for (Value s : items(plan.getMember("spots"))) {
                    if (s.getMember("id").asString().equals(id)) s.putMember("type", type);
                }
                layout = Json.stringify(plan);
            }
        }
        conn.sendJson(200, spot);
    }

    // ---------- Réglages ----------

    /** Réglage décimal (le tarif horaire), avec une valeur de repli si le nom est inconnu. */
    double setting(String name, double fallback) {
        synchronized (settings) {
            Number value = settings.get(name);
            return value == null ? fallback : value.doubleValue();
        }
    }

    int setting(String name) {
        synchronized (settings) {
            return settings.get(name).intValue();
        }
    }

    private String settingsJson() {
        StringBuilder out = new StringBuilder("{\"currency\":\"TND\"");
        synchronized (settings) {
            settings.forEach((name, value) -> out.append(",\"").append(name).append("\":").append(value));
        }
        return out.append('}').toString();
    }

    private void patchSettings(HttpConnection conn) throws IOException {
        Map<String, Number> changes = new LinkedHashMap<>();
        synchronized (Json.LOCK) {
            Value data = server.parseOrNull(conn);
            if (data == null) return;
            for (String name : data.getMemberKeys()) {
                Value v = data.getMember(name);
                boolean rate = name.equals("hourly_rate");
                boolean valid = rate
                    ? v.isNumber() && v.asDouble() >= 0
                    : settings.containsKey(name) && v.fitsInInt() && v.asInt() >= 1;
                if (!valid) {
                    conn.sendError(400, "invalid_request", "Réglage inconnu ou hors limites : " + name);
                    return;
                }
                if (rate) changes.put(name, v.asDouble());
                else changes.put(name, v.asInt());
            }
        }
        synchronized (settings) {
            settings.putAll(changes);
        }
        conn.sendJson(200, settingsJson());
    }

    // ---------- Comptes et autorisations (contrat §2.11) ----------

    private void users(HttpConnection conn, String[] p) throws IOException {
        if (p.length == 3 && conn.method.equals("GET")) {
            listUsers(conn);
            return;
        }
        if (p.length == 3 && conn.method.equals("POST")) {
            createUser(conn);
            return;
        }
        Auth.User user = p.length > 3 ? auth.userById(p[3]) : null;
        if (user == null) {
            conn.sendError(404, "not_found", "Compte introuvable.");
        } else if (p.length == 4 && conn.method.equals("PATCH")) {
            patchUser(conn, user);
        } else if (p.length == 5 && p[4].equals("permissions") && conn.method.equals("POST")) {
            addPermission(conn, user);
        } else if (p.length == 6 && p[4].equals("permissions") && conn.method.equals("DELETE")) {
            if (user.permissions.removeIf(x -> x.id().equals(p[5]))) {
                conn.sendBytes(204, "application/json; charset=utf-8", new byte[0], Map.of());
            } else {
                conn.sendError(404, "not_found", "Autorisation introuvable.");
            }
        } else {
            conn.sendError(404, "not_found", "Route inconnue de la fausse API : " + conn.path);
        }
    }

    private void listUsers(HttpConnection conn) throws IOException {
        String role = FakeServer.queryParam(conn.query, "role");
        String active = FakeServer.queryParam(conn.query, "active");
        List<String> out = new ArrayList<>();
        for (Auth.User u : auth.users.values()) {
            if (!role.isEmpty() && !role.equals(u.role)) continue;
            if (!active.isEmpty() && !active.equals(String.valueOf(u.active))) continue;
            out.add(userJson(u));
        }
        conn.sendJson(200, "[" + String.join(",", out) + "]");
    }

    private void createUser(HttpConnection conn) throws IOException {
        String name;
        String email;
        String password;
        String role;
        synchronized (Json.LOCK) {
            Value data = server.parseOrNull(conn);
            if (data == null) return;
            name = FakeServer.stringField(data, "name").strip();
            email = FakeServer.stringField(data, "email").strip().toLowerCase(Locale.ROOT);
            password = FakeServer.stringField(data, "password");
            role = FakeServer.stringField(data, "role");
        }
        if (name.isEmpty() || !Auth.validEmail(email) || !ROLES.contains(role)
            || password.length() < 8 || password.length() > 128) {
            conn.sendError(400, "invalid_request", "Nom, email, mot de passe (8 à 128 caractères) ou rôle invalide.");
            return;
        }
        Auth.User user = null;
        synchronized (auth) {
            if (!auth.users.containsKey(email)) user = auth.createUser(name, email, password, role);
        }
        if (user == null) conn.sendError(409, "email_already_exists", "Un compte existe déjà avec cet email.");
        else conn.sendJson(201, userJson(user));
    }

    /**
     * PROVISOIRE : seuls name, role et active (false = compte désactivé) sont modifiables. Un autre champ, dont email
     * et password, → 400 invalid_request au lieu d'être ignoré. Compte désactivé : connexion → 403 account_disabled
     * (FakeServer.login), jetons en cours → 401 (Auth.tokenRole).
     */
    private void patchUser(HttpConnection conn, Auth.User user) throws IOException {
        String name = null;
        String role = null;
        Boolean active = null;
        boolean own;
        synchronized (Json.LOCK) {
            Value data = server.parseOrNull(conn);
            if (data == null) return;
            for (String field : data.getMemberKeys()) {
                if (!List.of("name", "role", "active").contains(field)) {
                    conn.sendError(400, "invalid_request", "Champ non modifiable : " + field);
                    return;
                }
            }
            if (data.hasMember("active") && !data.getMember("active").isBoolean()) {
                conn.sendError(400, "invalid_request", "active doit être un booléen.");
                return;
            }
            if (data.hasMember("name")) name = FakeServer.stringField(data, "name").strip();
            if (data.hasMember("role")) role = FakeServer.stringField(data, "role");
            if (data.hasMember("active")) active = data.getMember("active").asBoolean();
            Map<String, Object> token = auth.readToken(conn.bearerToken());
            own = token != null && user.id.equals(token.get("sub"));
        }
        if ((name != null && name.isEmpty()) || (role != null && !ROLES.contains(role))) {
            conn.sendError(400, "invalid_request", "Nom ou rôle invalide.");
            return;
        }
        if (own && (Boolean.FALSE.equals(active) || (role != null && !role.equals(user.role)))) {
            conn.sendError(409, "action_not_allowed",
                "Vous ne pouvez ni désactiver votre propre compte, ni changer votre propre rôle.");
            return;
        }
        if (name != null) user.name = name;
        if (role != null) user.role = role;
        if (active != null) user.active = active;
        conn.sendJson(200, userJson(user));
    }

    /**
     * PROVISOIRE : fin déjà passée → 400 invalid_request (le dernier jour est inclus) ; 409 seulement s'il existe une
     * autorisation non expirée du même type pour ce compte ; permis aussi pour un compte OPERATOR.
     */
    private void addPermission(HttpConnection conn, Auth.User user) throws IOException {
        String type;
        String end;
        synchronized (Json.LOCK) {
            Value data = server.parseOrNull(conn);
            if (data == null) return;
            type = FakeServer.stringField(data, "type");
            Value last = data.getMember("end"); // absent ou null : sans fin
            end = last == null || last.isNull() ? null : last.isString() ? last.asString() : "";
        }
        String today = LocalDate.now(ZoneOffset.UTC).toString();
        if (!PERMISSION_TYPES.contains(type) || (end != null && !isDate(end))) {
            conn.sendError(400, "invalid_request", "Type ou date de fin invalide (AAAA-MM-JJ).");
            return;
        }
        if (end != null && end.compareTo(today) < 0) {
            conn.sendError(400, "invalid_request", "La date de fin est déjà passée.");
            return;
        }
        Auth.Permission permission = null;
        synchronized (auth) {
            boolean exists = user.permissions.stream()
                .anyMatch(x -> x.type().equals(type) && (x.end() == null || x.end().compareTo(today) >= 0));
            if (!exists) {
                permission = new Auth.Permission("perm_" + Auth.randomHex(4), type, today, end);
                user.permissions.add(permission);
            }
        }
        if (permission == null) conn.sendError(409, "permission_already_exists", "Ce compte a déjà cette autorisation.");
        else conn.sendJson(201, permissionJson(permission));
    }

    private static boolean isDate(String text) {
        try {
            return LocalDate.parse(text) != null;
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    private static String userJson(Auth.User u) {
        return "{\"id\":" + Json.quote(u.id) + ",\"name\":" + Json.quote(u.name) + ",\"email\":" + Json.quote(u.email)
            + ",\"role\":" + Json.quote(u.role) + ",\"active\":" + u.active
            + ",\"created_at\":" + Json.quote(u.createdAt) + ",\"permissions\":" + permissionsJson(u) + "}";
    }

    static String permissionsJson(Auth.User u) {
        return "[" + String.join(",", u.permissions.stream().map(AdminRoutes::permissionJson).toList()) + "]";
    }

    private static String permissionJson(Auth.Permission p) {
        return "{\"id\":" + Json.quote(p.id()) + ",\"type\":" + Json.quote(p.type())
            + ",\"start\":" + Json.quote(p.start())
            + ",\"end\":" + (p.end() == null ? "null" : Json.quote(p.end())) + "}";
    }

    /** Plan validé de la maquette (contrat §4.1 à §4.3) : 45 × 30 cm, 8 places, une zone interdite. */
    private static String initialLayout() {
        List<String> spots = new ArrayList<>();
        List<String> nodes = new ArrayList<>(List.of(node("E", "entrance", 0, 15), node("S", "exit", 45, 15)));
        List<String> edges = new ArrayList<>(List.of(edge("E", "I1", 13), edge("I4", "S", 14)));
        for (int i = 1; i <= 4; i++) {
            int center = 7 + 6 * i;
            nodes.add(node("I" + i, "intersection", center, 15));
            if (i < 4) edges.add(edge("I" + i, "I" + (i + 1), 6));
        }
        for (String row : List.of("A", "B")) {
            for (int i = 1; i <= 4; i++) {
                String id = row + i;
                String type = id.equals("A1") ? "accessible" : id.equals("B4") ? "electric" : "standard";
                int top = row.equals("A") ? 0 : 20;
                spots.add("{\"id\":\"" + id + "\",\"type\":\"" + type + "\",\"rect_cm\":["
                    + (4 + 6 * i) + "," + top + ",6,10],\"node\":\"" + id + "\"}");
                nodes.add(node(id, "spot", 7 + 6 * i, top + 5));
                edges.add(edge("I" + i, id, 10));
            }
        }
        return "{\"parking\":\"P1\",\"name\":\"Maquette SUP'COM\",\"dimensions_cm\":[45,30],\"spots\":["
            + String.join(",", spots) + "],\"forbidden_zones\":[{\"id\":\"allee1\",\"rect_cm\":[37,10,8,10]}],"
            + "\"graph\":{\"nodes\":[" + String.join(",", nodes) + "],\"edges\":[" + String.join(",", edges) + "]}}";
    }

    private static String node(String id, String type, int x, int y) {
        return "{\"id\":\"" + id + "\",\"type\":\"" + type + "\",\"x\":" + x + ",\"y\":" + y + "}";
    }

    private static String edge(String from, String to, int length) {
        return "{\"from\":\"" + from + "\",\"to\":\"" + to + "\",\"length_cm\":" + length + "}";
    }
}
