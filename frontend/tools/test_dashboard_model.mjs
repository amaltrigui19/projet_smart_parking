// Tests of frontend/back-office/js/dashboard-model.js (operator dashboard, contract §2.9).
// Run from the root of the repository: node frontend/tools/test_dashboard_model.mjs
import assert from 'node:assert/strict';
import {
  ALERT_LOG_SIZE,
  buildDashboard,
  compareSpotIds,
  describeAlert,
  formatDuration,
  formatRate,
  isOverstay,
  isPiOnline,
  occupancyRate,
  readPiStatus,
  recordAlert,
  sortSpots,
  spotDurationMs,
  summarise,
} from '../back-office/js/dashboard-model.js';

const NOW = Date.parse('2026-12-04T10:00:00Z');
const minutesAgo = (n) => new Date(NOW - n * 60_000).toISOString();

const SPOTS = [
  { id: 'A1', type: 'accessible', state: 'free', since: minutesAgo(120), max_duration_min: 120 },
  { id: 'A2', type: 'standard', state: 'occupied', since: minutesAgo(30), max_duration_min: 120 },
  { id: 'A10', type: 'standard', state: 'occupied', since: minutesAgo(200), max_duration_min: 120 },
  { id: 'B4', type: 'electric', state: 'reserved', since: minutesAgo(5), max_duration_min: 60 },
];

let passed = 0;
const tests = [];
const test = (name, run) => tests.push([name, run]);

// ---------- summarise / occupancyRate ----------

test('résumé par état', () => {
  assert.deepEqual(summarise(SPOTS), { total: 4, free: 1, occupied: 2, reserved: 1 });
});

test('un état inconnu est compté dans le total mais pas ailleurs', () => {
  const summary = summarise([...SPOTS, { id: 'C1', state: 'broken' }]);
  assert.equal(summary.total, 5);
  assert.equal(summary.free + summary.occupied + summary.reserved, 4);
});

test('résumé vide', () => {
  assert.deepEqual(summarise([]), { total: 0, free: 0, occupied: 0, reserved: 0 });
  assert.deepEqual(summarise(undefined), { total: 0, free: 0, occupied: 0, reserved: 0 });
});

test('taux = (occupées + réservées) / total, contrat §2.9', () => {
  assert.equal(occupancyRate(summarise(SPOTS)), 3 / 4);
});

test('taux null sur un parking vide (et non zéro)', () => {
  assert.equal(occupancyRate(summarise([])), null);
  assert.equal(formatRate(null), '–');
});

test('taux affiché en pourcentage arrondi', () => {
  assert.equal(formatRate(3 / 4), '75 %');
  assert.equal(formatRate(1 / 3), '33 %');
});

// ---------- durées ----------

test('durée depuis le dernier changement', () => {
  assert.equal(spotDurationMs(SPOTS[1], NOW), 30 * 60_000);
});

test('date illisible : durée inconnue, pas une erreur', () => {
  assert.equal(spotDurationMs({ since: 'hier' }, NOW), null);
  assert.equal(spotDurationMs({}, NOW), null);
  assert.equal(formatDuration(null), '–');
});

test('horloge du navigateur en avance : durée bornée à zéro', () => {
  assert.equal(spotDurationMs({ since: new Date(NOW + 60_000).toISOString() }, NOW), 0);
});

test('formats de durée', () => {
  assert.equal(formatDuration(30_000), "à l'instant");
  assert.equal(formatDuration(7 * 60_000), '7 min');
  assert.equal(formatDuration((2 * 60 + 5) * 60_000), '2 h 05');
  assert.equal(formatDuration(27 * 3600_000), '1 j 3 h');
});

// ---------- dépassement de durée ----------

test('place occupée au-delà de sa durée maximale', () => {
  assert.equal(isOverstay(SPOTS[2], NOW), true); // 200 min > 120
  assert.equal(isOverstay(SPOTS[1], NOW), false); // 30 min < 120
});

test('seules les places occupées peuvent dépasser', () => {
  const free = { ...SPOTS[2], state: 'free' };
  const reserved = { ...SPOTS[2], state: 'reserved' };
  assert.equal(isOverstay(free, NOW), false);
  assert.equal(isOverstay(reserved, NOW), false);
});

test('sans durée maximale exploitable, pas de dépassement', () => {
  assert.equal(isOverstay({ ...SPOTS[2], max_duration_min: 0 }, NOW), false);
  assert.equal(isOverstay({ ...SPOTS[2], max_duration_min: null }, NOW), false);
  assert.equal(isOverstay({ ...SPOTS[2], since: 'hier' }, NOW), false);
});

// ---------- tri ----------

test('tri naturel : A2 avant A10', () => {
  assert.deepEqual(
    sortSpots(SPOTS).map((s) => s.id),
    ['A1', 'A2', 'A10', 'B4'],
  );
});

test('le tri accepte la Map de realtime.js', () => {
  const map = new Map(SPOTS.map((s) => [s.id, s]));
  assert.deepEqual(
    sortSpots(map).map((s) => s.id),
    ['A1', 'A2', 'A10', 'B4'],
  );
});

