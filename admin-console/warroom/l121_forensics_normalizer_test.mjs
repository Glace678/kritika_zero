// 【职责】验证 L116–L120 与 L121 多契约黄金夹具归一化、4 套大屏离线入口集成及 SQLite WAL 只读导出。
// 【上下游】直接测试 l121_forensics_normalizer.js、warroom.js、pr1501、pr1485、pr1525 与 Python 导出器。
// 【线程/不变量】全部测试使用确定性夹具与临时目录，严禁静默丢数据、假拓扑回退或对 SQLite 产生写入。
// 【验证入口】运行 node --test admin-console/warroom/l121_forensics_normalizer_test.mjs。

import test from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

import {
  CONTRACT_FAMILIES,
  ForensicsNormalizationError,
  detectForensicsContract,
  normalizeForensicsPayload,
} from './l121_forensics_normalizer.js';
import {
  GENESIS_HASH,
  VERIFY_STATUS,
  javaDouble,
  serializeAdminSupportJson,
  sha256Hex,
  verifyEvidenceChain,
} from './l121_evidence_verifier.js';
import {
  createMockBundle,
  createWarroomController,
  parseForensicsBundleJson,
} from './warroom.js';
import {
  validateForensicsBundle,
  verifyEvidenceHashChain,
} from './pr1501/l121_forensics_contract.js';
import { parseForensicsBundle as parsePr1485Bundle } from './pr1485/mock_feed.js';
import { parseOfflineBundle as parsePr1525Bundle } from './pr1525/warroom_mock.js';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const EXPORTER_SCRIPT = path.join(__dirname, 'pr1501', 'l121_sqlite_readonly_exporter.py');

function makeL116Fixture() {
  return {
    schemaVersion: 'l116.risk-report.v1',
    readOnlyGuarantee: true,
    reportId: 'RPT-L116-20261231',
    generatedAtMs: 1767200000000,
    summary: {
      analysisElapsedMs: 42,
      totalAccounts: 2,
      totalNodes: 2,
      totalEdges: 2,
      exportedNodes: 2,
      exportedEdges: 2,
      truncated: false,
      riskLevelCounts: { CRITICAL: 1, HIGH: 1, MEDIUM: 0, LOW: 0 },
      operatorHitCounts: { STAR_AGGREGATION: 2, CYCLE_LAUNDERING: 1 },
    },
    accounts: [
      {
        accountId: 'acc_hub_01',
        riskScore: 96.5,
        taintRatio: 0.92,
        riskLevel: 'CRITICAL',
        taintedGold: 46000000,
        totalGold: 50000000,
        matchedOperators: ['STAR_AGGREGATION', 'CYCLE_LAUNDERING'],
      },
      {
        accountId: 'acc_mule_02',
        riskScore: 81.2,
        taintRatio: 0.78,
        riskLevel: 'HIGH',
        taintedGold: 15600000,
        totalGold: 20000000,
        matchedOperators: ['STAR_AGGREGATION'],
      },
    ],
    evidenceSubgraph: {
      maxNodes: 256,
      maxEdges: 512,
      nodesTruncated: false,
      edgesTruncated: false,
      nodes: [
        {
          accountId: 'acc_hub_01',
          role: 'HUB',
          riskScore: 96.5,
          taintRatio: 0.92,
          riskLevel: 'CRITICAL',
          totalInflow: 46000000,
          totalOutflow: 12000000,
          matchedOperators: ['STAR_AGGREGATION'],
        },
        {
          accountId: 'acc_mule_02',
          role: 'MULE',
          riskScore: 81.2,
          taintRatio: 0.78,
          riskLevel: 'HIGH',
          totalInflow: 20000000,
          totalOutflow: 15600000,
          matchedOperators: ['STAR_AGGREGATION'],
        },
      ],
      edges: [
        {
          edgeId: 'e1',
          sourceAccountId: 'acc_mule_02',
          targetAccountId: 'acc_hub_01',
          channel: 'AUCTION',
          amount: 15600000,
          taintedAmount: 14000000,
          timestampMs: 1767199900000,
          operatorTag: 'INFLATED_AUCTION',
        },
        {
          edgeId: 'e2',
          sourceAccountId: 'acc_hub_01',
          targetAccountId: 'acc_mule_02',
          channel: 'MAIL',
          amount: 12000000,
          taintedAmount: 11000000,
          timestampMs: 1767199950000,
          operatorTag: 'CYCLE_LAUNDERING',
        },
      ],
    },
  };
}

