package tn.supcom.smartparking.frontendtools;

import org.graalvm.polyglot.Context;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Teste le vrai fichier frontend/back-office/js/config-model.js (page de configuration, contrat
 * docs/contrats.md §2.10 et §4.3) via GraalVM JS, sans Node.js.
 */
class ConfigModelTest {

    private static final Path JS_FILE = Path.of("..", "back-office", "js", "config-model.js");

    private Context ctx;

    @BeforeEach
    void setUp() throws IOException {
        ctx = FrontendScripts.newJsContext();
        FrontendScripts.load(ctx, JS_FILE);
        ctx.eval("js", """
            globalThis.LAYOUT = {
              parking: 'P1', dimensions_cm: [45, 30],
              spots: [
                { id: 'A1', type: 'accessible', rect_cm: [10, 0, 6, 10], node: 'A1' },
                { id: 'A2', type: 'standard', rect_cm: [16, 0, 6, 10], node: 'A2' },
              ],
              forbidden_zones: [{ id: 'allee1', rect_cm: [37, 10, 8, 10] }],
              graph: { nodes: [{ id: 'E' }], edges: [] },
            };
            globalThis.SPOT = { id: 'A2', type: 'standard', max_duration_min: 120 };
            globalThis.SETTINGS_NOW = {
              hourly_rate: 1.5, currency: 'TND', lock_min: 3, arrival_confirmation_s: 60,
              reservation_timeout_min: 15, end_warning_min: 10, pi_offline_min: 3,
            };
            // Ce que contient le formulaire (des textes), avec les champs modifiés par l'opérateur.
            globalThis.typed = (changes = {}) => ({
              ...Object.fromEntries(Object.entries(SETTINGS_NOW).map(([k, v]) => [k, String(v)])), ...changes,
            });
            globalThis.zone = (changes = {}) => ({ id: 'allee2', x: '0', y: '10', width: '5', height: '10', ...changes });
            """);
    }

    @AfterEach
    void tearDown() {
        ctx.close();
    }

    private String json(String expr) {
        return ctx.eval("js", "JSON.stringify(" + expr + ")").asString();
    }

    private void assertError(String expected, String expr) {
        String errors = json("(" + expr + ").errors");
        assertTrue(errors.contains(expected), errors);
    }

    @Test
    void nombresTapes() {
        assertEquals("[12,null,null,null,null]",
            json("['12', '12.5', '', 'abc', undefined].map(readInteger)"));
        assertEquals("[1.5,1.5,2,null,null]",
            json("['1,5', ' 1.5 ', '2', '1,5,0', ''].map(readDecimal)"));
    }

    @Test
    void fusionDuPlanEtDesDurees() {
        assertEquals("[[\"A1\",\"accessible\",null,true],[\"A2\",\"electric\",60,true],[\"C1\",\"standard\",30,false]]",
            json("""
                mergeSpots(LAYOUT, [
                  { id: 'A2', type: 'electric', max_duration_min: 60 },
                  { id: 'C1', type: 'standard', max_duration_min: 30 },
                ]).map((s) => [s.id, s.type, s.max_duration_min, s.rect_cm !== null])"""));
        assertEquals("[]", json("mergeSpots(null, undefined)"));
    }

    @Test
    void placeSeulsLesChampsModifiesSontEnvoyes() {
        assertEquals("{\"errors\":[],\"patch\":{}}", json("spotPatch(SPOT, { type: 'standard', duration: '120' })"));
        assertEquals("{\"errors\":[],\"patch\":{\"max_duration_min\":2}}",
            json("spotPatch(SPOT, { type: 'standard', duration: '2' })"));
        assertEquals("{\"errors\":[],\"patch\":{\"type\":\"electric\",\"max_duration_min\":60}}",
            json("spotPatch(SPOT, { type: 'electric', duration: '60' })"));
    }

