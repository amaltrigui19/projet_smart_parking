package tn.supcom.smartparking.users;

import jakarta.annotation.security.RolesAllowed;
import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Inject;
import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonObject;
import jakarta.json.JsonValue;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.eclipse.microprofile.jwt.JsonWebToken;
import tn.supcom.smartparking.JsonBody;
import tn.supcom.smartparking.core.exception.ConflictException;
import tn.supcom.smartparking.core.exception.InvalidRequestException;
import tn.supcom.smartparking.core.exception.NotFoundException;
import tn.supcom.smartparking.core.model.Permission;
import tn.supcom.smartparking.core.model.PermissionType;
import tn.supcom.smartparking.core.persistence.PermissionRepository;
import tn.supcom.smartparking.iam.managers.AuthenticationManager;
import tn.supcom.smartparking.iam.model.Role;
import tn.supcom.smartparking.iam.model.User;
import tn.supcom.smartparking.iam.repository.UserRepository;

/**
 * Accounts and accessible/electric permissions, for the operator only (contract §2.11):
 * {@code GET/POST /api/users}, {@code PATCH /api/users/{id}},
 * {@code POST/DELETE /api/users/{id}/permissions}.
 *
 * <p>The password hash never leaves this layer ({@link UserJson}).
 */
@Path("/users")
@RequestScoped
@Produces(MediaType.APPLICATION_JSON)
@RolesAllowed("OPERATOR")
public class UsersResource {

    @Inject
    UserRepository users;

    @Inject
    PermissionRepository permissions;

    @Inject
    AuthenticationManager authentication;

    @Inject
    JsonWebToken token;

    /** → 200 with the accounts, newest first; each one carries its permissions. */
    @GET
    public JsonArray list(@QueryParam("role") String role, @QueryParam("active") String active) {
        JsonArrayBuilder out = Json.createArrayBuilder();
        for (User u : users.findAll(parseRole(role), parseActive(active))) {
            out.add(UserJson.user(u, permissions.findByUser(u.id())));
        }
        return out.build();
    }

    /** Body {@code {name, email, password, role}} → 201; 409 email_already_exists, 400 invalid_request. */
    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    public Response create(String body) {
        JsonObject in = JsonBody.readObject(body);
        String password = text(in, "password");
        if (password == null) {
            throw new InvalidRequestException("Le mot de passe est obligatoire.");
        }
        // Without "role", the account is a driver, like a public registration.
        Role role = Optional.ofNullable(parseRole(text(in, "role"))).orElse(Role.DRIVER);
        char[] secret = password.toCharArray();
        try {
            User created = authentication.createAccount(text(in, "name"), text(in, "email"), secret, role);
            // A new account has no permission yet.
            return Response.status(Response.Status.CREATED).entity(UserJson.user(created, List.of())).build();
        } finally {
            // AuthenticationManager leaves the clearing to its caller.
            Arrays.fill(secret, '\0');
        }
    }

    /** Body {@code {name?, role?, active?}} → 200; 404 not_found, 409 action_not_allowed. */
    @PATCH
    @Path("/{id}")
    @Consumes(MediaType.APPLICATION_JSON)
    public JsonObject update(@PathParam("id") String id, String body) {
        JsonObject in = JsonBody.readObject(body);
        String name = text(in, "name");
        Role role = in.containsKey("role") ? parseRole(text(in, "role")) : null;
        Boolean active = flag(in, "active");
        if (name == null && role == null && active == null) {
            throw new InvalidRequestException("Indiquez au moins un champ : name, role ou active.");
        }
        checkNotLockingThemselvesOut(id, role, active);

        User updated = users.update(id, name, role, active)
                .orElseThrow(() -> new NotFoundException("Compte introuvable."));
        return UserJson.user(updated, permissions.findByUser(updated.id()));
    }

