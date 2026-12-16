// Light or dark: what was chosen on this device, otherwise what the device itself uses.
// Loaded in the page's head so the right colours are there from the first moment.
(() => {
  const KEY = 'mvuzo-theme', root = document.documentElement, device = matchMedia('(prefers-color-scheme: dark)');
  const apply = () => root.classList.toggle('dark', (localStorage.getItem(KEY) || (device.matches ? 'dark' : 'light')) === 'dark');
  apply();
  // Follow the device when it changes
  device.addEventListener('change', apply);
  // Any button marked data-theme-toggle switches and remembers
  document.addEventListener('click', e => {
    if (!e.target.closest('[data-theme-toggle]')) return;
    localStorage.setItem(KEY, root.classList.contains('dark') ? 'light' : 'dark');
    apply();
  });
})();