function makeL120MetaFixture() {
  return {
    meta: {
      schemaVersion: 'L120-v1',
      caseId: 'CASE-META-001',
      exportedAtEpochMs: 1767200100000,
      redactionMode: 'MASKED',
      redactedFieldCount: 3,
    },
    subject: {
      subjectAccountId: 'acc_7788',
      subjectCharacterId: 778801,
      remoteIp: '10.0.*.*',
    },
    policySnapshot: {
      watch: 30,
      correct: 60,
      quarantine: 85,
      suspend: 100,
      halfLifeMs: 30000,
      windowMs: 60000,
      quarantineViolationCap: 4,
      suspendViolationCap: 6,
    },
    signals: [
      { at: 1767200001000, kind: 'SPEED', weight: 34, observed: 24.5, allowed: 12.0, hard: false },
      { at: 1767200002000, kind: 'DAMAGE', weight: 100, observed: 999999, allowed: 180000, hard: true },
    ],
    verdict: { finalScore: 100.0, finalGrade: 'AUTO_SUSPEND', signalCount: 2 },
    bans: [
      {
        id: 501,
        created_at: 1767200010000,
        expires_at: 0,
        target_type: 'ACCOUNT',
        target_value: 'acc_7788',
        reason: 'DAMAGE_HARD_BREACH',
        actor: 'FairPlayEngine',
        active: true,
      },
    ],
    rmtSubgraph: [
      {
        fromAccountId: 'acc_7788',
        fromCharacterId: 778801,
        toAccountId: 'acc_hub_99',
        toCharacterId: 990001,
        amount: 8800000,
        at: 1767200005000,
        note: 'auction transfer',
      },
    ],
    studioCluster: {
      clusterId: 'CL-01',
      sharedIps: ['10.0.*.*'],
      members: [
        { accountId: 'acc_7788', characterId: 778801, remoteIp: '10.0.*.*', role: 'BOT' },
        { accountId: 'acc_hub_99', characterId: 990001, remoteIp: '10.0.*.*', role: 'HUB' },
      ],
      summary: '2-node synchronized cluster',
    },
    integrity: { chainHash: 'a'.repeat(64) },
  };
}

async function makeL120Pr1444Fixture() {
  const detail1 = serializeAdminSupportJson([javaDouble(22.5), javaDouble(11.0), false]);
  const payload1 = serializeAdminSupportJson([1767200201000, 88001, 'SPEED', javaDouble(64.5), 'CORRECT', detail1, GENESIS_HASH]);
  const digest1 = await sha256Hex(payload1);

  const detail2 = serializeAdminSupportJson([javaDouble(500000), javaDouble(120000), true]);
  const payload2 = serializeAdminSupportJson([1767200202000, 88001, 'DAMAGE', javaDouble(100), 'AUTO_SUSPEND', detail2, digest1]);
  const digest2 = await sha256Hex(payload2);

  return {
    meta: {
      schemaVersion: 'L120.v1',
      caseId: 'CASE-PR1444-002',
      accountId: 'acc_88001',
      characterId: 88001,
      windowStartMs: 1767200000000,
      windowEndMs: 1767200300000,
      exportedAtMs: 1767200300000,
      redactionMode: 'NONE',
      evidenceTablePresent: true,
      bansTablePresent: true,
      maxRows: 10000,
      bundleDigestSha256: 'b'.repeat(64),
      hmacSha256: '',
    },
    signals: {
      tablePresent: true,
      count: 2,
      truncated: false,
      maxRows: 10000,
      items: [
        { id: 1, atMs: 1767200201000, owner: 88001, category: 'SPEED', score: 64.5, verdict: 'CORRECT', detail: detail1, previous: GENESIS_HASH, digest: digest1 },
        { id: 2, atMs: 1767200202000, owner: 88001, category: 'DAMAGE', score: 100, verdict: 'AUTO_SUSPEND', detail: detail2, previous: digest1, digest: digest2 },
      ],
    },
    policySnapshot: {
      watch: 30,
      correct: 60,
      quarantine: 85,
      suspend: 100,
      halfLifeMs: 30000,
      windowMs: 60000,
      quarantineViolationCap: 4,
      suspendViolationCap: 6,
      source: 'live-engine',
    },
    bans: {
      tablePresent: true,
      count: 1,
      truncated: false,
      maxRows: 10000,
      items: [
        {
          id: 701,
          createdAtSec: 1767200205,
          createdAtMs: 1767200205000,
          expiresAtSec: 0,
          expiresAtMs: 0,
          unbannedAtSec: null,
          unbannedAtMs: null,
          targetType: 'ACCOUNT',
          targetValue: 'acc_88001',
          reason: 'AUTO_SUSPEND',
          actor: 'FairPlay',
          active: true,
          unbannedBy: null,
        },
      ],
    },
    sessionSummary: { available: true, revision: 9, totalInMemory: 2, matchedCount: 2, truncated: false, observations: [] },
    telemetryReview: { present: true, isolatedFromEnforcement: true, streams: 32, tested: 128, observed: 5, bh: 3, by: 1, reviewStreams: 1 },
    forensicsExtensions: {
      l116RmtGraph: { engineId: 'L116_RMT_GRAPH', present: false, capturedAtMs: 0, summary: '', metrics: {}, findings: [] },
      l117Kinematics: { engineId: 'L117_KINEMATICS', present: false, capturedAtMs: 0, summary: '', metrics: {}, findings: [] },
      l118DungeonStats: { engineId: 'L118_DUNGEON_STATS', present: false, capturedAtMs: 0, summary: '', metrics: {}, findings: [] },
      l119StudioCluster: { engineId: 'L119_STUDIO_CLUSTER', present: false, capturedAtMs: 0, summary: '', metrics: {}, findings: [] },
    },
  };
}

