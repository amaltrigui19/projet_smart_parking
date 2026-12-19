package tn.supcom.smartparking.users;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import tn.supcom.smartparking.core.exception.InvalidRequestException;
import tn.supcom.smartparking.iam.model.Role;

/** Reading of the query parameters of {@code GET /api/users} (§2.11). */
class UsersResourceTest {

    @Test
    void theRolesOfTheContract() {
        assertEquals(Role.DRIVER, UsersResource.parseRole("DRIVER"));
        assertEquals(Role.OPERATOR, UsersResource.parseRole("OPERATOR"));
    }

    @Test
    void noRoleMeansNoFilter() {
        assertNull(UsersResource.parseRole(null));
        assertNull(UsersResource.parseRole("  "));
    }

    @Test
    void anUnknownRoleIsRejected() {
        assertThrows(InvalidRequestException.class, () -> UsersResource.parseRole("ADMIN"));
        assertThrows(InvalidRequestException.class, () -> UsersResource.parseRole("driver"));
    }

    @Test
    void activeIsReadAsABoolean() {
        assertEquals(Boolean.TRUE, UsersResource.parseActive("true"));
        assertEquals(Boolean.FALSE, UsersResource.parseActive("false"));
        assertNull(UsersResource.parseActive(null));
        assertNull(UsersResource.parseActive(""));
    }

    @Test
    void anythingElseThanTrueOrFalseIsRejected() {
        assertThrows(InvalidRequestException.class, () -> UsersResource.parseActive("1"));
        assertThrows(InvalidRequestException.class, () -> UsersResource.parseActive("oui"));
    }
}
