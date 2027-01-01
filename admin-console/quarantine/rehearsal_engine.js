// 【职责】离线只读黑金应急隔离核心引擎（纯 ESM）：统一 O(N) 复式账本污点溯源与赔付核算、三类预案预演、Maker-Checker 强状态机（含防重放）与 6 字段 SHA-256 本地审计哈希链。
// 【上下游】被 admin-console/quarantine/quarantine.js 与 test_quarantine.mjs 直接导入；零外部依赖，兼容浏览器原生 ESM 与 Node.js。
// 【线程/不变量】纯内存只读计算，强制锁定 DRY-RUN REHEARSAL；金额使用 BigInt 精确守恒；工单提交后深冻结不可篡改；已导出工单禁止重放；审计链创世哈希固定为 64 个 '0'。
// 【修改后的验证入口】node admin-console/quarantine/test_quarantine.mjs

export const DEFAULT_MODE = 'DRY-RUN REHEARSAL';
export const GENESIS_HASH = '0'.repeat(64);
export const CHAIN_VERSION = '1.0.0';
export const SUPPORTED_CHANNELS = Object.freeze(['AUCTION_HOUSE', 'P2P_TRADE', 'GUILD_STORAGE']);

const HEX_SHA256_PATTERN = /^[0-9a-f]{64}$/;
const AUCTION_OPCODES = new Set([0x7373, 0x3356, 0x9e6c]);
const P2P_TRADE_OPCODE = 0x5005;
const DEFAULT_LOW_PRICE_RATIO = 0.5;
const DEFAULT_CIRCUIT_BREAKER_TTL_MS = 3600000;
const MAX_SAFE_BIGINT = BigInt(Number.MAX_SAFE_INTEGER);
const MIN_SAFE_BIGINT = BigInt(Number.MIN_SAFE_INTEGER);

const CHANNEL_LABELS = Object.freeze({
  AUCTION_HOUSE: '拍卖行 (AUCTION_HOUSE)',
  P2P_TRADE: '点对点交易 (P2P_TRADE)',
  GUILD_STORAGE: '公会仓库 (GUILD_STORAGE)',
});

const DEFAULT_RELEASE_CONDITIONS = Object.freeze([
  '确认刷金漏洞补丁已上线',
  '黑金批次冻结清单已完成复核',
  '双人 GM 签核解除熔断',
]);

export const AUDIT_ACTIONS = Object.freeze({
  REHEARSAL_RUN: 'REHEARSAL_RUN',
  TICKET_SUBMITTED: 'TICKET_SUBMITTED',
  TICKET_APPROVED: 'TICKET_APPROVED',
  TICKET_REJECTED: 'TICKET_REJECTED',
  VIOLATION_BLOCKED: 'VIOLATION_BLOCKED',
  PACKAGE_EXPORTED: 'PACKAGE_EXPORTED',
});

export const VERIFY_ERROR_CODES = Object.freeze({
  SEQ_MISMATCH: 'SEQ_MISMATCH',
  PREV_HASH_MISMATCH: 'PREV_HASH_MISMATCH',
  ENTRY_HASH_MISMATCH: 'ENTRY_HASH_MISMATCH',
  INVALID_ENTRY: 'INVALID_ENTRY',
  GENESIS_HASH_MISMATCH: 'GENESIS_HASH_MISMATCH',
});

export const TICKET_STATES = Object.freeze({
  DRAFT: 'DRAFT',
  SUBMITTED: 'SUBMITTED',
  APPROVED: 'APPROVED',
  REJECTED: 'REJECTED',
  EXPORTED: 'EXPORTED',
});

export const OPERATOR_ROLES = Object.freeze({
  SUPER_ADMIN: 'SUPER_ADMIN',
  GM_OPERATOR: 'GM_OPERATOR',
  VIEWER: 'VIEWER',
});

export const ALLOWED_OPERATOR_ROLES = Object.freeze(
  new Set([OPERATOR_ROLES.SUPER_ADMIN, OPERATOR_ROLES.GM_OPERATOR])
);

export const ALLOWED_TRANSITIONS = Object.freeze({
  [TICKET_STATES.DRAFT]: Object.freeze([TICKET_STATES.SUBMITTED]),
  [TICKET_STATES.SUBMITTED]: Object.freeze([TICKET_STATES.APPROVED, TICKET_STATES.REJECTED]),
  [TICKET_STATES.APPROVED]: Object.freeze([TICKET_STATES.EXPORTED]),
  [TICKET_STATES.REJECTED]: Object.freeze([]),
  [TICKET_STATES.EXPORTED]: Object.freeze([]),
});

export const ERROR_CODES = Object.freeze({
  SELF_APPROVAL_FORBIDDEN: 'SELF_APPROVAL_FORBIDDEN',
  CHECKER_APPROVAL_REQUIRED: 'CHECKER_APPROVAL_REQUIRED',
  PAYLOAD_TAMPERED: 'PAYLOAD_TAMPERED',
  FINGERPRINT_MISMATCH: 'FINGERPRINT_MISMATCH',
  INSUFFICIENT_ROLE: 'INSUFFICIENT_ROLE',
  INVALID_STATE_TRANSITION: 'INVALID_STATE_TRANSITION',
  INVALID_TICKET: 'INVALID_TICKET',
  INVALID_ACTOR: 'INVALID_ACTOR',
  REASON_REQUIRED: 'REASON_REQUIRED',
  INVALID_PAYLOAD: 'INVALID_PAYLOAD',
  SHA256_UNAVAILABLE: 'SHA256_UNAVAILABLE',
  REPLAY_EXPORT_FORBIDDEN: 'REPLAY_EXPORT_FORBIDDEN',
  AUDIT_CHAIN_CORRUPTED: 'AUDIT_CHAIN_CORRUPTED',
});

export class QuarantineError extends Error {
  constructor(code, message, details = {}) {
    super(message);
    this.name = 'QuarantineError';
    this.code = code;
    this.details = Object.freeze({ ...details });
  }
}

function fail(code, message, details = {}) {
  throw new QuarantineError(code, message, details);
}

// ---------- 运行时无关计时与 SHA-256 ----------

function nowMs() {
  if (globalThis.performance && typeof globalThis.performance.now === 'function') {
    return globalThis.performance.now();
  }
  return Date.now();
}

let nodeCryptoPromise = null;

function isNodeRuntime() {
  return (
    typeof process !== 'undefined' &&
    process !== null &&
    typeof process.versions === 'object' &&
    process.versions !== null &&
    typeof process.versions.node === 'string'
  );
}

