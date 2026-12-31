/* 【模块职责】离线只读单遍 O(N) 复式账本污点溯源、善意第三方赔付核算、渠道熔断与时间点回滚预演引擎。
 * 【上游入口与下游输出】接收 economy_double_entry_journal/economy_uid_split 快照与 L116 种子；输出 Maker-Checker 工单载荷。
 * 【线程模型与不变量】纯内存无副作用计算，严禁直连 SQLite；金额全整数 BigInt 守恒（总流出 = 总冻结 + 系统税费 + 未回收）。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 node admin-console/quarantine/test_quarantine.mjs 验证万笔耗时与 100% 核算一致。
 */

'use strict';

const { performance } = require('node:perf_hooks');

const AUCTION_OPCODES = new Set([0x7373, 0x3356, 0x9e6c]);
const P2P_TRADE_OPCODE = 0x5005;
const CIRCUIT_BREAKER_CHANNELS = ['AUCTION_HOUSE', 'P2P_TRADE', 'GUILD_STORAGE'];
const DEFAULT_LOW_PRICE_RATIO = 0.5;
const DEFAULT_CIRCUIT_BREAKER_TTL_MS = 3600000;
const MAX_SAFE_BIGINT = BigInt(Number.MAX_SAFE_INTEGER);
const MIN_SAFE_BIGINT = BigInt(Number.MIN_SAFE_INTEGER);

const isCharacterAccount = (acc) => typeof acc === 'string' && acc.startsWith('character:');
const isSystemAccount = (acc) => typeof acc === 'string' && acc.startsWith('system:');
const isSystemFeeAccount = (acc) => isSystemAccount(acc) && (acc.endsWith('_fee') || acc.endsWith('_tax') || acc === 'system:fee');

function toSafeIntBigInt(value, fieldName) {
  if (typeof value === 'bigint') return value;
  if (typeof value === 'number' && Number.isSafeInteger(value)) return BigInt(value);
  throw new TypeError(`Invalid integer for ${fieldName}: ${String(value)}`);
}

function toJsonInteger(value) {
  return value <= MAX_SAFE_BIGINT && value >= MIN_SAFE_BIGINT ? Number(value) : value.toString();
}

function normalizeUid(uid) {
  if (uid === undefined || uid === null || uid === 0 || uid === 0n || uid === '0' || uid === '') return '0';
  if (typeof uid === 'bigint') return uid.toString();
  if (typeof uid === 'number') {
    if (!Number.isSafeInteger(uid)) throw new TypeError(`Unsafe numeric item_uid (pass string or BigInt): ${uid}`);
    return String(uid);
  }
  return String(uid).trim();
}

function resolveChannel(row) {
  if (typeof row.channel === 'string' && row.channel.length > 0) return row.channel;
  const src = row.source_account;
  const sink = row.sink_account;
  if (src.startsWith('auction:') || sink.startsWith('auction:') || AUCTION_OPCODES.has(row.reason_opcode) || sink === 'system:auction_fee') {
    return 'AUCTION_HOUSE';
  }
  if (src.startsWith('trade:') || sink.startsWith('trade:') || row.reason_opcode === P2P_TRADE_OPCODE || sink === 'system:trade_fee') {
    return 'P2P_TRADE';
  }
  if (src.startsWith('guild:') || sink.startsWith('guild:') || src.startsWith('guild_storage:') || sink.startsWith('guild_storage:')) {
    return 'GUILD_STORAGE';
  }
  if (src.startsWith('escrow:mail:') || sink.startsWith('escrow:mail:')) return 'MAIL';
  if (isSystemAccount(src) || isSystemAccount(sink)) return 'SYSTEM';
  return 'P2P_TRADE';
}

function resolvePriceRatio(row) {
  if (typeof row.price_ratio === 'number' && Number.isFinite(row.price_ratio)) return row.price_ratio;
  if (typeof row.deal_price === 'number' && typeof row.market_ref_price === 'number' && row.market_ref_price > 0) {
    return row.deal_price / row.market_ref_price;
  }
  return null;
}

function compareEntries(a, b) {
  if (a.timestamp_ms !== b.timestamp_ms) return a.timestamp_ms - b.timestamp_ms;
  if (a.tx_id !== b.tx_id) return a.tx_id - b.tx_id;
  return a.pair_no - b.pair_no;
}

