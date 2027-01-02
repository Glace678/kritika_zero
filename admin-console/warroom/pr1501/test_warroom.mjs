// 【模块职责】无头 Node.js 自动化测试与性能基准：校验契约、模式精度、空间网格耗时/拾取与只读 SQLite 导出。
// 【上游入口与下游输出】直接通过 node admin-console/warroom/test_warroom.mjs 执行，退出码 0 表示全部门禁通过。
// 【线程模型与不变量】所有临时 SQLite 测试库均写入 /tmp 并设为 0444 只读权限，校验 mtime 与字节 SHA-256 零变更。
// 【安全修改指南】不得放宽 P95 < 16ms、平均 < 12ms 或 100% 召回/拾取一致率门禁。

import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { execFileSync } from "node:child_process";
import { performance } from "node:perf_hooks";
import { fileURLToPath } from "node:url";

import {
  CONTRACT_VERSION,
  validateForensicsBundle,
  verifyEvidenceHashChain,
} from "./l121_forensics_contract.js";
import { generateMockForensicsFeed } from "./mock_feed.js";
import { createTopologyEngine } from "./topology.js";
import { createGraphState } from "./topology_layout.js";
import { detectBlackGoldPatterns } from "./topology_patterns.js";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const EXPORTER_SCRIPT = path.join(__dirname, "l121_sqlite_readonly_exporter.py");

function sha256File(filePath) {
  return crypto.createHash("sha256").update(fs.readFileSync(filePath)).digest("hex");
}

function bruteForcePick(state, worldX, worldY, hitRadius) {
  const rSq = hitRadius * hitRadius;
  let bestIdx = -1;
  let bestDistSq = rSq;
  for (let i = 0; i < state.nodeCount; i += 1) {
    if (state.visibleNode[i] === 0) {
      continue;
    }
    const dx = worldX - state.x[i];
    const dy = worldY - state.y[i];
    const dSq = dx * dx + dy * dy;
    if (dSq < bestDistSq || (dSq === bestDistSq && (bestIdx === -1 || i < bestIdx))) {
      bestDistSq = dSq;
      bestIdx = i;
    }
  }
  return bestIdx;
}

function assertExactSet(actualList, expectedList, label) {
  const actual = [...new Set(actualList)].sort();
  const expected = [...new Set(expectedList)].sort();
  assert.deepEqual(actual, expected, `${label} mismatch`);
}

async function testContractAndHashChain(bundle) {
  const validRes = validateForensicsBundle(bundle);
  assert.equal(validRes.valid, true, `bundle should be valid: ${validRes.errors.join(", ")}`);
  assert.equal(validRes.bundle.schemaVersion, CONTRACT_VERSION);

  const chainOk = await verifyEvidenceHashChain(validRes.bundle.evidenceChain);
  assert.equal(chainOk.valid, true, `valid evidence chain failed: ${chainOk.reason}`);
  assert.equal(chainOk.checkedCount, validRes.bundle.evidenceChain.length);

  const tampered = structuredClone(validRes.bundle.evidenceChain);
  tampered[1].score += 1.0;
  const chainBad = await verifyEvidenceHashChain(tampered);
  assert.equal(chainBad.valid, false, "tampered evidence chain must fail verification");
  assert.equal(chainBad.brokenIndex, 1);

  const invalidRes = validateForensicsBundle({ schemaVersion: "invalid/v0" });
  assert.equal(invalidRes.valid, false);
  console.log("[PASS] Contract validation & WebCrypto SHA-256 hash chain verification");
}

