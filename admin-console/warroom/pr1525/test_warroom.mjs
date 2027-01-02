// 【职责】验证本地只读代理写阻断/SSE 透传释放与弹性适配器全状态机行为。
// 【上下游】直接导入 l121_readonly_proxy.mjs 与 l121_live_adapter.js，使用 node:http 模拟上游控制面。
// 【不变量】测试全程隔离在本地回环与内存桩内，不依赖外部网络或后端进程。
// 【验证入口】执行 node --test admin-console/warroom/test_warroom.mjs，退出码 0 即全部验收通过。

import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import { createReadonlyProxy } from './l121_readonly_proxy.mjs';
import { L121LiveAdapter } from './l121_live_adapter.js';
import { normalizeBanRow, normalizeFairPlayRow } from './warroom_contract.js';
import { createMockSnapshot, parseOfflineBundle } from './warroom_mock.js';
import {
  state as warroomState,
  renderSnapshot,
  enterOfflineMode,
  handleBundleFile,
  resetRenderedRevisions,
} from './warroom.js';

function httpRequest(port, method, path, headers = {}) {
  return new Promise((resolve, reject) => {
    const req = http.request({ hostname: '127.0.0.1', port, method, path, headers }, (res) => {
      const chunks = [];
      res.on('data', (c) => chunks.push(c));
      res.on('end', () => {
        resolve({
          status: res.statusCode,
          headers: res.headers,
          body: Buffer.concat(chunks).toString('utf8'),
        });
      });
    });
    req.on('error', reject);
    req.end();
  });
}

function createMockUpstream() {
  const stats = {
    writeCount: 0,
    activeSse: 0,
    lastCookie: '',
    sseClosedAt: null,
    sseCloseResolvers: [],
  };
  let upstreamPort = 0;

  const server = http.createServer((req, res) => {
    const host = req.headers.host;
    const origin = req.headers.origin;
    const expectedHost = '127.0.0.1:' + upstreamPort;
    if (host !== expectedHost || (origin && origin !== 'http://' + expectedHost)) {
      res.writeHead(403, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ error: 'origin_or_host' }));
      return;
    }

    const parsed = new URL(req.url, 'http://' + expectedHost);
    const pathname = parsed.pathname;
    if (req.method !== 'GET' || !['/api/session', '/api/view', '/api/events'].includes(pathname)) {
      stats.writeCount += 1;
      res.writeHead(403, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ error: 'unexpected_write' }));
      return;
    }

    stats.lastCookie = req.headers.cookie || '';

    if (pathname === '/api/session') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({
        user: 'ops-admin',
        role: 'GM_OPERATOR',
        expires: Math.floor(Date.now() / 1000) + 1800,
        mode: 'read-only',
      }));
      return;
    }

    if (pathname === '/api/view') {
      const view = parsed.searchParams.get('view') || 'live';
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({
        view,
        at: Math.floor(Date.now() / 1000),
        rows: view === 'fairplay'
          ? [{ id: 1, owner: 'char_9', category: 'SPEED', score: 90, verdict: 'REVIEW' }]
          : [{ online: 42, heapMiB: 512 }],
      }));
      return;
    }

    if (pathname === '/api/events') {
      stats.activeSse += 1;
      res.writeHead(200, { 'Content-Type': 'text/event-stream; charset=utf-8' });
      res.write('data: {"online":42,"heapMiB":512,"signalRevision":3}\n\n');
      const timer = setInterval(() => {
        if (!res.writableEnded) {
          res.write('data: {"online":43,"heapMiB":514,"signalRevision":3}\n\n');
        }
      }, 150);
      req.on('close', () => {
        clearInterval(timer);
        stats.activeSse = Math.max(0, stats.activeSse - 1);
        stats.sseClosedAt = Date.now();
        for (const fn of stats.sseCloseResolvers.splice(0)) {
          fn(stats.sseClosedAt);
        }
      });
    }
  });

  return {
    server,
    stats,
    start: () => new Promise((resolve) => {
      server.listen(0, '127.0.0.1', () => {
        upstreamPort = server.address().port;
        resolve(upstreamPort);
      });
    }),
    waitForSseClose: () => new Promise((resolve) => {
      stats.sseCloseResolvers.push(resolve);
    }),
    stop: () => new Promise((resolve) => server.close(resolve)),
  };
}