function parseJournalRow(row, index, seenPairs) {
  const deltaBig = toSafeIntBigInt(row.delta_amount, `journal[${index}].delta_amount`);
  if (row.side === -1) {
    if (deltaBig >= 0n) throw new RangeError(`Debit row must have negative delta_amount at index ${index}`);
    return { skip: true, debit: true };
  }
  if (row.side !== undefined && row.side !== null && row.side !== 1) {
    throw new RangeError(`Unsupported side value at index ${index}: ${row.side}`);
  }
  if (deltaBig <= 0n) throw new RangeError(`Transfer amount must be positive at index ${index}`);
  const txId = row.tx_id === undefined ? index + 1 : Number(row.tx_id);
  const pairNo = row.pair_no === undefined ? 1 : Number(row.pair_no);
  if (row.tx_id !== undefined && row.pair_no !== undefined) {
    const dedupKey = `${txId}:${pairNo}`;
    if (seenPairs.has(dedupKey)) return { skip: true, debit: false };
    seenPairs.add(dedupKey);
  }
  if (!Number.isSafeInteger(row.timestamp_ms)) throw new TypeError(`Invalid timestamp_ms at index ${index}`);
  return {
    skip: false,
    entry: {
      tx_id: txId, pair_no: pairNo, timestamp_ms: row.timestamp_ms,
      source_account: String(row.source_account), sink_account: String(row.sink_account),
      asset_type: String(row.asset_type), item_uid: normalizeUid(row.item_uid), amount: deltaBig,
      reason_opcode: row.reason_opcode === undefined ? 0 : Number(row.reason_opcode),
      channel: resolveChannel(row), price_ratio: resolvePriceRatio(row),
    },
  };
}

function normalizeJournalEntries(rawJournal) {
  if (!Array.isArray(rawJournal)) throw new TypeError('snapshot.journal must be an array');
  const entries = [];
  const seenPairs = new Set();
  let deduplicatedDebitRows = 0;
  let isSorted = true;
  let prev = null;
  for (let i = 0; i < rawJournal.length; i += 1) {
    const parsed = parseJournalRow(rawJournal[i], i, seenPairs);
    if (parsed.skip) {
      if (parsed.debit) deduplicatedDebitRows += 1;
      continue;
    }
    if (prev !== null && compareEntries(prev, parsed.entry) > 0) isSorted = false;
    prev = parsed.entry;
    entries.push(parsed.entry);
  }
  if (!isSorted) entries.sort(compareEntries);
  return { entries, deduplicatedDebitRows };
}

function buildSplitLineageIndex(uidSplits) {
  const parentByChild = new Map();
  const childrenByParent = new Map();
  if (!Array.isArray(uidSplits)) return { parentByChild, childrenByParent };
  for (let i = 0; i < uidSplits.length; i += 1) {
    const child = normalizeUid(uidSplits[i].child_uid);
    const parent = normalizeUid(uidSplits[i].parent_uid);
    if (child === '0' || parent === '0' || child === parent) continue;
    parentByChild.set(child, parent);
    let children = childrenByParent.get(parent);
    if (children === undefined) {
      children = [];
      childrenByParent.set(parent, children);
    }
    children.push(child);
  }
  return { parentByChild, childrenByParent };
}

function markUidSubtree(rootUid, taintedUids, childrenByParent) {
  if (rootUid === '0' || taintedUids.has(rootUid)) return;
  const stack = [rootUid];
  while (stack.length > 0) {
    const current = stack.pop();
    if (taintedUids.has(current)) continue;
    taintedUids.add(current);
    const children = childrenByParent.get(current);
    if (children === undefined) continue;
    for (let i = 0; i < children.length; i += 1) stack.push(children[i]);
  }
}

function isUidTaintedInLineage(uid, taintedUids, lineage) {
  if (uid === '0') return false;
  if (taintedUids.has(uid)) return true;
  const trail = [];
  const visited = new Set();
  let cursor = uid;
  while (cursor !== undefined && !visited.has(cursor)) {
    visited.add(cursor);
    trail.push(cursor);
    const parent = lineage.parentByChild.get(cursor);
    if (parent !== undefined && taintedUids.has(parent)) {
      trail.forEach((node) => markUidSubtree(node, taintedUids, lineage.childrenByParent));
      return true;
    }
    cursor = parent;
  }
  return false;
}

function createChannelStats() {
  const stats = new Map();
  for (const ch of CIRCUIT_BREAKER_CHANNELS) {
    stats.set(ch, { tainted_tx_count: 0, tainted_gold_volume: 0n, tainted_dia_volume: 0n, tainted_item_count: 0, involved_accounts: new Set() });
  }
  return stats;
}

