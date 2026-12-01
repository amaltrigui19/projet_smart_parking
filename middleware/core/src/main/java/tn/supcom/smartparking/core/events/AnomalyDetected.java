package tn.supcom.smartparking.core.events;

import tn.supcom.smartparking.core.model.Event;

/**
 * CDI event fired when a new anomaly is saved. The API pushes it to the operators on the WebSocket
 * (contract §2.6, message {@code {"type":"event", ...}}); push notifications will observe it later (sprint 9).
 *
 * @param event the saved anomaly, with its id ("evt_…")
 */
public record AnomalyDetected(Event event) {
}