test('Proxy blocks all write methods and sensitive endpoints with 405 and 0 upstream writes', async () => {
  const upstream = createMockUpstream();
  const upPort = await upstream.start();
  const { server: proxyServer } = createReadonlyProxy({
    upstream: '127.0.0.1:' + upPort,
    cookie: 'P9=injected-readonly-token',
  });
  await new Promise((r) => proxyServer.listen(0, '127.0.0.1', r));
  const proxyPort = proxyServer.address().port;

  try {
    const blockedCalls = [
      ['POST', '/api/gm'],
      ['POST', '/api/login'],
      ['PUT', '/api/view'],
      ['DELETE', '/api/session'],
      ['PATCH', '/api/view'],
      ['GET', '/api/gm'],
      ['GET', '/api/lab'],
      ['GET', '/api/login'],
      ['GET', '/api/logout'],
    ];
    for (const [method, path] of blockedCalls) {
      const res = await httpRequest(proxyPort, method, path);
      assert.equal(res.status, 405, `Expected 405 for ${method} ${path}`);
    }
    assert.equal(upstream.stats.writeCount, 0);

    // Non-loopback host rejected without explicit allowNonLoopback
    assert.throws(() => createReadonlyProxy({ host: '0.0.0.0', upstream: '127.0.0.1:' + upPort }));

    // Directory traversal blocked
    const trav = await httpRequest(proxyPort, 'GET', '/%2e%2e/%2e%2e/AGENTS.md');
    assert.equal(trav.status, 403);
  } finally {
    await new Promise((r) => proxyServer.close(r));
    await upstream.stop();
  }
});

test('Proxy forwards GET session/view/events, bridges cookies, and releases SSE slot within 500ms', async () => {
  const upstream = createMockUpstream();
  const upPort = await upstream.start();
  const { server: proxyServer } = createReadonlyProxy({
    upstream: '127.0.0.1:' + upPort,
    cookie: 'P9=injected-token-abc',
  });
  await new Promise((r) => proxyServer.listen(0, '127.0.0.1', r));
  const proxyPort = proxyServer.address().port;

  try {
    // Session with injected cookie & cross-origin header stripped
    const sess = await httpRequest(proxyPort, 'GET', '/api/session', {
      Origin: 'http://evil.example:9999',
    });
    assert.equal(sess.status, 200);
    assert.equal(JSON.parse(sess.body).role, 'GM_OPERATOR');
    assert.equal(upstream.stats.lastCookie, 'P9=injected-token-abc');
    assert.match(sess.headers['content-security-policy'], /default-src 'self'/);

    // View with browser cookie taking precedence
    const fp = await httpRequest(proxyPort, 'GET', '/api/view?view=fairplay', {
      Cookie: 'P9=browser-cookie-xyz',
    });
    assert.equal(fp.status, 200);
    assert.equal(JSON.parse(fp.body).rows[0].category, 'SPEED');
    assert.equal(upstream.stats.lastCookie, 'P9=browser-cookie-xyz');

    // Static asset served with CSP
    const html = await httpRequest(proxyPort, 'GET', '/');
    assert.equal(html.status, 200);
    assert.match(html.body, /Kritika Zero/);

    // SSE stream passthrough + fast close release (< 500ms)
    const sseClosedPromise = upstream.waitForSseClose();
    let disconnectAt = 0;
    await new Promise((resolve, reject) => {
      const req = http.request(
        { hostname: '127.0.0.1', port: proxyPort, method: 'GET', path: '/api/events' },
        (res) => {
          assert.equal(res.statusCode, 200);
          res.once('data', (chunk) => {
            assert.match(chunk.toString('utf8'), /"signalRevision":3/);
            disconnectAt = Date.now();
            req.destroy();
            resolve();
          });
        },
      );
      req.on('error', () => {});
      req.end();
    });

    const closedAt = await sseClosedPromise;
    assert.ok(closedAt - disconnectAt < 500, `SSE release took ${closedAt - disconnectAt}ms`);
    assert.equal(upstream.stats.activeSse, 0);
  } finally {
    await new Promise((r) => proxyServer.close(r));
    await upstream.stop();
  }
});

function createStubEventSourceClass() {
  const instances = [];
  class StubEventSource {
    constructor(url) {
      this.url = url;
      this.closed = false;
      this.onmessage = null;
      this.onerror = null;
      instances.push(this);
    }
    emitMessage(obj) {
      if (!this.closed && this.onmessage) {
        this.onmessage({ data: JSON.stringify(obj) });
      }
    }
    emitError(evt = {}) {
      if (!this.closed && this.onerror) {
        this.onerror(evt);
      }
    }
    close() {
      this.closed = true;
    }
  }
  return { StubEventSource, instances };
}

function createStubBroadcastBus() {
  const peers = new Set();
  class StubBroadcastChannel {
    constructor(name) {
      this.name = name;
      this.onmessage = null;
      peers.add(this);
    }
    postMessage(data) {
      for (const peer of peers) {
        if (peer !== this && peer.name === this.name && peer.onmessage) {
          peer.onmessage({ data: structuredClone(data) });
        }
      }
    }
    close() {
      peers.delete(this);
    }
  }
  return { StubBroadcastChannel, peers };
}