function bytesToHex(bytes) {
  let hex = '';
  for (let i = 0; i < bytes.length; i += 1) {
    hex += bytes[i].toString(16).padStart(2, '0');
  }
  return hex;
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
const SHA256_INIT = [
  0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a,
  0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19,
];
const rotr = (val, bits) => (val >>> bits) | (val << (32 - bits));

function sha256CompressBlock(state, view, offset, w) {
  for (let i = 0; i < 16; i += 1) {
    w[i] = view.getUint32(offset + i * 4, false);
  }
  for (let i = 16; i < 64; i += 1) {
    const s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^ (w[i - 15] >>> 3);
    const s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^ (w[i - 2] >>> 10);
    w[i] = (w[i - 16] + s0 + w[i - 7] + s1) >>> 0;
  }
  let [a, b, c, d, e, f, g, h] = state;
  for (let i = 0; i < 64; i += 1) {
    const s1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
    const t1 = (h + s1 + ((e & f) ^ (~e & g)) + SHA256_K[i] + w[i]) >>> 0;
    const s0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
    const t2 = (s0 + ((a & b) ^ (a & c) ^ (b & c))) >>> 0;
    h = g; g = f; f = e; e = (d + t1) >>> 0;
    d = c; c = b; b = a; a = (t1 + t2) >>> 0;
  }
  const next = [a, b, c, d, e, f, g, h];
  for (let i = 0; i < 8; i += 1) {
    state[i] = (state[i] + next[i]) >>> 0;
  }
}

export function sha256FallbackHex(text) {
  if (typeof text !== 'string') {
    fail(ERROR_CODES.INVALID_PAYLOAD, 'SHA-256 输入必须为字符串');
  }
  const bytes = new TextEncoder().encode(text);
  const paddedLen = Math.ceil((bytes.length + 9) / 64) * 64;
  const buf = new Uint8Array(paddedLen);
  buf.set(bytes);
  buf[bytes.length] = 0x80;
  const view = new DataView(buf.buffer);
  const bitLen = BigInt(bytes.length) * 8n;
  view.setUint32(paddedLen - 8, Number((bitLen >> 32n) & 0xffffffffn), false);
  view.setUint32(paddedLen - 4, Number(bitLen & 0xffffffffn), false);
  const state = new Uint32Array(SHA256_INIT);
  const w = new Uint32Array(64);
  for (let off = 0; off < paddedLen; off += 64) {
    sha256CompressBlock(state, view, off, w);
  }
  return Array.from(state, (n) => n.toString(16).padStart(8, '0')).join('');
}

export async function sha256Node(text) {
  if (typeof text !== 'string') {
    throw new TypeError('sha256Node expects a string input');
  }
  if (nodeCryptoPromise === null) {
    nodeCryptoPromise = import('node:crypto');
  }
  const cryptoMod = await nodeCryptoPromise;
  return cryptoMod.createHash('sha256').update(text, 'utf8').digest('hex');
}

export async function sha256WebCrypto(text) {
  if (typeof text !== 'string') {
    throw new TypeError('sha256WebCrypto expects a string input');
  }
  const subtle = globalThis.crypto && globalThis.crypto.subtle;
  if (!subtle || typeof subtle.digest !== 'function') {
    throw new Error('Web Crypto subtle.digest is unavailable in this runtime');
  }
  const encoded = new TextEncoder().encode(text);
  const digestBuffer = await subtle.digest('SHA-256', encoded);
  return bytesToHex(new Uint8Array(digestBuffer));
}

export async function sha256Hex(text, options = {}) {
  if (typeof text !== 'string') {
    fail(ERROR_CODES.INVALID_PAYLOAD, 'SHA-256 输入必须为字符串');
  }
  if (!options.preferWebCrypto && isNodeRuntime()) {
    return sha256Node(text);
  }
  if (globalThis.crypto && globalThis.crypto.subtle && typeof globalThis.crypto.subtle.digest === 'function') {
    return sha256WebCrypto(text);
  }
  return sha256FallbackHex(text);
}

// ---------- BigInt 兼容规范化 JSON、深拷贝与深冻结 ----------

function toJsonInteger(value) {
  if (value <= MAX_SAFE_BIGINT && value >= MIN_SAFE_BIGINT) {
    return Number(value);
  }
  return value.toString();
}

function isPlainObject(value) {
  if (value === null || typeof value !== 'object' || Array.isArray(value)) {
    return false;
  }
  const proto = Object.getPrototypeOf(value);
  return proto === Object.prototype || proto === null;
}

function serializePrimitive(value) {
  if (value === null) {
    return 'null';
  }
  const t = typeof value;
  if (t === 'boolean' || t === 'string') {
    return JSON.stringify(value);
  }
  if (t === 'bigint') {
    return JSON.stringify(toJsonInteger(value));
  }
  if (t === 'number') {
    if (!Number.isFinite(value)) {
      fail(ERROR_CODES.INVALID_PAYLOAD, '载荷包含非有限数值，无法计算规范化摘要');
    }
    return Object.is(value, -0) ? '0' : JSON.stringify(value);
  }
  fail(ERROR_CODES.INVALID_PAYLOAD, `载荷包含不可序列化类型: ${t}`);
}

function serializeCanonicalArray(items, ancestors) {
  const parts = [];
  for (let i = 0; i < items.length; i += 1) {
    const item = items[i];
    if (item === undefined || typeof item === 'function' || typeof item === 'symbol') {
      parts.push('null');
    } else {
      parts.push(serializeCanonicalNode(item, ancestors));
    }
  }
  return `[${parts.join(',')}]`;
}

function serializeCanonicalObject(obj, ancestors) {
  if (!isPlainObject(obj)) {
    fail(ERROR_CODES.INVALID_PAYLOAD, '载荷仅允许普通 JSON 对象、数组与基础类型');
  }
  const keys = Object.keys(obj).sort();
  const parts = [];
  for (let i = 0; i < keys.length; i += 1) {
    const key = keys[i];
    const val = obj[key];
    if (val === undefined || typeof val === 'function' || typeof val === 'symbol') {
      continue;
    }
    parts.push(`${JSON.stringify(key)}:${serializeCanonicalNode(val, ancestors)}`);
  }
  return `{${parts.join(',')}}`;
}

function serializeCanonicalNode(value, ancestors) {
  if (value === null || typeof value !== 'object') {
    return serializePrimitive(value);
  }
  if (ancestors.has(value)) {
    fail(ERROR_CODES.INVALID_PAYLOAD, '载荷存在循环引用，无法计算规范化摘要');
  }
  if (typeof value.toJSON === 'function') {
    return serializeCanonicalNode(value.toJSON(), ancestors);
  }
  ancestors.add(value);
  try {
    if (Array.isArray(value)) {
      return serializeCanonicalArray(value, ancestors);
    }
    return serializeCanonicalObject(value, ancestors);
  } finally {
    ancestors.delete(value);
  }
}

export function canonicalJson(value) {
  if (value === undefined) {
    fail(ERROR_CODES.INVALID_PAYLOAD, '规范化 JSON 输入不能为 undefined');
  }
  return serializeCanonicalNode(value, new Set());
}

export function deepClone(value) {
  return JSON.parse(canonicalJson(value));
}

function freezeNode(value, visited) {
  if (value === null || typeof value !== 'object' || visited.has(value)) {
    return value;
  }
  visited.add(value);
  for (const key of Object.keys(value)) {
    freezeNode(value[key], visited);
  }
  return Object.freeze(value);
}

export function deepFreeze(value) {
  return freezeNode(value, new WeakSet());
}

export function createRehearsalSession() {
  return Object.freeze({
    mode: DEFAULT_MODE,
    readOnly: true,
    allowProductionWrites: false,
    createdAt: new Date().toISOString(),
  });
}

// ---------- PR #1475：单遍 O(N) 复式账本污点溯源、善意第三方赔付与时间点回滚 ----------

const isCharacterAccount = (acc) => typeof acc === 'string' && acc.startsWith('character:');
const isSystemAccount = (acc) => typeof acc === 'string' && acc.startsWith('system:');
const isSystemFeeAccount = (acc) =>
  isSystemAccount(acc) && (acc.endsWith('_fee') || acc.endsWith('_tax') || acc === 'system:fee');

function toSafeIntBigInt(value, fieldName) {
  if (typeof value === 'bigint') {
    return value;
  }
  if (typeof value === 'number' && Number.isSafeInteger(value)) {
    return BigInt(value);
  }
  throw new TypeError(`Invalid integer for ${fieldName}: ${String(value)}`);
}

function normalizeUid(uid) {
  if (uid === undefined || uid === null || uid === 0 || uid === 0n || uid === '0' || uid === '') {
    return '0';
  }
  if (typeof uid === 'bigint') {
    return uid.toString();
  }
  if (typeof uid === 'number') {
    if (!Number.isSafeInteger(uid)) {
      throw new TypeError(`Unsafe numeric item_uid (pass string or BigInt): ${uid}`);
    }
    return String(uid);
  }
  return String(uid).trim();
}

function resolveChannel(row) {
  if (typeof row.channel === 'string' && row.channel.length > 0) {
    return row.channel;
  }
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
  if (src.startsWith('escrow:mail:') || sink.startsWith('escrow:mail:')) {
    return 'MAIL';
  }
  if (isSystemAccount(src) || isSystemAccount(sink)) {
    return 'SYSTEM';
  }
  return 'P2P_TRADE';
}

function resolvePriceRatio(row) {
  if (typeof row.price_ratio === 'number' && Number.isFinite(row.price_ratio)) {
    return row.price_ratio;
  }
  if (typeof row.deal_price === 'number' && typeof row.market_ref_price === 'number' && row.market_ref_price > 0) {
    return row.deal_price / row.market_ref_price;
  }
  return null;
}

function compareEntries(a, b) {
  if (a.timestamp_ms !== b.timestamp_ms) {
    return a.timestamp_ms - b.timestamp_ms;
  }
  if (a.tx_id !== b.tx_id) {
    return a.tx_id - b.tx_id;
  }
  return a.pair_no - b.pair_no;
}

function parseJournalRow(row, index, seenPairs) {
  const deltaBig = toSafeIntBigInt(row.delta_amount, `journal[${index}].delta_amount`);
  if (row.side === -1) {
    if (deltaBig >= 0n) {
      throw new RangeError(`Debit row must have negative delta_amount at index ${index}`);
    }
    return { skip: true, debit: true };
  }
  if (row.side !== undefined && row.side !== null && row.side !== 1) {
    throw new RangeError(`Unsupported side value at index ${index}: ${row.side}`);
  }
  if (deltaBig <= 0n) {
    throw new RangeError(`Transfer amount must be positive at index ${index}`);
  }
  const txId = row.tx_id === undefined ? index + 1 : Number(row.tx_id);
  const pairNo = row.pair_no === undefined ? 1 : Number(row.pair_no);
  if (row.tx_id !== undefined && row.pair_no !== undefined) {
    const dedupKey = `${txId}:${pairNo}`;
    if (seenPairs.has(dedupKey)) {
      return { skip: true, debit: false };
    }
    seenPairs.add(dedupKey);
  }
  if (!Number.isSafeInteger(row.timestamp_ms)) {
    throw new TypeError(`Invalid timestamp_ms at index ${index}`);
  }
  return {
    skip: false,
    entry: {
      tx_id: txId,
      pair_no: pairNo,
      timestamp_ms: row.timestamp_ms,
      source_account: String(row.source_account),
      sink_account: String(row.sink_account),
      asset_type: String(row.asset_type),
      item_uid: normalizeUid(row.item_uid),
      amount: deltaBig,
      reason_opcode: row.reason_opcode === undefined ? 0 : Number(row.reason_opcode),
      channel: resolveChannel(row),
      price_ratio: resolvePriceRatio(row),
    },
  };
}

export function normalizeJournalEntries(rawJournal) {
  if (!Array.isArray(rawJournal)) {
    throw new TypeError('snapshot.journal must be an array');
  }
  const entries = [];
  const seenPairs = new Set();
  let deduplicatedDebitRows = 0;
  let isSorted = true;
  let prev = null;
  for (let i = 0; i < rawJournal.length; i += 1) {
    const parsed = parseJournalRow(rawJournal[i], i, seenPairs);
    if (parsed.skip) {
      if (parsed.debit) {
        deduplicatedDebitRows += 1;
      }
      continue;
    }
    if (prev !== null && compareEntries(prev, parsed.entry) > 0) {
      isSorted = false;
    }
    prev = parsed.entry;
    entries.push(parsed.entry);
  }
  if (!isSorted) {
    entries.sort(compareEntries);
  }
  return { entries, deduplicatedDebitRows };
}

export function buildSplitLineageIndex(uidSplits) {
  const parentByChild = new Map();
  const childrenByParent = new Map();
  if (!Array.isArray(uidSplits)) {
    return { parentByChild, childrenByParent };
  }
  for (let i = 0; i < uidSplits.length; i += 1) {
    const child = normalizeUid(uidSplits[i].child_uid);
    const parent = normalizeUid(uidSplits[i].parent_uid);
    if (child === '0' || parent === '0' || child === parent) {
      continue;
    }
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
  if (rootUid === '0' || taintedUids.has(rootUid)) {
    return;
  }
  const stack = [rootUid];
  while (stack.length > 0) {
    const current = stack.pop();
    if (taintedUids.has(current)) {
      continue;
    }
    taintedUids.add(current);
    const children = childrenByParent.get(current);
    if (children === undefined) {
      continue;
    }
    for (let i = 0; i < children.length; i += 1) {
      stack.push(children[i]);
    }
  }
}

function isUidTaintedInLineage(uid, taintedUids, lineage) {
  if (uid === '0') {
    return false;
  }
  if (taintedUids.has(uid)) {
    return true;
  }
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
  for (const ch of SUPPORTED_CHANNELS) {
    stats.set(ch, {
      tainted_tx_count: 0,
      tainted_gold_volume: 0n,
      tainted_dia_volume: 0n,
      tainted_item_count: 0,
      involved_accounts: new Set(),
    });
  }
  return stats;
}

function recordChannelTaint(channelStats, entry, taintedGold, taintedDia, isTaintedItem) {
  const bucket = channelStats.get(entry.channel);
  if (bucket === undefined) {
    return;
  }
  bucket.tainted_tx_count += 1;
  bucket.tainted_gold_volume += taintedGold;
  bucket.tainted_dia_volume += taintedDia;
  if (isTaintedItem) {
    bucket.tainted_item_count += 1;
  }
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
  if (moved === 0n) {
    return 0n;
  }
  if (isSystemFeeAccount(sink)) {
    state.totalSystemFee += moved;
  } else if (isSystemAccount(sink)) {
    state.totalUnrecovered += moved;
  } else {
    state.balances.set(sink, (state.balances.get(sink) || 0n) + moved);
  }
  return moved;
}

function classifyRecipient(entry, maliciousAccounts, accompliceAccounts, bonaFideCandidates, lowPriceRatio) {
  const sink = entry.sink_account;
  if (!isCharacterAccount(sink)) {
    return;
  }
  if (entry.price_ratio !== null && entry.price_ratio < lowPriceRatio) {
    maliciousAccounts.add(sink);
    accompliceAccounts.add(sink);
    return;
  }
  if (!maliciousAccounts.has(sink)) {
    bonaFideCandidates.add(sink);
  }
}

function resolveMaliciousRole(account, seedAccounts, accompliceAccounts) {
  if (seedAccounts.has(account)) {
    return 'SEED';
  }
  if (accompliceAccounts.has(account)) {
    return 'ACCOMPLICE';
  }
  return 'KNOWN_MALICIOUS';
}

function groupTaintedItemsByHolder(itemHolders) {
  const itemsByAccount = new Map();
  for (const [uid, info] of itemHolders.entries()) {
    if (isSystemAccount(info.holder)) {
      continue;
    }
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
    total_outflow: toJsonInteger(state.totalOutflow),
    total_frozen: toJsonInteger(totalFrozen),
    malicious_frozen: toJsonInteger(mal),
    bona_fide_frozen: toJsonInteger(bf),
    escrow_frozen: toJsonInteger(esc),
    total_system_fee: toJsonInteger(state.totalSystemFee),
    total_unrecovered: toJsonInteger(state.totalUnrecovered),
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
      account,
      freeze_gold: toJsonInteger(g),
      freeze_dia: toJsonInteger(d),
      compensation_gold: toJsonInteger(g),
      compensation_dia: toJsonInteger(d),
      tainted_item_uids: items,
    });
  }
}

