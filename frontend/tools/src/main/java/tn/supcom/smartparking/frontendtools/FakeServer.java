package tn.supcom.smartparking.frontendtools;

import org.graalvm.polyglot.Value;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Faux serveur pour tester les deux frontends sans le vrai serveur : reprend fake_api.py
 * (fichiers des deux applications, connexion, polygones) ET fake_realtime.py (GET /api/spots,
 * WebSocket /api/ws/spots), que fake_realtime.py reprenait déjà entièrement en Python — un seul
 * outil, comme c'est déjà le cas en pratique (seul fake_realtime.py est documenté/utilisé).
 *
 * Jamais à déployer. Bibliothèque standard du JDK uniquement (GraalVM JS mis à part, déjà une
 * dépendance du module pour tester les fichiers JS du frontend) : pas de framework HTTP, un
 * HttpConnection écrit à la main pour garder l'accès au socket brut, nécessaire pour le WebSocket.
 */
final class FakeServer {

    static final List<String> PLAN_IDS = List.of("A1", "A2", "A3", "A4", "B1", "B2", "B3", "B4");
    private static final String POLYGONS_ROUTE = "/api/config/polygons";
    private static final long MAX_BODY = 1_000_000;

    private record StaticRoot(String prefix, Path dir) {
    }

    private final Path frontendDir;
    private final Path polygonsFile;
    final Auth auth = new Auth();
    final Parking parking;
    private final AdminRoutes admin;
    final ReservationRoutes reservations;
    private final List<StaticRoot> staticRoots;

    private ServerSocket serverSocket;
    private ExecutorService pool;
    private Thread broadcastThread;
    private final AtomicBoolean broadcastRunning = new AtomicBoolean(false);

    FakeServer(Path frontendDir, Path polygonsFile, Long seed) {
        this.frontendDir = frontendDir;
        this.polygonsFile = polygonsFile;
        this.parking = new Parking(seed);
        this.admin = new AdminRoutes(this, auth, parking);
        this.reservations = new ReservationRoutes(this, auth, parking, admin);
        this.staticRoots = List.of(
            new StaticRoot("/admin", frontendDir.resolve("back-office")),
            new StaticRoot("/shared", frontendDir.resolve("shared")),
            new StaticRoot("", frontendDir.resolve("front-office")));
    }

    // ---------- Démarrage / arrêt ----------

