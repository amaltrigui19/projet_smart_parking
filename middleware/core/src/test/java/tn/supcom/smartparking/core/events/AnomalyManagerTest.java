package tn.supcom.smartparking.core.events;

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
import java.util.Objects;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tn.supcom.smartparking.core.exception.InvalidRequestException;
import tn.supcom.smartparking.core.exception.NotFoundException;
import tn.supcom.smartparking.core.model.Event;
import tn.supcom.smartparking.core.model.EventSource;
import tn.supcom.smartparking.core.model.EventType;
import tn.supcom.smartparking.core.model.ForbiddenZone;
import tn.supcom.smartparking.core.model.Parking;
import tn.supcom.smartparking.core.model.Point;
import tn.supcom.smartparking.core.model.Spot;
import tn.supcom.smartparking.core.model.SpotState;
import tn.supcom.smartparking.core.model.SpotType;
import tn.supcom.smartparking.core.persistence.EventRepository;
import tn.supcom.smartparking.core.persistence.ParkingRepository;
import tn.supcom.smartparking.core.persistence.SpotRepository;

/** AnomalyManager with in-memory repositories: no MongoDB, no broker. */
class AnomalyManagerTest {

    private static final Instant NOW = Instant.parse("2026-11-30T09:00:00Z");
    private static final List<Point> SQUARE = List.of(new Point(0, 0), new Point(10, 0), new Point(10, 10));
    private static final String STRADDLING = "{\"type\":\"straddling\",\"spots\":[\"A3\",\"A4\"],\"ts\":\"2026-11-30T08:59:30Z\"}";

    private final InMemoryEvents events = new InMemoryEvents();
    private final InMemorySpots spots = new InMemorySpots();
    private final InMemoryParkings parkings = new InMemoryParkings();
    private final List<AnomalyDetected> sent = new ArrayList<>();
    private AnomalyManager manager;

    @BeforeEach
    void setUp() {
        for (String id : List.of("A3", "A4")) {
            spots.byId.put(id, new Spot(id, "P1", SpotType.STANDARD, 120, SQUARE, null, id, SpotState.FREE, null));
        }
        spots.byId.put("Z9", new Spot("Z9", "P2", SpotType.STANDARD, 120, SQUARE, null, null, SpotState.FREE, null));
        parkings.byId.put("P1", new Parking("P1", "Maquette", 1280, 720, 45, 30,
                List.of(new ForbiddenZone("allee1", SQUARE, null)), NOW));
        manager = new AnomalyManager(events, spots, parkings, "P1", Clock.fixed(NOW, ZoneOffset.UTC), sent::add);
    }

    @Test
    void straddlingIsSavedAndSentToTheOperators() {
        Event saved = manager.receive(STRADDLING).orElseThrow();

        assertEquals("evt_1", saved.id());
        assertEquals(List.of("A3", "A4"), saved.spotIds());
        assertEquals(EventSource.PI, saved.source());
        assertEquals(List.of(saved), events.saved);
        assertEquals(List.of(new AnomalyDetected(saved)), sent);
    }

    @Test
    void forbiddenZoneIsSaved() {
        Event saved = manager.receive("{\"type\":\"forbidden_zone\",\"zone\":\"allee1\"}").orElseThrow();

        assertEquals(EventType.FORBIDDEN_ZONE, saved.type());
        assertEquals("allee1", saved.zone());
        assertEquals(NOW, saved.start());
        assertEquals(1, sent.size());
    }

    @Test
    void sameMessageTwiceIsSavedOnce() {
        manager.receive(STRADDLING);
        Optional<Event> again = manager.receive(STRADDLING);

        assertTrue(again.isEmpty());
        assertEquals(1, events.saved.size());
        assertEquals(1, sent.size());
    }

    @Test
    void sameSpotsLaterIsANewAnomaly() {
        manager.receive(STRADDLING);
        manager.receive(STRADDLING.replace("08:59:30", "08:59:50"));

        assertEquals(2, events.saved.size());
    }

    @Test
    void unknownSpotIsRejected() {
        assertThrows(NotFoundException.class,
                () -> manager.receive("{\"type\":\"straddling\",\"spots\":[\"A3\",\"X1\"]}"));
        assertTrue(events.saved.isEmpty());
        assertTrue(sent.isEmpty());
    }

    @Test
    void spotOfAnotherParkingIsRejected() {
        assertThrows(NotFoundException.class,
                () -> manager.receive("{\"type\":\"straddling\",\"spots\":[\"A3\",\"Z9\"]}"));
    }

    @Test
    void unknownZoneIsRejected() {
        assertThrows(NotFoundException.class,
                () -> manager.receive("{\"type\":\"forbidden_zone\",\"zone\":\"sortie\"}"));
        assertTrue(events.saved.isEmpty());
    }

    @Test
    void zoneWithoutParkingIsRejected() {
        parkings.byId.clear();
        assertThrows(NotFoundException.class,
                () -> manager.receive("{\"type\":\"forbidden_zone\",\"zone\":\"allee1\"}"));
    }

    @Test
    void malformedMessageIsRejected() {
        assertThrows(InvalidRequestException.class, () -> manager.receive("{\"type\":\"overstay\",\"spots\":[\"A3\"]}"));
        assertTrue(sent.isEmpty());
    }

    private static final class InMemoryEvents implements EventRepository {
        final List<Event> saved = new ArrayList<>();

        @Override
        public Event create(Event event) {
            Event e = event.withId("evt_" + (saved.size() + 1));
            saved.add(e);
            return e;
        }

        @Override
        public Optional<Event> findById(String id) {
            return saved.stream().filter(e -> e.id().equals(id)).findFirst();
        }

        @Override
        public boolean exists(String parkingId, EventType type, List<String> spotIds, String zone, Instant start) {
            return saved.stream().anyMatch(e -> e.parkingId().equals(parkingId) && e.type() == type
                    && e.spotIds().equals(spotIds) && Objects.equals(e.zone(), zone) && e.start().equals(start));
        }

        @Override
        public List<Event> list(Boolean handled, EventType type, Instant from, Instant to, int limit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public long countUnhandled() {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<Event> markHandled(String id, boolean handled, String operatorId, String comment, Instant now) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean close(String id, Instant end) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class InMemorySpots implements SpotRepository {
        final Map<String, Spot> byId = new LinkedHashMap<>();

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
            throw new UnsupportedOperationException();
        }
    }

    private static final class InMemoryParkings implements ParkingRepository {
        final Map<String, Parking> byId = new LinkedHashMap<>();

        @Override
        public Optional<Parking> findById(String id) {
            return Optional.ofNullable(byId.get(id));
        }

        @Override
        public void save(Parking parking) {
            byId.put(parking.id(), parking);
        }
    }
}