test('comparaison stable et symétrique', () => {
  assert.equal(compareSpotIds('A1', 'A1'), 0);
  assert.ok(compareSpotIds('A1', 'B1') < 0);
  assert.ok(compareSpotIds('B1', 'A1') > 0);
});

// ---------- alertes ----------

const alert = (id, type = 'straddling', extra = {}) => ({ id, type, spots: ['A3', 'A4'], ...extra });

test('la plus récente alerte arrive en tête', () => {
  const list = recordAlert(recordAlert([], alert('evt_1')), alert('evt_2'));
  assert.deepEqual(list.map((a) => a.id), ['evt_2', 'evt_1']);
});

test("un même événement n'apparaît qu'une fois et sa version la plus récente gagne", () => {
  const list = recordAlert(recordAlert([], alert('evt_1')), alert('evt_1', 'straddling', { end: 'plus tard' }));
  assert.equal(list.length, 1);
  assert.equal(list[0].end, 'plus tard');
});

test('le journal est borné', () => {
  let list = [];
  for (let i = 0; i < ALERT_LOG_SIZE + 5; i += 1) list = recordAlert(list, alert(`evt_${i}`));
  assert.equal(list.length, ALERT_LOG_SIZE);
  assert.equal(list[0].id, `evt_${ALERT_LOG_SIZE + 4}`);
});

test('un message mal formé est ignoré sans casser le journal', () => {
  const list = recordAlert([alert('evt_1')], { pas: 'un événement' });
  assert.deepEqual(list.map((a) => a.id), ['evt_1']);
  assert.deepEqual(recordAlert(undefined, null), []);
});

test("texte d'une alerte", () => {
  assert.equal(describeAlert(alert('e', 'straddling')), 'Voiture à cheval sur A3 et A4');
  assert.equal(describeAlert({ type: 'overstay', spots: ['A2'] }), 'Durée dépassée sur A2');
  assert.equal(
    describeAlert({ type: 'forbidden_zone', zone: 'allee1' }),
    'Véhicule en zone interdite (allee1)',
  );
});

test("un type d'alerte inconnu reste lisible", () => {
  assert.equal(describeAlert({ type: 'meteorite', spots: ['A1'] }), 'meteorite sur A1');
});

// ---------- statut du Pi ----------

test('lecture du message pi_status', () => {
  const status = readPiStatus({ online: true, fps: 0.8, cpu_temp: 61, received_at: minutesAgo(1) });
  assert.equal(status.online, true);
  assert.equal(status.fps, 0.8);
  assert.equal(status.cpuTemp, 61);
});

test('champs absents : null, pas NaN', () => {
  const status = readPiStatus({ online: false });
  assert.equal(status.fps, null);
  assert.equal(status.cpuTemp, null);
  assert.equal(status.receivedAt, null);
});

test('tant que rien n\'est arrivé, le Pi est « inconnu » et non « hors ligne »', () => {
  assert.equal(isPiOnline(null, NOW), null);
});

test('Pi en ligne si le message est récent', () => {
  const status = readPiStatus({ online: true, received_at: minutesAgo(1) });
  assert.equal(isPiOnline(status, NOW), true);
});

test('Pi hors ligne après le délai du contrat (pi_offline_min)', () => {
  const status = readPiStatus({ online: true, received_at: minutesAgo(5) });
  assert.equal(isPiOnline(status, NOW), false);
});

test('la dernière volonté MQTT (online: false) est respectée tout de suite', () => {
  const status = readPiStatus({ online: false, received_at: minutesAgo(0) });
  assert.equal(isPiOnline(status, NOW), false);
});

// ---------- vue complète ----------

test('buildDashboard rassemble tout ce que la page affiche', () => {
  const view = buildDashboard(new Map(SPOTS.map((s) => [s.id, s])), {
    now: NOW,
    piStatus: readPiStatus({ online: true, fps: 0.8, cpu_temp: 61, received_at: minutesAgo(1) }),
    alerts: [alert('evt_1')],
  });
  assert.deepEqual(view.summary, { total: 4, free: 1, occupied: 2, reserved: 1 });
  assert.equal(view.occupancyRate, 0.75);
  assert.deepEqual(view.spots.map((s) => s.id), ['A1', 'A2', 'A10', 'B4']);
  assert.deepEqual(view.overstays, ['A10']);
  assert.equal(view.pi.online, true);
  assert.equal(view.alerts.length, 1);
});

test('buildDashboard sur un parking vide ne lève rien', () => {
  const view = buildDashboard(new Map(), { now: NOW });
  assert.equal(view.occupancyRate, null);
  assert.deepEqual(view.overstays, []);
  assert.equal(view.pi.online, null);
});

// ---------- runner ----------

let failed = 0;
for (const [name, run] of tests) {
  try {
    run();
    passed += 1;
    console.log(`  [OK]    ${name}`);
  } catch (error) {
    failed += 1;
    console.log(`  [ECHEC] ${name} : ${error.message}`);
  }
}
console.log(`\n${passed} test(s) réussi(s), ${failed} échec(s)`);
process.exit(failed ? 1 : 0);
