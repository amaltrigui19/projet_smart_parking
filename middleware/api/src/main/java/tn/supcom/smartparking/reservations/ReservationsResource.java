package tn.supcom.smartparking.reservations;

import jakarta.annotation.security.RolesAllowed;
import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Inject;
import jakarta.json.JsonArray;
import jakarta.json.JsonObject;
import jakarta.json.JsonString;
import jakarta.json.JsonValue;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.SecurityContext;
import org.eclipse.microprofile.jwt.JsonWebToken;
import tn.supcom.smartparking.JsonBody;
import tn.supcom.smartparking.core.exception.InvalidRequestException;
import tn.supcom.smartparking.core.model.ReservationState;
import tn.supcom.smartparking.core.persistence.ReservationRepository;
import tn.supcom.smartparking.core.reservations.ReservationManager;

/**
 * Reservations, sprint 6 (contract §2.8): {@code POST /api/reservations}, {@code GET /api/reservations},
 * {@code GET /api/reservations/{id}}, {@code DELETE /api/reservations/{id}}.
 * This controller only handles HTTP; the rules live in {@link ReservationManager}.
 *
 * <p>The caller is the subject of the JWT ("u_…"). Booking and cancelling are for drivers only: an operator
 * gets the generic {@code 403 forbidden} of the security layer.
 */
@Path("/reservations")
@RequestScoped
@Produces(MediaType.APPLICATION_JSON)
@RolesAllowed({"DRIVER", "OPERATOR"})
public class ReservationsResource {

    @Inject
    ReservationManager manager;

    @Inject
    JsonWebToken token;

    @Context
    SecurityContext security;

    /** Body {@code {"spot": "B2"}} → 201 with the reservation; 404, 403 permission_required, 409. */
    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @RolesAllowed("DRIVER")
    public Response create(String body) {
        String spot = spotOf(JsonBody.readObject(body));
        return Response.status(Response.Status.CREATED)
                .entity(ReservationJson.reservation(manager.create(token.getSubject(), spot)))
                .build();
    }

    /**
     * {@code ?state=&limit=&user=} → 200 with a JSON array, newest first. A driver only gets their own
     * reservations ({@code user} is ignored); an operator gets every one, filtered by {@code user} if given.
     */
    @GET
    public JsonArray list(@QueryParam("state") String state, @QueryParam("limit") String limit,
                          @QueryParam("user") String user) {
        String owner = operator() ? blankToNull(user) : token.getSubject();
        return ReservationJson.list(manager.list(owner, parseState(state), parseLimit(limit)));
    }

    /** → 200; 404 not_found, also for the reservation of another driver. */
    @GET
    @Path("/{id}")
    public JsonObject get(@PathParam("id") String id) {
        return ReservationJson.reservation(manager.get(operator() ? null : token.getSubject(), id));
    }

    /** → 200 with the reservation, now "cancelled"; 404 not_found, 409 cancellation_not_allowed. */
    @DELETE
    @Path("/{id}")
    @RolesAllowed("DRIVER")
    public JsonObject cancel(@PathParam("id") String id) {
        return ReservationJson.reservation(manager.cancel(token.getSubject(), id));
    }

    private boolean operator() {
        return security.isUserInRole("OPERATOR");
    }

    /** The "spot" field of the body: 400 invalid_request if it is missing, empty or not a string. */
    static String spotOf(JsonObject in) {
        JsonValue v = in.get("spot");
        if (!(v instanceof JsonString s) || s.getString().isBlank()) {
            throw new InvalidRequestException("Le champ 'spot' est obligatoire (exemple : \"B2\").");
        }
        return s.getString().trim();
    }

    /** Null or blank = every state; an unknown state is a 400 rather than an empty list (PROVISOIRE). */
    static ReservationState parseState(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return ReservationState.fromValue(value);
        } catch (IllegalArgumentException e) {
            throw new InvalidRequestException("'state' inconnu : " + value + ".");
        }
    }

    /**
     * Null or blank = 20 (contract §2.8). Above 100: 100, like the driver PWA fake API.
     * Not a whole number, or below 1: 400 invalid_request (PROVISOIRE, the contract does not say).
     */
    static int parseLimit(String value) {
        if (value == null || value.isBlank()) {
            return ReservationManager.DEFAULT_LIMIT;
        }
        int limit;
        try {
            limit = Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new InvalidRequestException("'limit' doit être un entier entre 1 et "
                    + ReservationRepository.MAX_LIMIT + ".");
        }
        if (limit < 1) {
            throw new InvalidRequestException("'limit' doit être un entier entre 1 et "
                    + ReservationRepository.MAX_LIMIT + ".");
        }
        return Math.min(limit, ReservationRepository.MAX_LIMIT);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