function makeL120Wt6Fixture() {
  return {
    header: {
      schemaVersion: 'L120-v1',
      caseId: 'CASE-WT6-003',
      owner: 99001,
      exportedAt: 1767200400000,
    },
    policySnapshot: {
      policyVersion: 'p18-standard-v1',
      watch: 30,
      correct: 60,
      quarantine: 85,
      suspend: 100,
      halfLifeMs: 30000,
      windowMs: 60000,
      quarantineViolationCap: 4,
      suspendViolationCap: 6,
    },
    signals: [
      {
        at: 1767200301000,
        owner: 99001,
        kind: 'FLIGHT',
        weight: 60,
        observed: 12.4,
        allowed: 2.5,
        hard: false,
        recordedScore: 60.0,
        recordedVerdict: 'CORRECT',
        weightSource: 'EXACT_SIGNAL',
      },
      {
        at: 1767200302000,
        owner: 99001,
        kind: 'DISCONTINUITY',
        weight: 85,
        observed: 64.0,
        allowed: 8.0,
        hard: true,
        recordedScore: 100.0,
        recordedVerdict: 'AUTO_SUSPEND',
        weightSource: 'INFERRED_FROM_DB',
      },
    ],
    crossEvidence: [
      { source: 'L117_KINEMATICS', at: 1767200301500, summary: 'speed multiplier 1.85x', digest: 'c'.repeat(64) },
    ],
    integrity: {
      sectionHashes: { header: '1'.repeat(64), policySnapshot: '2'.repeat(64), signals: '3'.repeat(64), crossEvidence: '4'.repeat(64) },
      chainHash: '5'.repeat(64),
      hmacSha256: '',
    },
  };
}

function makeL117Fixture() {
  return {
    totalSamples: 1200,
    validSamples: 1188,
    droppedSamples: 12,
    clockDriftSlope: 1.18,
    clockDriftConfidenceLow: 1.12,
    clockDriftConfidenceHigh: 1.24,
    maxPenetrationDistance: 2.4,
    anomalies: [
      {
        type: 'MICRO_SPEED_HACK',
        startServerMs: 1767200501000,
        endServerMs: 1767200505000,
        startSampleIndex: 100,
        endSampleIndex: 140,
        estimatedSpeedMultiplier: 1.28,
        confidenceIntervalLow: 1.21,
        confidenceIntervalHigh: 1.35,
        maxPenetrationDistance: 0.0,
        peakScore: 91.5,
        reproducibleSliceIndices: [100, 110, 120],
      },
    ],
  };
}

