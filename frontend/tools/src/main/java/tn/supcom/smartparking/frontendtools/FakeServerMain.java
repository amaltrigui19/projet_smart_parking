package tn.supcom.smartparking.frontendtools;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

/**
 * Faux serveur temps réel pour tester les deux frontends sans le vrai serveur. Remplace
 * fake_api.py et fake_realtime.py (exigence de l'encadrant : Python réservé à l'IA).
 *
 * Lancer depuis frontend/tools (racine du module Maven) :
 *   mvn -q compile exec:java -Dexec.mainClass=tn.supcom.smartparking.frontendtools.FakeServerMain
 *   mvn -q compile exec:java -Dexec.mainClass=tn.supcom.smartparking.frontendtools.FakeServerMain \
 *       -Dexec.args="--port 8001 --interval 1"
 * Puis se connecter sur http://localhost:8000/login.html (conducteur) ou http://localhost:8000/admin/ (opérateur).
 */
public final class FakeServerMain {

    private FakeServerMain() {
    }

    public static void main(String[] args) throws IOException {
        int port = 8000;
        double interval = 2.0;
        Long seed = null;
        Path file = Path.of("data", "polygons.json");

        List<String> a = Arrays.asList(args);
        for (int i = 0; i < a.size(); i++) {
            switch (a.get(i)) {
                case "--port" -> port = Integer.parseInt(a.get(++i));
                case "--interval" -> interval = Double.parseDouble(a.get(++i));
                case "--seed" -> seed = Long.parseLong(a.get(++i));
                case "--file" -> file = Path.of(a.get(++i));
                default -> throw new IllegalArgumentException("option inconnue : " + a.get(i));
            }
        }

        Path frontendDir = Path.of("..").toAbsolutePath().normalize();
        FakeServer server = new FakeServer(frontendDir, file.toAbsolutePath(), seed);
        server.start(port);
        server.startBroadcast(interval, System.out::println);

        System.out.println("Faux serveur prêt : http://localhost:" + port + "/login.html "
            + "et http://localhost:" + port + "/admin/");
        System.out.println("Comptes de test : operateur@exemple.tn / operateur123 "
            + "· conducteur@exemple.tn / conducteur123");
        System.out.println("Jetons de test : « operator » (OPERATOR), « driver » (DRIVER).");
        System.out.println("Fichier des polygones : " + file.toAbsolutePath());
        System.out.printf("Un changement aléatoire toutes les %s s. Ctrl+C pour arrêter.%n", interval);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                server.stop();
            } catch (IOException ignored) {
            }
        }));
        try {
            new java.util.concurrent.CountDownLatch(1).await(); // Ctrl+C (SIGINT) déclenche le shutdown hook ci-dessus
        } catch (InterruptedException ignored) {
        }
    }
}
