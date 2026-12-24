package tn.supcom.smartparking.frontendtools;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * État des places (partagé par GET /api/spots et le WebSocket) et clients connectés. Reprend
 * fake_realtime.py : Parking, WebSocketClient, start_broadcast.
 */
final class Parking {

    // Plan du contrat §4.1 : (place, type, durée maximale en minutes)
    private static final String[][] PLAN = {
        {"A1", "accessible", "120"}, {"A2", "standard", "120"}, {"A3", "standard", "120"}, {"A4", "standard", "120"},
        {"B1", "standard", "120"}, {"B2", "standard", "120"}, {"B3", "standard", "120"}, {"B4", "electric", "60"},
    };
    static final List<String> STATES = List.of("free", "occupied", "reserved");
    private static final String[] ANOMALY_TYPES = {"straddling", "forbidden_zone", "overstay"};

    private final Random random;
    private final Set<String> held = ConcurrentHashMap.newKeySet(); // places tenues par une réservation
    private final ReentrantLock lock = new ReentrantLock();
    private final Set<WsClient> clients = ConcurrentHashMap.newKeySet();
    private int eventCount = 0;

    // id -> {id, type, state, since, max_duration_min}
    private final Map<String, Map<String, Object>> spots = new LinkedHashMap<>();

    Parking(Long seed) {
        this.random = seed == null ? new Random() : new Random(seed);
        String start = now();
        for (String[] p : PLAN) {
            Map<String, Object> spot = new LinkedHashMap<>();
            spot.put("id", p[0]);
            spot.put("type", p[1]);
            spot.put("state", pick("free", "free", "occupied"));
            spot.put("since", start);
            spot.put("max_duration_min", Integer.parseInt(p[2]));
            spots.put(p[0], spot);
        }
    }

    static String now() {
        return Instant.now().toString().replaceFirst("(\\.\\d+)?Z$", "Z");
    }

    void addClient(WsClient c) {
        clients.add(c);
    }

    void removeClient(WsClient c) {
        clients.remove(c);
    }

    int clientCount() {
        return clients.size();
    }

