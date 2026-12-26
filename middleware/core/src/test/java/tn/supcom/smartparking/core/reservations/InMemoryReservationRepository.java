package tn.supcom.smartparking.core.reservations;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import tn.supcom.smartparking.core.model.Reservation;
import tn.supcom.smartparking.core.model.ReservationState;
import tn.supcom.smartparking.core.persistence.ReservationConflictException;
import tn.supcom.smartparking.core.persistence.ReservationRepository;

/**
 * In-memory {@link ReservationRepository} for the tests, with the same guarantees as MongoDB:
 * <ul>
 *   <li>one open reservation (active, in progress) per driver and per spot, checked atomically at each
 *       write, like the two partial unique indexes of {@code MongoReservationRepository};</li>
 *   <li>{@link #update} replaces a reservation only if its stored state is still the expected one.</li>
 * </ul>
 * {@link #blindChecks} makes the read methods miss the open reservations, to play the race where two
 * requests both pass the checks of the manager before either has written.
 */
public class InMemoryReservationRepository implements ReservationRepository {

    private final Map<String, Reservation> byId = new LinkedHashMap<>();
    private long nextId = 1;

    /** True: findOpenByUser and findOpenBySpot see nothing (two requests checked at the same time). */
    public volatile boolean blindChecks;

    /** Number of successful {@link #update} calls. */
    public int updates;

    @Override
    public synchronized Reservation create(Reservation r) {
        checkConflicts(r, null);
        String id = String.format("r_%024x", nextId++);
        Reservation saved = r.withId(id);
        byId.put(id, saved);
        return saved;
    }

    @Override
    public synchronized Optional<Reservation> findById(String id) {
        return Optional.ofNullable(byId.get(id));
    }

    @Override
    public synchronized List<Reservation> list(String userId, ReservationState state, int limit) {
        List<Reservation> all = new ArrayList<>(byId.values());
        Collections.reverse(all);   // newest written first when created_at is equal
        return all.stream()
                .filter(r -> userId == null || r.userId().equals(userId))
                .filter(r -> state == null || r.state() == state)
                .sorted(Comparator.comparing(Reservation::createdAt).reversed())
                .limit(Math.max(1, Math.min(MAX_LIMIT, limit)))
                .toList();
    }

    @Override
    public synchronized Optional<Reservation> findOpenByUser(String userId) {
        if (blindChecks) return Optional.empty();
        return byId.values().stream().filter(r -> r.state().isOpen() && r.userId().equals(userId)).findFirst();
    }

    @Override
    public synchronized Optional<Reservation> findOpenBySpot(String spotId) {
        if (blindChecks) return Optional.empty();
        return byId.values().stream().filter(r -> r.state().isOpen() && r.spotId().equals(spotId)).findFirst();
    }

    @Override
    public synchronized List<Reservation> findOpen() {
        return byId.values().stream().filter(r -> r.state().isOpen()).toList();
    }

    @Override
    public synchronized boolean update(Reservation r, ReservationState expectedState) {
        Reservation stored = byId.get(r.id());
        if (stored == null || stored.state() != expectedState) {
            return false;
        }
        checkConflicts(r, r.id());
        byId.put(r.id(), r);
        updates++;
        return true;
    }

    /** What the partial unique indexes refuse: a second open reservation for the driver or the spot. */
    private void checkConflicts(Reservation r, String ignoredId) {
        if (!r.state().isOpen()) {
            return;
        }
        for (Reservation other : byId.values()) {
            if (other.id().equals(ignoredId) || !other.state().isOpen()) continue;
            if (other.userId().equals(r.userId())) {
                throw new ReservationConflictException(ReservationConflictException.Reason.USER);
            }
            if (other.spotId().equals(r.spotId())) {
                throw new ReservationConflictException(ReservationConflictException.Reason.SPOT);
            }
        }
    }
}