    /** Body {@code {type, end?}} → 201; 404 not_found, 409 permission_already_exists. */
    @POST
    @Path("/{id}/permissions")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response grant(@PathParam("id") String id, String body) {
        User user = users.findById(id).orElseThrow(() -> new NotFoundException("Compte introuvable."));
        JsonObject in = JsonBody.readObject(body);

        PermissionType type;
        try {
            type = PermissionType.fromValue(text(in, "type"));
        } catch (IllegalArgumentException e) {
            throw new InvalidRequestException("'type' doit être accessible ou electric.");
        }
        Instant start = Instant.now();
        Instant end = endOf(in, start);

        if (permissions.hasValid(user.id(), type, start)) {
            throw ConflictException.permissionAlreadyExists();
        }
        Permission saved = permissions.create(
                new Permission(null, user.id(), type, start, end, token.getSubject()));
        return Response.status(Response.Status.CREATED).entity(UserJson.permission(saved)).build();
    }

    /** → 204; 404 not_found if the permission does not exist or belongs to someone else. */
    @DELETE
    @Path("/{id}/permissions/{pid}")
    public Response revoke(@PathParam("id") String id, @PathParam("pid") String permissionId) {
        if (!permissions.delete(id, permissionId)) {
            throw new NotFoundException("Autorisation introuvable.");
        }
        return Response.noContent().build();
    }

    /** A string field of the body; null if it is absent or null. 400 if it is of another type. */
    static String text(JsonObject in, String field) {
        if (!in.containsKey(field) || in.isNull(field)) {
            return null;
        }
        if (in.get(field).getValueType() != JsonValue.ValueType.STRING) {
            throw new InvalidRequestException("'" + field + "' doit être une chaîne de caractères.");
        }
        return in.getString(field);
    }

    /** A boolean field of the body; null if it is absent or null. 400 if it is of another type. */
    static Boolean flag(JsonObject in, String field) {
        if (!in.containsKey(field) || in.isNull(field)) {
            return null;
        }
        JsonValue.ValueType type = in.get(field).getValueType();
        if (type == JsonValue.ValueType.TRUE) {
            return Boolean.TRUE;
        }
        if (type == JsonValue.ValueType.FALSE) {
            return Boolean.FALSE;
        }
        throw new InvalidRequestException("'" + field + "' doit valoir true ou false.");
    }

    /** {@code end} of the body: absent or null = no end; otherwise a day, which must come after {@code start}. */
    private static Instant endOf(JsonObject in, Instant start) {
        if (!in.containsKey("end") || in.isNull("end")) {
            return null;
        }
        if (in.get("end").getValueType() != JsonValue.ValueType.STRING) {
            throw new InvalidRequestException("'end' doit être une date au format AAAA-MM-JJ ou null.");
        }
        Instant end = UserJson.startOfDay(in.getString("end"), "end");
        if (!end.isAfter(start)) {
            throw new InvalidRequestException("'end' doit être postérieure à aujourd'hui.");
        }
        return end;
    }

    /**
     * An operator may not disable themselves nor take away their own role: without this, the last
     * operator can lock everyone out of the back-office (contract §2.11, 409 action_not_allowed).
     */
    private void checkNotLockingThemselvesOut(String targetId, Role role, Boolean active) {
        if (!targetId.equals(token.getSubject())) {
            return;
        }
        if (Boolean.FALSE.equals(active)) {
            throw ConflictException.actionNotAllowed("Vous ne pouvez pas désactiver votre propre compte.");
        }
        if (role != null && role != Role.OPERATOR) {
            throw ConflictException.actionNotAllowed("Vous ne pouvez pas retirer votre propre rôle d'exploitant.");
        }
    }

    /** A role of the contract; 400 if it is unknown. Null or blank = no filter. */
    static Role parseRole(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Role.valueOf(value);
        } catch (IllegalArgumentException e) {
            throw new InvalidRequestException("'role' doit être DRIVER ou OPERATOR.");
        }
    }

    /** {@code active=true} or {@code active=false}; 400 for anything else. Null or blank = no filter. */
    static Boolean parseActive(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        if ("true".equals(value)) {
            return Boolean.TRUE;
        }
        if ("false".equals(value)) {
            return Boolean.FALSE;
        }
        throw new InvalidRequestException("'active' doit valoir true ou false.");
    }
}
