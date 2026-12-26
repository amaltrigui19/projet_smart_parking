package tn.supcom.smartparking.core.spots;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tn.supcom.smartparking.core.exception.InvalidRequestException;
import tn.supcom.smartparking.core.exception.NotFoundException;
import tn.supcom.smartparking.core.model.Parking;
import tn.supcom.smartparking.core.model.Point;
import tn.supcom.smartparking.core.model.Reservation;
import tn.supcom.smartparking.core.model.ReservationState;
import tn.supcom.smartparking.core.model.Spot;
import tn.supcom.smartparking.core.model.SpotState;
import tn.supcom.smartparking.core.model.SpotType;
import tn.supcom.smartparking.core.persistence.ParkingRepository;
import tn.supcom.smartparking.core.persistence.SpotRepository;
import tn.supcom.smartparking.core.reservations.InMemoryReservationRepository;
import tn.supcom.smartparking.core.reservations.ReservationManager;

/** MQTT spot states (contract §5.1) with a real SpotManager on in-memory repositories: no broker, no MongoDB. */
class SpotStateHandlerTest {

    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");
    private static final Instant EARLIER = Instant.parse("2026-12-01T08:00:00Z");
    private static final List<Point> SQUARE = List.of(new Point(0, 0), new Point(10, 0), new Point(10, 10));

    private final InMemorySpots spots = new InMemorySpots();
    private final InMemoryReservationRepository reservations = new InMemoryReservationRepository();
    private Reservation onB3;
    private final List<SpotStateChanged> sent = new ArrayList<>();
    private SpotStateHandler handler;

    @BeforeEach
    void setUp() {
        spots.save(spot("A3", "P1", SpotState.FREE, EARLIER));
        spots.save(spot("B3", "P1", SpotState.FREE, EARLIER));
        spots.save(spot("Z9", "P2", SpotState.FREE, EARLIER));
        onB3 = reservations.create(Reservation.create("u_6543a1f0aabbccddeeff0011", "B3", NOW.minusSeconds(120), 15));
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        SpotManager manager = new SpotManager(spots, reservations, new NoParkings(), "P1", clock, sent::add);
        ReservationManager reservationManager = new ReservationManager(reservations, null, manager, 15, clock);
        handler = new SpotStateHandler(manager, spots, reservationManager, "P1", clock);
    }

    private static Spot spot(String id, String parking, SpotState state, Instant since) {
        return new Spot(id, parking, SpotType.STANDARD, 120, SQUARE, null, id, state, since);
    }

    private SpotStateHandler.Outcome receive(String spot, String payload) {
        return handler.receive("parking/P1/spots/" + spot, payload);
    }

    @Test
    void topicFilterOfTheParking() {
        assertEquals("parking/P1/spots/+", handler.topicFilter());
    }

    @Test
    void validMessageUpdatesTheSpotAndNotifies() {
        SpotStateHandler.Outcome outcome =
                receive("A3", "{\"spot\":\"A3\",\"state\":\"occupied\",\"since\":\"2026-12-01T09:58:00Z\"}");

        assertEquals(SpotStateHandler.Outcome.UPDATED, outcome);
        Spot a3 = spots.findById("A3").orElseThrow();
        assertEquals(SpotState.OCCUPIED, a3.state());
        assertEquals(Instant.parse("2026-12-01T09:58:00Z"), a3.since());
        assertEquals(List.of(new SpotStateChanged("A3", SpotState.OCCUPIED, Instant.parse("2026-12-01T09:58:00Z"))), sent);
    }

    @Test
    void sameStateIsIgnored() {
        // retained message sent again after a reconnection: no write, no push, since kept
        SpotStateHandler.Outcome outcome =
                receive("A3", "{\"spot\":\"A3\",\"state\":\"free\",\"since\":\"2026-12-01T09:59:00Z\"}");

        assertEquals(SpotStateHandler.Outcome.UNCHANGED, outcome);
        assertEquals(EARLIER, spots.findById("A3").orElseThrow().since());
        assertEquals(0, spots.writes);
        assertTrue(sent.isEmpty());
    }

    @Test
    void missingOrInvalidSinceUsesTheTimeOfReception() {
        receive("A3", "{\"spot\":\"A3\",\"state\":\"occupied\"}");
        assertEquals(NOW, spots.findById("A3").orElseThrow().since());

        receive("A3", "{\"spot\":\"A3\",\"state\":\"free\",\"since\":\"hier\"}");
        assertEquals(NOW, spots.findById("A3").orElseThrow().since());
        assertEquals(SpotState.FREE, spots.findById("A3").orElseThrow().state());
    }

    @Test
    void freeSpotWithOpenReservationIsPushedAsReserved() {
        spots.save(spot("B3", "P1", SpotState.OCCUPIED, EARLIER));
        spots.writes = 0;

        receive("B3", "{\"spot\":\"B3\",\"state\":\"free\",\"since\":\"2026-12-01T09:59:00Z\"}");

        assertEquals(SpotState.FREE, spots.findById("B3").orElseThrow().state());     // stored: physical state
        assertEquals(SpotState.RESERVED, sent.get(0).state());                          // displayed: reserved
    }