function testPatternsAndFilters(engine, groundTruth) {
  assert.equal(engine.state.nodeCount, 2000, "nodeCount must be 2000");
  assert.equal(engine.state.edgeCount, 5000, "edgeCount must be 5000");

  assertExactSet(engine.patterns.starHubIds, groundTruth.starHubs, "starHubIds");
  assertExactSet(engine.patterns.starEdgeIds, groundTruth.starEdgeIds, "starEdgeIds");
  assertExactSet(engine.patterns.cycleNodeIds, groundTruth.cycleNodes, "cycleNodeIds");
  assertExactSet(engine.patterns.cycleEdgeIds, groundTruth.cycleEdgeIds, "cycleEdgeIds");
  assertExactSet(engine.patterns.auctionEdgeIds, groundTruth.auctionEdgeIds, "auctionEdgeIds");

  // Account filter + 1-hop drill-down on primary star hub (20 mules + hub = 21 nodes, 20 edges)
  const hubId = groundTruth.starHubs[0];
  const hubFilter = engine.setFilter({ accountId: hubId, hops: 1, taintThreshold: 0, onlyPatterns: false });
  assert.equal(hubFilter.visibleNodes, 21, "hub 1-hop visibleNodes should be 21");
  assert.equal(hubFilter.visibleEdges, 20, "hub 1-hop visibleEdges should be 20");

  // Taint threshold filter verification
  const highTaint = engine.setFilter({ accountId: "", taintThreshold: 0.9, onlyPatterns: false });
  let expectedNodes = 0;
  for (let i = 0; i < engine.state.nodeCount; i += 1) {
    if (engine.state.taint[i] >= 0.9) {
      expectedNodes += 1;
    }
  }
  assert.equal(highTaint.visibleNodes, expectedNodes, "taintThreshold node count mismatch");
  assert.ok(highTaint.visibleNodes > 0 && highTaint.visibleNodes < 2000);

  // Restore full visibility
  engine.setFilter({ accountId: "", taintThreshold: 0, onlyPatterns: false });
  console.log(
    `[PASS] Pattern recognition (100% precision/recall: hubs=${groundTruth.starHubs.length}, cycleEdges=${groundTruth.cycleEdgeIds.length}, auctionEdges=${groundTruth.auctionEdgeIds.length}) & filters`
  );
}

function testLayoutBenchmarkAndSpatialPick(engine) {
  // Warm up JIT with 3 steps before measuring 30 consecutive steps
  for (let w = 0; w < 3; w += 1) {
    engine.step();
  }

  const durations = [];
  for (let s = 0; s < 30; s += 1) {
    const t0 = performance.now();
    engine.step();
    durations.push(performance.now() - t0);
  }
  const sorted = [...durations].sort((a, b) => a - b);
  const mean = durations.reduce((acc, v) => acc + v, 0) / durations.length;
  const p95 = sorted[Math.min(sorted.length - 1, Math.floor(sorted.length * 0.95))];
  console.log(
    `[BENCH] 2,000 nodes / 5,000 edges 30-step layout: mean=${mean.toFixed(2)}ms, p95=${p95.toFixed(2)}ms, max=${sorted[sorted.length - 1].toFixed(2)}ms`
  );
  assert.ok(mean < 12, `Mean step time ${mean.toFixed(2)}ms exceeded 12ms budget`);
  assert.ok(p95 < 16, `P95 step time ${p95.toFixed(2)}ms exceeded 16ms budget`);

  // 500 random coordinate hit-test queries vs brute-force nearest-neighbor
  let seed = 987654321;
  const rand = () => {
    seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0;
    return seed / 4294967296;
  };
  let matches = 0;
  const queryCount = 500;
  for (let q = 0; q < queryCount; q += 1) {
    const target = Math.floor(rand() * engine.state.nodeCount);
    const jitterX = (rand() - 0.5) * 44;
    const jitterY = (rand() - 0.5) * 44;
    const wx = engine.state.x[target] + jitterX;
    const wy = engine.state.y[target] + jitterY;
    const radius = 24;
    const gridHit = engine.pick(wx, wy, radius);
    const bruteHit = bruteForcePick(engine.state, wx, wy, radius);
    if (gridHit === bruteHit) {
      matches += 1;
    }
  }
  assert.equal(matches, queryCount, `Spatial grid hit-test parity failed: ${matches}/${queryCount}`);
  console.log(`[PASS] Spatial grid hit-test parity: ${matches}/${queryCount} (100%)`);
}