function recordChannelTaint(channelStats, entry, taintedGold, taintedDia, isTaintedItem) {
  const bucket = channelStats.get(entry.channel);
  if (bucket === undefined) return;
  bucket.tainted_tx_count += 1;
  bucket.tainted_gold_volume += taintedGold;
  bucket.tainted_dia_volume += taintedDia;
  if (isTaintedItem) bucket.tainted_item_count += 1;
  bucket.involved_accounts.add(entry.source_account);
  bucket.involved_accounts.add(entry.sink_account);
}

function propagateCurrencyTaint(state, entry, seedAccounts) {
  const { source_account: src, sink_account: sink, amount } = entry;
  const held = state.balances.get(src) || 0n;
  let moved = 0n;
  if (seedAccounts.has(src)) {
    const reused = amount < held ? amount : held;
    state.balances.set(src, held - reused);
    state.totalOutflow += amount - reused;
    moved = amount;
  } else if (held > 0n) {
    moved = amount < held ? amount : held;
    state.balances.set(src, held - moved);
  }
  if (moved === 0n) return 0n;
  if (isSystemFeeAccount(sink)) state.totalSystemFee += moved;
  else if (isSystemAccount(sink)) state.totalUnrecovered += moved;
  else state.balances.set(sink, (state.balances.get(sink) || 0n) + moved);
  return moved;
}

function classifyRecipient(entry, maliciousAccounts, accompliceAccounts, bonaFideCandidates, lowPriceRatio) {
  const sink = entry.sink_account;
  if (!isCharacterAccount(sink)) return;
  if (entry.price_ratio !== null && entry.price_ratio < lowPriceRatio) {
    maliciousAccounts.add(sink);
    accompliceAccounts.add(sink);
    return;
  }
  if (!maliciousAccounts.has(sink)) bonaFideCandidates.add(sink);
}

function resolveMaliciousRole(account, seedAccounts, accompliceAccounts) {
  if (seedAccounts.has(account)) return 'SEED';
  if (accompliceAccounts.has(account)) return 'ACCOMPLICE';
  return 'KNOWN_MALICIOUS';
}

function groupTaintedItemsByHolder(itemHolders) {
  const itemsByAccount = new Map();
  for (const [uid, info] of itemHolders.entries()) {
    if (isSystemAccount(info.holder)) continue;
    let list = itemsByAccount.get(info.holder);
    if (list === undefined) {
      list = [];
      itemsByAccount.set(info.holder, list);
    }
    list.push(uid);
  }
  return itemsByAccount;
}

function buildConservationReport(state, mal, bf, esc) {
  const totalFrozen = mal + bf + esc;
  const accounted = totalFrozen + state.totalSystemFee + state.totalUnrecovered;
  return {
    total_outflow: toJsonInteger(state.totalOutflow), total_frozen: toJsonInteger(totalFrozen),
    malicious_frozen: toJsonInteger(mal), bona_fide_frozen: toJsonInteger(bf), escrow_frozen: toJsonInteger(esc),
    total_system_fee: toJsonInteger(state.totalSystemFee), total_unrecovered: toJsonInteger(state.totalUnrecovered),
    balanced: state.totalOutflow === accounted,
  };
}

function classifyAccountHolding(account, ctx, itemsByAccount, batches, totals) {
  const g = ctx.goldState.balances.get(account) || 0n;
  const d = ctx.diaState.balances.get(account) || 0n;
  const items = (itemsByAccount.get(account) || []).sort();
  const hasHoldings = g > 0n || d > 0n || items.length > 0;
  if (ctx.maliciousAccounts.has(account)) {
    totals.malG += g;
    totals.malD += d;
    const role = resolveMaliciousRole(account, ctx.seedAccounts, ctx.accompliceAccounts);
    batches.malicious.push({ account, role, freeze_gold: toJsonInteger(g), freeze_dia: toJsonInteger(d), tainted_item_uids: items });
  } else if (!isCharacterAccount(account) && hasHoldings) {
    totals.escG += g;
    totals.escD += d;
    batches.escrow.push({ account, freeze_gold: toJsonInteger(g), freeze_dia: toJsonInteger(d), tainted_item_uids: items });
  } else if (hasHoldings && ctx.bonaFideCandidates.has(account)) {
    totals.bfG += g;
    totals.bfD += d;
    batches.bonaFide.push({
      account, freeze_gold: toJsonInteger(g), freeze_dia: toJsonInteger(d),
      compensation_gold: toJsonInteger(g), compensation_dia: toJsonInteger(d), tainted_item_uids: items,
    });
  }
}