    void start(int port) throws IOException {
        serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress("127.0.0.1", port));
        pool = Executors.newVirtualThreadPerTaskExecutor();
        Thread.ofVirtual().start(this::acceptLoop);
    }

    int port() {
        return serverSocket.getLocalPort();
    }

    private void acceptLoop() {
        while (!serverSocket.isClosed()) {
            Socket socket;
            try {
                socket = serverSocket.accept();
            } catch (IOException e) {
                break; // fermé par stop()
            }
            pool.submit(() -> handle(socket));
        }
    }

    /** Thread qui change une place toutes les `intervalSeconds` secondes et prévient les clients. */
    void startBroadcast(double intervalSeconds, java.util.function.Consumer<String> log) {
        broadcastRunning.set(true);
        broadcastThread = Thread.ofVirtual().start(() -> {
            int ticks = 0;
            while (broadcastRunning.get()) {
                try {
                    Thread.sleep((long) (intervalSeconds * 1000));
                } catch (InterruptedException e) {
                    break;
                }
                if (!broadcastRunning.get()) break;
                ticks += 1;
                reservations.sync();
                String message = parking.randomChange();
                if (message != null) {
                    parking.broadcast(message, false);
                    log.accept(message + " (" + parking.clientCount() + " client(s))");
                }
                if (ticks % 5 == 0) {
                    parking.broadcast(parking.piStatusJson(), true);
                }
                if (Math.random() < 0.15) {
                    String anomaly = parking.randomEventJson();
                    parking.broadcast(anomaly, true);
                    log.accept("anomalie : " + anomaly);
                }
            }
        });
    }

    void stop() throws IOException {
        broadcastRunning.set(false);
        if (broadcastThread != null) broadcastThread.interrupt();
        if (serverSocket != null) serverSocket.close();
        if (pool != null) pool.shutdownNow();
    }

    // ---------- Routage ----------

    private void handle(Socket socket) {
        try (HttpConnection conn = new HttpConnection(socket)) {
            if (!conn.readRequest()) return;
            dispatch(conn);
        } catch (IOException ignored) {
            // client parti brutalement : rien à faire, outil de dev local
        }
    }

    private void dispatch(HttpConnection conn) throws IOException {
        String path = conn.path;
        if (admin.handle(conn)) return; // configuration et comptes (§2.10, §2.11)
        if (reservations.handle(conn)) return; // réservations (§2.8)
        switch (conn.method) {
            case "GET" -> {
                if (!path.startsWith("/api/")) {
                    serveStatic(conn);
                } else if (path.equals("/api/auth/me")) {
                    me(conn);
                } else if (path.equals("/api/spots")) {
                    spots(conn);
                } else if (path.equals("/api/ws/spots")) {
                    websocket(conn);
                } else if (path.equals(POLYGONS_ROUTE)) {
                    getPolygons(conn);
                } else {
                    conn.sendError(404, "not_found", "Route inconnue de la fausse API : " + path);
                }
            }
            case "POST" -> {
                if (path.equals("/api/auth/register")) register(conn);
                else if (path.equals("/api/auth/login")) login(conn);
                else conn.sendError(404, "not_found", "Route inconnue de la fausse API : " + path);
            }
            case "PUT" -> {
                if (path.equals(POLYGONS_ROUTE)) putPolygons(conn);
                else conn.sendError(404, "not_found", "Route inconnue de la fausse API : " + path);
            }
            default -> conn.sendError(404, "not_found", "Méthode non gérée : " + conn.method);
        }
    }

    // ---------- Fichiers statiques : même disposition que WildFly ----------

    private void serveStatic(HttpConnection conn) throws IOException {
        String urlPath = conn.path;
        for (StaticRoot root : staticRoots) {
            boolean matches = root.prefix().isEmpty() || urlPath.equals(root.prefix())
                || urlPath.startsWith(root.prefix() + "/");
            if (!matches) continue;

            String rest = urlPath.substring(root.prefix().length());
            if (rest.isEmpty()) rest = "/";
            String cleaned = rest.replaceFirst("^/+", "");
            Path resolved = root.dir().resolve(cleaned).normalize();
            if (!resolved.startsWith(root.dir().normalize())) break; // tentative de sortir du dossier : 404 plus bas

            if (Files.isDirectory(resolved)) {
                if (!urlPath.endsWith("/")) {
                    conn.sendRedirect(urlPath + "/");
                    return;
                }
                resolved = resolved.resolve("index.html");
            }
            if (Files.isRegularFile(resolved) && !resolved.getFileName().toString().endsWith(".py")) {
                byte[] content = Files.readAllBytes(resolved);
                conn.sendBytes(200, contentType(resolved), content, Map.of("Cache-Control", "no-cache"));
                return;
            }
            break; // la bonne racine a été trouvée mais pas le fichier : pas d'essai sur une autre racine
        }
        conn.sendError(404, "not_found", "Fichier introuvable : " + urlPath);
    }

    private static String contentType(Path file) {
        String name = file.getFileName().toString();
        if (name.endsWith(".html")) return "text/html; charset=utf-8";
        if (name.endsWith(".js") || name.endsWith(".mjs")) return "text/javascript; charset=utf-8";
        if (name.endsWith(".css")) return "text/css; charset=utf-8";
        if (name.endsWith(".json")) return "application/json; charset=utf-8";
        if (name.endsWith(".png")) return "image/png";
        if (name.endsWith(".svg")) return "image/svg+xml";
        return "application/octet-stream";
    }

    // ---------- Authentification (contrat §2.5) ----------

    boolean requireRole(HttpConnection conn, String role) throws IOException {
        String actual = auth.tokenRole(conn.bearerToken());
        if (actual == null) {
            conn.sendError(401, "unauthenticated", "JWT absent, invalide ou expiré : reconnectez-vous.");
            return false;
        }
        if (!actual.equals(role)) {
            conn.sendError(403, "forbidden", "Cette page est réservée aux opérateurs.");
            return false;
        }
        return true;
    }

    /** Comme MicroProfile JWT : un jeton invalide est refusé par 401, même sur une route publique. */
    private boolean invalidTokenPresent(HttpConnection conn) throws IOException {
        String header = conn.header("authorization");
        if (header != null && !header.isEmpty() && auth.tokenRole(conn.bearerToken()) == null) {
            conn.sendError(401, "unauthenticated", "JWT absent, invalide ou expiré : reconnectez-vous.");
            return true;
        }
        return false;
    }

    private void register(HttpConnection conn) throws IOException {
        if (invalidTokenPresent(conn)) return;
        if (conn.body.length == 0 || conn.body.length > MAX_BODY) {
            conn.sendError(400, "invalid_request", "Corps de la requête vide ou trop gros.");
            return;
        }
        String name;
        String email;
        String password;
        synchronized (Json.LOCK) {
            Value data = parseOrNull(conn);
            if (data == null) return;
            name = stringField(data, "name").strip();
            email = stringField(data, "email").strip().toLowerCase(Locale.ROOT);
            password = data.hasMember("password") && data.getMember("password").isString()
                ? data.getMember("password").asString() : null;
        }
        if (name.isEmpty()) {
            conn.sendError(400, "invalid_request", "Le nom est obligatoire.");
            return;
        }
        if (!Auth.validEmail(email)) {
            conn.sendError(400, "invalid_request", "L'adresse email n'est pas valide.");
            return;
        }
        if (password == null || password.length() < 8 || password.length() > 128) {
            conn.sendError(400, "invalid_request", "Le mot de passe doit faire entre 8 et 128 caractères.");
            return;
        }
        synchronized (auth) {
            if (auth.users.containsKey(email)) {
                conn.sendError(409, "email_already_exists", "Un compte existe déjà avec cet email.");
                return;
            }
            Auth.User u = auth.createUser(name, email, password, "DRIVER"); // toujours DRIVER : "role" ignoré
            conn.sendJson(201, "{\"id\":" + Json.quote(u.id) + ",\"name\":" + Json.quote(u.name)
                + ",\"email\":" + Json.quote(u.email) + ",\"role\":" + Json.quote(u.role) + ",\"active\":true}");
        }
    }

    private void login(HttpConnection conn) throws IOException {
        if (invalidTokenPresent(conn)) return;
        if (conn.body.length == 0 || conn.body.length > MAX_BODY) {
            conn.sendError(400, "invalid_request", "Corps de la requête vide ou trop gros.");
            return;
        }
        String email;
        String password;
        synchronized (Json.LOCK) {
            Value data = parseOrNull(conn);
            if (data == null) return;
            email = stringField(data, "email").strip().toLowerCase(Locale.ROOT);
            password = stringField(data, "password");
        }
        Auth.User u = auth.users.get(email);
        if (u == null || !u.passwordHash.equals(Auth.hash(password))) {
            conn.sendError(401, "invalid_credentials", "Email ou mot de passe incorrect.");
            return;
        }
        if (!u.active) {
            conn.sendError(403, "account_disabled", "Ce compte est désactivé.");
            return;
        }
        String token = auth.makeToken(u);
        conn.sendJson(200, "{\"access_token\":" + Json.quote(token) + ",\"type\":\"Bearer\",\"expires_in\":"
            + Auth.TOKEN_LIFETIME_S + ",\"user\":{\"id\":" + Json.quote(u.id) + ",\"name\":" + Json.quote(u.name)
            + ",\"email\":" + Json.quote(u.email) + ",\"role\":" + Json.quote(u.role) + "}}");
    }

    private void me(HttpConnection conn) throws IOException {
        Map<String, Object> payload;
        synchronized (Json.LOCK) {
            payload = auth.readToken(conn.bearerToken());
        }
        Auth.User u = payload == null ? null : auth.userById((String) payload.get("sub"));
        if (u == null || !u.active) {
            conn.sendError(401, "unauthenticated", "JWT absent, invalide ou expiré : reconnectez-vous.");
            return;
        }
        conn.sendJson(200, "{\"id\":" + Json.quote(u.id) + ",\"name\":" + Json.quote(u.name)
            + ",\"email\":" + Json.quote(u.email) + ",\"role\":" + Json.quote(u.role)
            + ",\"active\":" + u.active + ",\"permissions\":" + AdminRoutes.permissionsJson(u) + "}");
    }

    // ---------- Polygones (contrat §2.10) ----------

    private void getPolygons(HttpConnection conn) throws IOException {
        if (!requireRole(conn, "OPERATOR")) return;
        if (!Files.exists(polygonsFile)) {
            conn.sendError(404, "not_found", "Aucun fichier de polygones enregistré pour l'instant.");
            return;
        }
        conn.sendJson(200, Files.readString(polygonsFile, StandardCharsets.UTF_8));
    }

    private void putPolygons(HttpConnection conn) throws IOException {
        if (!requireRole(conn, "OPERATOR")) return;
        if (conn.body.length == 0 || conn.body.length > MAX_BODY) {
            conn.sendError(400, "invalid_request", "Corps de la requête vide ou trop gros.");
            return;
        }
        String out;
        synchronized (Json.LOCK) {
            Value data = parseOrNull(conn);
            if (data == null) return;
            List<String> errors = SpotValidation.validate(frontendDir, data, PLAN_IDS);
            if (!errors.isEmpty()) {
                conn.sendError(400, "invalid_config", String.join(" ; ", errors));
                return;
            }
            out = Json.stringify(data);
        }
        Files.createDirectories(polygonsFile.getParent());
        Path tmp = polygonsFile.resolveSibling(polygonsFile.getFileName() + ".tmp");
        Files.writeString(tmp, out + "\n", StandardCharsets.UTF_8);
        Files.move(tmp, polygonsFile, StandardCopyOption.REPLACE_EXISTING);
        conn.sendJson(200, out);
    }

    /** Analyse le corps JSON de la requête ; répond 400 et renvoie null si malformé ou non objet. Tenir Json.LOCK. */
    Value parseOrNull(HttpConnection conn) throws IOException {
        Value data;
        try {
            data = Json.parse(conn.bodyAsUtf8());
        } catch (RuntimeException e) {
            conn.sendError(400, "invalid_request", "JSON mal formé : " + e.getMessage());
            return null;
        }
        if (data.isNull() || !data.hasMembers()) {
            conn.sendError(400, "invalid_request", "Le corps doit être un objet JSON.");
            return null;
        }
        return data;
    }

    static String stringField(Value data, String key) {
        if (!data.hasMember(key)) return "";
        Value v = data.getMember(key);
        return v.isString() ? v.asString() : "";
    }

    // ---------- Temps réel (contrat §1.4 et §2.6) ----------

    private void spots(HttpConnection conn) throws IOException {
        if (auth.tokenRole(conn.bearerToken()) == null) {
            conn.sendError(401, "unauthenticated", "JWT absent, invalide ou expiré : reconnectez-vous.");
            return;
        }
        reservations.sync();
        conn.sendJson(200, parking.fullStateJson());
    }

    private void websocket(HttpConnection conn) throws IOException {
        String token = queryParam(conn.query, "token");
        String upgrade = conn.header("upgrade");
        String key = conn.header("sec-websocket-key");
        if (upgrade == null || !upgrade.equalsIgnoreCase("websocket") || key == null || key.isEmpty()) {
            conn.sendError(400, "invalid_request", "Connexion WebSocket attendue.");
            return;
        }
        String role = auth.tokenRole(token);
        if (role == null) {
            conn.sendError(401, "unauthenticated", "JWT absent, invalide ou expiré : reconnectez-vous.");
            return;
        }

        // Poignée de main (RFC 6455 §4.2.2), écrite à la main : elle doit rester en HTTP/1.1.
        conn.writeRaw(("HTTP/1.1 101 Switching Protocols\r\n"
            + "Upgrade: websocket\r\n"
            + "Connection: Upgrade\r\n"
            + "Sec-WebSocket-Accept: " + WebSocketFrame.acceptKey(key) + "\r\n\r\n")
            .getBytes(StandardCharsets.US_ASCII));

        WsClient client = new WsClient(conn.out, role);
        parking.addClient(client);
        try {
            while (true) {
                WebSocketFrame received = WebSocketFrame.read(conn.in);
                if (received == null) break;
                if (received.opcode == 8) { // fermeture demandée par le navigateur : on la confirme
                    byte[] payload = received.data.length >= 2
                        ? java.util.Arrays.copyOf(received.data, 2) : received.data;
                    client.send(WebSocketFrame.serverFrame(8, payload));
                    break;
                }
                if (received.opcode == 9) { // ping -> pong
                    client.send(WebSocketFrame.serverFrame(10, received.data));
                }
            }
        } catch (IOException ignored) {
            // connexion coupée brutalement : rien à faire
        } finally {
            parking.removeClient(client);
        }
    }

    static String queryParam(String query, String name) {
        if (query == null || query.isEmpty()) return "";
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            String k = eq < 0 ? pair : pair.substring(0, eq);
            if (k.equals(name)) {
                return URLDecoder.decode(eq < 0 ? "" : pair.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        return "";
    }
}
