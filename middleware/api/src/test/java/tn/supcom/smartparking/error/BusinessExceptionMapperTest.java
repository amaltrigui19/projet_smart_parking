package tn.supcom.smartparking.error;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import tn.supcom.smartparking.core.exception.ConflictException;
import tn.supcom.smartparking.core.exception.ForbiddenException;
import tn.supcom.smartparking.core.exception.InvalidRequestException;
import tn.supcom.smartparking.core.exception.NotFoundException;

/** HTTP status of each family of business errors (contract §2.1). */
class BusinessExceptionMapperTest {

    @Test
    void aMissingResourceIs404() {
        assertEquals(404, BusinessExceptionMapper.status(new NotFoundException("Compte introuvable.")));
    }

    @Test
    void aClashWithTheCurrentStateIs409() {
        assertEquals(409, BusinessExceptionMapper.status(ConflictException.permissionAlreadyExists()));
        assertEquals(409, BusinessExceptionMapper.status(ConflictException.actionNotAllowed("…")));
    }

    @Test
    void aBusinessRefusalIs403() {
        ForbiddenException e = ForbiddenException.permissionRequired("Place PMR.");
        assertEquals(403, BusinessExceptionMapper.status(e));
        assertEquals("permission_required", e.code());
    }

    @Test
    void anythingElseIs400() {
        assertEquals(400, BusinessExceptionMapper.status(new InvalidRequestException("Le corps est vide.")));
    }

    @Test
    void theCodesAreThoseOfTheContract() {
        assertEquals("permission_already_exists", ConflictException.permissionAlreadyExists().code());
        assertEquals("action_not_allowed", ConflictException.actionNotAllowed("…").code());
    }
}
