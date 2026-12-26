package tn.supcom.smartparking.core.reservations;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tn.supcom.smartparking.core.exception.BusinessException;
import tn.supcom.smartparking.core.exception.ConflictException;
import tn.supcom.smartparking.core.exception.ForbiddenException;
import tn.supcom.smartparking.core.exception.NotFoundException;
import tn.supcom.smartparking.core.model.Parking;
import tn.supcom.smartparking.core.model.Permission;
import tn.supcom.smartparking.core.model.PermissionType;
import tn.supcom.smartparking.core.model.Point;
import tn.supcom.smartparking.core.model.Reservation;
import tn.supcom.smartparking.core.model.ReservationState;
import tn.supcom.smartparking.core.model.Spot;
import tn.supcom.smartparking.core.model.SpotState;
import tn.supcom.smartparking.core.model.SpotType;
import tn.supcom.smartparking.core.persistence.ParkingRepository;
import tn.supcom.smartparking.core.persistence.PermissionRepository;
import tn.supcom.smartparking.core.persistence.SpotRepository;
import tn.supcom.smartparking.core.spots.SpotManager;
import tn.supcom.smartparking.core.spots.SpotStateChanged;

/** Reservation rules (contract §2.8) with a real SpotManager on in-memory repositories: no MongoDB. */
class ReservationManagerTest {

    private static final Instant NOW = Instant.parse("2026-12-09T10:00:00Z");
    private static final List<Point> SQUARE = List.of(new Point(0, 0), new Point(10, 0), new Point(10, 10));
    private static final String ALICE = "u_6543a1f0aabbccddeeff0011";
    private static final String BOB = "u_6543a1f0aabbccddeeff0022";

    private final InMemorySpots spots = new InMemorySpots();
    private InMemoryReservationRepository reservations;
    private final InMemoryPermissions permissions = new InMemoryPermissions();
    private final List<SpotStateChanged> sent = Collections.synchronizedList(new ArrayList<>());
    private SpotManager spotManager;
    private ReservationManager manager;

    @BeforeEach
    void setUp() {
        reservations = new InMemoryReservationRepository();
        sent.clear();
        spots.save(spot("A1", SpotType.ACCESSIBLE, SpotState.FREE));
        spots.save(spot("A2", SpotType.STANDARD, SpotState.OCCUPIED));
        spots.save(spot("B2", SpotType.STANDARD, SpotState.FREE));
        spots.save(spot("B3", SpotType.STANDARD, SpotState.FREE));
        spots.save(spot("B4", SpotType.ELECTRIC, SpotState.FREE));
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        spotManager = new SpotManager(spots, reservations, new NoParkings(), "P1", clock, sent::add);
        manager = new ReservationManager(reservations, permissions, spotManager, 15, clock);
    }

    private static Spot spot(String id, SpotType type, SpotState state) {
        return new Spot(id, "P1", type, 120, SQUARE, null, id, state, NOW.minusSeconds(3600));
    }

    private static String code(BusinessException e) {
        return e.code();
    }

    // ---------- POST /api/reservations ----------

    @Test
    void bookingAFreeSpotCreatesAnActiveReservationForTheTimeout() {
        Reservation r = manager.create(ALICE, "B2");
        assertTrue(r.id().startsWith("r_"));
        assertEquals(ReservationState.ACTIVE, r.state());
        assertEquals(NOW, r.createdAt());
        assertEquals(NOW.plusSeconds(15 * 60), r.expiresAt());
        assertNull(r.start());
        assertNull(r.end());
        assertNull(r.amount());
        assertNull(r.payment());
    }

    @Test
    void theBookedSpotIsShownAndPushedReservedSinceTheBooking() {
        manager.create(ALICE, "B2");
        assertEquals(SpotState.RESERVED, spotManager.get("B2").state());
        assertEquals(List.of(new SpotStateChanged("B2", SpotState.RESERVED, NOW)), sent);
        // Nothing is written on the spot itself: the Pi state stays free
        assertEquals(SpotState.FREE, spots.findById("B2").orElseThrow().state());
    }

    @Test
    void anUnknownSpotIsNotFound() {
        assertThrows(NotFoundException.class, () -> manager.create(ALICE, "X9"));
        assertTrue(sent.isEmpty());
    }

    @Test
    void anOccupiedSpotIsUnavailable() {
        ConflictException e = assertThrows(ConflictException.class, () -> manager.create(ALICE, "A2"));
        assertEquals("spot_unavailable", code(e));
    }

    @Test
    void aSpotReservedByAnotherDriverIsUnavailable() {
        manager.create(ALICE, "B2");
        ConflictException e = assertThrows(ConflictException.class, () -> manager.create(BOB, "B2"));
        assertEquals("spot_unavailable", code(e));
    }

    @Test
    void aDriverHasOneOpenReservationAtMost() {
        manager.create(ALICE, "B2");
        ConflictException e = assertThrows(ConflictException.class, () -> manager.create(ALICE, "B3"));
        assertEquals("reservation_already_active", code(e));
    }

