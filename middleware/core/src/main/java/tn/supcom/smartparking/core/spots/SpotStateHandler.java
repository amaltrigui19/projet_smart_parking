package tn.supcom.smartparking.core.spots;

import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.json.Json;
import jakarta.json.JsonException;
import jakarta.json.JsonObject;
import jakarta.json.JsonReader;
import jakarta.json.JsonString;
import jakarta.json.JsonValue;
import java.io.StringReader;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.logging.Logger;
import tn.supcom.smartparking.core.config.ParkingSettings;
import tn.supcom.smartparking.core.exception.BusinessException;
import tn.supcom.smartparking.core.exception.InvalidRequestException;
import tn.supcom.smartparking.core.exception.NotFoundException;
import tn.supcom.smartparking.core.model.Spot;
import tn.supcom.smartparking.core.model.SpotState;
import tn.supcom.smartparking.core.mqtt.MqttMessageHandler;
import tn.supcom.smartparking.core.persistence.SpotRepository;
import tn.supcom.smartparking.core.reservations.ReservationManager;

/**
 * MQTT topic {@code parking/<id>/spots/<spot>} (contract §5.1): occupancy state of one spot, sent by the Pi
 * with retain and QoS 1:
 * <pre>
 * {"spot":"A3","state":"occupied","since":"2026-11-20T10:02:11Z"}
 * </pre>
 * The new state goes to {@link SpotManager#updateState}, which saves it and notifies the WebSocket clients.
 * <ul>
 *   <li>Only {@code free} and {@code occupied} are accepted: {@code reserved} is never stored, the server
 *       computes it from the open reservations.</li>
 *   <li>Same state as the one stored (retained message sent again at each reconnection, QoS 1 duplicate):
 *       nothing is written nor pushed, and the stored {@code since} is kept (overstay rule).</li>
 *   <li>Invalid message or unknown spot: logged and dropped, the next messages are still read.</li>
 *   <li>{@code occupied} on a spot with an active reservation: the reservation becomes "in_progress"
 *       ({@link ReservationManager#arrive}, PROVISOIRE: we assume the car is the one of the driver).</li>
 * </ul>
 */
@ApplicationScoped
public class SpotStateHandler implements MqttMessageHandler {

    private static final Logger LOG = Logger.getLogger(SpotStateHandler.class.getName());

    /** What happened to a message. */
    enum Outcome { UPDATED, UNCHANGED }

    @Inject
    SpotManager manager;

    @Inject
    SpotRepository spotRepository;

    @Inject
    ReservationManager reservations;

    @Inject
    ParkingSettings settings;

    private Clock clock = Clock.systemUTC();
    private String parkingId;

    public SpotStateHandler() {
        // For CDI
    }

    /** For unit tests: no CDI. */
    SpotStateHandler(SpotManager manager, SpotRepository spots, ReservationManager reservations,
                     String parkingId, Clock clock) {
        this.manager = manager;
        this.spotRepository = spots;
        this.reservations = reservations;
        this.parkingId = parkingId;
        this.clock = clock;
    }

    @PostConstruct
    void init() {
        parkingId = settings.parkingId();
    }

    @Override
    public String topicFilter() {
        return prefix() + "+";
    }

    @Override
    public void handle(String topic, String payload) {
        try {
            Outcome outcome = receive(topic, payload);
            if (outcome == Outcome.UPDATED) {
                LOG.info("Spot state updated from MQTT: " + payload);
            } else {
                LOG.fine(() -> "Spot state unchanged, message ignored: " + payload);
            }
        } catch (BusinessException e) {
            // A bad message from the Pi must not stop the others: logged and dropped
            LOG.warning("Spot state message rejected on " + topic + " (" + e.code() + ": " + e.getMessage()
                    + "): " + payload);
        }
    }

    /**
     * Applies one message.
     *
     * @throws InvalidRequestException if the topic or the message does not follow the contract
     * @throws NotFoundException       if the spot is not part of the parking
     */
    Outcome receive(String topic, String payload) {
        Instant receivedAt = clock.instant();
        String topicSpot = spotOfTopic(topic);
        JsonObject json = readObject(payload);

        String spot = string(json, "spot");
        if (spot == null || spot.isBlank()) {
            throw new InvalidRequestException("missing \"spot\"");
        }
        if (!spot.equals(topicSpot)) {
            throw new InvalidRequestException("\"spot\" (" + spot + ") does not match the topic (" + topicSpot + ")");
        }
        SpotState state = state(json);
        Instant since = since(json, receivedAt);

        Spot stored = spotRepository.findById(spot)
                .filter(s -> s.parkingId().equals(parkingId))
                .orElseThrow(() -> new NotFoundException("unknown spot: " + spot));
        if (stored.state() == state) {
            return Outcome.UNCHANGED;
        }
        manager.updateState(spot, state, since);
        if (state == SpotState.OCCUPIED) {
            reservations.arrive(spot, since);
        }
        return Outcome.UPDATED;
    }

    private String prefix() {
        return "parking/" + parkingId + "/spots/";
    }

    /** {@code parking/P1/spots/A3} → {@code A3}. */
    private String spotOfTopic(String topic) {
        String prefix = prefix();
        if (topic == null || !topic.startsWith(prefix) || topic.length() == prefix.length()
                || topic.indexOf('/', prefix.length()) >= 0) {
            throw new InvalidRequestException("unexpected topic: " + topic);
        }
        return topic.substring(prefix.length());
    }

    private static JsonObject readObject(String payload) {
        if (payload == null || payload.isBlank()) {
            throw new InvalidRequestException("empty message");
        }
        try (JsonReader reader = Json.createReader(new StringReader(payload))) {
            JsonValue value = reader.readValue();
            if (value.getValueType() != JsonValue.ValueType.OBJECT) {
                throw new InvalidRequestException("the message must be a JSON object");
            }
            return value.asJsonObject();
        } catch (JsonException e) {
            throw new InvalidRequestException("malformed JSON: " + e.getMessage());
        }
    }

    /** Only the states the Pi can see (contract §5.1). */
    private static SpotState state(JsonObject json) {
        String value = string(json, "state");
        if (value == null) {
            throw new InvalidRequestException("missing \"state\"");
        }
        if (SpotState.FREE.value().equals(value)) {
            return SpotState.FREE;
        }
        if (SpotState.OCCUPIED.value().equals(value)) {
            return SpotState.OCCUPIED;
        }
        throw new InvalidRequestException("\"state\" must be free or occupied, not " + value);
    }

    /** {@code since} of the message; time of reception if it is missing or not an ISO 8601 UTC date. */
    private static Instant since(JsonObject json, Instant receivedAt) {
        JsonValue v = json.get("since");
        if (v == null || v.getValueType() == JsonValue.ValueType.NULL) {
            return receivedAt;
        }
        if (v instanceof JsonString s) {
            try {
                return Instant.parse(s.getString());
            } catch (DateTimeParseException e) {
                // fall through
            }
        }
        LOG.warning("Spot state: \"since\" is not an ISO 8601 UTC date (" + v + "), time of reception used");
        return receivedAt;
    }

    /** Text field, or null if missing or JSON null. */
    private static String string(JsonObject json, String name) {
        JsonValue v = json.get(name);
        if (v == null || v.getValueType() == JsonValue.ValueType.NULL) {
            return null;
        }
        if (!(v instanceof JsonString s)) {
            throw new InvalidRequestException("\"" + name + "\" must be a string");
        }
        return s.getString();
    }
}
