// 【职责】提供零依赖 Node.js ESM 静态安全门禁、双形态适配层降级测试与虚拟 DOM 增量自测。
// 【上下游】扫描 admin-console/warroom/ 全部前端文件并导入核心模块执行契约断言。
// 【线程/不变量】全部断言通过才返回退出码 0；自身不包含任何被禁止的明文危险模式。
// 【修改验证入口】在仓库根目录运行 node admin-console/warroom/test_warroom.mjs。

import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import {
  buildSessionMemoryPayload,
  sha256Hex,
} from '../l121_evidence_verifier.js';
import { IncrementalList } from './l121_dom_safe.js';
import {
  FAIRPLAY_LATENCY_NA_LABEL,
  LiveReadOnlyAdapter,
  normalizeFairPlayRows,
  normalizeTelemetryRows,
  verifyEvidenceChain,
} from './l121_live_adapter.js';
import { MockFeedController } from './mock_feed.js';
import { mountTopology } from './topology.js';

const WARROOM_DIR = path.dirname(fileURLToPath(import.meta.url));
const SCAN_EXTS = new Set(['.html', '.js', '.mjs', '.css']);

function joinTokens(parts) {
  return parts.join('');
}

function buildSecurityPatterns() {
  const proto = joinTokens(['ht', 'tps?:\\/\\/']);
  const cdn = joinTokens(['fonts\\.google', 'apis|fonts\\.gsta', 'tic|cdn\\.jsde', 'livr|unpkg\\.com']);
  const xss = [
    joinTokens(['inner', 'HTML']),
    joinTokens(['outer', 'HTML']),
    joinTokens(['insert', 'AdjacentHTML']),
    joinTokens(['document\\.', 'write\\s*\\(']),
    joinTokens(['\\bev', 'al\\s*\\(']),
    joinTokens(['new\\s+Fun', 'ction\\s*\\(']),
  ].join('|');

  const writeMethods = [
    joinTokens(['\\bPO', 'ST\\b']),
    joinTokens(['\\bPU', 'T\\b']),
    joinTokens(['\\bDEL', 'ETE\\b']),
    joinTokens(['\\bPAT', 'CH\\b']),
    joinTokens(['\\/api\\/', 'gm\\b']),
    joinTokens(['\\/api\\/', 'lab\\b']),
    joinTokens(['\\/api\\/', 'login\\b']),
    joinTokens(['\\/api\\/', 'logout\\b']),
    joinTokens(['X-P9-', 'CSRF']),
  ].join('|');

  return {
    externalRe: new RegExp(`${proto}|${cdn}`, 'gi'),
    xssRe: new RegExp(xss, 'g'),
    inlineEventRe: /\son[a-z]+\s*=/gi,
    inlineScriptRe: /<script(?![^>]*\bsrc=)[^>]*>/gi,
    inlineStyleRe: /<style\b|\sstyle\s*=/gi,
    writeRe: new RegExp(writeMethods, 'g'),
  };
}

function runStaticSecurityGate() {
  const patterns = buildSecurityPatterns();
  const entries = fs.readdirSync(WARROOM_DIR).filter(name => SCAN_EXTS.has(path.extname(name)));
  const metrics = {
    scannedFiles: entries.length,
    externalCdnOrFont: 0,
    xssSink: 0,
    inlineHandler: 0,
    writeMethodOrEndpoint: 0,
    findings: [],
  };

  for (const name of entries) {
    const content = fs.readFileSync(path.join(WARROOM_DIR, name), 'utf8');
    const extMatches = content.match(patterns.externalRe) || [];
    const xssMatches = content.match(patterns.xssRe) || [];
    const writeMatches = content.match(patterns.writeRe) || [];
    metrics.externalCdnOrFont += extMatches.length;
    metrics.xssSink += xssMatches.length;
    metrics.writeMethodOrEndpoint += writeMatches.length;

    if (extMatches.length || xssMatches.length || writeMatches.length) {
      metrics.findings.push({ file: name, extMatches, xssMatches, writeMatches });
    }

    if (path.extname(name) === '.html') {
      const evMatches = content.match(patterns.inlineEventRe) || [];
      const scMatches = content.match(patterns.inlineScriptRe) || [];
      const stMatches = content.match(patterns.inlineStyleRe) || [];
      const inlineTotal = evMatches.length + scMatches.length + stMatches.length;
      metrics.inlineHandler += inlineTotal;
      if (inlineTotal > 0) {
        metrics.findings.push({ file: name, evMatches, scMatches, stMatches });
      }
    }
  }

  assert.equal(metrics.externalCdnOrFont, 0, `externalCdnOrFont 必须为 0: ${JSON.stringify(metrics.findings)}`);
  assert.equal(metrics.xssSink, 0, `xssSink 必须为 0: ${JSON.stringify(metrics.findings)}`);
  assert.equal(metrics.inlineHandler, 0, `inlineHandler 必须为 0: ${JSON.stringify(metrics.findings)}`);
  assert.equal(metrics.writeMethodOrEndpoint, 0, `writeMethodOrEndpoint 必须为 0: ${JSON.stringify(metrics.findings)}`);
  return metrics;
}

