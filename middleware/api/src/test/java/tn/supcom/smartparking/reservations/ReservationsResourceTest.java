package tn.supcom.smartparking.reservations;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import jakarta.json.Json;
import org.junit.jupiter.api.Test;
import tn.supcom.smartparking.JsonBody;
import tn.supcom.smartparking.core.exception.InvalidRequestException;
import tn.supcom.smartparking.core.model.ReservationState;

/** Reading of the body of {@code POST /api/reservations} and of the query parameters of the list (§2.8). */
class ReservationsResourceTest {

    @Test
    void theSpotIsReadFromTheBody() {
        assertEquals("B2", ReservationsResource.spotOf(JsonBody.readObject("{\"spot\": \"B2\"}")));
        assertEquals("B2", ReservationsResource.spotOf(JsonBody.readObject("{\"spot\": \" B2 \"}")));
    }

    @Test
    void aMissingOrEmptySpotIsRejected() {
        assertThrows(InvalidRequestException.class, () -> ReservationsResource.spotOf(Json.createObjectBuilder().build()));
        assertThrows(InvalidRequestException.class, () -> ReservationsResource.spotOf(JsonBody.readObject("{\"spot\": \"\"}")));
        assertThrows(InvalidRequestException.class, () -> ReservationsResource.spotOf(JsonBody.readObject("{\"spot\": null}")));
        assertThrows(InvalidRequestException.class, () -> ReservationsResource.spotOf(JsonBody.readObject("{\"spot\": 2}")));
    }

    @Test
    void theStatesOfTheContract() {
        assertEquals(ReservationState.ACTIVE, ReservationsResource.parseState("active"));
        assertEquals(ReservationState.IN_PROGRESS, ReservationsResource.parseState("in_progress"));
        assertEquals(ReservationState.CANCELLED, ReservationsResource.parseState("cancelled"));
        assertEquals(ReservationState.PAID, ReservationsResource.parseState("paid"));
    }

    @Test
    void noStateMeansEveryState() {
        assertNull(ReservationsResource.parseState(null));
        assertNull(ReservationsResource.parseState(" "));
    }

    @Test
    void anUnknownStateIsRejected() {
        assertThrows(InvalidRequestException.class, () -> ReservationsResource.parseState("annulee"));
        assertThrows(InvalidRequestException.class, () -> ReservationsResource.parseState("ACTIVE"));
    }

    @Test
    void theLimitIs20ByDefaultAnd100AtMost() {
        assertEquals(20, ReservationsResource.parseLimit(null));
        assertEquals(20, ReservationsResource.parseLimit(""));
        assertEquals(5, ReservationsResource.parseLimit("5"));
        assertEquals(100, ReservationsResource.parseLimit("100"));
        assertEquals(100, ReservationsResource.parseLimit("500"));
    }

    @Test
    void aLimitThatIsNotAPositiveWholeNumberIsRejected() {
        assertThrows(InvalidRequestException.class, () -> ReservationsResource.parseLimit("0"));
        assertThrows(InvalidRequestException.class, () -> ReservationsResource.parseLimit("-3"));
        assertThrows(InvalidRequestException.class, () -> ReservationsResource.parseLimit("dix"));
        assertThrows(InvalidRequestException.class, () -> ReservationsResource.parseLimit("2.5"));
    }
}
