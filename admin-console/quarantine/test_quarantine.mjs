// 【职责】验证本地审计哈希链核心引擎与隔离台控制器的完整性、篡改精确定位、跨环境 SHA-256 一致性与 JSON 导出复验。
// 【上下游】直接导入 rehearsal_engine.js 与 quarantine.js；通过 `node admin-console/quarantine/test_quarantine.mjs` 独立执行。
// 【不变量】零外部依赖，全量覆盖 0..N-1 每条记录的 6 个字段篡改、删除、相邻交换与导出导入复验。
// 【修改指南】新增审计字段或错误码时需在此同步补充断言，禁止放宽既有篡改定位用例。

import assert from 'node:assert/strict';
import {
  AUDIT_ACTIONS,
  CHAIN_VERSION,
  GENESIS_HASH,
  VERIFY_ERROR_CODES,
  appendAuditEntry,
  canonicalJson,
  computeEntryHash,
  exportAuditChainJson,
  parseAuditChainJson,
  sha256Hex,
  sha256Node,
  sha256WebCrypto,
  verifyAuditChain,
  verifyAuditChainJson,
} from './rehearsal_engine.js';
import { createQuarantineWorkbench } from './quarantine.js';

function deepClone(value) {
  return JSON.parse(JSON.stringify(value));
}

async function buildSampleAuditChain() {
  const entries = [];
  await appendAuditEntry(entries, {
    actionPayload: { action: AUDIT_ACTIONS.REHEARSAL_RUN, target: 'acct-9001', dry_run: true },
    operator: 'ops_zhang',
    reviewer: '',
    tsUtc: '2026-12-30T01:00:00.000Z',
  });
  await appendAuditEntry(entries, {
    actionPayload: { action: AUDIT_ACTIONS.TICKET_SUBMITTED, ticket_id: 'Q-1001', scope: ['freeze', 'kick'] },
    operator: 'ops_zhang',
    reviewer: '',
    tsUtc: '2026-12-30T01:02:00.000Z',
  });
  await appendAuditEntry(entries, {
    actionPayload: { action: AUDIT_ACTIONS.TICKET_REJECTED, ticket_id: 'Q-1001', reason: '缺少影响范围说明' },
    operator: 'ops_zhang',
    reviewer: 'sec_li',
    tsUtc: '2026-12-30T01:03:30.000Z',
  });
  await appendAuditEntry(entries, {
    actionPayload: { action: AUDIT_ACTIONS.VIOLATION_BLOCKED, rule: 'SELF_APPROVAL_DENIED', ticket_id: 'Q-1002' },
    operator: 'ops_zhang',
    reviewer: 'ops_zhang',
    tsUtc: '2026-12-30T01:04:10.000Z',
  });
  await appendAuditEntry(entries, {
    actionPayload: { action: AUDIT_ACTIONS.TICKET_APPROVED, ticket_id: 'Q-1002', approval_note: '双人复核通过' },
    operator: 'ops_zhang',
    reviewer: 'sec_li',
    tsUtc: '2026-12-30T01:05:00.000Z',
  });
  await appendAuditEntry(entries, {
    actionPayload: { action: AUDIT_ACTIONS.PACKAGE_EXPORTED, ticket_id: 'Q-1002', bundle: 'quarantine-Q-1002.zip' },
    operator: 'ops_zhang',
    reviewer: 'sec_li',
    tsUtc: '2026-12-30T01:06:00.000Z',
  });
  return entries;
}

async function testGenesisAndValidChain() {
  assert.equal(GENESIS_HASH, '0'.repeat(64));
  const emptyReport = await verifyAuditChain([]);
  assert.equal(emptyReport.valid, true);
  assert.equal(emptyReport.total, 0);
  assert.equal(emptyReport.first_corrupted_index, null);
  assert.deepEqual(emptyReport.errors, []);

  const entries = await buildSampleAuditChain();
  assert.equal(entries.length, 6);
  assert.equal(entries[0].prev_hash, GENESIS_HASH);

  for (let i = 0; i < entries.length; i += 1) {
    const entry = entries[i];
    assert.deepEqual(
      Object.keys(entry).sort(),
      ['action_payload', 'entry_hash', 'operator', 'prev_hash', 'reviewer', 'seq', 'ts_utc']
    );
    assert.equal(entry.seq, i + 1);
    assert.match(entry.entry_hash, /^[0-9a-f]{64}$/);
  }

  const report = await verifyAuditChain(entries);
  assert.equal(report.valid, true);
  assert.equal(report.total, entries.length);
  assert.equal(report.first_corrupted_index, null);
  assert.equal(report.tail_hash, entries[entries.length - 1].entry_hash);
  assert.deepEqual(report.errors, []);
}

