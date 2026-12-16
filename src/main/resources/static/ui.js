// Small helpers shared by the lender and staff pages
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
// One headline figure
export const fig = (label, value, sub) => h('div', { class: 'figure' }, h('div', { class: 'label' }, label), h('div', { class: 'value' }, value), h('div', { class: 'sub' }, sub));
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