function jsonResponse(status, body) {
  return {
    status,
    ok: status >= 200 && status < 300,
    async json() {
      return body;
    },
  };
}

test('Adapter VIEWER role blocks restricted views upfront (0 403s) and marks 200-row world truncation', async () => {
  const requested = [];
  const { StubEventSource } = createStubEventSourceClass();
  const fetchStub = async (path, init) => {
    assert.equal(init.method, 'GET');
    requested.push(path);
    if (path === '/api/session') {
      return jsonResponse(200, {
        user: 'readonly-viewer',
        role: 'VIEWER',
        expires: Math.floor(Date.now() / 1000) + 1800,
        mode: 'read-only',
      });
    }
    if (path === '/api/view?view=live') {
      return jsonResponse(200, { view: 'live', at: 1000, rows: [{ online: 245, heapMiB: 400 }] });
    }
    if (path === '/api/view?view=world') {
      const rows = Array.from({ length: 200 }, (_, i) => ({ id: i + 1, stage: 'village', frames: 10 }));
      return jsonResponse(200, { view: 'world', at: 1000, rows });
    }
    if (path === '/api/view?view=tuning') {
      return jsonResponse(200, { view: 'tuning', at: 1000, rows: [{ key: 'exp_rate', default: 1 }] });
    }
    return jsonResponse(403, { error: 'access_denied' });
  };

  const adapter = new L121LiveAdapter({
    fetch: fetchStub,
    EventSource: StubEventSource,
    BroadcastChannel: null,
  });

  // readonlyGet enforces strict GET & allowlist
  await assert.rejects(() => adapter.readonlyGet('/api/gm'));
  await assert.rejects(() => adapter.readonlyGet('/api/session', { method: 'POST' }));

  const snap = await adapter.start();
  adapter.stop();

  assert.equal(snap.viewStates.fairplay.status, 'FORBIDDEN');
  assert.equal(snap.viewStates.bans.status, 'FORBIDDEN');
  assert.equal(snap.viewStates.telemetry.status, 'FORBIDDEN');
  assert.equal(snap.worldTruncated, true);
  assert.ok(!requested.some((p) => p.includes('fairplay') || p.includes('bans') || p.includes('telemetry')));
});

test('Adapter handles 429 by closing SSE and backing off to read-only live polling without storms', async () => {
  const { StubEventSource, instances } = createStubEventSourceClass();
  let livePollCalls = 0;
  let inFlight = 0;
  let maxInFlight = 0;

  const fetchStub = async (path) => {
    if (path === '/api/session') {
      return jsonResponse(200, {
        user: 'ops',
        role: 'VIEWER',
        expires: Math.floor(Date.now() / 1000) + 1800,
        mode: 'read-only',
      });
    }
    if (path === '/api/view?view=live') {
      livePollCalls += 1;
      inFlight += 1;
      maxInFlight = Math.max(maxInFlight, inFlight);
      await new Promise((r) => setTimeout(r, 5));
      inFlight -= 1;
      // First call is initial load (200), next 2 polls return 429 to verify backoff
      if (livePollCalls >= 2 && livePollCalls <= 3) {
        return jsonResponse(429, { error: 'busy' });
      }
      return jsonResponse(200, { view: 'live', at: 1000, rows: [{ online: 12, heapMiB: 200 }] });
    }
    return jsonResponse(200, { view: 'other', at: 1000, rows: [] });
  };

  const adapter = new L121LiveAdapter({
    fetch: fetchStub,
    EventSource: StubEventSource,
    BroadcastChannel: null,
    pollBaseMs: 25,
    pollMaxMs: 120,
    sseRecoveryMs: 5000,
  });

  await adapter.start();
  assert.equal(instances.length, 1);

  instances[0].emitError({ status: 429 });
  assert.equal(instances[0].closed, true);
  assert.equal(adapter.getSnapshot().status, 'POLLING_FALLBACK');

  await new Promise((r) => setTimeout(r, 110));
  const afterBackoff = adapter.getSnapshot();
  assert.ok(afterBackoff.pollDelayMs > 25, `Expected backoff > 25ms, got ${afterBackoff.pollDelayMs}`);
  assert.equal(maxInFlight, 1);

  adapter.stop();
});

