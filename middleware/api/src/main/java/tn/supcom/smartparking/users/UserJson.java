package tn.supcom.smartparking.users;

import jakarta.json.Json;
import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonObject;
import jakarta.json.JsonObjectBuilder;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.List;
import tn.supcom.smartparking.core.exception.InvalidRequestException;
import tn.supcom.smartparking.core.model.Permission;
import tn.supcom.smartparking.iam.model.User;

/**
 * JSON of the accounts and of their permissions (contract §2.11). The password hash is never
 * written here, whatever the caller asks for.
 */
final class UserJson {

    private UserJson() {
    }

    /** {@code {id, name, email, role, active, created_at, permissions}} (§2.11). */
    static JsonObject user(User u, List<Permission> permissions) {
        JsonObjectBuilder b = Json.createObjectBuilder()
                .add("id", u.id())
                .add("name", u.name())
                .add("email", u.email())
                .add("role", u.role().name())
                .add("active", u.active());
        if (u.createdAt() == null) {
            b.addNull("created_at");
        } else {
            b.add("created_at", u.createdAt().toString());
        }
        JsonArrayBuilder perms = Json.createArrayBuilder();
        permissions.forEach(p -> perms.add(permission(p)));
        return b.add("permissions", perms).build();
    }

    /** {@code {id, type, start, end}}; the dates are plain days, as in the contract. */
    static JsonObject permission(Permission p) {
        JsonObjectBuilder b = Json.createObjectBuilder()
                .add("id", p.id())
                .add("type", p.type().value())
                .add("start", day(p.start()));
        if (p.end() == null) {
            b.addNull("end");
        } else {
            b.add("end", day(p.end()));
        }
        return b.build();
    }

    /** An instant as the day it falls on in UTC, e.g. "2026-11-18". */
    static String day(Instant instant) {
        return instant == null ? null : LocalDate.ofInstant(instant, ZoneOffset.UTC).toString();
    }

    /**
     * A day of the contract ("2027-06-30") read as the start of that day in UTC.
     *
     * @throws InvalidRequestException 400 if it is not a valid date
     */
    static Instant startOfDay(String date, String field) {
        try {
            return LocalDate.parse(date).atStartOfDay(ZoneOffset.UTC).toInstant();
        } catch (DateTimeParseException e) {
            throw new InvalidRequestException("'" + field + "' doit être une date au format AAAA-MM-JJ.");
        }
    }
}
