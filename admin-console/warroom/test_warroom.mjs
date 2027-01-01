// 【职责】验证双形态证据链归一化、WebCrypto SHA-256 验真、诚实降级口径隔离与三态主控集成。
// 【上下游】直接测试 l121_evidence_verifier.js、l121_health_panel.js 与 warroom.js，零后端依赖。
// 【不变量】所有测试向量为确定性输入；需使用 Node.js 18+ 内置 node:test 与 globalThis.crypto.subtle。
// 【修改指南】运行命令：node --test admin-console/warroom/test_warroom.mjs。

import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

import {
  GENESIS_HASH,
  SOURCE_SHAPES,
  VERIFY_STATUS,
  javaDouble,
  normalizeEvidenceList,
  serializeAdminSupportJson,
  sha256Hex,
  verifyEvidenceChain,
} from './l121_evidence_verifier.js';
import {
  GRADES,
  LIVE_LATENCY_NA_TEXT,
  LIVE_REVIEW_UNAVAILABLE_TEXT,
  SseRenderLatencyTracker,
  computeHealthPanelState,
  computePercentile,
} from './l121_health_panel.js';
import {
  createMockBundle,
  createWarroomController,
  parseForensicsBundleJson,
} from './warroom.js';
import {
  ALLOWED_VIEWS,
  createReadonlyProxy,
  parseUpstream,
} from './l121_readonly_proxy.mjs';
import {
  L121LiveAdapter,
  OPERATOR_ALLOWED_VIEWS,
  VIEWER_ALLOWED_VIEWS,
  buildCapabilityMatrix,
} from './l121_live_adapter.js';

async function buildShapeAChain(specs, initialPrevious) {
  let prev = initialPrevious;
  const ascRows = [];
  for (const spec of specs) {
    const payload = serializeAdminSupportJson({
      id: spec.id,
      at: spec.at,
      owner: spec.owner,
      category: spec.category,
      observed: javaDouble(spec.observed),
      allowance: javaDouble(spec.allowance),
      verdict: spec.verdict,
      score: javaDouble(spec.score),
      previous: prev,
    });
    const digest = await sha256Hex(payload);
    ascRows.push({
      id: spec.id,
      at: spec.at,
      owner: spec.owner,
      category: spec.category,
      observed: spec.observed,
      allowance: spec.allowance,
      verdict: spec.verdict,
      score: spec.score,
      previous: prev,
      digest,
    });
    prev = digest;
  }
  return [...ascRows].reverse();
}

test('serializeAdminSupportJson 与 Java AdminSupport.json 字节对齐', () => {
  const json = serializeAdminSupportJson({
    id: 101,
    observed: javaDouble(15000),
    score: javaDouble(100),
    frac: javaDouble(12.5),
    note: '<tag>&"\\\n\t',
  });
  assert.equal(
    json,
    '{"id":101,"observed":15000.0,"score":100.0,"frac":12.5,"note":"\\u003ctag\\u003e\\u0026\\"\\\\\\u000a\\u0009"}',
  );
});

test('向量 A：形态 A（SessionObservations 滑动窗口含整数浮点与非全零前驱）验真通过', async () => {
  const windowAnchor = 'a'.repeat(64);
  const rowsDesc = await buildShapeAChain(
    [
      { id: 101, at: 1735561000000, owner: 2001, category: 'SPEED', observed: 15000, allowance: 1000, verdict: 'AUTO_SUSPEND', score: 100 },
      { id: 102, at: 1735561001000, owner: 2002, category: 'DAMAGE', observed: 4200, allowance: 3500, verdict: 'OBSERVE', score: 35.5 },
      { id: 103, at: 1735561002000, owner: 2003, category: 'CURRENCY', observed: 9000, allowance: 5000, verdict: 'CORRECT', score: 60 },
    ],
    windowAnchor,
  );

  const report = await verifyEvidenceChain(rowsDesc, { suspendThreshold: 100 });
  assert.equal(report.status, VERIFY_STATUS.VERIFIED);
  assert.equal(report.sourceShape, SOURCE_SHAPES.SESSION_MEMORY);
  assert.equal(report.checkedCount, 3);
  assert.equal(report.windowTruncated, true);
  assert.equal(report.brokenRecordId, null);
  assert.equal(report.records[0].hard, true);
  assert.equal(report.records[1].hard, false);
});

