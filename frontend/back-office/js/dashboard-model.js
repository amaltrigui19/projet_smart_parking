// Operator dashboard: everything that can be computed without touching the DOM
// (contract docs/contrats.md §2.9). Kept apart from dashboard.js so it can be unit tested
// in Node: frontend/tools/test_dashboard_model.mjs.
//
// GET /api/dashboard does not exist on the server yet (only /spots, /parking,
// /config/polygons and /auth/*). The figures below are therefore computed on the client
// from GET /api/spots and from the WebSocket messages, exactly as contract §2.4 prescribes
// while the real part is missing. The day the route lands, summarise() and occupancyRate()
// are replaced by the body it returns; nothing else moves.

export const STATES = ['free', 'occupied', 'reserved'];
export const STATE_LABELS = { free: 'Libre', occupied: 'Occupée', reserved: 'Réservée' };
export const TYPE_LABELS = { standard: 'Standard', accessible: 'PMR', electric: 'Électrique' };

// The server declares the Pi offline after this long without news (contract §2.9,
// setting pi_offline_min).
export const DEFAULT_PI_OFFLINE_MIN = 3;
// How many alerts the page keeps on screen.
export const ALERT_LOG_SIZE = 20;

const MINUTE_MS = 60 * 1000;
const HOUR_MS = 60 * MINUTE_MS;
const DAY_MS = 24 * HOUR_MS;

const instant = (iso) => {
  const t = Date.parse(iso);
  return Number.isNaN(t) ? null : t;
};

/** Counts per state, in the shape of the `summary` field of GET /api/spots (§2.6). */
export function summarise(spots) {
  const summary = { total: 0, free: 0, occupied: 0, reserved: 0 };
  for (const spot of spots ?? []) {
    summary.total += 1;
    if (STATES.includes(spot?.state)) summary[spot.state] += 1;
  }
  return summary;
}

/**
 * (occupied + reserved) / total, as defined by contract §2.9.
 * Returns null on an empty parking rather than 0, because "no spot" is not "nothing taken".
 */
export function occupancyRate(summary) {
  if (!summary || !summary.total) return null;
  return (summary.occupied + summary.reserved) / summary.total;
}

export function formatRate(rate) {
  return rate === null || rate === undefined ? '–' : `${Math.round(rate * 100)} %`;
}

/** How long a spot has been in its current state, in milliseconds (null if `since` is unusable). */
export function spotDurationMs(spot, now = Date.now()) {
  const start = instant(spot?.since);
  if (start === null) return null;
  const elapsed = now - start;
  // A clock slightly ahead of the server must not display a negative duration.
  return elapsed < 0 ? 0 : elapsed;
}

/**
 * True when an occupied spot has been held longer than its maximum duration
 * (the "overstay" rule of sprint 8; here it only drives the display).
 */
export function isOverstay(spot, now = Date.now()) {
  if (spot?.state !== 'occupied') return false;
  const max = spot?.max_duration_min;
  if (!Number.isFinite(max) || max <= 0) return false;
  const elapsed = spotDurationMs(spot, now);
  return elapsed !== null && elapsed > max * MINUTE_MS;
}

/** Short readable duration: "à l'instant", "7 min", "2 h 05", "3 j 4 h". */
export function formatDuration(ms) {
  if (ms === null || ms === undefined || !Number.isFinite(ms)) return '–';
  if (ms < MINUTE_MS) return "à l'instant";
  if (ms < HOUR_MS) return `${Math.floor(ms / MINUTE_MS)} min`;
  if (ms < DAY_MS) {
    const hours = Math.floor(ms / HOUR_MS);
    const minutes = Math.floor((ms % HOUR_MS) / MINUTE_MS);
    return `${hours} h ${String(minutes).padStart(2, '0')}`;
  }
  const days = Math.floor(ms / DAY_MS);
  return `${days} j ${Math.floor((ms % DAY_MS) / HOUR_MS)} h`;
}

