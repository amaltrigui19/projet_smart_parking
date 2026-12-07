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
 * Teste le vrai fichier frontend/back-office/js/dashboard-model.js (tableau de bord opérateur,
 * contrat docs/contrats.md §2.9) via GraalVM JS, sans Node.js.
 */
class DashboardModelTest {

    private static final Path JS_FILE = Path.of("..", "back-office", "js", "dashboard-model.js");

    private Context ctx;

    @BeforeEach
    void setUp() throws IOException {
        ctx = FrontendScripts.newJsContext();
        FrontendScripts.load(ctx, JS_FILE);
        FrontendScripts.exposeOnGlobal(ctx, "ALERT_LOG_SIZE");
        // Mêmes données fixes que l'ancien test Node (NOW, SPOTS, alert()).
        ctx.eval("js", """
            globalThis.NOW = Date.parse('2026-12-04T10:00:00Z');
            globalThis.minutesAgo = (n) => new Date(NOW - n * 60_000).toISOString();
            globalThis.SPOTS = [
              { id: 'A1', type: 'accessible', state: 'free', since: minutesAgo(120), max_duration_min: 120 },
              { id: 'A2', type: 'standard', state: 'occupied', since: minutesAgo(30), max_duration_min: 120 },
              { id: 'A10', type: 'standard', state: 'occupied', since: minutesAgo(200), max_duration_min: 120 },
              { id: 'B4', type: 'electric', state: 'reserved', since: minutesAgo(5), max_duration_min: 60 },
            ];
            globalThis.alert = (id, type = 'straddling', extra = {}) =>
              ({ id, type, spots: ['A3', 'A4'], ...extra });
            """);
    }

    @AfterEach
    void tearDown() {
        ctx.close();
    }

    /** JSON.stringify(expr) : une seule façon de comparer nombres, textes, listes et objets. */
    private String json(String expr) {
        return ctx.eval("js", "JSON.stringify(" + expr + ")").asString();
    }

    // ---------- summarise / occupancyRate ----------

    @Test
    void resumeParEtat() {
        assertEquals("{\"total\":4,\"free\":1,\"occupied\":2,\"reserved\":1}", json("summarise(SPOTS)"));
    }

    @Test
    void etatInconnuCompteDansLeTotalMaisPasAilleurs() {
        assertEquals(
            "{\"total\":5,\"free\":1,\"occupied\":2,\"reserved\":1}",
            json("summarise([...SPOTS, { id: 'C1', state: 'broken' }])"));
    }

    @Test
    void resumeVide() {
        assertEquals("{\"total\":0,\"free\":0,\"occupied\":0,\"reserved\":0}", json("summarise([])"));
        assertEquals("{\"total\":0,\"free\":0,\"occupied\":0,\"reserved\":0}", json("summarise(undefined)"));
    }

    @Test
    void tauxOccupation() {
        assertEquals("0.75", json("occupancyRate(summarise(SPOTS))"));
    }

    @Test
    void tauxNullSurParkingVide() {
        assertEquals("null", json("occupancyRate(summarise([]))"));
        assertEquals("\"–\"", json("formatRate(null)"));
    }

    @Test
    void tauxAfficheEnPourcentageArrondi() {
        assertEquals("\"75 %\"", json("formatRate(3 / 4)"));
        assertEquals("\"33 %\"", json("formatRate(1 / 3)"));
    }

    // ---------- durées ----------

    @Test
    void dureeDepuisLeDernierChangement() {
        assertEquals("1800000", json("spotDurationMs(SPOTS[1], NOW)"));
    }

    @Test
    void dateIllisibleDureeInconnuePasUneErreur() {
        assertEquals("null", json("spotDurationMs({ since: 'hier' }, NOW)"));
        assertEquals("null", json("spotDurationMs({}, NOW)"));
        assertEquals("\"–\"", json("formatDuration(null)"));
    }

    @Test
    void horlogeEnAvanceDureeBorneeAZero() {
        assertEquals("0", json("spotDurationMs({ since: new Date(NOW + 60_000).toISOString() }, NOW)"));
    }

    @Test
    void formatsDeDuree() {
        assertEquals("\"à l'instant\"", json("formatDuration(30_000)"));
        assertEquals("\"7 min\"", json("formatDuration(7 * 60_000)"));
        assertEquals("\"2 h 05\"", json("formatDuration((2 * 60 + 5) * 60_000)"));
        assertEquals("\"1 j 3 h\"", json("formatDuration(27 * 3600_000)"));
    }

    // ---------- dépassement de durée ----------

    @Test
    void placeOccupeeAuDelaDeSaDureeMaximale() {
        assertEquals("true", json("isOverstay(SPOTS[2], NOW)")); // 200 min > 120
        assertEquals("false", json("isOverstay(SPOTS[1], NOW)")); // 30 min < 120
    }

    @Test
    void seulesLesPlacesOccupeesPeuventDepasser() {
        assertEquals("false", json("isOverstay({ ...SPOTS[2], state: 'free' }, NOW)"));
        assertEquals("false", json("isOverstay({ ...SPOTS[2], state: 'reserved' }, NOW)"));
    }

    @Test
    void sansDureeMaximaleExploitablePasDeDepassement() {
        assertEquals("false", json("isOverstay({ ...SPOTS[2], max_duration_min: 0 }, NOW)"));
        assertEquals("false", json("isOverstay({ ...SPOTS[2], max_duration_min: null }, NOW)"));
        assertEquals("false", json("isOverstay({ ...SPOTS[2], since: 'hier' }, NOW)"));
    }

    // ---------- tri ----------

    @Test
    void triNaturelA2AvantA10() {
        assertEquals("[\"A1\",\"A2\",\"A10\",\"B4\"]", json("sortSpots(SPOTS).map((s) => s.id)"));
    }