function assembleQuarantineBatches(ctx) {
  const itemsByAccount = groupTaintedItemsByHolder(ctx.itemHolders);
  const allAccounts = new Set([
    ...ctx.goldState.balances.keys(),
    ...ctx.diaState.balances.keys(),
    ...ctx.maliciousAccounts,
    ...ctx.bonaFideCandidates,
    ...itemsByAccount.keys(),
  ]);
  const batches = { malicious: [], escrow: [], bonaFide: [] };
  const totals = { malG: 0n, bfG: 0n, escG: 0n, malD: 0n, bfD: 0n, escD: 0n };
  for (const account of allAccounts) {
    classifyAccountHolding(account, ctx, itemsByAccount, batches, totals);
  }
  const byAcc = (a, b) => a.account.localeCompare(b.account);
  const taintedItemList = [...ctx.taintedUids].sort();
  return {
    malicious_freeze_batch: batches.malicious.sort(byAcc),
    escrow_freeze_batch: batches.escrow.sort(byAcc),
    bona_fide_compensation_list: batches.bonaFide.sort(byAcc),
    tainted_item_uids: taintedItemList,
    summary: {
      malicious_account_count: batches.malicious.length,
      bona_fide_character_count: batches.bonaFide.length,
      bona_fide_compensation_gold_total: toJsonInteger(totals.bfG),
      bona_fide_compensation_dia_total: toJsonInteger(totals.bfD),
      tainted_item_count: taintedItemList.length,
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
      recordChannelTaint(ctx.channelStats, entry, isGold ? moved : 0n, isGold ? 0n : moved, false);
    }
    return;
  }
  if (!entry.asset_type.startsWith('ITEM:') || entry.item_uid === '0') {
    return;
  }
  const tainted = ctx.seedAccounts.has(entry.source_account) || isUidTaintedInLineage(entry.item_uid, ctx.taintedUids, ctx.lineage);
  if (!tainted) {
    return;
  }
  markUidSubtree(entry.item_uid, ctx.taintedUids, ctx.lineage.childrenByParent);
  ctx.itemHolders.set(entry.item_uid, { holder: entry.sink_account, asset_type: entry.asset_type, units: entry.amount });
  classifyRecipient(entry, ctx.maliciousAccounts, ctx.accompliceAccounts, ctx.bonaFideCandidates, ctx.lowPriceRatio);
  recordChannelTaint(ctx.channelStats, entry, 0n, 0n, true);
}

