package tn.supcom.smartparking.frontendtools;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Teste le vrai fichier frontend/shared/js/realtime.js (contrat docs/contrats.md §1.4) via
 * GraalVM JS, avec un faux WebSocket et un faux minuteur, sans Node.js.
 *
 * Chaque cas s'exécute dans un seul appel eval() : le minuteur du harnais (setTimeout) résout
 * tout de suite, donc le moteur JS vide complètement sa file de micro-tâches (tous les "await")
 * avant que eval() ne rende la main à Java ; aucune boucle d'événements n'est nécessaire.
 */
class RealtimeTest {

    private static final Path JS_FILE = Path.of("..", "shared", "js", "realtime.js");

    // Traduction directe de l'ancien frontend/tools/test_realtime.mjs (faux WebSocket, état
    // complet de référence, mount() qui remplace toutes les dépendances de startRealtime).
    private static final String HARNESS = """
        function setTimeout(fn) { fn(); } // résolution immédiate : pas de vraie boucle d'événements ici

        class FakeWebSocket {
          constructor(url) {
            this.url = url;
            this.closed = false;
            FakeWebSocket.instances.push(this);
          }
          open() { if (this.onopen) this.onopen(); }
          receive(obj) {
            if (this.onmessage) this.onmessage({ data: typeof obj === 'string' ? obj : JSON.stringify(obj) });
          }
          drop(code = 1006) { this.closed = true; if (this.onclose) this.onclose({ code }); }
          close(code = 1000) { if (!this.closed) this.drop(code); }
        }
        FakeWebSocket.instances = [];
        function last() { return FakeWebSocket.instances.at(-1); }

        const FULL_STATE = {
          parking: 'P1',
          spots: [
            { id: 'A1', type: 'accessible', state: 'free', since: '2026-11-20T08:00:00Z', max_duration_min: 120 },
            { id: 'A3', type: 'standard', state: 'free', since: '2026-11-20T10:00:00Z', max_duration_min: 120 },
            { id: 'B4', type: 'electric', state: 'reserved', since: '2026-11-20T09:58:40Z', max_duration_min: 60 },
          ],
        };
        function ok(body = FULL_STATE) { return { status: 200, body: JSON.parse(JSON.stringify(body)) }; }
        function settle() { return new Promise((r) => setTimeout(r, 0)); }

        function mount(overrides = {}) {
          FakeWebSocket.instances = [];
          const log = { changes: [], statuses: [], others: [], expirations: 0, loads: 0, timers: [] };
          const responses = overrides.responses || [];
          const rt = startRealtime({
            WebSocket: FakeWebSocket,
            readToken: () => ('token' in overrides ? overrides.token : 'test-token'),
            url: (t) => `ws://test/api/ws/spots?token=${t}`,
            loadSpots: async () => { log.loads += 1; return responses.length ? responses.shift() : ok(); },
            onSessionExpired: () => { log.expirations += 1; },
            isOnline: () => overrides.online ?? true,
            timer: {
              set: (f, ms) => { log.timers.push({ f, ms }); return log.timers.length; },
              clear: () => {},
            },
            onChange: (spot, state) => log.changes.push(`${spot}:${state}`),
            onStatus: (s, d) => log.statuses.push(d && d.delay ? `${s}(${d.delay})` : s),
            onOtherMessage: (m) => log.others.push(m.type),
          });
          const tick = () => log.timers.at(-1).f();
          return { rt, log, tick };
        }
        """;

    private Context ctx;

    @BeforeEach
    void setUp() throws IOException {
        ctx = FrontendScripts.newJsContext();
        FrontendScripts.load(ctx, JS_FILE);
        FrontendScripts.exposeOnGlobal(ctx, "RECONNECT_DELAYS_MS", "STATUS");
    }

    @AfterEach
    void tearDown() {
        ctx.close();
    }

    /** Exécute un scénario ; une erreur JS (assertion ratée ou exception) échoue le test JUnit. */
    private void run(String body) {
        String script = HARNESS + "\nglobalThis.__error = null;\n(async () => {\n  try {\n"
            + body + "\n  } catch (e) { globalThis.__error = String((e && e.stack) || e); }\n})();";
        ctx.eval("js", script);
        Value error = ctx.eval("js", "globalThis.__error");
        assertNull(error.isNull() ? null : error.asString(), () -> error.isNull() ? null : error.asString());
    }

