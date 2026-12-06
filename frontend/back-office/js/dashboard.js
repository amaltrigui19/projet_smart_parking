// Operator dashboard (contract §2.9): live figures, spot table, alerts and Pi status.
// Everything that can be computed without the DOM lives in dashboard-model.js, which is
// unit tested; this file only reads it and writes into the page.
//
// Data sources: GET /api/spots and the WebSocket /api/ws/spots, both through
// shared/js/realtime.js. GET /api/dashboard (contract §2.9) is not implemented on the
// server yet; when it is, only buildDashboard() below changes.
import { currentUser } from '/shared/js/session.js';
import { startRealtime, showStatus, STATUS } from '/shared/js/realtime.js';
import {
  buildDashboard,
  describeAlert,
  formatDuration,
  formatRate,
  readPiStatus,
  recordAlert,
  spotDurationMs,
  STATE_LABELS,
  TYPE_LABELS,
} from '/admin/js/dashboard-model.js';

// The durations on screen are recomputed on this beat, so "7 min" does not stay frozen
// while no WebSocket message arrives.
const TICK_MS = 30_000;

const text = (id, value) => {
  const element = document.getElementById(id);
  if (element) element.textContent = value;
};

const time = (iso) => {
  const date = iso ? new Date(iso) : new Date();
  return Number.isNaN(date.getTime()) ? '' : date.toLocaleTimeString('fr-FR');
};

// Without a valid session, protected-page.js already sends back to the login page.
if (currentUser()) {
  const tableBody = document.getElementById('spot-rows');
  const emptyRow = document.getElementById('spot-empty');
  const alertList = document.getElementById('alert-list');
  const alertEmpty = document.getElementById('alert-empty');
  const piBadge = document.getElementById('pi-state');
  const container = document.getElementById('dashboard');

  let alerts = [];
  let piStatus = null;
  let loaded = false;

  function renderSpots(view) {
    tableBody.replaceChildren();
    for (const spot of view.spots) {
      const row = document.createElement('tr');
      row.dataset.spot = spot.id;
      row.dataset.state = spot.state;
      const overstay = view.overstays.includes(spot.id);
      if (overstay) row.classList.add('overstay');

      const cells = [
        spot.id,
        TYPE_LABELS[spot.type] ?? spot.type ?? '–',
        STATE_LABELS[spot.state] ?? spot.state,
        formatDuration(spotDurationMs(spot)),
        overstay ? `Durée dépassée (max ${spot.max_duration_min} min)` : '',
      ];
      cells.forEach((value, index) => {
        const cell = document.createElement(index === 0 ? 'th' : 'td');
        if (index === 0) cell.scope = 'row';
        if (index === 2) {
          // Coloured dot in front of the state, same colours as the map.
          const dot = document.createElement('span');
          dot.className = `swatch ${spot.state}`;
          cell.append(dot, document.createTextNode(` ${value}`));
        } else {
          cell.textContent = value;
        }
        row.append(cell);
      });
      tableBody.append(row);
    }
    emptyRow.hidden = view.spots.length > 0;
  }

  function renderAlerts(view) {
    alertList.replaceChildren();
    for (const event of view.alerts) {
      const item = document.createElement('li');
      const when = document.createElement('span');
      when.className = 'alert-time';
      when.textContent = time(event.start);
      const what = document.createElement('span');
      what.textContent = describeAlert(event);
      item.append(when, what);
      alertList.append(item);
    }
    alertEmpty.hidden = view.alerts.length > 0;
    text('count-alerts', view.alerts.length);
  }

  function renderPi(view) {
    const online = view.pi.online;
    const label = online === null ? 'Statut inconnu' : online ? 'En ligne' : 'Hors ligne';
    piBadge.textContent = label;
    piBadge.classList.remove('pi-online', 'pi-offline', 'pi-unknown');
    piBadge.classList.add(online === null ? 'pi-unknown' : online ? 'pi-online' : 'pi-offline');
    text('pi-fps', view.pi.fps === null || view.pi.fps === undefined ? '–' : `${view.pi.fps} img/s`);
    text(
      'pi-temp',
      view.pi.cpuTemp === null || view.pi.cpuTemp === undefined ? '–' : `${view.pi.cpuTemp} °C`,
    );
    text('pi-seen', view.pi.receivedAt ? time(view.pi.receivedAt) : '–');
  }

  function render() {
    if (!loaded) return;
    const view = buildDashboard(realtime.spots, { piStatus, alerts });
    text('count-total', view.summary.total);
    text('count-free', view.summary.free);
    text('count-occupied', view.summary.occupied);
    text('count-reserved', view.summary.reserved);
    text('occupancy-rate', formatRate(view.occupancyRate));
    renderSpots(view);
    renderAlerts(view);
    renderPi(view);
  }

  const badge = showStatus(document.getElementById('realtime-status'));
  const realtime = startRealtime({
    onStatus(status, detail) {
      badge(status, detail);
      // Greyed out while the figures may be out of date (WebSocket closed).
      container.classList.toggle('stale', status !== STATUS.CONNECTED);
    },
    onFullState() {
      loaded = true;
      render();
    },
    onChange() {
      render();
    },
    onOtherMessage(message) {
      // Contract §2.6, addition validated sprint 5: messages carrying a `type`.
      if (message.type === 'event' && message.event) {
        alerts = recordAlert(alerts, message.event);
        render();
      } else if (message.type === 'pi_status') {
        piStatus = readPiStatus(message);
        render();
      }
    },
  });

  // Keeps the displayed durations, and the Pi "offline after 3 min" rule, truthful.
  setInterval(render, TICK_MS);
}
