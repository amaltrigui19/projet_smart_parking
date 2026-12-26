package tn.supcom.smartparking.core.reservations;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.logging.Logger;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import tn.supcom.smartparking.core.exception.ConflictException;
import tn.supcom.smartparking.core.exception.ForbiddenException;
import tn.supcom.smartparking.core.exception.NotFoundException;
import tn.supcom.smartparking.core.model.PermissionType;
import tn.supcom.smartparking.core.model.Reservation;
import tn.supcom.smartparking.core.model.ReservationState;
import tn.supcom.smartparking.core.model.SpotState;
import tn.supcom.smartparking.core.model.SpotType;
import tn.supcom.smartparking.core.persistence.PermissionRepository;
import tn.supcom.smartparking.core.persistence.ReservationConflictException;
import tn.supcom.smartparking.core.persistence.ReservationRepository;
import tn.supcom.smartparking.core.spots.SpotManager;
import tn.supcom.smartparking.core.spots.SpotView;

/**
 * Business rules of the reservations, sprint 6 (contract §2.8): book a free spot, cancel, read the history,
 * and the arrival of the car on its reserved spot. The REST resource only delegates here.
 *
 * <p><b>Two drivers on the same spot.</b> The checks below (spot free, no open reservation yet) only give
 * a clear answer in the usual case. The guarantee comes from MongoDB: two partial unique indexes on the
 * open states refuse a second open reservation for the same spot or the same driver, atomically
 * ({@link tn.supcom.smartparking.core.persistence.MongoReservationRepository}). The refusal is turned into
 * the contract codes {@code spot_unavailable} and {@code reservation_already_active}.
 *
 * <p>A spot is never written "reserved": the Pi keeps writing free/occupied, and {@link SpotManager}
 * shows a free spot with an active reservation as "reserved". A MQTT message cannot erase a reservation.
 *
 * <p>Not here (sprint 7, Eya): payment, "completed" when the car leaves, "expired" after the timeout.
 */
@ApplicationScoped
public class ReservationManager {

    private static final Logger LOG = Logger.getLogger(ReservationManager.class.getName());

    /** Contract §2.8: 20 reservations per page by default. */
    public static final int DEFAULT_LIMIT = 20;

    @Inject
    ReservationRepository reservations;

    @Inject
    PermissionRepository permissions;

    @Inject
    SpotManager spots;

    /**
     * PROVISOIRE: contract §2.10 puts {@code reservation_timeout_min} (15) in the parking settings, edited by
     * the operator with {@code PATCH /api/config/settings}. That route does not exist on the server yet, so the
     * value is read from the configuration (environment variable SMARTPARKING_RESERVATION_TIMEOUT_MIN).
     */
    @Inject
    @ConfigProperty(name = "smartparking.reservation.timeout-min", defaultValue = "15")
    int timeoutMin;

    private Clock clock = Clock.systemUTC();

    public ReservationManager() {
        // For CDI
    }

    /** For unit tests: no CDI. */
    public ReservationManager(ReservationRepository reservations, PermissionRepository permissions,
                              SpotManager spots, int timeoutMin, Clock clock) {
        this.reservations = reservations;
        this.permissions = permissions;
        this.spots = spots;
        this.timeoutMin = timeoutMin;
        this.clock = clock;
    }

    /**
     * POST /api/reservations: books {@code spotId} for the driver, for {@code timeoutMin} minutes.
     *
     * @throws NotFoundException  404 not_found: unknown spot
     * @throws ForbiddenException 403 permission_required: accessible or electric spot without a permission
     * @throws ConflictException  409 reservation_already_active or spot_unavailable
     */
    public Reservation create(String userId, String spotId) {
        Instant now = clock.instant();
        SpotView spot = spots.get(spotId);
        checkPermission(userId, spot.type(), now);
        if (reservations.findOpenByUser(userId).isPresent()) {
            throw alreadyActive();
        }
        // "reserved" (another driver) and "occupied" (a car is there): not free.
        // PROVISOIRE: an occupied spot cannot be booked, even if the car is about to leave.
        if (spot.state() != SpotState.FREE) {
            throw unavailable(spotId);
        }
        Reservation saved;
        try {
            saved = reservations.create(Reservation.create(userId, spotId, now, timeoutMin));
        } catch (ReservationConflictException e) {
            // Another request won between the checks above and the insertion: the database refused.
            throw e.reason() == ReservationConflictException.Reason.USER ? alreadyActive() : unavailable(spotId);
        }
        spots.publish(spotId);
        // TODO sprint 9 (push notifications, contract §3.2): send "reservation_confirmed" to the driver.
        // No push mechanism exists yet on the server.
        return saved;
    }

