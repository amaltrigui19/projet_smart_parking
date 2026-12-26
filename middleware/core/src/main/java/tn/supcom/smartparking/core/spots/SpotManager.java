package tn.supcom.smartparking.core.spots;

import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import tn.supcom.smartparking.core.config.ParkingSettings;
import tn.supcom.smartparking.core.exception.InvalidRequestException;
import tn.supcom.smartparking.core.exception.NotFoundException;
import tn.supcom.smartparking.core.model.Parking;
import tn.supcom.smartparking.core.model.Reservation;
import tn.supcom.smartparking.core.model.ReservationState;
import tn.supcom.smartparking.core.model.Spot;
import tn.supcom.smartparking.core.model.SpotState;
import tn.supcom.smartparking.core.persistence.ParkingRepository;
import tn.supcom.smartparking.core.persistence.ReservationRepository;
import tn.supcom.smartparking.core.persistence.SpotRepository;

/**
 * Business logic of the spots map (contract §2.6): current state of every spot, "reserved" computed
 * from the open reservations, and state changes pushed to the WebSocket clients.
 * The REST resource and the WebSocket endpoint only delegate here.
 */
@ApplicationScoped
public class SpotManager {

    @Inject
    SpotRepository spotRepository;

    @Inject
    ReservationRepository reservationRepository;

    @Inject
    ParkingRepository parkingRepository;

    @Inject
    ParkingSettings settings;

    @Inject
    Event<SpotStateChanged> events;

    private Clock clock = Clock.systemUTC();
    private String parkingId;
    private Consumer<SpotStateChanged> notifier;

    public SpotManager() {
        // For CDI
    }

    /** For unit tests: no CDI, events go to {@code notifier}. */
    public SpotManager(SpotRepository spots, ReservationRepository reservations, ParkingRepository parkings,
                       String parkingId, Clock clock, Consumer<SpotStateChanged> notifier) {
        this.spotRepository = spots;
        this.reservationRepository = reservations;
        this.parkingRepository = parkings;
        this.parkingId = parkingId;
        this.clock = clock;
        this.notifier = notifier;
    }

    @PostConstruct
    void init() {
        parkingId = settings.parkingId();
        notifier = events::fire;
    }

    /** GET /api/spots: every spot of the parking, sorted by id. */
    public List<SpotView> list() {
        Map<String, Reservation> active = activeReservationsBySpot();
        Instant now = clock.instant();
        List<SpotView> views = new ArrayList<>();
        for (Spot s : spotRepository.findByParking(parkingId)) {
            views.add(view(s, active.get(s.id()), now));
        }
        return views;
    }

    /** GET /api/parking: the floor plan used by the PWA to draw the SVG map. */
    public ParkingLayout layout() {
        Parking parking = parkingRepository.findById(parkingId)
                .orElseThrow(() -> new NotFoundException("Le parking " + parkingId + " n'existe pas encore."));
        return new ParkingLayout(parking, spotRepository.findByParking(parkingId));
    }

    /** GET /api/spots/{id}. */
    public SpotView get(String id) {
        Spot spot = find(id);
        return view(spot, activeReservation(id), clock.instant());
    }

    /**
     * Pushes the displayed state of a spot to the WebSocket clients, after a change that the Pi does not see:
     * a reservation created ("reserved") or cancelled ("free" again). Called by the reservation manager.
     */
    public SpotView publish(String id) {
        SpotView view = get(id);
        notifier.accept(new SpotStateChanged(view.id(), view.state(), view.since()));
        return view;
    }

    /**
     * New state reported by the Pi (MQTT, sprint 5) or by the simulation route: saves it and notifies the
     * WebSocket clients with the displayed state (a free spot with an open reservation is shown "reserved").
     */
    public SpotView updateState(String id, SpotState state, Instant since) {
        if (state != SpotState.FREE && state != SpotState.OCCUPIED) {
            throw new InvalidRequestException("L'état doit être free ou occupied (reserved est calculé par le serveur).");
        }
        find(id);
        Instant when = since == null ? clock.instant() : since;
        if (!spotRepository.updateState(id, state, when)) {
            throw new NotFoundException("Place inconnue : " + id);
        }
        SpotView view = get(id);
        notifier.accept(new SpotStateChanged(view.id(), view.state(), view.since()));
        return view;
    }

    private Spot find(String id) {
        return spotRepository.findById(id)
                .filter(s -> s.parkingId().equals(parkingId))
                .orElseThrow(() -> new NotFoundException("Place inconnue : " + id));
    }

    /**
     * Only "active" reservations make a spot "reserved" (contract §2.6: "a free spot with an active
     * reservation"). An "in_progress" one means the car came: once the spot is free again it is shown free,
     * even before the reservation is closed (completed: sprint 7).
     */
    private Map<String, Reservation> activeReservationsBySpot() {
        Map<String, Reservation> bySpot = new HashMap<>();
        for (Reservation r : reservationRepository.findOpen()) {
            if (r.state() == ReservationState.ACTIVE) {
                bySpot.put(r.spotId(), r);
            }
        }
        return bySpot;
    }

    private Reservation activeReservation(String spotId) {
        return reservationRepository.findOpenBySpot(spotId)
                .filter(r -> r.state() == ReservationState.ACTIVE)
                .orElse(null);
    }

    /**
     * Displayed state and overdue flag of a spot at instant {@code now}. A reserved spot is shown "reserved"
     * since the creation of its reservation (example of contract §2.6).
     */
    static SpotView view(Spot s, Reservation activeReservation, Instant now) {
        boolean reserved = s.state() == SpotState.FREE && activeReservation != null;
        SpotState state = reserved ? SpotState.RESERVED : s.state();
        Instant since = reserved ? activeReservation.createdAt() : s.since();
        boolean overdue = s.state() == SpotState.OCCUPIED && s.since() != null
                && s.since().plusSeconds(60L * s.maxDurationMin()).isBefore(now);
        return new SpotView(s.id(), s.type(), state, since, s.maxDurationMin(), overdue);
    }
}
