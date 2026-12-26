package tn.supcom.smartparking.error;

import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;
import tn.supcom.smartparking.core.exception.BusinessException;
import tn.supcom.smartparking.core.exception.ConflictException;
import tn.supcom.smartparking.core.exception.ForbiddenException;
import tn.supcom.smartparking.core.exception.NotFoundException;

/** Maps the business errors of core to HTTP responses in the contract format. */
@Provider
public class BusinessExceptionMapper implements ExceptionMapper<BusinessException> {

    @Override
    public Response toResponse(BusinessException e) {
        return ErrorResponses.of(status(e), e.code(), e.getMessage());
    }

    /**
     * 404 for a missing resource, 403 for a business refusal (permission_required), 409 for a clash with the
     * current state, 400 otherwise (contract §2.1).
     */
    static int status(BusinessException e) {
        if (e instanceof NotFoundException) {
            return 404;
        }
        if (e instanceof ForbiddenException) {
            return 403;
        }
        if (e instanceof ConflictException) {
            return 409;
        }
        return 400;
    }
}
