// 【模块职责】生成确定性 2,000 节点 / 5,000 边黑金拓扑基准数据集与植入异常真值。
// 【上游入口与下游输出】供作战大屏离线演示与 test_warroom.mjs 压测及模式识别精度断言复用。
// 【线程模型与不变量】基于固定种子 PRNG 确定性生成，背景边保持有界入度 DAG，确保真值精确无歧义。
// 【安全修改指南】调整植入簇规模或阈值后需同步核对 test_warroom.mjs 真值断言。

import { CONTRACT_VERSION, computeEvidenceDigest } from "./l121_forensics_contract.js";

const GENESIS_HASH = "0".repeat(64);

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
      const srcIdx = cfg.muleStart + k;
      const src = accountIdOf(srcIdx);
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
        channel: "MAIL",
        itemId: "GOLD_BAR_100K",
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
      const srcIdx = ring[i];
      const dstIdx = ring[(i + 1) % ring.length];
      const src = accountIdOf(srcIdx);
      const dst = accountIdOf(dstIdx);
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
        channel: "DIRECT_TRADE",
        itemId: "AETHER_SHARD_PACK",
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
    const srcIdx = 52 + i * 2;
    const dstIdx = 53 + i * 2;
    const src = accountIdOf(srcIdx);
    const dst = accountIdOf(dstIdx);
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
      channel: "AUCTION",
      itemId: `LOW_TIER_RING_${(i % 5) + 1}`,
      refId: dealId,
      settledAt: baseTs + dealId * 1000,
      deviationRatio: ratio,
      abnormalPrice: true,
      taintScore: 0.94,
    });
    auditEvents.push({
      auditId: i + 1,
      eventType: "ABNORMAL_PRICE",
      channel: "AUCTION",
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

  // Ensure every node index from reservedEnd..nodeCount-1 participates in the graph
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
      channel: rng() < 0.72 ? "TRADE" : "MAIL",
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
      channel: rng() < 0.65 ? "TRADE" : "AUCTION",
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
    { owner: Number(starHubs[0]), category: "GOLD_AGGREGATION", score: 92.5, verdict: "AUTO_SUSPEND" },
    { owner: Number(starHubs[1]), category: "GOLD_AGGREGATION", score: 84.0, verdict: "QUARANTINE" },
    { owner: Number(cycleNodes[0]), category: "LAUNDERING_RING", score: 78.25, verdict: "QUARANTINE" },
    { owner: Number(accountIdOf(53)), category: "AUCTION_MANIPULATION", score: 88.5, verdict: "AUTO_SUSPEND" },
  ];
  const evidenceChain = [];
  let prev = GENESIS_HASH;
  for (let i = 0; i < targets.length; i += 1) {
    const t = targets[i];
    const row = {
      id: i + 1,
      at: baseTs + (i + 1) * 60000,
      owner: t.owner,
      category: t.category,
      score: t.score,
      verdict: t.verdict,
      detail: `[${t.score},40.0,true]`,
      previous: prev,
      digest: "",
    };
    row.digest = await computeEvidenceDigest(row, prev, true);
    prev = row.digest;
    evidenceChain.push(row);
  }
  const bans = [
    {
      id: 1,
      createdAt: baseTs + 120000,
      expiresAt: 0,
      targetType: "ACCOUNT",
      targetValue: starHubs[0],
      reason: "星型黑金归集主号自动封停",
      actor: "FairPlayEngine",
      active: true,
      unbannedAt: null,
      unbannedBy: null,
    },
    {
      id: 2,
      createdAt: baseTs + 180000,
      expiresAt: baseTs + 86400000 * 7,
      targetType: "ACCOUNT",
      targetValue: accountIdOf(53),
      reason: "异常高溢价拍卖转移嫌疑隔离",
      actor: "RiskAnalyst",
      active: true,
      unbannedAt: null,
      unbannedBy: null,
    },
  ];
  return { evidenceChain, bans };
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
  const activeBans = bans.filter((b) => b.active).length;

  const bundle = {
    schemaVersion: CONTRACT_VERSION,
    source: {
      kind: "deterministic_mock_feed",
      dbPath: "mock_feed_2k_5k.virtual",
      readOnly: true,
      exportedBy: "mock_feed.js",
      missingTables: [],
    },
    exportedAtMs: baseTs + 600000,
    policySnapshot: {
      abnormalPriceRatio: 5.0,
      hardBlockPriceRatio: 0.0,
    },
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