/**
 * Natural order of the spot identifiers: A1 < A2 < A10 < B1.
 * A plain string sort would put A10 before A2, which reads as a bug on the screen.
 */
export function compareSpotIds(a, b) {
  const parts = (id) => String(id ?? '').match(/\d+|\D+/g) ?? [];
  const left = parts(a);
  const right = parts(b);
  for (let i = 0; i < Math.max(left.length, right.length); i += 1) {
    const x = left[i];
    const y = right[i];
    if (x === undefined) return -1;
    if (y === undefined) return 1;
    const bothNumbers = /^\d+$/.test(x) && /^\d+$/.test(y);
    const diff = bothNumbers ? Number(x) - Number(y) : x.localeCompare(y, 'fr');
    if (diff !== 0) return diff;
  }
  return 0;
}

/** The spots of the real-time Map, sorted, ready to be listed in the table. */
export function sortSpots(spots) {
  const list = spots instanceof Map ? [...spots.values()] : [...(spots ?? [])];
  return list.sort((a, b) => compareSpotIds(a?.id, b?.id));
}

/**
 * Adds a WebSocket `event` message to the alert log (contract §2.6, addition validated
 * sprint 5). Returns a NEW list, most recent first, without duplicates and capped.
 * An event already present is replaced, because the server completes it later (`end`).
 */
export function recordAlert(alerts, event, limit = ALERT_LOG_SIZE) {
  if (!event || typeof event !== 'object' || typeof event.type !== 'string') return alerts ?? [];
  const kept = (alerts ?? []).filter((a) => !event.id || a.id !== event.id);
  return [event, ...kept].slice(0, limit);
}

/** One line of the alert list: "10:02 · Voiture à cheval sur A3 et A4". */
export const ALERT_LABELS = {
  straddling: 'Voiture à cheval',
  forbidden_zone: 'Véhicule en zone interdite',
  overstay: 'Durée dépassée',
  unauthorized_special_spot: 'Place spéciale sans autorisation',
};

export function describeAlert(event) {
  const label = ALERT_LABELS[event?.type] ?? event?.type ?? 'Anomalie';
  const spots = Array.isArray(event?.spots) ? event.spots.filter(Boolean) : [];
  if (spots.length > 1) return `${label} sur ${spots.slice(0, -1).join(', ')} et ${spots.at(-1)}`;
  if (spots.length === 1) return `${label} sur ${spots[0]}`;
  if (event?.zone) return `${label} (${event.zone})`;
  return label;
}

/** Reads a `pi_status` WebSocket message into the shape the page displays. */
export function readPiStatus(message) {
  if (!message || typeof message !== 'object') return null;
  return {
    online: message.online === true,
    fps: Number.isFinite(message.fps) ? message.fps : null,
    cpuTemp: Number.isFinite(message.cpu_temp) ? message.cpu_temp : null,
    receivedAt: message.received_at ?? null,
  };
}

/**
 * The Pi is shown offline when it said so, or when it has sent nothing for
 * `offlineMin` minutes (contract §2.9). Returns null while no message has arrived:
 * "unknown" and "offline" are two different things, and showing a red light before the
 * first message would be a false alarm.
 */
export function isPiOnline(status, now = Date.now(), offlineMin = DEFAULT_PI_OFFLINE_MIN) {
  if (!status) return null;
  if (!status.online) return false;
  const received = instant(status.receivedAt);
  if (received === null) return true;
  return now - received <= offlineMin * MINUTE_MS;
}

/** Everything the KPI row shows, from the real-time spots. */
export function buildDashboard(spots, { now = Date.now(), piStatus = null, alerts = [] } = {}) {
  const list = sortSpots(spots);
  const summary = summarise(list);
  return {
    summary,
    occupancyRate: occupancyRate(summary),
    spots: list,
    overstays: list.filter((spot) => isOverstay(spot, now)).map((spot) => spot.id),
    alerts,
    pi: { ...(piStatus ?? {}), online: isPiOnline(piStatus, now) },
  };
}