async function testReadonlySqliteExporter() {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "warroom-l121-"));
  const dbPath = path.join(tmpDir, "forensics_fixture.db");
  const outPath = path.join(tmpDir, "bundle.json");
  const partialDbPath = path.join(tmpDir, "partial_fixture.db");
  const partialOutPath = path.join(tmpDir, "partial_bundle.json");

  const seedPython = `
import hashlib, json, sqlite3, sys

db_path, partial_path = sys.argv[1], sys.argv[2]
conn = sqlite3.connect(db_path)
cur = conn.cursor()
cur.execute("""
CREATE TABLE p12_market_audit_log (
  audit_id INTEGER PRIMARY KEY AUTOINCREMENT,
  event_type TEXT NOT NULL, channel TEXT NOT NULL,
  ref_id INTEGER NOT NULL DEFAULT 0, seller_id INTEGER NOT NULL DEFAULT 0,
  buyer_id INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL DEFAULT '',
  unit_price INTEGER NOT NULL DEFAULT 0, reference_price INTEGER NOT NULL DEFAULT 0,
  deviation_ratio REAL NOT NULL DEFAULT 0.0, blocked INTEGER NOT NULL DEFAULT 0,
  detail TEXT NOT NULL DEFAULT '', created_at INTEGER NOT NULL
)""")
cur.execute("""
CREATE TABLE p12_market_deal_history (
  deal_id INTEGER PRIMARY KEY AUTOINCREMENT,
  channel TEXT NOT NULL, ref_id INTEGER NOT NULL, item_id TEXT NOT NULL,
  unit_price INTEGER NOT NULL, quantity INTEGER NOT NULL,
  seller_id INTEGER NOT NULL, buyer_id INTEGER NOT NULL, settled_at INTEGER NOT NULL
)""")
cur.execute("""
CREATE TABLE p9_fairplay_evidence (
  id INTEGER PRIMARY KEY, at INTEGER NOT NULL, owner INTEGER NOT NULL,
  category TEXT NOT NULL, score REAL NOT NULL, verdict TEXT NOT NULL,
  detail TEXT NOT NULL, previous TEXT NOT NULL, digest TEXT UNIQUE NOT NULL
)""")
cur.execute("""
CREATE TABLE p9_fairplay_bans (
  id INTEGER PRIMARY KEY AUTOINCREMENT, created_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL, target_type TEXT NOT NULL, target_value TEXT NOT NULL,
  reason TEXT NOT NULL, actor TEXT NOT NULL, active INTEGER NOT NULL DEFAULT 1,
  unbanned_at INTEGER, unbanned_by TEXT
)""")

cur.execute("""
INSERT INTO p12_market_audit_log
(event_type,channel,ref_id,seller_id,buyer_id,item_id,unit_price,reference_price,deviation_ratio,blocked,detail,created_at)
VALUES ('ABNORMAL_PRICE','AUCTION',9001,200001,200002,'RING_COMMON',85000,10000,8.5,0,'ratio=8.5',1767090001000)
""")
cur.execute("""
INSERT INTO p12_market_deal_history
(channel,ref_id,item_id,unit_price,quantity,seller_id,buyer_id,settled_at)
VALUES ('AUCTION',9001,'RING_COMMON',85000,1,200001,200002,1767090001000),
       ('MAIL',9002,'GOLD_BAR',120000,2,200001,200003,1767090002000)
""")

prev = "0" * 64
for idx, (at, owner, cat, score, verdict, detail) in enumerate([
    (1767090010000, 200001, "AUCTION_MANIPULATION", 88.5, "AUTO_SUSPEND", "[88.5,40.0,true]"),
    (1767090020000, 200002, "GOLD_AGGREGATION", 64.0, "QUARANTINE", "[64.0,40.0,false]"),
], start=1):
    payload = json.dumps([at, owner, cat, score, verdict, detail, prev], separators=(",", ":"))
    digest = hashlib.sha256(payload.encode("utf-8")).hexdigest()
    cur.execute(
        "INSERT INTO p9_fairplay_evidence(id,at,owner,category,score,verdict,detail,previous,digest) VALUES(?,?,?,?,?,?,?,?,?)",
        (idx, at, owner, cat, score, verdict, detail, prev, digest),
    )
    prev = digest

cur.execute("""
INSERT INTO p9_fairplay_bans(created_at,expires_at,target_type,target_value,reason,actor,active)
VALUES (1767090030000,0,'ACCOUNT','200001','异常高溢价拍卖主号封停','FairPlayEngine',1)
""")
conn.commit()
conn.close()

pconn = sqlite3.connect(partial_path)
pconn.execute("CREATE TABLE p12_market_deal_history (deal_id INTEGER PRIMARY KEY AUTOINCREMENT, channel TEXT NOT NULL, ref_id INTEGER NOT NULL, item_id TEXT NOT NULL, unit_price INTEGER NOT NULL, quantity INTEGER NOT NULL, seller_id INTEGER NOT NULL, buyer_id INTEGER NOT NULL, settled_at INTEGER NOT NULL)")
pconn.commit()
pconn.close()
`;

  try {
    execFileSync("python3", ["-c", seedPython, dbPath, partialDbPath], { stdio: "pipe" });
    fs.chmodSync(dbPath, 0o444);
    fs.chmodSync(partialDbPath, 0o444);

    const beforeStat = fs.statSync(dbPath);
    const beforeHash = sha256File(dbPath);

    execFileSync("python3", [EXPORTER_SCRIPT, "--db", dbPath, "--out", outPath], { stdio: "pipe" });

    const afterStat = fs.statSync(dbPath);
    const afterHash = sha256File(dbPath);
    assert.equal(afterStat.mtimeMs, beforeStat.mtimeMs, "read-only DB mtime must not change");
    assert.equal(afterHash, beforeHash, "read-only DB SHA-256 must not change");

    const exported = JSON.parse(fs.readFileSync(outPath, "utf-8"));
    const validation = validateForensicsBundle(exported);
    assert.equal(validation.valid, true, `exported bundle invalid: ${validation.errors.join(", ")}`);
    assert.equal(validation.bundle.schemaVersion, CONTRACT_VERSION);
    assert.equal(validation.bundle.marketAuditEvents.length, 1);
    assert.equal(validation.bundle.fundTopologyEdges.length, 2);
    assert.equal(validation.bundle.fundTopologyEdges[0].abnormalPrice, true);
    assert.equal(validation.bundle.bans.length, 1);

    const chainCheck = await verifyEvidenceHashChain(validation.bundle.evidenceChain);
    assert.equal(chainCheck.valid, true, `exported evidence chain invalid: ${chainCheck.reason}`);
    assert.equal(chainCheck.checkedCount, 2);

    // Partial schema DB must not crash and must record missing tables
    execFileSync("python3", [EXPORTER_SCRIPT, "--db", partialDbPath, "--out", partialOutPath], { stdio: "pipe" });
    const partialBundle = JSON.parse(fs.readFileSync(partialOutPath, "utf-8"));
    assert.equal(validateForensicsBundle(partialBundle).valid, true);
    assert.deepEqual(partialBundle.source.missingTables.sort(), [
      "p12_market_audit_log",
      "p9_fairplay_bans",
      "p9_fairplay_evidence",
    ]);

    console.log("[PASS] Read-only SQLite exporter (chmod 444 zero-write, SHA-256 chain & partial table fallback)");
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
}

