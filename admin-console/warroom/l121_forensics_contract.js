// 【职责】统一 l121-forensics-bundle/v1 离线取证契约、时间戳归一化与封禁/拓扑载荷校验。
// 【上下游】被 warroom.js、topology.js 与 mock_feed.js 调用，验真委托至 l121_evidence_verifier.js。
// 【线程/不变量】兼容 schema 与 schemaVersion 双字段；保留原始时间戳供 SHA-256 验真，展示统一转毫秒。
// 【修改验证入口】运行 node --test admin-console/warroom/test_warroom.mjs 验证契约兼容与验真门禁。

import {
  VERIFY_STATUS,
  verifyEvidenceChain,
} from './l121_evidence_verifier.js';

export const CONTRACT_VERSION = 'l121-forensics-bundle/v1';

const EPOCH_SEC_THRESHOLD = 1e12;

function toFiniteNumber(value, fallback = 0) {
  const num = Number(value);
  return Number.isFinite(num) ? num : fallback;
}

function toAccountId(value) {
  if (typeof value === 'number' && Number.isFinite(value) && value > 0) {
    return String(Math.trunc(value));
  }
  if (typeof value === 'string') {
    const trimmed = value.trim();
    if (trimmed.length > 0 && trimmed !== '0') {
      return trimmed;
    }
  }
  return '';
}

function toCleanString(value, fallback = '') {
  if (typeof value === 'string') {
    return value;
  }
  if (value === null || value === undefined) {
    return fallback;
  }
  return String(value);
}

/** 自动识别秒级（< 1e12）与毫秒级 epoch 时间戳，统一返回毫秒。 */
export function normalizeEpochMs(value) {
  const num = Number(value);
  if (!Number.isFinite(num) || num <= 0) {
    return 0;
  }
  if (num < EPOCH_SEC_THRESHOLD) {
    return Math.trunc(num * 1000);
  }
  return Math.trunc(num);
}

/** 将秒级或毫秒级时间戳安全格式化为 24 小时制 HH:MM:SS。 */
export function formatEpochTime(value) {
  const ms = normalizeEpochMs(value);
  if (ms <= 0) {
    return '--:--:--';
  }
  return new Date(ms).toLocaleTimeString('zh-CN', { hour12: false });
}

function normalizeAuditEvent(item, index) {
  if (!item || typeof item !== 'object') {
    return null;
  }
  const eventType = toCleanString(item.eventType ?? item.event_type).trim();
  if (!eventType) {
    return null;
  }
  return {
    auditId: Math.trunc(toFiniteNumber(item.auditId ?? item.audit_id, index + 1)),
    eventType,
    channel: toCleanString(item.channel, 'UNKNOWN').toUpperCase(),
    refId: Math.trunc(toFiniteNumber(item.refId ?? item.ref_id, 0)),
    sellerId: toAccountId(item.sellerId ?? item.seller_id),
    buyerId: toAccountId(item.buyerId ?? item.buyer_id),
    itemId: toCleanString(item.itemId ?? item.item_id),
    unitPrice: toFiniteNumber(item.unitPrice ?? item.unit_price, 0),
    referencePrice: toFiniteNumber(item.referencePrice ?? item.reference_price, 0),
    deviationRatio: toFiniteNumber(item.deviationRatio ?? item.deviation_ratio, 0),
    blocked: Boolean(item.blocked),
    detail: toCleanString(item.detail),
    createdAt: Math.trunc(toFiniteNumber(item.createdAt ?? item.created_at, 0)),
  };
}

function normalizeTopologyEdge(item, index) {
  if (!item || typeof item !== 'object') {
    return null;
  }
  const src = toAccountId(item.src ?? item.source ?? item.buyerId ?? item.buyer_id);
  const dst = toAccountId(item.dst ?? item.target ?? item.sellerId ?? item.seller_id);
  if (!src || !dst || src === dst) {
    return null;
  }
  const unitPrice = Math.max(0, toFiniteNumber(item.unitPrice ?? item.unit_price, 0));
  const quantity = Math.max(1, toFiniteNumber(item.quantity, 1));
  const amount = Math.max(0, toFiniteNumber(item.amount, unitPrice * quantity));
  const rawChannel = item.channel ?? (item.type === 'INFLATED_AUCTION' ? 'AUCTION' : 'TRADE');
  return {
    edgeId: toCleanString(item.edgeId, `edge_${index + 1}`),
    dealId: Math.trunc(toFiniteNumber(item.dealId ?? item.deal_id, index + 1)),
    src,
    dst,
    sellerId: toAccountId(item.sellerId ?? item.seller_id) || dst,
    buyerId: toAccountId(item.buyerId ?? item.buyer_id) || src,
    amount,
    unitPrice,
    quantity,
    channel: toCleanString(rawChannel, 'TRADE').toUpperCase(),
    itemId: toCleanString(item.itemId ?? item.item_id),
    refId: Math.trunc(toFiniteNumber(item.refId ?? item.ref_id, 0)),
    settledAt: Math.trunc(toFiniteNumber(item.settledAt ?? item.settled_at, 0)),
    deviationRatio: Math.max(0, toFiniteNumber(item.deviationRatio ?? item.deviation_ratio, 1.0)),
    abnormalPrice: Boolean(item.abnormalPrice ?? item.abnormal_price ?? item.type === 'INFLATED_AUCTION'),
    taintScore: Math.max(0, Math.min(1, toFiniteNumber(item.taintScore ?? item.taint_score, 0))),
  };
}