    /** JSON de GET /api/spots (contrat §2.6). */
    String fullStateJson() {
        List<Map<String, Object>> list;
        lock.lock();
        try {
            list = new ArrayList<>(spots.values());
        } finally {
            lock.unlock();
        }
        Map<String, Integer> count = new LinkedHashMap<>();
        for (String s : STATES) count.put(s, 0);
        for (var s : list) count.merge((String) s.get("state"), 1, Integer::sum);

        StringBuilder spotsJson = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) spotsJson.append(',');
            spotsJson.append(spotJson(list.get(i)));
        }
        spotsJson.append(']');

        return "{\"parking\":\"P1\",\"ts\":" + Json.quote(now())
            + ",\"summary\":{\"total\":" + list.size()
            + ",\"free\":" + count.get("free") + ",\"occupied\":" + count.get("occupied")
            + ",\"reserved\":" + count.get("reserved") + "}"
            + ",\"spots\":" + spotsJson + "}";
    }

    private static String spotJson(Map<String, Object> s) {
        return "{\"id\":" + Json.quote((String) s.get("id"))
            + ",\"type\":" + Json.quote((String) s.get("type"))
            + ",\"state\":" + Json.quote((String) s.get("state"))
            + ",\"since\":" + Json.quote((String) s.get("since"))
            + ",\"max_duration_min\":" + s.get("max_duration_min") + "}";
    }

    /** Type et durée maximale d'une place (contrat §2.10) ; null = inchangé. JSON de la place, ou null si inconnue. */
    String configureSpot(String id, String type, Integer maxDurationMin) {
        lock.lock();
        try {
            Map<String, Object> spot = spots.get(id);
            if (spot == null) return null;
            if (type != null) spot.put("type", type);
            if (maxDurationMin != null) spot.put("max_duration_min", maxDurationMin);
            return spotJson(spot);
        } finally {
            lock.unlock();
        }
    }

    /** Type d'une place, ou null si elle est inconnue. */
    String spotType(String id) {
        return field(id, "type");
    }

    /** État d'une place, ou null si elle est inconnue. */
    String spotState(String id) {
        return field(id, "state");
    }

    private String field(String id, String name) {
        lock.lock();
        try {
            Map<String, Object> spot = spots.get(id);
            return spot == null ? null : (String) spot.get(name);
        } finally {
            lock.unlock();
        }
    }

    /** Change l'état d'une place connue et prévient tous les clients (message du contrat §1.4). */
    void setState(String id, String state) {
        String since = now();
        lock.lock();
        try {
            spots.get(id).put("state", state);
            spots.get(id).put("since", since);
        } finally {
            lock.unlock();
        }
        broadcast(changeJson(id, state, since), false);
    }

    /** Une place tenue par une réservation n'est plus modifiée au hasard. */
    void hold(String id) {
        held.add(id);
    }

    void unhold(String id) {
        held.remove(id);
    }

    private static String changeJson(String id, String state, String since) {
        return "{\"spot\":" + Json.quote(id) + ",\"state\":" + Json.quote(state)
            + ",\"since\":" + Json.quote(since) + "}";
    }

    /** Change l'état d'une place libre de réservation au hasard ; message du contrat §1.4 (JSON), ou null. */
    String randomChange() {
        String spotId;
        String state;
        String since;
        lock.lock();
        try {
            List<String> ids = new ArrayList<>(spots.keySet());
            ids.removeAll(held);
            if (ids.isEmpty()) return null;
            Map<String, Object> spot = spots.get(pick(ids));
            spotId = (String) spot.get("id");
            String current = (String) spot.get("state");
            List<String> choices = new ArrayList<>();
            for (String c : List.of("free", "occupied", "free", "occupied", "reserved")) {
                if (!c.equals(current)) choices.add(c);
            }
            state = pick(choices);
            since = now();
            spot.put("state", state);
            spot.put("since", since);
        } finally {
            lock.unlock();
        }
        return changeJson(spotId, state, since);
    }

    void broadcast(String json, boolean operatorsOnly) {
        for (WsClient c : clients) {
            if (operatorsOnly && !"OPERATOR".equals(c.role)) continue;
            try {
                c.sendText(json);
            } catch (IOException e) {
                clients.remove(c);
            }
        }
    }

    /** Message { "type": "pi_status", ... } du contrat §2.6. */
    String piStatusJson() {
        double fps = Math.round((0.6 + random.nextDouble() * 0.6) * 10) / 10.0;
        int cpuTemp = 52 + random.nextInt(70 - 52 + 1);
        return "{\"type\":\"pi_status\",\"online\":true,\"fps\":" + fps
            + ",\"cpu_temp\":" + cpuTemp + ",\"received_at\":" + Json.quote(now()) + "}";
    }

    /** Message { "type": "event", "event": {...} } du contrat §2.6. */
    String randomEventJson() {
        List<String> ids;
        int number;
        lock.lock();
        try {
            ids = new ArrayList<>(spots.keySet());
            eventCount += 1;
            number = eventCount;
        } finally {
            lock.unlock();
        }
        String kind = pick(ANOMALY_TYPES);
        String id = String.format("evt_%04d", number);
        String spotsField;
        String zone = "null";
        String source;
        if (kind.equals("forbidden_zone")) {
            spotsField = "[]";
            zone = Json.quote("allee1");
            source = "pi";
        } else if (kind.equals("straddling")) {
            int i = random.nextInt(Math.max(1, ids.size() - 1));
            spotsField = "[" + Json.quote(ids.get(i)) + "," + Json.quote(ids.get(i + 1)) + "]";
            source = "pi";
        } else { // overstay : calculé par le serveur
            spotsField = "[" + Json.quote(pick(ids)) + "]";
            source = "server";
        }
        String event = "{\"id\":" + Json.quote(id) + ",\"type\":" + Json.quote(kind)
            + ",\"spots\":" + spotsField + ",\"zone\":" + zone
            + ",\"start\":" + Json.quote(now()) + ",\"end\":null"
            + ",\"source\":" + Json.quote(source) + ",\"handled\":false}";
        return "{\"type\":\"event\",\"event\":" + event + "}";
    }

    private String pick(List<String> values) {
        return values.get(random.nextInt(values.size()));
    }

    private String pick(String... values) {
        return values[random.nextInt(values.length)];
    }
}