export function evaluateTaintPropagation(entries, lineage, seeds, options = {}) {
  const incidentStartMs = options.incident_start_ms === undefined ? 0 : options.incident_start_ms;
  const seedAccounts = new Set(seeds.seed_accounts || []);
  const taintedUids = new Set();
  for (const uid of seeds.seed_item_uids || []) {
    markUidSubtree(normalizeUid(uid), taintedUids, lineage.childrenByParent);
  }
  const ctx = {
    lineage,
    seedAccounts,
    maliciousAccounts: new Set([...seedAccounts, ...(seeds.known_malicious_accounts || [])]),
    accompliceAccounts: new Set(),
    bonaFideCandidates: new Set(),
    goldState: { balances: new Map(), totalOutflow: 0n, totalSystemFee: 0n, totalUnrecovered: 0n },
    diaState: { balances: new Map(), totalOutflow: 0n, totalSystemFee: 0n, totalUnrecovered: 0n },
    taintedUids,
    itemHolders: new Map(),
    channelStats: createChannelStats(),
    lowPriceRatio: options.low_price_ratio_threshold === undefined ? DEFAULT_LOW_PRICE_RATIO : options.low_price_ratio_threshold,
  };
  for (let i = 0; i < entries.length; i += 1) {
    if (entries[i].timestamp_ms >= incidentStartMs) {
      processTaintEntry(entries[i], ctx);
    }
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
    if (srcIsChar) { getOrCreateCharDelta(charMap, entry.source_account).gold -= entry.amount; }
    if (sinkIsChar) { getOrCreateCharDelta(charMap, entry.sink_account).gold += entry.amount; }
    return;
  }
  if (entry.asset_type === 'DIA') {
    if (srcIsChar) { getOrCreateCharDelta(charMap, entry.source_account).dia -= entry.amount; }
    if (sinkIsChar) { getOrCreateCharDelta(charMap, entry.sink_account).dia += entry.amount; }
    return;
  }
  if (!entry.asset_type.startsWith('ITEM:')) {
    return;
  }
  if (srcIsChar) { getOrCreateCharDelta(charMap, entry.source_account).itemOut += 1; }
  if (sinkIsChar) { getOrCreateCharDelta(charMap, entry.sink_account).itemIn += 1; }
  itemFlows.push({
    tx_id: entry.tx_id,
    timestamp_ms: entry.timestamp_ms,
    source_account: entry.source_account,
    sink_account: entry.sink_account,
    asset_type: entry.asset_type,
    item_uid: entry.item_uid,
    delta_amount: toJsonInteger(entry.amount),
    channel: entry.channel,
  });
}

export function evaluatePointInTimeRollback(entries, rollbackAtMs) {
  const charMap = new Map();
  const itemFlows = [];
  for (let i = 0; i < entries.length; i += 1) {
    if (entries[i].timestamp_ms > rollbackAtMs) {
      accumulateRollbackEntry(entries[i], charMap, itemFlows);
    }
  }
  let goldPos = 0n;
  let goldNeg = 0n;
  let diaPos = 0n;
  let diaNeg = 0n;
  const characterDeltas = [];
  for (const [account, rec] of charMap.entries()) {
    if (rec.gold === 0n && rec.dia === 0n && rec.itemIn === 0 && rec.itemOut === 0) {
      continue;
    }
    if (rec.gold > 0n) { goldPos += rec.gold; } else { goldNeg += rec.gold; }
    if (rec.dia > 0n) { diaPos += rec.dia; } else { diaNeg += rec.dia; }
    characterDeltas.push({
      account,
      gold_delta: toJsonInteger(rec.gold),
      dia_delta: toJsonInteger(rec.dia),
      rollback_gold_adjustment: toJsonInteger(-rec.gold),
      rollback_dia_adjustment: toJsonInteger(-rec.dia),
      item_in_count: rec.itemIn,
      item_out_count: rec.itemOut,
    });
  }
  characterDeltas.sort((a, b) => a.account.localeCompare(b.account));
  return {
    rollback_at_ms: rollbackAtMs,
    affected_characters: characterDeltas.length,
    gold_delta_total: { positive: toJsonInteger(goldPos), negative: toJsonInteger(goldNeg), net: toJsonInteger(goldPos + goldNeg) },
    dia_delta_total: { positive: toJsonInteger(diaPos), negative: toJsonInteger(diaNeg), net: toJsonInteger(diaPos + diaNeg) },
    item_flow_count: itemFlows.length,
    character_deltas: characterDeltas,
    item_flows: itemFlows,
  };
}

