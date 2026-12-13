'use strict';
const version = 'p9-console-v5', shell = ['/', '/app.css', '/app.js', '/mark.svg', '/manifest.webmanifest'];
self.addEventListener(
    'install',
    e => e.waitUntil(caches.open(version).then(c => c.addAll(shell)).then(() => self.skipWaiting())));
self.addEventListener('activate', e => e.waitUntil((async () => {
  for (const k of await caches.keys()) {
    if (k.startsWith('p9-console-') && k !== version) {
      await caches.delete(k);
    }
  }

  await self.clients.claim();
})()));
self.addEventListener('fetch', e => {
  const u = new URL(e.request.url);
  if (u.origin !== self.location.origin || e.request.method !== 'GET' || !shell.includes(u.pathname)) {
    return;
  }

  e.respondWith((async () => {
    try {
      const res = await fetch(e.request);
      if (res.ok) {
        (await caches.open(version))
            .put(u.pathname, res.clone())
            .catch(
                () => {
                });
      }

      return res;
    } catch {
      return (await caches.match(u.pathname)) || Response.error();
    }
  })());
});
