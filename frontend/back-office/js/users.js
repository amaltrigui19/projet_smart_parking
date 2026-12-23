// Accounts page (back office, contract §2.11): drivers, operators, accessible and electric permissions.
// Checks and computations: users-model.js (unit tested). This file reads the forms and writes the page.
import { callApi, currentUser } from '/shared/js/session.js';
import { el, failure, node, showMessage, whileSending } from '/admin/js/admin-ui.js';
import {
  describePermission, filterUsers, readNewUser, readPermission, ROLE_LABELS, today, userPatch,
} from '/admin/js/users-model.js';

const USERS_API = '/api/users';
const userPath = (id) => `${USERS_API}/${encodeURIComponent(id)}`;

const me = currentUser();
let users = [];
let selectedId = null;
const selected = () => users.find((u) => u.id === selectedId) ?? null;

// ---------- List ----------

function drawList() {
  // The whole list is loaded once (small parking): the filters answer at once, without the server.
  const shown = filterUsers(users, {
    text: el('filter-text').value,
    role: el('filter-role').value,
    active: el('filter-active').value,
  });
  el('user-count').textContent = shown.length === users.length ? `(${users.length})` : `(${shown.length} sur ${users.length})`;
  el('user-empty').hidden = shown.length > 0;
  el('user-rows').replaceChildren(...shown.map((user) => {
    const manage = node('button', { type: 'button', text: 'Gérer', className: 'button-secondary small', 'aria-label': `Gérer le compte de ${user.name}` });
    manage.addEventListener('click', () => openUser(user.id));
    return node('tr', { className: user.id === selectedId ? 'selected' : '' },
      node('th', { scope: 'row', text: user.name }, node('span', { className: 'email', text: user.email })),
      node('td', { text: ROLE_LABELS[user.role] ?? user.role }),
      node('td', { text: user.active ? 'Actif' : 'Désactivé', className: user.active ? '' : 'disabled' }),
      node('td', { text: (user.permissions ?? []).map((p) => describePermission(p)).join(', ') || '–' }),
      node('td', {}, manage));
  }));
}

function replaceUser(user) {
  users = users.map((u) => (u.id === user.id ? user : u));
  drawList();
}

// ---------- Selected account ----------

function fillUser(user) {
  const own = user.id === me.id;
  el('edit-title').textContent = user.name;
  el('edit-email').textContent = user.email;
  el('edit-name').value = user.name;
  el('edit-role').value = user.role;
  el('edit-active').checked = user.active;
  el('edit-role').disabled = own;
  el('edit-active').disabled = own;
  el('edit-own').hidden = !own;
}

function drawPermissions(user) {
  const permissions = user.permissions ?? [];
  el('permission-empty').hidden = permissions.length > 0;
  el('permission-list').replaceChildren(...permissions.map((permission) => {
    const text = describePermission(permission);
    const remove = node('button', { type: 'button', text: 'Retirer', className: 'button-secondary small danger', 'aria-label': `Retirer l'autorisation ${text}` });
    remove.addEventListener('click', () => removePermission(user.id, permission));
    return node('li', {}, node('span', { className: 'item-text', text }), remove);
  }));
}

function openUser(id) {
  selectedId = id;
  const user = selected();
  el('edit-panel').hidden = !user;
  el('create-panel').hidden = Boolean(user);
  if (user) {
    fillUser(user);
    drawPermissions(user);
    el('permission-form').reset();
    el('permission-end').min = today();
    showMessage(el('edit-message'), 'info');
    el('edit-title').focus();
  }
  drawList();
}

