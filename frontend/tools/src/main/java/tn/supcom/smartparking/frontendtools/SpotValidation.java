package tn.supcom.smartparking.frontendtools;

import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Règles du contrat des polygones (docs/contrats.md §2.10 / §5.2), en appelant le VRAI fichier
 * frontend/back-office/js/spot-validation.js via GraalVM JS : une seule source de vérité pour ces
 * règles, au lieu d'une copie Python (ancien validate_spots.py) en plus de la copie JS et de celle
 * du serveur (middleware/core CalibrationValidator).
 */
final class SpotValidation {

    private SpotValidation() {
    }

    private static volatile boolean loaded = false;

    private static void ensureLoaded(Path frontendDir) {
        if (loaded) return;
        synchronized (Json.LOCK) {
            if (loaded) return;
            Path jsFile = frontendDir.resolve("back-office/js/spot-validation.js");
            try {
                String src = Files.readString(jsFile);
                Json.CTX.eval(Source.newBuilder("js", src, "spot-validation.js").build());
            } catch (IOException e) {
                throw new UncheckedIOException("spot-validation.js introuvable : " + jsFile, e);
            }
            loaded = true;
        }
    }

    /**
     * Erreurs du fichier (vide si conforme). planIds : identifiants du plan du parking pour
     * vérifier qu'une place y existe (contrat §4), ou null pour ne pas le vérifier (comme
     * l'ancien validate_spots.py en ligne de commande, qui ne connaît pas le plan).
     */
    static List<String> validate(Path frontendDir, Value data, List<String> planIds) {
        ensureLoaded(frontendDir);
        synchronized (Json.LOCK) {
            Value validateSpots = Json.CTX.getBindings("js").getMember("validateSpots");
            Value plan = planIds == null ? Json.parse("null") : Json.parse(toJsonArray(planIds));
            Value errors = validateSpots.execute(data, plan);
            List<String> out = new ArrayList<>();
            for (long i = 0; i < errors.getArraySize(); i++) {
                out.add(errors.getArrayElement(i).asString());
            }
            return out;
        }
    }

    private static String toJsonArray(List<String> values) {
        StringBuilder out = new StringBuilder("[");
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) out.append(',');
            out.append(Json.quote(values.get(i)));
        }
        return out.append(']').toString();
    }
}