function createStubElement(tag) {
  const node = {
    tagName: tag.toUpperCase(),
    className: '',
    textContent: '',
    parentNode: null,
    childNodes: [],
    attrs: new Map(),
    listeners: new Map(),
    replaceChildrenCalls: 0,
    setAttribute(k, v) {
      this.attrs.set(k, String(v));
    },
    getAttribute(k) {
      return this.attrs.get(k) || null;
    },
    removeAttribute(k) {
      this.attrs.delete(k);
    },
    addEventListener(ev, fn) {
      this.listeners.set(ev, fn);
    },
    removeEventListener(ev) {
      this.listeners.delete(ev);
    },
    appendChild(child) {
      if (child.parentNode) {
        child.parentNode.removeChild(child);
      }
      child.parentNode = this;
      this.childNodes.push(child);
      return child;
    },
    insertBefore(child, ref) {
      if (child.parentNode) {
        child.parentNode.removeChild(child);
      }
      child.parentNode = this;
      const idx = ref ? this.childNodes.indexOf(ref) : -1;
      if (idx >= 0) {
        this.childNodes.splice(idx, 0, child);
      } else {
        this.childNodes.push(child);
      }
      return child;
    },
    removeChild(child) {
      const idx = this.childNodes.indexOf(child);
      if (idx >= 0) {
        this.childNodes.splice(idx, 1);
        child.parentNode = null;
      }
      return child;
    },
    replaceChildren() {
      this.replaceChildrenCalls += 1;
      this.childNodes = [];
    },
  };
  return node;
}

function runIncrementalDomTest() {
  const container = createStubElement('div');
  const list = new IncrementalList(container, {
    maxItems: 200,
    getKey: item => String(item.id),
    createRow: item => {
      const row = createStubElement('button');
      row.setAttribute('data-id', String(item.id));
      return row;
    },
    updateRow: (node, item) => {
      node.textContent = `#${item.id}:${item.category}:${item.score}`;
    },
  });

  const buffer = [];
  for (let i = 1; i <= 250; i += 1) {
    buffer.unshift({ id: i, category: 'SPEED', score: 45 + (i % 60) });
    if (i === 50 || i === 150 || i === 250) {
      list.sync(buffer);
    }
  }

  assert.ok(list.size() <= 200, `增量列表节点数超出上限 200: ${list.size()}`);
  assert.equal(container.childNodes.length, 200, '容器内应保留最新 200 个节点');
  assert.equal(container.replaceChildrenCalls, 0, '增量刷新严禁触发 replaceChildren 全量重建');
  assert.ok(list.reusedCount >= 100, `既有节点应被复用而非销毁重建，实际复用=${list.reusedCount}`);

  return {
    pushedAlerts: 250,
    domNodes: container.childNodes.length,
    reusedNodes: list.reusedCount,
    replaceChildrenCalls: container.replaceChildrenCalls,
  };
}