    @Test
    void urlDuWebSocket() {
        run("""
            if (webSocketUrl('a.b c', { protocol: 'https:', host: 'exemple.tn' })
                !== 'wss://exemple.tn/api/ws/spots?token=a.b%20c') throw new Error('https');
            if (webSocketUrl('t', { protocol: 'http:', host: 'localhost:8000' })
                !== 'ws://localhost:8000/api/ws/spots?token=t') throw new Error('http');
            """);
    }

    @Test
    void demarrageEtatCompletPuisConnecte() {
        run("""
            const { rt, log } = mount();
            if (last().url !== 'ws://test/api/ws/spots?token=test-token') throw new Error('url');
            if (JSON.stringify(log.statuses) !== '["connecting"]') throw new Error('statuses=' + JSON.stringify(log.statuses));
            last().open();
            await settle();
            if (log.loads !== 1) throw new Error('loads=' + log.loads);
            if (JSON.stringify(log.changes) !== '["A1:free","A3:free","B4:reserved"]') throw new Error('changes=' + JSON.stringify(log.changes));
            if (rt.status !== STATUS.CONNECTED) throw new Error('status=' + rt.status);
            if (rt.spots.get('B4').type !== 'electric') throw new Error('type');
            """);
    }

    @Test
    void unMessageMetAJourLaPlace() {
        run("""
            const { rt, log } = mount();
            last().open();
            await settle();
            last().receive({ spot: 'A3', state: 'occupied', since: '2026-11-20T10:02:11Z' });
            if (log.changes.at(-1) !== 'A3:occupied') throw new Error('changes=' + JSON.stringify(log.changes));
            if (rt.spots.get('A3').state !== 'occupied') throw new Error('state');
            if (rt.spots.get('A3').since !== '2026-11-20T10:02:11Z') throw new Error('since');
            if (rt.spots.get('A3').type !== 'standard') throw new Error('type gardé');
            """);
    }

    @Test
    void messagesIgnores() {
        run("""
            const { rt, log } = mount();
            last().open();
            await settle();
            const before = log.changes.length;
            last().receive('pas du JSON');
            last().receive({ spot: 'A3', state: 'parked', since: '2026-11-20T10:05:00Z' });
            last().receive({ spot: 'A3"]', state: 'occupied' });
            last().receive({ spot: 'A3', state: 'occupied', since: '2026-11-20T09:00:00Z' });
            last().receive({ place: 'A3', etat: 'occupee', depuis: '2026-11-20T10:05:00Z' });
            if (log.changes.length !== before) throw new Error('changes=' + JSON.stringify(log.changes));
            if (rt.spots.get('A3').state !== 'free') throw new Error('state');
            """);
    }

    @Test
    void messageAvecTypeTransmisAOnOtherMessage() {
        run("""
            const { log } = mount();
            last().open();
            await settle();
            last().receive({ type: 'event', event: { type: 'straddling', spots: ['A3', 'A4'] } });
            if (JSON.stringify(log.others) !== '["event"]') throw new Error('others=' + JSON.stringify(log.others));
            """);
    }

    @Test
    void messagesRecusPendantLeChargementAppliquesApres() {
        run("""
            const { rt, log } = mount();
            last().open();
            last().receive({ spot: 'A3', state: 'occupied', since: '2026-11-20T10:02:11Z' });
            last().receive({ spot: 'A1', state: 'occupied', since: '2026-11-20T07:00:00Z' });
            await settle();
            if (JSON.stringify(log.changes) !== '["A1:free","A3:free","B4:reserved","A3:occupied"]')
              throw new Error('changes=' + JSON.stringify(log.changes));
            if (rt.spots.get('A1').state !== 'free') throw new Error('A1');
            """);
    }

    @Test
    void coupureReconnexionAvecDelaiCroissant() {
        run("""
            const { log, tick } = mount();
            last().open();
            await settle();
            last().drop();
            await settle();
            for (let i = 0; i < 4; i += 1) {
              tick();
              last().drop();
              await settle();
            }
            if (JSON.stringify(log.timers.map((t) => t.ms)) !== '[1000,2000,5000,10000,10000]')
              throw new Error('delays=' + JSON.stringify(log.timers.map((t) => t.ms)));
            if (JSON.stringify(RECONNECT_DELAYS_MS) !== '[1000,2000,5000,10000]') throw new Error('const');
            if (!log.statuses.includes('reconnecting(1000)')) throw new Error('status manquant');
            if (FakeWebSocket.instances.length !== 5) throw new Error('instances=' + FakeWebSocket.instances.length);
            """);
    }

