// 【职责】实现双形态 FairPlay 证据链归一化、Java AdminSupport 字节对齐序列化与 WebCrypto SHA-256 验真。
// 【上下游】被 warroom.js 与 test_warroom.mjs 调用，消费 view=fairplay 实盘行或 l121-forensics-bundle/v1 离线包。
// 【不变量】严禁对缺失 previous 的 SQLite 回退分支伪造 VERIFIED；detail 解析失败不得抛出未捕获异常。
// 【修改指南】若后端 AdminSupport.json、SessionObservations 或 verifyJournal 键序变化，须同步更新对应序列化与单测向量。

export const GENESIS_HASH = '0'.repeat(64);
export const HEX_64_PATTERN = /^[0-9a-f]{64}$/;

export const SOURCE_SHAPES = Object.freeze({
  SESSION_MEMORY: 'SESSION_MEMORY',
  SQLITE_FALLBACK: 'SQLITE_FALLBACK',
  FORENSICS_BUNDLE: 'FORENSICS_BUNDLE',
});

export const VERIFY_STATUS = Object.freeze({
  VERIFIED: 'VERIFIED',
  PARTIAL_DB_FALLBACK: 'PARTIAL_DB_FALLBACK',
  BROKEN: 'BROKEN',
});

const JAVA_DOUBLE_TAG = Symbol('javaDouble');

/** 标记数值以 Java Double.toString() 语义进行序列化（整数值保留 .0）。 */
export function javaDouble(value) {
  const num = Number(value);
  if (!Number.isFinite(num)) {
    throw new TypeError(`Invalid Java double value: ${value}`);
  }
  return { [JAVA_DOUBLE_TAG]: true, value: num };
}

function formatJavaDouble(num) {
  if (Object.is(num, -0)) {
    return '-0.0';
  }
  if (num === 0) {
    return '0.0';
  }
  const abs = Math.abs(num);
  if (abs >= 1e7 || abs < 1e-3) {
    const exp = num.toExponential();
    const [mantissa, exponent] = exp.split('e');
    const normalizedMantissa = mantissa.includes('.') ? mantissa : `${mantissa}.0`;
    const normalizedExp = exponent.startsWith('+') ? exponent.slice(1) : exponent;
    return `${normalizedMantissa}E${normalizedExp}`;
  }
  if (Number.isInteger(num)) {
    return `${num}.0`;
  }
  return String(num);
}

function escapeAdminSupportString(text) {
  let out = '"';
  for (let i = 0; i < text.length; i += 1) {
    const ch = text[i];
    const code = text.charCodeAt(i);
    if (ch === '"' || ch === '\\') {
      out += `\\${ch}`;
    } else if (code < 0x20 || ch === '<' || ch === '>' || ch === '&') {
      out += `\\u${code.toString(16).padStart(4, '0')}`;
    } else {
      out += ch;
    }
  }
  return `${out}"`;
}

/** 严格复现 AdminSupport.java:L26-L60 的 JSON 规范序列化。 */
export function serializeAdminSupportJson(value) {
  if (value === null || value === undefined) {
    return 'null';
  }
  if (typeof value === 'object' && value[JAVA_DOUBLE_TAG] === true) {
    return formatJavaDouble(value.value);
  }
  if (typeof value === 'number' || typeof value === 'boolean') {
    return String(value);
  }
  if (typeof value === 'string') {
    return escapeAdminSupportString(value);
  }
  if (Array.isArray(value)) {
    const items = value.map((item) => serializeAdminSupportJson(item));
    return `[${items.join(',')}]`;
  }
  if (typeof value === 'object') {
    const entries = Object.entries(value).map(
      ([k, v]) => `${escapeAdminSupportString(String(k))}:${serializeAdminSupportJson(v)}`,
    );
    return `{${entries.join(',')}}`;
  }
  return escapeAdminSupportString(String(value));
}

/** 使用标准 WebCrypto 计算 UTF-8 文本的小写 SHA-256 十六进制摘要。 */
export async function sha256Hex(text) {
  const bytes = new TextEncoder().encode(text);
  const digestBuffer = await globalThis.crypto.subtle.digest('SHA-256', bytes);
  const view = new Uint8Array(digestBuffer);
  let hex = '';
  for (let i = 0; i < view.length; i += 1) {
    hex += view[i].toString(16).padStart(2, '0');
  }
  return hex;
}

