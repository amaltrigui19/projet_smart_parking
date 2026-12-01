package tn.supcom.smartparking.core.events;

import jakarta.json.Json;
import jakarta.json.JsonException;
import jakarta.json.JsonObject;
import jakarta.json.JsonReader;
import jakarta.json.JsonString;
import jakarta.json.JsonValue;
import java.io.StringReader;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import tn.supcom.smartparking.core.exception.InvalidRequestException;
import tn.supcom.smartparking.core.model.Event;
import tn.supcom.smartparking.core.model.EventSource;
import tn.supcom.smartparking.core.model.EventType;

/**
 * Reads an anomaly message of the Pi on {@code parking/P1/events} (contract §5.1):
 * <pre>
 * {"type":"straddling","spots":["A3","A4"],"ts":"2026-11-20T10:02:11Z"}
 * {"type":"forbidden_zone","zone":"allee1","ts":"2026-11-20T10:02:11Z"}
 * </pre>
 * Only the two types detected by the camera are accepted: overstay and special spots are computed by the
 * server. No database access: the spots and the zone are checked by {@link AnomalyManager}.
 */
public final class AnomalyMessageParser {

    private AnomalyMessageParser() {
    }

    /**
     * @param receivedAt used as the start when {@code ts} is missing
     * @return a new, unhandled anomaly with source {@code pi}
     * @throws InvalidRequestException if the message does not follow the contract
     */
    public static Event parse(String payload, String parkingId, Instant receivedAt) {
        JsonObject json = readObject(payload);
        EventType type = type(json);
        Instant start = start(json, receivedAt);
        return switch (type) {
            case STRADDLING -> {
                List<String> spots = spots(json);
                if (spots.size() < 2) {
                    throw new InvalidRequestException("straddling: \"spots\" needs at least two different spots");
                }
                yield Event.create(parkingId, type, spots, null, start, EventSource.PI, Map.of());
            }
            case FORBIDDEN_ZONE -> Event.create(parkingId, type, List.of(), zone(json), start, EventSource.PI, Map.of());
            default -> throw new InvalidRequestException("type " + type.value() + " is computed by the server, not sent by the Pi");
        };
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

    private static EventType type(JsonObject json) {
        String value = string(json, "type");
        if (value == null) {
            throw new InvalidRequestException("missing \"type\"");
        }
        try {
            return EventType.fromValue(value);
        } catch (IllegalArgumentException e) {
            throw new InvalidRequestException("unknown type: " + value);
        }
    }

    private static Instant start(JsonObject json, Instant receivedAt) {
        String ts = string(json, "ts");
        if (ts == null) {
            return receivedAt;
        }
        try {
            return Instant.parse(ts);
        } catch (DateTimeParseException e) {
            throw new InvalidRequestException("\"ts\" must be an ISO 8601 UTC date, e.g. 2026-11-20T10:02:11Z");
        }
    }

    /** Spot ids, without duplicates, in the order of the message. */
    private static List<String> spots(JsonObject json) {
        JsonValue value = json.get("spots");
        if (value == null || value.getValueType() != JsonValue.ValueType.ARRAY) {
            throw new InvalidRequestException("straddling: \"spots\" must be a list of spot ids");
        }
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        for (JsonValue v : value.asJsonArray()) {
            if (!(v instanceof JsonString s) || s.getString().isBlank()) {
                throw new InvalidRequestException("straddling: every spot id must be a non-empty string");
            }
            ids.add(s.getString());
        }
        return new ArrayList<>(ids);
    }

    private static String zone(JsonObject json) {
        String zone = string(json, "zone");
        if (zone == null || zone.isBlank()) {
            throw new InvalidRequestException("forbidden_zone: missing \"zone\"");
        }
        return zone;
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
