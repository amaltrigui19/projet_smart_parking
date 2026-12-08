package tn.supcom.smartparking.frontendtools;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * Vérifie la syntaxe de tous les fichiers JavaScript du frontend (front office, back office,
 * shared), comme le faisait auparavant "node --check" dans la CI (remplace Node.js par le moteur
 * GraalVM JS déjà utilisé pour tester spot-validation.js, dashboard-model.js et realtime.js :
 * analyse seulement, aucun fichier n'est exécuté).
 */
final class JsSyntaxTest {

    @Test
    void everyFrontendJsFileParses() throws IOException {
        Path frontendDir = Path.of("..").toAbsolutePath().normalize();
        List<String> broken = new ArrayList<>();

        try (Context ctx = FrontendScripts.newJsContext()) {
            for (String folder : List.of("front-office", "back-office", "shared")) {
                Path root = frontendDir.resolve(folder);
                try (Stream<Path> files = Files.walk(root)) {
                    for (Path file : files.filter(p -> p.toString().endsWith(".js")
                        || p.toString().endsWith(".mjs")).toList()) {
                        synchronized (Json.LOCK) {
                            try {
                                String src = FrontendScripts.stripModuleSyntax(Files.readString(file));
                                ctx.parse(Source.newBuilder("js", src, file.getFileName().toString()).build());
                            } catch (PolyglotException e) {
                                broken.add(root.relativize(file) + " : " + e.getMessage());
                            }
                        }
                    }
                } catch (UncheckedIOException e) {
                    throw e.getCause();
                }
            }
        }

        if (!broken.isEmpty()) {
            fail("Erreur de syntaxe dans " + broken.size() + " fichier(s) :\n" + String.join("\n", broken));
        }
    }
}
