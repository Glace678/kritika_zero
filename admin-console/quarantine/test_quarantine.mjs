// 【职责】黑金应急隔离台全量零依赖自动化回归套件：覆盖静态/目录门禁、DOM 绑定、BigInt+跨环境 SHA-256、三类预案与万笔 O(N) 复式账本压测、Maker-Checker 强状态机防重放及 6 字段审计链篡改定位。
// 【上下游】直接导入同目录 rehearsal_engine.js 与 quarantine.js；通过 `node admin-console/quarantine/test_quarantine.mjs` 独立运行。
// 【线程/不变量】单进程确定性执行，零外部依赖、零网络访问、零数据库写入；万笔复式账本中位耗时 <= 200 ms 且与暴力基准 100% 守恒一致。
// 【修改后的验证入口】node admin-console/quarantine/test_quarantine.mjs

import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { performance } from 'node:perf_hooks';
import { fileURLToPath } from 'node:url';

import {
  AUDIT_ACTIONS,
  CHAIN_VERSION,
  DEFAULT_MODE,
  ERROR_CODES,
  GENESIS_HASH,
  OPERATOR_ROLES,
  QuarantineError,
  SUPPORTED_CHANNELS,
  TICKET_STATES,
  VERIFY_ERROR_CODES,
  appendAuditEntry,
  approveTicket,
  buildSampleIncidentSnapshot,
  canonicalJson,
  computeEntryHash,
  computePayloadSha256,
  createDraftTicket,
  createRehearsalSession,
  deepClone,
  exportAuditChainJson,
  exportSignedPackage,
  parseAuditChainJson,
  rehearseAssetQuarantine,
  rehearseCircuitBreaker,
  rehearsePointInTimeRollback,
  rejectTicket,
  runQuarantineRehearsal,
  sha256FallbackHex,
  sha256Hex,
  sha256Node,
  sha256WebCrypto,
  submitTicket,
  verifyAuditChain,
  verifyAuditChainJson,
} from './rehearsal_engine.js';

import {
  REQUIRED_DOM_IDS,
  createQuarantineController,
  createQuarantineWorkbench,
} from './quarantine.js';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
let passedCount = 0;

async function runCase(name, fn) {
  await fn();
  passedCount += 1;
  console.log(`[PASS] ${name}`);
}

function assertQuarantineError(error, expectedCode) {
  assert.ok(error instanceof QuarantineError, `应抛出 QuarantineError，实际为 ${error}`);
  assert.equal(error.code, expectedCode);
  return true;
}

// ---------- 1. 目录收敛、静态安全审计与 DOM 100% 绑定检查 ----------

