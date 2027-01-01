// 【职责】验证本地只读代理写阻断/SSE 透传释放与弹性适配器全状态机行为。
// 【上下游】直接导入 l121_readonly_proxy.mjs 与 l121_live_adapter.js，使用 node:http 模拟上游控制面。
// 【不变量】测试全程隔离在本地回环与内存桩内，不依赖外部网络或后端进程。
// 【验证入口】执行 node --test admin-console/warroom/test_warroom.mjs，退出码 0 即全部验收通过。

import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import { createReadonlyProxy } from './l121_readonly_proxy.mjs';
import { L121LiveAdapter } from './l121_live_adapter.js';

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
    // Untrusted Origin is rejected with 403
    const evilSess = await httpRequest(proxyPort, 'GET', '/api/session', {
      Origin: 'http://evil.example:9999',
    });
    assert.equal(evilSess.status, 403);

    // Same-origin session with injected cookie succeeds
    const sess = await httpRequest(proxyPort, 'GET', '/api/session', {
      Origin: `http://127.0.0.1:${proxyPort}`,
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