    @Test
    void arrivalOnAReservedSpotStartsTheReservation() {
        receive("B3", "{\"spot\":\"B3\",\"state\":\"occupied\",\"since\":\"2026-12-01T09:59:30Z\"}");

        Reservation started = reservations.findById(onB3.id()).orElseThrow();
        assertEquals(ReservationState.IN_PROGRESS, started.state());
        assertEquals(Instant.parse("2026-12-01T09:59:30Z"), started.start());   // start = since of the message
        assertEquals(List.of(new SpotStateChanged("B3", SpotState.OCCUPIED, Instant.parse("2026-12-01T09:59:30Z"))),
                sent);
    }

    @Test
    void arrivalWithoutReservationChangesNoReservation() {
        receive("A3", "{\"spot\":\"A3\",\"state\":\"occupied\",\"since\":\"2026-12-01T09:58:00Z\"}");

        assertEquals(0, reservations.updates);
        assertEquals(ReservationState.ACTIVE, reservations.findById(onB3.id()).orElseThrow().state());
    }

    @Test
    void freeMessageDoesNotTouchTheReservation() {
        spots.save(spot("B3", "P1", SpotState.OCCUPIED, EARLIER));
        receive("B3", "{\"spot\":\"B3\",\"state\":\"free\",\"since\":\"2026-12-01T09:59:00Z\"}");

        assertEquals(0, reservations.updates);
        assertEquals(ReservationState.ACTIVE, reservations.findById(onB3.id()).orElseThrow().state());
    }

    @Test
    void invalidJsonIsRejected() {
        assertThrows(InvalidRequestException.class, () -> receive("A3", "{\"spot\":\"A3\","));
        assertThrows(InvalidRequestException.class, () -> receive("A3", "[\"A3\"]"));
        assertThrows(InvalidRequestException.class, () -> receive("A3", ""));
        assertUntouched();
    }

    @Test
    void unknownStateIsRejected() {
        assertThrows(InvalidRequestException.class, () -> receive("A3", "{\"spot\":\"A3\",\"state\":\"parked\"}"));
        // reserved is computed by the server, never sent by the Pi
        assertThrows(InvalidRequestException.class, () -> receive("A3", "{\"spot\":\"A3\",\"state\":\"reserved\"}"));
        assertThrows(InvalidRequestException.class, () -> receive("A3", "{\"spot\":\"A3\",\"state\":1}"));
        assertThrows(InvalidRequestException.class, () -> receive("A3", "{\"spot\":\"A3\"}"));
        assertUntouched();
    }

    @Test
    void topicAndSpotMustMatch() {
        assertThrows(InvalidRequestException.class, () -> receive("A4", "{\"spot\":\"A3\",\"state\":\"occupied\"}"));
        assertThrows(InvalidRequestException.class, () -> receive("A3", "{\"state\":\"occupied\"}"));
        assertThrows(InvalidRequestException.class,
                () -> handler.receive("parking/P2/spots/A3", "{\"spot\":\"A3\",\"state\":\"occupied\"}"));
        assertUntouched();
    }

    @Test
    void unknownSpotIsRejected() {
        assertThrows(NotFoundException.class, () -> receive("C9", "{\"spot\":\"C9\",\"state\":\"occupied\"}"));
        // a spot of another parking is unknown here
        assertThrows(NotFoundException.class, () -> receive("Z9", "{\"spot\":\"Z9\",\"state\":\"occupied\"}"));
        assertUntouched();
    }

    @Test
    void handleNeverThrows() {
        handler.handle("parking/P1/spots/A3", "pas du json");
        handler.handle("parking/P1/spots/C9", "{\"spot\":\"C9\",\"state\":\"occupied\"}");
        assertUntouched();

        handler.handle("parking/P1/spots/A3", "{\"spot\":\"A3\",\"state\":\"occupied\"}");
        assertEquals(SpotState.OCCUPIED, spots.findById("A3").orElseThrow().state());
    }

    private void assertUntouched() {
        assertEquals(0, spots.writes);
        assertTrue(sent.isEmpty());
    }

    private static final class InMemorySpots implements SpotRepository {
        private final Map<String, Spot> byId = new LinkedHashMap<>();
        int writes;

        @Override
        public List<Spot> findByParking(String parkingId) {
            return byId.values().stream().filter(s -> s.parkingId().equals(parkingId)).toList();
        }

        @Override
        public Optional<Spot> findById(String id) {
            return Optional.ofNullable(byId.get(id));
        }

        @Override
        public void save(Spot spot) {
            byId.put(spot.id(), spot);
        }

        @Override
        public void replacePolygons(String parkingId, List<Spot> list) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean updateState(String id, SpotState state, Instant since) {
            Spot s = byId.get(id);
            if (s == null) {
                return false;
            }
            writes++;
            byId.put(id, new Spot(s.id(), s.parkingId(), s.type(), s.maxDurationMin(), s.polygon(),
                    s.planRect(), s.graphNode(), state, since));
            return true;
        }
    }

    private static final class NoParkings implements ParkingRepository {
        @Override
        public Optional<Parking> findById(String id) {
            return Optional.empty();
        }

        @Override
        public void save(Parking parking) {
            throw new UnsupportedOperationException();
        }
    }

}