function makeDealEdge(edgeId, src, dst, amount = 50000) {
  return {
    edgeId,
    dealId: Number(edgeId.replace(/\D/g, "")) || 1,
    src: String(src),
    dst: String(dst),
    sellerId: String(dst),
    buyerId: String(src),
    amount,
    unitPrice: amount,
    quantity: 1,
    channel: "TRADE",
    itemId: "MAT_1",
    refId: 1,
    settledAt: 1767090000000,
    deviationRatio: 1.0,
    abnormalPrice: false,
    taintScore: 0.2,
  };
}

function testParallelAndDenseCyclePerf() {
  const parallelEdges = [];
  let seq = 1;
  for (let i = 0; i < 8; i += 1) {
    for (let j = 0; j < 8; j += 1) {
      if (i === j) {
        continue;
      }
      for (let k = 0; k < 3; k += 1) {
        parallelEdges.push(makeDealEdge(`p_${seq}`, 100001 + i, 100001 + j, 20000));
        seq += 1;
      }
    }
  }
  const parallelState = createGraphState({ fundTopologyEdges: parallelEdges });
  const t0 = performance.now();
  const parallelRes = detectBlackGoldPatterns(parallelState, []);
  const parallelMs = performance.now() - t0;
  assert.ok(parallelMs < 20, `168 parallel edges took ${parallelMs.toFixed(2)}ms (>= 20ms)`);
  assert.equal(parallelRes.cycleNodeIds.length, 8, "all 8 parallel accounts must be cycle nodes");
  assert.equal(parallelRes.cycleEdgeIds.length, 168, "all 168 parallel edges must be flagged");

  const denseEdges = [];
  let dSeq = 1;
  for (let i = 0; i < 25; i += 1) {
    for (let step = 1; step <= 6; step += 1) {
      const a = 110001 + i;
      const b = 110001 + ((i + step) % 25);
      denseEdges.push(makeDealEdge(`d_${dSeq}`, a, b, 20000));
      denseEdges.push(makeDealEdge(`d_${dSeq + 1}`, b, a, 20000));
      dSeq += 2;
    }
  }
  const denseState = createGraphState({ fundTopologyEdges: denseEdges });
  const t1 = performance.now();
  const denseRes = detectBlackGoldPatterns(denseState, []);
  const denseMs = performance.now() - t1;
  assert.ok(denseMs < 20, `25-node community (300 edges) took ${denseMs.toFixed(2)}ms (>= 20ms)`);
  assert.equal(denseRes.cycleNodeIds.length, 25, "all 25 community nodes must be cycle nodes");
  assert.equal(denseRes.cycleEdgeIds.length, 300, "all 300 bidirectional community edges must be flagged");
  console.log(
    `[PASS] Cycle BFS perf regression: 168 parallel edges=${parallelMs.toFixed(2)}ms, 25-node/300-edge community=${denseMs.toFixed(2)}ms`
  );
}

