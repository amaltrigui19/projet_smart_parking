// Booking page of the driver: free spots (list and plan), booking, "my reservations" (contract §2.8).
// Rules are in reservations-model.js.
import { callApi, currentUser, errorMessage } from '/shared/js/session.js';
import { connectMap, showStatus, STATUS } from '/shared/js/realtime.js';
import { drawMap } from '/shared/js/map-drawing.js';
import {
  describeReservation, formatDate, openReservation, remainingText, sortReservations, spotChoices,
} from './reservations-model.js';

const REFRESH_MS = 30000; // catches changes made elsewhere (expiry, another device)

function element(tag, { text, ...attributes } = {}) {
  const e = document.createElement(tag);
  for (const [k, v] of Object.entries(attributes)) e.setAttribute(k, v);
  if (text !== undefined) e.textContent = text;
  return e;
}

function start() {
  const container = document.getElementById('parking-map');
  const map = drawMap(container);
  const spotList = document.getElementById('free-spots');
  const reservationList = document.getElementById('my-reservations');
  const message = document.getElementById('message');

  let permissions = [];
  let reservations = [];
  let available = false; // false until the reservation list is loaded: no booking before that
  let busy = false;
  let spotsShown = '';
  let realtime = null;

  const choices = () => spotChoices(realtime ? realtime.spots.values() : [], {
    permissions, reservations, day: new Date().toISOString().slice(0, 10),
  });

  function show(text, kind) {
    message.textContent = text;
    message.className = `message ${kind}`;
    message.hidden = false;
  }

  function renderSpots() {
    const list = choices();
    const signature = JSON.stringify([list, busy, available]);
    if (signature === spotsShown) return; // keeps the keyboard focus while nothing changes
    spotsShown = signature;
    spotList.replaceChildren(...list.map((spot) => {
      const line = element('li', { class: 'spot-line' });
      const details = [spot.typeLabel, spot.maxDurationMin ? `${spot.maxDurationMin} min max` : '', spot.reason];
      const label = element('div');
      label.append(element('strong', { text: spot.id }), element('span', { text: details.filter(Boolean).join(' · ') }));
      const button = element('button', { type: 'button', class: 'button', text: 'Réserver', 'aria-label': `Réserver la place ${spot.id}` });
      button.disabled = busy || !available || Boolean(spot.reason);
      button.addEventListener('click', () => book(spot.id));
      line.append(label, button);
      return line;
    }));
    document.getElementById('no-free-spot').hidden = list.length > 0 || !realtime || realtime.spots.size === 0;
  }

  function renderReservations() {
    const mine = sortReservations(reservations);
    reservationList.replaceChildren(...mine.map((r) => {
      const view = describeReservation(r);
      const line = element('li', { class: 'reservation', 'data-state': r.state });
      const head = element('div', { class: 'reservation-head' });
      head.append(element('strong', { text: view.title }), element('span', { class: 'reservation-state', text: view.stateLabel }));
      line.append(head, element('p', { text: `Réservée le ${formatDate(r.created_at)}` }));
      if (view.counting) {
        const countdown = element('p', { class: 'countdown', 'data-expires': r.expires_at });
        line.append(countdown);
      }
      if (view.payable) {
        line.append(element('a', {
          class: 'button', href: `/payment.html?id=${encodeURIComponent(r.id)}`, text: 'Payer (simulé)',
        }));
      }
      if (view.cancellable) {
        const button = element('button', { type: 'button', class: 'button-secondary', text: 'Annuler la réservation' });
        button.disabled = busy;
        button.addEventListener('click', () => cancel(r));
        line.append(button);
      }
      return line;
    }));
    document.getElementById('no-reservation').hidden = !available || mine.length > 0;
    updateCountdowns();
  }

  // Returns true when a countdown has just reached zero.
  function updateCountdowns() {
    let over = false;
    for (const line of reservationList.querySelectorAll('.countdown')) {
      const left = remainingText(line.dataset.expires);
      const text = left ? `Arrivez dans les ${left}` : 'Délai dépassé';
      if (!left && line.textContent && line.textContent !== text) over = true;
      line.textContent = text;
    }
    return over;
  }

  function render() {
    renderReservations();
    renderSpots();
  }

  async function loadReservations() {
    const r = await callApi('/api/reservations');
    if (r.status === 200 && Array.isArray(r.body)) {
      reservations = r.body;
      available = true;
      render();
    } else if (!available) {
      show(errorMessage(r, { 404: "La réservation n'est pas encore disponible sur ce serveur." }), 'error');
    }
  }

  async function send(path, options, success) {
    if (busy) return;
    busy = true;
    render();
    const r = await callApi(path, options);
    if (r.status === 200 || r.status === 201) show(success(r.body), 'success');
    else show(errorMessage(r), 'error');
    await loadReservations();
    busy = false;
    render();
  }

  const book = (spot) => send('/api/reservations', { method: 'POST', body: { spot } },
    (r) => `Place ${r.spot} réservée. Arrivez avant le ${formatDate(r.expires_at)}.`);

  function cancel(r) {
    if (!window.confirm(`Annuler la réservation de la place ${r.spot} ?`)) return;
    send(`/api/reservations/${encodeURIComponent(r.id)}`, { method: 'DELETE' },
      () => `Réservation annulée : la place ${r.spot} est de nouveau libre.`);
  }

  // A tap on a bookable spot of the plan books it too, after a confirmation.
  map.addEventListener('click', (event) => {
    const id = event.target.closest('[data-spot]')?.getAttribute('data-spot');
    const spot = choices().find((s) => s.id === id);
    if (!spot || busy || !available) return;
    if (spot.reason) show(`${spot.id} : ${spot.reason}.`, 'error');
    else if (window.confirm(`Réserver la place ${spot.id} ?`)) book(spot.id);
  });

  const badge = showStatus(document.getElementById('realtime-status'));
  realtime = connectMap(map, {
    onStatus(status, detail) {
      badge(status, detail);
      container.classList.toggle('stale', status !== STATUS.CONNECTED);
    },
    onChange(spot) {
      renderSpots();
      // The car arrived or left on the reserved spot: the reservation changes state.
      if (openReservation(reservations)?.spot === spot) loadReservations();
    },
    onFullState() { renderSpots(); },
  });

  callApi('/api/auth/me').then((r) => {
    if (r.status === 200) permissions = r.body?.permissions || [];
    renderSpots();
  });
  loadReservations();
  setInterval(() => { if (updateCountdowns()) loadReservations(); }, 1000);
  setInterval(loadReservations, REFRESH_MS);
}

// Without a valid session, protected-page.js already sends back to the login page: start nothing.
if (currentUser()) start();
