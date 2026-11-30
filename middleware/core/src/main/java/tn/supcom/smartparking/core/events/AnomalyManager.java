package tn.supcom.smartparking.core.events;

import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.util.Optional;
import java.util.function.Consumer;
import tn.supcom.smartparking.core.config.ParkingSettings;
import tn.supcom.smartparking.core.exception.InvalidRequestException;
import tn.supcom.smartparking.core.exception.NotFoundException;
import tn.supcom.smartparking.core.model.Event;
import tn.supcom.smartparking.core.model.EventType;
import tn.supcom.smartparking.core.model.Parking;
import tn.supcom.smartparking.core.persistence.EventRepository;
import tn.supcom.smartparking.core.persistence.ParkingRepository;
import tn.supcom.smartparking.core.persistence.SpotRepository;

/**
 * Anomalies reported by the Pi (contract §5.1, topic {@code parking/P1/events}): checks the message,
 * saves it in the {@code events} collection (§2.14) and notifies the operators ({@link AnomalyDetected}).
 */
@ApplicationScoped
public class AnomalyManager {

    @Inject
    EventRepository eventRepository;

    @Inject
    SpotRepository spotRepository;

    @Inject
    ParkingRepository parkingRepository;

    @Inject
    ParkingSettings settings;

    @Inject
    jakarta.enterprise.event.Event<AnomalyDetected> events;

    private Clock clock = Clock.systemUTC();
    private String parkingId;
    private Consumer<AnomalyDetected> notifier;

    public AnomalyManager() {
        // For CDI
    }

    /** For unit tests: no CDI, notifications go to {@code notifier}. */
    public AnomalyManager(EventRepository events, SpotRepository spots, ParkingRepository parkings,
                          String parkingId, Clock clock, Consumer<AnomalyDetected> notifier) {
        this.eventRepository = events;
        this.spotRepository = spots;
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

    public String parkingId() {
        return parkingId;
    }

    /**
     * Records the anomaly of a Pi message.
     *
     * @return the saved anomaly; empty if the same anomaly was already saved (QoS 1 may deliver a
     *         message twice)
     * @throws InvalidRequestException if the message does not follow the contract
     * @throws NotFoundException       if a spot or the zone is not part of the parking
     */
    public Optional<Event> receive(String payload) {
        Event anomaly = AnomalyMessageParser.parse(payload, parkingId, clock.instant());
        checkPlaces(anomaly);
        if (eventRepository.exists(anomaly.parkingId(), anomaly.type(), anomaly.spotIds(), anomaly.zone(),
                anomaly.start())) {
            return Optional.empty();
        }
        Event saved = eventRepository.create(anomaly);
        notifier.accept(new AnomalyDetected(saved));
        return Optional.of(saved);
    }

    private void checkPlaces(Event anomaly) {
        if (anomaly.type() == EventType.FORBIDDEN_ZONE) {
            Parking parking = parkingRepository.findById(parkingId)
                    .orElseThrow(() -> new NotFoundException("Le parking " + parkingId + " n'existe pas encore."));
            boolean known = parking.forbiddenZones().stream().anyMatch(z -> z.id().equals(anomaly.zone()));
            if (!known) {
                throw new NotFoundException("Zone interdite inconnue : " + anomaly.zone());
            }
            return;
        }
        for (String id : anomaly.spotIds()) {
            boolean known = spotRepository.findById(id).filter(s -> s.parkingId().equals(parkingId)).isPresent();
            if (!known) {
                throw new NotFoundException("Place inconnue : " + id);
            }
        }
    }
}