test('Adapter preserves cached data on 300-frame disconnect, reconnects seamlessly, and tracks signalRevision', async () => {
  const { StubEventSource, instances } = createStubEventSourceClass();
  let fairplayFetches = 0;
  let bansFetches = 0;

  const fetchStub = async (path) => {
    if (path === '/api/session') {
      return jsonResponse(200, {
        user: 'admin',
        role: 'GM_OPERATOR',
        expires: Math.floor(Date.now() / 1000) + 1800,
        mode: 'read-only',
      });
    }
    if (path === '/api/view?view=fairplay') {
      fairplayFetches += 1;
      return jsonResponse(200, {
        view: 'fairplay',
        at: 1000,
        rows: [{ id: fairplayFetches, owner: 'c1', category: 'SPEED', score: 80 }],
      });
    }
    if (path === '/api/view?view=bans') {
      bansFetches += 1;
      return jsonResponse(200, { view: 'bans', at: 1000, rows: [] });
    }
    return jsonResponse(200, { view: 'ok', at: 1000, rows: [{ online: 88, heapMiB: 300 }] });
  };

  const adapter = new L121LiveAdapter({
    fetch: fetchStub,
    EventSource: StubEventSource,
    BroadcastChannel: null,
    reconnectMinMs: 15,
    reconnectMaxMs: 25,
  });

  await adapter.start();
  assert.equal(fairplayFetches, 1);
  assert.equal(bansFetches, 1);

  // Simulate 300 frames arriving
  for (let i = 1; i <= 300; i += 1) {
    instances[0].emitMessage({ online: 88, heapMiB: 300 + (i % 5), signalRevision: 10 });
  }
  assert.equal(adapter.getSnapshot().frameCount, 300);

  // Server closes SSE after 300 frames
  instances[0].emitError({});
  await new Promise((r) => setTimeout(r, 50));

  // Cached data was never cleared, and a fresh EventSource reconnected
  assert.equal(instances.length, 2);
  assert.equal(adapter.getSnapshot().live.online, 88);
  assert.equal(adapter.getSnapshot().views.fairplay.length, 1);

  // New frame after reconnect increments signalRevision -> refreshes fairplay & bans
  instances[1].emitMessage({ online: 91, heapMiB: 310, signalRevision: 11 });
  await new Promise((r) => setTimeout(r, 20));
  assert.equal(fairplayFetches, 2);
  assert.equal(bansFetches, 2);
  assert.equal(adapter.getSnapshot().lastSignalRevision, 11);

  adapter.stop();
});

test('Adapter stops SSE and all timers immediately on 401 SESSION_EXPIRED', async () => {
  const { StubEventSource, instances } = createStubEventSourceClass();
  let expired = false;

  const fetchStub = async (path) => {
    if (expired) {
      return jsonResponse(401, { error: 'access_denied' });
    }
    if (path === '/api/session') {
      return jsonResponse(200, {
        user: 'ops',
        role: 'VIEWER',
        expires: Math.floor(Date.now() / 1000) + 1800,
        mode: 'read-only',
      });
    }
    return jsonResponse(200, { view: 'ok', at: 1000, rows: [{ online: 10, heapMiB: 100 }] });
  };

  const adapter = new L121LiveAdapter({
    fetch: fetchStub,
    EventSource: StubEventSource,
    BroadcastChannel: null,
  });

  await adapter.start();
  expired = true;
  instances[0].emitError({});
  await new Promise((r) => setTimeout(r, 20));

  assert.equal(adapter.getSnapshot().status, 'SESSION_EXPIRED');
  assert.equal(instances[0].closed, true);
  assert.equal(adapter.timers.size, 0);
  adapter.stop();
});

test('Dual-instance BroadcastChannel creates only 1 EventSource and syncs frames to Follower', async () => {
  const { StubEventSource, instances } = createStubEventSourceClass();
  const { StubBroadcastChannel } = createStubBroadcastBus();

  const fetchStub = async (path) => {
    if (path === '/api/session') {
      return jsonResponse(200, {
        user: 'ops',
        role: 'VIEWER',
        expires: Math.floor(Date.now() / 1000) + 1800,
        mode: 'read-only',
      });
    }
    return jsonResponse(200, { view: 'ok', at: 1000, rows: [{ online: 5, heapMiB: 120 }] });
  };

  const tabA = new L121LiveAdapter({
    tabId: 'tab-a',
    fetch: fetchStub,
    EventSource: StubEventSource,
    BroadcastChannel: StubBroadcastChannel,
    electionDelayMs: 25,
    heartbeatMs: 100,
    leaseTimeoutMs: 300,
  });
  const tabB = new L121LiveAdapter({
    tabId: 'tab-b',
    fetch: fetchStub,
    EventSource: StubEventSource,
    BroadcastChannel: StubBroadcastChannel,
    electionDelayMs: 25,
    heartbeatMs: 100,
    leaseTimeoutMs: 300,
  });

  await Promise.all([tabA.start(), tabB.start()]);

  assert.equal(instances.length, 1, 'Only 1 EventSource must be created across 2 tabs');
  assert.equal(tabA.getSnapshot().meshRole, 'LEADER');
  assert.equal(tabB.getSnapshot().meshRole, 'FOLLOWER');

  instances[0].emitMessage({ online: 77, heapMiB: 456 });
  assert.equal(tabA.getSnapshot().live.online, 77);
  assert.equal(tabB.getSnapshot().live.online, 77);
  assert.equal(tabB.getSnapshot().frameCount, 1);

  tabA.stop();
  tabB.stop();
});

