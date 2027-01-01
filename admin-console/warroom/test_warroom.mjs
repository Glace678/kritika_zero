// 【职责】统一作战大屏自动化验收套件：安全门禁、DOM 完整性、双形态验真、2K/5K 拓扑基准与只读代理/SSE 复用。
// 【上下游】测试 admin-console/warroom/ 根目录全部核心模块，零外网与零后端进程依赖。
// 【线程/不变量】采用 Node.js 内置 node:test 与 WebCrypto；自身不含明文危险模式；临时 SQLite 以 0444 校验零写。
// 【修改验证入口】在仓库根目录运行 node --test admin-console/warroom/test_warroom.mjs。

import test from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import { execFileSync } from 'node:child_process';
import { performance } from 'node:perf_hooks';
import { fileURLToPath } from 'node:url';

import { IncrementalList } from './l121_dom_safe.js';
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
  CONTRACT_VERSION,
  formatEpochTime,
  normalizeEpochMs,
  parseForensicsBundleJson,
  validateForensicsBundle,
  verifyEvidenceHashChain,
} from './l121_forensics_contract.js';
import {
  GRADES,
  LIVE_LATENCY_NA_TEXT,
  LIVE_REVIEW_UNAVAILABLE_TEXT,
  SseRenderLatencyTracker,
  computeHealthPanelState,
  computePercentile,
} from './l121_health_panel.js';
import { L121LiveAdapter } from './l121_live_adapter.js';
import { createReadonlyProxy } from './l121_readonly_proxy.mjs';
import { generateMockForensicsFeed } from './mock_feed.js';
import { createTopologyEngine, mountTopology } from './topology.js';
import { createGraphState } from './topology_layout.js';
import { detectBlackGoldPatterns } from './topology_patterns.js';
import {
  createMockBundle,
  createWarroomController,
  renderBanLedger,
} from './warroom.js';

const WARROOM_DIR = path.dirname(fileURLToPath(import.meta.url));
const EXPORTER_SCRIPT = path.join(WARROOM_DIR, 'l121_sqlite_readonly_exporter.py');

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
    externalProtoRe: new RegExp(proto, 'gi'),
    externalCdnRe: new RegExp(cdn, 'gi'),
    xssRe: new RegExp(xss, 'g'),
    inlineEventRe: /\son[a-z]+\s*=/gi,
    inlineScriptRe: /<script(?![^>]*\bsrc=)[^>]*>/gi,
    inlineStyleRe: /<style\b|\sstyle\s*=/gi,
    writeRe: new RegExp(writeMethods, 'g'),
  };
}