function assembleQuarantineBatches(ctx) {
  const itemsByAccount = groupTaintedItemsByHolder(ctx.itemHolders);
  const allAccounts = new Set([
    ...ctx.goldState.balances.keys(), ...ctx.diaState.balances.keys(),
    ...ctx.maliciousAccounts, ...ctx.bonaFideCandidates, ...itemsByAccount.keys(),
  ]);
  const batches = { malicious: [], escrow: [], bonaFide: [] };
  const totals = { malG: 0n, bfG: 0n, escG: 0n, malD: 0n, bfD: 0n, escD: 0n };
  for (const account of allAccounts) classifyAccountHolding(account, ctx, itemsByAccount, batches, totals);
  const byAcc = (a, b) => a.account.localeCompare(b.account);
  const taintedItemList = [...ctx.taintedUids].sort();
  return {
    malicious_freeze_batch: batches.malicious.sort(byAcc),
    escrow_freeze_batch: batches.escrow.sort(byAcc),
    bona_fide_compensation_list: batches.bonaFide.sort(byAcc),
    tainted_item_uids: taintedItemList,
    summary: {
      malicious_account_count: batches.malicious.length, bona_fide_character_count: batches.bonaFide.length,
      bona_fide_compensation_gold_total: toJsonInteger(totals.bfG),
      bona_fide_compensation_dia_total: toJsonInteger(totals.bfD), tainted_item_count: taintedItemList.length,
    },
    conservation: {
      gold: buildConservationReport(ctx.goldState, totals.malG, totals.bfG, totals.escG),
      dia: buildConservationReport(ctx.diaState, totals.malD, totals.bfD, totals.escD),
    },
  };
}

function processTaintEntry(entry, ctx) {
  if (entry.asset_type === 'GOLD' || entry.asset_type === 'DIA') {
    const isGold = entry.asset_type === 'GOLD';
    const moved = propagateCurrencyTaint(isGold ? ctx.goldState : ctx.diaState, entry, ctx.seedAccounts);
    if (moved > 0n) {
      classifyRecipient(entry, ctx.maliciousAccounts, ctx.accompliceAccounts, ctx.bonaFideCandidates, ctx.lowPriceRatio);
      const goldVol = isGold ? moved : 0n;
      const diaVol = isGold ? 0n : moved;
      recordChannelTaint(ctx.channelStats, entry, goldVol, diaVol, false);
    }
    return;
  }
  if (!entry.asset_type.startsWith('ITEM:') || entry.item_uid === '0') return;
  const tainted = ctx.seedAccounts.has(entry.source_account) || isUidTaintedInLineage(entry.item_uid, ctx.taintedUids, ctx.lineage);
  if (!tainted) return;
  markUidSubtree(entry.item_uid, ctx.taintedUids, ctx.lineage.childrenByParent);
  ctx.itemHolders.set(entry.item_uid, { holder: entry.sink_account, asset_type: entry.asset_type, units: entry.amount });
  classifyRecipient(entry, ctx.maliciousAccounts, ctx.accompliceAccounts, ctx.bonaFideCandidates, ctx.lowPriceRatio);
  recordChannelTaint(ctx.channelStats, entry, 0n, 0n, true);
}

function evaluateTaintPropagation(entries, lineage, seeds, options) {
  const incidentStartMs = options.incident_start_ms === undefined ? 0 : options.incident_start_ms;
  const seedAccounts = new Set(seeds.seed_accounts || []);
  const taintedUids = new Set();
  for (const uid of seeds.seed_item_uids || []) markUidSubtree(normalizeUid(uid), taintedUids, lineage.childrenByParent);
  const ctx = {
    lineage, seedAccounts,
    maliciousAccounts: new Set([...seedAccounts, ...(seeds.known_malicious_accounts || [])]),
    accompliceAccounts: new Set(), bonaFideCandidates: new Set(),
    goldState: { balances: new Map(), totalOutflow: 0n, totalSystemFee: 0n, totalUnrecovered: 0n },
    diaState: { balances: new Map(), totalOutflow: 0n, totalSystemFee: 0n, totalUnrecovered: 0n },
    taintedUids, itemHolders: new Map(), channelStats: createChannelStats(),
    lowPriceRatio: options.low_price_ratio_threshold === undefined ? DEFAULT_LOW_PRICE_RATIO : options.low_price_ratio_threshold,
  };
  for (let i = 0; i < entries.length; i += 1) {
    if (entries[i].timestamp_ms >= incidentStartMs) processTaintEntry(entries[i], ctx);
  }
  return { quarantine: assembleQuarantineBatches(ctx), channelStats: ctx.channelStats };
}

