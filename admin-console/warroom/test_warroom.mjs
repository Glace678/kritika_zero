// 【职责】验证双形态证据链归一化、WebCrypto SHA-256 验真、诚实降级口径隔离与三态主控集成。
// 【上下游】直接测试 l121_evidence_verifier.js、l121_health_panel.js 与 warroom.js，零后端依赖。
// 【不变量】所有测试向量为确定性输入；需使用 Node.js 18+ 内置 node:test 与 globalThis.crypto.subtle。
// 【修改指南】运行命令：node --test admin-console/warroom/test_warroom.mjs。

import test from 'node:test';
import assert from 'node:assert/strict';

import {
  GENESIS_HASH,
  SOURCE_SHAPES,
  VERIFY_STATUS,
  buildForensicsBundlePayload,
  isV2Detail,
  javaDouble,
  normalizeEvidenceList,
  parseDetailPayload,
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

test('向量 E：R4 v2 黄金向量验真、扩展字段提取与单字段篡改检出', async () => {
  const detail1 =
    '{"v":2,"observed":1420.5,"allowed":1000.0,"hard":false,"weight":42.0,"account":"cheater_01","ip":"203.0.113.9","ban_id":0}';
  const detail2 =
    '{"v":2,"observed":15000.0,"allowed":1000.0,"hard":true,"weight":100.0,"account":"cheater_01","ip":"203.0.113.9","ban_id":77}';
  const digest1 = 'ff256377bfe99154685be82181ce459e39a21f02e3e9c2e8096fdea1fcf1d187';
  const digest2 = '7a531420b22648798df85cabdd247dbef17a8d3fe16c33a0f2316dc232ff4ea9';

  assert.equal(isV2Detail(detail1), true);
  assert.equal(isV2Detail('[1420.5,1000.0,false]'), false);
  assert.equal(parseDetailPayload(detail1).detailVersion, 2);

  const v2Chain = [
    {
      id: 1,
      at: 1735600001000,
      owner: 90001,
      category: 'SPEED',
      score: 42.0,
      verdict: 'OBSERVE',
      detail: detail1,
      previous: GENESIS_HASH,
      digest: digest1,
    },
    {
      id: 2,
      at: 1735600002000,
      owner: 90001,
      category: 'SPEED',
      score: 100.0,
      verdict: 'AUTO_SUSPEND',
      detail: detail2,
      previous: digest1,
      digest: digest2,
    },
  ];

  const okReport = await verifyEvidenceChain({ evidenceChain: v2Chain });
  assert.equal(okReport.status, VERIFY_STATUS.VERIFIED);
  assert.equal(okReport.checkedCount, 2);
  assert.deepEqual(okReport.parseWarnings, []);
  assert.equal(okReport.records[0].detailVersion, 2);
  assert.equal(okReport.records[0].observed, 1420.5);
  assert.equal(okReport.records[0].allowance, 1000);
  assert.equal(okReport.records[0].hard, false);
  assert.equal(okReport.records[0].weight, 42);
  assert.equal(okReport.records[0].account, 'cheater_01');
  assert.equal(okReport.records[0].ip, '203.0.113.9');
  assert.equal(okReport.records[0].banId, 0);
  assert.equal(okReport.records[1].hard, true);
  assert.equal(okReport.records[1].banId, 77);

  // 篡改 detail.hard
  const tamperHard = v2Chain.map((r) =>
    r.id === 1 ? { ...r, detail: r.detail.replace('"hard":false', '"hard":true') } : { ...r },
  );
  const hardReport = await verifyEvidenceChain({ evidenceChain: tamperHard });
  assert.equal(hardReport.status, VERIFY_STATUS.BROKEN);
  assert.equal(hardReport.brokenRecordId, 1);

  // 篡改 detail.ban_id
  const tamperBanId = v2Chain.map((r) =>
    r.id === 2 ? { ...r, detail: r.detail.replace('"ban_id":77', '"ban_id":78') } : { ...r },
  );
  const banIdReport = await verifyEvidenceChain({ evidenceChain: tamperBanId });
  assert.equal(banIdReport.status, VERIFY_STATUS.BROKEN);
  assert.equal(banIdReport.brokenRecordId, 2);

  // 篡改外层 score
  const tamperScore = v2Chain.map((r) => (r.id === 2 ? { ...r, score: 99.0 } : { ...r }));
  const scoreReport = await verifyEvidenceChain({ evidenceChain: tamperScore });
  assert.equal(scoreReport.status, VERIFY_STATUS.BROKEN);
  assert.equal(scoreReport.brokenRecordId, 2);
});

test('向量 F：v1+v2 混合证据链逐条切换 7/8 元素载荷验真通过', async () => {
  const rec1 = {
    id: 1,
    at: 1735600010000,
    owner: 91001,
    category: 'SPEED',
    score: 35.0,
    verdict: 'OBSERVE',
    detail: '[1200.0,1000.0,false]',
    previous: GENESIS_HASH,
  };
  rec1.digest = await sha256Hex(buildForensicsBundlePayload(rec1));

  const rec2 = {
    id: 2,
    at: 1735600020000,
    owner: 91001,
    category: 'SPEED',
    score: 100.0,
    verdict: 'AUTO_SUSPEND',
    detail:
      '{"v":2,"observed":15000.0,"allowed":1000.0,"hard":true,"weight":100.0,"account":"mixed_01","ip":"198.51.100.2","ban_id":5}',
    previous: rec1.digest,
  };
  rec2.digest = await sha256Hex(buildForensicsBundlePayload(rec2));

  const report = await verifyEvidenceChain({ evidenceChain: [rec2, rec1] });
  assert.equal(report.status, VERIFY_STATUS.VERIFIED);
  assert.equal(report.checkedCount, 2);
  assert.deepEqual(report.parseWarnings, []);
  assert.equal(report.records[0].detailVersion, 1);
  assert.equal(report.records[1].detailVersion, 2);
  assert.equal(report.records[1].hard, true);
  assert.equal(report.records[1].banId, 5);
});

test('向量 G：ConsoleData SQLite 回退 v2 行准确还原 hard=true 并诚实标为 PARTIAL_DB_FALLBACK', async () => {
  const v2Fallback = [
    {
      id: 99,
      at: 1735600030000,
      owner: 92001,
      category: 'DAMAGE',
      score: 105.0,
      verdict: 'AUTO_SUSPEND',
      detail:
        '{"v":2,"observed":999999.0,"allowed":120000.0,"hard":true,"weight":105.0,"account":"burst_01","ip":"198.51.100.9","ban_id":12}',
      digest: 'e'.repeat(64),
    },
  ];
  const report = await verifyEvidenceChain(v2Fallback);
  assert.equal(report.status, VERIFY_STATUS.PARTIAL_DB_FALLBACK);
  assert.equal(report.sourceShape, SOURCE_SHAPES.SQLITE_FALLBACK);
  assert.deepEqual(report.parseWarnings, []);
  assert.equal(report.records[0].detailVersion, 2);
  assert.equal(report.records[0].observed, 999999);
  assert.equal(report.records[0].allowance, 120000);
  assert.equal(report.records[0].hard, true);
  assert.equal(report.records[0].weight, 105);
  assert.equal(report.records[0].account, 'burst_01');
  assert.equal(report.records[0].ip, '198.51.100.9');
  assert.equal(report.records[0].banId, 12);
});