    @Test
    void placeInvalide() {
        for (String duration : new String[]{"0", "-5", "1.5", ""}) {
            assertError("durée maximale", "spotPatch(SPOT, { type: 'standard', duration: '" + duration + "' })");
        }
        assertError("Type de place inconnu", "spotPatch(SPOT, { type: 'vip', duration: '60' })");
    }

    @Test
    void zoneValideJusquAuBordDuPlan() {
        assertEquals("{\"errors\":[],\"zone\":{\"id\":\"allee2\",\"rect_cm\":[0,10,5,10]}}", json("readZone(zone(), LAYOUT)"));
        assertEquals("[]", json("readZone(zone({ x: '40', y: '20' }), LAYOUT).errors"));
    }

    @Test
    void zoneInvalide() {
        assertError("sort du plan", "readZone(zone({ x: '41' }), LAYOUT)");
        assertError("sort du plan", "readZone(zone({ y: '-1' }), LAYOUT)");
        assertError("au moins 1 cm", "readZone(zone({ width: '0' }), LAYOUT)");
        assertError("centimètres entiers", "readZone(zone({ height: '' }), LAYOUT)");
        assertError("Le nom est obligatoire", "readZone(zone({ id: 'allée 2' }), LAYOUT)");
        assertError("déjà utilisé", "readZone(zone({ id: 'allee1' }), LAYOUT)");
        assertError("déjà utilisé", "readZone(zone({ id: 'A1' }), LAYOUT)"); // nom d'une place
    }

    @Test
    void uneZoneModifieeGardeSonNom() {
        assertEquals("[]", json("readZone(zone({ id: 'allee1' }), LAYOUT, 'allee1').errors"));
    }

    @Test
    void ajouterRemplacerSupprimerUneZoneSansToucherAuReste() {
        assertEquals("[\"allee1\",\"allee2\"]",
            json("withZone(LAYOUT, { id: 'allee2', rect_cm: [0, 10, 5, 10] }).forbidden_zones.map((z) => z.id)"));
        assertEquals("[{\"id\":\"sortie\",\"rect_cm\":[38,10,7,10]}]",
            json("withZone(LAYOUT, { id: 'sortie', rect_cm: [38, 10, 7, 10] }, 'allee1').forbidden_zones"));
        assertEquals("[]", json("withoutZone(LAYOUT, 'allee1').forbidden_zones"));
        assertEquals("true", json("JSON.stringify(withoutZone(LAYOUT, 'allee1').graph) === JSON.stringify(LAYOUT.graph)"));
        assertEquals("1", json("LAYOUT.forbidden_zones.length")); // l'original n'est pas modifié
    }

    @Test
    void lePlanEnvoyeGardeLeNouveauTypeDeLaPlace() {
        assertEquals("[\"accessible\",\"electric\"]", json("withSpotType(LAYOUT, 'A2', 'electric').spots.map((s) => s.type)"));
        assertEquals("standard", ctx.eval("js", "LAYOUT.spots[1].type").asString());
    }

    @Test
    void reglagesSeulsLesChampsModifiesSontEnvoyes() {
        assertEquals("{\"errors\":[],\"patch\":{}}", json("settingsPatch(SETTINGS_NOW, typed())"));
        assertEquals("{\"errors\":[],\"patch\":{\"hourly_rate\":2.25,\"lock_min\":5}}",
            json("settingsPatch(SETTINGS_NOW, typed({ hourly_rate: '2,25', lock_min: '5' }))"));
        assertEquals("{\"hourly_rate\":0}", json("settingsPatch(SETTINGS_NOW, typed({ hourly_rate: '0' })).patch"));
    }

    @Test
    void reglagesInvalides() {
        assertError("Tarif horaire", "settingsPatch(SETTINGS_NOW, typed({ hourly_rate: '-1' }))");
        assertError("hors ligne", "settingsPatch(SETTINGS_NOW, typed({ pi_offline_min: '0' }))");
        assertError("Expiration", "settingsPatch(SETTINGS_NOW, typed({ reservation_timeout_min: '' }))");
    }
}