    @Test
    void reconnexionReussieRechargeEtatEtDelaiRepartAUneSeconde() {
        run("""
            const after = JSON.parse(JSON.stringify(FULL_STATE));
            after.spots[0].state = 'occupied';
            after.spots[0].since = '2026-11-20T10:30:00Z';
            const { rt, log, tick } = mount({ responses: [ok(), ok(), ok(after)] });
            last().open();
            await settle();
            last().drop();
            await settle();
            tick();
            last().drop();
            await settle();
            tick();
            last().open();
            await settle();
            if (log.loads !== 3) throw new Error('loads=' + log.loads);
            if (rt.spots.get('A1').state !== 'occupied') throw new Error('A1');
            if (rt.status !== STATUS.CONNECTED) throw new Error('status=' + rt.status);
            last().drop();
            await settle();
            if (log.timers.at(-1).ms !== 1000) throw new Error('delai pas repart\\u00e9');
            """);
    }

    @Test
    void sessionExpireeSur401SurGetApiSpots() {
        run("""
            const { rt, log } = mount({ responses: [{ status: 401, body: { error: 'unauthenticated' } }] });
            last().open();
            await settle();
            if (log.expirations !== 1) throw new Error('expirations=' + log.expirations);
            if (last().closed !== true) throw new Error('closed');
            if (log.timers.length !== 0) throw new Error('timers=' + log.timers.length);
            if (rt.status !== STATUS.OFFLINE) throw new Error('status=' + rt.status);
            """);
    }

    @Test
    void poigneeDeMainRefuseePuis401SessionExpiree() {
        run("""
            const { log } = mount({ responses: [{ status: 401, body: null }] });
            last().drop();
            await settle();
            if (log.expirations !== 1) throw new Error('expirations');
            if (log.timers.length !== 0) throw new Error('timers');
            """);
    }

    @Test
    void fermeture4401SessionExpiree() {
        run("""
            const { log } = mount();
            last().open();
            await settle();
            last().drop(4401);
            await settle();
            if (log.expirations !== 1) throw new Error('expirations');
            if (log.timers.length !== 0) throw new Error('timers');
            """);
    }

    @Test
    void pasDeJetonAucunWebSocket() {
        run("""
            const { log } = mount({ token: null });
            if (FakeWebSocket.instances.length !== 0) throw new Error('instances');
            if (log.expirations !== 1) throw new Error('expirations');
            """);
    }

    @Test
    void serveurInjoignableStatutOffline() {
        run("""
            const { log } = mount({ responses: [{ status: 0, body: null }] });
            last().drop();
            await settle();
            if (log.statuses.at(-1) !== 'offline(1000)') throw new Error('status=' + log.statuses.at(-1));
            """);
    }

    @Test
    void stopFermetureProprePasDeReconnexion() {
        run("""
            const { rt, log } = mount();
            last().open();
            await settle();
            rt.stop();
            await settle();
            if (last().closed !== true) throw new Error('closed');
            if (log.timers.length !== 0) throw new Error('timers');
            """);
    }

    @Test
    void colorSpotUneSeuleClasseDEtat() {
        run("""
            const classes = new Set(['free']);
            const element = {
              classList: {
                remove: (...c) => c.forEach((x) => classes.delete(x)),
                add: (c) => classes.add(c),
              },
              setAttribute() {},
            };
            const root = { querySelector: (s) => (s === '[data-spot="A3"]' ? element : null) };
            if (colorSpot(root, 'A3', 'occupied') !== true) throw new Error('true attendu');
            if (JSON.stringify([...classes]) !== '["occupied"]') throw new Error('classes=' + JSON.stringify([...classes]));
            if (colorSpot(root, 'Z9', 'free') !== false) throw new Error('place inconnue');
            if (colorSpot(root, 'A3', 'parked') !== false) throw new Error('etat inconnu');
            """);
    }
}
