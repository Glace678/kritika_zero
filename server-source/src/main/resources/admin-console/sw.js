// 【职责】离线提供控制台的静态页面和模块。
// 【上下游】接收本源 GET，由网络或版本缓存提供普通显示文件。
// 【不变量】接口、事件与提交请求不入缓存；只清理本外壳的旧版本。
// 【修改指南】新界面模块须加入本清单，并验证断网加载。
'use strict';
const version = 'p9-console-v6';
const shell = ['/', '/app.css', '/app.js', '/app-views.js', '/app-dashboard.js',
               '/app-fixture-fields.js', '/mark.svg', '/manifest.webmanifest'];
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
        const copy = res.clone();
        e.waitUntil(caches.open(version).then(cache => cache.put(u.pathname, copy)).catch(error => {
          console.warn('Console shell cache write failed:', error.name);
        }));
      }

      return res;
    } catch {
      return (await caches.match(u.pathname)) || Response.error();
    }
  })());
});