    @Test
    void aReservationInProgressAlsoCountsAsOpen() {
        manager.create(ALICE, "B2");
        manager.arrive("B2", NOW);
        ConflictException e = assertThrows(ConflictException.class, () -> manager.create(ALICE, "B3"));
        assertEquals("reservation_already_active", code(e));
    }

    @Test
    void aSpecialSpotNeedsAPermissionInForce() {
        ForbiddenException e = assertThrows(ForbiddenException.class, () -> manager.create(ALICE, "A1"));
        assertEquals("permission_required", code(e));
        assertEquals("permission_required",
                code(assertThrows(ForbiddenException.class, () -> manager.create(ALICE, "B4"))));
        // An expired permission is not enough
        permissions.add(ALICE, PermissionType.ACCESSIBLE, NOW.minusSeconds(7200), NOW.minusSeconds(60));
        assertThrows(ForbiddenException.class, () -> manager.create(ALICE, "A1"));
    }

    @Test
    void withThePermissionTheSpecialSpotCanBeBooked() {
        permissions.add(ALICE, PermissionType.ELECTRIC, NOW.minusSeconds(60), null);
        assertEquals("B4", manager.create(ALICE, "B4").spotId());
    }

    @Test
    void afterACancellationTheSpotAndTheDriverAreFreeAgain() {
        Reservation r = manager.create(ALICE, "B2");
        manager.cancel(ALICE, r.id());
        assertEquals("B2", manager.create(BOB, "B2").spotId());
        assertEquals("B3", manager.create(ALICE, "B3").spotId());
    }

    // ---------- Concurrency ----------

    @Test
    void whenTheChecksRaceTheDatabaseRefusesTheSecondBookingOfTheSpot() {
        manager.create(ALICE, "B2");
        reservations.blindChecks = true;   // Bob's request checked before Alice's was written
        ConflictException e = assertThrows(ConflictException.class, () -> manager.create(BOB, "B2"));
        assertEquals("spot_unavailable", code(e));
    }

    @Test
    void whenTheChecksRaceTheDatabaseRefusesASecondReservationOfTheDriver() {
        manager.create(ALICE, "B2");
        reservations.blindChecks = true;
        ConflictException e = assertThrows(ConflictException.class, () -> manager.create(ALICE, "B3"));
        assertEquals("reservation_already_active", code(e));
    }