    /**
     * DELETE /api/reservations/{id}: the driver cancels their own active reservation. It stays in the
     * history with the state "cancelled", and the spot is free again.
     *
     * @throws NotFoundException 404 not_found: unknown, or the reservation of another driver
     * @throws ConflictException 409 cancellation_not_allowed: state other than "active"
     */
    public Reservation cancel(String userId, String id) {
        Reservation r = find(id).filter(x -> x.userId().equals(userId)).orElseThrow(ReservationManager::notFound);
        if (r.state() != ReservationState.ACTIVE) {
            throw cancellationNotAllowed();
        }
        Reservation cancelled = r.withState(ReservationState.CANCELLED);
        // Conditional update: if the car arrived (in_progress) in between, the cancellation is refused.
        if (!reservations.update(cancelled, ReservationState.ACTIVE)) {
            throw cancellationNotAllowed();
        }
        spots.publish(r.spotId());
        return cancelled;
    }

    /**
     * GET /api/reservations/{id}.
     *
     * @param userId the caller; {@code null} for an operator, who sees every reservation
     * @throws NotFoundException 404 not_found, also for the reservation of another driver (contract §2.8)
     */
    public Reservation get(String userId, String id) {
        return find(id).filter(r -> userId == null || r.userId().equals(userId))
                .orElseThrow(ReservationManager::notFound);
    }

    /**
     * GET /api/reservations: newest first.
     *
     * @param userId whose reservations; {@code null} = all (operator only, decided by the caller)
     * @param state  {@code null} = every state
     * @param limit  between 1 and {@link ReservationRepository#MAX_LIMIT}
     */
    public List<Reservation> list(String userId, ReservationState state, int limit) {
        return reservations.list(userId, state, limit);
    }

    /**
     * A car is now seen on {@code spotId} (MQTT "occupied"): the active reservation of this spot, if any,
     * becomes "in_progress" with {@code start = since}. Conditional update (active → in_progress): a
     * cancellation at the same time cannot be overwritten.
     *
     * <p>PROVISOIRE: the camera cannot tell who parked; we assume it is the driver who booked the spot.
     *
     * @return true if a reservation started
     */
    public boolean arrive(String spotId, Instant since) {
        Optional<Reservation> active = reservations.findOpenBySpot(spotId)
                .filter(r -> r.state() == ReservationState.ACTIVE);
        if (active.isEmpty()) {
            return false;
        }
        Reservation r = active.get();
        boolean started = reservations.update(r.withArrival(since), ReservationState.ACTIVE);
        if (started) {
            LOG.info("Reservation " + r.id() + " in progress: a car arrived on " + spotId);
        }
        return started;
    }

    private Optional<Reservation> find(String id) {
        return id == null ? Optional.empty() : reservations.findById(id);
    }

    private void checkPermission(String userId, SpotType type, Instant now) {
        PermissionType needed = switch (type) {
            case ACCESSIBLE -> PermissionType.ACCESSIBLE;
            case ELECTRIC -> PermissionType.ELECTRIC;
            default -> null;
        };
        if (needed != null && !permissions.hasValid(userId, needed, now)) {
            throw ForbiddenException.permissionRequired(type == SpotType.ACCESSIBLE
                    ? "Cette place est réservée aux conducteurs ayant une autorisation PMR."
                    : "Cette place est réservée aux véhicules électriques autorisés.");
        }
    }

    private static NotFoundException notFound() {
        return new NotFoundException("Réservation introuvable.");
    }

    private static ConflictException alreadyActive() {
        return new ConflictException("reservation_already_active", "Vous avez déjà une réservation en cours.");
    }

    private static ConflictException unavailable(String spotId) {
        return new ConflictException("spot_unavailable", "La place " + spotId + " n'est pas libre.");
    }

    private static ConflictException cancellationNotAllowed() {
        return new ConflictException("cancellation_not_allowed", "Seule une réservation active peut être annulée.");
    }
}
