package tn.supcom.smartparking.spots;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.websocket.Session;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import tn.supcom.smartparking.core.events.AnomalyDetected;
import tn.supcom.smartparking.core.spots.SpotStateChanged;
import tn.supcom.smartparking.iam.model.Role;

/**
 * Keeps the open WebSocket sessions and pushes every spot change to all of them (contract §1.4),
 * and every new anomaly to the operators only (contract §2.6, message with {@code "type": "event"}).
 */
@ApplicationScoped
public class SpotBroadcaster {

    private static final Logger LOG = Logger.getLogger(SpotBroadcaster.class.getName());

    /** Session property holding the {@link Role} of the token, set by {@link SpotsWebSocket}. */
    static final String ROLE = "role";

    private final Set<Session> sessions = ConcurrentHashMap.newKeySet();

    void add(Session session) {
        sessions.add(session);
    }

    void remove(Session session) {
        sessions.remove(session);
    }

    int count() {
        return sessions.size();
    }

    /** Called by CDI when {@code SpotManager} fires a change. */
    void onChange(@Observes SpotStateChanged change) {
        String message = SpotJson.change(change);
        int sent = send(message, false);
        LOG.fine(() -> "Spot change sent to " + sent + " client(s): " + message);
    }

    /** Called by CDI when {@code AnomalyManager} saves a new anomaly: operators only. */
    void onAnomaly(@Observes AnomalyDetected anomaly) {
        String message = SpotJson.anomaly(anomaly.event());
        int sent = send(message, true);
        LOG.fine(() -> "Anomaly sent to " + sent + " operator(s): " + message);
    }

    private int send(String message, boolean operatorsOnly) {
        int sent = 0;
        for (Session s : sessions) {
            if (!s.isOpen()) {
                sessions.remove(s);
            } else if (!operatorsOnly || s.getUserProperties().get(ROLE) == Role.OPERATOR) {
                s.getAsyncRemote().sendText(message);
                sent++;
            }
        }
        return sent;
    }
}
