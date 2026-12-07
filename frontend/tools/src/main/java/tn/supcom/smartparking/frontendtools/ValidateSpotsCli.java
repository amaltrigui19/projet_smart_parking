package tn.supcom.smartparking.frontendtools;

import org.graalvm.polyglot.Value;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Vérifie qu'un places.json respecte le contrat des polygones (docs/contrats.md §5.2), avec les
 * mêmes règles que back-office/js/spot-validation.js (remplace validate_spots.py : mêmes règles,
 * une seule fois, exigeant d'écrire la vérification en Java/JS plutôt qu'en Python).
 *
 * Usage : mvn -q compile exec:java -Dexec.mainClass=tn.supcom.smartparking.frontendtools.ValidateSpotsCli \
 *             -Dexec.args="chemin/vers/places.json"
 * Code de sortie : 0 si le fichier est valide, 1 sinon.
 */
public final class ValidateSpotsCli {

    private ValidateSpotsCli() {
    }

    public static void main(String[] args) {
        if (args.length != 1) {
            System.out.println("Usage : ValidateSpotsCli <chemin/vers/places.json>");
            System.exit(1);
            return;
        }
        Path file = Path.of(args[0]);
        Path frontendDir = Path.of("..").toAbsolutePath().normalize();

        String text;
        try {
            text = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            System.out.println("[ERREUR] lecture impossible : " + e.getMessage());
            System.exit(1);
            return;
        }

        Value data;
        synchronized (Json.LOCK) {
            try {
                data = Json.parse(text);
            } catch (RuntimeException e) {
                System.out.println("[ERREUR] JSON mal formé : " + e.getMessage());
                System.exit(1);
                return;
            }
        }

        List<String> errors;
        try {
            errors = SpotValidation.validate(frontendDir, data, null);
        } catch (UncheckedIOException e) {
            System.out.println("[ERREUR] " + e.getMessage());
            System.exit(1);
            return;
        }

        if (!errors.isEmpty()) {
            for (String e : errors) {
                System.out.println("[ERREUR] " + e);
            }
            System.out.println(errors.size() + " erreur(s) : fichier non conforme au contrat.");
            System.exit(1);
            return;
        }

        synchronized (Json.LOCK) {
            int spots = data.hasMember("spots") ? (int) data.getMember("spots").getArraySize() : 0;
            int zones = data.hasMember("forbidden_zones") ? (int) data.getMember("forbidden_zones").getArraySize() : 0;
            Value res = data.getMember("resolution");
            System.out.println("[OK] " + spots + " place(s), " + zones + " zone(s) interdite(s), résolution "
                + res.getArrayElement(0).asInt() + " × " + res.getArrayElement(1).asInt()
                + ". Fichier conforme au contrat.");
        }
    }
}