function makeL118Fixture() {
  return {
    verdicts: [
      {
        runId: 'RUN-8801',
        accountId: 55001,
        bucketKey: { stageId: 'abyss_rift', gearBand: 'T4' },
        clearTimeMs: 18500,
        minPhysicalTraversalMs: 42000,
        modifiedZLogClearTime: -6.4,
        modifiedZEffectiveDps: 8.2,
        modifiedZSkillCasts: -3.1,
        clearTimePValue: 0.0001,
        damageToHpRatio: 1.45,
        hitToCritCeilingRatio: 1.22,
        inP01LowCastZone: true,
        flagged: true,
        reasons: ['PHYSICAL_TRAVERSAL_BREACH', 'ROBUST_DPS_OUTLIER'],
      },
    ],
  };
}

function makeL119Fixture() {
  return {
    clusters: [
      {
        clusterId: 'L119-CLUSTER-001',
        members: ['bot_01', 'bot_02', 'bot_03'],
        confidence: 0.93,
        topPairs: [
          { accountA: 'bot_01', accountB: 'bot_02', edgeWeight: 0.95, alignedBursts: 18, medianDeltaMs: 42.0 },
          { accountA: 'bot_02', accountB: 'bot_03', edgeWeight: 0.89, alignedBursts: 14, medianDeltaMs: 55.0 },
        ],
        features: {
          avgIaiEntropy: 0.14,
          avgFftPeakRatio: 0.88,
          avgActiveHours24: 23.2,
          intraClusterEdgeDensity: 1.0,
          medianSyncDeltaMs: 48.5,
          goldAggregationRatio: 0.91,
          avgBotLikelihood: 0.94,
          avgEdgeWeight: 0.92,
        },
      },
    ],
  };
}

