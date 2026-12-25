// History of the driver's reservations and payments (contract §2.8, sprint 7).
// Rules and computations are in payment-model.js; this file only calls the API and writes the page.
import { callApi, currentUser, errorMessage } from '/shared/js/session.js';
import { sortReservations } from './reservations-model.js';
import { HISTORY_FILTERS, filterReservations, historyRow, totals } from './payment-model.js';

const LIMIT = 100; // contract §2.8: 100 at most per call

function element(tag, { text, ...attributes } = {}) {
  const e = document.createElement(tag);
  for (const [k, v] of Object.entries(attributes)) e.setAttribute(k, v);
  if (text !== undefined) e.textContent = text;
  return e;
}

function start() {
  const message = document.getElementById('message');
  const list = document.getElementById('history');
  const filterBar = document.getElementById('filters');

  let reservations = [];
  let filterId = 'all';

  function show(content, kind) {
    message.textContent = content;
    message.className = `message ${kind}`;
    message.hidden = false;
  }

  function renderFilters() {
    filterBar.replaceChildren(...HISTORY_FILTERS.map((filter) => {
      const button = element('button', {
        type: 'button', class: 'filter', text: filter.label,
        'aria-pressed': String(filter.id === filterId),
      });
      button.addEventListener('click', () => {
        filterId = filter.id;
        renderFilters();
        renderList();
      });
      return button;
    }));
  }

  function renderTotals() {
    const sums = totals(reservations);
    document.getElementById('total-paid').textContent = String(sums.paidCount);
    document.getElementById('total-amount').textContent = sums.amountText || '—';
    document.getElementById('total-to-pay').textContent = String(sums.toPayCount);
  }

  function renderList() {
    const rows = filterReservations(sortReservations(reservations), filterId).map((r) => historyRow(r));
    list.replaceChildren(...rows.map((row) => {
      const line = element('li', { class: 'reservation', 'data-state': row.paid ? 'paid' : '' });
      const head = element('div', { class: 'reservation-head' });
      head.append(element('strong', { text: `Place ${row.spot}` }),
        element('span', { class: 'reservation-state', text: row.stateLabel }));
      line.append(head);

      const details = [`Réservée le ${row.dateText}`, row.durationText && `durée ${row.durationText}`]
        .filter(Boolean).join(' · ');
      line.append(element('p', { text: details }));

      if (row.amountText) {
        line.append(element('p', { class: 'amount', text: row.receipt ? `${row.amountText} · reçu ${row.receipt}` : row.amountText }));
      }
      if (row.payable) {
        line.append(element('a', { class: 'button', href: `/payment.html?id=${encodeURIComponent(row.id)}`, text: 'Payer (simulé)' }));
      }
      return line;
    }));
    document.getElementById('no-history').hidden = rows.length > 0;
  }

  function render() {
    renderTotals();
    renderFilters();
    renderList();
  }

  async function load() {
    const r = await callApi(`/api/reservations?limit=${LIMIT}`);
    if (r.status === 200 && Array.isArray(r.body)) {
      reservations = r.body;
      message.hidden = true;
      render();
    } else {
      show(errorMessage(r, { 404: "L'historique n'est pas encore disponible sur ce serveur." }), 'error');
      render();
    }
  }

  load();
}

// Without a valid session, protected-page.js already sends back to the login page: start nothing.
if (currentUser()) start();