function toFiniteNumberOrNull(value) {
  return typeof value === 'number' && Number.isFinite(value) ? value : null;
}

function toStringOrNull(value) {
  return typeof value === 'string' ? value : null;
}

/** 精确对齐 FairPlayEnforcementEngine.java:L425-L426 的 v2 detail 前缀判定。 */
export function isV2Detail(detailRaw) {
  return typeof detailRaw === 'string' && detailRaw.startsWith('{"v":2,');
}

function emptyParsedDetail(parseWarning) {
  return {
    detailVersion: null,
    observed: null,
    allowance: null,
    hard: null,
    weight: null,
    account: null,
    ip: null,
    banId: null,
    parseWarning,
  };
}

/** 解析 v1 三元组数组或 v2 扩展 JSON 对象 detail，永不抛出未捕获异常。 */
export function parseDetailPayload(detailRaw) {
  if (typeof detailRaw !== 'string') {
    return emptyParsedDetail('detail 字段缺失或非字符串');
  }
  try {
    const parsed = JSON.parse(detailRaw);
    if (parsed && typeof parsed === 'object' && !Array.isArray(parsed) && parsed.v === 2) {
      return {
        detailVersion: 2,
        observed: toFiniteNumberOrNull(parsed.observed),
        allowance: toFiniteNumberOrNull(parsed.allowed),
        hard: typeof parsed.hard === 'boolean' ? parsed.hard : null,
        weight: toFiniteNumberOrNull(parsed.weight),
        account: toStringOrNull(parsed.account),
        ip: toStringOrNull(parsed.ip),
        banId: toFiniteNumberOrNull(parsed.ban_id),
        parseWarning: null,
      };
    }
    if (Array.isArray(parsed) && parsed.length >= 3) {
      return {
        detailVersion: 1,
        observed: toFiniteNumberOrNull(parsed[0]),
        allowance: toFiniteNumberOrNull(parsed[1]),
        hard: typeof parsed[2] === 'boolean' ? parsed[2] : null,
        weight: null,
        account: null,
        ip: null,
        banId: null,
        parseWarning: null,
      };
    }
    return emptyParsedDetail('detail JSON 非 v1 三元组数组或 v2 对象');
  } catch (err) {
    return emptyParsedDetail(`detail JSON 解析失败: ${err instanceof Error ? err.message : String(err)}`);
  }
}

/** 识别单条记录来源形态（A 内存环 / B SQLite 回退 / C 离线取证包）。 */
export function detectRecordShape(row, options = {}) {
  if (!row || typeof row !== 'object') {
    return SOURCE_SHAPES.SQLITE_FALLBACK;
  }
  const hasPrevious = typeof row.previous === 'string' && row.previous.length > 0;
  if (!hasPrevious) {
    return SOURCE_SHAPES.SQLITE_FALLBACK;
  }
  if (options.forceShape === SOURCE_SHAPES.FORENSICS_BUNDLE) {
    return SOURCE_SHAPES.FORENSICS_BUNDLE;
  }
  if (typeof row.detail === 'string') {
    return SOURCE_SHAPES.FORENSICS_BUNDLE;
  }
  const hasNumericObs = typeof row.observed === 'number' && typeof row.allowance === 'number';
  if (hasNumericObs) {
    return SOURCE_SHAPES.SESSION_MEMORY;
  }
  return SOURCE_SHAPES.FORENSICS_BUNDLE;
}

function resolveHardFlag(row, score, options) {
  if (typeof row.hard === 'boolean') {
    return row.hard;
  }
  if (typeof options.suspendThreshold === 'number' && score !== null) {
    return score >= options.suspendThreshold;
  }
  return null;
}