/** 归一化封禁记录，双向保留 target_type/target_value 与 targetType/targetValue。 */
export function normalizeBanItem(item, index = 0) {
  if (!item || typeof item !== 'object') {
    return null;
  }
  const targetType = toCleanString(item.target_type ?? item.targetType, 'ACCOUNT');
  const targetValue = toCleanString(item.target_value ?? item.targetValue, '');
  const active = item.active === true || Number(item.active) === 1;
  return {
    id: Math.trunc(toFiniteNumber(item.id, index + 1)),
    createdAt: Math.trunc(toFiniteNumber(item.createdAt ?? item.created_at, 0)),
    expiresAt: Math.trunc(toFiniteNumber(item.expiresAt ?? item.expires_at, 0)),
    target_type: targetType,
    target_value: targetValue,
    targetType,
    targetValue,
    reason: toCleanString(item.reason, '策略停权'),
    actor: toCleanString(item.actor, 'FairPlayEngine'),
    active,
    unbannedAt: item.unbannedAt ?? item.unbanned_at ?? null,
    unbannedBy: item.unbannedBy ?? item.unbanned_by ?? null,
  };
}

function normalizeEvidenceItem(item, index) {
  if (!item || typeof item !== 'object') {
    return null;
  }
  const out = {
    id: Math.trunc(toFiniteNumber(item.id, index + 1)),
    at: toFiniteNumber(item.at, 0),
    owner: Math.trunc(toFiniteNumber(item.owner, 0)),
    category: toCleanString(item.category, 'UNKNOWN'),
    score: toFiniteNumber(item.score, 0),
    verdict: toCleanString(item.verdict, 'UNKNOWN'),
    digest: toCleanString(item.digest),
  };
  if (typeof item.previous === 'string' && item.previous.length > 0) {
    out.previous = item.previous;
  }
  if (typeof item.detail === 'string') {
    out.detail = item.detail;
  }
  if (typeof item.observed === 'number' && Number.isFinite(item.observed)) {
    out.observed = item.observed;
  }
  if (typeof item.allowance === 'number' && Number.isFinite(item.allowance)) {
    out.allowance = item.allowance;
  }
  if (typeof item.hard === 'boolean') {
    out.hard = item.hard;
  }
  if (typeof item.detectLatencyMs === 'number' && Number.isFinite(item.detectLatencyMs)) {
    out.detectLatencyMs = item.detectLatencyMs;
  }
  return out;
}

function filterValidRecords(list, normalizer, warnings, label) {
  if (!Array.isArray(list)) {
    return [];
  }
  const out = [];
  let dropped = 0;
  for (let i = 0; i < list.length; i += 1) {
    const normalized = normalizer(list[i], i);
    if (normalized) {
      out.push(normalized);
    } else {
      dropped += 1;
    }
  }
  if (dropped > 0) {
    warnings.push(`filtered ${dropped} invalid ${label} records`);
  }
  return out;
}

function resolveBundleSchema(raw) {
  const hasSchema = typeof raw.schema === 'string' && raw.schema.length > 0;
  const hasVersion = typeof raw.schemaVersion === 'string' && raw.schemaVersion.length > 0;
  if (hasSchema && raw.schema !== CONTRACT_VERSION) {
    return { ok: false, error: `unsupported schema: ${raw.schema}` };
  }
  if (hasVersion && raw.schemaVersion !== CONTRACT_VERSION) {
    return { ok: false, error: `unsupported schemaVersion: ${raw.schemaVersion}` };
  }
  if (!hasSchema && !hasVersion) {
    return { ok: false, error: 'missing schema or schemaVersion (expected l121-forensics-bundle/v1)' };
  }
  return { ok: true, error: null };
}

function normalizePolicySnapshot(rawPolicy) {
  const src = rawPolicy && typeof rawPolicy === 'object' ? rawPolicy : {};
  return {
    watch: toFiniteNumber(src.watch ?? src.observe, 30),
    correct: toFiniteNumber(src.correct, 60),
    quarantine: toFiniteNumber(src.quarantine, 85),
    suspend: toFiniteNumber(src.suspend, 100),
    halfLifeMs: toFiniteNumber(src.halfLifeMs, 30000),
    abnormalPriceRatio: toFiniteNumber(src.abnormalPriceRatio, 5.0),
    hardBlockPriceRatio: toFiniteNumber(src.hardBlockPriceRatio, 0.0),
  };
}

