// 【职责】提供离线演示高保真模拟数据流（确定性种子回放）与本地 JSON 取证包加载器。
// 【上下游】被 warroom.js 在 mock 模式或导入取证包时调用；输出与真实后端对齐的四视口结构。
// 【线程/不变量】无任何网络请求；支持暂停/继续/倍速与确定性重置；模拟指标清晰标明演示口径。
// 【修改验证入口】运行 node admin-console/warroom/test_warroom.mjs 验证模拟数据结构与门禁。

import {
  FAIRPLAY_LATENCY_NA_LABEL,
  normalizeFairPlayRows,
  normalizeTuningRows,
} from './l121_live_adapter.js';
import {
  CONTRACT_FAMILIES,
  normalizeForensicsPayload,
} from '../l121_forensics_normalizer.js';

const STAGES = [
  '城镇·科尔迪斯广场',
  '城镇·风车港交易区',
  '副本·暗影裂隙(英雄)',
  '副本·冰霜要塞(深渊)',
  '团本·以太圣殿(P18)',
  '竞技场·黑铁角斗场',
];

const CATEGORIES = [
  { name: 'SPEED', family: 'MOVEMENT', baseObs: 19.4, allow: 11.0, score: 68 },
  { name: 'DISCONTINUITY', family: 'MOVEMENT', baseObs: 42.0, allow: 8.5, score: 92 },
  { name: 'FLIGHT', family: 'MOVEMENT', baseObs: 6.8, allow: 2.2, score: 88 },
  { name: 'GEOMETRY', family: 'MOVEMENT', baseObs: 3.4, allow: 0.5, score: 54 },
  { name: 'CLOCK', family: 'MOVEMENT', baseObs: 1.48, allow: 1.08, score: 42 },
  { name: 'DAMAGE', family: 'COMBAT', baseObs: 482000, allow: 165000, score: 108 },
  { name: 'COOLDOWN', family: 'COMBAT', baseObs: 0.35, allow: 3.5, score: 74 },
  { name: 'RANGE', family: 'COMBAT', baseObs: 18.6, allow: 6.5, score: 62 },
  { name: 'HP', family: 'COMBAT', baseObs: 1.0, allow: 0.42, score: 86 },
  { name: 'RESOURCE', family: 'COMBAT', baseObs: 980, allow: 320, score: 47 },
  { name: 'DUPLICATE_OID', family: 'ECONOMY', baseObs: 4, allow: 1, score: 115 },
  { name: 'CURRENCY', family: 'ECONOMY', baseObs: 9500000, allow: 1200000, score: 104 },
  { name: 'PHASE', family: 'ECONOMY', baseObs: 3, allow: 1, score: 38 },
  { name: 'SEQUENCE', family: 'ECONOMY', baseObs: 17, allow: 4, score: 51 },
  { name: 'RATE', family: 'ECONOMY', baseObs: 96, allow: 24, score: 65 },
];

const OWNERS = [100401, 100402, 100408, 100415, 100422, 100431, 100449, 100462, 100488, 100512];