test('向量 B：篡改形态 A 任意一条 score 或 previous 立即定位首条断链记录', async () => {
  const rowsDesc = await buildShapeAChain(
    [
      { id: 1, at: 1735562000000, owner: 3001, category: 'SPEED', observed: 15000, allowance: 1000, verdict: 'AUTO_SUSPEND', score: 100 },
      { id: 2, at: 1735562001000, owner: 3002, category: 'FLIGHT', observed: 1200, allowance: 500, verdict: 'QUARANTINE', score: 86 },
      { id: 3, at: 1735562002000, owner: 3003, category: 'COOLDOWN', observed: 80, allowance: 200, verdict: 'CORRECT', score: 62 },
    ],
    GENESIS_HASH,
  );

  const tamperedScore = rowsDesc.map((r) => (r.id === 2 ? { ...r, score: 85 } : { ...r }));
  const reportScore = await verifyEvidenceChain(tamperedScore);
  assert.equal(reportScore.status, VERIFY_STATUS.BROKEN);
  assert.equal(reportScore.brokenRecordId, 2);
  assert.ok(reportScore.expectedDigest && reportScore.actualDigest);
  assert.notEqual(reportScore.expectedDigest, reportScore.actualDigest);

  const tamperedPrev = rowsDesc.map((r) => (r.id === 3 ? { ...r, previous: 'f'.repeat(64) } : { ...r }));
  const reportPrev = await verifyEvidenceChain(tamperedPrev);
  assert.equal(reportPrev.status, VERIFY_STATUS.BROKEN);
  assert.equal(reportPrev.brokenRecordId, 3);
});

test('向量 C：形态 B（SQLite 回退缺 previous）准确解包 detail 且诚实降级为 PARTIAL_DB_FALLBACK', async () => {
  const fallbackRows = [
    {
      id: 42,
      at: 1735563000000,
      owner: 4001,
      category: 'SPEED',
      score: 100,
      verdict: 'AUTO_SUSPEND',
      detail: '[15000.0,1000.0,true]',
      digest: 'b'.repeat(64),
    },
    {
      id: 41,
      at: 1735562999000,
      owner: 4002,
      category: 'RATE',
      score: 45,
      verdict: 'OBSERVE',
      detail: 'not-valid-json',
      digest: 'c'.repeat(64),
    },
  ];

  const report = await verifyEvidenceChain(fallbackRows);
  assert.equal(report.status, VERIFY_STATUS.PARTIAL_DB_FALLBACK);
  assert.equal(report.sourceShape, SOURCE_SHAPES.SQLITE_FALLBACK);
  assert.equal(report.checkedCount, 2);
  const rec42 = report.records.find((r) => r.id === 42);
  assert.equal(rec42.observed, 15000);
  assert.equal(rec42.allowance, 1000);
  assert.equal(rec42.hard, true);
  const rec41 = report.records.find((r) => r.id === 41);
  assert.equal(rec41.observed, null);
  assert.equal(rec41.allowance, null);
  assert.equal(rec41.hard, null);
  assert.ok(rec41.parseWarning);
  assert.equal(report.parseWarnings.length, 1);

  const badDigestRows = [{ ...fallbackRows[0], digest: 'invalid-hex' }];
  const badReport = await verifyEvidenceChain(badDigestRows);
  assert.equal(badReport.status, VERIFY_STATUS.BROKEN);
  assert.equal(badReport.brokenRecordId, 42);
});

test('向量 D：形态 C（l121-forensics-bundle/v1）按 verifyJournal 数组规则验真与篡改检出', async () => {
  const bundle = await createMockBundle();
  const okReport = await verifyEvidenceChain(bundle);
  assert.equal(okReport.status, VERIFY_STATUS.VERIFIED);
  assert.equal(okReport.sourceShape, SOURCE_SHAPES.FORENSICS_BUNDLE);
  assert.equal(okReport.checkedCount, bundle.evidenceChain.length);
  assert.equal(okReport.windowTruncated, false);

  const tamperedBundle = {
    ...bundle,
    evidenceChain: bundle.evidenceChain.map((row) =>
      row.id === 4 ? { ...row, verdict: 'PASS' } : { ...row },
    ),
  };
  const brokenReport = await verifyEvidenceChain(tamperedBundle);
  assert.equal(brokenReport.status, VERIFY_STATUS.BROKEN);
  assert.equal(brokenReport.brokenRecordId, 4);
});