async function saveUser(event) {
  event.preventDefault();
  const user = selected();
  if (!user) return;
  const message = el('edit-message');
  const { errors, patch } = userPatch(user, {
    name: el('edit-name').value,
    role: el('edit-role').value,
    active: el('edit-active').checked,
  }, me.id);
  if (errors.length) return showMessage(message, 'error', errors);
  if (Object.keys(patch).length === 0) return showMessage(message, 'info', 'Aucun changement à enregistrer.');
  if (patch.active === false
    && !window.confirm(`Désactiver le compte de ${user.name} ? Cette personne ne pourra plus se connecter.`)) return;
  if (patch.role === 'OPERATOR'
    && !window.confirm(`Donner à ${user.name} l'accès complet au back office ?`)) return;

  const r = await whileSending(el('edit-panel'), () => callApi(userPath(user.id), { method: 'PATCH', body: patch }));
  // The operator may have opened another account while the call was running.
  const stillOpen = selectedId === user.id;
  if (r.status !== 200) {
    if (stillOpen) showMessage(message, 'error', failure(r));
    return;
  }
  const updated = { ...users.find((u) => u.id === user.id), ...patch };
  replaceUser(updated);
  if (stillOpen) {
    fillUser(updated);
    showMessage(message, 'success', 'Compte enregistré.');
  }
}

// ---------- Permissions ----------

async function addPermission(event) {
  event.preventDefault();
  const user = selected();
  if (!user) return;
  const message = el('edit-message');
  const { errors, body } = readPermission({ type: el('permission-type').value, end: el('permission-end').value }, user);
  if (errors.length) return showMessage(message, 'error', errors);
  const r = await whileSending(el('edit-panel'), () =>
    callApi(`${userPath(user.id)}/permissions`, { method: 'POST', body }));
  if (r.status !== 201 || !r.body) {
    if (selectedId === user.id) showMessage(message, 'error', failure(r));
    return;
  }
  if (selectedId === user.id) el('permission-form').reset();
  changePermissions(user.id, (list) => [...list, r.body], 'Autorisation donnée.');
}

async function removePermission(userId, permission) {
  if (!window.confirm(`Retirer l'autorisation ${describePermission(permission)} ?`)) return;
  const r = await whileSending(el('edit-panel'), () =>
    callApi(`${userPath(userId)}/permissions/${encodeURIComponent(permission.id)}`, { method: 'DELETE' }));
  if (r.status !== 204) {
    if (selectedId === userId) showMessage(el('edit-message'), 'error', failure(r));
    return;
  }
  changePermissions(userId, (list) => list.filter((p) => p.id !== permission.id), 'Autorisation retirée.');
}

function changePermissions(userId, change, done) {
  const user = users.find((u) => u.id === userId);
  const updated = { ...user, permissions: change(user.permissions ?? []) };
  replaceUser(updated);
  if (selectedId !== userId) return;
  drawPermissions(updated);
  showMessage(el('edit-message'), 'success', done);
}

// ---------- New account ----------

async function createUser(event) {
  event.preventDefault();
  const message = el('create-message');
  const { errors, body } = readNewUser({
    name: el('create-name').value,
    email: el('create-email').value,
    password: el('create-password').value,
    role: el('create-role').value,
  });
  if (errors.length) return showMessage(message, 'error', errors);
  const r = await whileSending(el('create-form'), () => callApi(USERS_API, { method: 'POST', body }));
  if (r.status !== 201 || !r.body) return showMessage(message, 'error', failure(r));
  users = [...users, { permissions: [], ...r.body }];
  el('create-form').reset();
  drawList();
  showMessage(message, 'success', `Compte créé pour ${r.body.name}.`);
}

// ---------- Loading ----------

async function load() {
  const page = el('page-message');
  showMessage(page, 'info', 'Chargement…');
  const r = await callApi(USERS_API);
  if (r.status !== 200 || !Array.isArray(r.body)) return showMessage(page, 'error', failure(r));
  users = r.body;
  showMessage(page, 'info');
  drawList();
}

// Without a valid session, protected-page.js already sends back to the login page.
if (me) {
  el('filters').addEventListener('input', drawList);
  el('filters').addEventListener('submit', (event) => event.preventDefault());
  el('edit-form').addEventListener('submit', saveUser);
  el('edit-close').addEventListener('click', () => openUser(null));
  el('permission-form').addEventListener('submit', addPermission);
  el('create-form').addEventListener('submit', createUser);
  load();
}