async function testCanonicalJsonAndCrossEnvSha256() {
  const left = { z: 1, a: { d: true, b: [3, 2, 1] }, m: '中文载荷' };
  const right = { m: '中文载荷', a: { b: [3, 2, 1], d: true }, z: 1 };
  assert.equal(canonicalJson(left), canonicalJson(right));

  const samples = [
    '',
    'hello-audit-chain',
    '中文双人复核审计载荷-2026',
    canonicalJson({
      seq: 1,
      prev_hash: GENESIS_HASH,
      action_payload: left,
      operator: 'ops_zhang',
      reviewer: 'sec_li',
      ts_utc: '2026-12-30T01:00:00.000Z',
    }),
  ];

  for (const sample of samples) {
    const nodeDigest = await sha256Node(sample);
    const webDigest = await sha256WebCrypto(sample);
    const autoDigest = await sha256Hex(sample);
    assert.equal(nodeDigest, webDigest);
    assert.equal(autoDigest, nodeDigest);
    assert.match(nodeDigest, /^[0-9a-f]{64}$/);
  }

  const entryA = {
    seq: 1,
    prev_hash: GENESIS_HASH,
    action_payload: left,
    operator: 'ops_a',
    reviewer: 'rev_b',
    ts_utc: '2026-12-30T02:00:00.000Z',
  };
  const entryB = {
    ts_utc: '2026-12-30T02:00:00.000Z',
    reviewer: 'rev_b',
    operator: 'ops_a',
    action_payload: right,
    prev_hash: GENESIS_HASH,
    seq: 1,
  };
  assert.equal(await computeEntryHash(entryA), await computeEntryHash(entryB));
}

function mutateField(entry, field) {
  if (field === 'action_payload') {
    entry.action_payload = { ...entry.action_payload, tampered: true };
  } else if (field === 'operator') {
    entry.operator = `${entry.operator}_tampered`;
  } else if (field === 'reviewer') {
    entry.reviewer = `${entry.reviewer}_tampered`;
  } else if (field === 'ts_utc') {
    entry.ts_utc = '2026-12-30T23:59:59.999Z';
  } else if (field === 'prev_hash') {
    entry.prev_hash = entry.prev_hash.startsWith('f') ? 'a'.repeat(64) : 'f'.repeat(64);
  } else if (field === 'entry_hash') {
    entry.entry_hash = entry.entry_hash.startsWith('e') ? 'b'.repeat(64) : 'e'.repeat(64);
  }
}

async function testExhaustiveSingleFieldTampering() {
  const baseline = await buildSampleAuditChain();
  const fields = ['action_payload', 'operator', 'reviewer', 'ts_utc', 'prev_hash', 'entry_hash'];

  for (let i = 0; i < baseline.length; i += 1) {
    for (const field of fields) {
      const tampered = deepClone(baseline);
      mutateField(tampered[i], field);
      const report = await verifyAuditChain(tampered);

      assert.equal(report.valid, false, `Expected invalid when tampering index=${i} field=${field}`);
      assert.equal(
        report.first_corrupted_index,
        i,
        `Expected first_corrupted_index=${i} for field=${field}, got ${report.first_corrupted_index}`
      );
      const codesAtIndex = report.errors.filter((e) => e.index === i).map((e) => e.code);
      if (field === 'prev_hash') {
        assert.ok(codesAtIndex.includes(VERIFY_ERROR_CODES.PREV_HASH_MISMATCH));
      } else {
        assert.ok(codesAtIndex.includes(VERIFY_ERROR_CODES.ENTRY_HASH_MISMATCH));
      }
    }
  }
}

async function testDeletionAndAdjacentSwapDetection() {
  const baseline = await buildSampleAuditChain();

  for (let removeIdx = 1; removeIdx < baseline.length - 1; removeIdx += 1) {
    const deleted = deepClone(baseline);
    deleted.splice(removeIdx, 1);
    const report = await verifyAuditChain(deleted);
    assert.equal(report.valid, false);
    assert.equal(report.first_corrupted_index, removeIdx);
    const codes = report.errors.filter((e) => e.index === removeIdx).map((e) => e.code);
    assert.ok(codes.includes(VERIFY_ERROR_CODES.SEQ_MISMATCH));
    assert.ok(codes.includes(VERIFY_ERROR_CODES.PREV_HASH_MISMATCH));
  }

  for (let swapIdx = 0; swapIdx < baseline.length - 1; swapIdx += 1) {
    const swapped = deepClone(baseline);
    const tmp = swapped[swapIdx];
    swapped[swapIdx] = swapped[swapIdx + 1];
    swapped[swapIdx + 1] = tmp;

    const report = await verifyAuditChain(swapped);
    assert.equal(report.valid, false);
    assert.equal(report.first_corrupted_index, swapIdx);
    const codes = report.errors.filter((e) => e.index === swapIdx).map((e) => e.code);
    assert.ok(codes.includes(VERIFY_ERROR_CODES.SEQ_MISMATCH));
    assert.ok(codes.includes(VERIFY_ERROR_CODES.PREV_HASH_MISMATCH));
  }
}