async function runFairPlayDualShapeTest() {
  const genesis = '0'.repeat(64);
  const rec101 = {
    id: 101,
    at: 1735580010,
    owner: 100401,
    category: 'CLOCK',
    observed: 1.4,
    allowance: 1.05,
    verdict: 'OBSERVE',
    score: 36.0,
    previous: genesis,
  };
  rec101.digest = await sha256Hex(buildSessionMemoryPayload(rec101));

  const rec102 = {
    id: 102,
    at: 1735580020,
    owner: 100401,
    category: 'SPEED',
    observed: 22.5,
    allowance: 11.0,
    verdict: 'CORRECT',
    score: 68.5,
    previous: rec101.digest,
  };
  rec102.digest = await sha256Hex(buildSessionMemoryPayload(rec102));

  const sampleA = [rec102, rec101];
  const sampleB = [
    {
      id: 88,
      at: 1735579000,
      owner: 100402,
      category: 'DISCONTINUITY',
      score: 102.0,
      verdict: 'AUTO_SUSPEND',
      detail: '[28.4,12.0,true]',
      digest: 'c'.repeat(64),
    },
  ];
  const sampleBV2 = [
    {
      id: 89,
      at: 1735579500,
      owner: 100403,
      category: 'SPEED',
      score: 108.0,
      verdict: 'AUTO_SUSPEND',
      detail:
        '{"v":2,"observed":15000.0,"allowed":1000.0,"hard":true,"weight":100.0,"account":"cheater_01","ip":"203.0.113.9","ban_id":77}',
      digest: 'd'.repeat(64),
    },
  ];

  const normA = normalizeFairPlayRows(sampleA);
  const normB = normalizeFairPlayRows(sampleB);
  const normBV2 = normalizeFairPlayRows(sampleBV2);

  assert.equal(normA[0].chainContinuity, 'FULL_MEMORY_RING');
  assert.equal(normA[0].observed, 22.5);
  assert.equal(normA[0].allowance, 11.0);

  assert.equal(normB[0].observed, 28.4);
  assert.equal(normB[0].allowance, 12.0);
  assert.equal(normB[0].hard, true);
  assert.equal(normB[0].chainContinuity, 'PARTIAL_DB_FALLBACK');

  assert.equal(normBV2[0].detailVersion, 2);
  assert.equal(normBV2[0].observed, 15000);
  assert.equal(normBV2[0].allowance, 1000);
  assert.equal(normBV2[0].hard, true);
  assert.equal(normBV2[0].weight, 100);
  assert.equal(normBV2[0].account, 'cheater_01');
  assert.equal(normBV2[0].ip, '203.0.113.9');
  assert.equal(normBV2[0].banId, 77);
  assert.equal(normBV2[0].parseWarning, null);
  assert.equal(normBV2[0].chainContinuity, 'PARTIAL_DB_FALLBACK');

  const verifyA = await verifyEvidenceChain(normA[0], normA);
  const verifyB = await verifyEvidenceChain(normB[0], normB);
  const verifyBV2 = await verifyEvidenceChain(normBV2[0], normBV2);
  assert.equal(verifyA.verified, true);
  assert.equal(verifyA.status, 'VERIFIED_SHA256');
  assert.equal(verifyB.verified, false);
  assert.equal(verifyB.status, 'PARTIAL_DB_FALLBACK');
  assert.equal(verifyBV2.verified, false);
  assert.equal(verifyBV2.status, 'PARTIAL_DB_FALLBACK');

  // 安全回归：前驱连续但摘要或内容被篡改时必须拒绝通过（禁止 LINK_VERIFIED 绕过）
  const tamperedEntry = { ...normA[0], score: 12.0 };
  const verifyTampered = await verifyEvidenceChain(tamperedEntry, normA);
  assert.equal(verifyTampered.verified, false);
  assert.equal(verifyTampered.status, 'DIGEST_MISMATCH');

  return {
    sampleAStatus: verifyA.status,
    tamperedStatus: verifyTampered.status,
    sampleBContinuity: normB[0].chainContinuity,
    sampleBRestored: { observed: normB[0].observed, allowance: normB[0].allowance, hard: normB[0].hard },
    sampleBV2Restored: {
      observed: normBV2[0].observed,
      allowance: normBV2[0].allowance,
      hard: normBV2[0].hard,
      banId: normBV2[0].banId,
    },
  };
}

