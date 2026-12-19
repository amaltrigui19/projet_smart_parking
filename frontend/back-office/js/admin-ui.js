// Small helpers shared by the management pages of the back office (config.js, users.js).
import { errorMessage } from '/shared/js/session.js';

export const el = (id) => document.getElementById(id);

// Element with its text. Always textContent: names come from the users, never from us.
export function node(tag, { text, className, ...attributes } = {}, ...children) {
  const e = document.createElement(tag);
  if (text !== undefined) e.textContent = text;
  if (className) e.className = className;
  for (const [k, v] of Object.entries(attributes)) e.setAttribute(k, v);
  e.append(...children);
  return e;
}

// kind: 'success', 'error' or 'info'. lines: a text or a list of texts. No line: the message is hidden.
export function showMessage(target, kind, lines = []) {
  const list = [lines].flat();
  target.hidden = list.length === 0;
  target.className = `message ${kind}`;
  target.replaceChildren(...list.map((text) => node('p', { text })));
}

// Text of a failed call. 404 and 405 also happen while the server does not have the route yet.
export function failure(response) {
  return errorMessage(response, {
    404: "Élément introuvable, ou fonction pas encore disponible sur le serveur.",
    405: "Cette fonction n'est pas encore disponible sur le serveur.",
  });
}

// Runs the action with the buttons of the form disabled: no double submission.
export async function whileSending(form, action) {
  const buttons = [...form.querySelectorAll('button')].filter((b) => !b.disabled);
  for (const b of buttons) b.disabled = true;
  try {
    return await action();
  } finally {
    for (const b of buttons) b.disabled = false;
  }
}
