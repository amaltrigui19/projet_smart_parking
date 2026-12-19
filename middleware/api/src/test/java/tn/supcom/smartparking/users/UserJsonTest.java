package tn.supcom.smartparking.users;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.json.JsonObject;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tn.supcom.smartparking.core.exception.InvalidRequestException;
import tn.supcom.smartparking.core.model.Permission;
import tn.supcom.smartparking.core.model.PermissionType;
import tn.supcom.smartparking.iam.model.Role;
import tn.supcom.smartparking.iam.model.User;

/** JSON of §2.11, and above all: the password hash never reaches the response. */
class UserJsonTest {

    private static final String SARA = "u_6543a1f0aabbccddeeff0011";
    private static final Instant CREATED = Instant.parse("2026-11-18T09:00:00Z");

    private static User sara() {
        return new User(SARA, "Sara Ben Ali", "sara@exemple.tn", "$argon2id$v=19$secret", Role.DRIVER, true, CREATED);
    }

    @Test
    void theFieldsOfTheContractAndNotTheHash() {
        JsonObject json = UserJson.user(sara(), List.of());

        assertEquals(Set.of("id", "name", "email", "role", "active", "created_at", "permissions"), json.keySet());
        assertEquals(SARA, json.getString("id"));
        assertEquals("DRIVER", json.getString("role"));
        assertTrue(json.getBoolean("active"));
        assertEquals("2026-11-18T09:00:00Z", json.getString("created_at"));
        assertFalse(json.toString().contains("argon2"), "l'empreinte n'apparaît jamais dans la réponse");
    }

    @Test
    void aPermissionWithoutAnEndIsNull() {
        Permission p = new Permission("perm_11", SARA, PermissionType.ACCESSIBLE, CREATED, null, null);
        JsonObject json = UserJson.permission(p);

        assertEquals(Set.of("id", "type", "start", "end"), json.keySet());
        assertEquals("accessible", json.getString("type"));
        assertEquals("2026-11-18", json.getString("start"));
        assertTrue(json.isNull("end"));
    }

    @Test
    void theDatesAreDaysNotInstants() {
        Instant end = Instant.parse("2027-06-30T00:00:00Z");
        Permission p = new Permission("perm_12", SARA, PermissionType.ELECTRIC, CREATED, end, null);

        assertEquals("2027-06-30", UserJson.permission(p).getString("end"));
    }

    @Test
    void theUserCarriesTheirPermissions() {
        Permission p = new Permission("perm_11", SARA, PermissionType.ACCESSIBLE, CREATED, null, null);
        JsonObject json = UserJson.user(sara(), List.of(p));

        assertEquals(1, json.getJsonArray("permissions").size());
        assertEquals("perm_11", json.getJsonArray("permissions").getJsonObject(0).getString("id"));
    }

    @Test
    void aDayIsReadAsTheStartOfThatDayInUtc() {
        assertEquals(Instant.parse("2027-06-30T00:00:00Z"), UserJson.startOfDay("2027-06-30", "end"));
    }

    @Test
    void aMalformedDateIsRejected() {
        assertThrows(InvalidRequestException.class, () -> UserJson.startOfDay("30/06/2027", "end"));
        assertThrows(InvalidRequestException.class, () -> UserJson.startOfDay("2027-06-30T00:00:00Z", "end"));
    }
}
