// Configuration page (back office, contract §2.10): spots, forbidden zones, price and delays.
// Checks and computations: config-model.js (unit tested). This file reads the forms and writes the page.
import { callApi, currentUser } from '/shared/js/session.js';
import { compareSpotIds, TYPE_LABELS } from '/admin/js/dashboard-model.js';
import { el, failure, node, showMessage, whileSending } from '/admin/js/admin-ui.js';
import {
  mergeSpots, readZone, SETTINGS, settingsPatch, spotPatch, withoutZone, withSpotType, withZone,
} from '/admin/js/config-model.js';

const LAYOUT_API = '/api/config/layout';
const SETTINGS_API = '/api/config/settings';
const SVG_NS = 'http://www.w3.org/2000/svg';

let layout = null; // contract §4.3
let spots = []; // [{ id, type, max_duration_min, rect_cm }]
let settings = null;
let layoutEditable = false;
let selectedSpot = null; // id
let editedZone = null; // id of the zone being modified, null = new zone

const duration = (spot) => (spot.max_duration_min === null ? '–' : `${spot.max_duration_min} min`);

// ---------- Plan ----------

function svg(tag, attributes = {}, text) {
  const e = document.createElementNS(SVG_NS, tag);
  for (const [k, v] of Object.entries(attributes)) e.setAttribute(k, v);
  if (text !== undefined) e.textContent = text;
  return e;
}

function drawPlan() {
  const container = el('plan');
  const focused = container.contains(document.activeElement) ? document.activeElement.dataset.id : null;
  container.replaceChildren();
  const drawable = spots.filter((s) => s.rect_cm);
  if (!layout?.dimensions_cm || drawable.length === 0) {
    container.append(node('p', { className: 'note', text: 'Plan indisponible.' }));
    return;
  }
  const [width, height] = layout.dimensions_cm;
  const plan = svg('svg', { viewBox: `0 0 ${width} ${height}`, role: 'group', 'aria-label': 'Plan du parking' });
  plan.append(svg('rect', { class: 'ground', width, height, rx: 0.6 }));
  for (const zone of layout.forbidden_zones ?? []) {
    if (!zone.rect_cm) continue;
    const [x, y, w, h] = zone.rect_cm;
    plan.append(
      svg('rect', { class: 'zone', x, y, width: w, height: h }),
      svg('text', { class: 'zone-name', x: x + w / 2, y: y + h / 2 }, zone.id),
    );
  }
  for (const spot of drawable) {
    const [x, y, w, h] = spot.rect_cm;
    const g = svg('g', {
      class: `spot type-${spot.type}`,
      role: 'button',
      tabindex: 0,
      'data-id': spot.id,
      'aria-pressed': spot.id === selectedSpot,
      'aria-label': `Place ${spot.id}, ${TYPE_LABELS[spot.type] ?? spot.type}, ${duration(spot)}`,
    });
    g.append(
      // Slightly smaller than the spot: the selection outline is never hidden by the next spot.
      svg('rect', { x: x + 0.3, y: y + 0.3, width: w - 0.6, height: h - 0.6 }),
      svg('text', { x: x + w / 2, y: y + h / 2 }, spot.id),
      svg('text', { class: 'duration', x: x + w / 2, y: y + h / 2 + 2.4 }, duration(spot)),
    );
    g.addEventListener('click', () => selectSpot(spot.id));
    g.addEventListener('keydown', (event) => {
      if (event.key !== 'Enter' && event.key !== ' ') return;
      event.preventDefault();
      selectSpot(spot.id);
    });
    plan.append(g);
  }
  container.append(plan);
  // The plan is drawn again after each action: the keyboard focus stays on the same spot.
  if (focused) [...plan.querySelectorAll('.spot')].find((g) => g.dataset.id === focused)?.focus();
}

// ---------- Spots ----------