function createFakeDom() {
  class FakeClassList {
    constructor() {
      this.set = new Set();
    }
    add(name) {
      this.set.add(name);
    }
    remove(name) {
      this.set.delete(name);
    }
    toggle(name, force) {
      if (force === undefined) {
        if (this.set.has(name)) {
          this.set.delete(name);
        } else {
          this.set.add(name);
        }
      } else if (force) {
        this.set.add(name);
      } else {
        this.set.delete(name);
      }
    }
  }

  class FakeElement {
    constructor(tag, id = '') {
      this.tagName = tag.toUpperCase();
      this.id = id;
      this.className = '';
      this.classList = new FakeClassList();
      this.textContent = '';
      this.hidden = false;
      this.style = {};
      this.attrs = {};
      this.children = [];
      this.replaceChildrenCalls = 0;
      this.width = 920;
      this.height = 150;
    }
    setAttribute(k, v) {
      this.attrs[k] = String(v);
    }
    getAttribute(k) {
      return this.attrs[k] ?? null;
    }
    append(...nodes) {
      this.children.push(...nodes);
    }
    replaceChildren(...nodes) {
      this.replaceChildrenCalls += 1;
      this.children = [...nodes];
    }
    getContext() {
      return {
        clearRect() {},
        beginPath() {},
        moveTo() {},
        lineTo() {},
        stroke() {},
      };
    }
    collectText(tagFilter = null) {
      const out = [];
      const walk = (node) => {
        if (!tagFilter || node.tagName === tagFilter) {
          if (node.textContent) {
            out.push(node.textContent);
          }
        }
        for (const child of node.children) {
          walk(child);
        }
      };
      walk(this);
      return out;
    }
  }

  const byId = new Map();
  const ids = [
    'conn-status', 'identity-badge', 'mesh-badge', 'countdown-badge', 'updated-at',
    'expired-banner', 'offline-dropzone', 'offline-error',
    'kpi-grid', 'trend-canvas', 'world-heatmap', 'world-truncation-badge',
    'fairplay-panel', 'bans-panel', 'tuning-panel', 'telemetry-panel',
  ];
  for (const id of ids) {
    byId.set(id, new FakeElement(id === 'trend-canvas' ? 'canvas' : 'div', id));
  }
  const modeButtons = ['LIVE', 'OFFLINE', 'MOCK'].map((m) => {
    const btn = new FakeElement('button');
    btn.setAttribute('data-source-mode', m);
    return btn;
  });

  return {
    byId,
    document: {
      createElement: (tag) => new FakeElement(tag),
      querySelector: (sel) => (sel.startsWith('#') ? byId.get(sel.slice(1)) || null : null),
      querySelectorAll: (sel) => (sel === '[data-source-mode]' ? modeButtons : []),
    },
  };
}

function withFakeDom(fn) {
  const prevDoc = globalThis.document;
  const fake = createFakeDom();
  globalThis.document = fake.document;
  warroomState.samples = [];
  warroomState.latest = null;
  resetRenderedRevisions();
  return Promise.resolve()
    .then(() => fn(fake))
    .finally(() => {
      globalThis.document = prevDoc;
    });
}