test('验收项 2：实盘快照诚实降级（屏蔽 gc_pause_p99_ms）与离线/mock 完整统计隔离', async () => {
  const tracker = new SseRenderLatencyTracker(256);
  for (const ms of [1.2, 2.4, 3.6, 4.8, 10.0]) {
    tracker.record(ms);
  }
  const liveTelemetry = { gc_pause_p99_ms: 14.2, heap_used_bytes: 1024 };
  const liveRecords = normalizeEvidenceList([
    {
      id: 10,
      at: 1735564000000,
      owner: 5001,
      category: 'SPEED',
      score: 100,
      verdict: 'AUTO_SUSPEND',
      detail: '[15000.0,1000.0,true]',
      digest: 'd'.repeat(64),
    },
  ]);

  const liveState = computeHealthPanelState({
    records: liveRecords,
    telemetrySnapshot: liveTelemetry,
    sseLatencyStats: tracker.snapshot(),
    mode: 'live',
  });
  assert.equal(liveState.backendLatencyAvailable, false);
  assert.equal(liveState.backendLatencyP50Text, LIVE_LATENCY_NA_TEXT);
  assert.equal(liveState.backendLatencyP99Text, LIVE_LATENCY_NA_TEXT);
  assert.ok(!liveState.backendLatencyP50Text.includes('14.2'));
  assert.ok(!liveState.backendLatencyP99Text.includes('14.2'));
  assert.equal(liveState.sseRenderLatency.p50Ms, 3.6);
  assert.equal(liveState.sseRenderLatency.p99Ms, 10.0);
  assert.equal(liveState.reviewFamily.available, false);
  assert.equal(liveState.reviewFamily.note, LIVE_REVIEW_UNAVAILABLE_TEXT);

  const mockBundle = await createMockBundle();
  const mockRecords = normalizeEvidenceList(mockBundle);
  const mockState = computeHealthPanelState({
    records: mockRecords,
    policySnapshot: mockBundle.policySnapshot,
    reviewReport: mockBundle.reviewReport,
    sseLatencyStats: tracker.snapshot(),
    mode: 'mock',
  });
  assert.equal(mockState.backendLatencyAvailable, true);
  assert.equal(mockState.backendLatencyP50Ms, computePercentile([1.4, 2.1, 3.6, 5.2, 9.8], 50));
  assert.equal(mockState.backendLatencyP99Ms, computePercentile([1.4, 2.1, 3.6, 5.2, 9.8], 99));
  const totalGrades = GRADES.reduce((sum, g) => sum + mockState.gradeCounts[g], 0);
  assert.equal(totalGrades, mockRecords.length);
  assert.equal(mockState.theaterCounts.movement, 2);
  assert.equal(mockState.theaterCounts.combat, 2);
  assert.equal(mockState.theaterCounts.economy, 1);
  assert.equal(mockState.reviewFamily.available, true);
  assert.deepEqual(mockState.reviewFamily.metrics, mockBundle.reviewReport);
});

test('主控三态集成：mock 与离线取证包 JSON 解析流程验证', async () => {
  const controller = createWarroomController(null);
  const mockResult = await controller.loadMock();
  assert.equal(mockResult.report.status, VERIFY_STATUS.VERIFIED);
  assert.equal(mockResult.healthState.backendLatencyAvailable, true);

  const bundle = await createMockBundle();
  const parsed = parseForensicsBundleJson(JSON.stringify(bundle));
  assert.equal(parsed.evidenceChain.length, 5);

  const offlineResult = await controller.loadOfflineBundleText(JSON.stringify(bundle));
  assert.equal(offlineResult.report.status, VERIFY_STATUS.VERIFIED);
  assert.equal(offlineResult.healthState.reviewFamily.metrics.reviewStreams, 2);
});

// ==================== 只读代理安全边界回归验收 ====================