function drawSpotTable() {
  el('spot-rows').replaceChildren(...spots.map((spot) => {
    const edit = node('button', { type: 'button', text: 'Modifier', className: 'button-secondary small', 'aria-label': `Modifier la place ${spot.id}` });
    edit.addEventListener('click', () => {
      selectSpot(spot.id);
      el('spot-type').focus();
    });
    return node('tr', { className: spot.id === selectedSpot ? 'selected' : '' },
      node('th', { scope: 'row', text: spot.id }),
      node('td', { text: TYPE_LABELS[spot.type] ?? spot.type }),
      node('td', { text: duration(spot) }),
      node('td', {}, edit));
  }));
}

function drawSpots() {
  drawPlan();
  drawSpotTable();
}

function selectSpot(id) {
  const spot = spots.find((s) => s.id === id);
  if (!spot) return;
  selectedSpot = id;
  el('spot-title').textContent = `Place ${id}`;
  el('spot-help').hidden = true;
  el('spot-fields').hidden = false;
  el('spot-type').value = spot.type;
  el('spot-duration').value = spot.max_duration_min ?? '';
  showMessage(el('spot-message'), 'info');
  drawSpots();
}

async function saveSpot(event) {
  event.preventDefault();
  const spot = spots.find((s) => s.id === selectedSpot);
  if (!spot) return;
  const message = el('spot-message');
  const { errors, patch } = spotPatch(spot, { type: el('spot-type').value, duration: el('spot-duration').value });
  if (errors.length) return showMessage(message, 'error', errors);
  if (Object.keys(patch).length === 0) return showMessage(message, 'info', 'Aucun changement à enregistrer.');

  const r = await whileSending(el('spot-form'), () =>
    callApi(`/api/config/spots/${encodeURIComponent(spot.id)}`, { method: 'PATCH', body: patch }));
  // The operator may have chosen another spot in the meantime: the message names the one saved.
  if (r.status !== 200) return showMessage(message, 'error', `Place ${spot.id} : ${failure(r)}`);
  Object.assign(spot, patch);
  if (patch.type && layout) layout = withSpotType(layout, spot.id, patch.type);
  drawSpots();
  showMessage(message, 'success', `Place ${spot.id} enregistrée.`);
}

// ---------- Forbidden zones ----------

function drawZones() {
  const zones = layout?.forbidden_zones ?? [];
  el('zone-empty').hidden = !layout || zones.length > 0;
  el('zones-read-only').hidden = layoutEditable || !layout;
  el('zone-form').hidden = !layoutEditable;
  el('zone-list').replaceChildren(...zones.map((zone) => {
    const [x, y, w, h] = zone.rect_cm ?? [];
    const where = zone.rect_cm ? `${w} × ${h} cm, à ${x} cm du bord gauche et ${y} cm du haut` : 'position non renseignée';
    const line = node('li', {}, node('span', { className: 'item-text' }, node('strong', { text: zone.id }), ` · ${where}`));
    if (layoutEditable) {
      const edit = node('button', { type: 'button', text: 'Modifier', className: 'button-secondary small', 'aria-label': `Modifier la zone ${zone.id}` });
      edit.addEventListener('click', () => openZone(zone));
      const remove = node('button', { type: 'button', text: 'Supprimer', className: 'button-secondary small danger', 'aria-label': `Supprimer la zone ${zone.id}` });
      remove.addEventListener('click', () => removeZone(zone.id));
      line.append(edit, remove);
    }
    return line;
  }));
}

// zone = null: empty form for a new zone.
function openZone(zone) {
  editedZone = zone?.id ?? null;
  const [x, y, w, h] = zone?.rect_cm ?? ['', '', '', ''];
  el('zone-title').textContent = zone ? `Zone ${zone.id}` : 'Nouvelle zone';
  el('zone-submit').textContent = zone ? 'Enregistrer la zone' : 'Ajouter la zone';
  el('zone-cancel').hidden = !zone;
  el('zone-id').value = zone?.id ?? '';
  el('zone-x').value = x;
  el('zone-y').value = y;
  el('zone-width').value = w;
  el('zone-height').value = h;
  showMessage(el('zone-message'), 'info');
  if (zone) el('zone-id').focus();
}

