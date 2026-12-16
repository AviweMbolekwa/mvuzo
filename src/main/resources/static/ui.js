// Small helpers shared by the employer, lender and staff pages
// Line icons on a 24px grid (the same set as Pulseline's)
const ICONS = {
  dashboard: '<rect x="3.5" y="3.5" width="7" height="7" rx="1"/><rect x="13.5" y="3.5" width="7" height="7" rx="1"/><rect x="3.5" y="13.5" width="7" height="7" rx="1"/><rect x="13.5" y="13.5" width="7" height="7" rx="1"/>',
  users: '<circle cx="9" cy="8" r="3.5"/><path d="M2.5 20a6.5 6.5 0 0 1 13 0M16 4.6a3.5 3.5 0 0 1 0 6.8M18 14a6.5 6.5 0 0 1 3.5 6"/>',
  calendar: '<rect x="3.5" y="4.5" width="17" height="16" rx="1.5"/><path d="M3.5 9.5h17M8 2.5v4M16 2.5v4"/>',
  card: '<rect x="2.5" y="5" width="19" height="14" rx="1.5"/><path d="M2.5 9.5h19M6 15h4"/>',
  bank: '<path d="M3.5 9.5 12 4.5l8.5 5M5 9.5v8M9.5 9.5v8M14.5 9.5v8M19 9.5v8M3.5 19.5h17"/>',
  settings: '<circle cx="12" cy="12" r="3"/><path d="M19.4 15a1.6 1.6 0 0 0 .3 1.8l.1.1a2 2 0 1 1-2.8 2.8l-.1-.1a1.6 1.6 0 0 0-1.8-.3 1.6 1.6 0 0 0-1 1.5V21a2 2 0 1 1-4 0v-.1a1.6 1.6 0 0 0-1-1.5 1.6 1.6 0 0 0-1.8.3l-.1.1a2 2 0 1 1-2.8-2.8l.1-.1a1.6 1.6 0 0 0 .3-1.8 1.6 1.6 0 0 0-1.5-1H3a2 2 0 1 1 0-4h.1a1.6 1.6 0 0 0 1.5-1 1.6 1.6 0 0 0-.3-1.8l-.1-.1a2 2 0 1 1 2.8-2.8l.1.1a1.6 1.6 0 0 0 1.8.3H9a1.6 1.6 0 0 0 1-1.5V3a2 2 0 1 1 4 0v.1a1.6 1.6 0 0 0 1 1.5 1.6 1.6 0 0 0 1.8-.3l.1-.1a2 2 0 1 1 2.8 2.8l-.1.1a1.6 1.6 0 0 0-.3 1.8V9a1.6 1.6 0 0 0 1.5 1H21a2 2 0 1 1 0 4h-.1a1.6 1.6 0 0 0-1.5 1Z"/>',
  menu: '<path d="M4 7h16M4 12h16M4 17h16"/>',
  palette: '<path d="M12 3a9 9 0 0 0 0 18c1.1 0 1.8-.8 1.8-1.7 0-.5-.2-.9-.5-1.2-.3-.3-.5-.7-.5-1.2 0-.9.8-1.7 1.7-1.7H16a5 5 0 0 0 5-5c0-4-4-7.2-9-7.2Z"/><circle cx="7.5" cy="11.5" r="1" fill="currentColor"/><circle cx="10" cy="7.5" r="1" fill="currentColor"/><circle cx="14.5" cy="7.5" r="1" fill="currentColor"/>',
  logout: '<path d="M10 4.5H5.5a1 1 0 0 0-1 1v13a1 1 0 0 0 1 1H10M15 8l4 4-4 4M19 12H9.5"/>',
  globe: '<circle cx="12" cy="12" r="9"/><path d="M3 12h18M12 3a14 14 0 0 1 0 18M12 3a14 14 0 0 0 0 18"/>',
  incident: '<circle cx="12" cy="12" r="8.5"/><path d="M12 7.5v5.5M12 16.2v.3"/>',
  check: '<path d="m5 12.5 4.5 4.5L19 7.5"/>',
  target: '<circle cx="12" cy="12" r="8.5"/><circle cx="12" cy="12" r="3"/>',
  refresh: '<path d="M20 11.5A8 8 0 0 0 5.6 6.8L4 8.5M4 4v4.5h4.5M4 12.5a8 8 0 0 0 14.4 4.7l1.6-1.7M20 20v-4.5h-4.5"/>',
  shield: '<path d="M12 3 4.5 6v5.5c0 4.6 3.2 8.4 7.5 9.5 4.3-1.1 7.5-4.9 7.5-9.5V6L12 3Z"/>',
  chart: '<rect x="3.5" y="3.5" width="17" height="17" rx="1.5"/><path d="M8 16v-4M12 16V8M16 16v-6"/>',
  search: '<circle cx="11" cy="11" r="6.5"/><path d="m20 20-4.4-4.4"/>',
  plus: '<path d="M12 5v14M5 12h14"/>',
  clock: '<circle cx="12" cy="12" r="8.5"/><path d="M12 7.2V12l3.2 2"/>',
  project: '<rect x="3" y="7.5" width="18" height="12" rx="1.5"/><path d="M8.5 7.5v-2a1 1 0 0 1 1-1h5a1 1 0 0 1 1 1v2M3 12.5h18"/>',
};
// One icon, drawn in the colour of the text around it. Only the drawings above are ever put in as markup.
export function icon(name, size = 20) {
  const t = document.createElement('template');
  t.innerHTML = '<svg width="' + size + '" height="' + size + '" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">' + ICONS[name] + '</svg>';
  return t.content.firstChild;
}
// Mvuzo's mark with its name
export function brand() {
  const t = document.createElement('template');
  t.innerHTML = '<span class="brand"><svg width="32" height="32" viewBox="112 152 288 224" fill="none" stroke="currentColor" stroke-width="36" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M136 352V176l60 96 60-96 60 96 60-96v176"/></svg>Mvuzo</span>';
  return t.content.firstChild;
}