function sendHttpRequest({ hostname = '127.0.0.1', port, method = 'GET', reqPath, headers = {} }) {
  return new Promise((resolve, reject) => {
    const req = http.request({ hostname, port, method, path: reqPath, headers }, (res) => {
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

function createHardenedMockUpstream() {
  const stats = {
    requestCount: 0,
    lastCookie: '',
    lastHost: '',
    viewsRequested: [],
  };
  let port = 0;

  const server = http.createServer((req, res) => {
    stats.requestCount += 1;
    stats.lastCookie = req.headers.cookie || '';
    stats.lastHost = req.headers.host || '';
    const parsed = new URL(req.url, `http://127.0.0.1:${port}`);
    if (parsed.pathname === '/api/session') {
      res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8' });
      res.end(JSON.stringify({
        user: 'sec-auditor',
        role: 'GM_OPERATOR',
        expires: Math.floor(Date.now() / 1000) + 1800,
        csrf: 'super-secret-write-csrf-token',
        mode: 'read-only',
      }));
      return;
    }
    if (parsed.pathname === '/api/view') {
      const view = parsed.searchParams.get('view') || '';
      stats.viewsRequested.push(view);
      res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8' });
      res.end(JSON.stringify({
        view,
        at: Math.floor(Date.now() / 1000),
        rows: [{ ok: true, view }],
      }));
      return;
    }
    res.writeHead(404, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ error: 'not_found' }));
  });

  return {
    stats,
    start: () => new Promise((resolve) => {
      server.listen(0, '127.0.0.1', () => {
        port = server.address().port;
        resolve(port);
      });
    }),
    stop: () => new Promise((resolve) => server.close(resolve)),
  };
}

test('代理安全边界：阻断非法 Host/Origin/Sec-Fetch-Site 且上游请求计数为 0，合法 /api/session 剥离 csrf', async () => {
  const upstream = createHardenedMockUpstream();
  const upPort = await upstream.start();
  const { server } = createReadonlyProxy({
    upstream: `127.0.0.1:${upPort}`,
    cookie: 'P9=injected-sec-token',
  });
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  const proxyPort = server.address().port;

  try {
    const badHost = await sendHttpRequest({
      port: proxyPort,
      reqPath: '/api/session',
      headers: { Host: 'rebind.invalid:8787' },
    });
    assert.equal(badHost.status, 403);
    assert.equal(JSON.parse(badHost.body).error, 'origin_or_host_forbidden');

    const badOrigin = await sendHttpRequest({
      port: proxyPort,
      reqPath: '/api/session',
      headers: { Origin: 'https://untrusted.invalid' },
    });
    assert.equal(badOrigin.status, 403);
    assert.equal(JSON.parse(badOrigin.body).error, 'origin_or_host_forbidden');

    const badFetchSite = await sendHttpRequest({
      port: proxyPort,
      reqPath: '/api/session',
      headers: { 'Sec-Fetch-Site': 'cross-site' },
    });
    assert.equal(badFetchSite.status, 403);
    assert.equal(JSON.parse(badFetchSite.body).error, 'origin_or_host_forbidden');

    assert.equal(upstream.stats.requestCount, 0, '非法同源/Host 请求不得触达上游');

    const okSess = await sendHttpRequest({
      port: proxyPort,
      reqPath: '/api/session',
      headers: {
        Origin: `http://127.0.0.1:${proxyPort}`,
        'Sec-Fetch-Site': 'same-origin',
      },
    });
    assert.equal(okSess.status, 200);
    const body = JSON.parse(okSess.body);
    assert.equal('csrf' in body, false, '/api/session 必须剥离 csrf 字段');
    assert.equal(body.user, 'sec-auditor');
    assert.equal(body.role, 'GM_OPERATOR');
    assert.equal(typeof body.expires, 'number');
    assert.equal(Number(okSess.headers['content-length']), Buffer.byteLength(okSess.body, 'utf8'));
  } finally {
    await new Promise((r) => server.close(r));
    await upstream.stop();
  }
});

test('代理安全边界：/api/view 仅放行 8 个只读视图白名单并拒绝 audit/mail/backups/inspect 等敏感视图', async () => {
  const upstream = createHardenedMockUpstream();
  const upPort = await upstream.start();
  const { server } = createReadonlyProxy({
    upstream: `127.0.0.1:${upPort}`,
    cookie: 'P9=injected-view-token',
  });
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  const proxyPort = server.address().port;

  try {
    const blockedViews = [
      'audit', 'mail', 'backups', 'inspect',
      'players', 'characters', 'inventory', 'catalog',
      'unknown_view', '',
    ];
    for (const v of blockedViews) {
      const q = v ? `?view=${encodeURIComponent(v)}` : '';
      const res = await sendHttpRequest({ port: proxyPort, reqPath: `/api/view${q}` });
      assert.equal(res.status, 403, `Expected 403 for view=${v}`);
      assert.equal(JSON.parse(res.body).error, 'view_not_allowed');
    }
    // 重复参数污染也应拒绝
    const dupRes = await sendHttpRequest({
      port: proxyPort,
      reqPath: '/api/view?view=live&view=audit',
    });
    assert.equal(dupRes.status, 403);
    assert.equal(upstream.stats.viewsRequested.length, 0);

    for (const v of ALLOWED_VIEWS) {
      const res = await sendHttpRequest({
        port: proxyPort,
        reqPath: `/api/view?view=${encodeURIComponent(v)}`,
      });
      assert.equal(res.status, 200, `Expected 200 for allowlisted view=${v}`);
      assert.equal(JSON.parse(res.body).view, v);
    }
    assert.equal(upstream.stats.viewsRequested.length, 8);
  } finally {
    await new Promise((r) => server.close(r));
    await upstream.stop();
  }
});

test('代理安全边界：静态文件 realpath 防 symlink 穿越、拒绝 .mjs/.py、允许 .html/.js/.css 且断开销毁读流', async () => {
  const tmpBase = fs.mkdtempSync(path.join(os.tmpdir(), 'warroom-proxy-sec-'));
  const staticRoot = path.join(tmpBase, 'public');
  const outsideFile = path.join(tmpBase, 'secret.html');
  fs.mkdirSync(staticRoot, { recursive: true });
  fs.writeFileSync(outsideFile, '<h1>SECRET_OUTSIDE</h1>', 'utf8');
  fs.writeFileSync(path.join(staticRoot, 'index.html'), '<h1>OK_HTML</h1>', 'utf8');
  fs.writeFileSync(path.join(staticRoot, 'app.js'), 'console.log(1);', 'utf8');
  fs.writeFileSync(path.join(staticRoot, 'style.css'), 'body{}', 'utf8');
  fs.writeFileSync(path.join(staticRoot, 'proxy.mjs'), 'export default 1;', 'utf8');
  fs.writeFileSync(path.join(staticRoot, 'exporter.py'), 'print(1)', 'utf8');
  fs.writeFileSync(path.join(staticRoot, '.env'), 'SECRET=1', 'utf8');
  fs.writeFileSync(path.join(staticRoot, 'large.js'), 'a'.repeat(512 * 1024), 'utf8');
  fs.symlinkSync(outsideFile, path.join(staticRoot, 'escape.html'));

  const { server } = createReadonlyProxy({
    upstream: '127.0.0.1:8080',
    staticRoot,
  });
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  const proxyPort = server.address().port;

  try {
    const symlinkRes = await sendHttpRequest({ port: proxyPort, reqPath: '/escape.html' });
    assert.equal(symlinkRes.status, 403);

    const mjsRes = await sendHttpRequest({ port: proxyPort, reqPath: '/proxy.mjs' });
    assert.equal(mjsRes.status, 403);

    const pyRes = await sendHttpRequest({ port: proxyPort, reqPath: '/exporter.py' });
    assert.equal(pyRes.status, 403);

    const dotRes = await sendHttpRequest({ port: proxyPort, reqPath: '/.env' });
    assert.equal(dotRes.status, 403);

    const htmlRes = await sendHttpRequest({ port: proxyPort, reqPath: '/index.html' });
    assert.equal(htmlRes.status, 200);
    assert.match(htmlRes.body, /OK_HTML/);

    const jsRes = await sendHttpRequest({ port: proxyPort, reqPath: '/app.js' });
    assert.equal(jsRes.status, 200);

    const cssRes = await sendHttpRequest({ port: proxyPort, reqPath: '/style.css' });
    assert.equal(cssRes.status, 200);

    // 客户端中途断开时应平稳关闭读流而不产生异常
    await new Promise((resolve) => {
      const req = http.request({ hostname: '127.0.0.1', port: proxyPort, method: 'GET', path: '/large.js' }, (res) => {
        assert.equal(res.statusCode, 200);
        res.once('data', () => {
          req.destroy();
          setTimeout(resolve, 25);
        });
      });
      req.on('error', () => {});
      req.end();
    });
  } finally {
    await new Promise((r) => server.close(r));
    fs.rmSync(tmpBase, { recursive: true, force: true });
  }
});

test('代理安全边界：Cookie 仅安全合并 P9 并剔除无关本机 Cookie，支持 --host ::1 与 https:// 上游解析', async () => {
  assert.deepEqual(parseUpstream('https://127.0.0.1:8443'), {
    protocol: 'https:',
    hostname: '127.0.0.1',
    port: 8443,
    hostHeader: '127.0.0.1:8443',
  });
  assert.deepEqual(parseUpstream('https://admin.internal', 'admin.override:8443'), {
    protocol: 'https:',
    hostname: 'admin.internal',
    port: 443,
    hostHeader: 'admin.override:8443',
  });

  const upstream = createHardenedMockUpstream();
  const upPort = await upstream.start();
  const { server } = createReadonlyProxy({
    upstream: `127.0.0.1:${upPort}`,
    cookie: 'P9=injected-p9-token',
  });
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  const proxyPort = server.address().port;

  try {
    // 无关本机 Cookie 不应覆盖注入的 P9，也不应透传给上游
    const r1 = await sendHttpRequest({
      port: proxyPort,
      reqPath: '/api/session',
      headers: { Cookie: 'unrelated_local_app=1; theme=dark' },
    });
    assert.equal(r1.status, 200);
    assert.equal(upstream.stats.lastCookie, 'P9=injected-p9-token');

    // 客户端携带有效 P9 与无关项时，仅透传 P9
    const r2 = await sendHttpRequest({
      port: proxyPort,
      reqPath: '/api/session',
      headers: { Cookie: 'P9=browser-tok; unrelated=1' },
    });
    assert.equal(r2.status, 200);
    assert.equal(upstream.stats.lastCookie, 'P9=browser-tok');
  } finally {
    await new Promise((r) => server.close(r));
  }

  // IPv6 ::1 监听与请求不抛 ERR_INVALID_URL
  const { server: v6Server } = createReadonlyProxy({
    host: '::1',
    upstream: `127.0.0.1:${upPort}`,
    cookie: 'P9=v6-token',
  });
  let v6Listening = false;
  try {
    await new Promise((resolve, reject) => {
      v6Server.once('error', reject);
      v6Server.listen(0, '::1', () => {
        v6Listening = true;
        resolve();
      });
    });
    const v6Port = v6Server.address().port;
    const v6Res = await sendHttpRequest({
      hostname: '::1',
      port: v6Port,
      reqPath: '/api/session',
    });
    assert.equal(v6Res.status, 200);
    assert.equal(JSON.parse(v6Res.body).role, 'GM_OPERATOR');
  } finally {
    if (v6Listening) {
      await new Promise((r) => v6Server.close(r));
    }
    await upstream.stop();
  }
});

// ==================== 前端适配器与 SSE Mesh 状态机回归验收 ====================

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

function makeJsonResp(status, body) {
  return {
    status,
    ok: status >= 200 && status < 300,
    async json() {
      return body;
    },
  };
}

test('适配器安全基线：buildCapabilityMatrix fail-closed 且 VIEWER 零受限视图请求', async () => {
  for (const invalidRole of [undefined, null, '', 'UNKNOWN', 'VIEWER']) {
    const caps = buildCapabilityMatrix(invalidRole);
    assert.equal(caps.role, 'VIEWER');
    assert.equal(caps.hasSignalRevision, false);
    assert.deepEqual(Array.from(caps.allowedViews), VIEWER_ALLOWED_VIEWS);
    assert.equal(caps.allowedViews.has('audit'), false);
    assert.equal(caps.allowedViews.has('fairplay'), false);
    assert.equal(caps.allowedViews.has('bans'), false);
    assert.equal(caps.allowedViews.has('telemetry'), false);
  }
  for (const opRole of ['GM_OPERATOR', 'SUPER_ADMIN']) {
    const caps = buildCapabilityMatrix(opRole);
    assert.equal(caps.role, opRole);
    assert.equal(caps.hasSignalRevision, true);
    assert.deepEqual(Array.from(caps.allowedViews), OPERATOR_ALLOWED_VIEWS);
    assert.equal(caps.allowedViews.has('audit'), false);
  }

  const requested = [];
  const { StubEventSource } = createStubEventSourceClass();
  const adapter = new L121LiveAdapter({
    fetch: async (p) => {
      requested.push(p);
      if (p === '/api/session') {
        return makeJsonResp(200, { user: 'u1', role: 'VIEWER', expires: Math.floor(Date.now() / 1000) + 1800 });
      }
      return makeJsonResp(200, { rows: [{ online: 10 }] });
    },
    EventSource: StubEventSource,
    BroadcastChannel: null,
  });
  await adapter.start();
  adapter.stop();
  assert.equal(
    requested.filter((p) => p.includes('fairplay') || p.includes('bans') || p.includes('telemetry') || p.includes('audit')).length,
    0,
  );
});

test('适配器停机不变量：401 与 1800s TTL 归零后 Leader/Follower 全部进入 SESSION_EXPIRED 且定时器归零', async () => {
  const { StubEventSource, instances } = createStubEventSourceClass();
  const { StubBroadcastChannel } = createStubBroadcastBus();
  let expired = false;
  let nowMs = 1_700_000_000_000;

  const fetchStub = async (p) => {
    if (expired) {
      return makeJsonResp(401, { error: 'access_denied' });
    }
    if (p === '/api/session') {
      return makeJsonResp(200, {
        user: 'ops',
        role: 'GM_OPERATOR',
        expires: Math.floor(nowMs / 1000) + 1800,
      });
    }
    return makeJsonResp(200, { rows: [{ online: 20 }] });
  };

  const tabA = new L121LiveAdapter({
    tabId: 'tab-a',
    fetch: fetchStub,
    EventSource: StubEventSource,
    BroadcastChannel: StubBroadcastChannel,
    now: () => nowMs,
    electionDelayMs: 15,
    heartbeatMs: 50,
    leaseTimeoutMs: 200,
    countdownMs: 30,
  });
  const tabB = new L121LiveAdapter({
    tabId: 'tab-b',
    fetch: fetchStub,
    EventSource: StubEventSource,
    BroadcastChannel: StubBroadcastChannel,
    now: () => nowMs,
    electionDelayMs: 15,
    heartbeatMs: 50,
    leaseTimeoutMs: 200,
    countdownMs: 30,
  });

  await Promise.all([tabA.start(), tabB.start()]);
  const meshA = tabA.mesh;
  const meshB = tabB.mesh;
  assert.ok(meshA && meshB);

  expired = true;
  instances[0].emitError({});
  await new Promise((r) => setTimeout(r, 30));

  for (const tab of [tabA, tabB]) {
    assert.equal(tab.getSnapshot().status, 'SESSION_EXPIRED');
    assert.equal(tab.running, false);
    assert.equal(tab.mesh, null);
    assert.equal(tab.timers.size, 0);
  }
  assert.equal(meshA.timers.size, 0);
  assert.equal(meshB.timers.size, 0);

  // 验证 TTL 倒计时归零自动停机
  expired = false;
  const tabTtl = new L121LiveAdapter({
    tabId: 'tab-ttl',
    fetch: fetchStub,
    EventSource: StubEventSource,
    BroadcastChannel: StubBroadcastChannel,
    now: () => nowMs,
    electionDelayMs: 15,
    heartbeatMs: 50,
    countdownMs: 15,
  });
  await tabTtl.start();
  const meshTtl = tabTtl.mesh;
  nowMs += 1805 * 1000;
  await new Promise((r) => setTimeout(r, 40));
  assert.equal(tabTtl.getSnapshot().status, 'SESSION_EXPIRED');
  assert.equal(tabTtl.running, false);
  assert.equal(tabTtl.mesh, null);
  assert.equal(tabTtl.timers.size, 0);
  assert.equal(meshTtl.timers.size, 0);
});

test('适配器断连分流：403 终止重连、300 帧正常断连静默重连且 0 帧探测退避 >= 1800ms', async () => {
  const { StubEventSource, instances } = createStubEventSourceClass();
  let mode = 'normal';

  const fetchStub = async (p) => {
    if (p === '/api/session') {
      if (mode === '403') {
        return makeJsonResp(403, { error: 'forbidden' });
      }
      return makeJsonResp(200, {
        user: 'ops',
        role: 'GM_OPERATOR',
        expires: Math.floor(Date.now() / 1000) + 1800,
      });
    }
    if (p === '/api/events') {
      return makeJsonResp(200, {});
    }
    return makeJsonResp(200, { rows: [{ online: 50 }] });
  };

  // 1) 403 终止重连且不调度重连定时器
  const adapter403 = new L121LiveAdapter({
    fetch: fetchStub,
    EventSource: StubEventSource,
    BroadcastChannel: null,
    reconnectMinMs: 10,
    reconnectMaxMs: 20,
  });
  await adapter403.start();
  mode = '403';
  instances[0].emitError({});
  await new Promise((r) => setTimeout(r, 30));
  assert.equal(adapter403.getSnapshot().status, 'FORBIDDEN');
  assert.equal(adapter403.running, false);
  assert.equal(adapter403.timers.size, 0);
  assert.equal(instances.length, 1);

  // 2) 300 帧正常断连显式关闭旧 ES 并静默重连，不误报 429
  mode = 'normal';
  const adapter300 = new L121LiveAdapter({
    fetch: fetchStub,
    EventSource: StubEventSource,
    BroadcastChannel: null,
    reconnectMinMs: 10,
    reconnectMaxMs: 20,
  });
  await adapter300.start();
  const es300 = instances.at(-1);
  for (let i = 0; i < 300; i += 1) {
    es300.emitMessage({ online: 66, signalRevision: 1 });
  }
  es300.emitError({});
  await new Promise((r) => setTimeout(r, 40));
  assert.equal(es300.closed, true);
  assert.notEqual(adapter300.getSnapshot().status, 'POLLING_FALLBACK');
  assert.equal(adapter300.getSnapshot().live.online, 66);
  assert.equal(instances.at(-1) !== es300, true);
  adapter300.stop();

  // 3) 0 帧断连触发 /api/events 探测后，重连退避 >= 1800ms
  const adapter0 = new L121LiveAdapter({
    fetch: fetchStub,
    EventSource: StubEventSource,
    BroadcastChannel: null,
    reconnectMinMs: 100,
    reconnectMaxMs: 200,
  });
  await adapter0.start();
  instances.at(-1).emitError({});
  await new Promise((r) => setTimeout(r, 20));
  assert.ok(adapter0.lastReconnectDelayMs >= 1800, `Expected >= 1800ms backoff, got ${adapter0.lastReconnectDelayMs}`);
  adapter0.stop();
});

test('适配器初始 429 恢复：恢复周期重探 /api/session 升级 GM_OPERATOR 并启动 Mesh', async () => {
  const { StubEventSource, instances } = createStubEventSourceClass();
  const { StubBroadcastChannel } = createStubBroadcastBus();
  let sessionCalls = 0;

  const fetchStub = async (p) => {
    if (p === '/api/session') {
      sessionCalls += 1;
      if (sessionCalls === 1) {
        return makeJsonResp(429, { error: 'busy' });
      }
      return makeJsonResp(200, {
        user: 'gm1',
        role: 'GM_OPERATOR',
        expires: Math.floor(Date.now() / 1000) + 1800,
      });
    }
    return makeJsonResp(200, { rows: [{ online: 33 }] });
  };

  const adapter = new L121LiveAdapter({
    tabId: 'tab-recover',
    fetch: fetchStub,
    EventSource: StubEventSource,
    BroadcastChannel: StubBroadcastChannel,
    pollBaseMs: 25,
    sseRecoveryMs: 40,
    electionDelayMs: 15,
  });

  await adapter.start();
  assert.equal(adapter.getSnapshot().status, 'POLLING_FALLBACK');
  assert.equal(adapter.getSnapshot().session, null);

  await new Promise((r) => setTimeout(r, 90));
  assert.ok(sessionCalls >= 2);
  assert.equal(adapter.getSnapshot().capabilities.role, 'GM_OPERATOR');
  assert.equal(adapter.getSnapshot().capabilities.hasSignalRevision, true);
  assert.ok(adapter.mesh !== null);
  assert.equal(instances.length, 1);

  adapter.stop();
});

test('三标签 Mesh 协同：leader_bye 抖动选主无惊群、signalRevision 恒定 2 次拉取并同步、POLLING_FALLBACK 广播 Follower', async () => {
  const { StubEventSource, instances } = createStubEventSourceClass();
  const { StubBroadcastChannel } = createStubBroadcastBus();
  let fairplayCalls = 0;
  let bansCalls = 0;
  let livePollValue = 100;

  const fetchStub = async (p) => {
    if (p === '/api/session') {
      return makeJsonResp(200, {
        user: 'gm-mesh',
        role: 'GM_OPERATOR',
        expires: Math.floor(Date.now() / 1000) + 1800,
      });
    }
    if (p === '/api/view?view=fairplay') {
      fairplayCalls += 1;
      return makeJsonResp(200, { view: 'fairplay', at: 1000, rows: [{ id: fairplayCalls, score: 92 }] });
    }
    if (p === '/api/view?view=bans') {
      bansCalls += 1;
      return makeJsonResp(200, { view: 'bans', at: 1000, rows: [{ owner: 'acc-' + bansCalls }] });
    }
    if (p === '/api/view?view=live') {
      livePollValue += 1;
      return makeJsonResp(200, { view: 'live', at: 1000, rows: [{ online: livePollValue, heapMiB: 256 }] });
    }
    return makeJsonResp(200, { view: 'other', at: 1000, rows: [] });
  };

  const makeTab = (tabId, fixedRand) => new L121LiveAdapter({
    tabId,
    fetch: fetchStub,
    EventSource: StubEventSource,
    BroadcastChannel: StubBroadcastChannel,
    random: () => fixedRand,
    electionDelayMs: 20,
    electionJitterMinMs: 20,
    electionJitterMaxMs: 80,
    heartbeatMs: 100,
    leaseTimeoutMs: 400,
    pollBaseMs: 25,
    sseRecoveryMs: 5000,
  });

  const tabA = makeTab('tab-a', 0.1);
  const tabB = makeTab('tab-b', 0.2);
  const tabC = makeTab('tab-c', 0.8);

  await Promise.all([tabA.start(), tabB.start(), tabC.start()]);
  assert.equal(instances.length, 1, '三标签并发启动仅允许 1 条 EventSource');
  assert.equal(tabA.getSnapshot().meshRole, 'LEADER');
  assert.equal(tabB.getSnapshot().meshRole, 'FOLLOWER');
  assert.equal(tabC.getSnapshot().meshRole, 'FOLLOWER');

  // 初始刷新之后清零计数，验证 signalRevision 递增仅触发恒定 2 次请求（fairplay + bans 各 1 次）
  fairplayCalls = 0;
  bansCalls = 0;
  instances[0].emitMessage({ online: 70, signalRevision: 1 });
  instances[0].emitMessage({ online: 71, signalRevision: 2 });
  await new Promise((r) => setTimeout(r, 25));

  assert.equal(fairplayCalls, 1, 'signalRevision 变更仅由 Leader 拉取 1 次 fairplay');
  assert.equal(bansCalls, 1, 'signalRevision 变更仅由 Leader 拉取 1 次 bans');
  assert.equal(tabB.getSnapshot().views.fairplay[0].score, 92);
  assert.equal(tabC.getSnapshot().views.fairplay[0].score, 92);
  assert.equal(tabB.getSnapshot().views.bans[0].owner, tabA.getSnapshot().views.bans[0].owner);
  assert.equal(tabC.getSnapshot().views.bans[0].owner, tabA.getSnapshot().views.bans[0].owner);

  // POLLING_FALLBACK 期间 Leader 轮询更新 live，同步至全部 Follower
  instances[0].emitError({ status: 429 });
  assert.equal(tabA.getSnapshot().status, 'POLLING_FALLBACK');
  await new Promise((r) => setTimeout(r, 45));
  const leaderLiveOnline = tabA.getSnapshot().live.online;
  assert.ok(leaderLiveOnline > 100);
  assert.equal(tabB.getSnapshot().live.online, leaderLiveOnline);
  assert.equal(tabC.getSnapshot().live.online, leaderLiveOnline);

  // Leader 关闭发送 leader_bye -> 经抖动竞选仅产生 1 个新 Leader、仅多开 1 条 EventSource
  const beforeCloseCount = instances.length;
  tabA.stop();
  await new Promise((r) => setTimeout(r, 140));

  const remaining = [tabB, tabC];
  const leaders = remaining.filter((t) => t.getSnapshot().meshRole === 'LEADER');
  const followers = remaining.filter((t) => t.getSnapshot().meshRole === 'FOLLOWER');
  assert.equal(leaders.length, 1, 'leader_bye 后仅允许产生 1 个新 Leader');
  assert.equal(followers.length, 1);
  assert.equal(instances.length, beforeCloseCount + 1, '交接过程仅打开 1 条新 EventSource');

  tabB.stop();
  tabC.stop();
});
