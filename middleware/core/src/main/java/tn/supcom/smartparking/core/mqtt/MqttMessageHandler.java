package tn.supcom.smartparking.core.mqtt;

/**
 * Receives the MQTT messages of one topic filter. Every CDI bean implementing this interface is found by
 * {@link MqttSubscriber}, which subscribes to its filter (QoS 1) and calls {@link #handle} for each message.
 * To read a new topic (e.g. the spot states, contract §5.1), add a bean: the subscriber needs no change.
 */
public interface MqttMessageHandler {

    /** Topic filter, wildcards allowed, e.g. {@code parking/P1/events} or {@code parking/P1/spots/+}. */
    String topicFilter();

    /**
     * Handles one message. Called on the MQTT client thread: keep it short. An exception is logged by the
     * subscriber and the message is dropped (the connection stays open).
     *
     * @param topic   exact topic of the message
     * @param payload payload decoded as UTF-8
     */
    void handle(String topic, String payload);
}
