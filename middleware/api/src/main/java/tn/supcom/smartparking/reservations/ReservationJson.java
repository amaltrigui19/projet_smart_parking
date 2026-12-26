package tn.supcom.smartparking.reservations;

import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonObject;
import jakarta.json.JsonObjectBuilder;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import tn.supcom.smartparking.core.model.Payment;
import tn.supcom.smartparking.core.model.Reservation;

/**
 * JSON of a reservation (contract §2.8), the same for every route:
 * <pre>
 * {"id": "r_…", "spot": "B2", "state": "active", "created_at": "…", "expires_at": "…",
 *  "start": null, "end": null, "amount": null, "payment": null}
 * </pre>
 * {@code currency} is added once there is an amount (paid reservation, sprint 7). The driver id is not
 * sent: the contract format has no such field.
 */
final class ReservationJson {

    private ReservationJson() {
    }

    static JsonObject reservation(Reservation r) {
        JsonObjectBuilder b = Json.createObjectBuilder()
                .add("id", r.id())
                .add("spot", r.spotId())
                .add("state", r.state().value());
        date(b, "created_at", r.createdAt());
        date(b, "expires_at", r.expiresAt());
        date(b, "start", r.start());
        date(b, "end", r.end());
        if (r.amount() == null) {
            b.addNull("amount");
        } else {
            b.add("amount", r.amount());
            if (r.currency() != null) {
                b.add("currency", r.currency());
            }
        }
        if (r.payment() == null) {
            b.addNull("payment");
        } else {
            b.add("payment", payment(r.payment()));
        }
        return b.build();
    }

    /** GET /api/reservations: a JSON array, newest first (what the driver PWA expects). */
    static JsonArray list(List<Reservation> reservations) {
        JsonArrayBuilder array = Json.createArrayBuilder();
        reservations.forEach(r -> array.add(reservation(r)));
        return array.build();
    }

    private static JsonObject payment(Payment p) {
        JsonObjectBuilder b = Json.createObjectBuilder().add("method", p.method());
        date(b, "paid_at", p.paidAt());
        if (p.receipt() == null) {
            b.addNull("receipt");
        } else {
            b.add("receipt", p.receipt());
        }
        return b.build();
    }

    /** ISO 8601 UTC with "Z", to the second (contract §1.1); null stays JSON null. */
    private static void date(JsonObjectBuilder b, String name, Instant value) {
        if (value == null) {
            b.addNull(name);
        } else {
            b.add(name, value.truncatedTo(ChronoUnit.SECONDS).toString());
        }
    }
}
