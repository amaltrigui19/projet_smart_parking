package tn.supcom.smartparking.core.exception;

/**
 * The request is well formed but clashes with the current state (HTTP 409), e.g.
 * {@code permission_already_exists} or {@code action_not_allowed} (contract §2.11).
 * The short code is given by the caller: the contract uses a different one per route.
 */
public class ConflictException extends BusinessException {

    public ConflictException(String code, String message) {
        super(code, message);
    }

    /** 409 {@code action_not_allowed}: an operator may not disable themselves nor drop their own role (§2.11). */
    public static ConflictException actionNotAllowed(String message) {
        return new ConflictException("action_not_allowed", message);
    }

    /** 409 {@code permission_already_exists}: the driver already holds a permission of this type (§2.11). */
    public static ConflictException permissionAlreadyExists() {
        return new ConflictException("permission_already_exists",
                "Ce conducteur a déjà une autorisation de ce type.");
    }
}
