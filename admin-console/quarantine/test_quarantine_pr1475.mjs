/* 【模块职责】构造确定性万笔复式账本与物品拆分谱系快照，以暴力基准对照验证污点溯源、赔付、回滚与耗时。
 * 【上游入口与下游输出】直接调用 rehearsal_engine.js；输出测试断言与万笔中位耗时指标。
 * 【线程模型与不变量】确定性零外部依赖执行；要求中位耗时 <= 200 ms 且与暴力基准 100% 精确一致。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 node admin-console/quarantine/test_quarantine.mjs，禁止放宽断言掩盖偏差。
 */

import assert from 'node:assert/strict';
import { performance } from 'node:perf_hooks';
import engine from './rehearsal_engine.js';

const { runQuarantineRehearsal } = engine;

function emitDoubleEntry(rows, singleRows, txId, pairNo, ts, src, sink, asset, uid, amount, opcode, extra = {}) {
  const base = {
    tx_id: txId,
    pair_no: pairNo,
    timestamp_ms: ts,
    source_account: src,
    sink_account: sink,
    asset_type: asset,
    item_uid: uid,
    reason_opcode: opcode,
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

  // 1) 1,000 pre-incident clean transfers (before incidentStartMs and rollbackAtMs)
  for (let i = 0; i < 1000; i += 1) {
    const a = `character:${1000 + (i % 80)}`;
    const b = `character:${1000 + ((i + 1) % 80)}`;
    emitDoubleEntry(doubleRows, singleRows, txId++, 1, t0 + i * 50, a, b, 'GOLD', 0, 500 + (i % 50), 0x5005);
  }

  // 2) Seed taint injections & splits (64-bit split UIDs matching UnifiedGameLedgerRepository.split)
  const rootUid = (0x6000000000000000n | 100n).toString();
  const childUidA = (0x6000000000000000n | 101n).toString();
  const childUidB = (0x6000000000000000n | 102n).toString();
  const grandChildUid = (0x6000000000000000n | 103n).toString();
  uidSplits.push(
    { child_uid: childUidA, parent_uid: rootUid, tx_id: 101, units: 4 },
    { child_uid: childUidB, parent_uid: rootUid, tx_id: 102, units: 4 },
    { child_uid: grandChildUid, parent_uid: childUidA, tx_id: 103, units: 2 },
  );

  // 3) 40 malicious -> accomplice low-price transfers (P2P_TRADE + GUILD_STORAGE)
  for (let i = 0; i < 40; i += 1) {
    const ts = incidentStartMs + 1000 + i * 100;
    const accomplice = `character:${9100 + (i % 5)}`;
    const channel = i % 2 === 0 ? 'P2P_TRADE' : 'GUILD_STORAGE';
    const sink = channel === 'GUILD_STORAGE' ? 'guild_storage:77' : accomplice;
    emitDoubleEntry(doubleRows, singleRows, txId++, 1, ts, 'character:9001', sink, 'GOLD', 0, 10000, 0x5005, {
      channel,
      price_ratio: 0.2,
    });
    if (channel === 'GUILD_STORAGE') {
      emitDoubleEntry(doubleRows, singleRows, txId++, 1, ts + 10, 'guild_storage:77', accomplice, 'GOLD', 0, 8000, 0x5005, {
        channel: 'GUILD_STORAGE',
        price_ratio: 0.1,
      });
    }
  }

  // 4) 100 auction house settlements from seed/accomplices to 50 exact bona fide characters
  for (let i = 0; i < 100; i += 1) {
    const ts = incidentStartMs + 20000 + i * 500;
    const buyer = i < 50 ? 'character:9001' : `character:${9100 + (i % 5)}`;
    const seller = `character:${3000 + (i % 50)}`;
    const gross = 2000;
    const fee = 100;
    const net = gross - fee;
    emitDoubleEntry(doubleRows, singleRows, txId++, 1, ts, buyer, seller, 'GOLD', 0, net, 0x3356, { price_ratio: 1.0 });
    emitDoubleEntry(doubleRows, singleRows, txId++, 2, ts, buyer, 'system:auction_fee', 'GOLD', 0, fee, 0x3356);
  }

  // 5) 20 DIA P2P trades via trade:<id> escrow to 20 bona fide characters (with 5% system:trade_fee)
  for (let i = 0; i < 20; i += 1) {
    const ts = incidentStartMs + 90000 + i * 200;
    const escrow = `trade:${500 + i}`;
    const partner = `character:${3100 + i}`;
    emitDoubleEntry(doubleRows, singleRows, txId++, 1, ts, 'character:9002', escrow, 'DIA', 0, 1000, 0x5005);
    emitDoubleEntry(doubleRows, singleRows, txId++, 2, ts + 1, escrow, partner, 'DIA', 0, 950, 0x5005, { price_ratio: 1.0 });
    emitDoubleEntry(doubleRows, singleRows, txId++, 3, ts + 2, escrow, 'system:trade_fee', 'DIA', 0, 50, 0x5005);
  }

  // 6) Seed spends 15,000 GOLD into non-fee system sink (unrecovered)
  emitDoubleEntry(doubleRows, singleRows, txId++, 1, incidentStartMs + 110000, 'character:9001', 'system:enhance_sink', 'GOLD', 0, 15000, 0x4001);

  // 7) Tainted item flows across auction escrow & split children
  emitDoubleEntry(doubleRows, singleRows, txId++, 1, incidentStartMs + 120000, 'character:9001', 'auction:801', 'ITEM:Material_Core', rootUid, 8, 0x7373);
  emitDoubleEntry(doubleRows, singleRows, txId++, 1, incidentStartMs + 120500, 'auction:801', 'character:3000', 'ITEM:Material_Core', childUidB, 4, 0x3356, { price_ratio: 1.0 });
  emitDoubleEntry(doubleRows, singleRows, txId++, 1, incidentStartMs + 121000, 'character:9001', 'character:3001', 'ITEM:Material_Core', grandChildUid, 2, 0x5005, { price_ratio: 0.95 });

  // 8) Fill remaining transfers up to exactly 10,000 normalized transfers (mix before & after rollbackAtMs)
  let seq = 0;
  while (singleRows.length < 10000) {
    const isAfterRollback = seq % 3 === 0;
    const ts = isAfterRollback ? rollbackAtMs + 1000 + seq * 10 : incidentStartMs + 130000 + seq * 10;
    const src = `character:${5000 + (seq % 200)}`;
    const sink = `character:${5000 + ((seq + 7) % 200)}`;
    if (seq % 25 === 0) {
      const cleanUid = String(800000 + seq);
      emitDoubleEntry(doubleRows, singleRows, txId++, 1, ts, src, sink, 'ITEM:Material_Ore', cleanUid, 3, 0x5005);
    } else if (seq % 10 === 0) {
      emitDoubleEntry(doubleRows, singleRows, txId++, 1, ts, src, sink, 'DIA', 0, 20 + (seq % 15), 0x5005);
    } else {
      emitDoubleEntry(doubleRows, singleRows, txId++, 1, ts, src, sink, 'GOLD', 0, 300 + (seq % 100), 0x5005);
    }
    seq += 1;
  }

  return {
    doubleSnapshot: {
      journal: doubleRows,
      uid_splits: uidSplits,
      seeds: {
        seed_accounts: ['character:9001', 'character:9002'],
        known_malicious_accounts: ['character:9003'],
        seed_item_uids: [rootUid],
      },
    },
    singleSnapshot: {
      journal: singleRows,
      uid_splits: uidSplits,
      seeds: {
        seed_accounts: ['character:9001', 'character:9002'],
        known_malicious_accounts: ['character:9003'],
        seed_item_uids: [rootUid],
      },
    },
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

  let goldOutflow = 0n;
  let goldFee = 0n;
  let goldUnrec = 0n;
  let diaOutflow = 0n;
  let diaFee = 0n;
  let diaUnrec = 0n;

  for (const e of entries) {
    if (e.timestamp_ms < options.incident_start_ms) continue;
    const amt = BigInt(e.delta_amount);
    if (e.asset_type === 'GOLD' || e.asset_type === 'DIA') {
      const bal = e.asset_type === 'GOLD' ? goldBal : diaBal;
      const held = bal.get(e.source_account) || 0n;
      let moved = 0n;
      if (seedSet.has(e.source_account)) {
        const reused = amt < held ? amt : held;
        bal.set(e.source_account, held - reused);
        if (e.asset_type === 'GOLD') goldOutflow += amt - reused;
        else diaOutflow += amt - reused;
        moved = amt;
      } else if (held > 0n) {
        moved = amt < held ? amt : held;
        bal.set(e.source_account, held - moved);
      }
      if (moved > 0n) {
        if (e.sink_account.startsWith('system:')) {
          const isFee = e.sink_account.endsWith('_fee') || e.sink_account.endsWith('_tax');
          if (e.asset_type === 'GOLD') {
            if (isFee) goldFee += moved;
            else goldUnrec += moved;
          } else if (isFee) diaFee += moved;
          else diaUnrec += moved;
        } else {
          bal.set(e.sink_account, (bal.get(e.sink_account) || 0n) + moved);
          if (e.sink_account.startsWith('character:')) {
            if (typeof e.price_ratio === 'number' && e.price_ratio < 0.5) malSet.add(e.sink_account);
            else if (!malSet.has(e.sink_account)) bfSet.add(e.sink_account);
          }
        }
      }
    } else if (e.asset_type.startsWith('ITEM:') && (seedSet.has(e.source_account) || taintedUids.has(String(e.item_uid)))) {
      taintedUids.add(String(e.item_uid));
      itemHolders.set(String(e.item_uid), e.sink_account);
      if (e.sink_account.startsWith('character:')) {
        if (typeof e.price_ratio === 'number' && e.price_ratio < 0.5) malSet.add(e.sink_account);
        else if (!malSet.has(e.sink_account)) bfSet.add(e.sink_account);
      }
    }
  }

  let bfChars = 0;
  let bfGold = 0n;
  let bfDia = 0n;
  for (const acc of bfSet) {
    if (malSet.has(acc)) continue;
    const g = goldBal.get(acc) || 0n;
    const d = diaBal.get(acc) || 0n;
    const hasItem = [...itemHolders.values()].includes(acc);
    if (g > 0n || d > 0n || hasItem) {
      bfChars += 1;
      bfGold += g;
      bfDia += d;
    }
  }

  const rbChars = new Map();
  let itemFlows = 0;
  for (const e of entries) {
    if (e.timestamp_ms <= options.rollback_at_ms) continue;
    const amt = BigInt(e.delta_amount);
    if (e.asset_type === 'GOLD' || e.asset_type === 'DIA') {
      if (e.source_account.startsWith('character:')) {
        const rec = rbChars.get(e.source_account) || { g: 0n, d: 0n, item: 0 };
        if (e.asset_type === 'GOLD') rec.g -= amt;
        else rec.d -= amt;
        rbChars.set(e.source_account, rec);
      }
      if (e.sink_account.startsWith('character:')) {
        const rec = rbChars.get(e.sink_account) || { g: 0n, d: 0n, item: 0 };
        if (e.asset_type === 'GOLD') rec.g += amt;
        else rec.d += amt;
        rbChars.set(e.sink_account, rec);
      }
    } else if (e.asset_type.startsWith('ITEM:')) {
      itemFlows += 1;
      if (e.source_account.startsWith('character:')) {
        const rec = rbChars.get(e.source_account) || { g: 0n, d: 0n, item: 0 };
        rec.item += 1;
        rbChars.set(e.source_account, rec);
      }
      if (e.sink_account.startsWith('character:')) {
        const rec = rbChars.get(e.sink_account) || { g: 0n, d: 0n, item: 0 };
        rec.item += 1;
        rbChars.set(e.sink_account, rec);
      }
    }
  }

  let affected = 0;
  let goldPos = 0n;
  let goldNeg = 0n;
  let diaPos = 0n;
  let diaNeg = 0n;
  for (const rec of rbChars.values()) {
    if (rec.g === 0n && rec.d === 0n && rec.item === 0) continue;
    affected += 1;
    if (rec.g > 0n) goldPos += rec.g;
    else goldNeg += rec.g;
    if (rec.d > 0n) diaPos += rec.d;
    else diaNeg += rec.d;
  }

  return {
    bfChars,
    bfGold: Number(bfGold),
    bfDia: Number(bfDia),
    taintedUids: [...taintedUids].sort(),
    goldOutflow: Number(goldOutflow),
    goldFee: Number(goldFee),
    goldUnrec: Number(goldUnrec),
    diaOutflow: Number(diaOutflow),
    diaFee: Number(diaFee),
    diaUnrec: Number(diaUnrec),
    rollbackAffected: affected,
    rollbackGoldPos: Number(goldPos),
    rollbackGoldNeg: Number(goldNeg),
    rollbackDiaPos: Number(diaPos),
    rollbackDiaNeg: Number(diaNeg),
    rollbackItemFlows: itemFlows,
  };
}

function test10kBenchmarkAndGroundTruth() {
  const fixture = buildDeterministic10kFixture();
  assert.equal(fixture.singleSnapshot.journal.length, 10000);
  assert.equal(fixture.doubleSnapshot.journal.length, 20000);

  const oracle = bruteForceOracle(
    fixture.singleSnapshot.journal,
    fixture.singleSnapshot.uid_splits,
    fixture.singleSnapshot.seeds,
    fixture.options,
  );

  // Measure median latency over 15 runs on full 20,000 double-entry rows (10,000 transfers)
  const timings = [];
  let result = null;
  for (let run = 0; run < 15; run += 1) {
    const start = performance.now();
    result = runQuarantineRehearsal(fixture.doubleSnapshot, fixture.options);
    timings.push(performance.now() - start);
  }
  timings.sort((a, b) => a - b);
  const medianMs = timings[Math.floor(timings.length / 2)];
  assert.ok(medianMs <= 200, `Expected median <= 200 ms, got ${medianMs.toFixed(2)} ms`);

  // Double-entry deduplication equivalence against single-direction input
  const singleResult = runQuarantineRehearsal(fixture.singleSnapshot, fixture.options);
  assert.equal(result.input_summary.normalized_transfers, 10000);
  assert.equal(result.input_summary.deduplicated_debit_rows, 10000);
  assert.deepEqual(result.quarantine_and_compensation, singleResult.quarantine_and_compensation);
  assert.deepEqual(result.point_in_time_rollback, singleResult.point_in_time_rollback);
  assert.deepEqual(result.circuit_breaker_recommendations, singleResult.circuit_breaker_recommendations);

  // Exact match with independent brute-force oracle & preset ground truth
  const q = result.quarantine_and_compensation;
  assert.equal(q.summary.bona_fide_character_count, oracle.bfChars);
  assert.equal(q.summary.bona_fide_character_count, 70);
  assert.equal(q.summary.bona_fide_compensation_gold_total, oracle.bfGold);
  assert.equal(q.summary.bona_fide_compensation_gold_total, 190000);
  assert.equal(q.summary.bona_fide_compensation_dia_total, oracle.bfDia);
  assert.equal(q.summary.bona_fide_compensation_dia_total, 19000);
  assert.deepEqual(q.tainted_item_uids, oracle.taintedUids);
  assert.deepEqual(q.tainted_item_uids, fixture.expectedSplitUids);

  // Conservation equations
  assert.equal(q.conservation.gold.balanced, true);
  assert.equal(q.conservation.dia.balanced, true);
  assert.equal(q.conservation.gold.total_outflow, oracle.goldOutflow);
  assert.equal(q.conservation.gold.total_system_fee, oracle.goldFee);
  assert.equal(q.conservation.gold.total_unrecovered, oracle.goldUnrec);
  assert.equal(
    q.conservation.gold.total_outflow,
    q.conservation.gold.total_frozen + q.conservation.gold.total_system_fee + q.conservation.gold.total_unrecovered,
  );
  assert.equal(q.conservation.dia.total_outflow, oracle.diaOutflow);
  assert.equal(q.conservation.dia.total_system_fee, oracle.diaFee);
  assert.equal(
    q.conservation.dia.total_outflow,
    q.conservation.dia.total_frozen + q.conservation.dia.total_system_fee + q.conservation.dia.total_unrecovered,
  );

  // Point-in-time rollback exact match
  const rb = result.point_in_time_rollback;
  assert.equal(rb.affected_characters, oracle.rollbackAffected);
  assert.equal(rb.gold_delta_total.positive, oracle.rollbackGoldPos);
  assert.equal(rb.gold_delta_total.negative, oracle.rollbackGoldNeg);
  assert.equal(rb.dia_delta_total.positive, oracle.rollbackDiaPos);
  assert.equal(rb.dia_delta_total.negative, oracle.rollbackDiaNeg);
  assert.equal(rb.item_flow_count, oracle.rollbackItemFlows);

  // Circuit breaker recommendations cover all 3 affected channels
  const channels = result.circuit_breaker_recommendations.map((c) => c.channel).sort();
  assert.deepEqual(channels, ['AUCTION_HOUSE', 'GUILD_STORAGE', 'P2P_TRADE']);

  // Maker-Checker JSON serializability
  const serialized = JSON.stringify(result.maker_checker_payloads);
  assert.ok(serialized.includes('CIRCUIT_BREAKER_FREEZE'));
  assert.ok(serialized.includes('BONA_FIDE_COMPENSATION_BATCH'));

  console.log(`[PASS] 10k double-entry benchmark: median=${medianMs.toFixed(2)}ms (<=200ms), bonaFide=${oracle.bfChars}, goldComp=${oracle.bfGold}, diaComp=${oracle.bfDia}, rollbackAffected=${oracle.rollbackAffected}, itemFlows=${oracle.rollbackItemFlows}`);
}

function testEdgeCases() {
  // 1) Reject floating-point amount
  assert.throws(() => runQuarantineRehearsal({
    journal: [{ tx_id: 1, pair_no: 1, timestamp_ms: 100, source_account: 'character:1', sink_account: 'character:2', asset_type: 'GOLD', item_uid: 0, delta_amount: 12.5, side: 1 }],
  }), TypeError);

  // 2) Accomplice promotion excludes account from bona fide compensation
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

  // 3) Cycle-safe economy_uid_split lineage & BigInt overflow safety
  const cycleRes = runQuarantineRehearsal({
    journal: [
      { tx_id: 1, pair_no: 1, timestamp_ms: 100, source_account: 'character:9001', sink_account: 'character:4002', asset_type: 'ITEM:Sword', item_uid: '999', delta_amount: 1, side: 1 },
      { tx_id: 2, pair_no: 1, timestamp_ms: 101, source_account: 'character:9001', sink_account: 'character:4002', asset_type: 'GOLD', item_uid: 0, delta_amount: 9007199254740990, side: 1 },
      { tx_id: 3, pair_no: 1, timestamp_ms: 102, source_account: 'character:9001', sink_account: 'character:4002', asset_type: 'GOLD', item_uid: 0, delta_amount: 100, side: 1 },
    ],
    uid_splits: [
      { child_uid: '999', parent_uid: '998' },
      { child_uid: '998', parent_uid: '999' },
    ],
    seeds: { seed_accounts: ['character:9001'] },
  }, { incident_start_ms: 0, rollback_at_ms: 0 });
  assert.equal(cycleRes.quarantine_and_compensation.conservation.gold.total_outflow, '9007199254741090');
  assert.equal(cycleRes.quarantine_and_compensation.conservation.gold.balanced, true);

  console.log('[PASS] Edge cases: integer guard, accomplice promotion, cycle-safe lineage, BigInt overflow safety');
}

test10kBenchmarkAndGroundTruth();
testEdgeCases();