async function runAdapterDegradationAndTelemetryTest() {
  const telemetry = normalizeTelemetryRows([
    { source: 'current_server_JVM', gc_pause_p99_ms: 14.25, heap_used_bytes: 536870912 },
  ]);
  assert.equal(telemetry.gcPauseP99Ms, 14.25);
  assert.equal(telemetry.fairplayLatencyP50Ms, null);
  assert.equal(telemetry.fairplayLatencyP99Ms, null);
  assert.equal(telemetry.fairplayLatencyNote, FAIRPLAY_LATENCY_NA_LABEL);

  const statuses401 = [];
  const adapter401 = new LiveReadOnlyAdapter({
    fetchImpl: async () => ({ ok: false, status: 401, json: async () => ({ error: 'access_denied' }) }),
    EventSourceCtor: null,
    onStatus: st => statuses401.push(st),
  });
  const ok401 = await adapter401.start();
  assert.equal(ok401, false);
  assert.equal(statuses401.at(-1).code, 401);

  const received = [];
  const statuses403 = [];
  let openedEs = null;
  class FakeEventSource {
    constructor(url) {
      this.url = url;
      this.closed = false;
      openedEs = this;
    }
    close() {
      this.closed = true;
    }
  }

  const world200 = Array.from({ length: 200 }, (_, i) => ({ id: i + 1, stage: 'village', frames: 100 }));
  const adapterViewer = new LiveReadOnlyAdapter({
    fetchImpl: async url => {
      if (url === '/api/session') {
        return { ok: true, status: 200, json: async () => ({ user: 'viewer1', role: 'VIEWER', mode: 'read-only' }) };
      }
      if (url.includes('view=fairplay') || url.includes('view=bans') || url.includes('view=telemetry')) {
        return { ok: false, status: 403, json: async () => ({ error: 'access_denied' }) };
      }
      if (url.includes('view=world')) {
        return { ok: true, status: 200, json: async () => ({ rows: world200 }) };
      }
      if (url.includes('view=tuning')) {
        return { ok: true, status: 200, json: async () => ({ rows: [{ key: 'observe', default: 30 }] }) };
      }
      return { ok: true, status: 200, json: async () => ({ rows: [{ online: 200, connections: 210 }] }) };
    },
    EventSourceCtor: FakeEventSource,
    onData: patch => received.push(patch),
    onStatus: st => statuses403.push(st),
  });

  const okViewer = await adapterViewer.start();
  assert.equal(okViewer, true);
  assert.equal(received[0].fairplayDenied, true);
  assert.equal(received[0].worldCapped, true);
  assert.ok(statuses403.some(s => s.code === 403));

  openedEs.onerror();
  await new Promise(resolve => setTimeout(resolve, 10));
  assert.ok(statuses403.some(s => s.code === 429));

  adapterViewer.stop();
  assert.equal(openedEs.closed, true);

  return {
    degraded401: true,
    degraded403Viewer: true,
    degraded429Sse: true,
    gcIsolatedFromFairPlay: true,
  };
}

function runMockAndTopologySmokeTest() {
  const feed = new MockFeedController({ seed: 12345 });
  const snap = feed.snapshot();
  assert.ok(snap.fairplay.length >= 18);
  assert.ok(snap.topology.nodes.length >= 8);
  assert.equal(snap.telemetry.fairplayLatencyP99Ms, null);

  const stage = createStubElement('div');
  const prevDoc = globalThis.document;
  globalThis.document = { createElement: tag => createStubElement(tag) };
  try {
    const handle = mountTopology(stage, {});
    handle.updateGraph(snap.topology);
    handle.setFilter({ minTaint: 0.5 });
    handle.resetView();
    handle.destroy();
  } finally {
    globalThis.document = prevDoc;
  }
  return { mockAlerts: snap.fairplay.length, topoNodes: snap.topology.nodes.length };
}

async function main() {
  const security = runStaticSecurityGate();
  const dom = runIncrementalDomTest();
  const dualShape = await runFairPlayDualShapeTest();
  const adapter = await runAdapterDegradationAndTelemetryTest();
  const smoke = runMockAndTopologySmokeTest();

  const summary = {
    status: 'PASS',
    security,
    dom,
    dualShape,
    adapter,
    smoke,
  };
  console.log(JSON.stringify(summary, null, 2));
}

main().catch(err => {
  console.error('WARROOM TEST FAILED:', err);
  process.exit(1);
});