test('DTO normalization handles real FairPlayBanStore, SessionObservations, SQLite fallback, and legacy offline bundles', async () => {
  const banActive = normalizeBanRow({
    id: 1,
    target_type: 'ACCOUNT',
    target_value: 'studio_bot_01',
    reason: 'AUTO_SUSPEND:DUPLICATE_OID',
    active: 1,
  });
  assert.equal(banActive.targetDisplay, 'ACCOUNT:studio_bot_01');
  assert.equal(banActive.activeDisplay, '生效中');

  const banRevoked = normalizeBanRow({
    target_type: 'IP',
    target_value: '10.0.0.9',
    reason: 'manual_unban',
    active: 0,
  });
  assert.equal(banRevoked.targetDisplay, 'IP:10.0.0.9');
  assert.equal(banRevoked.activeDisplay, '已解除');

  const fpLive = normalizeFairPlayRow({
    id: 10,
    owner: '100401',
    category: 'SPEED',
    observed: 22.5,
    allowance: 11.0,
    score: 91.2,
    verdict: 'QUARANTINE',
  });
  assert.equal(fpLive.detailDisplay, '观测 22.5 / 阈值 11');

  const fpSqlite = normalizeFairPlayRow({
    id: 11,
    owner: '100402',
    category: 'SPEED',
    score: 88,
    verdict: 'REVIEW',
    detail: '[28.4,12.0,true]',
  });
  assert.equal(fpSqlite.detailDisplay, '观测 28.4 / 阈值 12（硬阈值）');

  const legacySnap = parseOfflineBundle(JSON.stringify({
    live: { online: 10, heapMiB: 200 },
    bans: [{ owner: 'legacy_acct', reason: 'legacy_reason', active: true }],
    fairplay: [{ owner: 'char_1', category: 'SPEED', score: 70, verdict: 'WATCH', detail: '旧版纯文本告警' }],
  }), 'legacy.json');
  assert.equal(legacySnap.views.bans[0].targetDisplay, 'legacy_acct');
  assert.equal(legacySnap.views.bans[0].activeDisplay, '生效中');
  assert.equal(legacySnap.views.fairplay[0].detailDisplay, '旧版纯文本告警');

  const mockSnap = createMockSnapshot(0);
  assert.equal(mockSnap.views.bans[0].target_type, 'ACCOUNT');
  assert.equal(mockSnap.views.bans[0].targetDisplay, 'ACCOUNT:acct_3019');
  assert.equal(mockSnap.views.bans[0].activeDisplay, '生效中');
  assert.equal(mockSnap.views.fairplay[0].detailDisplay, '观测 22.5 / 阈值 11');

  await withFakeDom(async (fake) => {
    const { StubEventSource } = createStubEventSourceClass();
    const fetchStub = async (path) => {
      if (path === '/api/session') {
        return jsonResponse(200, {
          user: 'gm',
          role: 'GM_OPERATOR',
          expires: Math.floor(Date.now() / 1000) + 1800,
          mode: 'read-only',
        });
      }
      if (path === '/api/view?view=bans') {
        return jsonResponse(200, {
          view: 'bans',
          at: 1000,
          rows: [{ target_type: 'ACCOUNT', target_value: 'studio_bot_01', reason: 'AUTO_SUSPEND:DUPLICATE_OID', active: 1 }],
        });
      }
      if (path === '/api/view?view=fairplay') {
        return jsonResponse(200, {
          view: 'fairplay',
          at: 1000,
          rows: [
            { id: 1, owner: '100401', category: 'SPEED', observed: 22.5, allowance: 11.0, score: 91.2, verdict: 'QUARANTINE' },
            { id: 2, owner: '100402', category: 'SPEED', score: 88, verdict: 'REVIEW', detail: '[28.4,12.0,true]' },
          ],
        });
      }
      return jsonResponse(200, { view: 'ok', at: 1000, rows: [{ online: 15, heapMiB: 256 }] });
    };
    const adapter = new L121LiveAdapter({
      fetch: fetchStub,
      EventSource: StubEventSource,
      BroadcastChannel: null,
    });
    const unsub = adapter.subscribe((snap) => renderSnapshot(snap));
    await adapter.start();
    unsub();
    adapter.stop();

    const banCells = fake.byId.get('bans-panel').collectText('TD');
    assert.deepEqual(banCells, ['ACCOUNT:studio_bot_01', 'AUTO_SUSPEND:DUPLICATE_OID', '生效中']);
    const fpCells = fake.byId.get('fairplay-panel').collectText('TD');
    assert.ok(fpCells.includes('观测 22.5 / 阈值 11'));
    assert.ok(fpCells.includes('观测 28.4 / 阈值 12（硬阈值）'));
    assert.ok(!fpCells.includes('—'));
  });
});

test('Countdown ticks only bump header section and do not push duplicate samples or rebuild 6 panels', async () => {
  await withFakeDom(async (fake) => {
    const { StubEventSource } = createStubEventSourceClass();
    let fakeNowMs = 1_700_000_000_000;
    const expiresSec = Math.floor(fakeNowMs / 1000) + 600;
    let countdownAdvancing = false;

    const fetchStub = async (path) => {
      if (path === '/api/session') {
        return jsonResponse(200, { user: 'gm', role: 'GM_OPERATOR', expires: expiresSec, mode: 'read-only' });
      }
      return jsonResponse(200, { view: 'ok', at: 1000, rows: [{ online: 33, heapMiB: 512 }] });
    };

    const adapter = new L121LiveAdapter({
      fetch: fetchStub,
      EventSource: StubEventSource,
      BroadcastChannel: null,
      countdownMs: 25,
      now: () => {
        if (countdownAdvancing) {
          fakeNowMs += 1000;
        }
        return fakeNowMs;
      },
    });

    const headerOnlyEmits = [];
    const unsub = adapter.subscribe((snap) => {
      renderSnapshot(snap);
      if (countdownAdvancing) {
        headerOnlyEmits.push(snap);
      }
    });

    await adapter.start();
    const initialLiveRev = adapter.getSnapshot().sectionRevisions.live;
    const initialHeaderRev = adapter.getSnapshot().sectionRevisions.header;
    const initialSamples = warroomState.samples.length;
    const panelIds = [
      'kpi-grid', 'world-heatmap', 'fairplay-panel',
      'bans-panel', 'tuning-panel', 'telemetry-panel',
    ];
    for (const id of panelIds) {
      fake.byId.get(id).replaceChildrenCalls = 0;
    }

    countdownAdvancing = true;
    await new Promise((r) => setTimeout(r, 150));
    countdownAdvancing = false;
    unsub();
    adapter.stop();

    assert.ok(headerOnlyEmits.length >= 3, `Expected >= 3 countdown emits, got ${headerOnlyEmits.length}`);
    for (const snap of headerOnlyEmits) {
      assert.deepEqual(snap.changedSections, ['header']);
      assert.equal(snap.sectionRevisions.live, initialLiveRev);
    }
    assert.ok(adapter.getSnapshot().sectionRevisions.header >= initialHeaderRev + 3);
    assert.equal(warroomState.samples.length, initialSamples);
    for (const id of panelIds) {
      assert.equal(fake.byId.get(id).replaceChildrenCalls, 0, `Panel ${id} must not re-render on countdown`);
    }
  });
});