test('黄金夹具全契约正向解析：L116、3 套 L120、L121 双键与 L117–L119 无损映射', async () => {
  // 1. L116
  const l116 = normalizeForensicsPayload(makeL116Fixture());
  assert.equal(l116.contractFamily, CONTRACT_FAMILIES.L116_RISK_REPORT_V1);
  assert.equal(l116.sourceSchemaVersion, 'l116.risk-report.v1');
  assert.equal(l116.accounts.length, 2);
  assert.equal(l116.fundTopologyNodes.length, 2);
  assert.equal(l116.fundTopologyEdges.length, 2);
  assert.equal(l116.fundTopologyEdges[0].sourceAccountId, 'acc_mule_02');
  assert.equal(l116.fundTopologyEdges[0].targetAccountId, 'acc_hub_01');
  assert.equal(l116.fundTopologyEdges[0].taintedAmount, 14000000);
  assert.equal(l116.evidenceChain.length, 0);
  assert.equal(l116.chainVerifiable, false);

  // 2. L120-v1 meta
  const l120Meta = normalizeForensicsPayload(makeL120MetaFixture());
  assert.equal(l120Meta.contractFamily, CONTRACT_FAMILIES.L120_META_V1);
  assert.equal(l120Meta.signals.length, 2);
  assert.equal(l120Meta.bans.length, 1);
  assert.equal(l120Meta.fundTopologyEdges.length, 1);
  assert.equal(l120Meta.accounts.length, 2);
  assert.equal(l120Meta.policySnapshot.suspend, 100);
  assert.equal(l120Meta.chainVerifiable, false);

  // 3. L120.v1 PR1444 (atMs -> at + SHA-256 chain verify)
  const pr1444Raw = await makeL120Pr1444Fixture();
  const l120Pr1444 = normalizeForensicsPayload(pr1444Raw);
  assert.equal(l120Pr1444.contractFamily, CONTRACT_FAMILIES.L120_PR1444_V1);
  assert.equal(l120Pr1444.signals.length, 2);
  assert.equal(l120Pr1444.evidenceChain.length, 2);
  assert.equal(l120Pr1444.evidenceChain[0].at, 1767200201000);
  assert.equal(l120Pr1444.evidenceChain[1].at, 1767200202000);
  assert.equal(l120Pr1444.bans.length, 1);
  assert.equal(l120Pr1444.telemetryReport.reviewStreams, 1);
  assert.equal(l120Pr1444.chainVerifiable, true);
  const chainReport = await verifyEvidenceChain(l120Pr1444);
  assert.equal(chainReport.status, VERIFY_STATUS.VERIFIED);
  assert.equal(chainReport.checkedCount, 2);

  // 4. L120-v1 WT6 header
  const l120Wt6 = normalizeForensicsPayload(makeL120Wt6Fixture());
  assert.equal(l120Wt6.contractFamily, CONTRACT_FAMILIES.L120_WT6_HEADER_V1);
  assert.equal(l120Wt6.signals.length, 2);
  assert.equal(l120Wt6.signals[1].score, 100.0);
  assert.equal(l120Wt6.signals[1].verdict, 'AUTO_SUSPEND');
  assert.equal(l120Wt6.forensicsModules.l120.crossModuleEvidence.length, 1);
  assert.equal(l120Wt6.chainVerifiable, false);

  // 5. L121 dual top-level keys (schema & schemaVersion)
  const l121Schema = await createMockBundle();
  const normL121A = normalizeForensicsPayload(l121Schema);
  assert.equal(normL121A.contractFamily, CONTRACT_FAMILIES.L121_BUNDLE_V1);
  assert.equal(normL121A.evidenceChain.length, 5);
  assert.equal(normL121A.chainVerifiable, true);

  const l121SchemaVersion = { ...l121Schema, schemaVersion: 'l121-forensics-bundle/v1' };
  delete l121SchemaVersion.schema;
  const normL121B = normalizeForensicsPayload(l121SchemaVersion);
  assert.equal(normL121B.contractFamily, CONTRACT_FAMILIES.L121_BUNDLE_V1);
  assert.equal(normL121B.evidenceChain.length, 5);

  // 6. L117, L118, L119 (structural detection without schemaVersion)
  const l117 = normalizeForensicsPayload(makeL117Fixture());
  assert.equal(l117.contractFamily, CONTRACT_FAMILIES.L117_FORENSIC_REPORT);
  assert.equal(l117.signals.length, 1);
  assert.equal(l117.signals[0].category, 'MICRO_SPEED_HACK');

  const l118 = normalizeForensicsPayload(makeL118Fixture());
  assert.equal(l118.contractFamily, CONTRACT_FAMILIES.L118_OUTLIER_VERDICT);
  assert.equal(l118.signals.length, 1);
  assert.equal(l118.accounts.length, 1);
  assert.equal(l118.accounts[0].flaggedRuns, 1);

  const l119 = normalizeForensicsPayload(makeL119Fixture());
  assert.equal(l119.contractFamily, CONTRACT_FAMILIES.L119_CLUSTER_REPORT);
  assert.equal(l119.signals.length, 1);
  assert.equal(l119.accounts.length, 3);
  assert.equal(l119.fundTopologyEdges.length, 2);
});

test('4 套大屏离线入口集成验收：真实 L116/L120 样例 100% 解析且零静默丢数据', async () => {
  const fixtures = [
    { name: 'L116', data: makeL116Fixture(), expectEdges: 2, expectSignalsOrAlerts: 2 },
    { name: 'L120-meta', data: makeL120MetaFixture(), expectEdges: 1, expectSignalsOrAlerts: 2 },
    { name: 'L120-PR1444', data: await makeL120Pr1444Fixture(), expectEdges: 0, expectSignalsOrAlerts: 2 },
    { name: 'L120-WT6', data: makeL120Wt6Fixture(), expectEdges: 0, expectSignalsOrAlerts: 2 },
  ];

  const controller = createWarroomController(null);

  for (const fx of fixtures) {
    const rawText = JSON.stringify(fx.data);

    // 1) Root warroom.js
    const rootParsed = parseForensicsBundleJson(rawText);
    assert.ok(rootParsed.sourceSchemaVersion, `${fx.name}: root sourceSchemaVersion missing`);
    const rootLoaded = await controller.loadOfflineBundleText(rawText);
    if (fx.name === 'L120-PR1444') {
      assert.equal(rootLoaded.report.status, VERIFY_STATUS.VERIFIED);
    } else {
      assert.equal(rootLoaded.report.status, VERIFY_STATUS.PARTIAL_DB_FALLBACK);
    }

    // 2) pr1501/l121_forensics_contract.js
    const pr1501Res = validateForensicsBundle(fx.data);
    assert.equal(pr1501Res.valid, true, `${fx.name}: pr1501 failed: ${pr1501Res.errors.join('; ')}`);
    assert.equal(pr1501Res.bundle.fundTopologyEdges.length, fx.expectEdges);
    if (fx.name === 'L120-PR1444') {
      const chainRes = await verifyEvidenceHashChain(pr1501Res.bundle.evidenceChain);
      assert.equal(chainRes.valid, true, `L120-PR1444 pr1501 hash chain failed: ${chainRes.reason}`);
    }

    // 3) pr1485/mock_feed.js
    const pr1485Snap = parsePr1485Bundle(rawText);
    assert.equal(pr1485Snap.fairplay.length, fx.expectSignalsOrAlerts, `${fx.name}: pr1485 fairplay lost`);
    assert.equal(pr1485Snap.topology.edges.length, fx.expectEdges, `${fx.name}: pr1485 topology mismatch (must not fallback to fake mock topology)`);
    if (fx.expectEdges === 0) {
      assert.equal(pr1485Snap.topology.nodes.length, 0, `${fx.name}: pr1485 must not fabricate mock topology nodes`);
    }

    // 4) pr1525/warroom_mock.js
    const pr1525Snap = parsePr1525Bundle(rawText, `${fx.name}.json`);
    assert.equal(pr1525Snap.views.fairplay.length, fx.expectSignalsOrAlerts, `${fx.name}: pr1525 fairplay lost`);
    assert.ok(pr1525Snap.statusDetail.includes(pr1525Snap.contractLabel));
  }
});