/** 将单条原始记录归一化为内部统一证据结构。 */
export function normalizeEvidenceRecord(row, options = {}) {
  const safeRow = row && typeof row === 'object' ? row : {};
  const sourceShape = detectRecordShape(safeRow, options);
  const score = toFiniteNumberOrNull(safeRow.score);
  const detectLatencyMs = toFiniteNumberOrNull(safeRow.detectLatencyMs);
  const base = {
    id: toFiniteNumberOrNull(safeRow.id),
    at: toFiniteNumberOrNull(safeRow.at),
    owner: toFiniteNumberOrNull(safeRow.owner),
    category: typeof safeRow.category === 'string' ? safeRow.category : 'UNKNOWN',
    score,
    verdict: typeof safeRow.verdict === 'string' ? safeRow.verdict : 'UNKNOWN',
    previous: typeof safeRow.previous === 'string' ? safeRow.previous : null,
    digest: typeof safeRow.digest === 'string' ? safeRow.digest : null,
    detectLatencyMs,
    sourceShape,
    detail: typeof safeRow.detail === 'string' ? safeRow.detail : null,
    detailVersion: null,
    weight: null,
    account: null,
    ip: null,
    banId: null,
    parseWarning: null,
  };

  if (sourceShape === SOURCE_SHAPES.SESSION_MEMORY) {
    return {
      ...base,
      observed: toFiniteNumberOrNull(safeRow.observed),
      allowance: toFiniteNumberOrNull(safeRow.allowance),
      hard: resolveHardFlag(safeRow, score, options),
    };
  }

  const unpacked = parseDetailPayload(safeRow.detail);
  return {
    ...base,
    detailVersion: unpacked.detailVersion,
    observed: unpacked.observed ?? toFiniteNumberOrNull(safeRow.observed),
    allowance: unpacked.allowance ?? toFiniteNumberOrNull(safeRow.allowance),
    hard: unpacked.hard ?? resolveHardFlag(safeRow, score, options),
    weight: unpacked.weight,
    account: unpacked.account,
    ip: unpacked.ip,
    banId: unpacked.banId,
    parseWarning: unpacked.parseWarning,
  };
}

/** 归一化列表或 l121-forensics-bundle/v1 对象。 */
export function normalizeEvidenceList(input, options = {}) {
  const isBundle = Boolean(
    input && !Array.isArray(input) && typeof input === 'object' && Array.isArray(input.evidenceChain),
  );
  let rawRows = [];
  if (isBundle) {
    rawRows = input.evidenceChain;
  } else if (Array.isArray(input)) {
    rawRows = input;
  }
  const mergedOptions = isBundle
    ? { ...options, forceShape: SOURCE_SHAPES.FORENSICS_BUNDLE }
    : options;
  return rawRows.map((row) => normalizeEvidenceRecord(row, mergedOptions));
}

function sortByIdAscending(records) {
  return [...records].sort((a, b) => {
    const idA = a.id ?? 0;
    const idB = b.id ?? 0;
    return idA - idB;
  });
}

export function buildSessionMemoryPayload(record) {
  return serializeAdminSupportJson({
    id: record.id,
    at: record.at,
    owner: record.owner,
    category: record.category,
    observed: javaDouble(record.observed ?? 0),
    allowance: javaDouble(record.allowance ?? 0),
    verdict: record.verdict,
    score: javaDouble(record.score ?? 0),
    previous: record.previous,
  });
}

export function buildForensicsBundlePayload(record) {
  const detailText =
    typeof record.detail === 'string'
      ? record.detail
      : serializeAdminSupportJson([
          javaDouble(record.observed ?? 0),
          javaDouble(record.allowance ?? 0),
          Boolean(record.hard),
        ]);
  const baseFields = [
    record.at,
    record.owner,
    record.category,
    javaDouble(record.score ?? 0),
    record.verdict,
    detailText,
    record.previous,
  ];
  return serializeAdminSupportJson(isV2Detail(detailText) ? ['v2', ...baseFields] : baseFields);
}

function collectWarnings(records) {
  return records
    .filter((rec) => rec.parseWarning !== null)
    .map((rec) => ({ id: rec.id, warning: rec.parseWarning }));
}

function makeVerifyReport(status, sourceShape, ordered, parseWarnings, extra = {}) {
  return {
    status,
    sourceShape,
    checkedCount: extra.checkedCount ?? 0,
    brokenRecordId: extra.brokenRecordId ?? null,
    expectedDigest: extra.expectedDigest ?? null,
    actualDigest: extra.actualDigest ?? null,
    windowTruncated: extra.windowTruncated ?? false,
    parseWarnings,
    reason: extra.reason ?? '',
    records: ordered,
  };
}

