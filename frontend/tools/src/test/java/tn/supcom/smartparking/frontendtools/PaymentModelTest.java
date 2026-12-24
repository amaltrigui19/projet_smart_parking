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
 * Teste le vrai fichier frontend/front-office/js/payment-model.js (contrat §2.8, paiement simulé du
 * sprint 7) via GraalVM JS. reservations-model.js est chargé d'abord : payment-model.js y prend
 * STATE_LABELS et formatDate.
 */
class PaymentModelTest {

    private static final Path RESERVATIONS_MODEL = Path.of("..", "front-office", "js", "reservations-model.js");
    private static final Path JS_FILE = Path.of("..", "front-office", "js", "payment-model.js");

    private Context ctx;

    @BeforeEach
    void setUp() throws IOException {
        ctx = FrontendScripts.newJsContext();
        FrontendScripts.load(ctx, RESERVATIONS_MODEL);
        FrontendScripts.load(ctx, JS_FILE);
        FrontendScripts.exposeOnGlobal(ctx, "STATE_LABELS", "PAYABLE_STATES", "HISTORY_FILTERS");
        // L'exemple du contrat §2.8 : arrivée 10:01:05, départ 11:20:30, 2,25 TND au tarif de 1,5 TND/h.
        ctx.eval("js", """
            globalThis.DONE = {
              id: 'r_7c21', spot: 'B2', state: 'completed',
              created_at: '2026-11-20T09:58:40Z', expires_at: '2026-11-20T10:13:40Z',
              start: '2026-11-20T10:01:05Z', end: '2026-11-20T11:20:30Z',
              amount: null, currency: 'TND', payment: null,
            };
            globalThis.PAID = {
              ...DONE, state: 'paid', amount: 2.25,
              payment: { method: 'simulated', paid_at: '2026-11-20T11:21:00Z', receipt: 'RECU-2026-000042' },
            };
            globalThis.ACTIVE = {
              id: 'r_1', spot: 'A2', state: 'active', created_at: '2026-11-20T09:58:40Z',
              start: null, end: null, amount: null, payment: null,
            };
            """);
    }

    @AfterEach
    void tearDown() {
        ctx.close();
    }

    private String text(String expr) {
        return ctx.eval("js", "String(" + expr + ")").asString();
    }

    private boolean bool(String expr) {
        return ctx.eval("js", expr).asBoolean();
    }

    @Test
    void seulesLesReservationsCommenceesSontPayables() {
        assertTrue(bool("isPayable(DONE)"));
        assertTrue(bool("isPayable({ ...DONE, state: 'in_progress' })"));
        assertTrue(bool("!isPayable(ACTIVE) && !isPayable(PAID)"));
        assertTrue(bool("!isPayable({ ...DONE, state: 'cancelled' }) && !isPayable({ ...DONE, state: 'expired' })"));
    }

    @Test
    void chaqueRefusEstExpliqueEnUnePhrase() {
        assertTrue(text("refusalReason(ACTIVE)").contains("pas encore arrivée"));
        assertTrue(text("refusalReason(PAID)").contains("déjà payée"));
        assertEquals("", text("refusalReason(DONE)"));
    }

    @Test
    void dureeDuStationnementEnMinutes() {
        assertEquals("79", text("durationMinutes(DONE)"));
        // Voiture encore là : la durée est comptée jusqu'à maintenant.
        assertEquals("30", text("durationMinutes({ ...DONE, state: 'in_progress', end: null },"
            + " Date.parse('2026-11-20T10:31:05Z'))"));
        assertEquals("null", text("durationMinutes(ACTIVE)"));
    }

    @Test
    void quartsDHeureArrondisVersLeHautAvecUnMinimum() {
        assertEquals("1", text("billedQuarters(0)"));
        assertEquals("1", text("billedQuarters(14)"));
        assertEquals("1", text("billedQuarters(15)"));
        assertEquals("2", text("billedQuarters(16)"));
        assertEquals("6", text("billedQuarters(79)"));
    }

    @Test
    void montantDeLExempleDuContrat() {
        assertEquals("2.25", text("estimateAmount(79, 1.5)"));
        assertEquals("0.38", text("estimateAmount(2, 1.5)"));   // un quart d'heure au minimum
        // Sans le tarif (le conducteur ne lit pas /api/config/settings) : aucun montant deviné.
        assertEquals("null", text("estimateAmount(79, null)"));
    }

    @Test
    void montantsEtDureesLisibles() {
        assertEquals("2,25 TND", text("formatMoney(2.25)"));
        assertEquals("1,50 EUR", text("formatMoney(1.5, 'EUR')"));
        assertEquals("", text("formatMoney(null)"));
        assertEquals("45 min", text("formatDuration(45)"));
        assertEquals("1 h 19", text("formatDuration(79)"));
        assertEquals("2 h", text("formatDuration(120)"));
    }

    @Test
    void ecranDePaiementAvantEtApresLePaiement() {
        assertTrue(bool("describePayment(DONE).payable && !describePayment(DONE).paid"));
        assertEquals("1 h 19", text("describePayment(DONE).durationText"));
        assertEquals("", text("describePayment(DONE).amountText"));   // montant connu seulement au paiement

        assertTrue(bool("describePayment(PAID).paid"));
        assertEquals("2,25 TND", text("describePayment(PAID).amountText"));
        assertEquals("RECU-2026-000042", text("describePayment(PAID).receipt"));
    }

    @Test
    void filtresDeLHistorique() {
        ctx.eval("js", "globalThis.ALL = [DONE, PAID, ACTIVE, { ...DONE, state: 'cancelled' }];");
        assertEquals("4", text("filterReservations(ALL, 'all').length"));
        assertEquals("r_7c21", text("filterReservations(ALL, 'to_pay').map((r) => r.id).join(' ')"));
        assertEquals("1", text("filterReservations(ALL, 'paid').length"));
        assertEquals("1", text("filterReservations(ALL, 'closed').length"));
        // Filtre inconnu : on montre tout plutôt que rien.
        assertEquals("4", text("filterReservations(ALL, 'inconnu').length"));
    }

    @Test
    void totauxDeLHistorique() {
        ctx.eval("js", "globalThis.SUMS = totals([DONE, PAID, { ...PAID, id: 'r_2', amount: 1.5 }]);");
        assertEquals("2", text("SUMS.paidCount"));
        assertEquals("1", text("SUMS.toPayCount"));
        assertEquals("3,75 TND", text("SUMS.amountText"));
    }

    @Test
    void uneLigneDHistoriqueParReservation() {
        ctx.eval("js", "globalThis.ROW = historyRow(PAID);");
        assertEquals("B2", text("ROW.spot"));
        assertEquals("Payée", text("ROW.stateLabel"));
        assertEquals("2,25 TND", text("ROW.amountText"));
        assertTrue(bool("ROW.paid && !ROW.payable"));
    }
}
