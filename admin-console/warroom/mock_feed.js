// 【职责】生成确定性 2,000 节点 / 5,000 边黑金拓扑基准数据集、真值标注与在线模拟回放控制器。
// 【上下游】被 warroom.js 与 test_warroom.mjs 调用；使用 l121_evidence_verifier.js 生成合法 SHA-256 证据链。
// 【线程/不变量】零网络请求；背景边保持有界入度 DAG 确保三类模式真值精确无歧义；支持暂停/倍速/重置。
// 【修改验证入口】运行 node --test admin-console/warroom/test_warroom.mjs 验证 2K/5K 真值与回放。

import {
  GENESIS_HASH,
  javaDouble,
  serializeAdminSupportJson,
  sha256Hex,
} from './l121_evidence_verifier.js';
import { CONTRACT_VERSION } from './l121_forensics_contract.js';

const STAGES = [
  '城镇·科尔迪斯广场',
  '城镇·风车港交易区',
  '副本·暗影裂隙(英雄)',
  '副本·冰霜要塞(深渊)',
  '团本·以太圣殿(P18)',
  '竞技场·黑铁角斗场',
];

const ALERT_TEMPLATES = [
  { category: 'SPEED', observed: 19.4, allowance: 11.0, score: 68.0, latency: 1.8 },
  { category: 'DISCONTINUITY', observed: 42.0, allowance: 8.5, score: 92.0, latency: 2.9 },
  { category: 'FLIGHT', observed: 6.8, allowance: 2.2, score: 88.0, latency: 3.4 },
  { category: 'DAMAGE', observed: 482000, allowance: 165000, score: 108.0, latency: 4.5 },
  { category: 'COOLDOWN', observed: 0.35, allowance: 3.5, score: 74.0, latency: 2.2 },
  { category: 'CURRENCY', observed: 9500000, allowance: 1200000, score: 104.0, latency: 5.1 },
  { category: 'DUPLICATE_OID', observed: 4, allowance: 1, score: 115.0, latency: 6.3 },
  { category: 'RATE', observed: 96, allowance: 24, score: 45.0, latency: 1.5 },
];