function createPrng(seed) {
  let state = seed >>> 0;
  return () => {
    state = (state + 0x6d2b79f5) >>> 0;
    let t = Math.imul(state ^ (state >>> 15), 1 | state);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

function pseudoHash(seedText) {
  let h1 = 0xdeadbeef ^ seedText.length;
  let h2 = 0x41c6ce57 ^ seedText.length;
  for (let i = 0; i < seedText.length; i += 1) {
    const ch = seedText.charCodeAt(i);
    h1 = Math.imul(h1 ^ ch, 2654435761);
    h2 = Math.imul(h2 ^ ch, 1597334677);
  }
  const part = (n) => ((n >>> 0).toString(16).padStart(8, '0'));
  return (part(h1) + part(h2) + part(h1 ^ h2) + part(h1 + h2)).repeat(2);
}

function gradeFromScore(score) {
  if (score >= 100) {
    return 'AUTO_SUSPEND';
  }
  if (score >= 85) {
    return 'QUARANTINE';
  }
  if (score >= 60) {
    return 'CORRECT';
  }
  if (score >= 30) {
    return 'OBSERVE';
  }
  return 'PASS';
}

function buildInitialTopology() {
  const nodes = [
    { id: '100401', label: 'A-100401 归集主号', role: 'HUB', taint: 0.94, gold: 48200000 },
    { id: '100402', label: 'A-100402 工作室脚本', role: 'BOT', taint: 0.87, gold: 12400000 },
    { id: '100408', label: 'A-100408 拍卖抬价号', role: 'MULE', taint: 0.78, gold: 9800000 },
    { id: '100415', label: 'A-100415 闭环中转A', role: 'MULE', taint: 0.82, gold: 15100000 },
    { id: '100422', label: 'A-100422 闭环中转B', role: 'MULE', taint: 0.79, gold: 14700000 },
    { id: '100431', label: 'A-100431 脚本产金1', role: 'BOT', taint: 0.71, gold: 6400000 },
    { id: '100449', label: 'A-100449 脚本产金2', role: 'BOT', taint: 0.65, gold: 5200000 },
    { id: '100462', label: 'A-100462 外围买家', role: 'BUYER', taint: 0.42, gold: 3100000 },
    { id: '100488', label: 'A-100488 异常高频号', role: 'BOT', taint: 0.58, gold: 4300000 },
    { id: '100512', label: 'A-100512 正常观察号', role: 'NORMAL', taint: 0.24, gold: 1200000 },
  ];
  const edges = [
    { source: '100402', target: '100401', type: 'STAR_AGGREGATION', amount: 11200000 },
    { source: '100431', target: '100401', type: 'STAR_AGGREGATION', amount: 6100000 },
    { source: '100449', target: '100401', type: 'STAR_AGGREGATION', amount: 4900000 },
    { source: '100488', target: '100401', type: 'STAR_AGGREGATION', amount: 3900000 },
    { source: '100401', target: '100415', type: 'CYCLE_LAUNDERING', amount: 14500000 },
    { source: '100415', target: '100422', type: 'CYCLE_LAUNDERING', amount: 14200000 },
    { source: '100422', target: '100401', type: 'CYCLE_LAUNDERING', amount: 13900000 },
    { source: '100408', target: '100462', type: 'INFLATED_AUCTION', amount: 8800000 },
    { source: '100422', target: '100408', type: 'INFLATED_AUCTION', amount: 9100000 },
    { source: '100462', target: '100512', type: 'INFLATED_AUCTION', amount: 950000 },
  ];
  return { nodes, edges };
}

export class MockFeedController {
  constructor(options = {}) {
    this.seed = options.seed || 20261230;
    this.onUpdate = options.onUpdate || (() => {});
    this.speed = 1;
    this.paused = false;
    this.timerId = null;
    this.reset(this.seed);
  }

  reset(seed = this.seed) {
    this.seed = seed;
    this.rand = createPrng(seed);
    this.tick = 0;
    this.seq = 0;
    this.prevDigest = '0'.repeat(64);
    this.alerts = [];
    this.topology = buildInitialTopology();
    this.tuning = normalizeTuningRows([
      { key: 'observe', default: 30 },
      { key: 'correct', default: 60 },
      { key: 'quarantine', default: 85 },
      { key: 'suspend', default: 100 },
      { key: 'enforce', default: 1 },
    ]);
    this.bans = [
      { id: 901, target_type: 'ACCOUNT', target_value: '100401', reason: 'DUPLICATE_OID + 黑金归集', active: 1 },
      { id: 902, target_type: 'CHARACTER', target_value: '100402', reason: 'DISCONTINUITY 瞬移越界', active: 1 },
      { id: 903, target_type: 'ACCOUNT', target_value: '100415', reason: 'CURRENCY 闭环洗金关联', active: 1 },
      { id: 904, target_type: 'IP', target_value: '10.24.88.19', reason: 'RATE 批量协议洪泛', active: 0 },
    ];
    for (let i = 0; i < 18; i += 1) {
      this.pushSyntheticAlert();
    }
  }

  pushSyntheticAlert() {
    this.seq += 1;
    const cat = CATEGORIES[Math.floor(this.rand() * CATEGORIES.length)];
    const owner = OWNERS[Math.floor(this.rand() * OWNERS.length)];
    const jitter = 0.8 + this.rand() * 0.55;
    const score = Number(Math.min(130, Math.max(18, cat.score * jitter)).toFixed(1));
    const observed = Number((cat.baseObs * jitter).toFixed(2));
    const verdict = gradeFromScore(score);
    const at = Math.floor(Date.now() / 1000) - Math.max(0, 18 - this.seq) * 4;
    const previous = this.prevDigest;
    const digest = pseudoHash(`${this.seq}|${at}|${owner}|${cat.name}|${score}|${previous}`);
    this.prevDigest = digest;

    const alert = {
      id: this.seq,
      at,
      owner,
      category: cat.name,
      family: cat.family,
      observed,
      allowance: cat.allow,
      hard: score >= 100,
      score,
      verdict,
      previous,
      digest,
      chainContinuity: 'FULL_MEMORY_RING',
      sourceShape: 'mock-ring',
    };
    this.alerts.unshift(alert);
    if (this.alerts.length > 200) {
      this.alerts.length = 200;
    }
    return alert;
  }

  buildWorldSample() {
    const rows = [];
    let cid = 20001;
    for (const stage of STAGES) {
      const count = 8 + Math.floor(this.rand() * 14);
      for (let i = 0; i < count; i += 1) {
        rows.push({ id: cid++, stage, frames: 300 + Math.floor(this.rand() * 1200) });
      }
    }
    return rows;
  }

  snapshot() {
    const world = this.buildWorldSample();
    const online = world.length + 120;
    return {
      mode: 'mock',
      session: { user: 'offline-demo', role: 'READONLY_DEMO', mode: 'mock' },
      live: {
        online,
        connections: online + 24 + Math.floor(this.rand() * 15),
        heapMiB: 412 + Math.floor(this.rand() * 64),
        rssMiB: 790 + Math.floor(this.rand() * 48),
        queue: Math.floor(this.rand() * 9),
        commits: 48200 + this.tick * 37,
        errors: 0,
        rxPerSec: 184000 + Math.floor(this.rand() * 65000),
        txPerSec: 312000 + Math.floor(this.rand() * 95000),
        framesPerSec: 1420 + Math.floor(this.rand() * 420),
        uptime: 14820 + this.tick * 2,
      },
      world,
      worldCapped: false,
      fairplay: this.alerts.slice(),
      fairplayDenied: false,
      bans: this.bans.slice(),
      tuning: { ...this.tuning },
      telemetry: {
        source: 'mock_jvm_sample',
        gcPauseP99Ms: Number((3.4 + this.rand() * 2.1).toFixed(2)),
        gcPauseLabel: `${(3.4 + this.rand() * 2.1).toFixed(2)} ms (模拟 JVM GC P99)`,
        gcSamples: 128 + this.tick,
        heapUsedMiB: 420,
        heapCommittedMiB: 640,
        fairplayLatencyP50Ms: null,
        fairplayLatencyP99Ms: null,
        fairplayLatencyNote: FAIRPLAY_LATENCY_NA_LABEL,
      },
      topology: this.topology,
      restrictedViews: [],
    };
  }

  step() {
    this.tick += 1;
    this.pushSyntheticAlert();
    this.onUpdate(this.snapshot());
  }

  start() {
    this.stop();
    this.onUpdate(this.snapshot());
    this.scheduleNext();
  }

  scheduleNext() {
    if (this.paused) {
      return;
    }
    const interval = Math.max(350, Math.round(1600 / this.speed));
    this.timerId = setTimeout(() => {
      this.step();
      this.scheduleNext();
    }, interval);
  }

  setPaused(nextPaused) {
    this.paused = Boolean(nextPaused);
    if (this.timerId !== null) {
      clearTimeout(this.timerId);
      this.timerId = null;
    }
    if (!this.paused) {
      this.scheduleNext();
    }
  }

  setSpeed(mult) {
    this.speed = Math.max(1, Math.min(4, Number(mult) || 1));
    if (!this.paused) {
      this.setPaused(false);
    }
  }

  stop() {
    if (this.timerId !== null) {
      clearTimeout(this.timerId);
      this.timerId = null;
    }
  }
}

function mapPolicyToTuning(policySnapshot) {
  const base = normalizeTuningRows([]);
  if (!policySnapshot || typeof policySnapshot !== 'object') {
    return base;
  }
  return {
    observe: Number(policySnapshot.watch ?? policySnapshot.observe ?? base.observe),
    correct: Number(policySnapshot.correct ?? base.correct),
    quarantine: Number(policySnapshot.quarantine ?? base.quarantine),
    suspend: Number(policySnapshot.suspend ?? base.suspend),
    enforce: Number(policySnapshot.enforce ?? base.enforce),
  };
}

function mapNormalizedTopology(normalized) {
  const edges = normalized.fundTopologyEdges.map(e => ({
    source: String(e.source || e.src || e.sourceAccountId || ''),
    target: String(e.target || e.dst || e.targetAccountId || ''),
    type: e.type || 'STAR_AGGREGATION',
    amount: Number(e.amount || 0),
  })).filter(e => e.source && e.target);
  const nodeMap = new Map();
  for (const n of normalized.fundTopologyNodes) {
    const id = String(n.id || n.accountId || '');
    if (id) {
      nodeMap.set(id, {
        id,
        label: n.label || id,
        role: n.role || 'ACCOUNT',
        taint: Number(n.taint ?? n.taintRatio ?? 0),
        gold: Number(n.gold ?? 0),
      });
    }
  }
  for (const edge of edges) {
    for (const id of [edge.source, edge.target]) {
      if (!nodeMap.has(id)) {
        nodeMap.set(id, { id, label: id, role: 'ACCOUNT', taint: 0.5, gold: edge.amount });
      }
    }
  }
  return { nodes: Array.from(nodeMap.values()), edges };
}

function mapRiskLevelToVerdict(riskLevel) {
  if (riskLevel === 'CRITICAL') {
    return 'AUTO_SUSPEND';
  }
  if (riskLevel === 'HIGH') {
    return 'QUARANTINE';
  }
  return 'OBSERVE';
}

function projectFairplayRows(normalized) {
  if (normalized.signals.length > 0) {
    return normalizeFairPlayRows(normalized.signals);
  }
  if (normalized.contractFamily === CONTRACT_FAMILIES.L116_RISK_REPORT_V1 && normalized.accounts.length > 0) {
    return normalized.accounts.map((acc, idx) => ({
      id: idx + 1,
      at: Math.trunc((normalized.exportedAtMs || 0) / 1000),
      owner: acc.accountId,
      category: (acc.matchedOperators && acc.matchedOperators[0]) || 'RMT_RISK',
      family: 'ECONOMY',
      observed: acc.taintedGold,
      allowance: acc.totalGold,
      hard: acc.riskLevel === 'CRITICAL' || acc.riskLevel === 'HIGH',
      score: acc.riskScore,
      verdict: mapRiskLevelToVerdict(acc.riskLevel),
      previous: null,
      digest: null,
      detail: null,
      chainContinuity: 'PARTIAL_DB_FALLBACK',
      sourceShape: 'l116.risk-report.v1',
    }));
  }
  return [];
}

export function parseForensicsBundle(rawText) {
  const normalized = normalizeForensicsPayload(rawText);
  const fairplayRows = projectFairplayRows(normalized);
  const topology = mapNormalizedTopology(normalized);
  return {
    mode: 'mock',
    contractFamily: normalized.contractFamily,
    sourceSchemaVersion: normalized.sourceSchemaVersion,
    contractLabel: normalized.contractLabel,
    chainVerifiable: normalized.chainVerifiable,
    warnings: normalized.warnings,
    accounts: normalized.accounts,
    forensicsModules: normalized.forensicsModules,
    live: null,
    world: [],
    worldCapped: false,
    fairplay: fairplayRows,
    fairplayDenied: false,
    bans: normalized.bans,
    tuning: mapPolicyToTuning(normalized.policySnapshot),
    topology,
    telemetry: {
      source: 'offline_forensics_bundle',
      gcPauseP99Ms: null,
      gcPauseLabel: 'unavailable (离线取证包)',
      gcSamples: 0,
      heapUsedMiB: null,
      heapCommittedMiB: null,
      fairplayLatencyP50Ms: null,
      fairplayLatencyP99Ms: null,
      fairplayLatencyNote: FAIRPLAY_LATENCY_NA_LABEL,
    },
  };
}