/** 校验并归一化离线取证包，兼容 schema 与 schemaVersion 双字段及扩展载荷。 */
export function validateForensicsBundle(raw) {
  const errors = [];
  const warnings = [];
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) {
    return { valid: false, errors: ['bundle root must be a JSON object'], warnings, bundle: null };
  }
  const schemaCheck = resolveBundleSchema(raw);
  if (!schemaCheck.ok) {
    errors.push(schemaCheck.error);
  }
  const rawEvidence = Array.isArray(raw.evidenceChain)
    ? raw.evidenceChain
    : Array.isArray(raw.fairplay)
      ? raw.fairplay
      : null;
  if (!rawEvidence) {
    errors.push('evidenceChain must be an array');
  }
  if (errors.length > 0) {
    return { valid: false, errors, warnings, bundle: null };
  }

  const rawEdges = Array.isArray(raw.fundTopologyEdges)
    ? raw.fundTopologyEdges
    : Array.isArray(raw.topology?.edges)
      ? raw.topology.edges
      : [];
  const rawAudit = Array.isArray(raw.marketAuditEvents) ? raw.marketAuditEvents : [];
  const rawBans = Array.isArray(raw.bans) ? raw.bans : [];

  const evidenceChain = filterValidRecords(rawEvidence, normalizeEvidenceItem, warnings, 'evidenceChain');
  const marketAuditEvents = filterValidRecords(rawAudit, normalizeAuditEvent, warnings, 'marketAuditEvents');
  const fundTopologyEdges = filterValidRecords(rawEdges, normalizeTopologyEdge, warnings, 'fundTopologyEdges');
  const bans = filterValidRecords(rawBans, normalizeBanItem, warnings, 'bans');

  const srcMeta = raw.source && typeof raw.source === 'object' ? raw.source : {};
  const exportedAtMs = raw.exportedAtMs !== undefined
    ? Math.trunc(toFiniteNumber(raw.exportedAtMs, 0))
    : raw.generatedAt
      ? Date.parse(raw.generatedAt) || 0
      : 0;
  const rawTelemetry = raw.telemetryReport && typeof raw.telemetryReport === 'object' ? raw.telemetryReport : {};

  const bundle = {
    schema: CONTRACT_VERSION,
    schemaVersion: CONTRACT_VERSION,
    source: {
      kind: toCleanString(srcMeta.kind, 'offline_bundle'),
      dbPath: toCleanString(srcMeta.dbPath),
      readOnly: srcMeta.readOnly !== false,
      exportedBy: toCleanString(srcMeta.exportedBy, 'unknown'),
      missingTables: Array.isArray(srcMeta.missingTables) ? srcMeta.missingTables.map(String) : [],
    },
    exportedAtMs,
    policySnapshot: normalizePolicySnapshot(raw.policySnapshot),
    reviewReport: raw.reviewReport && typeof raw.reviewReport === 'object' ? raw.reviewReport : null,
    evidenceChain,
    telemetryReport: {
      totalEvents: toFiniteNumber(rawTelemetry.totalEvents, marketAuditEvents.length),
      totalDeals: toFiniteNumber(rawTelemetry.totalDeals, fundTopologyEdges.length),
      totalEvidence: toFiniteNumber(rawTelemetry.totalEvidence, evidenceChain.length),
      totalBans: toFiniteNumber(rawTelemetry.totalBans, bans.length),
      activeBans: toFiniteNumber(rawTelemetry.activeBans, bans.filter((b) => b.active).length),
    },
    marketAuditEvents,
    fundTopologyEdges,
    bans,
    live: raw.live && typeof raw.live === 'object' ? raw.live : null,
    world: Array.isArray(raw.world) ? raw.world : [],
    tuning: Array.isArray(raw.tuning) ? raw.tuning : [],
  };
  return { valid: true, errors, warnings, bundle };
}

export function normalizeForensicsBundle(raw) {
  const result = validateForensicsBundle(raw);
  if (!result.valid) {
    throw new Error(`Invalid forensics bundle: ${result.errors.join('; ')}`);
  }
  return result.bundle;
}

export function parseForensicsBundleJson(rawText) {
  if (typeof rawText !== 'string' || rawText.trim().length === 0) {
    throw new Error('离线取证包内容为空');
  }
  const parsed = JSON.parse(rawText);
  return normalizeForensicsBundle(parsed);
}

/** 委托权威验真器执行 SHA-256 链校验（支持非全零滑动窗口与形态 A/B/C）。 */
export async function verifyEvidenceHashChain(evidenceInput, options = {}) {
  const report = await verifyEvidenceChain(evidenceInput, options);
  const brokenIndex = report.brokenRecordId === null
    ? -1
    : report.records.findIndex((r) => r.id === report.brokenRecordId);
  return {
    ...report,
    valid: report.status === VERIFY_STATUS.VERIFIED,
    brokenIndex,
  };
}
