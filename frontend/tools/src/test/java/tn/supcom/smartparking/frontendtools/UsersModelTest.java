package tn.supcom.smartparking.frontendtools;

import org.graalvm.polyglot.Context;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Teste le vrai fichier frontend/back-office/js/users-model.js (comptes et autorisations, contrat
 * docs/contrats.md §2.11) via GraalVM JS, sans Node.js.
 */
class UsersModelTest {

    private static final Path JS_FILE = Path.of("..", "back-office", "js", "users-model.js");

    private Context ctx;

    @BeforeEach
    void setUp() throws IOException {
        ctx = FrontendScripts.newJsContext();
        FrontendScripts.load(ctx, JS_FILE);
        ctx.eval("js", """
            globalThis.DAY = '2026-12-08';
            globalThis.SARA = {
              id: 'u_1', name: 'Sara Ben Ali', email: 'sara@exemple.tn', role: 'DRIVER', active: true,
              permissions: [{ id: 'perm_1', type: 'accessible', start: '2026-11-18', end: null }],
            };
            globalThis.USERS = [
              SARA,
              { id: 'u_2', name: 'Émile', email: 'agent@exemple.tn', role: 'OPERATOR', active: true, permissions: [] },
              { id: 'u_3', name: 'ali', email: 'ali@exemple.tn', role: 'DRIVER', active: false, permissions: [] },
            ];
            globalThis.ids = (filters) => filterUsers(USERS, filters).map((u) => u.id).join(' ');
            globalThis.sara = (changes) => userPatch(SARA, { name: SARA.name, role: 'DRIVER', active: true, ...changes }, 'u_2');
            globalThis.newUser = (changes) => readNewUser(
              { name: ' Agent ', email: ' Agent@Exemple.tn ', password: ' motdepasse ', role: 'OPERATOR', ...changes });
            """);
    }

    @AfterEach
    void tearDown() {
        ctx.close();
    }

    private String json(String expr) {
        return ctx.eval("js", "JSON.stringify(" + expr + ")").asString();
    }

    private String text(String expr) {
        return ctx.eval("js", expr).asString();
    }

    private void assertError(String expected, String expr) {
        String errors = json("(" + expr + ").errors");
        assertTrue(errors.contains(expected), errors);
    }

    @Test
    void dateDuJourLocale() {
        assertEquals("2026-02-03", text("today(new Date(2026, 1, 3, 0, 30))"));
    }

    @Test
    void filtresEtTriParNom() {
        assertEquals("u_3 u_2 u_1", text("ids()"));
        assertEquals("u_3 u_1", text("ids({ role: 'DRIVER' })"));
        assertEquals("u_3", text("ids({ active: 'false' })"));
        assertEquals("u_2", text("ids({ text: 'emile' })")); // sans accent ni majuscule
        assertEquals("u_2", text("ids({ text: 'AGENT@' })")); // par email
        assertEquals("u_1", text("ids({ text: 'ali', active: 'true' })"));
        assertEquals("u_1", json("USERS[0].id").replace("\"", "")); // la liste d'origine garde son ordre
    }

    @Test
    void nouveauCompte() {
        assertEquals("{\"errors\":[],\"body\":{\"name\":\"Agent\",\"email\":\"agent@exemple.tn\","
            + "\"password\":\" motdepasse \",\"role\":\"OPERATOR\"}}", json("newUser()"));
        assertError("nom est obligatoire", "newUser({ name: '  ' })");
        assertError("email", "newUser({ email: 'agent' })");
        assertError("mot de passe", "newUser({ password: '1234567' })");
        assertError("rôle", "newUser({ role: 'ADMIN' })");
    }

    @Test
    void modificationSeulsLesChampsModifiesSontEnvoyes() {
        assertEquals("{\"errors\":[],\"patch\":{}}", json("sara({})"));
        assertEquals("{\"errors\":[],\"patch\":{\"active\":false}}", json("sara({ active: false })"));
        assertEquals("{\"errors\":[],\"patch\":{\"name\":\"Sara\",\"role\":\"OPERATOR\"}}",
            json("sara({ name: ' Sara ', role: 'OPERATOR' })"));
        assertError("nom est obligatoire", "sara({ name: '' })");
    }

    @Test
    void sonPropreCompte() {
        String own = "userPatch(USERS[1], { name: 'Émile B.', role: '%s', active: %s }, 'u_2')";
        assertError("propre compte", own.formatted("OPERATOR", "false"));
        assertError("propre compte", own.formatted("DRIVER", "true"));
        assertEquals("{\"errors\":[],\"patch\":{\"name\":\"Émile B.\"}}", json(own.formatted("OPERATOR", "true")));
    }

    @Test
    void etatDUneAutorisation() {
        assertEquals("active", text("permissionStatus({ start: DAY, end: null }, DAY)"));
        assertEquals("active", text("permissionStatus({ start: '2026-01-01', end: DAY }, DAY)")); // dernier jour inclus
        assertEquals("expired", text("permissionStatus({ start: '2026-01-01', end: '2026-12-07' }, DAY)"));
        assertEquals("future", text("permissionStatus({ start: '2026-12-09', end: null }, DAY)"));
    }

    @Test
    void texteDUneAutorisation() {
        assertEquals("PMR", text("describePermission({ type: 'accessible', end: null }, DAY)"));
        assertEquals("Électrique jusqu'au 30/06/2027", text("describePermission({ type: 'electric', end: '2027-06-30' }, DAY)"));
        assertEquals("PMR (expirée le 01/02/2026)", text("describePermission({ type: 'accessible', end: '2026-02-01' }, DAY)"));
    }

    @Test
    void nouvelleAutorisation() {
        assertEquals("{\"errors\":[],\"body\":{\"type\":\"electric\",\"end\":null}}",
            json("readPermission({ type: 'electric', end: '' }, SARA, DAY)"));
        assertEquals("[]", json("readPermission({ type: 'electric', end: DAY }, SARA, DAY).errors"));
        assertError("déjà une autorisation PMR", "readPermission({ type: 'accessible', end: '' }, SARA, DAY)");
        assertError("passée", "readPermission({ type: 'electric', end: '2026-12-07' }, SARA, DAY)");
        // Une autorisation expirée n'empêche pas d'en donner une nouvelle.
        assertEquals("[]", json("""
            readPermission({ type: 'accessible', end: '' },
              { permissions: [{ type: 'accessible', start: '2026-01-01', end: '2026-02-01' }] }, DAY).errors"""));
    }
}
