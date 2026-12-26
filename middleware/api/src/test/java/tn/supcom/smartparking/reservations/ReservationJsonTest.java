package tn.supcom.smartparking.reservations;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.json.JsonArray;
import jakarta.json.JsonObject;
import jakarta.json.JsonValue;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tn.supcom.smartparking.core.model.Payment;
import tn.supcom.smartparking.core.model.Reservation;
import tn.supcom.smartparking.core.model.ReservationState;

/** JSON of a reservation: exactly the fields of contract §2.8, read by the driver PWA. */
class ReservationJsonTest {

    private static final Instant CREATED = Instant.parse("2026-11-20T09:58:40.123Z");

    private static Reservation active() {
        return Reservation.create("u_6543a1f0aabbccddeeff0011", "B2", CREATED, 15).withId("r_7c21");
    }

    @Test
    void anActiveReservationHasTheFieldsOfThePostResponse() {
        JsonObject json = ReservationJson.reservation(active());
        assertEquals(Set.of("id", "spot", "state", "created_at", "expires_at", "start", "end", "amount", "payment"),
                json.keySet());
        assertEquals("r_7c21", json.getString("id"));
        assertEquals("B2", json.getString("spot"));
        assertEquals("active", json.getString("state"));
        assertEquals("2026-11-20T09:58:40Z", json.getString("created_at"));
        assertEquals("2026-11-20T10:13:40Z", json.getString("expires_at"));
        for (String empty : List.of("start", "end", "amount", "payment")) {
            assertEquals(JsonValue.NULL, json.get(empty), empty);
        }
    }

    @Test
    void theDriverIdIsNotSent() {
        assertFalse(ReservationJson.reservation(active()).containsKey("user"));
    }

    @Test
    void aStartedReservationHasItsStart() {
        JsonObject json = ReservationJson.reservation(active().withArrival(Instant.parse("2026-11-20T10:01:05Z")));
        assertEquals("in_progress", json.getString("state"));
        assertEquals("2026-11-20T10:01:05Z", json.getString("start"));
    }

    @Test
    void aPaidReservationHasItsAmountCurrencyAndPayment() {
        Reservation paid = new Reservation("r_7c21", "u_6543a1f0aabbccddeeff0011", "B2", ReservationState.PAID,
                CREATED, CREATED.plusSeconds(900), Instant.parse("2026-11-20T10:01:05Z"),
                Instant.parse("2026-11-20T11:20:30Z"), 2.25, "TND",
                new Payment("simulated", Instant.parse("2026-11-20T11:21:00Z"), "RECU-2026-000042"));
        JsonObject json = ReservationJson.reservation(paid);
        assertEquals(2.25, json.getJsonNumber("amount").doubleValue());
        assertEquals("TND", json.getString("currency"));
        JsonObject payment = json.getJsonObject("payment");
        assertEquals("simulated", payment.getString("method"));
        assertEquals("2026-11-20T11:21:00Z", payment.getString("paid_at"));
        assertEquals("RECU-2026-000042", payment.getString("receipt"));
    }

    @Test
    void theListIsABareArrayInTheGivenOrder() {
        JsonArray array = ReservationJson.list(List.of(active(), active().withId("r_0001")));
        assertEquals(2, array.size());
        assertEquals("r_0001", array.getJsonObject(1).getString("id"));
        assertTrue(ReservationJson.list(List.of()).isEmpty());
    }
}
