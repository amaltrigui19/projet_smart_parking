package tn.supcom.smartparking.security;

import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.core.SecurityContext;
import jakarta.ws.rs.ext.Provider;
import org.eclipse.microprofile.jwt.JsonWebToken;
import tn.supcom.smartparking.iam.exceptions.IamException;
import tn.supcom.smartparking.iam.model.User;
import tn.supcom.smartparking.iam.repository.UserRepository;

/**
 * Checks, on every authenticated request, that the account behind the token still exists, is still
 * active and still has the role written in the token (contract §2.11: "a disabled account can no
 * longer log in, and its tokens in use are refused").
 *
 * <p>Why this filter exists: tokens last one hour and there is no refresh token, so without it
 * {@code PATCH /api/users/{id} {"active": false}} would leave the account working until expiry;
 * the same goes for a role taken away. MicroProfile JWT only checks the signature and {@code exp}:
 * it never reads the database.
 *
 * <p>Cost: one indexed read of {@code users} per authenticated request. Should it ever weigh,
 * the fix is a short-lived cache here, not dropping the check.
 */
@Provider
@Priority(Priorities.AUTHENTICATION + 10)
public class ActiveAccountFilter implements ContainerRequestFilter {

    @Inject
    UserRepository users;

    @Inject
    JsonWebToken token;

    @Override
    public void filter(ContainerRequestContext request) {
        SecurityContext security = request.getSecurityContext();
        if (security == null || security.getUserPrincipal() == null) {
            // Public route (health, login, register, JWKS): nothing to check.
            return;
        }
        String subject = token.getSubject();
        if (subject == null || subject.isBlank()) {
            throw IamException.unauthenticated();
        }
        check(users.findById(subject).orElse(null), roleClaim());
    }

    /** The {@code role} claim of the token (contract §2.2); null if it is absent. */
    private String roleClaim() {
        Object claim = token.getClaim("role");
        return claim == null ? null : claim.toString();
    }

    /**
     * The decision itself, without JAX-RS or CDI, so that the tests can exercise every case.
     *
     * @param user        the account read from the database, null if it no longer exists
     * @param roleInToken the {@code role} claim of the presented token
     * @throws IamException 403 {@code account_disabled} if the account is disabled;
     *                      401 {@code unauthenticated} if it is gone or the role has changed
     */
    static void check(User user, String roleInToken) {
        if (user == null) {
            // The account was removed from the database while its token was still valid.
            throw IamException.unauthenticated();
        }
        if (!user.active()) {
            throw IamException.accountDisabled();
        }
        if (!user.role().name().equals(roleInToken)) {
            // The operator changed the role: the token carries the old one, log in again.
            throw IamException.unauthenticated();
        }
    }
}