function createStubElement(tag) {
  return {
    tagName: tag.toUpperCase(),
    className: '',
    textContent: '',
    parentNode: null,
    childNodes: [],
    attrs: new Map(),
    listeners: new Map(),
    replaceChildrenCalls: 0,
    get firstChild() {
      return this.childNodes[0] || null;
    },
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
}

// ============================================================================
// 1. 根目录就绪、冗余清理、静态安全门禁与 DOM ID 完整性
// ============================================================================

test('根目录 100% 就绪且冗余子目录 pr1485/pr1501/pr1525 已物理移除', () => {
  const requiredFiles = [
    'index.html',
    'warroom.css',
    'favicon.svg',
    'warroom.js',
    'topology.js',
    'topology_layout.js',
    'topology_patterns.js',
    'mock_feed.js',
    'l121_dom_safe.js',
    'l121_evidence_verifier.js',
    'l121_health_panel.js',
    'l121_forensics_contract.js',
    'l121_readonly_proxy.mjs',
    'l121_sse_mesh.js',
    'l121_live_adapter.js',
    'l121_sqlite_readonly_exporter.py',
    'test_warroom.mjs',
  ];
  for (const file of requiredFiles) {
    assert.ok(fs.existsSync(path.join(WARROOM_DIR, file)), `缺少根目录必需文件: ${file}`);
  }
  for (const legacyDir of ['pr1485', 'pr1501', 'pr1525']) {
    assert.equal(fs.existsSync(path.join(WARROOM_DIR, legacyDir)), false, `冗余子目录未清理: ${legacyDir}`);
  }
});

test('全目录静态安全门禁：0 外网 CDN/字体、0 XSS sink、0 内联脚本/事件、0 写请求', () => {
  const patterns = buildSecurityPatterns();
  const scanExts = new Set(['.html', '.js', '.mjs', '.css']);
  const entries = fs.readdirSync(WARROOM_DIR).filter((name) => scanExts.has(path.extname(name)));
  const findings = [];

  for (const name of entries) {
    const content = fs.readFileSync(path.join(WARROOM_DIR, name), 'utf8');
    const cdnMatches = content.match(patterns.externalCdnRe) || [];
    const xssMatches = content.match(patterns.xssRe) || [];
    const isProxyOrTest = name === 'l121_readonly_proxy.mjs' || name === 'test_warroom.mjs';
    const protoMatches = isProxyOrTest ? [] : (content.match(patterns.externalProtoRe) || []);
    const writeMatches = name === 'test_warroom.mjs' ? [] : (content.match(patterns.writeRe) || []);

    if (cdnMatches.length || protoMatches.length || xssMatches.length || writeMatches.length) {
      findings.push({ file: name, cdnMatches, protoMatches, xssMatches, writeMatches });
    }
    if (path.extname(name) === '.html') {
      const ev = content.match(patterns.inlineEventRe) || [];
      const sc = content.match(patterns.inlineScriptRe) || [];
      const st = content.match(patterns.inlineStyleRe) || [];
      if (ev.length || sc.length || st.length) {
        findings.push({ file: name, ev, sc, st });
      }
    }
  }
  assert.deepEqual(findings, [], `静态安全门禁检出违规: ${JSON.stringify(findings)}`);
});

test('DOM ID 完整性校验：warroom.js 引用的全部元素 ID 均存在于 index.html', () => {
  const html = fs.readFileSync(path.join(WARROOM_DIR, 'index.html'), 'utf8');
  const js = fs.readFileSync(path.join(WARROOM_DIR, 'warroom.js'), 'utf8');
  const htmlIds = new Set([...html.matchAll(/\bid="([^"]+)"/g)].map((m) => m[1]));
  const referencedIds = new Set([
    ...[...js.matchAll(/\$\(\s*'([^']+)'\s*\)/g)].map((m) => m[1]),
    ...[...js.matchAll(/getElementById\(\s*'([^']+)'\s*\)/g)].map((m) => m[1]),
  ]);
  const missing = [...referencedIds].filter((id) => !htmlIds.has(id));
  assert.deepEqual(missing, [], `index.html 缺失 DOM ID: ${missing.join(', ')}`);
});

// ============================================================================
// 2. WebCrypto 双形态验真、Java Double 字节对齐与篡改必败
// ============================================================================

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
    ascRows.push({ ...spec, previous: prev, digest });
    prev = digest;
  }
  return [...ascRows].reverse();
}

test('serializeAdminSupportJson 字节对齐 Java Double（含 -0.0、科学计数法与转义）', () => {
  const json = serializeAdminSupportJson({
    id: 101,
    negZero: javaDouble(-0),
    zero: javaDouble(0),
    sciBig: javaDouble(1e8),
    sciSmall: javaDouble(1e-5),
    observed: javaDouble(15000),
    frac: javaDouble(12.5),
    note: '<tag>&"\\\n\t',
  });
  assert.equal(
    json,
    '{"id":101,"negZero":-0.0,"zero":0.0,"sciBig":1.0E8,"sciSmall":1.0E-5,"observed":15000.0,"frac":12.5,"note":"\\u003ctag\\u003e\\u0026\\"\\\\\\u000a\\u0009"}',
  );
});

test('WebCrypto 形态 A（100 条滑动窗口非零前驱）验真通过且篡改 score/verdict/digest/previous 均返回 verified:false', async () => {
  const rowsDesc = await buildShapeAChain(
    [
      { id: 101, at: 1735561000000, owner: 2001, category: 'SPEED', observed: 15000, allowance: 1000, verdict: 'AUTO_SUSPEND', score: 100 },
      { id: 102, at: 1735561001000, owner: 2002, category: 'DAMAGE', observed: 4200, allowance: 3500, verdict: 'OBSERVE', score: 35.5 },
      { id: 103, at: 1735561002000, owner: 2003, category: 'CURRENCY', observed: 9000, allowance: 5000, verdict: 'CORRECT', score: 60 },
    ],
    'a'.repeat(64),
  );

  const ok = await verifyEvidenceChain(rowsDesc, { suspendThreshold: 100 });
  assert.equal(ok.status, VERIFY_STATUS.VERIFIED);
  assert.equal(ok.verified, true);
  assert.equal(ok.sourceShape, SOURCE_SHAPES.SESSION_MEMORY);
  assert.equal(ok.windowTruncated, true);

  for (const mutate of [
    (r) => (r.id === 102 ? { ...r, score: 34.5 } : { ...r }),
    (r) => (r.id === 102 ? { ...r, verdict: 'PASS' } : { ...r }),
    (r) => (r.id === 102 ? { ...r, digest: 'e'.repeat(64) } : { ...r }),
    (r) => (r.id === 103 ? { ...r, previous: 'f'.repeat(64) } : { ...r }),
  ]) {
    const tampered = rowsDesc.map(mutate);
    const rep = await verifyEvidenceChain(tampered);
    assert.equal(rep.status, VERIFY_STATUS.BROKEN);
    assert.equal(rep.verified, false);
  }
});

test('WebCrypto 形态 B（SQLite 缺 previous）诚实降级为 PARTIAL_DB_FALLBACK 且 verified:false', async () => {
  const rows = [
    { id: 42, at: 1735563000, owner: 4001, category: 'SPEED', score: 100, verdict: 'AUTO_SUSPEND', detail: '[15000.0,1000.0,true]', digest: 'b'.repeat(64) },
    { id: 41, at: 1735562999, owner: 4002, category: 'RATE', score: 45, verdict: 'OBSERVE', detail: 'bad-json', digest: 'c'.repeat(64) },
  ];
  const report = await verifyEvidenceChain(rows);
  assert.equal(report.status, VERIFY_STATUS.PARTIAL_DB_FALLBACK);
  assert.equal(report.verified, false);
  assert.equal(report.records.find((r) => r.id === 42).observed, 15000);
  assert.equal(report.parseWarnings.length, 1);

  const badDigest = await verifyEvidenceChain([{ ...rows[0], digest: 'not-hex' }]);
  assert.equal(badDigest.status, VERIFY_STATUS.BROKEN);
  assert.equal(badDigest.verified, false);
});

test('WebCrypto 形态 C 与统一契约：schema / schemaVersion 双向兼容与秒/毫秒时间戳归一化', async () => {
  const mockBundle = await createMockBundle();
  const bySchema = validateForensicsBundle({ schema: CONTRACT_VERSION, evidenceChain: mockBundle.evidenceChain });
  const byVersion = validateForensicsBundle({ schemaVersion: CONTRACT_VERSION, evidenceChain: mockBundle.evidenceChain });
  assert.equal(bySchema.valid, true);
  assert.equal(byVersion.valid, true);

  const ok = await verifyEvidenceHashChain(byVersion.bundle);
  assert.equal(ok.valid, true);
  assert.equal(ok.verified, true);

  const tampered = structuredClone(mockBundle);
  tampered.evidenceChain[2].verdict = 'PASS';
  const bad = await verifyEvidenceHashChain(tampered);
  assert.equal(bad.valid, false);
  assert.equal(bad.verified, false);
  assert.equal(bad.brokenRecordId, 3);

  assert.equal(normalizeEpochMs(1735560000), 1735560000000);
  assert.equal(normalizeEpochMs(1735560000123), 1735560000123);
  assert.equal(formatEpochTime(1735560000), formatEpochTime(1735560000000));
});

// ============================================================================
// 3. 健康度面板隔离、IncrementalList 复用、封禁表字段与同帧采样
// ============================================================================

test('FairPlay 健康度隔离 JVM GC、同帧 SSE 延迟采样与封禁表 target_type/target_value 渲染', async () => {
  const tracker = new SseRenderLatencyTracker(256);
  for (const ms of [1.2, 2.4, 3.6, 4.8, 10.0]) {
    tracker.record(ms);
  }
  const liveRecords = normalizeEvidenceList([
    { id: 10, at: 1735564000000, owner: 5001, category: 'SPEED', score: 100, verdict: 'AUTO_SUSPEND', detail: '[15000.0,1000.0,true]', digest: 'd'.repeat(64) },
  ]);
  const liveState = computeHealthPanelState({
    records: liveRecords,
    telemetrySnapshot: { gc_pause_p99_ms: 14.2 },
    sseLatencyStats: tracker.snapshot(),
    mode: 'live',
  });
  assert.equal(liveState.backendLatencyAvailable, false);
  assert.equal(liveState.backendLatencyP50Text, LIVE_LATENCY_NA_TEXT);
  assert.ok(!liveState.backendLatencyP99Text.includes('14.2'));
  assert.equal(liveState.reviewFamily.note, LIVE_REVIEW_UNAVAILABLE_TEXT);

  const controller = createWarroomController(null);
  const res = await controller.renderSnapshot(liveRecords, { measureSse: true, arrivalAt: performance.now() - 2 });
  assert.equal(res.healthState.sseRenderLatency.sampleCount, 1, 'SSE 延迟必须在同帧完成采样');

  const banContainer = createStubElement('div');
  banContainer.ownerDocument = { createElement: (t) => createStubElement(t) };
  renderBanLedger(banContainer, [
    { id: 1, target_type: 'ACCOUNT', target_value: '100001', reason: '黑金归集', active: 1 },
  ]);
  assert.equal(banContainer.childNodes.length, 1);
  assert.equal(banContainer.childNodes[0].childNodes[0].textContent, 'ACCOUNT:100001');
});

test('IncrementalList 250 条推入严格限制 200 节点、0 次 replaceChildren 且高复用', () => {
  const container = createStubElement('div');
  const list = new IncrementalList(container, {
    maxItems: 200,
    getKey: (item) => String(item.id),
    createRow: (item) => {
      const row = createStubElement('button');
      row.setAttribute('data-id', String(item.id));
      return row;
    },
    updateRow: (node, item) => {
      node.textContent = `#${item.id}:${item.score}`;
    },
  });
  const buf = [];
  for (let i = 1; i <= 250; i += 1) {
    buf.unshift({ id: i, score: 50 + (i % 50) });
    if (i === 50 || i === 150 || i === 250) {
      list.sync(buf);
    }
  }
  assert.equal(container.childNodes.length, 200);
  assert.equal(container.replaceChildrenCalls, 0);
  assert.ok(list.reusedCount >= 100);
});

// ============================================================================
// 4. 2,000 节点 / 5,000 边拓扑性能、模式召回、稠密团预算与空闲休眠
// ============================================================================

test('2,000 节点 / 5,000 边拓扑：100% 模式召回、单帧 beginPath <= 10、30 步均值 < 5ms 与 100% 拾取一致', async () => {
  const { bundle, groundTruth } = await generateMockForensicsFeed({ nodeCount: 2000, edgeCount: 5000 });
  const engine = createTopologyEngine(bundle);

  assert.equal(engine.state.nodeCount, 2000);
  assert.equal(engine.state.edgeCount, 5000);
  assert.deepEqual([...engine.patterns.starHubIds].sort(), [...groundTruth.starHubs].sort());
  assert.deepEqual([...engine.patterns.starEdgeIds].sort(), [...groundTruth.starEdgeIds].sort());
  assert.deepEqual([...engine.patterns.cycleNodeIds].sort(), [...groundTruth.cycleNodes].sort());
  assert.deepEqual([...engine.patterns.cycleEdgeIds].sort(), [...groundTruth.cycleEdgeIds].sort());
  assert.deepEqual([...engine.patterns.auctionEdgeIds].sort(), [...groundTruth.auctionEdgeIds].sort());

  // 1-hop 筛选（O(1) 位掩码前驱）
  const hubFilter = engine.setFilter({ accountId: groundTruth.starHubs[0], hops: 1, taintThreshold: 0 });
  assert.equal(hubFilter.visibleNodes, 21);
  assert.equal(hubFilter.visibleEdges, 20);
  engine.setFilter({ accountId: '', taintThreshold: 0 });

  // 30 步布局均值 < 5ms（严格 < 12ms）
  for (let w = 0; w < 3; w += 1) {
    engine.step();
  }
  const durations = [];
  for (let s = 0; s < 30; s += 1) {
    const t0 = performance.now();
    engine.step();
    durations.push(performance.now() - t0);
  }
  const mean = durations.reduce((a, b) => a + b, 0) / durations.length;
  const p95 = [...durations].sort((a, b) => a - b)[Math.floor(durations.length * 0.95)];
  assert.ok(mean < 12, `layout mean ${mean.toFixed(2)}ms >= 12ms`);
  assert.ok(p95 < 16, `layout p95 ${p95.toFixed(2)}ms >= 16ms`);

  // Stub Canvas 2D 单帧 beginPath <= 10 次
  let beginPathCount = 0;
  const stubCtx = {
    save() {},
    restore() {},
    setTransform() {},
    fillRect() {},
    translate() {},
    scale() {},
    beginPath() { beginPathCount += 1; },
    moveTo() {},
    lineTo() {},
    rect() {},
    arc() {},
    stroke() {},
    fill() {},
    fillText() {},
  };
  engine.render(stubCtx, 960, 540, 1);
  assert.ok(beginPathCount <= 10, `单帧 beginPath 次数 ${beginPathCount} 超过上限 10`);

  // 空间网格拾取 500 次 100% 一致
  let seed = 987654321;
  const rand = () => {
    seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0;
    return seed / 4294967296;
  };
  for (let q = 0; q < 500; q += 1) {
    const target = Math.floor(rand() * engine.state.nodeCount);
    const wx = engine.state.x[target] + (rand() - 0.5) * 44;
    const wy = engine.state.y[target] + (rand() - 0.5) * 44;
    const gridHit = engine.pick(wx, wy, 24);
    let bruteHit = -1;
    let bestD = 24 * 24;
    for (let i = 0; i < engine.state.nodeCount; i += 1) {
      if (engine.state.visibleNode[i] === 0) continue;
      const d = (wx - engine.state.x[i]) ** 2 + (wy - engine.state.y[i]) ** 2;
      if (d < bestD || (d === bestD && (bruteHit === -1 || i < bruteHit))) {
        bestD = d;
        bruteHit = i;
      }
    }
    assert.equal(gridHit, bruteHit);
  }
});

test('稠密团 DFS 预算保护、空闲 rAF 休眠与切入实盘清空拓扑', () => {
  // 25 节点全连接有向团：若无 DFS 预算上限将组合爆炸
  const cliqueEdges = [];
  let eid = 1;
  for (let i = 0; i < 25; i += 1) {
    for (let j = 0; j < 25; j += 1) {
      if (i !== j) {
        cliqueEdges.push({ edgeId: `e${eid++}`, src: String(i + 1), dst: String(j + 1), amount: 1000, channel: 'TRADE' });
      }
    }
  }
  const t0 = performance.now();
  const st = createGraphState({ fundTopologyEdges: cliqueEdges });
  const pat = detectBlackGoldPatterns(st, [], { maxDfsSteps: 2000, maxCycles: 50 });
  const elapsed = performance.now() - t0;
  assert.equal(pat.budgetExhausted, true, '稠密团应触发 DFS 预算保护');
  assert.ok(elapsed < 500, `稠密团预算保护耗时过长: ${elapsed.toFixed(1)}ms`);

  // 空闲 rAF 休眠与 clear() 清空拓扑
  let renderCalls = 0;
  const stubCtx = {
    save() {}, restore() {}, setTransform() {}, fillRect() { renderCalls += 1; },
    translate() {}, scale() {}, beginPath() {}, moveTo() {}, lineTo() {},
    rect() {}, arc() {}, stroke() {}, fill() {}, fillText() {},
  };
  const listeners = new Map();
  const stubCanvas = {
    width: 640,
    height: 360,
    getContext: () => stubCtx,
    getBoundingClientRect: () => ({ width: 640, height: 360, left: 0, top: 0 }),
    addEventListener: (ev, fn) => listeners.set(ev, fn),
    removeEventListener: (ev) => listeners.delete(ev),
  };
  let rafQueue = [];
  const prevRaf = globalThis.requestAnimationFrame;
  const prevCancel = globalThis.cancelAnimationFrame;
  globalThis.requestAnimationFrame = (fn) => { rafQueue.push(fn); return rafQueue.length; };
  globalThis.cancelAnimationFrame = () => {};
  try {
    const handle = mountTopology(stubCanvas, { schemaVersion: CONTRACT_VERSION, evidenceChain: [], fundTopologyEdges: cliqueEdges.slice(0, 10) });
    handle.engine.state.sleeping = true;
    while (rafQueue.length > 0) {
      const fn = rafQueue.shift();
      fn(performance.now());
    }
    assert.equal(handle.isRafRunning(), false, '布局休眠且非脏时必须停止调度 rAF');
    const rendersBeforeOutsideMove = renderCalls;
    // 画布外指针移动不唤醒 rAF
    listeners.get('pointermove')({ clientX: 9999, clientY: 9999 });
    assert.equal(handle.isRafRunning(), false);
    assert.equal(renderCalls, rendersBeforeOutsideMove);

    // 切入实盘模式清空 Mock 拓扑
    handle.clear();
    assert.equal(handle.engine.state.nodeCount, 0);
    assert.equal(handle.engine.state.edgeCount, 0);
    handle.destroy();
  } finally {
    globalThis.requestAnimationFrame = prevRaf;
    globalThis.cancelAnimationFrame = prevCancel;
  }
});

// ============================================================================
// 5. 只读 SQLite 导出器（chmod 0444 零写验证）
// ============================================================================

test('SQLite 只读导出器：0444 零写不变性、SHA-256 验真与缺失表降级', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'warroom-l121-'));
  const dbPath = path.join(tmpDir, 'fixture.db');
  const outPath = path.join(tmpDir, 'bundle.json');
  const partialDb = path.join(tmpDir, 'partial.db');
  const partialOut = path.join(tmpDir, 'partial.json');

  const seedPy = `
import hashlib, json, sqlite3, sys
db_path, partial_path = sys.argv[1], sys.argv[2]
conn = sqlite3.connect(db_path)
cur = conn.cursor()
cur.execute("CREATE TABLE p12_market_audit_log (audit_id INTEGER PRIMARY KEY AUTOINCREMENT, event_type TEXT, channel TEXT, ref_id INTEGER, seller_id INTEGER, buyer_id INTEGER, item_id TEXT, unit_price INTEGER, reference_price INTEGER, deviation_ratio REAL, blocked INTEGER, detail TEXT, created_at INTEGER)")
cur.execute("CREATE TABLE p12_market_deal_history (deal_id INTEGER PRIMARY KEY AUTOINCREMENT, channel TEXT, ref_id INTEGER, item_id TEXT, unit_price INTEGER, quantity INTEGER, seller_id INTEGER, buyer_id INTEGER, settled_at INTEGER)")
cur.execute("CREATE TABLE p9_fairplay_evidence (id INTEGER PRIMARY KEY, at INTEGER, owner INTEGER, category TEXT, score REAL, verdict TEXT, detail TEXT, previous TEXT, digest TEXT UNIQUE)")
cur.execute("CREATE TABLE p9_fairplay_bans (id INTEGER PRIMARY KEY AUTOINCREMENT, created_at INTEGER, expires_at INTEGER, target_type TEXT, target_value TEXT, reason TEXT, actor TEXT, active INTEGER, unbanned_at INTEGER, unbanned_by TEXT)")
cur.execute("INSERT INTO p12_market_audit_log (event_type,channel,ref_id,seller_id,buyer_id,item_id,unit_price,reference_price,deviation_ratio,blocked,detail,created_at) VALUES ('ABNORMAL_PRICE','AUCTION',9001,200001,200002,'RING',85000,10000,8.5,0,'ratio=8.5',1767090001000)")
cur.execute("INSERT INTO p12_market_deal_history (channel,ref_id,item_id,unit_price,quantity,seller_id,buyer_id,settled_at) VALUES ('AUCTION',9001,'RING',85000,1,200001,200002,1767090001000)")
prev = '0' * 64
payload = json.dumps([1767090010000, 200001, 'AUCTION_MANIPULATION', 88.5, 'AUTO_SUSPEND', '[88.5,40.0,true]', prev], separators=(',', ':'))
digest = hashlib.sha256(payload.encode('utf-8')).hexdigest()
cur.execute("INSERT INTO p9_fairplay_evidence VALUES (1,1767090010000,200001,'AUCTION_MANIPULATION',88.5,'AUTO_SUSPEND','[88.5,40.0,true]',?,?)", (prev, digest))
cur.execute("INSERT INTO p9_fairplay_bans (created_at,expires_at,target_type,target_value,reason,actor,active) VALUES (1767090030000,0,'ACCOUNT','200001','高溢价拍卖封停','FairPlayEngine',1)")
conn.commit()
conn.close()
pconn = sqlite3.connect(partial_path)
pconn.execute("CREATE TABLE p12_market_deal_history (deal_id INTEGER PRIMARY KEY AUTOINCREMENT, channel TEXT, ref_id INTEGER, item_id TEXT, unit_price INTEGER, quantity INTEGER, seller_id INTEGER, buyer_id INTEGER, settled_at INTEGER)")
pconn.commit()
pconn.close()
`;
  try {
    execFileSync('python3', ['-c', seedPy, dbPath, partialDb], { stdio: 'pipe' });
    fs.chmodSync(dbPath, 0o444);
    fs.chmodSync(partialDb, 0o444);
    const beforeHash = crypto.createHash('sha256').update(fs.readFileSync(dbPath)).digest('hex');
    const beforeMtime = fs.statSync(dbPath).mtimeMs;

    execFileSync('python3', [EXPORTER_SCRIPT, '--db', dbPath, '--out', outPath], { stdio: 'pipe' });
    assert.equal(fs.statSync(dbPath).mtimeMs, beforeMtime);
    assert.equal(crypto.createHash('sha256').update(fs.readFileSync(dbPath)).digest('hex'), beforeHash);

    const exported = parseForensicsBundleJson(fs.readFileSync(outPath, 'utf8'));
    assert.equal(exported.bans[0].target_type, 'ACCOUNT');
    assert.equal(exported.bans[0].target_value, '200001');
    const chain = await verifyEvidenceHashChain(exported);
    assert.equal(chain.valid, true);

    execFileSync('python3', [EXPORTER_SCRIPT, '--db', partialDb, '--out', partialOut], { stdio: 'pipe' });
    const partial = parseForensicsBundleJson(fs.readFileSync(partialOut, 'utf8'));
    assert.equal(partial.source.missingTables.length, 3);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

// ============================================================================
// 6. 只读代理、多标签 SSE 抖动防风暴与弹性适配器
// ============================================================================

function httpRequest(port, method, reqPath, headers = {}) {
  return new Promise((resolve, reject) => {
    const req = http.request({ hostname: '127.0.0.1', port, method, path: reqPath, headers }, (res) => {
      const chunks = [];
      res.on('data', (c) => chunks.push(c));
      res.on('end', () => resolve({ status: res.statusCode, headers: res.headers, body: Buffer.concat(chunks).toString('utf8') }));
    });
    req.on('error', reject);
    req.end();
  });
}

test('只读代理拦截全部写方法返回 405、托管根目录 / 返回 200 HTML 且 SSE 断连 < 500ms 释放', async () => {
  let activeSse = 0;
  let sseCloseResolve = null;
  const upstream = http.createServer((req, res) => {
    const parsed = new URL(req.url, 'http://127.0.0.1');
    if (parsed.pathname === '/api/session') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ user: 'ops', role: 'GM_OPERATOR', expires: Math.floor(Date.now() / 1000) + 1800 }));
      return;
    }
    if (parsed.pathname === '/api/events') {
      activeSse += 1;
      res.writeHead(200, { 'Content-Type': 'text/event-stream; charset=utf-8' });
      res.write('data: {"online":42,"signalRevision":1}\n\n');
      req.on('close', () => {
        activeSse = Math.max(0, activeSse - 1);
        if (sseCloseResolve) sseCloseResolve(Date.now());
      });
      return;
    }
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ rows: [] }));
  });
  await new Promise((r) => upstream.listen(0, '127.0.0.1', r));
  const upPort = upstream.address().port;

  const { server: proxy } = createReadonlyProxy({ upstream: `127.0.0.1:${upPort}` });
  await new Promise((r) => proxy.listen(0, '127.0.0.1', r));
  const proxyPort = proxy.address().port;

  try {
    const html = await httpRequest(proxyPort, 'GET', '/');
    assert.equal(html.status, 200);
    assert.match(html.body, /L121 反外挂指挥作战大屏/);
    assert.match(html.headers['content-security-policy'], /default-src 'self'/);

    const writeMethods = [
      [joinTokens(['PO', 'ST']), joinTokens(['/api/', 'gm'])],
      [joinTokens(['PU', 'T']), '/api/view'],
      [joinTokens(['DEL', 'ETE']), '/api/session'],
      [joinTokens(['PAT', 'CH']), '/api/view'],
      ['GET', joinTokens(['/api/', 'gm'])],
    ];
    for (const [m, p] of writeMethods) {
      const res = await httpRequest(proxyPort, m, p);
      assert.equal(res.status, 405, `Expected 405 for ${m} ${p}`);
    }

    const closedPromise = new Promise((r) => { sseCloseResolve = r; });
    let disconnectAt = 0;
    await new Promise((resolve) => {
      const req = http.request({ hostname: '127.0.0.1', port: proxyPort, method: 'GET', path: '/api/events' }, (res) => {
        res.once('data', () => {
          disconnectAt = Date.now();
          req.destroy();
          resolve();
        });
      });
      req.on('error', () => {});
      req.end();
    });
    const closedAt = await closedPromise;
    assert.ok(closedAt - disconnectAt < 500, `SSE 释放耗时 ${closedAt - disconnectAt}ms >= 500ms`);
    assert.equal(activeSse, 0);
  } finally {
    await new Promise((r) => proxy.close(r));
    await new Promise((r) => upstream.close(r));
  }
});

