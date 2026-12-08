package tn.supcom.smartparking.frontendtools;

import org.graalvm.polyglot.Value;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Relit les polygones enregistrés sur le serveur (GET /api/config/polygons) et affiche un résumé
 * (remplace read_polygons.py : même rôle, en réutilisant SpotValidation au lieu d'une 3e copie
 * Python des règles du contrat).
 *
 * Marche avec la fausse API (FakeServerMain) comme avec le vrai serveur : il suffit de changer --url.
 *
 * Usage (depuis frontend/tools) :
 *   mvn -q compile exec:java -Dexec.mainClass=tn.supcom.smartparking.frontendtools.ReadPolygonsCli
 *   mvn -q compile exec:java -Dexec.mainClass=tn.supcom.smartparking.frontendtools.ReadPolygonsCli \
 *       -Dexec.args="--url https://smartparking-supcom.duckdns.org"
 *
 * Le jeton JWT (rôle OPERATOR) se donne avec --token, ou dans la variable d'environnement
 * SMARTPARKING_JWT. Avec la fausse API, le jeton « operator » suffit (valeur par défaut).
 * Code de sortie : 0 si le fichier est relu et conforme au contrat, 1 sinon.
 */
public final class ReadPolygonsCli {

    private static final String ROUTE = "/api/config/polygons";

    private ReadPolygonsCli() {
    }

    public static void main(String[] args) throws NoSuchAlgorithmException {
        String url = "http://localhost:8000";
        String token = System.getenv().getOrDefault("SMARTPARKING_JWT", "operator");

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--url" -> url = args[++i];
                case "--token" -> token = args[++i];
                case "--cacert" -> i++; // HTTPS de confiance par défaut du JDK : option ignorée, gardée pour compatibilité
                default -> throw new IllegalArgumentException("option inconnue : " + args[i]);
            }
        }

        String base = url.replaceAll("/+$", "");
        System.out.println("Relecture de " + base + ROUTE);

        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + ROUTE))
            .header("Accept", "application/json")
            .header("Authorization", "Bearer " + token)
            .timeout(Duration.ofSeconds(10))
            .GET()
            .build();

        HttpResponse<String> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException | InterruptedException e) {
            System.out.println("[ERREUR] serveur injoignable : " + e.getMessage());
            System.exit(1);
            return;
        }

        if (response.statusCode() == 404) {
            System.out.println("[INFO] aucun fichier de polygones enregistré sur le serveur.");
            System.exit(1);
            return;
        }
        if (response.statusCode() != 200) {
            System.out.println("[ERREUR] " + response.statusCode() + " : " + response.body());
            System.exit(1);
            return;
        }

        Path frontendDir = Path.of("..").toAbsolutePath().normalize();
        boolean ok = report(frontendDir, response.body());
        System.exit(ok ? 0 : 1);
    }

    private static boolean report(Path frontendDir, String body) {
        Value data;
        List<String> errors;
        List<String> spotIds = new ArrayList<>();
        Map<String, String> typeOf = new TreeMap<>();
        Map<String, Integer> durationOf = new TreeMap<>();
        Map<String, Integer> pointsOf = new TreeMap<>();
        Map<String, Integer> typeCounts = new TreeMap<>();
        List<String> zoneIds = new ArrayList<>();
        String parking;
        long width;
        long height;
        int zoneCount;

        synchronized (Json.LOCK) {
            data = Json.parse(body);
            parking = data.hasMember("parking") ? data.getMember("parking").asString() : "?";
            Value res = data.hasMember("resolution") ? data.getMember("resolution") : null;
            width = res != null && res.getArraySize() > 0 ? res.getArrayElement(0).asLong() : -1;
            height = res != null && res.getArraySize() > 1 ? res.getArrayElement(1).asLong() : -1;

            Value spots = data.hasMember("spots") ? data.getMember("spots") : null;
            long n = spots == null ? 0 : spots.getArraySize();
            for (long i = 0; i < n; i++) {
                Value s = spots.getArrayElement(i);
                String id = s.hasMember("id") && s.getMember("id").isString() ? s.getMember("id").asString() : "?";
                spotIds.add(id);
                typeOf.put(id, s.hasMember("type") && s.getMember("type").isString() ? s.getMember("type").asString() : "?");
                durationOf.put(id, s.hasMember("max_duration_min") ? s.getMember("max_duration_min").asInt() : -1);
                pointsOf.put(id, s.hasMember("polygon") ? (int) s.getMember("polygon").getArraySize() : 0);
                typeCounts.merge(typeOf.get(id), 1, Integer::sum);
            }

            Value zones = data.hasMember("forbidden_zones") ? data.getMember("forbidden_zones") : null;
            zoneCount = zones == null ? 0 : (int) zones.getArraySize();
            for (int i = 0; i < zoneCount; i++) {
                Value z = zones.getArrayElement(i);
                zoneIds.add(z.hasMember("id") && z.getMember("id").isString() ? z.getMember("id").asString() : "?");
            }

            errors = SpotValidation.validate(frontendDir, data, null);
        }

        System.out.println();
        System.out.println("Parking " + parking + " · image " + width + " × " + height + " px");
        System.out.println(spotIds.size() + " place(s) · " + zoneCount + " zone(s) interdite(s)");
        System.out.println();
        System.out.printf(Locale.ROOT, "%-6s %-11s %10s %7s%n", "Place", "Type", "Durée max", "Points");
        List<String> sorted = new ArrayList<>(spotIds);
        sorted.sort(String::compareTo);
        for (String id : sorted) {
            System.out.printf(Locale.ROOT, "%-6s %-11s %10s %7d%n", id, typeOf.get(id),
                durationOf.get(id) + " min", pointsOf.get(id));
        }

        StringBuilder byType = new StringBuilder();
        for (Map.Entry<String, Integer> e : typeCounts.entrySet()) {
            if (byType.length() > 0) byType.append(", ");
            byType.append(e.getKey()).append(' ').append(e.getValue());
        }
        System.out.println();
        System.out.println("Par type : " + byType);
        System.out.println("Zones interdites : " + (zoneIds.isEmpty() ? "aucune" : String.join(", ", zoneIds)));

        List<String> missing = new ArrayList<>();
        for (String planId : FakeServer.PLAN_IDS) {
            if (!spotIds.contains(planId)) missing.add(planId);
        }
        System.out.println("Places du plan non dessinées : " + (missing.isEmpty() ? "aucune" : String.join(", ", missing)));

        if (!errors.isEmpty()) {
            System.out.println();
            System.out.println("[ERREUR] " + errors.size() + " problème(s) par rapport au contrat :");
            for (String e : errors) {
                System.out.println("  - " + e);
            }
            return false;
        }
        System.out.println();
        System.out.println("[OK] fichier relu et conforme au contrat des polygones (§5.2).");
        return true;
    }
}