function getOrCreateCharDelta(map, account) {
  let rec = map.get(account);
  if (rec === undefined) {
    rec = { gold: 0n, dia: 0n, itemIn: 0, itemOut: 0 };
    map.set(account, rec);
  }
  return rec;
}

function accumulateRollbackEntry(entry, charMap, itemFlows) {
  const srcIsChar = isCharacterAccount(entry.source_account);
  const sinkIsChar = isCharacterAccount(entry.sink_account);
  if (entry.asset_type === 'GOLD') {
    if (srcIsChar) getOrCreateCharDelta(charMap, entry.source_account).gold -= entry.amount;
    if (sinkIsChar) getOrCreateCharDelta(charMap, entry.sink_account).gold += entry.amount;
    return;
  }
  if (entry.asset_type === 'DIA') {
    if (srcIsChar) getOrCreateCharDelta(charMap, entry.source_account).dia -= entry.amount;
    if (sinkIsChar) getOrCreateCharDelta(charMap, entry.sink_account).dia += entry.amount;
    return;
  }
  if (!entry.asset_type.startsWith('ITEM:')) return;
  if (srcIsChar) getOrCreateCharDelta(charMap, entry.source_account).itemOut += 1;
  if (sinkIsChar) getOrCreateCharDelta(charMap, entry.sink_account).itemIn += 1;
  itemFlows.push({
    tx_id: entry.tx_id, timestamp_ms: entry.timestamp_ms, source_account: entry.source_account,
    sink_account: entry.sink_account, asset_type: entry.asset_type, item_uid: entry.item_uid,
    delta_amount: toJsonInteger(entry.amount), channel: entry.channel,
  });
}

function evaluatePointInTimeRollback(entries, rollbackAtMs) {
  const charMap = new Map();
  const itemFlows = [];
  for (let i = 0; i < entries.length; i += 1) {
    if (entries[i].timestamp_ms > rollbackAtMs) accumulateRollbackEntry(entries[i], charMap, itemFlows);
  }
  let goldPos = 0n, goldNeg = 0n, diaPos = 0n, diaNeg = 0n;
  const characterDeltas = [];
  for (const [account, rec] of charMap.entries()) {
    if (rec.gold === 0n && rec.dia === 0n && rec.itemIn === 0 && rec.itemOut === 0) continue;
    if (rec.gold > 0n) goldPos += rec.gold;
    else goldNeg += rec.gold;
    if (rec.dia > 0n) diaPos += rec.dia;
    else diaNeg += rec.dia;
    characterDeltas.push({
      account, gold_delta: toJsonInteger(rec.gold), dia_delta: toJsonInteger(rec.dia),
      rollback_gold_adjustment: toJsonInteger(-rec.gold), rollback_dia_adjustment: toJsonInteger(-rec.dia),
      item_in_count: rec.itemIn, item_out_count: rec.itemOut,
    });
  }
  characterDeltas.sort((a, b) => a.account.localeCompare(b.account));
  return {
    rollback_at_ms: rollbackAtMs, affected_characters: characterDeltas.length,
    gold_delta_total: { positive: toJsonInteger(goldPos), negative: toJsonInteger(goldNeg), net: toJsonInteger(goldPos + goldNeg) },
    dia_delta_total: { positive: toJsonInteger(diaPos), negative: toJsonInteger(diaNeg), net: toJsonInteger(diaPos + diaNeg) },
    item_flow_count: itemFlows.length, character_deltas: characterDeltas, item_flows: itemFlows,
  };
}

