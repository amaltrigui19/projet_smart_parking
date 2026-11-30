package tn.supcom.smartparking.core.events;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.logging.Logger;
import tn.supcom.smartparking.core.exception.BusinessException;
import tn.supcom.smartparking.core.mqtt.MqttMessageHandler;

/** MQTT topic {@code parking/<id>/events} (contract §5.1): every message goes to {@link AnomalyManager}. */
@ApplicationScoped
public class AnomalyEventHandler implements MqttMessageHandler {

    private static final Logger LOG = Logger.getLogger(AnomalyEventHandler.class.getName());

    @Inject
    AnomalyManager manager;

    @Override
    public String topicFilter() {
        return "parking/" + manager.parkingId() + "/events";
    }

    @Override
    public void handle(String topic, String payload) {
        try {
            manager.receive(payload).ifPresentOrElse(
                    e -> LOG.info("Anomaly " + e.id() + " (" + e.type().value() + ") saved"),
                    () -> LOG.fine(() -> "Anomaly already saved, message ignored: " + payload));
        } catch (BusinessException e) {
            // A bad message from the Pi must not stop the others: logged and dropped
            LOG.warning("Anomaly message rejected (" + e.code() + ": " + e.getMessage() + "): " + payload);
        }
    }
}