/**
 * The sidebar: the mark, the menu, and who is signed in.
 * items = [[tab, label, icon, id for a red count (optional)], ...]
 */
export function sidebar(items, { onSignOut, extra }) {
  const nav = h('nav', { id: 'tabs', 'aria-label': 'Main' }, ...items.map(([tab, label, pic, count]) => h('a', { href: '#' + tab, 'data-tab': tab }, icon(pic), label, count ? h('span', { class: 'count', id: count, hidden: true }) : null)));
  const side = h('aside', { class: 'side' },
    h('div', { class: 'top' }, brand(), h('button', { class: 'icon-btn', id: 'menuBtn', type: 'button', 'aria-label': 'Menu', 'aria-expanded': 'false', onclick: e => e.currentTarget.setAttribute('aria-expanded', side.classList.toggle('open')) }, icon('menu'))),
    h('div', { class: 'side-body' },
      h('div', { class: 'menu-line' }, 'MENU', h('button', { class: 'icon-btn', type: 'button', 'data-theme-toggle': true, title: 'Light or dark', 'aria-label': 'Switch between light and dark' }, icon('palette', 19))),
      nav, h('div', { class: 'ledger' }, extra || null),
      h('div', { class: 'who' }, h('div', {}, h('b', { id: 'whoName' }), h('span', { class: 'muted small', id: 'whoRole' })),
        h('button', { class: 'icon-btn', id: 'signOut', type: 'button', title: 'Sign out', 'aria-label': 'Sign out', onclick: onSignOut }, icon('logout')))));
  // On a phone, choosing a page closes the menu
  nav.addEventListener('click', () => { side.classList.remove('open'); side.querySelector('#menuBtn').setAttribute('aria-expanded', 'false'); });
  return side;
}
// Mark the open page in the menu
export function markTab(tab) {
  document.querySelectorAll('#tabs a').forEach(a => { const on = a.dataset.tab === tab; a.classList.toggle('on', on); if (on) a.setAttribute('aria-current', 'page'); else a.removeAttribute('aria-current'); });
}
// The big title at the top of a page, with a line under it and buttons on the right
export const pageHead = (title, sub, ...actions) => h('div', { class: 'page-head' }, h('div', {}, h('h1', {}, title), sub ? h('p', {}, sub) : null), actions.length ? h('div', {}, ...actions) : null);
const tz = { timeZone: 'Africa/Johannesburg' };
const nf = new Intl.NumberFormat('en-ZA', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
// A short way to find an element by its id
export const $ = id => document.getElementById(id);
// Money the South African way: R1 234,50
export const R = v => 'R' + nf.format(Number(v || 0));
// "Tue, 5 Jan" from a date such as 2027-01-05, and "16 Dec 2026" from a moment in time
export const day = d => new Date(d + 'T12:00:00Z').toLocaleDateString('en-ZA', { weekday: 'short', day: 'numeric', month: 'short' });
export const date = iso => new Date(iso).toLocaleDateString('en-ZA', { day: 'numeric', month: 'short', year: 'numeric', ...tz });
// "December 2026" from 2026-12
export const month = p => new Date(p + '-01T12:00:00Z').toLocaleDateString('en-ZA', { month: 'long', year: 'numeric' });

// Builds a piece of the page: h('button', { onclick: go }, 'Save').
// Text always goes in as plain text, so a name can never run as code.
export function h(tag, attrs = {}, ...kids) {
  const n = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs)) {
    if (k === 'class') n.className = v; else if (k.startsWith('on')) n.addEventListener(k.slice(2), v);
    else if (v !== false && v != null) n.setAttribute(k, v === true ? '' : v);
  }
  for (const c of kids.flat()) if (c != null && c !== false) n.append(c instanceof Node ? c : document.createTextNode(c));
  return n;
}
// A titled box with a grey hint next to the title
export const section = (title, hint, ...kids) => h('section', {}, h('h2', {}, title, hint ? h('span', { class: 'hint' }, hint) : null), ...kids);
// A table. A heading ending in a space is a number column.
export const table = (heads, rows, empty) => h('table', {}, h('thead', {}, h('tr', {}, ...heads.map(x => h('th', { class: x.endsWith(' ') ? 'num' : '' }, x.trim())))),
  h('tbody', {}, ...(rows.length ? rows : [h('tr', {}, h('td', { colspan: heads.length, class: 'empty' }, empty))])));
export const cell = (v, num) => h('td', num ? { class: 'num' } : {}, v);
// One headline figure: an icon, a big value, and what it is
export const fig = (pic, label, value, sub) => h('div', { class: 'figure' }, h('div', { class: 'top' }, h('span', { class: 'tile' }, icon(pic, 22)), h('span', { class: 'value' }, String(value))),
  h('div', { class: 'foot' }, label, h('span', {}, sub)));
// A short message at the bottom of the screen
export function toast(msg) { const t = $('toast'); t.textContent = msg; t.classList.add('show'); clearTimeout(t._t); t._t = setTimeout(() => t.classList.remove('show'), 3600); }

// Call the server; on an error, raise the server's own plain message (with its status)
export async function call(path, headers = {}, body) {
  const res = await fetch(path, body === undefined ? { headers }
    : { method: 'POST', headers: { 'Content-Type': 'application/json', ...headers }, body: JSON.stringify(body) });
  const text = await res.text();
  const data = text ? JSON.parse(text) : null;
  if (!res.ok) throw Object.assign(new Error((data && data.message) || 'Something went wrong. Try again.'), { status: res.status });
  return data;
}