// PUT /api/config/layout sends the whole plan. The page changes only once the server has accepted it.
async function saveLayout(next, done) {
  const message = el('zone-message');
  const r = await whileSending(el('zone-form').closest('section'), () => callApi(LAYOUT_API, { method: 'PUT', body: next }));
  if (r.status !== 200) return showMessage(message, 'error', failure(r));
  // Only the zones are taken: the type of a spot may have been saved while this call was running.
  layout = { ...layout, forbidden_zones: next.forbidden_zones };
  openZone(null);
  drawZones();
  drawPlan();
  showMessage(message, 'success', done);
}

function submitZone(event) {
  event.preventDefault();
  const { errors, zone } = readZone({
    id: el('zone-id').value,
    x: el('zone-x').value,
    y: el('zone-y').value,
    width: el('zone-width').value,
    height: el('zone-height').value,
  }, layout, editedZone);
  if (errors.length) return showMessage(el('zone-message'), 'error', errors);
  return saveLayout(withZone(layout, zone, editedZone), `Zone ${zone.id} enregistrée.`);
}

function removeZone(id) {
  if (!window.confirm(`Supprimer la zone interdite « ${id} » ?`)) return;
  saveLayout(withoutZone(layout, id), `Zone ${id} supprimée.`);
}

// ---------- Settings ----------

function fillSettings() {
  for (const { name } of SETTINGS) el('settings-form').elements[name].value = settings[name] ?? '';
  el('currency').textContent = settings.currency ?? 'TND';
}

async function saveSettings(event) {
  event.preventDefault();
  const form = el('settings-form');
  const message = el('settings-message');
  const typed = Object.fromEntries(SETTINGS.map(({ name }) => [name, form.elements[name].value]));
  const { errors, patch } = settingsPatch(settings, typed);
  if (errors.length) return showMessage(message, 'error', errors);
  if (Object.keys(patch).length === 0) return showMessage(message, 'info', 'Aucun changement à enregistrer.');
  const r = await whileSending(form, () => callApi(SETTINGS_API, { method: 'PATCH', body: patch }));
  if (r.status !== 200) return showMessage(message, 'error', failure(r));
  settings = { ...settings, ...patch };
  fillSettings();
  showMessage(message, 'success', 'Réglages enregistrés.');
}

// ---------- Loading ----------

async function loadLayout() {
  const r = await callApi(LAYOUT_API);
  if (r.status === 200 && r.body) return { response: r, editable: true };
  // Server without /api/config/layout: the same plan can be read (not changed) with GET /api/parking.
  return { response: await callApi('/api/parking'), editable: false };
}

async function load() {
  const page = el('page-message');
  showMessage(page, 'info', 'Chargement…');
  const [plan, list, config] = await Promise.all([loadLayout(), callApi('/api/spots'), callApi(SETTINGS_API)]);

  const problems = [];
  if (plan.response.status === 200 && plan.response.body) {
    layout = plan.response.body;
    layoutEditable = plan.editable;
  } else {
    problems.push(`Plan : ${failure(plan.response)}`);
  }
  if (list.status !== 200) problems.push(`Places : ${failure(list)}`);
  spots = mergeSpots(layout, list.body?.spots).sort((a, b) => compareSpotIds(a.id, b.id));
  showMessage(page, 'error', problems);
  drawSpots();
  drawZones();

  if (config.status === 200 && config.body) {
    settings = config.body;
    fillSettings();
    el('settings-form').hidden = false;
  } else {
    showMessage(el('settings-message'), 'error', failure(config));
  }
}

// Without a valid session, protected-page.js already sends back to the login page.
if (currentUser()) {
  el('spot-form').addEventListener('submit', saveSpot);
  el('zone-form').addEventListener('submit', submitZone);
  el('zone-cancel').addEventListener('click', () => openZone(null));
  el('settings-form').addEventListener('submit', saveSettings);
  load();
}