function testCycleLengthBoundaries() {
  const twoNodeEdges = [
    makeDealEdge("c2_1", "300001", "300002", 50000),
    makeDealEdge("c2_2", "300001", "300002", 60000),
    makeDealEdge("c2_3", "300002", "300001", 55000),
  ];
  const twoNodeState = createGraphState({ fundTopologyEdges: twoNodeEdges });
  const twoRes = detectBlackGoldPatterns(twoNodeState, []);
  assertExactSet(twoRes.cycleNodeIds, ["300001", "300002"], "2-node cycleNodeIds");
  assertExactSet(twoRes.cycleEdgeIds, ["c2_1", "c2_2", "c2_3"], "2-node cycleEdgeIds");

  const min3Res = detectBlackGoldPatterns(twoNodeState, [], { minCycleLen: 3 });
  assertExactSet(min3Res.cycleNodeIds, [], "minCycleLen=3 should exclude 2-node cycle nodes");
  assertExactSet(min3Res.cycleEdgeIds, [], "minCycleLen=3 should exclude 2-node cycle edges");

  const sevenNodeEdges = [];
  for (let i = 0; i < 7; i += 1) {
    const src = 400001 + i;
    const dst = 400001 + ((i + 1) % 7);
    sevenNodeEdges.push(makeDealEdge(`c7_${i + 1}`, src, dst, 50000));
  }
  const sevenState = createGraphState({ fundTopologyEdges: sevenNodeEdges });
  const sevenRes = detectBlackGoldPatterns(sevenState, []);
  assertExactSet(sevenRes.cycleNodeIds, [], "7-node pure cycle must not flag nodes under maxCycleLen=6");
  assertExactSet(sevenRes.cycleEdgeIds, [], "7-node pure cycle must not flag edges under maxCycleLen=6");
  console.log("[PASS] Cycle length boundaries (2-node round-trip recall & 7-node > maxCycleLen exclusion)");
}

function testStarDistinctSourceDedup() {
  const repeatedPairEdges = [];
  for (let i = 1; i <= 15; i += 1) {
    repeatedPairEdges.push(makeDealEdge(`s_pair_${i}`, "200001", "200002", 100000));
  }
  const pairState = createGraphState({ fundTopologyEdges: repeatedPairEdges });
  const pairRes = detectBlackGoldPatterns(pairState, []);
  assertExactSet(pairRes.starHubIds, [], "2-account 15-tx pair must not trigger starHubIds");
  assertExactSet(pairRes.starEdgeIds, [], "2-account 15-tx pair must not trigger starEdgeIds");
  assert.equal(pairState.inDegree[pairState.idToIndex.get("200002")], 15, "raw inDegree must stay 15");

  const distinctEdges = [];
  for (let i = 1; i <= 15; i += 1) {
    distinctEdges.push(makeDealEdge(`s_dist_${i}`, 210000 + i, "210099", 100000));
  }
  const distinctState = createGraphState({ fundTopologyEdges: distinctEdges });
  const distinctRes = detectBlackGoldPatterns(distinctState, []);
  assertExactSet(distinctRes.starHubIds, ["210099"], "15 distinct sources must hit starHubIds");
  assert.equal(distinctRes.starEdgeIds.length, 15, "15 distinct source edges must hit starEdgeIds");
  console.log("[PASS] Star aggregation distinct-source deduplication & raw inDegree preservation");
}

async function main() {
  const { bundle, groundTruth } = await generateMockForensicsFeed({ nodeCount: 2000, edgeCount: 5000 });
  await testContractAndHashChain(bundle);
  const engine = createTopologyEngine(bundle);
  testPatternsAndFilters(engine, groundTruth);
  testLayoutBenchmarkAndSpatialPick(engine);
  testParallelAndDenseCyclePerf();
  testCycleLengthBoundaries();
  testStarDistinctSourceDedup();
  await testReadonlySqliteExporter();
  console.log("[ALL PASS] Warroom Canvas 2D topology & offline forensics gates succeeded.");
}

main().catch((err) => {
  console.error("[FAIL]", err);
  process.exit(1);
});