test('429 polling rotates authorized views for GM_OPERATOR with maxInFlight=1, aborts on 429, and keeps VIEWER at 0 forbidden requests', async () => {
  const { StubEventSource, instances } = createStubEventSourceClass();
  let inFlight = 0;
  let maxInFlight = 0;
  const pollPaths = [];
  let inFallback = false;
  let liveTick = 0;
  let triggerSecondary429 = false;

  const fetchStub = async (path) => {
    inFlight += 1;
    maxInFlight = Math.max(maxInFlight, inFlight);
    await new Promise((r) => setTimeout(r, 2));
    inFlight -= 1;
    if (inFallback) {
      pollPaths.push(path);
    }
    if (path === '/api/session') {
      return jsonResponse(200, {
        user: 'gm',
        role: 'GM_OPERATOR',
        expires: Math.floor(Date.now() / 1000) + 1800,
        mode: 'read-only',
      });
    }
    if (path === '/api/view?view=live') {
      liveTick += 1;
      const rev = liveTick >= 3 ? 2 : 1;
      return jsonResponse(200, { view: 'live', at: 1000, rows: [{ online: 50 + liveTick, heapMiB: 300, signalRevision: rev }] });
    }
    if (triggerSecondary429 && path !== '/api/view?view=live') {
      return jsonResponse(429, { error: 'busy' });
    }
    return jsonResponse(200, { view: 'ok', at: 1000, rows: [] });
  };

  const adapter = new L121LiveAdapter({
    fetch: fetchStub,
    EventSource: StubEventSource,
    BroadcastChannel: null,
    pollBaseMs: 15,
    pollMaxMs: 120,
    sseRecoveryMs: 10000,
  });

  await adapter.start();
  inFallback = true;
  instances[0].emitError({ status: 429 });

  await new Promise((r) => setTimeout(r, 150));
  triggerSecondary429 = true;
  await new Promise((r) => setTimeout(r, 80));
  const backoffDelay = adapter.getSnapshot().pollDelayMs;
  adapter.stop();

  assert.equal(maxInFlight, 1);
  for (const expected of ['live', 'world', 'fairplay', 'bans', 'telemetry', 'tuning']) {
    assert.ok(
      pollPaths.some((p) => p.includes('view=' + expected)),
      `Expected polling fallback to refresh view=${expected}, got ${pollPaths.join(', ')}`,
    );
  }
  assert.ok(backoffDelay > 15, `Expected backoff > 15ms after secondary 429, got ${backoffDelay}`);

  // VIEWER role must never request fairplay/bans/telemetry in polling fallback or periodic refresh
  const viewerPaths = [];
  const { StubEventSource: ViewerES, instances: viewerInstances } = createStubEventSourceClass();
  const viewerAdapter = new L121LiveAdapter({
    fetch: async (path) => {
      viewerPaths.push(path);
      if (path === '/api/session') {
        return jsonResponse(200, {
          user: 'viewer',
          role: 'VIEWER',
          expires: Math.floor(Date.now() / 1000) + 1800,
          mode: 'read-only',
        });
      }
      return jsonResponse(200, { view: 'ok', at: 1000, rows: [{ online: 10, heapMiB: 100 }] });
    },
    EventSource: ViewerES,
    BroadcastChannel: null,
    pollBaseMs: 15,
    pollMaxMs: 120,
    sseRecoveryMs: 10000,
    worldRefreshMs: 20,
    telemetryRefreshMs: 20,
    tuningRefreshMs: 20,
  });

  await viewerAdapter.start();
  await new Promise((r) => setTimeout(r, 55));
  viewerInstances[0].emitError({ status: 429 });
  await new Promise((r) => setTimeout(r, 70));
  viewerAdapter.stop();

  assert.ok(viewerPaths.some((p) => p.includes('view=world')));
  assert.ok(viewerPaths.some((p) => p.includes('view=tuning')));
  assert.ok(!viewerPaths.some((p) => p.includes('fairplay') || p.includes('bans') || p.includes('telemetry')));
});