function verifyFallbackOnly(ordered, parseWarnings) {
  for (let i = 0; i < ordered.length; i += 1) {
    const rec = ordered[i];
    if (typeof rec.digest !== 'string' || !HEX_64_PATTERN.test(rec.digest)) {
      return makeVerifyReport(VERIFY_STATUS.BROKEN, SOURCE_SHAPES.SQLITE_FALLBACK, ordered, parseWarnings, {
        checkedCount: i,
        brokenRecordId: rec.id,
        expectedDigest: '<64-char lowercase hex>',
        actualDigest: rec.digest ?? null,
        reason: `数据库回退记录 #${rec.id ?? i} 的 digest 格式非法，非 64 位小写十六进制`,
      });
    }
  }
  return makeVerifyReport(VERIFY_STATUS.PARTIAL_DB_FALLBACK, SOURCE_SHAPES.SQLITE_FALLBACK, ordered, parseWarnings, {
    checkedCount: ordered.length,
    reason: '数据库回退视图未返回 previous 列，仅校验 digest 格式，未伪造全链验真',
  });
}

function checkFirstPrevious(first, shape) {
  if (first.id === 1 && first.previous !== GENESIS_HASH) {
    return {
      ok: false,
      expectedDigest: GENESIS_HASH,
      actualDigest: first.previous,
      reason: `首条记录 #1 的 previous 未锚定全零创世哈希`,
    };
  }
  if (!HEX_64_PATTERN.test(first.previous ?? '')) {
    return {
      ok: false,
      expectedDigest: '<64-char lowercase hex>',
      actualDigest: first.previous ?? null,
      reason: `记录 #${first.id ?? 0} 的 previous 哈希格式非法（形态 ${shape}）`,
    };
  }
  return { ok: true };
}

/** 校验双形态实盘证据或离线取证包的 SHA-256 哈希链。 */
export async function verifyEvidenceChain(input, options = {}) {
  const ordered = sortByIdAscending(normalizeEvidenceList(input, options));
  const parseWarnings = collectWarnings(ordered);

  if (ordered.length === 0) {
    return makeVerifyReport(VERIFY_STATUS.VERIFIED, SOURCE_SHAPES.SESSION_MEMORY, ordered, parseWarnings, {
      reason: '当前窗口暂无异常证据记录',
    });
  }
  if (ordered.some((rec) => !rec.previous)) {
    return verifyFallbackOnly(ordered, parseWarnings);
  }

  const dominantShape = ordered[0].sourceShape;
  const windowTruncated = ordered[0].id !== null && ordered[0].id > 1;
  const firstCheck = checkFirstPrevious(ordered[0], dominantShape);
  if (!firstCheck.ok) {
    return makeVerifyReport(VERIFY_STATUS.BROKEN, dominantShape, ordered, parseWarnings, {
      brokenRecordId: ordered[0].id,
      expectedDigest: firstCheck.expectedDigest,
      actualDigest: firstCheck.actualDigest,
      windowTruncated,
      reason: firstCheck.reason,
    });
  }

  for (let i = 0; i < ordered.length; i += 1) {
    const rec = ordered[i];
    if (i > 0 && rec.previous !== ordered[i - 1].digest) {
      return makeVerifyReport(VERIFY_STATUS.BROKEN, dominantShape, ordered, parseWarnings, {
        checkedCount: i,
        brokenRecordId: rec.id,
        expectedDigest: ordered[i - 1].digest,
        actualDigest: rec.previous,
        windowTruncated,
        reason: `记录 #${rec.id ?? i} 的 previous 与前序 digest 断裂`,
      });
    }
    const payload =
      rec.sourceShape === SOURCE_SHAPES.SESSION_MEMORY
        ? buildSessionMemoryPayload(rec)
        : buildForensicsBundlePayload(rec);
    const computed = await sha256Hex(payload);
    if (computed !== rec.digest) {
      return makeVerifyReport(VERIFY_STATUS.BROKEN, dominantShape, ordered, parseWarnings, {
        checkedCount: i,
        brokenRecordId: rec.id,
        expectedDigest: computed,
        actualDigest: rec.digest,
        windowTruncated,
        reason: `记录 #${rec.id ?? i} 的 SHA-256 摘要不匹配`,
      });
    }
  }

  const windowNote = windowTruncated ? '（100 条滑动窗口已截断早期记录，首条锚定有效 64 位前驱哈希）' : '';
  return makeVerifyReport(VERIFY_STATUS.VERIFIED, dominantShape, ordered, parseWarnings, {
    checkedCount: ordered.length,
    windowTruncated,
    reason: `已完成 ${ordered.length} 条证据链 SHA-256 逐行验真${windowNote}`,
  });
}
