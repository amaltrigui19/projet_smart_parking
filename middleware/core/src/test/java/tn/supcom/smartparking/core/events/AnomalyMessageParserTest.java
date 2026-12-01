package tn.supcom.smartparking.core.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tn.supcom.smartparking.core.exception.InvalidRequestException;
import tn.supcom.smartparking.core.model.Event;
import tn.supcom.smartparking.core.model.EventSource;
import tn.supcom.smartparking.core.model.EventType;

/** Messages of the contract §5.1 on parking/P1/events. */
class AnomalyMessageParserTest {

    private static final Instant NOW = Instant.parse("2026-11-30T09:00:00Z");

    @Test
    void straddlingOfTheContract() {
        Event e = AnomalyMessageParser.parse(
                "{\"type\":\"straddling\",\"spots\":[\"A3\",\"A4\"],\"ts\":\"2026-11-20T10:02:11Z\"}", "P1", NOW);
        assertEquals(EventType.STRADDLING, e.type());
        assertEquals(List.of("A3", "A4"), e.spotIds());
        assertNull(e.zone());
        assertEquals(Instant.parse("2026-11-20T10:02:11Z"), e.start());
        assertEquals("P1", e.parkingId());
        assertEquals(EventSource.PI, e.source());
        assertFalse(e.handled());
        assertNull(e.end());
        assertNull(e.id());
    }

    @Test
    void forbiddenZoneOfTheContract() {
        Event e = AnomalyMessageParser.parse(
                "{\"type\":\"forbidden_zone\",\"zone\":\"allee1\",\"ts\":\"2026-11-20T10:02:11Z\"}", "P1", NOW);
        assertEquals(EventType.FORBIDDEN_ZONE, e.type());
        assertEquals("allee1", e.zone());
        assertTrue(e.spotIds().isEmpty());
    }

    @Test
    void missingTsUsesTheReceptionTime() {
        Event e = AnomalyMessageParser.parse("{\"type\":\"forbidden_zone\",\"zone\":\"allee1\"}", "P1", NOW);
        assertEquals(NOW, e.start());
    }

    @Test
    void duplicateSpotIdsAreRemoved() {
        Event e = AnomalyMessageParser.parse("{\"type\":\"straddling\",\"spots\":[\"A3\",\"A4\",\"A3\"]}", "P1", NOW);
        assertEquals(List.of("A3", "A4"), e.spotIds());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "not json",
            "[1, 2]",
            "{}",
            "{\"type\":42}",
            "{\"type\":\"fire\"}",
            "{\"type\":\"overstay\",\"spots\":[\"A1\"]}",
            "{\"type\":\"unauthorized_special_spot\",\"spots\":[\"A1\"]}",
            "{\"type\":\"straddling\"}",
            "{\"type\":\"straddling\",\"spots\":\"A3\"}",
            "{\"type\":\"straddling\",\"spots\":[\"A3\"]}",
            "{\"type\":\"straddling\",\"spots\":[\"A3\",\"A3\"]}",
            "{\"type\":\"straddling\",\"spots\":[\"A3\",4]}",
            "{\"type\":\"straddling\",\"spots\":[\"A3\",\" \"]}",
            "{\"type\":\"forbidden_zone\"}",
            "{\"type\":\"forbidden_zone\",\"zone\":\"\"}",
            "{\"type\":\"forbidden_zone\",\"zone\":\"allee1\",\"ts\":\"yesterday\"}",
            "{\"type\":\"forbidden_zone\",\"zone\":\"allee1\",\"ts\":\"2026-11-20 10:02\"}"
    })
    void invalidMessagesAreRejected(String payload) {
        assertThrows(InvalidRequestException.class, () -> AnomalyMessageParser.parse(payload, "P1", NOW));
    }

    @Test
    void nullPayloadIsRejected() {
        assertThrows(InvalidRequestException.class, () -> AnomalyMessageParser.parse(null, "P1", NOW));
    }
}