function createRng(seed) {
  let state = seed >>> 0;
  return function nextRandom() {
    state = (state + 0x6d2b79f5) >>> 0;
    let t = Math.imul(state ^ (state >>> 15), 1 | state);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

function accountIdOf(index) {
  return String(100001 + index);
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

async function signEvidenceRow(spec, prevHash) {
  const detail = serializeAdminSupportJson([
    javaDouble(spec.observed),
    javaDouble(spec.allowance),
    Boolean(spec.hard),
  ]);
  const payload = serializeAdminSupportJson([
    spec.at,
    spec.owner,
    spec.category,
    javaDouble(spec.score),
    spec.verdict,
    detail,
    prevHash,
  ]);
  const digest = await sha256Hex(payload);
  return {
    id: spec.id,
    at: spec.at,
    owner: spec.owner,
    category: spec.category,
    score: spec.score,
    verdict: spec.verdict,
    detail,
    previous: prevHash,
    digest,
    detectLatencyMs: spec.detectLatencyMs,
  };
}

function buildStarClusters(edges, edgeSet, baseTs, nextId) {
  const starHubIndices = [0, 1];
  const starConfigs = [
    { hubIdx: 0, muleStart: 2, muleCount: 20, amount: 420000 },
    { hubIdx: 1, muleStart: 22, muleCount: 18, amount: 360000 },
  ];
  const starEdgeIds = [];
  for (const cfg of starConfigs) {
    const dst = accountIdOf(cfg.hubIdx);
    for (let k = 0; k < cfg.muleCount; k += 1) {
      const src = accountIdOf(cfg.muleStart + k);
      const dealId = nextId();
      const edgeId = `deal_${dealId}`;
      edgeSet.add(`${src}->${dst}`);
      starEdgeIds.push(edgeId);
      edges.push({
        edgeId,
        dealId,
        src,
        dst,
        sellerId: dst,
        buyerId: src,
        amount: cfg.amount + k * 5000,
        unitPrice: cfg.amount + k * 5000,
        quantity: 1,
        channel: 'MAIL',
        itemId: 'GOLD_BAR_100K',
        refId: dealId,
        settledAt: baseTs + dealId * 1000,
        deviationRatio: 1.0,
        abnormalPrice: false,
        taintScore: 0.91,
      });
    }
  }
  return { starHubs: starHubIndices.map(accountIdOf), starEdgeIds };
}

function buildLaunderingCycles(edges, edgeSet, baseTs, nextId) {
  const ringDefs = [
    [40, 41, 42],
    [43, 44, 45, 46],
    [47, 48, 49, 50, 51],
  ];
  const cycleEdgeIds = [];
  const cycleNodes = new Set();
  for (const ring of ringDefs) {
    for (let i = 0; i < ring.length; i += 1) {
      const src = accountIdOf(ring[i]);
      const dst = accountIdOf(ring[(i + 1) % ring.length]);
      cycleNodes.add(src);
      const dealId = nextId();
      const edgeId = `deal_${dealId}`;
      edgeSet.add(`${src}->${dst}`);
      cycleEdgeIds.push(edgeId);
      edges.push({
        edgeId,
        dealId,
        src,
        dst,
        sellerId: dst,
        buyerId: src,
        amount: 280000 + i * 12000,
        unitPrice: 280000 + i * 12000,
        quantity: 1,
        channel: 'DIRECT_TRADE',
        itemId: 'AETHER_SHARD_PACK',
        refId: dealId,
        settledAt: baseTs + dealId * 1000,
        deviationRatio: 1.2,
        abnormalPrice: false,
        taintScore: 0.86,
      });
    }
  }
  return { cycleNodes: [...cycleNodes], cycleEdgeIds };
}

function buildOverpricedAuctions(edges, auditEvents, edgeSet, baseTs, nextId) {
  const auctionEdgeIds = [];
  for (let i = 0; i < 24; i += 1) {
    const src = accountIdOf(52 + i * 2);
    const dst = accountIdOf(53 + i * 2);
    const dealId = nextId();
    const edgeId = `deal_${dealId}`;
    const refPrice = 10000;
    const ratio = Number((5.8 + (i % 7) * 1.15).toFixed(2));
    const unitPrice = Math.round(refPrice * ratio);
    edgeSet.add(`${src}->${dst}`);
    auctionEdgeIds.push(edgeId);
    edges.push({
      edgeId,
      dealId,
      src,
      dst,
      sellerId: dst,
      buyerId: src,
      amount: unitPrice,
      unitPrice,
      quantity: 1,
      channel: 'AUCTION',
      itemId: `LOW_TIER_RING_${(i % 5) + 1}`,
      refId: dealId,
      settledAt: baseTs + dealId * 1000,
      deviationRatio: ratio,
      abnormalPrice: true,
      taintScore: 0.94,
    });
    auditEvents.push({
      auditId: i + 1,
      eventType: 'ABNORMAL_PRICE',
      channel: 'AUCTION',
      refId: dealId,
      sellerId: dst,
      buyerId: src,
      itemId: `LOW_TIER_RING_${(i % 5) + 1}`,
      unitPrice,
      referencePrice: refPrice,
      deviationRatio: ratio,
      blocked: i % 4 === 0,
      detail: `ratio=${ratio}x exceeds 5.0x threshold`,
      createdAt: baseTs + dealId * 1000,
    });
  }
  return { auctionEdgeIds };
}

function buildBackgroundDagEdges(edges, edgeSet, nodeCount, targetEdges, rng, baseTs, nextId) {
  const reservedEnd = 100;
  const inDegree = new Uint16Array(nodeCount);
  const maxBgInDegree = 7;

  for (let dstIdx = reservedEnd + 1; dstIdx < nodeCount && edges.length < targetEdges; dstIdx += 1) {
    const span = Math.min(dstIdx - reservedEnd, 24);
    const srcIdx = dstIdx === reservedEnd + 1 ? reservedEnd : dstIdx - 1 - Math.floor(rng() * span);
    const src = accountIdOf(srcIdx);
    const dst = accountIdOf(dstIdx);
    const key = `${src}->${dst}`;
    if (edgeSet.has(key) || inDegree[dstIdx] >= maxBgInDegree) {
      continue;
    }
    edgeSet.add(key);
    inDegree[dstIdx] += 1;
    const dealId = nextId();
    const amount = 5000 + Math.floor(rng() * 45000);
    edges.push({
      edgeId: `deal_${dealId}`,
      dealId,
      src,
      dst,
      sellerId: dst,
      buyerId: src,
      amount,
      unitPrice: amount,
      quantity: 1,
      channel: rng() < 0.72 ? 'TRADE' : 'MAIL',
      itemId: `MAT_${1 + Math.floor(rng() * 40)}`,
      refId: dealId,
      settledAt: baseTs + dealId * 500,
      deviationRatio: Number((0.8 + rng() * 0.9).toFixed(2)),
      abnormalPrice: false,
      taintScore: Number((0.05 + rng() * 0.35).toFixed(3)),
    });
  }

  let guard = 0;
  while (edges.length < targetEdges && guard < targetEdges * 10) {
    guard += 1;
    const a = reservedEnd + Math.floor(rng() * (nodeCount - reservedEnd - 1));
    const jump = 1 + Math.floor(rng() * Math.min(48, nodeCount - 1 - a));
    const b = a + jump;
    if (inDegree[b] >= maxBgInDegree) {
      continue;
    }
    const src = accountIdOf(a);
    const dst = accountIdOf(b);
    const key = `${src}->${dst}`;
    if (edgeSet.has(key)) {
      continue;
    }
    edgeSet.add(key);
    inDegree[b] += 1;
    const dealId = nextId();
    const amount = 3000 + Math.floor(rng() * 55000);
    edges.push({
      edgeId: `deal_${dealId}`,
      dealId,
      src,
      dst,
      sellerId: dst,
      buyerId: src,
      amount,
      unitPrice: amount,
      quantity: 1,
      channel: rng() < 0.65 ? 'TRADE' : 'AUCTION',
      itemId: `MAT_${1 + Math.floor(rng() * 60)}`,
      refId: dealId,
      settledAt: baseTs + dealId * 500,
      deviationRatio: Number((0.85 + rng() * 1.1).toFixed(2)),
      abnormalPrice: false,
      taintScore: Number((0.04 + rng() * 0.4).toFixed(3)),
    });
  }
}

async function buildSignedEvidenceAndBans(baseTs, starHubs, cycleNodes) {
  const targets = [
    { owner: Number(starHubs[0]), category: 'CURRENCY', observed: 9500000, allowance: 1200000, score: 102.5, verdict: 'AUTO_SUSPEND', hard: true, detectLatencyMs: 2.4 },
    { owner: Number(starHubs[1]), category: 'DUPLICATE_OID', observed: 4, allowance: 1, score: 88.0, verdict: 'QUARANTINE', hard: false, detectLatencyMs: 3.1 },
    { owner: Number(cycleNodes[0]), category: 'SPEED', observed: 22.5, allowance: 11.0, score: 78.25, verdict: 'CORRECT', hard: false, detectLatencyMs: 1.9 },
    { owner: Number(accountIdOf(53)), category: 'DAMAGE', observed: 420000, allowance: 165000, score: 104.5, verdict: 'AUTO_SUSPEND', hard: true, detectLatencyMs: 4.8 },
    { owner: Number(accountIdOf(41)), category: 'FLIGHT', observed: 6.4, allowance: 2.2, score: 38.0, verdict: 'OBSERVE', hard: false, detectLatencyMs: 1.4 },
    { owner: Number(accountIdOf(42)), category: 'RATE', observed: 30, allowance: 24, score: 22.0, verdict: 'PASS', hard: false, detectLatencyMs: 1.1 },
  ];
  const evidenceChain = [];
  let prev = GENESIS_HASH;
  for (let i = 0; i < targets.length; i += 1) {
    const t = targets[i];
    const row = await signEvidenceRow({ id: i + 1, at: baseTs + (i + 1) * 60000, ...t }, prev);
    prev = row.digest;
    evidenceChain.push(row);
  }
  const bans = [
    {
      id: 1,
      createdAt: baseTs + 120000,
      expiresAt: 0,
      target_type: 'ACCOUNT',
      target_value: starHubs[0],
      targetType: 'ACCOUNT',
      targetValue: starHubs[0],
      reason: '星型黑金归集主号自动封停',
      actor: 'FairPlayEngine',
      active: true,
      unbannedAt: null,
      unbannedBy: null,
    },
    {
      id: 2,
      createdAt: baseTs + 180000,
      expiresAt: baseTs + 86400000 * 7,
      target_type: 'ACCOUNT',
      target_value: accountIdOf(53),
      targetType: 'ACCOUNT',
      targetValue: accountIdOf(53),
      reason: '异常高溢价拍卖转移嫌疑隔离',
      actor: 'RiskAnalyst',
      active: true,
      unbannedAt: null,
      unbannedBy: null,
    },
    {
      id: 3,
      createdAt: baseTs + 240000,
      expiresAt: baseTs + 86400000 * 3,
      target_type: 'CHARACTER',
      target_value: cycleNodes[0],
      targetType: 'CHARACTER',
      targetValue: cycleNodes[0],
      reason: '闭环洗金链路关联观察',
      actor: 'FairPlayEngine',
      active: false,
      unbannedAt: baseTs + 300000,
      unbannedBy: 'ops-admin',
    },
  ];
  return { evidenceChain, bans };
}

function buildWorldSample(rng) {
  const rows = [];
  let cid = 20001;
  for (const stage of STAGES) {
    const count = 8 + Math.floor(rng() * 14);
    for (let i = 0; i < count; i += 1) {
      rows.push({ id: cid++, stage, frames: 300 + Math.floor(rng() * 1200) });
    }
  }
  return rows;
}

export async function generateMockForensicsFeed(options = {}) {
  const nodeCount = options.nodeCount ?? 2000;
  const edgeCount = options.edgeCount ?? 5000;
  const seed = options.seed ?? 20261230;
  const rng = createRng(seed);
  const baseTs = 1767090000000;
  let dealCounter = 0;
  const nextId = () => {
    dealCounter += 1;
    return dealCounter;
  };

  const edges = [];
  const auditEvents = [];
  const edgeSet = new Set();

  const { starHubs, starEdgeIds } = buildStarClusters(edges, edgeSet, baseTs, nextId);
  const { cycleNodes, cycleEdgeIds } = buildLaunderingCycles(edges, edgeSet, baseTs, nextId);
  const { auctionEdgeIds } = buildOverpricedAuctions(edges, auditEvents, edgeSet, baseTs, nextId);
  buildBackgroundDagEdges(edges, edgeSet, nodeCount, edgeCount, rng, baseTs, nextId);

  const { evidenceChain, bans } = await buildSignedEvidenceAndBans(baseTs, starHubs, cycleNodes);
  const world = buildWorldSample(rng);
  const activeBans = bans.filter((b) => b.active).length;

  const bundle = {
    schema: CONTRACT_VERSION,
    schemaVersion: CONTRACT_VERSION,
    source: {
      kind: 'deterministic_mock_feed',
      dbPath: 'mock_feed_2k_5k.virtual',
      readOnly: true,
      exportedBy: 'mock_feed.js',
      missingTables: [],
    },
    exportedAtMs: baseTs + 600000,
    policySnapshot: {
      watch: 30,
      correct: 60,
      quarantine: 85,
      suspend: 100,
      halfLifeMs: 30000,
      abnormalPriceRatio: 5.0,
      hardBlockPriceRatio: 0.0,
    },
    reviewReport: { streams: 64, tested: 512, observed: 7, bh: 4, by: 2, reviewStreams: 2 },
    evidenceChain,
    telemetryReport: {
      totalEvents: auditEvents.length,
      totalDeals: edges.length,
      totalEvidence: evidenceChain.length,
      totalBans: bans.length,
      activeBans,
    },
    marketAuditEvents: auditEvents,
    fundTopologyEdges: edges,
    bans,
    world,
    live: {
      online: world.length + 120,
      connections: world.length + 148,
      heapMiB: 438,
      rssMiB: 812,
      queue: 3,
      commits: 48200,
      errors: 0,
      rxPerSec: 215040,
      txPerSec: 348160,
      framesPerSec: 1580,
      uptime: 14820,
    },
  };

  const groundTruth = {
    nodeCount,
    edgeCount: edges.length,
    starHubs,
    starEdgeIds,
    cycleNodes,
    cycleEdgeIds,
    auctionEdgeIds,
  };
  return { bundle, groundTruth };
}

/** 交互式离线演练回放控制器：基于 2K/5K 取证包周期推送合规签名告警与实时 KPI。 */
export class MockFeedController {
  constructor(options = {}) {
    this.seed = options.seed ?? 20261230;
    this.nodeCount = options.nodeCount ?? 2000;
    this.edgeCount = options.edgeCount ?? 5000;
    this.onUpdate = options.onUpdate || (() => {});
    this.speed = 1;
    this.paused = false;
    this.timerId = null;
    this.tick = 0;
    this.bundle = null;
    this.groundTruth = null;
    this.rng = createRng(this.seed);
  }

  async reset(seed = this.seed) {
    this.seed = seed;
    this.rng = createRng(seed);
    this.tick = 0;
    const generated = await generateMockForensicsFeed({
      nodeCount: this.nodeCount,
      edgeCount: this.edgeCount,
      seed: this.seed,
    });
    this.bundle = generated.bundle;
    this.groundTruth = generated.groundTruth;
    return this.snapshot();
  }

  snapshot() {
    if (!this.bundle) {
      return null;
    }
    const world = buildWorldSample(this.rng);
    const online = world.length + 120;
    return {
      ...this.bundle,
      world,
      worldCapped: false,
      live: {
        online,
        connections: online + 24 + Math.floor(this.rng() * 15),
        heapMiB: 412 + Math.floor(this.rng() * 64),
        rssMiB: 790 + Math.floor(this.rng() * 48),
        queue: Math.floor(this.rng() * 9),
        commits: 48200 + this.tick * 37,
        errors: 0,
        rxPerSec: 184000 + Math.floor(this.rng() * 65000),
        txPerSec: 312000 + Math.floor(this.rng() * 95000),
        framesPerSec: 1420 + Math.floor(this.rng() * 420),
        uptime: 14820 + this.tick * 2,
      },
    };
  }

  async step() {
    if (!this.bundle) {
      await this.reset(this.seed);
    }
    this.tick += 1;
    const chain = this.bundle.evidenceChain;
    const prev = chain.length > 0 ? chain[chain.length - 1].digest : GENESIS_HASH;
    const nextId = chain.length > 0 ? chain[chain.length - 1].id + 1 : 1;
    const tpl = ALERT_TEMPLATES[Math.floor(this.rng() * ALERT_TEMPLATES.length)];
    const jitter = 0.85 + this.rng() * 0.35;
    const score = Number(Math.min(125, Math.max(18, tpl.score * jitter)).toFixed(2));
    const ownerPool = [...this.groundTruth.starHubs, ...this.groundTruth.cycleNodes, accountIdOf(53)];
    const owner = Number(ownerPool[Math.floor(this.rng() * ownerPool.length)]);
    const row = await signEvidenceRow(
      {
        id: nextId,
        at: Date.now(),
        owner,
        category: tpl.category,
        observed: Number((tpl.observed * jitter).toFixed(2)),
        allowance: tpl.allowance,
        hard: score >= 100,
        score,
        verdict: gradeFromScore(score),
        detectLatencyMs: Number((tpl.latency * (0.9 + this.rng() * 0.25)).toFixed(2)),
      },
      prev,
    );
    chain.push(row);
    if (chain.length > 200) {
      chain.shift();
    }
    this.onUpdate(this.snapshot(), false);
  }

  async start() {
    this.stop();
    if (!this.bundle) {
      await this.reset(this.seed);
    }
    this.onUpdate(this.snapshot(), true);
    this.scheduleNext();
  }

  scheduleNext() {
    if (this.paused) {
      return;
    }
    const interval = Math.max(400, Math.round(1800 / this.speed));
    this.timerId = setTimeout(() => {
      this.step()
        .catch(() => {})
        .finally(() => {
          if (!this.paused && this.timerId !== null) {
            this.scheduleNext();
          }
        });
    }, interval);
  }

  setPaused(nextPaused) {
    this.paused = Boolean(nextPaused);
    this.stop();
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
