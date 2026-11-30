package tn.supcom.smartparking.core.mqtt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Routing of the received messages to the handlers, and name check of the broker certificate. */
class MqttSubscriberTest {

    private static final class Recorder implements MqttMessageHandler {
        final String filter;
        final List<String> received = new ArrayList<>();

        Recorder(String filter) {
            this.filter = filter;
        }

        @Override
        public String topicFilter() {
            return filter;
        }

        @Override
        public void handle(String topic, String payload) {
            received.add(topic + " " + payload);
        }
    }

    @Test
    void messageGoesToTheMatchingHandlersOnly() {
        Recorder events = new Recorder("parking/P1/events");
        Recorder spots = new Recorder("parking/P1/spots/+");
        MqttSubscriber subscriber = new MqttSubscriber(List.of(events, spots));

        subscriber.dispatch("parking/P1/events", "{\"type\":\"straddling\"}");
        subscriber.dispatch("parking/P1/spots/A3", "{\"state\":\"free\"}");
        subscriber.dispatch("parking/P1/pi/status", "{\"online\":true}");

        assertEquals(List.of("parking/P1/events {\"type\":\"straddling\"}"), events.received);
        assertEquals(List.of("parking/P1/spots/A3 {\"state\":\"free\"}"), spots.received);
    }

    @Test
    void failingHandlerDoesNotStopTheOthers() {
        MqttMessageHandler failing = new MqttMessageHandler() {
            @Override
            public String topicFilter() {
                return "parking/P1/#";
            }

            @Override
            public void handle(String topic, String payload) {
                throw new IllegalStateException("boom");
            }
        };
        Recorder events = new Recorder("parking/P1/events");
        MqttSubscriber subscriber = new MqttSubscriber(List.of(failing, events));

        subscriber.dispatch("parking/P1/events", "{}");

        assertEquals(1, events.received.size());
    }

    @Test
    void certificateNames() {
        assertTrue(MqttTls.dnsMatches("mqtt", "mqtt"));
        assertTrue(MqttTls.dnsMatches("smartparking-supcom.duckdns.org", "smartparking-supcom.duckdns.org"));
        assertTrue(MqttTls.dnsMatches("*.duckdns.org", "smartparking-supcom.duckdns.org"));
        assertFalse(MqttTls.dnsMatches("*.duckdns.org", "a.b.duckdns.org"));
        assertFalse(MqttTls.dnsMatches("*.duckdns.org", "duckdns.org"));
        assertFalse(MqttTls.dnsMatches("localhost", "mqtt"));
        assertFalse(MqttTls.matches(null, "mqtt"));
    }
}
