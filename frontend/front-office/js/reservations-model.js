// Booking page (contract §2.8, US-04): every rule and computation, WITHOUT the DOM.
// Unit tested (frontend/tools, ReservationsModelTest). reservations.js only calls the API and writes the page.
// The server stays the reference: it checks everything again.

export const STATE_LABELS = {
  active: 'Active',
  in_progress: 'En cours',
  completed: 'Terminée',
  paid: 'Payée',
  cancelled: 'Annulée',
  expired: 'Expirée',
};
export const TYPE_LABELS = { standard: '', accessible: 'PMR', electric: 'Électrique' };
const OPEN_STATES = ['active', 'in_progress']; // one reservation at most in these states

// Types of special spot the driver may book today. Dates are UTC days "YYYY-MM-DD"; end null = no end.
export function allowedTypes(permissions, day) {
  return (permissions || [])
    .filter((p) => (!p.start || p.start <= day) && (!p.end || p.end >= day))
    .map((p) => p.type);
}

export function openReservation(reservations) {
  return reservations.find((r) => OPEN_STATES.includes(r.state)) || null;
}

// The free spots, in natural order (A2 before A10), each with whether this driver can book it and why not.
export function spotChoices(spots, { permissions = [], reservations = [], day }) {
  const allowed = allowedTypes(permissions, day);
  const open = openReservation(reservations);
  return [...spots]
    .filter((s) => s.state === 'free')
    .sort((a, b) => a.id.localeCompare(b.id, 'en', { numeric: true }))
    .map((s) => {
      const type = s.type || 'standard';
      let reason = '';
      if (type !== 'standard' && !allowed.includes(type)) {
        reason = type === 'accessible' ? 'Réservée aux conducteurs PMR' : 'Réservée aux véhicules électriques autorisés';
      } else if (open) {
        reason = 'Vous avez déjà une réservation en cours';
      }
      return { id: s.id, typeLabel: TYPE_LABELS[type] ?? type, maxDurationMin: s.max_duration_min ?? null, reason };
    });
}

// "12 min 05 s" before an active reservation expires; '' once the time is over or unreadable.
export function remainingText(expiresAt, now = Date.now()) {
  const seconds = Math.ceil((Date.parse(expiresAt) - now) / 1000);
  if (!(seconds > 0)) return '';
  return `${Math.floor(seconds / 60)} min ${String(seconds % 60).padStart(2, '0')} s`;
}

// Newest first (the server already sorts them; kept here so the page does not depend on it).
export function sortReservations(reservations) {
  return [...reservations].sort((a, b) => String(b.created_at).localeCompare(String(a.created_at)));
}

export function formatDate(iso) {
  const d = new Date(iso);
  if (!iso || Number.isNaN(d.getTime())) return '';
  return d.toLocaleString('fr-FR', { day: '2-digit', month: '2-digit', hour: '2-digit', minute: '2-digit' });
}

export function describeReservation(r) {
  return {
    title: `Place ${r.spot}`,
    stateLabel: STATE_LABELS[r.state] || r.state,
    cancellable: r.state === 'active',
    counting: r.state === 'active',
    // Sprint 7: once the car has arrived, the reservation can be paid (payment-model.js, contract §2.8).
    payable: r.state === 'in_progress' || r.state === 'completed',
  };
}