function buildCircuitBreakerRecommendations(channelStats, options) {
  const ttlMs = options.circuit_breaker_ttl_ms === undefined ? DEFAULT_CIRCUIT_BREAKER_TTL_MS : options.circuit_breaker_ttl_ms;
  const minCount = options.min_channel_tainted_tx === undefined ? 1 : options.min_channel_tainted_tx;
  const recommendations = [];
  for (const [channel, stat] of channelStats.entries()) {
    if (stat.tainted_tx_count < minCount) continue;
    let severity = 'MEDIUM';
    if (stat.tainted_tx_count >= 50 || stat.tainted_gold_volume >= 1000000n || stat.tainted_dia_volume >= 10000n) severity = 'CRITICAL';
    else if (stat.tainted_tx_count >= 10 || stat.tainted_gold_volume >= 100000n) severity = 'HIGH';
    recommendations.push({
      ticket_type: 'CIRCUIT_BREAKER_FREEZE', channel, severity, ttl_ms: ttlMs,
      reason: `Detected ${stat.tainted_tx_count} tainted transfers (${stat.tainted_gold_volume} GOLD, ${stat.tainted_dia_volume} DIA, ${stat.tainted_item_count} items) on ${channel}`,
      unfreeze_preconditions: ['ALL_MALICIOUS_ACCOUNTS_FROZEN', 'TAINTED_ESCROW_RECLAIMED', 'MAKER_CHECKER_DUAL_APPROVAL'],
      metrics: {
        tainted_tx_count: stat.tainted_tx_count, tainted_gold_volume: toJsonInteger(stat.tainted_gold_volume),
        tainted_dia_volume: toJsonInteger(stat.tainted_dia_volume), tainted_item_count: stat.tainted_item_count,
        involved_account_count: stat.involved_accounts.size,
      },
    });
  }
  return recommendations;
}

function buildMakerCheckerPayloads(circuitBreakers, quarantine, rollback) {
  return {
    circuit_breaker_tickets: circuitBreakers,
    freeze_batch_ticket: {
      ticket_type: 'QUARANTINE_FREEZE_BATCH', target_accounts: quarantine.malicious_freeze_batch,
      escrow_accounts: quarantine.escrow_freeze_batch, tainted_item_uids: quarantine.tainted_item_uids,
    },
    compensation_batch_ticket: {
      ticket_type: 'BONA_FIDE_COMPENSATION_BATCH', recipients: quarantine.bona_fide_compensation_list,
      total_gold: quarantine.summary.bona_fide_compensation_gold_total,
      total_dia: quarantine.summary.bona_fide_compensation_dia_total,
      conservation_verified: quarantine.conservation.gold.balanced && quarantine.conservation.dia.balanced,
    },
    rollback_assessment_ticket: {
      ticket_type: 'POINT_IN_TIME_ROLLBACK_ASSESSMENT', rollback_at_ms: rollback.rollback_at_ms,
      affected_characters: rollback.affected_characters, gold_delta_total: rollback.gold_delta_total,
      dia_delta_total: rollback.dia_delta_total, item_flow_count: rollback.item_flow_count,
    },
  };
}

function runQuarantineRehearsal(snapshot, options = {}) {
  const startedAt = performance.now();
  const incidentStartMs = options.incident_start_ms === undefined ? 0 : options.incident_start_ms;
  const rollbackAtMs = options.rollback_at_ms === undefined ? incidentStartMs : options.rollback_at_ms;
  const { entries, deduplicatedDebitRows } = normalizeJournalEntries(snapshot.journal || []);
  const lineage = buildSplitLineageIndex(snapshot.uid_splits || []);
  const { quarantine, channelStats } = evaluateTaintPropagation(entries, lineage, snapshot.seeds || {}, options);
  const rollback = evaluatePointInTimeRollback(entries, rollbackAtMs);
  const circuitBreakers = buildCircuitBreakerRecommendations(channelStats, options);
  return {
    schema_version: '1.0',
    generated_at_ms: Date.now(),
    timing_ms: Number((performance.now() - startedAt).toFixed(3)),
    input_summary: {
      raw_journal_rows: (snapshot.journal || []).length, normalized_transfers: entries.length,
      deduplicated_debit_rows: deduplicatedDebitRows, uid_split_edges: (snapshot.uid_splits || []).length,
      incident_start_ms: incidentStartMs, rollback_at_ms: rollbackAtMs,
    },
    circuit_breaker_recommendations: circuitBreakers,
    quarantine_and_compensation: quarantine,
    point_in_time_rollback: rollback,
    maker_checker_payloads: buildMakerCheckerPayloads(circuitBreakers, quarantine, rollback),
  };
}

module.exports = {
  runQuarantineRehearsal, normalizeJournalEntries, buildSplitLineageIndex,
  evaluateTaintPropagation, evaluatePointInTimeRollback, buildCircuitBreakerRecommendations,
};
