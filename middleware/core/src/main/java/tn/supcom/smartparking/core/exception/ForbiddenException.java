package tn.supcom.smartparking.core.exception;

/**
 * The caller is known but is not allowed to do this (HTTP 403), e.g. {@code permission_required}:
 * booking an accessible or electric spot without a permission in force (contract §2.8).
 * The generic {@code forbidden} (wrong role) is answered by the security layer, not here.
 */
public class ForbiddenException extends BusinessException {

    public ForbiddenException(String code, String message) {
        super(code, message);
    }

    /** 403 {@code permission_required}: accessible or electric spot without a permission (§2.8). */
    public static ForbiddenException permissionRequired(String message) {
        return new ForbiddenException("permission_required", message);
    }
}
