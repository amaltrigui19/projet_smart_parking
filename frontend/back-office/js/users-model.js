// Accounts page (contract §2.11): every rule and computation, WITHOUT the DOM.
// Unit tested (frontend/tools, UsersModelTest). users.js only reads the forms and writes the page.

export const ROLE_LABELS = { DRIVER: 'Conducteur', OPERATOR: 'Opérateur' };
export const PERMISSION_LABELS = { accessible: 'PMR', electric: 'Électrique' };
const VALID_EMAIL = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;

// Today in the operator's time zone, YYYY-MM-DD (format of the permission dates).
export function today(date = new Date()) {
  const two = (n) => String(n).padStart(2, '0');
  return `${date.getFullYear()}-${two(date.getMonth() + 1)}-${two(date.getDate())}`;
}

// "Électrique" → "electrique": the search ignores accents and case.
const fold = (text) => String(text ?? '').normalize('NFD').replace(/[\u0300-\u036f]/g, '').toLowerCase();

// role: '' or DRIVER / OPERATOR; active: '' or 'true' / 'false'; text: part of the name or email.
export function filterUsers(users, { role = '', active = '', text = '' } = {}) {
  const wanted = fold(text).trim();
  return users
    .filter((u) => !role || u.role === role)
    .filter((u) => active === '' || String(u.active) === String(active))
    .filter((u) => !wanted || fold(u.name).includes(wanted) || fold(u.email).includes(wanted))
    .sort((a, b) => {
      const [x, y] = [fold(a.name), fold(b.name)];
      return x < y ? -1 : x > y ? 1 : 0;
    });
}

// Body of POST /api/users. { errors, body }. The password is never trimmed.
export function readNewUser({ name, email, password, role }) {
  const errors = [];
  const body = {
    name: String(name ?? '').trim(),
    email: String(email ?? '').trim().toLowerCase(),
    password: String(password ?? ''),
    role,
  };
  if (!body.name) errors.push('Le nom est obligatoire.');
  if (!VALID_EMAIL.test(body.email)) errors.push("L'adresse email n'est pas valide.");
  if (body.password.length < 8 || body.password.length > 128) {
    errors.push('Le mot de passe doit faire entre 8 et 128 caractères.');
  }
  if (!(role in ROLE_LABELS)) errors.push('Choisissez un rôle.');
  return { errors, body };
}

// Body of PATCH /api/users/{id}: only the fields that changed. { errors, patch }
// An operator can neither disable their own account nor remove their own role (409 action_not_allowed).
export function userPatch(user, { name, role, active }, ownId = null) {
  const errors = [];
  const patch = {};
  const newName = String(name ?? '').trim();
  if (!newName) errors.push('Le nom est obligatoire.');
  else if (newName !== user.name) patch.name = newName;
  if (!(role in ROLE_LABELS)) errors.push('Choisissez un rôle.');
  else if (role !== user.role) patch.role = role;
  if (active !== user.active) patch.active = active;
  if (user.id === ownId && ('role' in patch || 'active' in patch)) {
    errors.push('Vous ne pouvez ni désactiver votre propre compte, ni changer votre propre rôle.');
  }
  return { errors, patch };
}

// 'active', 'expired' or 'future'. The last day is included; end = null means no end.
export function permissionStatus({ start, end }, day = today()) {
  if (end && end < day) return 'expired';
  if (start && start > day) return 'future';
  return 'active';
}

const frenchDate = (iso) => iso.split('-').reverse().join('/');

// "PMR", "PMR jusqu'au 30/06/2027", "PMR (expirée le 01/02/2026)"
export function describePermission(permission, day = today()) {
  const label = PERMISSION_LABELS[permission.type] ?? permission.type;
  const status = permissionStatus(permission, day);
  if (status === 'expired') return `${label} (expirée le ${frenchDate(permission.end)})`;
  if (status === 'future') return `${label} (à partir du ${frenchDate(permission.start)})`;
  return permission.end ? `${label} jusqu'au ${frenchDate(permission.end)}` : label;
}

// Body of POST /api/users/{id}/permissions. { errors, body }. Empty end = no end (null).
export function readPermission({ type, end }, user, day = today()) {
  const errors = [];
  if (!(type in PERMISSION_LABELS)) errors.push("Choisissez le type d'autorisation.");
  else if ((user.permissions ?? []).some((p) => p.type === type && permissionStatus(p, day) !== 'expired')) {
    errors.push(`Ce compte a déjà une autorisation ${PERMISSION_LABELS[type]}.`);
  }
  if (end && end < day) errors.push("La date de fin ne peut pas être passée.");
  return { errors, body: { type, end: end || null } };
}
