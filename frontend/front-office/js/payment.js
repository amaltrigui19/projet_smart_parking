// Simulated payment screen (contract §2.8, sprint 7) : /payment.html?id=r_7c21
// Rules and computations are in payment-model.js; this file only calls the API and writes the page.
import { callApi, currentUser, errorMessage } from '/shared/js/session.js';
import { describePayment } from './payment-model.js';

const TICK_MS = 1000; // the duration keeps counting while the car is still on the spot

function text(id, value) {
  document.getElementById(id).textContent = value || '—';
}

function start() {
  const message = document.getElementById('message');
  const summary = document.getElementById('summary');
  const receipt = document.getElementById('receipt');
  const payButton = document.getElementById('pay-button');
  const id = new URLSearchParams(location.search).get('id');

  let reservation = null;
  let busy = false;
  let timer = null;

  function show(content, kind) {
    message.textContent = content;
    message.className = `message ${kind}`;
    message.hidden = false;
  }

  function renderSummary() {
    const view = describePayment(reservation);
    summary.hidden = view.paid;
    if (view.paid) return;
    text('summary-spot', view.spot);
    text('summary-state', view.stateLabel);
    text('summary-start', view.startText);
    text('summary-end', view.endText);
    text('summary-duration', view.durationText);
    document.getElementById('still-parked').hidden = !view.stillParked;
    document.getElementById('amount-row').hidden = !view.amountText;
    document.getElementById('amount-unknown').hidden = Boolean(view.amountText);
    if (view.amountText) text('summary-amount', view.amountText);
    payButton.disabled = busy || !view.payable;
    if (!view.payable) show(view.refusal, 'error');
  }

  function renderReceipt() {
    const view = describePayment(reservation);
    receipt.hidden = !view.paid;
    if (!view.paid) return;
    text('receipt-spot', view.spot);
    text('receipt-duration', view.durationText);
    text('receipt-amount', view.amountText);
    text('receipt-paid-at', view.paidAtText);
    text('receipt-number', view.receipt);
  }

  function render() {
    renderSummary();
    renderReceipt();
    // Nothing moves any more once the reservation is paid or closed.
    if (timer && !describePayment(reservation).stillParked) {
      clearInterval(timer);
      timer = null;
    }
  }

  async function load() {
    if (!id) {
      show('Aucune réservation indiquée : revenez par « Mes réservations » ou l\u2019historique.', 'error');
      return;
    }
    const r = await callApi(`/api/reservations/${encodeURIComponent(id)}`);
    if (r.status !== 200 || !r.body) {
      show(errorMessage(r, { 404: 'Réservation introuvable.' }), 'error');
      return;
    }
    reservation = r.body;
    render();
    if (describePayment(reservation).stillParked && !timer) timer = setInterval(render, TICK_MS);
  }

  async function pay() {
    if (busy || !reservation) return;
    busy = true;
    render();
    // Contract §2.8: the body only says how it is paid; the server computes the amount.
    const r = await callApi(`/api/reservations/${encodeURIComponent(reservation.id)}/payment`,
      { method: 'POST', body: { method: 'simulated' } });
    if (r.status === 200 && r.body) {
      reservation = r.body;
      const view = describePayment(reservation);
      show(`Paiement enregistré : ${view.amountText || 'montant confirmé par le serveur'}. Reçu ${view.receipt}.`, 'success');
    } else {
      show(errorMessage(r, { 404: 'Réservation introuvable.' }), 'error');
      await load(); // the state has probably changed elsewhere (departure, expiry)
    }
    busy = false;
    render();
  }

  payButton.addEventListener('click', pay);
  load();
}

// Without a valid session, protected-page.js already sends back to the login page: start nothing.
if (currentUser()) start();
