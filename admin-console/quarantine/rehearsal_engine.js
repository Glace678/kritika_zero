// 【职责】提供含双人字段的规范化 SHA-256 本地审计哈希链、篡改定位器与 JSON 导出复验核心引擎。
// 【上下游】被 admin-console/quarantine/quarantine.js 与 test_quarantine.mjs 调用；不依赖在线数据库或第三方库。
// 【不变量】创世哈希固定为 64 个 '0'；每条记录摘要由规范化键序的 6 字段 JSON 经 SHA-256 生成，Node 与浏览器产出逐字符一致。
// 【修改指南】修改字段集合或规范化规则时需同步核对 test_quarantine.mjs 的全字段篡改矩阵与跨环境哈希一致性断言。

export const GENESIS_HASH = '0'.repeat(64);
export const CHAIN_VERSION = '1.0.0';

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
  UNEXPECTED_ENTRY_FIELDS: 'UNEXPECTED_ENTRY_FIELDS',
  GENESIS_HASH_MISMATCH: 'GENESIS_HASH_MISMATCH',
  INVALID_ENVELOPE: 'INVALID_ENVELOPE',
  ENVELOPE_COUNT_MISMATCH: 'ENVELOPE_COUNT_MISMATCH',
  ENVELOPE_TAIL_HASH_MISMATCH: 'ENVELOPE_TAIL_HASH_MISMATCH',
});

export const ALLOWED_ENTRY_KEYS = Object.freeze([
  'action_payload',
  'entry_hash',
  'operator',
  'prev_hash',
  'reviewer',
  'seq',
  'ts_utc',
]);

const ALLOWED_ENTRY_KEY_SET = new Set(ALLOWED_ENTRY_KEYS);
const HEX_64_PATTERN = /^[0-9a-f]{64}$/;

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

export async function sha256Hex(text) {
  if (isNodeRuntime()) {
    return sha256Node(text);
  }
  return sha256WebCrypto(text);
}

function serializeCanonicalArray(items) {
  const parts = [];
  for (let i = 0; i < items.length; i += 1) {
    const item = items[i];
    if (item === undefined || typeof item === 'function' || typeof item === 'symbol') {
      parts.push('null');
    } else {
      parts.push(canonicalJson(item));
    }
  }
  return '[' + parts.join(',') + ']';
}

function serializeCanonicalObject(obj) {
  const keys = Object.keys(obj).sort();
  const parts = [];
  for (let i = 0; i < keys.length; i += 1) {
    const key = keys[i];
    const val = obj[key];
    if (val === undefined || typeof val === 'function' || typeof val === 'symbol') {
      continue;
    }
    parts.push(JSON.stringify(key) + ':' + canonicalJson(val));
  }
  return '{' + parts.join(',') + '}';
}

export function canonicalJson(value) {
  if (value === null) {
    return 'null';
  }
  const valueType = typeof value;
  if (valueType === 'boolean' || valueType === 'string') {
    return JSON.stringify(value);
  }
  if (valueType === 'number') {
    return Number.isFinite(value) ? JSON.stringify(value) : 'null';
  }
  if (typeof value.toJSON === 'function') {
    return canonicalJson(value.toJSON());
  }
  if (Array.isArray(value)) {
    return serializeCanonicalArray(value);
  }
  return serializeCanonicalObject(value);
}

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

function cloneJsonValue(value) {
  return JSON.parse(JSON.stringify(value));
}