    @Test
    void twoDriversBookingTheSameSpotAtTheSameTimeGetOneReservation() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            for (int round = 0; round < 50; round++) {
                setUp();
                CountDownLatch start = new CountDownLatch(1);
                List<Future<String>> results = new ArrayList<>();
                for (int i = 0; i < 8; i++) {
                    String driver = String.format("u_6543a1f0aabbccddeeff%04d", i);
                    Callable<String> booking = () -> {
                        start.await();
                        try {
                            return manager.create(driver, "B2").id();
                        } catch (ConflictException e) {
                            return e.code();
                        }
                    };
                    results.add(pool.submit(booking));
                }
                start.countDown();
                List<String> outcomes = new ArrayList<>();
                for (Future<String> f : results) {
                    outcomes.add(f.get(10, TimeUnit.SECONDS));
                }
                assertEquals(1, outcomes.stream().filter(o -> o.startsWith("r_")).count(), outcomes::toString);
                assertEquals(7, outcomes.stream().filter("spot_unavailable"::equals).count(), outcomes::toString);
                assertEquals(1, reservations.findOpen().size());
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // ---------- DELETE /api/reservations/{id} ----------

    @Test
    void cancellingKeepsTheReservationInTheHistoryAndFreesTheSpot() {
        Reservation r = manager.create(ALICE, "B2");
        sent.clear();
        Reservation cancelled = manager.cancel(ALICE, r.id());
        assertEquals(ReservationState.CANCELLED, cancelled.state());
        assertEquals(ReservationState.CANCELLED, reservations.findById(r.id()).orElseThrow().state());
        assertEquals(SpotState.FREE, spotManager.get("B2").state());
        assertEquals(SpotState.FREE, sent.get(0).state());
    }

    @Test
    void theReservationOfAnotherDriverIsNotFound() {
        Reservation r = manager.create(ALICE, "B2");
        assertThrows(NotFoundException.class, () -> manager.cancel(BOB, r.id()));
        assertEquals(ReservationState.ACTIVE, reservations.findById(r.id()).orElseThrow().state());
    }

    @Test
    void anUnknownReservationIsNotFound() {
        assertThrows(NotFoundException.class, () -> manager.cancel(ALICE, "r_000000000000000000000999"));
        assertThrows(NotFoundException.class, () -> manager.cancel(ALICE, null));
    }

    @Test
    void onlyAnActiveReservationCanBeCancelled() {
        Reservation r = manager.create(ALICE, "B2");
        manager.cancel(ALICE, r.id());
        ConflictException again = assertThrows(ConflictException.class, () -> manager.cancel(ALICE, r.id()));
        assertEquals("cancellation_not_allowed", code(again));

        Reservation started = manager.create(ALICE, "B3");
        manager.arrive("B3", NOW);
        ConflictException inProgress = assertThrows(ConflictException.class, () -> manager.cancel(ALICE, started.id()));
        assertEquals("cancellation_not_allowed", code(inProgress));
    }

    @Test
    void aCancellationLosingTheRaceAgainstTheArrivalIsRefused() {
        Reservation r = manager.create(ALICE, "B2");
        // The car arrives between the read of the cancellation and its conditional update
        reservations.update(r.withArrival(NOW), ReservationState.ACTIVE);
        ConflictException e = assertThrows(ConflictException.class,
                () -> manager.cancel(ALICE, r.id()));
        assertEquals("cancellation_not_allowed", code(e));
        assertEquals(ReservationState.IN_PROGRESS, reservations.findById(r.id()).orElseThrow().state());
    }

    // ---------- GET /api/reservations and /{id} ----------

    @Test
    void aDriverOnlySeesTheirOwnReservations() {
        Reservation mine = manager.create(ALICE, "B2");
        Reservation theirs = manager.create(BOB, "B3");
        assertEquals(List.of(mine), manager.list(ALICE, null, 20));
        assertEquals(mine, manager.get(ALICE, mine.id()));
        assertThrows(NotFoundException.class, () -> manager.get(ALICE, theirs.id()));
    }

    @Test
    void theOperatorSeesEveryReservationAndCanFilter() {
        Reservation a = manager.create(ALICE, "B2");
        Reservation b = manager.create(BOB, "B3");
        manager.cancel(ALICE, a.id());
        assertEquals(2, manager.list(null, null, 20).size());
        assertEquals(List.of(b), manager.list(BOB, null, 20));
        assertEquals(List.of(a.withState(ReservationState.CANCELLED)),
                manager.list(null, ReservationState.CANCELLED, 20));
        assertEquals(1, manager.list(null, null, 1).size());
        assertEquals(b, manager.get(null, b.id()));
    }

    // ---------- Arrival (MQTT "occupied") ----------

    @Test
    void anArrivalOnTheReservedSpotStartsTheReservation() {
        Reservation r = manager.create(ALICE, "B2");
        Instant since = NOW.plusSeconds(300);
        assertTrue(manager.arrive("B2", since));
        Reservation started = reservations.findById(r.id()).orElseThrow();
        assertEquals(ReservationState.IN_PROGRESS, started.state());
        assertEquals(since, started.start());
        assertNull(started.end());
    }

    @Test
    void anArrivalWithoutReservationChangesNothing() {
        assertFalse(manager.arrive("B3", NOW));
        assertEquals(0, reservations.updates);
    }

    @Test
    void aSecondArrivalDoesNotRestartTheReservation() {
        Reservation r = manager.create(ALICE, "B2");
        manager.arrive("B2", NOW.plusSeconds(60));
        assertFalse(manager.arrive("B2", NOW.plusSeconds(600)));
        assertEquals(NOW.plusSeconds(60), reservations.findById(r.id()).orElseThrow().start());
    }

    @Test
    void anArrivalAfterACancellationChangesNothing() {
        Reservation r = manager.create(ALICE, "B2");
        manager.cancel(ALICE, r.id());
        assertFalse(manager.arrive("B2", NOW));
        assertEquals(ReservationState.CANCELLED, reservations.findById(r.id()).orElseThrow().state());
    }

    @Test
    void aFreeSpotWhoseReservationIsInProgressIsShownFree() {
        manager.create(ALICE, "B2");
        manager.arrive("B2", NOW);
        // The car left (completed comes at sprint 7): the spot must not look reserved for someone
        assertEquals(SpotState.FREE, spotManager.get("B2").state());
    }

    // ---------- In-memory repositories ----------

    private static final class InMemorySpots implements SpotRepository {
        private final Map<String, Spot> byId = new LinkedHashMap<>();

        @Override
        public List<Spot> findByParking(String parkingId) {
            return byId.values().stream().filter(s -> s.parkingId().equals(parkingId))
                    .sorted(Comparator.comparing(Spot::id)).toList();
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

    private static final class InMemoryPermissions implements PermissionRepository {
        private final List<Permission> all = new ArrayList<>();

        void add(String userId, PermissionType type, Instant start, Instant end) {
            all.add(new Permission("perm_" + all.size(), userId, type, start, end, "u_operator"));
        }

        @Override
        public Permission create(Permission permission) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<Permission> findByUser(String userId) {
            return all.stream().filter(p -> p.userId().equals(userId)).toList();
        }

        @Override
        public boolean hasValid(String userId, PermissionType type, Instant instant) {
            return all.stream().anyMatch(p -> p.userId().equals(userId) && p.type() == type && p.isValidAt(instant));
        }

        @Override
        public boolean delete(String userId, String id) {
            throw new UnsupportedOperationException();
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