async function testExportAndOfflineReimportVerification() {
  const baseline = await buildSampleAuditChain();
  const exportedJson = exportAuditChainJson(baseline, {
    exportedAtUtc: '2026-12-30T01:10:00.000Z',
  });
  const parsed = parseAuditChainJson(exportedJson);
  assert.equal(parsed.chain_version, CHAIN_VERSION);
  assert.equal(parsed.genesis_hash, GENESIS_HASH);
  assert.equal(parsed.total_entries, baseline.length);
  assert.equal(parsed.entries.length, baseline.length);

  const directReport = await verifyAuditChain(baseline);
  const reimportedReport = await verifyAuditChainJson(exportedJson);
  assert.equal(reimportedReport.valid, directReport.valid);
  assert.equal(reimportedReport.total, directReport.total);
  assert.equal(reimportedReport.first_corrupted_index, directReport.first_corrupted_index);
  assert.equal(reimportedReport.tail_hash, directReport.tail_hash);
  assert.deepEqual(reimportedReport.errors, directReport.errors);

  const tamperedDoc = deepClone(parsed);
  tamperedDoc.entries[2].reviewer = 'evil_reviewer';
  const tamperedReport = await verifyAuditChainJson(JSON.stringify(tamperedDoc));
  assert.equal(tamperedReport.valid, false);
  assert.equal(tamperedReport.first_corrupted_index, 2);

  const badGenesisDoc = deepClone(parsed);
  badGenesisDoc.genesis_hash = '1'.repeat(64);
  const badGenesisReport = await verifyAuditChainJson(JSON.stringify(badGenesisDoc));
  assert.equal(badGenesisReport.valid, false);
  assert.equal(badGenesisReport.first_corrupted_index, 0);
  assert.equal(badGenesisReport.errors[0].code, VERIFY_ERROR_CODES.GENESIS_HASH_MISMATCH);
}

async function testQuarantineWorkbenchFlow() {
  let exportedPayload = null;
  let step = 0;
  const workbench = createQuarantineWorkbench({
    nowUtc: () => `2026-12-30T03:00:0${step++}.000Z`,
    downloadHandler: (jsonText, filename) => {
      exportedPayload = { jsonText, filename };
    },
  });

  await workbench.recordRehearsal({ target: 'acct-77' }, { operator: 'ops_a' });
  await workbench.recordTicketSubmitted({ ticket_id: 'T-77' }, { operator: 'ops_a' });
  await workbench.recordTicketRejected({ ticket_id: 'T-77', reason: 'retry' }, { operator: 'ops_a', reviewer: 'rev_b' });
  await workbench.recordViolationBlocked({ rule: 'DUAL_CONTROL' }, { operator: 'ops_a', reviewer: 'ops_a' });
  await workbench.recordTicketApproved({ ticket_id: 'T-77' }, { operator: 'ops_a', reviewer: 'rev_b' });
  await workbench.recordPackageExported({ ticket_id: 'T-77' }, { operator: 'ops_a', reviewer: 'rev_b' });

  const { report, summary } = await workbench.verifyChain();
  assert.equal(report.valid, true);
  assert.equal(report.total, 6);
  assert.equal(summary.ok, true);

  workbench.exportChainJson({ filename: 'audit-t77.json' });
  assert.ok(exportedPayload !== null);
  assert.equal(exportedPayload.filename, 'audit-t77.json');

  const offlineCheck = await workbench.verifyImportedJson(exportedPayload.jsonText);
  assert.equal(offlineCheck.report.valid, true);
  assert.equal(offlineCheck.summary.ok, true);
}

async function runAllTests() {
  const tests = [
    ['testGenesisAndValidChain', testGenesisAndValidChain],
    ['testCanonicalJsonAndCrossEnvSha256', testCanonicalJsonAndCrossEnvSha256],
    ['testExhaustiveSingleFieldTampering', testExhaustiveSingleFieldTampering],
    ['testDeletionAndAdjacentSwapDetection', testDeletionAndAdjacentSwapDetection],
    ['testExportAndOfflineReimportVerification', testExportAndOfflineReimportVerification],
    ['testQuarantineWorkbenchFlow', testQuarantineWorkbenchFlow],
  ];

  for (const [name, fn] of tests) {
    await fn();
    console.log(`PASS ${name}`);
  }
  console.log(`ALL ${tests.length} TEST SUITES PASSED`);
}

await runAllTests();
