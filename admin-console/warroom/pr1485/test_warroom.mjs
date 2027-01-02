// 【职责】提供零依赖 Node.js ESM 静态安全门禁、双形态适配层降级测试与虚拟 DOM 增量自测。
// 【上下游】扫描 admin-console/warroom/ 全部前端文件并导入核心模块执行契约断言。
// 【线程/不变量】全部断言通过才返回退出码 0；自身不包含任何被禁止的明文危险模式。
// 【修改验证入口】在仓库根目录运行 node admin-console/warroom/test_warroom.mjs。

import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import { IncrementalList } from './l121_dom_safe.js';
import {
  FAIRPLAY_LATENCY_NA_LABEL,
  LiveReadOnlyAdapter,
  normalizeFairPlayRows,
  normalizeTelemetryRows,
  serializeSessionObservationJavaJson,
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

function sha256NodeHex(text) {
  return crypto.createHash('sha256').update(text, 'utf8').digest('hex');
}

async function runFairPlayDualShapeTest() {
  const genesis = '0'.repeat(64);
  const javaJson101 = `{"id":101,"at":1735580010,"owner":100401,"category":"CLOCK","observed":1.4,"allowance":1.05,"verdict":"OBSERVE","score":36.0,"previous":"${genesis}"}`;
  const digest101 = sha256NodeHex(javaJson101);
  const javaJson102 = `{"id":102,"at":1735580020,"owner":100401,"category":"SPEED","observed":22.5,"allowance":11.0,"verdict":"CORRECT","score":68.5,"previous":"${digest101}"}`;
  const digest102 = sha256NodeHex(javaJson102);

  const sampleA = [
    {
      id: 102,
      at: 1735580020,
      owner: 100401,
      category: 'SPEED',
      observed: 22.5,
      allowance: 11.0,
      verdict: 'CORRECT',
      score: 68.5,
      previous: digest101,
      digest: digest102,
    },
    {
      id: 101,
      at: 1735580010,
      owner: 100401,
      category: 'CLOCK',
      observed: 1.4,
      allowance: 1.05,
      verdict: 'OBSERVE',
      score: 36.0,
      previous: genesis,
      digest: digest101,
    },
  ];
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

  const normA = normalizeFairPlayRows(sampleA);
  const normB = normalizeFairPlayRows(sampleB);

  assert.equal(serializeSessionObservationJavaJson(normA[1]), javaJson101);
  assert.equal(serializeSessionObservationJavaJson(normA[0]), javaJson102);
  assert.equal(normA[0].chainContinuity, 'FULL_MEMORY_RING');
  assert.equal(normA[0].observed, 22.5);
  assert.equal(normA[0].allowance, 11.0);

  assert.equal(normB[0].observed, 28.4);
  assert.equal(normB[0].allowance, 12.0);
  assert.equal(normB[0].hard, true);
  assert.equal(normB[0].chainContinuity, 'PARTIAL_DB_FALLBACK');

  const verifyA = await verifyEvidenceChain(normA[0], normA);
  const verifyB = await verifyEvidenceChain(normB[0], normB);
  assert.equal(verifyA.verified, true);
  assert.equal(verifyA.status, 'VERIFIED_SHA256');
  assert.equal(verifyB.verified, false);
  assert.equal(verifyB.status, 'PARTIAL_DB_FALLBACK');

  return {
    sampleAStatus: verifyA.status,
    sampleBContinuity: normB[0].chainContinuity,
    sampleBRestored: { observed: normB[0].observed, allowance: normB[0].allowance, hard: normB[0].hard },
  };
}

async function runAntiTamperAndJavaCompatTest() {
  const genesis = '0'.repeat(64);
  const edgeRow = {
    id: 201,
    at: 1735581000,
    owner: 100999,
    category: 'A<B>&"\\C\n',
    observed: 1e7,
    allowance: 0,
    verdict: 'AUTO_SUSPEND',
    score: 100,
    previous: genesis,
    chainContinuity: 'FULL_MEMORY_RING',
  };
  const expectedEdgeJson = `{"id":201,"at":1735581000,"owner":100999,"category":"A\\u003cB\\u003e\\u0026\\"\\\\C\\u000a","observed":1.0E7,"allowance":0.0,"verdict":"AUTO_SUSPEND","score":100.0,"previous":"${genesis}"}`;
  assert.equal(serializeSessionObservationJavaJson(edgeRow), expectedEdgeJson);
  edgeRow.digest = sha256NodeHex(expectedEdgeJson);

  const validEdge = await verifyEvidenceChain(edgeRow, [edgeRow]);
  assert.equal(validEdge.verified, true);
  assert.equal(validEdge.status, 'VERIFIED_SHA256');

  const tamperedScore = await verifyEvidenceChain({ ...edgeRow, score: 999 }, [edgeRow]);
  assert.equal(tamperedScore.verified, false);
  assert.equal(tamperedScore.status, 'TAMPERED_DIGEST');

  const tamperedVerdict = await verifyEvidenceChain({ ...edgeRow, verdict: 'PASS' }, [edgeRow]);
  assert.equal(tamperedVerdict.verified, false);
  assert.equal(tamperedVerdict.status, 'TAMPERED_DIGEST');

  const tamperedOwner = await verifyEvidenceChain({ ...edgeRow, owner: 100001 }, [edgeRow]);
  assert.equal(tamperedOwner.verified, false);
  assert.equal(tamperedOwner.status, 'TAMPERED_DIGEST');

  const invalidDigest = await verifyEvidenceChain({ ...edgeRow, digest: 'TAMPERED_NOT_SHA256' }, [edgeRow]);
  assert.equal(invalidDigest.verified, false);
  assert.equal(invalidDigest.status, 'DIGEST_INVALID');

  const nullDigest = await verifyEvidenceChain({ ...edgeRow, digest: null }, [edgeRow]);
  assert.equal(nullDigest.verified, false);
  assert.equal(nullDigest.status, 'DIGEST_INVALID');

  const nextRow = {
    id: 202,
    at: 1735581010,
    owner: 100999,
    category: 'SPEED',
    observed: 1e-4,
    allowance: 11,
    verdict: 'CORRECT',
    score: 60,
    previous: edgeRow.digest,
    chainContinuity: 'FULL_MEMORY_RING',
  };
  nextRow.digest = sha256NodeHex(serializeSessionObservationJavaJson(nextRow));
  const chainTampered = await verifyEvidenceChain({ ...nextRow, score: 12 }, [nextRow, edgeRow]);
  assert.equal(chainTampered.verified, false);
  assert.equal(chainTampered.status, 'TAMPERED_DIGEST');

  const chainGap = await verifyEvidenceChain(nextRow, [nextRow]);
  assert.equal(chainGap.verified, false);
  assert.equal(chainGap.status, 'CHAIN_GAP');

  const nanScore = await verifyEvidenceChain({ ...edgeRow, score: Number.NaN }, [edgeRow]);
  assert.equal(nanScore.verified, false);
  assert.equal(nanScore.status, 'TAMPERED_DIGEST');

  return {
    javaEdgeStatus: validEdge.status,
    tamperBlocked: true,
    chainGapStatus: chainGap.status,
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

async function runMockAndTopologySmokeTest() {
  const feed = new MockFeedController({ seed: 12345 });
  const snap = feed.snapshot();
  assert.ok(snap.fairplay.length >= 18);
  assert.ok(snap.topology.nodes.length >= 8);
  assert.equal(snap.telemetry.fairplayLatencyP99Ms, null);

  for (const alert of snap.fairplay) {
    const verified = await verifyEvidenceChain(alert, snap.fairplay);
    assert.equal(verified.verified, true, `Mock alert #${alert.id} 应通过真实 SHA-256 验真`);
    assert.equal(verified.status, 'VERIFIED_SHA256');
  }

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
  return { mockAlerts: snap.fairplay.length, mockAllVerified: true, topoNodes: snap.topology.nodes.length };
}

async function main() {
  const security = runStaticSecurityGate();
  const dom = runIncrementalDomTest();
  const dualShape = await runFairPlayDualShapeTest();
  const antiTamper = await runAntiTamperAndJavaCompatTest();
  const adapter = await runAdapterDegradationAndTelemetryTest();
  const smoke = await runMockAndTopologySmokeTest();

  const summary = {
    status: 'PASS',
    security,
    dom,
    dualShape,
    antiTamper,
    adapter,
    smoke,
  };
  console.log(JSON.stringify(summary, null, 2));
}

main().catch(err => {
  console.error('WARROOM TEST FAILED:', err);
  process.exit(1);
});
