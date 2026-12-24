package tn.supcom.smartparking.frontendtools;

import org.graalvm.polyglot.Context;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Teste le vrai fichier frontend/front-office/js/reservations-model.js (contrat §2.8) via GraalVM JS. */
class ReservationsModelTest {

    private static final Path JS_FILE = Path.of("..", "front-office", "js", "reservations-model.js");

    private Context ctx;

    @BeforeEach
    void setUp() throws IOException {
        ctx = FrontendScripts.newJsContext();
        FrontendScripts.load(ctx, JS_FILE);
        ctx.eval("js", """
            globalThis.DAY = '2026-12-24';
            globalThis.SPOTS = [
              { id: 'B4', type: 'electric', state: 'free', max_duration_min: 60 },
              { id: 'A10', type: 'standard', state: 'free' },
              { id: 'A2', type: 'standard', state: 'free', max_duration_min: 120 },
              { id: 'A1', type: 'accessible', state: 'free' },
              { id: 'A3', type: 'standard', state: 'occupied' },
              { id: 'B1', type: 'standard', state: 'reserved' },
            ];
            globalThis.choices = (options) => spotChoices(SPOTS, { day: DAY, ...options });
            globalThis.bookable = (options) => choices(options).filter((s) => !s.reason).map((s) => s.id).join(' ');
            """);
    }

    @AfterEach
    void tearDown() {
        ctx.close();
    }

    private String text(String expr) {
        return ctx.eval("js", "String(" + expr + ")").asString();
    }

    @Test
    void seulesLesPlacesLibresDansLOrdreNaturel() {
        assertEquals("A1 A2 A10 B4", text("choices({}).map((s) => s.id).join(' ')"));
    }

    @Test
    void placesSpecialesSelonLesAutorisationsDuJour() {
        assertEquals("A2 A10", text("bookable({})"));
        assertEquals("A1 A2 A10", text("bookable({ permissions: [{ type: 'accessible', start: '2026-01-01', end: null }] })"));
        assertEquals("A2 A10 B4", text("bookable({ permissions: [{ type: 'electric', start: DAY, end: DAY }] })"));
        assertEquals("A2 A10", text("bookable({ permissions: [{ type: 'electric', start: '2026-01-01', end: '2026-12-23' }] })"));
        assertEquals("A2 A10", text("bookable({ permissions: [{ type: 'electric', start: '2026-12-25', end: null }] })"));
    }

    @Test
    void uneSeuleReservationALaFois() {
        assertEquals("", text("bookable({ reservations: [{ state: 'active' }] })"));
        assertEquals("", text("bookable({ reservations: [{ state: 'in_progress' }] })"));
        assertEquals("A2 A10", text("bookable({ reservations: [{ state: 'cancelled' }, { state: 'expired' }] })"));
    }

    @Test
    void tempsRestant() {
        assertEquals("14 min 05 s", text("remainingText('2026-12-24T10:14:05Z', Date.parse('2026-12-24T10:00:00Z'))"));
        assertEquals("", text("remainingText('2026-12-24T10:00:00Z', Date.parse('2026-12-24T10:00:00Z'))"));
        assertEquals("", text("remainingText(null, 0)"));
    }

    @Test
    void historiqueDuPlusRecentAuPlusAncienEtAnnulation() {
        assertEquals("new old", text("sortReservations([{ id: 'old', created_at: '2026-12-01T00:00:00Z' }, "
            + "{ id: 'new', created_at: '2026-12-02T00:00:00Z' }]).map((r) => r.id).join(' ')"));
        assertEquals("Active true", text("[describeReservation({ state: 'active' }).stateLabel, "
            + "describeReservation({ state: 'active' }).cancellable].join(' ')"));
        assertEquals("false", text("describeReservation({ state: 'in_progress' }).cancellable"));
    }
}