async function testDirectoryStaticAuditAndDomBinding() {
  const session = createRehearsalSession();
  assert.equal(session.mode, DEFAULT_MODE);
  assert.equal(session.readOnly, true);
  assert.equal(session.allowProductionWrites, false);
  assert.equal(Object.isFrozen(session), true);

  const expectedFiles = [
    'index.html',
    'quarantine.css',
    'quarantine.js',
    'rehearsal_engine.js',
    'test_quarantine.mjs',
  ].sort();
  const actualFiles = fs.readdirSync(__dirname).sort();
  assert.deepEqual(actualFiles, expectedFiles, `目录应精确收敛为 5 个标准文件，实际: ${actualFiles.join(', ')}`);

  for (const file of expectedFiles) {
    const content = fs.readFileSync(path.join(__dirname, file), 'utf8');
    assert.ok(content.trim().length > 0, `交付文件为空: ${file}`);
    if (file !== 'test_quarantine.mjs') {
      assert.equal(content.includes('/api/gm'), false, `${file} 禁止包含 /api/gm 写接口`);
      assert.equal(content.includes('jdbc:sqlite'), false, `${file} 禁止直连 SQLite`);
      assert.equal(/\bfetch\s*\(/.test(content), false, `${file} 禁止发起网络 fetch`);
    }
  }

  const engineSrc = fs.readFileSync(path.join(__dirname, 'rehearsal_engine.js'), 'utf8');
  assert.equal(/\brequire\s*\(/.test(engineSrc), false, 'rehearsal_engine.js 禁止包含 CommonJS require(');
  assert.equal(engineSrc.includes('module.exports'), false, 'rehearsal_engine.js 禁止包含 module.exports');

  const html = fs.readFileSync(path.join(__dirname, 'index.html'), 'utf8');
  const htmlIds = [...html.matchAll(/\bid="([^"]+)"/g)].map((m) => m[1]);
  assert.ok(htmlIds.length >= 43, `index.html 至少包含 43 个 DOM 节点，实际 ${htmlIds.length}`);
  const boundSet = new Set(REQUIRED_DOM_IDS);
  const missingIds = htmlIds.filter((id) => !boundSet.has(id));
  assert.deepEqual(missingIds, [], `quarantine.js 存在未绑定的 DOM ID: ${missingIds.join(', ')}`);
}

// ---------- 2. 跨环境 SHA-256 与 BigInt 规范化 JSON 一致性 ----------

async function testCanonicalJsonBigIntAndCrossEnvSha256() {
  const left = { z: 1, a: { d: true, b: [3, 2, 1] }, m: '中文载荷', safeBig: 12345n, hugeBig: 9007199254741090n };
  const right = { hugeBig: '9007199254741090', safeBig: 12345, m: '中文载荷', a: { b: [3, 2, 1], d: true }, z: 1 };
  assert.equal(canonicalJson(left), canonicalJson(right));
  assert.equal(await computePayloadSha256(left), await computePayloadSha256(right));

  const samples = [
    '',
    'DRY-RUN REHEARSAL',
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
    const expected = crypto.createHash('sha256').update(sample, 'utf8').digest('hex');
    const nodeDigest = await sha256Node(sample);
    const webDigest = await sha256WebCrypto(sample);
    const fallbackDigest = sha256FallbackHex(sample);
    const autoDigest = await sha256Hex(sample);
    assert.equal(nodeDigest, expected);
    assert.equal(webDigest, expected);
    assert.equal(fallbackDigest, expected);
    assert.equal(autoDigest, expected);
    assert.match(autoDigest, /^[0-9a-f]{64}$/);
  }
}

// ---------- 3. PR #1477 三类应急预案（UI 快照格式）与万笔 UI 回滚 ----------

async function testThreeUiEmergencyPlans() {
  const snapshot = buildSampleIncidentSnapshot();

  const breaker = rehearseCircuitBreaker(snapshot, {
    channels: SUPPORTED_CHANNELS,
    scope: 'Realm-01',
    durationMinutes: 90,
  });
  assert.equal(breaker.mode, DEFAULT_MODE);
  assert.equal(breaker.frozenChannels.length, 3);
  assert.equal(breaker.summary.affectedTxCount, 5);
  assert.equal(breaker.summary.blockedGold, 100900000);
  assert.ok(breaker.releaseConditions.length >= 3);

  const quarantine = rehearseAssetQuarantine(snapshot, { maxHops: 3 });
  assert.equal(quarantine.mode, DEFAULT_MODE);
  assert.equal(quarantine.freezeBatches.length, 5);
  assert.equal(quarantine.innocentCompensations.length, 2);
  assert.equal(quarantine.summary.totalCompensateGold, 30900000);
  assert.equal(quarantine.summary.totalCompensateDiamonds, 500);

  const rollback = rehearsePointInTimeRollback(snapshot, {
    targetTimestamp: '2026-12-30T10:02:00.000Z',
  });
  assert.equal(rollback.mode, DEFAULT_MODE);
  assert.equal(rollback.revertedTxCount, 4);
  assert.equal(rollback.summary.affectedCharactersCount, 7);
  assert.equal(rollback.summary.totalGoldDelta, 70900000);
  assert.equal(rollback.summary.totalDiamondDelta, 5500);
  assert.equal(rollback.itemFlows.length, 4);
}

// ---------- 4. PR #1475 万笔复式账本 O(N) 压测与暴力基准 100% 守恒对照 ----------

function emitDoubleEntry(rows, singleRows, txId, pairNo, ts, src, sink, asset, uid, amount, opcode, extra = {}) {
  const base = {
    tx_id: txId, pair_no: pairNo, timestamp_ms: ts,
    source_account: src, sink_account: sink,
    asset_type: asset, item_uid: uid, reason_opcode: opcode,
    ...extra,
  };
  rows.push({ ...base, delta_amount: -amount, side: -1, balance_after: 0 });
  rows.push({ ...base, delta_amount: amount, side: 1, balance_after: amount });
  singleRows.push({ ...base, delta_amount: amount });
}

function buildDeterministic10kFixture() {
  const doubleRows = [];
  const singleRows = [];
  const uidSplits = [];
  const t0 = 1735600000000;
  const incidentStartMs = t0 + 100000;
  const rollbackAtMs = t0 + 500000;
  let txId = 1;

  for (let i = 0; i < 1000; i += 1) {
    const a = `character:${1000 + (i % 80)}`;
    const b = `character:${1000 + ((i + 1) % 80)}`;
    emitDoubleEntry(doubleRows, singleRows, txId++, 1, t0 + i * 50, a, b, 'GOLD', 0, 500 + (i % 50), 0x5005);
  }

  const rootUid = (0x6000000000000000n | 100n).toString();
  const childUidA = (0x6000000000000000n | 101n).toString();
  const childUidB = (0x6000000000000000n | 102n).toString();
  const grandChildUid = (0x6000000000000000n | 103n).toString();
  uidSplits.push(
    { child_uid: childUidA, parent_uid: rootUid, tx_id: 101, units: 4 },
    { child_uid: childUidB, parent_uid: rootUid, tx_id: 102, units: 4 },
    { child_uid: grandChildUid, parent_uid: childUidA, tx_id: 103, units: 2 },
  );

  for (let i = 0; i < 40; i += 1) {
    const ts = incidentStartMs + 1000 + i * 100;
    const accomplice = `character:${9100 + (i % 5)}`;
    const channel = i % 2 === 0 ? 'P2P_TRADE' : 'GUILD_STORAGE';
    const sink = channel === 'GUILD_STORAGE' ? 'guild_storage:77' : accomplice;
    emitDoubleEntry(doubleRows, singleRows, txId++, 1, ts, 'character:9001', sink, 'GOLD', 0, 10000, 0x5005, { channel, price_ratio: 0.2 });
    if (channel === 'GUILD_STORAGE') {
      emitDoubleEntry(doubleRows, singleRows, txId++, 1, ts + 10, 'guild_storage:77', accomplice, 'GOLD', 0, 8000, 0x5005, { channel: 'GUILD_STORAGE', price_ratio: 0.1 });
    }
  }

  for (let i = 0; i < 100; i += 1) {
    const ts = incidentStartMs + 20000 + i * 500;
    const buyer = i < 50 ? 'character:9001' : `character:${9100 + (i % 5)}`;
    const seller = `character:${3000 + (i % 50)}`;
    emitDoubleEntry(doubleRows, singleRows, txId++, 1, ts, buyer, seller, 'GOLD', 0, 1900, 0x3356, { price_ratio: 1.0 });
    emitDoubleEntry(doubleRows, singleRows, txId++, 2, ts, buyer, 'system:auction_fee', 'GOLD', 0, 100, 0x3356);
  }

  for (let i = 0; i < 20; i += 1) {
    const ts = incidentStartMs + 90000 + i * 200;
    const escrow = `trade:${500 + i}`;
    const partner = `character:${3100 + i}`;
    emitDoubleEntry(doubleRows, singleRows, txId++, 1, ts, 'character:9002', escrow, 'DIA', 0, 1000, 0x5005);
    emitDoubleEntry(doubleRows, singleRows, txId++, 2, ts + 1, escrow, partner, 'DIA', 0, 950, 0x5005, { price_ratio: 1.0 });
    emitDoubleEntry(doubleRows, singleRows, txId++, 3, ts + 2, escrow, 'system:trade_fee', 'DIA', 0, 50, 0x5005);
  }

  emitDoubleEntry(doubleRows, singleRows, txId++, 1, incidentStartMs + 110000, 'character:9001', 'system:enhance_sink', 'GOLD', 0, 15000, 0x4001);
  emitDoubleEntry(doubleRows, singleRows, txId++, 1, incidentStartMs + 120000, 'character:9001', 'auction:801', 'ITEM:Material_Core', rootUid, 8, 0x7373);
  emitDoubleEntry(doubleRows, singleRows, txId++, 1, incidentStartMs + 120500, 'auction:801', 'character:3000', 'ITEM:Material_Core', childUidB, 4, 0x3356, { price_ratio: 1.0 });
  emitDoubleEntry(doubleRows, singleRows, txId++, 1, incidentStartMs + 121000, 'character:9001', 'character:3001', 'ITEM:Material_Core', grandChildUid, 2, 0x5005, { price_ratio: 0.95 });

  let seq = 0;
  while (singleRows.length < 10000) {
    const isAfterRollback = seq % 3 === 0;
    const ts = isAfterRollback ? rollbackAtMs + 1000 + seq * 10 : incidentStartMs + 130000 + seq * 10;
    const src = `character:${5000 + (seq % 200)}`;
    const sink = `character:${5000 + ((seq + 7) % 200)}`;
    if (seq % 25 === 0) {
      emitDoubleEntry(doubleRows, singleRows, txId++, 1, ts, src, sink, 'ITEM:Material_Ore', String(800000 + seq), 3, 0x5005);
    } else if (seq % 10 === 0) {
      emitDoubleEntry(doubleRows, singleRows, txId++, 1, ts, src, sink, 'DIA', 0, 20 + (seq % 15), 0x5005);
    } else {
      emitDoubleEntry(doubleRows, singleRows, txId++, 1, ts, src, sink, 'GOLD', 0, 300 + (seq % 100), 0x5005);
    }
    seq += 1;
  }

  const seeds = {
    seed_accounts: ['character:9001', 'character:9002'],
    known_malicious_accounts: ['character:9003'],
    seed_item_uids: [rootUid],
  };
  return {
    doubleSnapshot: { journal: doubleRows, uid_splits: uidSplits, seeds },
    singleSnapshot: { journal: singleRows, uid_splits: uidSplits, seeds },
    options: { incident_start_ms: incidentStartMs, rollback_at_ms: rollbackAtMs },
    expectedSplitUids: [rootUid, childUidA, childUidB, grandChildUid].sort(),
  };
}

function bruteForceOracle(singleRows, uidSplits, seeds, options) {
  const entries = [...singleRows].sort((a, b) => a.timestamp_ms - b.timestamp_ms || a.tx_id - b.tx_id || a.pair_no - b.pair_no);
  const seedSet = new Set(seeds.seed_accounts);
  const malSet = new Set([...seeds.seed_accounts, ...seeds.known_malicious_accounts]);
  const bfSet = new Set();
  const goldBal = new Map();
  const diaBal = new Map();
  const taintedUids = new Set(seeds.seed_item_uids.map(String));
  const itemHolders = new Map();

  let changed = true;
  while (changed) {
    changed = false;
    for (const s of uidSplits) {
      if (taintedUids.has(String(s.parent_uid)) && !taintedUids.has(String(s.child_uid))) {
        taintedUids.add(String(s.child_uid));
        changed = true;
      }
    }
  }

  let goldOutflow = 0n; let goldFee = 0n; let goldUnrec = 0n;
  let diaOutflow = 0n; let diaFee = 0n; let diaUnrec = 0n;
  for (const e of entries) {
    if (e.timestamp_ms < options.incident_start_ms) { continue; }
    const amt = BigInt(e.delta_amount);
    if (e.asset_type === 'GOLD' || e.asset_type === 'DIA') {
      const bal = e.asset_type === 'GOLD' ? goldBal : diaBal;
      const held = bal.get(e.source_account) || 0n;
      let moved = 0n;
      if (seedSet.has(e.source_account)) {
        const reused = amt < held ? amt : held;
        bal.set(e.source_account, held - reused);
        if (e.asset_type === 'GOLD') { goldOutflow += amt - reused; } else { diaOutflow += amt - reused; }
        moved = amt;
      } else if (held > 0n) {
        moved = amt < held ? amt : held;
        bal.set(e.source_account, held - moved);
      }
      if (moved > 0n) {
        if (e.sink_account.startsWith('system:')) {
          const isFee = e.sink_account.endsWith('_fee') || e.sink_account.endsWith('_tax');
          if (e.asset_type === 'GOLD') { if (isFee) { goldFee += moved; } else { goldUnrec += moved; } }
          else if (isFee) { diaFee += moved; } else { diaUnrec += moved; }
        } else {
          bal.set(e.sink_account, (bal.get(e.sink_account) || 0n) + moved);
          if (e.sink_account.startsWith('character:')) {
            if (typeof e.price_ratio === 'number' && e.price_ratio < 0.5) { malSet.add(e.sink_account); }
            else if (!malSet.has(e.sink_account)) { bfSet.add(e.sink_account); }
          }
        }
      }
    } else if (e.asset_type.startsWith('ITEM:') && (seedSet.has(e.source_account) || taintedUids.has(String(e.item_uid)))) {
      taintedUids.add(String(e.item_uid));
      itemHolders.set(String(e.item_uid), e.sink_account);
      if (e.sink_account.startsWith('character:')) {
        if (typeof e.price_ratio === 'number' && e.price_ratio < 0.5) { malSet.add(e.sink_account); }
        else if (!malSet.has(e.sink_account)) { bfSet.add(e.sink_account); }
      }
    }
  }

  let bfChars = 0; let bfGold = 0n; let bfDia = 0n;
  for (const acc of bfSet) {
    if (malSet.has(acc)) { continue; }
    const g = goldBal.get(acc) || 0n;
    const d = diaBal.get(acc) || 0n;
    const hasItem = [...itemHolders.values()].includes(acc);
    if (g > 0n || d > 0n || hasItem) { bfChars += 1; bfGold += g; bfDia += d; }
  }

  const rbChars = new Map();
  let itemFlows = 0;
  for (const e of entries) {
    if (e.timestamp_ms <= options.rollback_at_ms) { continue; }
    const amt = BigInt(e.delta_amount);
    if (e.asset_type === 'GOLD' || e.asset_type === 'DIA') {
      if (e.source_account.startsWith('character:')) {
        const rec = rbChars.get(e.source_account) || { g: 0n, d: 0n, item: 0 };
        if (e.asset_type === 'GOLD') { rec.g -= amt; } else { rec.d -= amt; }
        rbChars.set(e.source_account, rec);
      }
      if (e.sink_account.startsWith('character:')) {
        const rec = rbChars.get(e.sink_account) || { g: 0n, d: 0n, item: 0 };
        if (e.asset_type === 'GOLD') { rec.g += amt; } else { rec.d += amt; }
        rbChars.set(e.sink_account, rec);
      }
    } else if (e.asset_type.startsWith('ITEM:')) {
      itemFlows += 1;
      if (e.source_account.startsWith('character:')) {
        const rec = rbChars.get(e.source_account) || { g: 0n, d: 0n, item: 0 };
        rec.item += 1; rbChars.set(e.source_account, rec);
      }
      if (e.sink_account.startsWith('character:')) {
        const rec = rbChars.get(e.sink_account) || { g: 0n, d: 0n, item: 0 };
        rec.item += 1; rbChars.set(e.sink_account, rec);
      }
    }
  }

  let affected = 0; let goldPos = 0n; let goldNeg = 0n; let diaPos = 0n; let diaNeg = 0n;
  for (const rec of rbChars.values()) {
    if (rec.g === 0n && rec.d === 0n && rec.item === 0) { continue; }
    affected += 1;
    if (rec.g > 0n) { goldPos += rec.g; } else { goldNeg += rec.g; }
    if (rec.d > 0n) { diaPos += rec.d; } else { diaNeg += rec.d; }
  }
  return {
    bfChars, bfGold: Number(bfGold), bfDia: Number(bfDia), taintedUids: [...taintedUids].sort(),
    goldOutflow: Number(goldOutflow), goldFee: Number(goldFee), goldUnrec: Number(goldUnrec),
    diaOutflow: Number(diaOutflow), diaFee: Number(diaFee), diaUnrec: Number(diaUnrec),
    rollbackAffected: affected, rollbackGoldPos: Number(goldPos), rollbackGoldNeg: Number(goldNeg),
    rollbackDiaPos: Number(diaPos), rollbackDiaNeg: Number(diaNeg), rollbackItemFlows: itemFlows,
  };
}

async function test10kDoubleEntryBenchmarkAndEdgeCases() {
  const fixture = buildDeterministic10kFixture();
  assert.equal(fixture.singleSnapshot.journal.length, 10000);
  assert.equal(fixture.doubleSnapshot.journal.length, 20000);

  const oracle = bruteForceOracle(
    fixture.singleSnapshot.journal,
    fixture.singleSnapshot.uid_splits,
    fixture.singleSnapshot.seeds,
    fixture.options
  );

  const timings = [];
  let result = null;
  for (let run = 0; run < 15; run += 1) {
    const start = performance.now();
    result = runQuarantineRehearsal(fixture.doubleSnapshot, fixture.options);
    timings.push(performance.now() - start);
  }
  timings.sort((a, b) => a - b);
  const medianMs = timings[Math.floor(timings.length / 2)];
  assert.ok(medianMs <= 200, `10,000 笔双分录回滚中位耗时 ${medianMs.toFixed(2)} ms 超过 200 ms 门禁`);

  const singleResult = runQuarantineRehearsal(fixture.singleSnapshot, fixture.options);
  assert.equal(result.input_summary.normalized_transfers, 10000);
  assert.equal(result.input_summary.deduplicated_debit_rows, 10000);
  assert.deepEqual(result.quarantine_and_compensation, singleResult.quarantine_and_compensation);
  assert.deepEqual(result.point_in_time_rollback, singleResult.point_in_time_rollback);
  assert.deepEqual(result.circuit_breaker_recommendations, singleResult.circuit_breaker_recommendations);

  const q = result.quarantine_and_compensation;
  assert.equal(q.summary.bona_fide_character_count, oracle.bfChars);
  assert.equal(q.summary.bona_fide_character_count, 70);
  assert.equal(q.summary.bona_fide_compensation_gold_total, oracle.bfGold);
  assert.equal(q.summary.bona_fide_compensation_gold_total, 190000);
  assert.equal(q.summary.bona_fide_compensation_dia_total, oracle.bfDia);
  assert.equal(q.summary.bona_fide_compensation_dia_total, 19000);
  assert.deepEqual(q.tainted_item_uids, oracle.taintedUids);
  assert.deepEqual(q.tainted_item_uids, fixture.expectedSplitUids);
  assert.equal(q.conservation.gold.balanced, true);
  assert.equal(q.conservation.dia.balanced, true);
  assert.equal(q.conservation.gold.total_outflow, oracle.goldOutflow);
  assert.equal(q.conservation.gold.total_system_fee, oracle.goldFee);
  assert.equal(q.conservation.gold.total_unrecovered, oracle.goldUnrec);
  assert.equal(q.conservation.dia.total_outflow, oracle.diaOutflow);
  assert.equal(q.conservation.dia.total_system_fee, oracle.diaFee);

  const rb = result.point_in_time_rollback;
  assert.equal(rb.affected_characters, oracle.rollbackAffected);
  assert.equal(rb.gold_delta_total.positive, oracle.rollbackGoldPos);
  assert.equal(rb.gold_delta_total.negative, oracle.rollbackGoldNeg);
  assert.equal(rb.dia_delta_total.positive, oracle.rollbackDiaPos);
  assert.equal(rb.dia_delta_total.negative, oracle.rollbackDiaNeg);
  assert.equal(rb.item_flow_count, oracle.rollbackItemFlows);
  assert.deepEqual(result.circuit_breaker_recommendations.map((c) => c.channel).sort(), ['AUCTION_HOUSE', 'GUILD_STORAGE', 'P2P_TRADE']);

  // Edge cases: float guard, accomplice promotion, cycle-safe lineage & BigInt overflow
  assert.throws(() => runQuarantineRehearsal({
    journal: [{ tx_id: 1, pair_no: 1, timestamp_ms: 100, source_account: 'character:1', sink_account: 'character:2', asset_type: 'GOLD', item_uid: 0, delta_amount: 12.5, side: 1 }],
  }), TypeError);

  const promoRes = runQuarantineRehearsal({
    journal: [
      { tx_id: 1, pair_no: 1, timestamp_ms: 100, source_account: 'character:9001', sink_account: 'character:4001', asset_type: 'GOLD', item_uid: 0, delta_amount: 5000, reason_opcode: 0x3356, price_ratio: 1.0, side: 1 },
      { tx_id: 2, pair_no: 1, timestamp_ms: 200, source_account: 'character:9001', sink_account: 'character:4001', asset_type: 'GOLD', item_uid: 0, delta_amount: 5000, reason_opcode: 0x5005, price_ratio: 0.1, side: 1 },
    ],
    seeds: { seed_accounts: ['character:9001'] },
  }, { incident_start_ms: 0, rollback_at_ms: 0 });
  assert.equal(promoRes.quarantine_and_compensation.summary.bona_fide_character_count, 0);
  assert.equal(promoRes.quarantine_and_compensation.conservation.gold.malicious_frozen, 10000);
  assert.equal(promoRes.quarantine_and_compensation.conservation.gold.balanced, true);

  const cycleRes = runQuarantineRehearsal({
    journal: [
      { tx_id: 1, pair_no: 1, timestamp_ms: 100, source_account: 'character:9001', sink_account: 'character:4002', asset_type: 'ITEM:Sword', item_uid: '999', delta_amount: 1, side: 1 },
      { tx_id: 2, pair_no: 1, timestamp_ms: 101, source_account: 'character:9001', sink_account: 'character:4002', asset_type: 'GOLD', item_uid: 0, delta_amount: 9007199254740990, side: 1 },
      { tx_id: 3, pair_no: 1, timestamp_ms: 102, source_account: 'character:9001', sink_account: 'character:4002', asset_type: 'GOLD', item_uid: 0, delta_amount: 100, side: 1 },
    ],
    uid_splits: [{ child_uid: '999', parent_uid: '998' }, { child_uid: '998', parent_uid: '999' }],
    seeds: { seed_accounts: ['character:9001'] },
  }, { incident_start_ms: 0, rollback_at_ms: 0 });
  assert.equal(cycleRes.quarantine_and_compensation.conservation.gold.total_outflow, '9007199254741090');
  assert.equal(cycleRes.quarantine_and_compensation.conservation.gold.balanced, true);

  console.log(`       10k 复式账本中位耗时: ${medianMs.toFixed(2)} ms (<= 200 ms), 善意角色=${oracle.bfChars}, 赔付金币=${oracle.bfGold}`);
}

// ---------- 5. PR #1481 Maker-Checker 强状态机、RBAC、深冻结、防重放与自动审计 ----------

function sampleMakerPayload() {
  return {
    operation: 'BLACK_GOLD_CIRCUIT_BREAKER',
    scope: { zone: 'channel_01', target_accounts: ['acct_bad_01', 'acct_bad_02'], freeze_market: true },
    compensation: { currency: 'gold', amount: 500000n, overflow_check: 9007199254741090n },
    rollback_window_sec: 3600,
  };
}

async function testMakerCheckerFullFlowAndReplayGuard() {
  const controller = createQuarantineController({ now: () => '2026-12-30T12:00:00.000Z' });
  const payload = sampleMakerPayload();

  const draft = controller.createDraft({
    ticketId: 'QT-2026-0001',
    actionPayload: payload,
    makerId: 'gm_alice',
    makerRole: OPERATOR_ROLES.GM_OPERATOR,
    summary: '黑金熔断与临时隔离演练',
  });
  assert.equal(draft.state, TICKET_STATES.DRAFT);
  payload.compensation.amount = 99999999n;

  const submitted = await controller.submit('QT-2026-0001');
  assert.equal(submitted.state, TICKET_STATES.SUBMITTED);
  assert.match(submitted.payload_sha256, /^[0-9a-f]{64}$/);
  assert.equal(submitted.action_payload.compensation.amount, 500000);
  assert.equal(submitted.action_payload.compensation.overflow_check, '9007199254741090');

  // 深冻结验证：原地修改嵌套字段抛出 TypeError
  assert.throws(() => { submitted.action_payload.compensation.amount = 1; }, TypeError);
  assert.throws(() => { submitted.action_payload.scope.target_accounts.push('acct_innocent'); }, TypeError);

  const approved = await controller.approve('QT-2026-0001', {
    checkerId: 'gm_bob',
    checkerRole: OPERATOR_ROLES.SUPER_ADMIN,
    reason: '已核对涉事账号与赔付金额，确认离线执行',
    confirmedHash: submitted.payload_sha256,
  });
  assert.equal(approved.state, TICKET_STATES.APPROVED);

  const { ticket, signedPackage, serializedJson } = await controller.exportPackage('QT-2026-0001');
  assert.equal(ticket.state, TICKET_STATES.EXPORTED);
  assert.equal(signedPackage.offline_only, true);
  assert.equal(signedPackage.mode, DEFAULT_MODE);
  assert.equal(signedPackage.payload_sha256, submitted.payload_sha256);
  assert.equal(await computePayloadSha256(signedPackage.action_payload), signedPackage.payload_sha256);
  assert.equal(JSON.parse(serializedJson).payload_sha256, submitted.payload_sha256);

  // 一次性导出防重放：EXPORTED 状态不可再导出，且拿旧 APPROVED 对象或拷贝重放同样硬拒绝
  await assert.rejects(
    () => exportSignedPackage(ticket),
    (err) => assertQuarantineError(err, ERROR_CODES.INVALID_STATE_TRANSITION)
  );
  await assert.rejects(
    () => exportSignedPackage(approved),
    (err) => assertQuarantineError(err, ERROR_CODES.REPLAY_EXPORT_FORBIDDEN)
  );
  await assert.rejects(
    () => exportSignedPackage(deepClone(approved)),
    (err) => assertQuarantineError(err, ERROR_CODES.REPLAY_EXPORT_FORBIDDEN)
  );

  // 控制器自动写入 6 字段审计链且完好
  const chainReport = await controller.verifyAuditChain();
  assert.equal(chainReport.valid, true);
  assert.equal(chainReport.total, 3);
  const entries = controller.getAuditEntries();
  assert.equal(entries[0].action_payload.action, AUDIT_ACTIONS.TICKET_SUBMITTED);
  assert.equal(entries[1].action_payload.action, AUDIT_ACTIONS.TICKET_APPROVED);
  assert.equal(entries[1].operator, 'gm_alice');
  assert.equal(entries[1].reviewer, 'gm_bob');
  assert.equal(entries[2].action_payload.action, AUDIT_ACTIONS.PACKAGE_EXPORTED);
}

async function testMakerCheckerHardRejectionsAndRbac() {
  const controller = createQuarantineController();

  // VIEWER 越权发起
  assert.throws(
    () => controller.createDraft({
      ticketId: 'QT-VIEWER-01', actionPayload: sampleMakerPayload(),
      makerId: 'viewer_carol', makerRole: OPERATOR_ROLES.VIEWER,
    }),
    (err) => assertQuarantineError(err, ERROR_CODES.INSUFFICIENT_ROLE)
  );

  controller.createDraft({
    ticketId: 'QT-GUARD-01', actionPayload: sampleMakerPayload(),
    makerId: 'gm_alice', makerRole: OPERATOR_ROLES.GM_OPERATOR,
  });

  // DRAFT 态跳过 Checker 导出
  await assert.rejects(
    () => controller.exportPackage('QT-GUARD-01'),
    (err) => assertQuarantineError(err, ERROR_CODES.CHECKER_APPROVAL_REQUIRED)
  );

  const submitted = await controller.submit('QT-GUARD-01');

  // SUBMITTED 态跳过 Checker 导出
  await assert.rejects(
    () => controller.exportPackage('QT-GUARD-01'),
    (err) => assertQuarantineError(err, ERROR_CODES.CHECKER_APPROVAL_REQUIRED)
  );

  // 单人自审（大小写与空白变体）
  await assert.rejects(
    () => controller.approve('QT-GUARD-01', {
      checkerId: ' GM_ALICE  ', checkerRole: OPERATOR_ROLES.SUPER_ADMIN,
      reason: '自审', confirmedHash: submitted.payload_sha256,
    }),
    (err) => assertQuarantineError(err, ERROR_CODES.SELF_APPROVAL_FORBIDDEN)
  );
  await assert.rejects(
    () => controller.reject('QT-GUARD-01', {
      checkerId: '  Gm_AlIcE\t', checkerRole: OPERATOR_ROLES.GM_OPERATOR,
      reason: '自行驳回',
    }),
    (err) => assertQuarantineError(err, ERROR_CODES.SELF_APPROVAL_FORBIDDEN)
  );

  // VIEWER 越权审批 / 驳回
  await assert.rejects(
    () => controller.approve('QT-GUARD-01', {
      checkerId: 'viewer_carol', checkerRole: OPERATOR_ROLES.VIEWER,
      reason: '越权审批', confirmedHash: submitted.payload_sha256,
    }),
    (err) => assertQuarantineError(err, ERROR_CODES.INSUFFICIENT_ROLE)
  );

  // 空白原因 & 错误指纹 & 载荷篡改
  await assert.rejects(
    () => approveTicket(submitted, {
      checkerId: 'gm_bob', checkerRole: OPERATOR_ROLES.SUPER_ADMIN,
      reason: '  \t\n ', confirmedHash: submitted.payload_sha256,
    }),
    (err) => assertQuarantineError(err, ERROR_CODES.REASON_REQUIRED)
  );
  await assert.rejects(
    () => approveTicket(submitted, {
      checkerId: 'gm_bob', checkerRole: OPERATOR_ROLES.SUPER_ADMIN,
      reason: '指纹错误', confirmedHash: '0'.repeat(64),
    }),
    (err) => assertQuarantineError(err, ERROR_CODES.FINGERPRINT_MISMATCH)
  );
  const tamperedCopy = deepClone(submitted);
  tamperedCopy.action_payload.compensation.amount = 1;
  await assert.rejects(
    () => approveTicket(tamperedCopy, {
      checkerId: 'gm_bob', checkerRole: OPERATOR_ROLES.SUPER_ADMIN,
      reason: '载荷篡改', confirmedHash: submitted.payload_sha256,
    }),
    (err) => assertQuarantineError(err, ERROR_CODES.PAYLOAD_TAMPERED)
  );

  // 伪造 APPROVED 拷贝中的 checker_role 为 VIEWER -> 导出拦截
  const approvedForForge = await approveTicket(submitted, {
    checkerId: 'gm_bob', checkerRole: OPERATOR_ROLES.SUPER_ADMIN,
    reason: '批准', confirmedHash: submitted.payload_sha256,
  });
  const forgedViewer = deepClone(approvedForForge);
  forgedViewer.checker_role = OPERATOR_ROLES.VIEWER;
  await assert.rejects(
    () => exportSignedPackage(forgedViewer),
    (err) => assertQuarantineError(err, ERROR_CODES.INSUFFICIENT_ROLE)
  );

  // 驳回后不可导出也不可复活批准
  const rejected = await controller.reject('QT-GUARD-01', {
    checkerId: 'gm_bob', checkerRole: OPERATOR_ROLES.SUPER_ADMIN,
    reason: '范围过大驳回',
  });
  assert.equal(rejected.state, TICKET_STATES.REJECTED);
  await assert.rejects(
    () => controller.exportPackage('QT-GUARD-01'),
    (err) => assertQuarantineError(err, ERROR_CODES.CHECKER_APPROVAL_REQUIRED)
  );
  await assert.rejects(
    () => rejectTicket(rejected, { checkerId: 'gm_charlie', checkerRole: OPERATOR_ROLES.SUPER_ADMIN, reason: '二次驳回' }),
    (err) => assertQuarantineError(err, ERROR_CODES.INVALID_STATE_TRANSITION)
  );

  // 所有违规拦截均已写入 6 字段审计链且链完整性校验通过
  const report = await controller.verifyAuditChain();
  assert.equal(report.valid, true);
  const violations = controller.getAuditEntries().filter((e) => e.action_payload.action === AUDIT_ACTIONS.VIOLATION_BLOCKED);
  assert.ok(violations.length >= 7, `应记录全部违规拦截审计条目，实际 ${violations.length}`);
}

// ---------- 6. 主干 6 字段审计哈希链：全字段篡改定位、删改交换与离线导出复验 ----------

async function buildSampleAuditChain() {
  const entries = [];
  await appendAuditEntry(entries, { actionPayload: { action: AUDIT_ACTIONS.REHEARSAL_RUN, target: 'acct-9001' }, operator: 'ops_zhang', reviewer: '', tsUtc: '2026-12-30T01:00:00.000Z' });
  await appendAuditEntry(entries, { actionPayload: { action: AUDIT_ACTIONS.TICKET_SUBMITTED, ticket_id: 'Q-1001' }, operator: 'ops_zhang', reviewer: '', tsUtc: '2026-12-30T01:02:00.000Z' });
  await appendAuditEntry(entries, { actionPayload: { action: AUDIT_ACTIONS.TICKET_REJECTED, ticket_id: 'Q-1001' }, operator: 'ops_zhang', reviewer: 'sec_li', tsUtc: '2026-12-30T01:03:30.000Z' });
  await appendAuditEntry(entries, { actionPayload: { action: AUDIT_ACTIONS.VIOLATION_BLOCKED, rule: 'SELF_APPROVAL_DENIED' }, operator: 'ops_zhang', reviewer: 'ops_zhang', tsUtc: '2026-12-30T01:04:10.000Z' });
  await appendAuditEntry(entries, { actionPayload: { action: AUDIT_ACTIONS.TICKET_APPROVED, ticket_id: 'Q-1002' }, operator: 'ops_zhang', reviewer: 'sec_li', tsUtc: '2026-12-30T01:05:00.000Z' });
  await appendAuditEntry(entries, { actionPayload: { action: AUDIT_ACTIONS.PACKAGE_EXPORTED, ticket_id: 'Q-1002' }, operator: 'ops_zhang', reviewer: 'sec_li', tsUtc: '2026-12-30T01:06:00.000Z' });
  return entries;
}

function mutateAuditField(entry, field) {
  if (field === 'action_payload') { entry.action_payload = { ...entry.action_payload, tampered: true }; }
  else if (field === 'operator') { entry.operator = `${entry.operator}_tampered`; }
  else if (field === 'reviewer') { entry.reviewer = `${entry.reviewer}_tampered`; }
  else if (field === 'ts_utc') { entry.ts_utc = '2026-12-30T23:59:59.999Z'; }
  else if (field === 'prev_hash') { entry.prev_hash = entry.prev_hash.startsWith('f') ? 'a'.repeat(64) : 'f'.repeat(64); }
  else if (field === 'entry_hash') { entry.entry_hash = entry.entry_hash.startsWith('e') ? 'b'.repeat(64) : 'e'.repeat(64); }
}

async function testAuditChainTamperMatrixAndOfflineReimport() {
  assert.equal(GENESIS_HASH, '0'.repeat(64));
  const emptyReport = await verifyAuditChain([]);
  assert.equal(emptyReport.valid, true);
  assert.equal(emptyReport.first_corrupted_index, null);

  const baseline = await buildSampleAuditChain();
  for (let i = 0; i < baseline.length; i += 1) {
    assert.deepEqual(
      Object.keys(baseline[i]).sort(),
      ['action_payload', 'entry_hash', 'operator', 'prev_hash', 'reviewer', 'seq', 'ts_utc']
    );
    assert.equal(baseline[i].seq, i + 1);
  }
  const okReport = await verifyAuditChain(baseline);
  assert.equal(okReport.valid, true);
  assert.equal(await computeEntryHash(baseline[0]), baseline[0].entry_hash);

  // 全字段全位置篡改矩阵
  const fields = ['action_payload', 'operator', 'reviewer', 'ts_utc', 'prev_hash', 'entry_hash'];
  for (let i = 0; i < baseline.length; i += 1) {
    for (const field of fields) {
      const tampered = deepClone(baseline);
      mutateAuditField(tampered[i], field);
      const report = await verifyAuditChain(tampered);
      assert.equal(report.valid, false);
      assert.equal(report.first_corrupted_index, i);
      const codes = report.errors.filter((e) => e.index === i).map((e) => e.code);
      assert.ok(codes.includes(field === 'prev_hash' ? VERIFY_ERROR_CODES.PREV_HASH_MISMATCH : VERIFY_ERROR_CODES.ENTRY_HASH_MISMATCH));
    }
  }

  // 删除与相邻交换定位
  for (let removeIdx = 1; removeIdx < baseline.length - 1; removeIdx += 1) {
    const deleted = deepClone(baseline);
    deleted.splice(removeIdx, 1);
    const report = await verifyAuditChain(deleted);
    assert.equal(report.valid, false);
    assert.equal(report.first_corrupted_index, removeIdx);
  }
  for (let swapIdx = 0; swapIdx < baseline.length - 1; swapIdx += 1) {
    const swapped = deepClone(baseline);
    [swapped[swapIdx], swapped[swapIdx + 1]] = [swapped[swapIdx + 1], swapped[swapIdx]];
    const report = await verifyAuditChain(swapped);
    assert.equal(report.valid, false);
    assert.equal(report.first_corrupted_index, swapIdx);
  }

  // JSON 导出复验与创世哈希篡改拦截
  const exportedJson = exportAuditChainJson(baseline, { exportedAtUtc: '2026-12-30T01:10:00.000Z' });
  const parsed = parseAuditChainJson(exportedJson);
  assert.equal(parsed.chain_version, CHAIN_VERSION);
  assert.equal((await verifyAuditChainJson(exportedJson)).valid, true);

  const badGenesis = deepClone(parsed);
  badGenesis.genesis_hash = '1'.repeat(64);
  const badGenesisReport = await verifyAuditChainJson(JSON.stringify(badGenesis));
  assert.equal(badGenesisReport.valid, false);
  assert.equal(badGenesisReport.errors[0].code, VERIFY_ERROR_CODES.GENESIS_HASH_MISMATCH);

  // Workbench API 兼容验证
  let exported = null;
  const wb = createQuarantineWorkbench({ downloadHandler: (jsonText, filename) => { exported = { jsonText, filename }; } });
  await wb.recordRehearsal({ target: 'acct-77' }, { operator: 'ops_a' });
  await wb.recordTicketSubmitted({ ticket_id: 'T-77' }, { operator: 'ops_a' });
  await wb.recordTicketApproved({ ticket_id: 'T-77' }, { operator: 'ops_a', reviewer: 'rev_b' });
  await wb.recordPackageExported({ ticket_id: 'T-77' }, { operator: 'ops_a', reviewer: 'rev_b' });
  assert.equal((await wb.verifyChain()).report.valid, true);
  wb.exportChainJson({ filename: 'audit-t77.json' });
  assert.equal((await wb.verifyImportedJson(exported.jsonText)).report.valid, true);
}

async function main() {
  await runCase('L122-1 目录五文件收敛、只读锁、纯 ESM 与 100% DOM 绑定审计', testDirectoryStaticAuditAndDomBinding);
  await runCase('L122-2 跨环境 SHA-256 与 BigInt 规范化 JSON 一致性', testCanonicalJsonBigIntAndCrossEnvSha256);
  await runCase('L122-3 三类应急预案离线计算准确性 (UI 快照格式)', testThreeUiEmergencyPlans);
  await runCase('L122-4 万笔复式账本 O(N) 污点溯源/善意赔付/回滚压测 (<= 200 ms) 与暴力基准对照', test10kDoubleEntryBenchmarkAndEdgeCases);
  await runCase('L122-5 Maker-Checker 双人签核、深冻结、一次性防重放与自动审计', testMakerCheckerFullFlowAndReplayGuard);
  await runCase('L122-5b Maker-Checker 自审/VIEWER 越权/跳过复核/篡改硬拒绝', testMakerCheckerHardRejectionsAndRbac);
  await runCase('L122-6 6 字段 SHA-256 审计链全字段篡改定位、删改交换与离线导出复验', testAuditChainTamperMatrixAndOfflineReimport);
  console.log(`\nALL ${passedCount} TEST SUITES PASSED`);
}

await main();