    @Test
    void leTriAccepteLaMapDeRealtime() {
        assertEquals(
            "[\"A1\",\"A2\",\"A10\",\"B4\"]",
            json("sortSpots(new Map(SPOTS.map((s) => [s.id, s]))).map((s) => s.id)"));
    }

    @Test
    void comparaisonStableEtSymetrique() {
        assertEquals("0", json("compareSpotIds('A1', 'A1')"));
        assertTrue(ctx.eval("js", "compareSpotIds('A1', 'B1') < 0").asBoolean());
        assertTrue(ctx.eval("js", "compareSpotIds('B1', 'A1') > 0").asBoolean());
    }

    // ---------- alertes ----------

    @Test
    void laPlusRecenteAlerteArriveEnTete() {
        assertEquals(
            "[\"evt_2\",\"evt_1\"]",
            json("recordAlert(recordAlert([], alert('evt_1')), alert('evt_2')).map((a) => a.id)"));
    }

    @Test
    void unMemeEvenementNApparaitQuUneFoisEtSaVersionLaPlusRecenteGagne() {
        String data = "recordAlert(recordAlert([], alert('evt_1')), "
            + "alert('evt_1', 'straddling', { end: 'plus tard' }))";
        assertEquals("1", json(data + ".length"));
        assertEquals("\"plus tard\"", json(data + "[0].end"));
    }

    @Test
    void leJournalEstBorne() {
        ctx.eval("js", """
            globalThis.__list = [];
            for (let i = 0; i < ALERT_LOG_SIZE + 5; i += 1) {
              __list = recordAlert(__list, alert(`evt_${i}`));
            }
            """);
        assertEquals(json("ALERT_LOG_SIZE"), json("__list.length"));
        assertEquals(json("`evt_${ALERT_LOG_SIZE + 4}`"), json("__list[0].id"));
    }

    @Test
    void unMessageMalFormeEstIgnoreSansCasserLeJournal() {
        assertEquals(
            "[\"evt_1\"]",
            json("recordAlert([alert('evt_1')], { pas: 'un événement' }).map((a) => a.id)"));
        assertEquals("[]", json("recordAlert(undefined, null)"));
    }

    @Test
    void texteDUneAlerte() {
        assertEquals("\"Voiture à cheval sur A3 et A4\"", json("describeAlert(alert('e', 'straddling'))"));
        assertEquals(
            "\"Durée dépassée sur A2\"",
            json("describeAlert({ type: 'overstay', spots: ['A2'] })"));
        assertEquals(
            "\"Véhicule en zone interdite (allee1)\"",
            json("describeAlert({ type: 'forbidden_zone', zone: 'allee1' })"));
    }

    @Test
    void unTypeDAlerteInconnuResteLisible() {
        assertEquals("\"meteorite sur A1\"", json("describeAlert({ type: 'meteorite', spots: ['A1'] })"));
    }

    // ---------- statut du Pi ----------

    @Test
    void lectureDuMessagePiStatus() {
        String status = "readPiStatus({ online: true, fps: 0.8, cpu_temp: 61, received_at: minutesAgo(1) })";
        assertEquals("true", json(status + ".online"));
        assertEquals("0.8", json(status + ".fps"));
        assertEquals("61", json(status + ".cpuTemp"));
    }

    @Test
    void champsAbsentsNullPasNaN() {
        String status = "readPiStatus({ online: false })";
        assertEquals("null", json(status + ".fps"));
        assertEquals("null", json(status + ".cpuTemp"));
        assertEquals("null", json(status + ".receivedAt"));
    }

    @Test
    void tantQueRienNEstArrivePiInconnu() {
        assertEquals("null", json("isPiOnline(null, NOW)"));
    }

    @Test
    void piEnLigneSiMessageRecent() {
        assertEquals("true", json("isPiOnline(readPiStatus({ online: true, received_at: minutesAgo(1) }), NOW)"));
    }

    @Test
    void piHorsLigneApresLeDelaiDuContrat() {
        assertEquals("false", json("isPiOnline(readPiStatus({ online: true, received_at: minutesAgo(5) }), NOW)"));
    }

    @Test
    void laDerniereVolonteMqttEstRespecteeToutDeSuite() {
        assertEquals(
            "false",
            json("isPiOnline(readPiStatus({ online: false, received_at: minutesAgo(0) }), NOW)"));
    }

    // ---------- vue complète ----------

    @Test
    void buildDashboardRassembleToutCeQueLaPageAffiche() {
        ctx.eval("js", """
            globalThis.__view = buildDashboard(new Map(SPOTS.map((s) => [s.id, s])), {
              now: NOW,
              piStatus: readPiStatus({ online: true, fps: 0.8, cpu_temp: 61, received_at: minutesAgo(1) }),
              alerts: [alert('evt_1')],
            });
            """);
        assertEquals("{\"total\":4,\"free\":1,\"occupied\":2,\"reserved\":1}", json("__view.summary"));
        assertEquals("0.75", json("__view.occupancyRate"));
        assertEquals("[\"A1\",\"A2\",\"A10\",\"B4\"]", json("__view.spots.map((s) => s.id)"));
        assertEquals("[\"A10\"]", json("__view.overstays"));
        assertEquals("true", json("__view.pi.online"));
        assertEquals("1", json("__view.alerts.length"));
    }

    @Test
    void buildDashboardSurParkingVideNeLeveRien() {
        ctx.eval("js", "globalThis.__view = buildDashboard(new Map(), { now: NOW });");
        assertEquals("null", json("__view.occupancyRate"));
        assertEquals("[]", json("__view.overstays"));
        assertEquals("null", json("__view.pi.online"));
    }
}