test('负面样本严格报错验收：未知格式与损坏载荷在全部 4 套入口均显式拒收', () => {
  const unknownJson = JSON.stringify({ foo: 'bar' });
  const badJson = '{broken-json';
  const missingL116 = JSON.stringify({ schemaVersion: 'l116.risk-report.v1', accounts: [] });
  const missingL120 = JSON.stringify({ meta: { schemaVersion: 'L120-v1' }, policySnapshot: {} });

  assert.equal(detectForensicsContract({ foo: 'bar' }).supported, false);

  for (const sample of [unknownJson, badJson, missingL116, missingL120]) {
    assert.throws(() => normalizeForensicsPayload(sample), ForensicsNormalizationError);
    assert.throws(() => parseForensicsBundleJson(sample));
    assert.throws(() => parsePr1485Bundle(sample));
    assert.throws(() => parsePr1525Bundle(sample));
  }

  const pr1501Unknown = validateForensicsBundle({ foo: 'bar' });
  assert.equal(pr1501Unknown.valid, false);
  assert.ok(pr1501Unknown.errors.length > 0);

  const pr1501BrokenL116 = validateForensicsBundle({ schemaVersion: 'l116.risk-report.v1', accounts: [] });
  assert.equal(pr1501BrokenL116.valid, false);
});

function sha256File(filePath) {
  return crypto.createHash('sha256').update(fs.readFileSync(filePath)).digest('hex');
}

