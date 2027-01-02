// 【职责】提供离线演示高保真模拟数据流（确定性种子回放）与本地 JSON 取证包加载器。
// 【上下游】被 warroom.js 在 mock 模式或导入取证包时调用；输出与真实后端对齐的四视口结构。
// 【线程/不变量】无任何网络请求；支持暂停/继续/倍速与确定性重置；模拟指标清晰标明演示口径。
// 【修改验证入口】运行 node admin-console/warroom/test_warroom.mjs 验证模拟数据结构与门禁。

import {
  FAIRPLAY_LATENCY_NA_LABEL,
  normalizeFairPlayRows,
  normalizeTuningRows,
  serializeSessionObservationJavaJson,
} from './l121_live_adapter.js';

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

const SHA256_K = new Uint32Array([
  0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
  0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
  0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
  0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
  0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
  0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
  0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
  0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
]);

function rotr32(x, n) {
  return (x >>> n) | (x << (32 - n));
}

function compressSha256Block(view, offset, state, w) {
  for (let i = 0; i < 16; i += 1) {
    w[i] = view.getUint32(offset + i * 4, false);
  }
  for (let i = 16; i < 64; i += 1) {
    const s0 = rotr32(w[i - 15], 7) ^ rotr32(w[i - 15], 18) ^ (w[i - 15] >>> 3);
    const s1 = rotr32(w[i - 2], 17) ^ rotr32(w[i - 2], 19) ^ (w[i - 2] >>> 10);
    w[i] = (w[i - 16] + s0 + w[i - 7] + s1) >>> 0;
  }
  let [a, b, c, d, e, f, g, h] = state;
  for (let i = 0; i < 64; i += 1) {
    const s1 = rotr32(e, 6) ^ rotr32(e, 11) ^ rotr32(e, 25);
    const ch = (e & f) ^ (~e & g);
    const t1 = (h + s1 + ch + SHA256_K[i] + w[i]) >>> 0;
    const s0 = rotr32(a, 2) ^ rotr32(a, 13) ^ rotr32(a, 22);
    const maj = (a & b) ^ (a & c) ^ (b & c);
    const t2 = (s0 + maj) >>> 0;
    h = g;
    g = f;
    f = e;
    e = (d + t1) >>> 0;
    d = c;
    c = b;
    b = a;
    a = (t1 + t2) >>> 0;
  }
  state[0] = (state[0] + a) >>> 0;
  state[1] = (state[1] + b) >>> 0;
  state[2] = (state[2] + c) >>> 0;
  state[3] = (state[3] + d) >>> 0;
  state[4] = (state[4] + e) >>> 0;
  state[5] = (state[5] + f) >>> 0;
  state[6] = (state[6] + g) >>> 0;
  state[7] = (state[7] + h) >>> 0;
}

function sha256SyncHex(text) {
  const bytes = new TextEncoder().encode(text);
  const bitLen = bytes.length * 8;
  const paddedLen = Math.ceil((bytes.length + 9) / 64) * 64;
  const padded = new Uint8Array(paddedLen);
  padded.set(bytes);
  padded[bytes.length] = 0x80;
  const view = new DataView(padded.buffer);
  view.setUint32(paddedLen - 8, Math.floor(bitLen / 0x100000000), false);
  view.setUint32(paddedLen - 4, bitLen >>> 0, false);

  const state = new Uint32Array([
    0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a,
    0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19,
  ]);
  const w = new Uint32Array(64);
  for (let offset = 0; offset < paddedLen; offset += 64) {
    compressSha256Block(view, offset, state, w);
  }
  let hex = '';
  for (let i = 0; i < 8; i += 1) {
    hex += state[i].toString(16).padStart(8, '0');
  }
  return hex;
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
    const canonical = serializeSessionObservationJavaJson({
      id: this.seq,
      at,
      owner,
      category: cat.name,
      observed,
      allowance: cat.allow,
      verdict,
      score,
      previous,
    });
    const digest = sha256SyncHex(canonical);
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

export function parseForensicsBundle(rawText) {
  const parsed = JSON.parse(rawText);
  let rawFairplay = [];
  if (Array.isArray(parsed.fairplay)) {
    rawFairplay = parsed.fairplay;
  } else if (Array.isArray(parsed.rows)) {
    rawFairplay = parsed.rows;
  }
  const fairplayRows = normalizeFairPlayRows(rawFairplay);
  return {
    mode: 'mock',
    live: parsed.live || null,
    world: Array.isArray(parsed.world) ? parsed.world : [],
    worldCapped: Array.isArray(parsed.world) && parsed.world.length >= 200,
    fairplay: fairplayRows,
    fairplayDenied: false,
    bans: Array.isArray(parsed.bans) ? parsed.bans : [],
    tuning: Array.isArray(parsed.tuning) ? normalizeTuningRows(parsed.tuning) : normalizeTuningRows([]),
    topology: parsed.topology || buildInitialTopology(),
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