export async function createAuditEntry(input) {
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
  const payload = input.actionPayload === undefined ? {} : cloneJsonValue(input.actionPayload);

  const entry = {
    seq,
    prev_hash: prevHash,
    action_payload: payload,
    operator,
    reviewer,
    ts_utc: tsUtc,
    entry_hash: '',
  };
  entry.entry_hash = await computeEntryHash(entry);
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

function recordError(errors, index, seq, code, expected, actual) {
  errors.push({ index, seq, code, expected, actual });
}

function validateEntryKeys(entry, index, errors) {
  const entryKeys = Object.keys(entry);
  const seq = entry.seq ?? null;
  const unexpectedKeys = entryKeys.filter((key) => !ALLOWED_ENTRY_KEY_SET.has(key)).sort();
  if (unexpectedKeys.length > 0) {
    recordError(errors, index, seq, VERIFY_ERROR_CODES.UNEXPECTED_ENTRY_FIELDS, ALLOWED_ENTRY_KEYS, unexpectedKeys);
  }
  const entryKeySet = new Set(entryKeys);
  const hasAllRequired = ALLOWED_ENTRY_KEYS.every((key) => entryKeySet.has(key));
  if (!hasAllRequired) {
    recordError(errors, index, seq, VERIFY_ERROR_CODES.INVALID_ENTRY, ALLOWED_ENTRY_KEYS, entryKeys.slice().sort());
  }
}

async function verifySingleEntry(entry, index, expectedPrevHash, errors) {
  if (!entry || typeof entry !== 'object' || Array.isArray(entry)) {
    recordError(errors, index, null, VERIFY_ERROR_CODES.INVALID_ENTRY, 'object', String(entry));
    return null;
  }
  validateEntryKeys(entry, index, errors);
  const expectedSeq = index + 1;
  if (entry.seq !== expectedSeq) {
    recordError(errors, index, entry.seq, VERIFY_ERROR_CODES.SEQ_MISMATCH, expectedSeq, entry.seq);
  }
  if (entry.prev_hash !== expectedPrevHash) {
    recordError(
      errors,
      index,
      entry.seq,
      VERIFY_ERROR_CODES.PREV_HASH_MISMATCH,
      expectedPrevHash,
      entry.prev_hash
    );
  }
  const recomputed = await computeEntryHash(entry);
  if (entry.entry_hash !== recomputed) {
    recordError(
      errors,
      index,
      entry.seq,
      VERIFY_ERROR_CODES.ENTRY_HASH_MISMATCH,
      recomputed,
      entry.entry_hash
    );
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
    entries: cloneJsonValue(entries),
  };
  return JSON.stringify(envelope, null, 2);
}

export function parseAuditChainJson(jsonText) {
  if (typeof jsonText !== 'string') {
    throw new TypeError('parseAuditChainJson expects a JSON string');
  }
  const parsed = JSON.parse(jsonText);
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed) || !Array.isArray(parsed.entries)) {
    throw new Error('Invalid audit chain JSON: missing entries array');
  }
  return parsed;
}

function getEntrySeq(entry) {
  if (entry && typeof entry === 'object') {
    return entry.seq ?? null;
  }
  return null;
}

function isValidTailHashFormat(value) {
  return typeof value === 'string' && HEX_64_PATTERN.test(value);
}

function validateEnvelopeCount(doc, report, tailIndex, tailSeq) {
  if (!Number.isSafeInteger(doc.total_entries) || doc.total_entries < 0) {
    recordError(report.errors, tailIndex, tailSeq, VERIFY_ERROR_CODES.INVALID_ENVELOPE, 'non-negative safe integer total_entries', doc.total_entries);
  }
  if (doc.total_entries !== doc.entries.length) {
    recordError(report.errors, tailIndex, tailSeq, VERIFY_ERROR_CODES.ENVELOPE_COUNT_MISMATCH, doc.total_entries, doc.entries.length);
  }
}

function validateEnvelopeTailHash(doc, report, tailIndex, tailSeq) {
  if (!isValidTailHashFormat(doc.tail_hash)) {
    recordError(report.errors, tailIndex, tailSeq, VERIFY_ERROR_CODES.INVALID_ENVELOPE, '64-char lowercase hex tail_hash', doc.tail_hash);
  }
  if (doc.tail_hash !== report.tail_hash) {
    recordError(report.errors, tailIndex, tailSeq, VERIFY_ERROR_CODES.ENVELOPE_TAIL_HASH_MISMATCH, doc.tail_hash, report.tail_hash);
  }
}

function validateEnvelopeMetadata(doc, report) {
  const firstEntry = doc.entries.length > 0 ? doc.entries[0] : null;
  const tailIndex = doc.entries.length > 0 ? doc.entries.length - 1 : 0;
  const lastEntry = doc.entries.length > 0 ? doc.entries[tailIndex] : null;
  const tailSeq = getEntrySeq(lastEntry);

  if (doc.genesis_hash !== GENESIS_HASH) {
    report.errors.unshift({
      index: 0,
      seq: getEntrySeq(firstEntry),
      code: VERIFY_ERROR_CODES.GENESIS_HASH_MISMATCH,
      expected: GENESIS_HASH,
      actual: doc.genesis_hash,
    });
    report.first_corrupted_index = 0;
  }
  validateEnvelopeCount(doc, report, tailIndex, tailSeq);
  validateEnvelopeTailHash(doc, report, tailIndex, tailSeq);
  if (report.errors.length > 0) {
    report.valid = false;
    if (report.first_corrupted_index === null) {
      report.first_corrupted_index = report.errors[0].index;
    }
  }
}

export async function verifyAuditChainJson(jsonText) {
  const doc = parseAuditChainJson(jsonText);
  const report = await verifyAuditChain(doc.entries);
  validateEnvelopeMetadata(doc, report);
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
      const actionPayload = {
        action: actionType,
        ...cloneJsonValue(details),
      };
      return appendAuditEntry(entries, {
        actionPayload,
        operator: actors.operator ?? '',
        reviewer: actors.reviewer ?? '',
        tsUtc: actors.tsUtc || nowUtc(),
      });
    },
    getEntries() {
      return cloneJsonValue(entries);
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
