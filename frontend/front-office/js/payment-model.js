// Simulated payment and history (contract §2.8, sprint 7): every rule and computation, WITHOUT the DOM.
// Unit tested (frontend/tools, PaymentModelTest). payment.js and history.js only call the API and write the page.
// The server stays the reference: it recomputes the amount and refuses a payment that is not allowed.
import { STATE_LABELS, formatDate } from './reservations-model.js';

// A reservation can be paid once the car has arrived: while it is parked (in_progress) or after it left
// (completed). `active` is not payable (nothing was used yet), nor is a cancelled, expired or paid one.
export const PAYABLE_STATES = ['in_progress', 'completed'];
export const MINUTES_PER_QUARTER = 15;

const REFUSAL = {
  active: "La voiture n'est pas encore arrivée : il n'y a rien à payer.",
  paid: 'Cette réservation est déjà payée.',
  cancelled: 'Cette réservation a été annulée : il n\u2019y a rien à payer.',
  expired: "Cette réservation a expiré faute d'arrivée : il n'y a rien à payer.",
};

export function isPayable(reservation) {
  return Boolean(reservation) && PAYABLE_STATES.includes(reservation.state);
}

// Why this reservation cannot be paid, in one sentence; '' when it can.
export function refusalReason(reservation) {
  if (!reservation) return 'Réservation introuvable.';
  if (isPayable(reservation)) return '';
  return REFUSAL[reservation.state] || 'Cette réservation ne peut pas être payée.';
}

// Minutes parked: from the arrival to the departure, or to `now` while the car is still there.
// null when the dates are missing or unreadable (the server stays the reference for the real amount).
export function durationMinutes(reservation, now = Date.now()) {
  const start = Date.parse(reservation?.start);
  if (Number.isNaN(start)) return null;
  const end = reservation.end ? Date.parse(reservation.end) : now;
  if (Number.isNaN(end) || end < start) return null;
  return Math.round((end - start) / 60000);
}

// Contract §2.8: duration rounded UP to the quarter of an hour, at least one quarter.
export function billedQuarters(minutes) {
  if (minutes === null || minutes === undefined) return null;
  return Math.max(1, Math.ceil(minutes / MINUTES_PER_QUARTER));
}

// Amount the server is expected to charge. null when the hourly rate is unknown: the driver does not read
// /api/config/settings (operator only), so the page shows the amount of the receipt instead of a guess.
export function estimateAmount(minutes, hourlyRate) {
  const quarters = billedQuarters(minutes);
  if (quarters === null || !(hourlyRate > 0)) return null;
  return Math.round(quarters * (hourlyRate / 4) * 100) / 100;
}

export function formatMoney(amount, currency = 'TND') {
  if (typeof amount !== 'number' || Number.isNaN(amount)) return '';
  return `${amount.toFixed(2).replace('.', ',')} ${currency}`;
}

export function formatDuration(minutes) {
  if (minutes === null || minutes === undefined) return '';
  const hours = Math.floor(minutes / 60);
  const rest = minutes % 60;
  if (!hours) return `${rest} min`;
  return rest ? `${hours} h ${String(rest).padStart(2, '0')}` : `${hours} h`;
}

export function isPaid(reservation) {
  return reservation?.state === 'paid' || Boolean(reservation?.payment);
}

// Everything the payment screen shows about one reservation.
export function describePayment(reservation, now = Date.now()) {
  const minutes = durationMinutes(reservation, now);
  const paid = isPaid(reservation);
  const currency = reservation?.currency || 'TND';
  return {
    spot: reservation?.spot || '',
    stateLabel: STATE_LABELS[reservation?.state] || reservation?.state || '',
    startText: formatDate(reservation?.start),
    endText: reservation?.end ? formatDate(reservation.end) : '',
    stillParked: reservation?.state === 'in_progress',
    durationText: formatDuration(minutes),
    quarters: billedQuarters(minutes),
    amountText: typeof reservation?.amount === 'number' ? formatMoney(reservation.amount, currency) : '',
    payable: isPayable(reservation),
    paid,
    refusal: refusalReason(reservation),
    receipt: reservation?.payment?.receipt || '',
    paidAtText: reservation?.payment?.paid_at ? formatDate(reservation.payment.paid_at) : '',
  };
}

// History filters (the names are those of the `state` parameter of GET /api/reservations).
export const HISTORY_FILTERS = [
  { id: 'all', label: 'Toutes', states: null },
  { id: 'to_pay', label: 'À payer', states: PAYABLE_STATES },
  { id: 'paid', label: 'Payées', states: ['paid'] },
  { id: 'closed', label: 'Annulées et expirées', states: ['cancelled', 'expired'] },
];

export function filterReservations(reservations, filterId) {
  const filter = HISTORY_FILTERS.find((f) => f.id === filterId) || HISTORY_FILTERS[0];
  if (!filter.states) return [...(reservations || [])];
  return (reservations || []).filter((r) => filter.states.includes(r.state));
}

// One line of the history table.
export function historyRow(reservation, now = Date.now()) {
  const view = describePayment(reservation, now);
  return {
    id: reservation.id,
    spot: view.spot,
    stateLabel: view.stateLabel,
    dateText: formatDate(reservation.created_at),
    durationText: view.durationText,
    amountText: view.amountText,
    receipt: view.receipt,
    payable: view.payable,
    paid: view.paid,
  };
}

// Totals shown above the history: what was paid, and what is still to pay.
export function totals(reservations = []) {
  const paid = reservations.filter(isPaid);
  const amount = paid.reduce((sum, r) => sum + (typeof r.amount === 'number' ? r.amount : 0), 0);
  return {
    paidCount: paid.length,
    toPayCount: reservations.filter(isPayable).length,
    amountText: formatMoney(Math.round(amount * 100) / 100, paid.find((r) => r.currency)?.currency || 'TND'),
  };
}
