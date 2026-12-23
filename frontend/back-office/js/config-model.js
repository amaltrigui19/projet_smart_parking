// Configuration page (contract §2.10 and §4.3): every rule and computation, WITHOUT the DOM.
// Unit tested (frontend/tools, ConfigModelTest). config.js only reads the form and writes the page.
// These checks give a quick answer to the operator; the server checks everything again.

export const SPOT_TYPES = ['standard', 'accessible', 'electric'];
const VALID_ID = /^[A-Za-z0-9_-]+$/;

// Editable settings (contract §2.10). "currency" is shown but never edited.
export const SETTINGS = [
  { name: 'hourly_rate', label: 'Tarif horaire', decimal: true, min: 0 },
  { name: 'lock_min', label: 'Durée du verrou de guidage', min: 1 },
  { name: 'arrival_confirmation_s', label: "Délai de confirmation d'arrivée", min: 1 },
  { name: 'reservation_timeout_min', label: 'Expiration d\'une réservation', min: 1 },
  { name: 'end_warning_min', label: 'Avertissement avant la fin', min: 1 },
  { name: 'pi_offline_min', label: 'Pi considéré hors ligne après', min: 1 },
];

// Integer typed in a form field, or null ("", "12.5", "abc"…).
export function readInteger(text) {
  const t = String(text ?? '').trim();
  return /^-?\d+$/.test(t) ? Number(t) : null;
}

// Decimal typed in a form field, comma or point, or null.
export function readDecimal(text) {
  const t = String(text ?? '').trim().replace(',', '.');
  return /^-?\d+(\.\d+)?$/.test(t) ? Number(t) : null;
}

// The plan gives the position of the spots, GET /api/spots gives their maximum duration.
// A spot missing from one of the two is kept, with null for what is unknown.
export function mergeSpots(layout, spots) {
  const merged = new Map();
  for (const s of layout?.spots ?? []) {
    merged.set(s.id, { id: s.id, type: s.type, max_duration_min: null, rect_cm: s.rect_cm ?? null });
  }
  for (const s of spots ?? []) {
    const known = merged.get(s.id) ?? { id: s.id, rect_cm: null };
    merged.set(s.id, { ...known, type: s.type, max_duration_min: s.max_duration_min ?? null });
  }
  return [...merged.values()];
}

// Body of PATCH /api/config/spots/{id}: only the fields that changed. { errors, patch }
export function spotPatch(spot, { type, duration }) {
  const errors = [];
  const patch = {};
  if (!SPOT_TYPES.includes(type)) errors.push('Type de place inconnu.');
  else if (type !== spot.type) patch.type = type;
  const minutes = readInteger(duration);
  if (minutes === null || minutes < 1) {
    errors.push('La durée maximale doit être un nombre entier de minutes, au moins 1.');
  } else if (minutes !== spot.max_duration_min) {
    patch.max_duration_min = minutes;
  }
  return { errors, patch };
}

// Forbidden zone typed by the operator → { errors, zone }. previousId: id of the zone being modified.
export function readZone({ id, x, y, width, height }, layout, previousId = null) {
  const errors = [];
  const name = String(id ?? '').trim();
  if (!VALID_ID.test(name)) {
    errors.push('Le nom est obligatoire : lettres sans accent, chiffres, - et _.');
  } else {
    // Same rule as places.json: spots and zones share their identifiers.
    const taken = [
      ...(layout.spots ?? []).map((s) => s.id),
      ...(layout.forbidden_zones ?? []).map((z) => z.id).filter((z) => z !== previousId),
    ];
    if (taken.includes(name)) errors.push(`Le nom « ${name} » est déjà utilisé.`);
  }
  const rect = [x, y, width, height].map(readInteger);
  if (rect.includes(null)) {
    errors.push('La position et la taille doivent être des centimètres entiers.');
  } else {
    const [left, top, w, h] = rect;
    const [planWidth, planHeight] = layout.dimensions_cm ?? [Infinity, Infinity];
    if (w < 1 || h < 1) errors.push('La largeur et la hauteur doivent être au moins 1 cm.');
    if (left < 0 || top < 0 || left + w > planWidth || top + h > planHeight) {
      errors.push(`La zone sort du plan (${planWidth} × ${planHeight} cm).`);
    }
  }
  return { errors, zone: { id: name, rect_cm: rect } };
}

// New plan with this zone added, or put in the place of previousId. The plan received is not modified.
export function withZone(layout, zone, previousId = null) {
  const zones = layout.forbidden_zones ?? [];
  const exists = zones.some((z) => z.id === previousId);
  return {
    ...layout,
    forbidden_zones: exists
      ? zones.map((z) => (z.id === previousId ? { ...z, ...zone } : z))
      : [...zones, zone],
  };
}

export function withoutZone(layout, id) {
  return { ...layout, forbidden_zones: (layout.forbidden_zones ?? []).filter((z) => z.id !== id) };
}

// The whole plan is sent by PUT /api/config/layout: it must carry the type just changed on a spot,
// otherwise saving a zone would bring the old type back.
export function withSpotType(layout, id, type) {
  return { ...layout, spots: (layout.spots ?? []).map((s) => (s.id === id ? { ...s, type } : s)) };
}

// Body of PATCH /api/config/settings: only the fields that changed. { errors, patch }
export function settingsPatch(current, typed) {
  const errors = [];
  const patch = {};
  for (const { name, label, decimal, min } of SETTINGS) {
    const value = decimal ? readDecimal(typed[name]) : readInteger(typed[name]);
    if (value === null || value < min) {
      errors.push(`${label} : ${decimal ? 'nombre' : 'nombre entier'} attendu, au moins ${min}.`);
    } else if (value !== current[name]) {
      patch[name] = value;
    }
  }
  return { errors, patch };
}
