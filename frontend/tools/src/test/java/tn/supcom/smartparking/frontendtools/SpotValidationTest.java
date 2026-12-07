package tn.supcom.smartparking.frontendtools;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Teste le vrai fichier frontend/back-office/js/spot-validation.js (règles de l'erreur 400
 * invalid_config, contrat docs/contrats.md §2.10) via un moteur JS embarqué dans la JVM
 * (GraalVM, dépendance Maven), sans Node.js et sans navigateur.
 */
class SpotValidationTest {

    private static final Path JS_FILE = Path.of("..", "back-office", "js", "spot-validation.js");
    private static final String PLAN = "[\"A1\",\"A2\",\"A3\",\"A4\",\"B1\",\"B2\",\"B3\",\"B4\"]";

    private Context ctx;

    @BeforeEach
    void setUp() throws IOException {
        ctx = FrontendScripts.newJsContext();
        FrontendScripts.load(ctx, JS_FILE);
    }

    @AfterEach
    void tearDown() {
        ctx.close();
    }

    private List<String> errors(String dataJson, String planJson) {
        Value json = ctx.getBindings("js").getMember("JSON");
        Value data = json.getMember("parse").execute(dataJson);
        Value plan = json.getMember("parse").execute(planJson);
        Value result = ctx.getBindings("js").getMember("validateSpots").execute(data, plan);
        List<String> out = new ArrayList<>();
        for (long i = 0; i < result.getArraySize(); i++) {
            out.add(result.getArrayElement(i).asString());
        }
        return out;
    }

    private static void assertNoError(List<String> errors) {
        assertEquals(List.of(), errors);
    }

    private static void assertErrorContains(List<String> errors, String expected) {
        assertTrue(errors.stream().anyMatch(e -> e.contains(expected)),
            "attendu « " + expected + " », obtenu " + errors);
    }

    private static final String VALID = """
        {
          "parking": "P1",
          "resolution": [640, 480],
          "spots": [
            {"id":"A1","type":"accessible","max_duration_min":120,
             "polygon":[[40,60],[130,60],[130,200],[40,200]]},
            {"id":"B4","type":"electric","max_duration_min":60,
             "polygon":[[340,280],[430,280],[430,420],[340,420]]}
          ],
          "forbidden_zones": [
            {"id":"allee1","polygon":[[500,210],[639,210],[639,280],[500,280]]}
          ]
        }
        """;

    @Test
    void fichierValide() {
        assertNoError(errors(VALID, PLAN));
    }

    @Test
    void identifiantEnDouble() {
        String data = VALID.replace("\"id\":\"B4\"", "\"id\":\"A1\"");
        assertErrorContains(errors(data, PLAN), "en double");
    }

    @Test
    void doubleEntrePlaceEtZone() {
        String data = VALID.replace("\"id\":\"allee1\"", "\"id\":\"A1\"");
        assertErrorContains(errors(data, PLAN), "en double");
    }

    @Test
    void polygoneDeDeuxPoints() {
        String data = VALID.replace(
            "\"polygon\":[[40,60],[130,60],[130,200],[40,200]]",
            "\"polygon\":[[1,1],[5,5]]");
        assertErrorContains(errors(data, PLAN), "au moins 3 points");
    }

    @Test
    void pointHorsDeLImage() {
        String data = VALID.replace(
            "\"polygon\":[[40,60],[130,60],[130,200],[40,200]]",
            "\"polygon\":[[40,60],[640,60],[130,200],[40,200]]");
        assertErrorContains(errors(data, PLAN), "sort de l'image");
    }

    @Test
    void pointNonEntier() {
        String data = VALID.replace(
            "\"polygon\":[[40,60],[130,60],[130,200],[40,200]]",
            "\"polygon\":[[40,60],[130.5,60],[130,200],[40,200]]");
        assertErrorContains(errors(data, PLAN), "pixels entiers");
    }

    @Test
    void polygonePlat() {
        String data = VALID.replace(
            "\"polygon\":[[40,60],[130,60],[130,200],[40,200]]",
            "\"polygon\":[[1,1],[2,2],[3,3]]");
        assertErrorContains(errors(data, PLAN), "plat");
    }

    @Test
    void typeInconnu() {
        String data = VALID.replace("\"type\":\"accessible\"", "\"type\":\"reserved\"");
        assertErrorContains(errors(data, PLAN), "inconnu");
    }

    @Test
    void ancienNomDeTypePmr() {
        String data = VALID.replace("\"type\":\"accessible\"", "\"type\":\"pmr\"");
        assertErrorContains(errors(data, PLAN), "inconnu");
    }

    @Test
    void dureeNulle() {
        String data = VALID.replace("\"max_duration_min\":120", "\"max_duration_min\":0");
        assertErrorContains(errors(data, PLAN), "durée maximale");
    }

    @Test
    void dureeNegative() {
        String data = VALID.replace("\"max_duration_min\":120", "\"max_duration_min\":-5");
        assertErrorContains(errors(data, PLAN), "durée maximale");
    }

    @Test
    void placeAbsenteDuPlan() {
        String data = VALID.replace("\"id\":\"A1\"", "\"id\":\"P1\"");
        assertErrorContains(errors(data, PLAN), "n'existe pas dans le plan");
    }

    @Test
    void resolutionManquante() {
        String data = VALID.replace("\"resolution\": [640, 480],\n", "");
        assertErrorContains(errors(data, PLAN), "'resolution'");
    }

    @Test
    void identifiantAvecAccent() {
        String data = VALID.replace("\"id\":\"A1\"", "\"id\":\"é1\"");
        assertErrorContains(errors(data, PLAN), "identifiant manquant ou invalide");
    }

    @Test
    void ancienFormatPlaces() {
        String data = VALID.replace("\"spots\":", "\"places\":");
        assertErrorContains(errors(data, PLAN), "'spots'");
    }
}