export function buildCircuitBreakerRecommendations(channelStats, options = {}) {
  const ttlMs = options.circuit_breaker_ttl_ms === undefined ? DEFAULT_CIRCUIT_BREAKER_TTL_MS : options.circuit_breaker_ttl_ms;
  const minCount = options.min_channel_tainted_tx === undefined ? 1 : options.min_channel_tainted_tx;
  const recommendations = [];
  for (const [channel, stat] of channelStats.entries()) {
    if (stat.tainted_tx_count < minCount) {
      continue;
    }
    let severity = 'MEDIUM';
    if (stat.tainted_tx_count >= 50 || stat.tainted_gold_volume >= 1000000n || stat.tainted_dia_volume >= 10000n) {
      severity = 'CRITICAL';
    } else if (stat.tainted_tx_count >= 10 || stat.tainted_gold_volume >= 100000n) {
      severity = 'HIGH';
    }
    recommendations.push({
      ticket_type: 'CIRCUIT_BREAKER_FREEZE',
      channel,
      severity,
      ttl_ms: ttlMs,
      reason: `Detected ${stat.tainted_tx_count} tainted transfers (${stat.tainted_gold_volume} GOLD, ${stat.tainted_dia_volume} DIA, ${stat.tainted_item_count} items) on ${channel}`,
      unfreeze_preconditions: ['ALL_MALICIOUS_ACCOUNTS_FROZEN', 'TAINTED_ESCROW_RECLAIMED', 'MAKER_CHECKER_DUAL_APPROVAL'],
      metrics: {
        tainted_tx_count: stat.tainted_tx_count,
        tainted_gold_volume: toJsonInteger(stat.tainted_gold_volume),
        tainted_dia_volume: toJsonInteger(stat.tainted_dia_volume),
        tainted_item_count: stat.tainted_item_count,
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
      ticket_type: 'QUARANTINE_FREEZE_BATCH',
      target_accounts: quarantine.malicious_freeze_batch,
      escrow_accounts: quarantine.escrow_freeze_batch,
      tainted_item_uids: quarantine.tainted_item_uids,
    },
    compensation_batch_ticket: {
      ticket_type: 'BONA_FIDE_COMPENSATION_BATCH',
      recipients: quarantine.bona_fide_compensation_list,
      total_gold: quarantine.summary.bona_fide_compensation_gold_total,
      total_dia: quarantine.summary.bona_fide_compensation_dia_total,
      conservation_verified: quarantine.conservation.gold.balanced && quarantine.conservation.dia.balanced,
    },
    rollback_assessment_ticket: {
      ticket_type: 'POINT_IN_TIME_ROLLBACK_ASSESSMENT',
      rollback_at_ms: rollback.rollback_at_ms,
      affected_characters: rollback.affected_characters,
      gold_delta_total: rollback.gold_delta_total,
      dia_delta_total: rollback.dia_delta_total,
      item_flow_count: rollback.item_flow_count,
    },
  };
}

export function runQuarantineRehearsal(snapshot, options = {}) {
  const startedAt = nowMs();
  const incidentStartMs = options.incident_start_ms === undefined ? 0 : options.incident_start_ms;
  const rollbackAtMs = options.rollback_at_ms === undefined ? incidentStartMs : options.rollback_at_ms;
  const { entries, deduplicatedDebitRows } = normalizeJournalEntries(snapshot.journal || []);
  const lineage = buildSplitLineageIndex(snapshot.uid_splits || []);
  const { quarantine, channelStats } = evaluateTaintPropagation(entries, lineage, snapshot.seeds || {}, options);
  const rollback = evaluatePointInTimeRollback(entries, rollbackAtMs);
  const circuitBreakers = buildCircuitBreakerRecommendations(channelStats, options);
  return {
    schema_version: '1.0',
    mode: DEFAULT_MODE,
    generated_at_ms: Date.now(),
    timing_ms: Number((nowMs() - startedAt).toFixed(3)),
    input_summary: {
      raw_journal_rows: (snapshot.journal || []).length,
      normalized_transfers: entries.length,
      deduplicated_debit_rows: deduplicatedDebitRows,
      uid_split_edges: (snapshot.uid_splits || []).length,
      incident_start_ms: incidentStartMs,
      rollback_at_ms: rollbackAtMs,
    },
    circuit_breaker_recommendations: circuitBreakers,
    quarantine_and_compensation: quarantine,
    point_in_time_rollback: rollback,
    maker_checker_payloads: buildMakerCheckerPayloads(circuitBreakers, quarantine, rollback),
  };
}

// ---------- PR #1477：UI 快照三类预案预演 ----------

function assertValidUiSnapshot(snapshot) {
  if (!snapshot || typeof snapshot !== 'object' || !Array.isArray(snapshot.transactions)) {
    throw new Error('快照数据无效：必须包含 transactions 数组');
  }
}

function parseTimestampMs(raw) {
  if (typeof raw === 'number' && Number.isFinite(raw)) {
    return raw;
  }
  const parsed = Date.parse(String(raw));
  if (Number.isNaN(parsed)) {
    throw new Error(`无效时间戳: ${raw}`);
  }
  return parsed;
}

export function rehearseCircuitBreaker(snapshot, options = {}) {
  assertValidUiSnapshot(snapshot);
  const rawChannels = Array.isArray(options.channels) ? options.channels : SUPPORTED_CHANNELS;
  const channels = rawChannels.filter((ch) => SUPPORTED_CHANNELS.includes(ch));
  if (channels.length === 0) {
    throw new Error('至少需要选择一个合法熔断渠道');
  }
  const scope = String(options.scope || '全服经济节点').trim();
  const durationMinutes = Math.max(5, Number(options.durationMinutes) || 60);
  const releaseConditions = Array.isArray(options.releaseConditions) && options.releaseConditions.length > 0
    ? options.releaseConditions
    : [...DEFAULT_RELEASE_CONDITIONS];

  const statsMap = new Map(channels.map((ch) => [ch, { count: 0, gold: 0, diamonds: 0, actors: new Set() }]));
  for (const tx of snapshot.transactions) {
    const bucket = statsMap.get(tx.channel);
    if (!bucket) { continue; }
    bucket.count += 1;
    bucket.gold += Number(tx.gold) || 0;
    bucket.diamonds += Number(tx.diamonds) || 0;
    if (tx.fromChar) { bucket.actors.add(tx.fromChar); }
    if (tx.toChar) { bucket.actors.add(tx.toChar); }
  }

  const allActors = new Set();
  const frozenChannels = channels.map((ch) => {
    const st = statsMap.get(ch);
    st.actors.forEach((a) => allActors.add(a));
    return {
      channel: ch,
      label: CHANNEL_LABELS[ch],
      scope,
      durationMinutes,
      affectedTxCount: st.count,
      blockedGold: st.gold,
      blockedDiamonds: st.diamonds,
      affectedPlayers: st.actors.size,
      releaseConditions,
    };
  });
  return {
    planType: 'CIRCUIT_BREAKER',
    mode: DEFAULT_MODE,
    scope,
    durationMinutes,
    releaseConditions,
    frozenChannels,
    summary: {
      channelCount: frozenChannels.length,
      affectedTxCount: frozenChannels.reduce((s, r) => s + r.affectedTxCount, 0),
      blockedGold: frozenChannels.reduce((s, r) => s + r.blockedGold, 0),
      blockedDiamonds: frozenChannels.reduce((s, r) => s + r.blockedDiamonds, 0),
      affectedPlayers: allActors.size,
    },
  };
}

function seedTaintedAccounts(seeds) {
  const taintedAccounts = new Map();
  const freezeMap = new Map();
  for (const seed of seeds) {
    const isObj = typeof seed === 'object' && seed !== null;
    const charName = typeof seed === 'string' ? seed : seed.characterName;
    const seedBatch = isObj && seed.batchId ? seed.batchId : `SEED-${charName}`;
    taintedAccounts.set(charName, 0);
    freezeMap.set(seedBatch, {
      batchId: seedBatch,
      accountId: (isObj && seed.accountId) || charName,
      characterName: charName,
      taintDepth: 0,
      frozenGold: isObj ? Number(seed.gold) || 0 : 0,
      frozenDiamonds: isObj ? Number(seed.diamonds) || 0 : 0,
      frozenItems: isObj && Array.isArray(seed.items) ? [...seed.items] : [],
      reason: '黑金源头批次直接隔离',
    });
  }
  return { taintedAccounts, freezeMap };
}

function classifyQuarantineFlow(tx, taintedAccounts, maxHops, freezeMap, compList) {
  const srcDepth = taintedAccounts.get(tx.fromChar);
  if (srcDepth === undefined || srcDepth >= maxHops) {
    return;
  }
  const gold = Number(tx.gold) || 0;
  const diamonds = Number(tx.diamonds) || 0;
  if (tx.channel === 'AUCTION_HOUSE' && tx.bonaFideThirdParty === true) {
    compList.push({
      accountId: tx.toAccount || tx.toChar,
      characterName: tx.toChar,
      originalTxId: tx.id,
      taintedGoldSeized: gold,
      compensateGold: gold,
      compensateDiamonds: diamonds,
      restoreItems: Array.isArray(tx.items) ? tx.items : [],
      basis: '拍卖行市价正常成交，属无辜善意第三方，追缴黑金后等额赔付',
    });
    return;
  }
  const nextDepth = srcDepth + 1;
  const prevDepth = taintedAccounts.get(tx.toChar);
  if (prevDepth === undefined || nextDepth < prevDepth) {
    taintedAccounts.set(tx.toChar, nextDepth);
  }
  const batchKey = tx.batchId || `BATCH-${tx.toChar}`;
  const entry = freezeMap.get(batchKey) || {
    batchId: batchKey,
    accountId: tx.toAccount || tx.toChar,
    characterName: tx.toChar,
    taintDepth: nextDepth,
    frozenGold: 0,
    frozenDiamonds: 0,
    frozenItems: [],
    reason: `污点传播第 ${nextDepth} 跳 (${tx.channel})`,
  };
  entry.frozenGold += gold;
  entry.frozenDiamonds += diamonds;
  if (Array.isArray(tx.items)) {
    entry.frozenItems.push(...tx.items);
  }
  freezeMap.set(batchKey, entry);
}

export function rehearseAssetQuarantine(snapshot, options = {}) {
  assertValidUiSnapshot(snapshot);
  const seeds = Array.isArray(options.taintSeeds) && options.taintSeeds.length > 0
    ? options.taintSeeds
    : (snapshot.taintSeeds || []);
  if (seeds.length === 0) {
    throw new Error('资产隔离预演需要至少一个污点源账号 (taintSeeds)');
  }
  const maxHops = Math.max(1, Number(options.maxHops) || 3);
  const { taintedAccounts, freezeMap } = seedTaintedAccounts(seeds);
  const innocentCompensations = [];
  const sortedTxs = [...snapshot.transactions].sort((a, b) => parseTimestampMs(a.ts) - parseTimestampMs(b.ts));
  for (const tx of sortedTxs) {
    classifyQuarantineFlow(tx, taintedAccounts, maxHops, freezeMap, innocentCompensations);
  }
  const freezeBatches = Array.from(freezeMap.values());
  return {
    planType: 'ASSET_QUARANTINE',
    mode: DEFAULT_MODE,
    maxHops,
    freezeBatches,
    innocentCompensations,
    summary: {
      freezeBatchCount: freezeBatches.length,
      totalFrozenGold: freezeBatches.reduce((s, b) => s + b.frozenGold, 0),
      totalFrozenDiamonds: freezeBatches.reduce((s, b) => s + b.frozenDiamonds, 0),
      innocentThirdPartyCount: innocentCompensations.length,
      totalCompensateGold: innocentCompensations.reduce((s, c) => s + c.compensateGold, 0),
      totalCompensateDiamonds: innocentCompensations.reduce((s, c) => s + c.compensateDiamonds, 0),
    },
  };
}

function recordUiDelta(deltaMap, charName, goldChange, diamondChange) {
  let rec = deltaMap.get(charName);
  if (!rec) {
    rec = { characterName: charName, goldDelta: 0, diamondDelta: 0, revertedTxCount: 0 };
    deltaMap.set(charName, rec);
  }
  rec.goldDelta += goldChange;
  rec.diamondDelta += diamondChange;
  rec.revertedTxCount += 1;
}

function pushUiItemFlows(tx, itemFlows) {
  if (!Array.isArray(tx.items) || tx.items.length === 0) {
    return;
  }
  for (let j = 0; j < tx.items.length; j += 1) {
    const item = tx.items[j];
    itemFlows.push({
      txId: tx.id,
      ts: tx.ts,
      channel: tx.channel,
      itemId: item.itemId,
      itemName: item.itemName,
      quantity: Number(item.quantity) || 1,
      fromChar: tx.fromChar,
      toChar: tx.toChar,
      revertAction: `从 ${tx.toChar} 回收到 ${tx.fromChar}`,
    });
  }
}

export function rehearsePointInTimeRollback(snapshot, options = {}) {
  assertValidUiSnapshot(snapshot);
  const targetMs = parseTimestampMs(options.targetTimestamp);
  const channelFilter = Array.isArray(options.channels) && options.channels.length > 0
    ? new Set(options.channels)
    : null;
  const startedAt = nowMs();
  const deltaMap = new Map();
  const itemFlows = [];
  let revertedTxCount = 0;
  let grossGoldDelta = 0;
  let grossDiamondDelta = 0;

  for (let i = 0; i < snapshot.transactions.length; i += 1) {
    const tx = snapshot.transactions[i];
    const txMs = typeof tx.ts === 'number' ? tx.ts : Date.parse(tx.ts);
    if (txMs <= targetMs) { continue; }
    if (channelFilter && !channelFilter.has(tx.channel)) { continue; }
    revertedTxCount += 1;
    const gold = Number(tx.gold) || 0;
    const diamonds = Number(tx.diamonds) || 0;
    grossGoldDelta += gold;
    grossDiamondDelta += diamonds;
    if (tx.fromChar) { recordUiDelta(deltaMap, tx.fromChar, gold, diamonds); }
    if (tx.toChar) { recordUiDelta(deltaMap, tx.toChar, -gold, -diamonds); }
    pushUiItemFlows(tx, itemFlows);
  }
  const elapsedMs = Number((nowMs() - startedAt).toFixed(2));
  const characterDeltas = Array.from(deltaMap.values());
  return {
    planType: 'POINT_IN_TIME_ROLLBACK',
    mode: DEFAULT_MODE,
    targetTimestamp: new Date(targetMs).toISOString(),
    scannedTxCount: snapshot.transactions.length,
    revertedTxCount,
    elapsedMs,
    characterDeltas,
    itemFlows,
    summary: {
      affectedCharactersCount: characterDeltas.length,
      totalGoldDelta: grossGoldDelta,
      totalDiamondDelta: grossDiamondDelta,
      revertedItemFlowCount: itemFlows.length,
      revertedTxCount,
      elapsedMs,
    },
  };
}

export function buildSampleIncidentSnapshot() {
  return {
    snapshotId: 'SNAP-20261230-AH-SWEEP-01',
    exportedAt: '2026-12-30T10:15:00.000Z',
    incidentNote: '工作室利用副本结算异常刷金并扫货拍卖行高价值强化石',
    taintSeeds: [
      { batchId: 'BATCH-DUP-001', accountId: 'ACC-9001', characterName: 'StudioBot_A1', gold: 85000000, diamonds: 12000, items: [] },
      { batchId: 'BATCH-DUP-002', accountId: 'ACC-9002', characterName: 'StudioBot_A2', gold: 42000000, diamonds: 6000, items: [] },
    ],
    transactions: [
      { id: 'TX-1001', ts: '2026-12-30T10:00:10.000Z', channel: 'P2P_TRADE', fromChar: 'StudioBot_A1', toChar: 'Mule_Transfer01', toAccount: 'ACC-9010', gold: 30000000, diamonds: 2000, batchId: 'BATCH-MULE-01', items: [{ itemId: 51001, itemName: '以太强化石 +15', quantity: 20 }] },
      { id: 'TX-1002', ts: '2026-12-30T10:02:45.000Z', channel: 'AUCTION_HOUSE', fromChar: 'Mule_Transfer01', toChar: 'InnocentKnight', toAccount: 'ACC-3012', gold: 18500000, diamonds: 0, bonaFideThirdParty: true, items: [{ itemId: 88012, itemName: '极寒魔剑·传说', quantity: 1 }] },
      { id: 'TX-1003', ts: '2026-12-30T10:05:20.000Z', channel: 'GUILD_STORAGE', fromChar: 'StudioBot_A2', toChar: 'VaultKeeper_X', toAccount: 'ACC-9025', gold: 25000000, diamonds: 3500, batchId: 'BATCH-GUILD-02', items: [{ itemId: 62004, itemName: '魔力结晶箱', quantity: 50 }] },
      { id: 'TX-1004', ts: '2026-12-30T10:08:00.000Z', channel: 'AUCTION_HOUSE', fromChar: 'StudioBot_A1', toChar: 'InnocentMage', toAccount: 'ACC-3088', gold: 12400000, diamonds: 500, bonaFideThirdParty: true, items: [{ itemId: 74009, itemName: '星界护符', quantity: 2 }] },
      { id: 'TX-1005', ts: '2026-12-30T10:11:30.000Z', channel: 'P2P_TRADE', fromChar: 'VaultKeeper_X', toChar: 'WashAccount_99', toAccount: 'ACC-9099', gold: 15000000, diamonds: 1500, batchId: 'BATCH-WASH-03', items: [{ itemId: 62004, itemName: '魔力结晶箱', quantity: 30 }] },
    ],
  };
}

// ---------- PR #1481：Maker-Checker 强状态机（含深冻结与一次性防重放导出） ----------

const exportedTicketRegistry = new Set();

export function normalizeOperatorId(account) {
  return typeof account === 'string' ? account.trim().toLowerCase() : '';
}

export function normalizeRole(role) {
  return typeof role === 'string' ? role.trim().toUpperCase() : '';
}

export function validateOperatorRole(role, actorLabel) {
  const normalized = normalizeRole(role);
  if (!ALLOWED_OPERATOR_ROLES.has(normalized)) {
    fail(ERROR_CODES.INSUFFICIENT_ROLE, `${actorLabel} 角色无权执行应急隔离审批操作: ${normalized || 'EMPTY'}`, {
      actor: actorLabel,
      role: normalized || null,
    });
  }
  return normalized;
}

export function validateActor(actorId, actorRole, actorLabel) {
  const normalizedId = normalizeOperatorId(actorId);
  if (!normalizedId) {
    fail(ERROR_CODES.INVALID_ACTOR, `${actorLabel} 身份标识不能为空`, { actor: actorLabel });
  }
  return { rawId: actorId.trim(), normalizedId, role: validateOperatorRole(actorRole, actorLabel) };
}

export function validateReason(reason, label = '复核原因') {
  if (typeof reason !== 'string' || reason.trim().length === 0) {
    fail(ERROR_CODES.REASON_REQUIRED, `${label}不能为空或纯空白`, { field: label });
  }
  return reason.trim();
}

export async function computePayloadSha256(actionPayload, options = {}) {
  if (!isPlainObject(actionPayload)) {
    fail(ERROR_CODES.INVALID_PAYLOAD, 'action_payload 必须为非空普通对象');
  }
  return sha256Hex(canonicalJson(actionPayload), options);
}

function assertTicketObject(ticket) {
  if (!ticket || typeof ticket !== 'object') {
    fail(ERROR_CODES.INVALID_TICKET, '工单对象不能为空');
  }
  if (typeof ticket.ticket_id !== 'string' || ticket.ticket_id.trim().length === 0) {
    fail(ERROR_CODES.INVALID_TICKET, '工单缺少有效的 ticket_id');
  }
}

function assertTransitionAllowed(ticket, targetState) {
  const allowed = ALLOWED_TRANSITIONS[ticket.state];
  if (!allowed || !allowed.includes(targetState)) {
    const from = ticket.state || null;
    fail(
      ERROR_CODES.INVALID_STATE_TRANSITION,
      `禁止非法状态迁移: ${from || 'UNKNOWN'} -> ${targetState}`,
      { ticket_id: ticket.ticket_id, from, to: targetState }
    );
  }
}

function assertDistinctOperators(makerNormalized, checkerNormalized, ticketId) {
  if (makerNormalized === checkerNormalized) {
    fail(
      ERROR_CODES.SELF_APPROVAL_FORBIDDEN,
      `禁止单人自审: 发起人与复核人归一化身份均为 ${makerNormalized}`,
      { ticket_id: ticketId, operator_id: makerNormalized }
    );
  }
}

function normalizeDigestInput(hashValue) {
  return typeof hashValue === 'string' ? hashValue.trim().toLowerCase() : '';
}

function createTicketAuditRecord(action, fromState, toState, actor, timestamp, extra = {}) {
  return {
    action,
    from_state: fromState,
    to_state: toState,
    actor_id: actor.rawId,
    actor_role: actor.role,
    timestamp,
    ...extra,
  };
}

function appendTicketAudit(ticket, entry) {
  const prior = Array.isArray(ticket.audit_log) ? deepClone(ticket.audit_log) : [];
  prior.push(entry);
  return prior;
}

async function verifySubmittedPayloadIntegrity(ticket, cryptoOptions) {
  const recomputedHash = await computePayloadSha256(ticket.action_payload, cryptoOptions);
  const lockedHash = normalizeDigestInput(ticket.payload_sha256);
  if (!HEX_SHA256_PATTERN.test(lockedHash) || recomputedHash !== lockedHash) {
    fail(ERROR_CODES.PAYLOAD_TAMPERED, '检测到已提交工单载荷摘要不一致，疑似提交后篡改', {
      ticket_id: ticket.ticket_id,
      expected_sha256: lockedHash || null,
      recomputed_sha256: recomputedHash,
    });
  }
  return recomputedHash;
}

async function validateCheckerDecision(ticket, targetState, params, reasonLabel) {
  assertTicketObject(ticket);
  assertTransitionAllowed(ticket, targetState);
  const maker = validateActor(ticket.maker_id, ticket.maker_role, '发起人(Maker)');
  const checker = validateActor(params.checkerId, params.checkerRole, '复核人(Checker)');
  const cleanReason = validateReason(params.reason, reasonLabel);
  assertDistinctOperators(maker.normalizedId, checker.normalizedId, ticket.ticket_id);
  const recomputedHash = await verifySubmittedPayloadIntegrity(ticket, params.cryptoOptions || {});
  return { checker, cleanReason, recomputedHash };
}

function applyCheckerDecision(ticket, { state, action, checker, cleanReason, timestamp, extraFields, auditExtra }) {
  const auditLog = appendTicketAudit(
    ticket,
    createTicketAuditRecord(action, ticket.state, state, checker, timestamp, {
      reason: cleanReason,
      ...auditExtra,
    })
  );
  return deepFreeze({
    ...deepClone(ticket),
    state,
    checker_id: checker.rawId,
    checker_normalized_id: checker.normalizedId,
    checker_role: checker.role,
    checker_reason: cleanReason,
    ...extraFields,
    audit_log: auditLog,
  });
}

export function createDraftTicket({
  ticketId,
  actionPayload,
  makerId,
  makerRole,
  summary = '',
  createdAt = new Date().toISOString(),
}) {
  if (typeof ticketId !== 'string' || ticketId.trim().length === 0) {
    fail(ERROR_CODES.INVALID_TICKET, 'ticketId 不能为空');
  }
  if (!isPlainObject(actionPayload)) {
    fail(ERROR_CODES.INVALID_PAYLOAD, 'actionPayload 必须为非空普通对象');
  }
  const maker = validateActor(makerId, makerRole, '发起人(Maker)');
  return deepFreeze({
    ticket_id: ticketId.trim(),
    state: TICKET_STATES.DRAFT,
    summary: typeof summary === 'string' ? summary.trim() : '',
    action_payload: deepClone(actionPayload),
    payload_sha256: null,
    maker_id: maker.rawId,
    maker_normalized_id: maker.normalizedId,
    maker_role: maker.role,
    checker_id: null,
    checker_normalized_id: null,
    checker_role: null,
    checker_reason: null,
    checker_confirmed_hash: null,
    created_at: createdAt,
    submitted_at: null,
    approved_at: null,
    rejected_at: null,
    exported_at: null,
    audit_log: [createTicketAuditRecord('CREATE_DRAFT', null, TICKET_STATES.DRAFT, maker, createdAt)],
  });
}

export async function submitTicket(
  ticket,
  { submittedAt = new Date().toISOString(), cryptoOptions = {} } = {}
) {
  assertTicketObject(ticket);
  assertTransitionAllowed(ticket, TICKET_STATES.SUBMITTED);
  const maker = validateActor(ticket.maker_id, ticket.maker_role, '发起人(Maker)');
  const payloadCopy = deepClone(ticket.action_payload);
  const payloadSha256 = await computePayloadSha256(payloadCopy, cryptoOptions);
  const auditLog = appendTicketAudit(
    ticket,
    createTicketAuditRecord('SUBMIT', ticket.state, TICKET_STATES.SUBMITTED, maker, submittedAt, {
      payload_sha256: payloadSha256,
    })
  );
  return deepFreeze({
    ...deepClone(ticket),
    state: TICKET_STATES.SUBMITTED,
    action_payload: payloadCopy,
    payload_sha256: payloadSha256,
    maker_id: maker.rawId,
    maker_normalized_id: maker.normalizedId,
    maker_role: maker.role,
    submitted_at: submittedAt,
    audit_log: auditLog,
  });
}

export async function approveTicket(ticket, params) {
  const approvedAt = params.approvedAt || new Date().toISOString();
  const { checker, cleanReason, recomputedHash } = await validateCheckerDecision(
    ticket,
    TICKET_STATES.APPROVED,
    params,
    '复核原因'
  );
  const confirmed = normalizeDigestInput(params.confirmedHash);
  if (!HEX_SHA256_PATTERN.test(confirmed) || confirmed !== recomputedHash) {
    fail(ERROR_CODES.FINGERPRINT_MISMATCH, '复核人确认的 payload_sha256 指纹与工单载荷摘要不匹配', {
      ticket_id: ticket.ticket_id,
      expected_sha256: recomputedHash,
      confirmed_sha256: confirmed || null,
    });
  }
  return applyCheckerDecision(ticket, {
    state: TICKET_STATES.APPROVED,
    action: 'APPROVE',
    checker,
    cleanReason,
    timestamp: approvedAt,
    extraFields: { checker_confirmed_hash: confirmed, approved_at: approvedAt },
    auditExtra: { confirmed_hash: confirmed },
  });
}

export async function rejectTicket(ticket, params) {
  const rejectedAt = params.rejectedAt || new Date().toISOString();
  const { checker, cleanReason } = await validateCheckerDecision(
    ticket,
    TICKET_STATES.REJECTED,
    params,
    '驳回原因'
  );
  return applyCheckerDecision(ticket, {
    state: TICKET_STATES.REJECTED,
    action: 'REJECT',
    checker,
    cleanReason,
    timestamp: rejectedAt,
    extraFields: { rejected_at: rejectedAt },
    auditExtra: {},
  });
}

function assertExportableState(ticket) {
  const unapproved = new Set([TICKET_STATES.DRAFT, TICKET_STATES.SUBMITTED, TICKET_STATES.REJECTED]);
  if (unapproved.has(ticket.state)) {
    fail(
      ERROR_CODES.CHECKER_APPROVAL_REQUIRED,
      `工单处于 ${ticket.state} 状态，未经复核人批准禁止导出签核执行包`,
      { ticket_id: ticket.ticket_id, state: ticket.state }
    );
  }
  assertTransitionAllowed(ticket, TICKET_STATES.EXPORTED);
}

async function verifyThreeWayDigest(ticket, cryptoOptions) {
  const recomputedHash = await verifySubmittedPayloadIntegrity(ticket, cryptoOptions);
  const confirmedHash = normalizeDigestInput(ticket.checker_confirmed_hash);
  if (!HEX_SHA256_PATTERN.test(confirmedHash) || confirmedHash !== recomputedHash || confirmedHash !== ticket.payload_sha256) {
    fail(ERROR_CODES.FINGERPRINT_MISMATCH, '导出前二次复验失败：复核确认指纹与载荷摘要三方不一致', {
      ticket_id: ticket.ticket_id,
      payload_sha256: ticket.payload_sha256,
      checker_confirmed_hash: confirmedHash || null,
      recomputed_sha256: recomputedHash,
    });
  }
  return recomputedHash;
}

function buildSignedPackage(exportedTicket, maker, checker, cleanReason, verifiedHash, auditSummary) {
  return deepFreeze({
    schema_version: 'quarantine-signed-package/v1',
    mode: DEFAULT_MODE,
    execution_policy: 'OFFLINE_MANUAL_CHANGE_ONLY',
    offline_only: true,
    ticket_id: exportedTicket.ticket_id,
    state: TICKET_STATES.EXPORTED,
    payload_sha256: verifiedHash,
    canonical_payload_json: canonicalJson(exportedTicket.action_payload),
    action_payload: deepClone(exportedTicket.action_payload),
    maker: { id: maker.rawId, normalized_id: maker.normalizedId, role: maker.role, submitted_at: exportedTicket.submitted_at },
    checker: { id: checker.rawId, normalized_id: checker.normalizedId, role: checker.role, reason: cleanReason, confirmed_hash: verifiedHash, approved_at: exportedTicket.approved_at },
    exported_at: exportedTicket.exported_at,
    audit_chain_tail_hash: auditSummary ? auditSummary.tail_hash : null,
    audit_chain_total: auditSummary ? auditSummary.total : null,
    audit_log: deepClone(exportedTicket.audit_log),
  });
}

export async function exportSignedPackage(
  ticket,
  { exportedAt = new Date().toISOString(), cryptoOptions = {}, auditChain = null } = {}
) {
  assertTicketObject(ticket);
  assertExportableState(ticket);
  const maker = validateActor(ticket.maker_id, ticket.maker_role, '发起人(Maker)');
  const checker = validateActor(ticket.checker_id, ticket.checker_role, '复核人(Checker)');
  const cleanReason = validateReason(ticket.checker_reason, '复核原因');
  assertDistinctOperators(maker.normalizedId, checker.normalizedId, ticket.ticket_id);
  const verifiedHash = await verifyThreeWayDigest(ticket, cryptoOptions);

  const replayKey = `${ticket.ticket_id}:${verifiedHash}`;
  if (exportedTicketRegistry.has(replayKey)) {
    fail(ERROR_CODES.REPLAY_EXPORT_FORBIDDEN, `禁止重放导出：工单 ${ticket.ticket_id} 已完成一次性签核导出`, {
      ticket_id: ticket.ticket_id,
      payload_sha256: verifiedHash,
    });
  }

  let auditSummary = null;
  if (auditChain !== null) {
    const chainReport = await verifyAuditChain(auditChain);
    if (!chainReport.valid) {
      fail(ERROR_CODES.AUDIT_CHAIN_CORRUPTED, `审计链校验失败（位置 #${chainReport.first_corrupted_index}），禁止导出执行包`, {
        first_corrupted_index: chainReport.first_corrupted_index,
      });
    }
    auditSummary = chainReport;
  }

  exportedTicketRegistry.add(replayKey);
  const auditLog = appendTicketAudit(
    ticket,
    createTicketAuditRecord('EXPORT', ticket.state, TICKET_STATES.EXPORTED, checker, exportedAt, {
      payload_sha256: verifiedHash,
    })
  );
  const exportedTicket = deepFreeze({
    ...deepClone(ticket),
    state: TICKET_STATES.EXPORTED,
    exported_at: exportedAt,
    audit_log: auditLog,
  });
  const signedPackage = buildSignedPackage(exportedTicket, maker, checker, cleanReason, verifiedHash, auditSummary);
  return deepFreeze({
    ticket: exportedTicket,
    signedPackage,
    serializedJson: canonicalJson(signedPackage),
  });
}

// ---------- 主干：6 字段 SHA-256 本地审计哈希链与篡改精确定位 ----------

function extractHashableFields(entry) {
  return {
    seq: entry.seq,
    prev_hash: entry.prev_hash,
    action_payload: entry.action_payload,
    operator: entry.operator,
    reviewer: entry.reviewer,
    ts_utc: entry.ts_utc,
  };
}

export async function computeEntryHash(entry) {
  const serialized = canonicalJson(extractHashableFields(entry));
  return sha256Hex(serialized);
}

function buildAuditEntryCore(input) {
  if (!input || typeof input !== 'object') {
    throw new TypeError('createAuditEntry expects an object');
  }
  const seq = input.seq;
  if (!Number.isInteger(seq) || seq < 1) {
    throw new RangeError('seq must be a positive integer');
  }
  const prevHash = input.prevHash === undefined ? GENESIS_HASH : input.prevHash;
  if (typeof prevHash !== 'string' || prevHash.length !== 64) {
    throw new TypeError('prevHash must be a 64-character hex string');
  }
  const operator = typeof input.operator === 'string' ? input.operator : '';
  const reviewer = input.reviewer === undefined ? '' : input.reviewer;
  const tsUtc = typeof input.tsUtc === 'string' ? input.tsUtc : new Date().toISOString();
  const payload = input.actionPayload === undefined ? {} : deepClone(input.actionPayload);
  return {
    seq,
    prev_hash: prevHash,
    action_payload: payload,
    operator,
    reviewer,
    ts_utc: tsUtc,
    entry_hash: '',
  };
}

export async function createAuditEntry(input) {
  const entry = buildAuditEntryCore(input);
  entry.entry_hash = await computeEntryHash(entry);
  return entry;
}

function createAuditEntrySync(input) {
  const entry = buildAuditEntryCore(input);
  entry.entry_hash = sha256FallbackHex(canonicalJson(extractHashableFields(entry)));
  return entry;
}

export async function appendAuditEntry(entries, input) {
  if (!Array.isArray(entries)) {
    throw new TypeError('entries must be an array');
  }
  const seq = entries.length + 1;
  const prevHash = entries.length === 0 ? GENESIS_HASH : entries[entries.length - 1].entry_hash;
  const entry = await createAuditEntry({
    seq,
    prevHash,
    actionPayload: input.actionPayload,
    operator: input.operator,
    reviewer: input.reviewer,
    tsUtc: input.tsUtc,
  });
  entries.push(entry);
  return entry;
}

function appendAuditEntrySync(entries, input) {
  const seq = entries.length + 1;
  const prevHash = entries.length === 0 ? GENESIS_HASH : entries[entries.length - 1].entry_hash;
  const entry = createAuditEntrySync({
    seq,
    prevHash,
    actionPayload: input.actionPayload,
    operator: input.operator,
    reviewer: input.reviewer,
    tsUtc: input.tsUtc,
  });
  entries.push(entry);
  return entry;
}

function recordVerifyError(errors, index, seq, code, expected, actual) {
  errors.push({ index, seq, code, expected, actual });
}

async function verifySingleEntry(entry, index, expectedPrevHash, errors) {
  if (!entry || typeof entry !== 'object') {
    recordVerifyError(errors, index, null, VERIFY_ERROR_CODES.INVALID_ENTRY, 'object', String(entry));
    return null;
  }
  const expectedSeq = index + 1;
  if (entry.seq !== expectedSeq) {
    recordVerifyError(errors, index, entry.seq, VERIFY_ERROR_CODES.SEQ_MISMATCH, expectedSeq, entry.seq);
  }
  if (entry.prev_hash !== expectedPrevHash) {
    recordVerifyError(errors, index, entry.seq, VERIFY_ERROR_CODES.PREV_HASH_MISMATCH, expectedPrevHash, entry.prev_hash);
  }
  const recomputed = await computeEntryHash(entry);
  if (entry.entry_hash !== recomputed) {
    recordVerifyError(errors, index, entry.seq, VERIFY_ERROR_CODES.ENTRY_HASH_MISMATCH, recomputed, entry.entry_hash);
  }
  return recomputed;
}

export async function verifyAuditChain(entries) {
  if (!Array.isArray(entries)) {
    throw new TypeError('verifyAuditChain expects an array of entries');
  }
  const errors = [];
  let expectedPrevHash = GENESIS_HASH;
  for (let index = 0; index < entries.length; index += 1) {
    expectedPrevHash = await verifySingleEntry(entries[index], index, expectedPrevHash, errors);
  }
  let tailHash = GENESIS_HASH;
  if (entries.length > 0) {
    const lastEntry = entries[entries.length - 1];
    tailHash = lastEntry && typeof lastEntry === 'object' ? lastEntry.entry_hash ?? null : null;
  }
  const firstCorruptedIndex = errors.length === 0 ? null : errors[0].index;
  return {
    valid: errors.length === 0,
    total: entries.length,
    first_corrupted_index: firstCorruptedIndex,
    tail_hash: tailHash,
    errors,
  };
}

export function exportAuditChainJson(entries, options = {}) {
  if (!Array.isArray(entries)) {
    throw new TypeError('exportAuditChainJson expects an array of entries');
  }
  const tailHash = entries.length === 0 ? GENESIS_HASH : entries[entries.length - 1].entry_hash;
  const exportedAt = options.exportedAtUtc || new Date().toISOString();
  const envelope = {
    chain_version: CHAIN_VERSION,
    genesis_hash: GENESIS_HASH,
    total_entries: entries.length,
    tail_hash: tailHash,
    exported_at_utc: exportedAt,
    entries: deepClone(entries),
  };
  return JSON.stringify(envelope, null, 2);
}

export function parseAuditChainJson(jsonText) {
  if (typeof jsonText !== 'string') {
    throw new TypeError('parseAuditChainJson expects a JSON string');
  }
  const parsed = JSON.parse(jsonText);
  if (!parsed || typeof parsed !== 'object' || !Array.isArray(parsed.entries)) {
    throw new Error('Invalid audit chain JSON: missing entries array');
  }
  return parsed;
}

export async function verifyAuditChainJson(jsonText) {
  const doc = parseAuditChainJson(jsonText);
  const report = await verifyAuditChain(doc.entries);
  if (doc.genesis_hash !== GENESIS_HASH) {
    const firstEntry = doc.entries.length > 0 ? doc.entries[0] : null;
    const firstSeq = firstEntry && typeof firstEntry === 'object' ? firstEntry.seq ?? null : null;
    report.errors.unshift({
      index: 0,
      seq: firstSeq,
      code: VERIFY_ERROR_CODES.GENESIS_HASH_MISMATCH,
      expected: GENESIS_HASH,
      actual: doc.genesis_hash,
    });
    report.valid = false;
    report.first_corrupted_index = 0;
  }
  return {
    ...report,
    chain_version: doc.chain_version ?? null,
    genesis_hash: doc.genesis_hash ?? null,
  };
}

export function createAuditLedger(options = {}) {
  const entries = [];
  const nowUtc = typeof options.nowUtc === 'function' ? options.nowUtc : () => new Date().toISOString();

  return {
    async recordAction(actionType, details = {}, actors = {}) {
      const actionPayload = { action: actionType, ...deepClone(details) };
      return appendAuditEntry(entries, {
        actionPayload,
        operator: actors.operator ?? '',
        reviewer: actors.reviewer ?? '',
        tsUtc: actors.tsUtc || nowUtc(),
      });
    },
    recordActionSync(actionType, details = {}, actors = {}) {
      const actionPayload = { action: actionType, ...deepClone(details) };
      return appendAuditEntrySync(entries, {
        actionPayload,
        operator: actors.operator ?? '',
        reviewer: actors.reviewer ?? '',
        tsUtc: actors.tsUtc || nowUtc(),
      });
    },
    getEntries() {
      return deepClone(entries);
    },
    async verify() {
      return verifyAuditChain(entries);
    },
    exportJson(exportOptions = {}) {
      return exportAuditChainJson(entries, {
        exportedAtUtc: exportOptions.exportedAtUtc || nowUtc(),
      });
    },
    async importAndVerifyJson(jsonText) {
      return verifyAuditChainJson(jsonText);
    },
  };
}
