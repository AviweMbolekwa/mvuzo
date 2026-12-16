// Keeps the app shell available offline. Money and clock-ins always go to the network.
// The name of the offline copy. Changing the number makes phones throw the old copy away.
const SHELL = 'mvuzo-shell-v3';
// The files the worker app needs to open without a connection
const FILES = ['/app/', '/app/index.html', '/app/manifest.webmanifest', '/app/icon.svg', '/app/payslip.html',
  '/theme.css', '/theme.js', '/fonts/inter-400.woff2', '/fonts/inter-500.woff2', '/fonts/inter-600.woff2'];

// When the app is installed: save those files, and start working straight away
self.addEventListener('install', e => e.waitUntil(caches.open(SHELL).then(c => c.addAll(FILES)).then(() => self.skipWaiting())));
// When a new version takes over: delete older offline copies, and take charge of open pages
self.addEventListener('activate', e => e.waitUntil(
  caches.keys().then(keys => Promise.all(keys.filter(k => k !== SHELL).map(k => caches.delete(k)))).then(() => self.clients.claim())));
// Every time the app asks for a file:
self.addEventListener('fetch', e => {
  // Leave anything that isn't a plain download, and every /api/ call, to the network as normal
  const url = new URL(e.request.url);
  if (e.request.method !== 'GET' || url.pathname.startsWith('/api/')) return;
  // Try the network first and save a fresh copy; with no connection, use the saved copy
  e.respondWith(fetch(e.request).then(res => {
    const copy = res.clone();
    caches.open(SHELL).then(c => c.put(e.request, copy));
    return res;
  }).catch(() => caches.match(e.request)));
});