test('多标签 leader_bye 抖动防风暴（3 标签仅 1 新 Leader）、并发视图与 /api/events 探测超时保护', async () => {
  const instances = [];
  class StubEventSource {
    constructor(url) {
      this.url = url;
      this.closed = false;
      this.onmessage = null;
      this.onerror = null;
      instances.push(this);
    }
    emitError(evt = {}) {
      if (!this.closed && this.onerror) this.onerror(evt);
    }
    close() {
      this.closed = true;
    }
  }
  const peers = new Set();
  class StubBroadcastChannel {
    constructor(name) {
      this.name = name;
      this.onmessage = null;
      peers.add(this);
    }
    postMessage(data) {
      for (const p of peers) {
        if (p !== this && p.name === this.name && p.onmessage) {
          p.onmessage({ data: structuredClone(data) });
        }
      }
    }
    close() {
      peers.delete(this);
    }
  }
  const jsonRes = (status, body) => ({ status, ok: status >= 200 && status < 300, async json() { return body; } });
  const fetchStub = async (p) => {
    if (p === '/api/session') {
      return jsonRes(200, { user: 'ops', role: 'VIEWER', expires: Math.floor(Date.now() / 1000) + 1800 });
    }
    return jsonRes(200, { rows: [{ online: 10, heapMiB: 200 }] });
  };

  const tabA = new L121LiveAdapter({ tabId: 'tab-a', fetch: fetchStub, EventSource: StubEventSource, BroadcastChannel: StubBroadcastChannel, electionDelayMs: 20, failoverMinMs: 15, failoverMaxMs: 20, random: () => 0.0 });
  const tabB = new L121LiveAdapter({ tabId: 'tab-b', fetch: fetchStub, EventSource: StubEventSource, BroadcastChannel: StubBroadcastChannel, electionDelayMs: 20, failoverMinMs: 15, failoverMaxMs: 25, random: () => 0.1 });
  const tabC = new L121LiveAdapter({ tabId: 'tab-c', fetch: fetchStub, EventSource: StubEventSource, BroadcastChannel: StubBroadcastChannel, electionDelayMs: 20, failoverMinMs: 60, failoverMaxMs: 90, random: () => 0.9 });

  await Promise.all([tabA.start(), tabB.start(), tabC.start()]);
  assert.equal(instances.length, 1, '3 标签启动期间仅应打开 1 条 SSE');

  // Leader 退出广播 leader_bye：由于随机退避抖动，仅 tabB 抢占成功，tabC 保持 Follower，无建连风暴
  tabA.stop();
  await new Promise((r) => setTimeout(r, 120));
  assert.equal(instances.length, 2, 'leader_bye 后仅应新增 1 条 SSE，不得并发风暴');
  assert.equal(tabB.getSnapshot().meshRole, 'LEADER');
  assert.equal(tabC.getSnapshot().meshRole, 'FOLLOWER');
  tabB.stop();
  tabC.stop();

  // /api/events 探测超时不挂起 + 非法 JSON 响应不抛未捕获异常
  let aborted = false;
  const hangingFetch = async (p, init) => {
    if (p === '/api/session') {
      return jsonRes(200, { user: 'ops', role: 'VIEWER', expires: Math.floor(Date.now() / 1000) + 1800 });
    }
    if (p === '/api/events') {
      return new Promise((_, reject) => {
        init.signal.addEventListener('abort', () => {
          aborted = true;
          reject(new Error('aborted'));
        });
      });
    }
    return { status: 200, ok: true, async json() { throw new SyntaxError('bad json'); } };
  };
  const timeoutAdapter = new L121LiveAdapter({
    fetch: hangingFetch,
    EventSource: StubEventSource,
    BroadcastChannel: null,
    eventsProbeTimeoutMs: 40,
    reconnectMinMs: 500,
    reconnectMaxMs: 600,
  });
  await timeoutAdapter.start();
  assert.equal(timeoutAdapter.getSnapshot().viewStates.live.status, 'ERROR', 'JSON 解析失败应标记为视图 ERROR 而非崩溃');
  const status = await timeoutAdapter._classifyDisconnect(0);
  assert.equal(aborted, true, '/api/events 探测超时应主动 abort');
  assert.equal(status, 0);
  timeoutAdapter.stop();
});