test('Long-session periodic refreshes run serially in LIVE_SSE and clear all timers on 401', async () => {
  const { StubEventSource, instances } = createStubEventSourceClass();
  const counts = { world: 0, telemetry: 0, tuning: 0 };
  let inFlight = 0;
  let maxInFlight = 0;
  let expired = false;

  const adapter = new L121LiveAdapter({
    fetch: async (path) => {
      inFlight += 1;
      maxInFlight = Math.max(maxInFlight, inFlight);
      await new Promise((r) => setTimeout(r, 3));
      inFlight -= 1;
      if (expired) {
        return jsonResponse(401, { error: 'expired' });
      }
      if (path === '/api/session') {
        return jsonResponse(200, {
          user: 'gm',
          role: 'GM_OPERATOR',
          expires: Math.floor(Date.now() / 1000) + 1800,
          mode: 'read-only',
        });
      }
      for (const k of Object.keys(counts)) {
        if (path === '/api/view?view=' + k) {
          counts[k] += 1;
        }
      }
      return jsonResponse(200, { view: 'ok', at: 1000, rows: [{ online: 20, heapMiB: 200 }] });
    },
    EventSource: StubEventSource,
    BroadcastChannel: null,
    worldRefreshMs: 25,
    telemetryRefreshMs: 25,
    tuningRefreshMs: 30,
  });

  await adapter.start();
  await new Promise((r) => setTimeout(r, 85));

  assert.ok(counts.world >= 2, `Expected periodic world refresh, got ${counts.world}`);
  assert.ok(counts.telemetry >= 2, `Expected periodic telemetry refresh, got ${counts.telemetry}`);
  assert.ok(counts.tuning >= 2, `Expected periodic tuning refresh, got ${counts.tuning}`);
  assert.equal(maxInFlight, 1);

  expired = true;
  instances[0].emitError({ status: 401 });
  assert.equal(adapter.getSnapshot().status, 'SESSION_EXPIRED');
  assert.equal(adapter.timers.size, 0);
  adapter.stop();
});

test('enterOfflineMode clears all 6 business panels and recovers cleanly on valid offline bundle import', async () => {
  await withFakeDom(async (fake) => {
    renderSnapshot(createMockSnapshot(0));
    assert.equal(warroomState.samples.length, 1);
    assert.equal(fake.byId.get('world-truncation-badge').hidden, false);
    assert.ok(fake.byId.get('bans-panel').collectText('TD').includes('ACCOUNT:acct_3019'));

    enterOfflineMode();
    assert.equal(warroomState.samples.length, 0);
    assert.equal(fake.byId.get('world-truncation-badge').hidden, true);
    assert.equal(fake.byId.get('fairplay-panel').collectText('TD').length, 0);
    assert.equal(fake.byId.get('bans-panel').collectText('TD').length, 0);
    assert.equal(fake.byId.get('tuning-panel').collectText('TD').length, 0);
    assert.ok(fake.byId.get('world-heatmap').collectText().includes('等待加载本地取证包'));
    assert.ok(fake.byId.get('telemetry-panel').collectText().includes('等待加载本地取证包'));
    assert.ok(fake.byId.get('kpi-grid').collectText().every((t) => !t.includes('236')));

    const bundleFile = {
      name: 'incident_2027.json',
      async text() {
        return JSON.stringify({
          live: { online: 77, heapMiB: 410 },
          world: [{ id: 1, stage: 'village_wind_valley', frames: 42 }],
          bans: [{ target_type: 'CHARACTER', target_value: 'hero_77', reason: 'speed_hack', active: 1 }],
          fairplay: [{ owner: 'hero_77', category: 'SPEED', observed: 31.5, allowance: 12.0, score: 95, verdict: 'BAN' }],
          tuning: [{ key: 'exp_rate', default: 1.5 }],
          telemetry: [{ gcPauseMs: 4.2 }],
        });
      },
    };
    await handleBundleFile(bundleFile);
    assert.equal(warroomState.samples.length, 1);
    assert.ok(fake.byId.get('bans-panel').collectText('TD').includes('CHARACTER:hero_77'));
    assert.ok(fake.byId.get('fairplay-panel').collectText('TD').includes('观测 31.5 / 阈值 12'));
    assert.ok(fake.byId.get('world-heatmap').collectText().includes('village_wind_valley'));
  });
});