test('SQLite WAL 只读导出验收：默认 mode=ro 完整读取未 checkpoint WAL 事务且零写入，--immutable 支持静态快照', () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'warroom-wal-l121-'));
  const walDbPath = path.join(tmpDir, 'live_wal.db');
  const walOutPath = path.join(tmpDir, 'wal_bundle.json');
  const staticDbPath = path.join(tmpDir, 'static_snapshot.db');
  const staticOutPath = path.join(tmpDir, 'static_bundle.json');

  const seedWalScript = `
import hashlib, json, sqlite3, sys

wal_db, static_db = sys.argv[1], sys.argv[2]

def create_schema(cur):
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
    CREATE TABLE p9_fairplay_evidence (
      id INTEGER PRIMARY KEY, at INTEGER NOT NULL, owner INTEGER NOT NULL,
      category TEXT NOT NULL, score REAL NOT NULL, verdict TEXT NOT NULL,
      detail TEXT NOT NULL, previous TEXT NOT NULL, digest TEXT UNIQUE NOT NULL
    )""")

# 1. WAL DB with uncheckpointed transactions (disable autocheckpoint so frames stay in -wal)
conn = sqlite3.connect(wal_db)
conn.execute("PRAGMA journal_mode=WAL;")
conn.execute("PRAGMA wal_autocheckpoint=0;")
cur = conn.cursor()
create_schema(cur)
conn.commit()
conn.execute("PRAGMA wal_checkpoint(TRUNCATE);")

# Now insert new transactions that remain strictly inside -wal (not checkpointed to main .db)
cur.execute("""
INSERT INTO p12_market_audit_log
(event_type,channel,ref_id,seller_id,buyer_id,item_id,unit_price,reference_price,deviation_ratio,blocked,detail,created_at)
VALUES ('ABNORMAL_PRICE','AUCTION',9911,30001,30002,'SWORD_EPIC',95000,10000,9.5,0,'wal-uncheckpointed',1767200900000)
""")
prev = "0" * 64
payload = json.dumps([1767200901000, 30001, "SPEED", 88.0, "QUARANTINE", "[24.0,10.0,false]", prev], separators=(",", ":"))
digest = hashlib.sha256(payload.encode("utf-8")).hexdigest()
cur.execute(
    "INSERT INTO p9_fairplay_evidence(id,at,owner,category,score,verdict,detail,previous,digest) VALUES(?,?,?,?,?,?,?,?,?)",
    (1, 1767200901000, 30001, "SPEED", 88.0, "QUARANTINE", "[24.0,10.0,false]", prev, digest),
)
conn.commit()

# Keep WAL file intact by using a second reader hold or simply not checkpointing before exit?
# SQLite auto-checkpoints on last clean close, so we copy the live .db + -wal while connection is open!
import shutil
shutil.copy2(wal_db, wal_db + ".copy")
shutil.copy2(wal_db + "-wal", wal_db + ".copy-wal")
conn.close()
shutil.move(wal_db + ".copy", wal_db)
shutil.move(wal_db + ".copy-wal", wal_db + "-wal")

# 2. Static rollback-journal DB for --immutable test
sconn = sqlite3.connect(static_db)
scur = sconn.cursor()
create_schema(scur)
scur.execute(
    "INSERT INTO p9_fairplay_evidence(id,at,owner,category,score,verdict,detail,previous,digest) VALUES(?,?,?,?,?,?,?,?,?)",
    (1, 1767200901000, 30001, "SPEED", 88.0, "QUARANTINE", "[24.0,10.0,false]", prev, digest),
)
sconn.commit()
sconn.close()
`;

  try {
    execFileSync('python3', ['-c', seedWalScript, walDbPath, staticDbPath], { stdio: 'pipe' });
    const walSidecar = `${walDbPath}-wal`;
    assert.ok(fs.existsSync(walSidecar) && fs.statSync(walSidecar).size > 0, '-wal file must exist and contain uncheckpointed frames');

    const beforeDbHash = sha256File(walDbPath);
    const beforeWalHash = sha256File(walSidecar);

    // Default mode (mode=ro + PRAGMA query_only=ON) MUST read uncheckpointed WAL transactions
    execFileSync('python3', [EXPORTER_SCRIPT, '--db', walDbPath, '--out', walOutPath], { stdio: 'pipe' });

    assert.equal(sha256File(walDbPath), beforeDbHash, 'WAL .db file must not be modified');
    assert.equal(sha256File(walSidecar), beforeWalHash, 'WAL -wal file must not be modified');

    const walBundle = JSON.parse(fs.readFileSync(walOutPath, 'utf8'));
    assert.equal(walBundle.source.immutableMode, false);
    assert.equal(walBundle.evidenceChain.length, 1, 'must read uncheckpointed p9_fairplay_evidence row from -wal');
    assert.equal(walBundle.marketAuditEvents.length, 1, 'must read uncheckpointed p12_market_audit_log row from -wal');
    assert.equal(walBundle.marketAuditEvents[0].detail, 'wal-uncheckpointed');

    // Explicit --immutable mode on chmod 0444 static snapshot
    fs.chmodSync(staticDbPath, 0o444);
    const beforeStaticHash = sha256File(staticDbPath);
    execFileSync('python3', [EXPORTER_SCRIPT, '--db', staticDbPath, '--out', staticOutPath, '--immutable'], { stdio: 'pipe' });
    assert.equal(sha256File(staticDbPath), beforeStaticHash);
    const staticBundle = JSON.parse(fs.readFileSync(staticOutPath, 'utf8'));
    assert.equal(staticBundle.source.immutableMode, true);
    assert.equal(staticBundle.evidenceChain.length, 1);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});
