package tn.supcom.smartparking.security;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import tn.supcom.smartparking.iam.exceptions.IamException;
import tn.supcom.smartparking.iam.model.Role;
import tn.supcom.smartparking.iam.model.User;

/**
 * The decision of {@link ActiveAccountFilter}: a token stays valid for an hour, so the account
 * behind it is re-read on every request (contract §2.11).
 */
class ActiveAccountFilterTest {

    private static final Instant CREATED = Instant.parse("2026-11-18T09:00:00Z");

    private static User account(Role role, boolean active) {
        return new User("u_6543a1f0aabbccddeeff0011", "Sara", "sara@exemple.tn", "$argon2id$h", role, active, CREATED);
    }

    @Test
    void anActiveAccountWithTheSameRolePassesThrough() {
        assertDoesNotThrow(() -> ActiveAccountFilter.check(account(Role.DRIVER, true), "DRIVER"));
        assertDoesNotThrow(() -> ActiveAccountFilter.check(account(Role.OPERATOR, true), "OPERATOR"));
    }

    @Test
    void aDisabledAccountIsRefusedEvenWithAValidToken() {
        IamException e = assertThrows(IamException.class,
                () -> ActiveAccountFilter.check(account(Role.DRIVER, false), "DRIVER"));
        assertEquals(403, e.status());
        assertEquals("account_disabled", e.code());
    }

    /** The operator demoted them: the token still says OPERATOR, the database says DRIVER. */
    @Test
    void aRoleTakenAwayInvalidatesTheToken() {
        IamException e = assertThrows(IamException.class,
                () -> ActiveAccountFilter.check(account(Role.DRIVER, true), "OPERATOR"));
        assertEquals(401, e.status());
        assertEquals("unauthenticated", e.code());
    }

    @Test
    void anAccountGoneFromTheDatabaseIsRefused() {
        IamException e = assertThrows(IamException.class, () -> ActiveAccountFilter.check(null, "DRIVER"));
        assertEquals(401, e.status());
        assertEquals("unauthenticated", e.code());
    }

    @Test
    void aTokenWithoutARoleClaimIsRefused() {
        assertThrows(IamException.class, () -> ActiveAccountFilter.check(account(Role.DRIVER, true), null));
    }

    /** A disabled account is reported as disabled, not as a stale role, whatever the claim says. */
    @Test
    void disabledComesBeforeTheRoleCheck() {
        IamException e = assertThrows(IamException.class,
                () -> ActiveAccountFilter.check(account(Role.DRIVER, false), "OPERATOR"));
        assertEquals("account_disabled", e.code());
    }
}
