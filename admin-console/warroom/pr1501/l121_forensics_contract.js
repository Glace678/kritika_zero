// 【模块职责】定义并校验 l121-forensics-bundle/v1 离线取证契约与 FairPlay 证据链 SHA-256 验真。
// 【上游入口与下游输出】消费本地导出 JSON 或 mock_feed 数据，向 topology 与 warroom 输出归一化取证包。
// 【线程模型与不变量】纯无状态模块，零网络写请求，哈希序列化严格对齐 AdminSupport.json 与 FairPlayEnforcementEngine。
// 【安全修改指南】修改字段映射或验真逻辑后运行 node admin-console/warroom/test_warroom.mjs 验证。

import {
  CONTRACT_FAMILIES,
  detectForensicsContract,
  normalizeForensicsPayload,
} from "../l121_forensics_normalizer.js";

export const CONTRACT_VERSION = "l121-forensics-bundle/v1";
const GENESIS_HASH = "0".repeat(64);

function toFiniteNumber(value, fallback = 0) {
  const num = Number(value);
  return Number.isFinite(num) ? num : fallback;
}

function toAccountId(value) {
  if (typeof value === "number" && Number.isFinite(value) && value > 0) {
    return String(Math.trunc(value));
  }
  if (typeof value === "string") {
    const trimmed = value.trim();
    if (trimmed.length > 0 && trimmed !== "0") {
      return trimmed;
    }
  }
  return "";
}

function toCleanString(value, fallback = "") {
  if (typeof value === "string") {
    return value;
  }
  if (value === null || value === undefined) {
    return fallback;
  }
  return String(value);
}

function escapeAdminJsonString(text) {
  let out = '"';
  for (let i = 0; i < text.length; i += 1) {
    const code = text.charCodeAt(i);
    if (code === 0x22 || code === 0x5c) {
      out += "\\" + text[i];
    } else if (code < 0x20 || code === 0x3c || code === 0x3e || code === 0x26) {
      out += "\\u" + code.toString(16).padStart(4, "0");
    } else {
      out += text[i];
    }
  }
  return out + '"';
}

export function formatJavaDouble(value) {
  const num = Number(value);
  if (!Number.isFinite(num)) {
    return "0.0";
  }
  const text = String(num);
  if (text.includes(".") || text.includes("e") || text.includes("E")) {
    return text;
  }
  return text + ".0";
}

export function adminJsonStringify(value) {
  if (value === null || value === undefined) {
    return "null";
  }
  if (typeof value === "boolean" || typeof value === "number") {
    return String(value);
  }
  if (Array.isArray(value)) {
    return "[" + value.map(adminJsonStringify).join(",") + "]";
  }
  if (typeof value === "object") {
    const parts = Object.entries(value).map(
      ([k, v]) => escapeAdminJsonString(String(k)) + ":" + adminJsonStringify(v)
    );
    return "{" + parts.join(",") + "}";
  }
  return escapeAdminJsonString(String(value));
}

function buildEvidencePayload(row, prevHash, useJavaDouble) {
  const scoreToken = useJavaDouble ? formatJavaDouble(row.score) : String(toFiniteNumber(row.score));
  const items = [
    String(Math.trunc(toFiniteNumber(row.at))),
    String(Math.trunc(toFiniteNumber(row.owner))),
    escapeAdminJsonString(toCleanString(row.category)),
    scoreToken,
    escapeAdminJsonString(toCleanString(row.verdict)),
    escapeAdminJsonString(toCleanString(row.detail)),
    escapeAdminJsonString(prevHash),
  ];
  return "[" + items.join(",") + "]";
}

export async function sha256Hex(text) {
  const subtle = globalThis.crypto && globalThis.crypto.subtle;
  if (!subtle) {
    throw new Error("WebCrypto crypto.subtle is unavailable in this runtime");
  }
  const bytes = new TextEncoder().encode(text);
  const digestBuf = await subtle.digest("SHA-256", bytes);
  const view = new Uint8Array(digestBuf);
  let hex = "";
  for (let i = 0; i < view.length; i += 1) {
    hex += view[i].toString(16).padStart(2, "0");
  }
  return hex;
}

export async function computeEvidenceDigest(row, prevHash, useJavaDouble = true) {
  const payload = buildEvidencePayload(row, prevHash, useJavaDouble);
  return sha256Hex(payload);
}

export async function verifyEvidenceHashChain(evidenceChain) {
  if (!Array.isArray(evidenceChain)) {
    return { valid: false, checkedCount: 0, brokenIndex: 0, reason: "evidenceChain is not an array", headDigest: "" };
  }
  const sorted = [...evidenceChain].sort((a, b) => toFiniteNumber(a.id) - toFiniteNumber(b.id));
  let prev = GENESIS_HASH;
  for (let i = 0; i < sorted.length; i += 1) {
    const row = sorted[i];
    if (toCleanString(row.previous) !== prev) {
      return { valid: false, checkedCount: i, brokenIndex: i, reason: "previous digest mismatch", headDigest: prev };
    }
    const expectedJava = await computeEvidenceDigest(row, prev, true);
    const actual = toCleanString(row.digest);
    if (actual === expectedJava) {
      prev = actual;
      continue;
    }
    const expectedRaw = await computeEvidenceDigest(row, prev, false);
    if (actual !== expectedRaw) {
      return { valid: false, checkedCount: i, brokenIndex: i, reason: "digest mismatch", headDigest: prev };
    }
    prev = actual;
  }
  return { valid: true, checkedCount: sorted.length, brokenIndex: -1, reason: "ok", headDigest: prev };
}

function normalizeAuditEvent(item, index) {
  if (!item || typeof item !== "object") {
    return null;
  }
  const sellerId = toAccountId(item.sellerId ?? item.seller_id);
  const buyerId = toAccountId(item.buyerId ?? item.buyer_id);
  const eventType = toCleanString(item.eventType ?? item.event_type).trim();
  if (!eventType) {
    return null;
  }
  return {
    auditId: Math.trunc(toFiniteNumber(item.auditId ?? item.audit_id, index + 1)),
    eventType,
    channel: toCleanString(item.channel, "UNKNOWN").toUpperCase(),
    refId: Math.trunc(toFiniteNumber(item.refId ?? item.ref_id, 0)),
    sellerId,
    buyerId,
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
  if (!item || typeof item !== "object") {
    return null;
  }
  const src = toAccountId(item.src ?? item.buyerId ?? item.buyer_id);
  const dst = toAccountId(item.dst ?? item.sellerId ?? item.seller_id);
  if (!src || !dst || src === dst) {
    return null;
  }
  const unitPrice = Math.max(0, toFiniteNumber(item.unitPrice ?? item.unit_price, 0));
  const quantity = Math.max(1, toFiniteNumber(item.quantity, 1));
  const amount = Math.max(0, toFiniteNumber(item.amount, unitPrice * quantity));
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
    channel: toCleanString(item.channel, "TRADE").toUpperCase(),
    itemId: toCleanString(item.itemId ?? item.item_id),
    refId: Math.trunc(toFiniteNumber(item.refId ?? item.ref_id, 0)),
    settledAt: Math.trunc(toFiniteNumber(item.settledAt ?? item.settled_at, 0)),
    deviationRatio: Math.max(0, toFiniteNumber(item.deviationRatio ?? item.deviation_ratio, 1.0)),
    abnormalPrice: Boolean(item.abnormalPrice ?? item.abnormal_price),
    taintScore: Math.max(0, Math.min(1, toFiniteNumber(item.taintScore ?? item.taint_score, 0))),
  };
}

function normalizeEvidenceItem(item, index) {
  if (!item || typeof item !== "object") {
    return null;
  }
  return {
    id: Math.trunc(toFiniteNumber(item.id, index + 1)),
    at: Math.trunc(toFiniteNumber(item.at, 0)),
    owner: Math.trunc(toFiniteNumber(item.owner, 0)),
    category: toCleanString(item.category),
    score: toFiniteNumber(item.score, 0),
    verdict: toCleanString(item.verdict),
    detail: toCleanString(item.detail),
    previous: toCleanString(item.previous),
    digest: toCleanString(item.digest),
  };
}

function normalizeBanItem(item, index) {
  if (!item || typeof item !== "object") {
    return null;
  }
  return {
    id: Math.trunc(toFiniteNumber(item.id, index + 1)),
    createdAt: Math.trunc(toFiniteNumber(item.createdAt ?? item.created_at, 0)),
    expiresAt: Math.trunc(toFiniteNumber(item.expiresAt ?? item.expires_at, 0)),
    targetType: toCleanString(item.targetType ?? item.target_type),
    targetValue: toCleanString(item.targetValue ?? item.target_value),
    reason: toCleanString(item.reason),
    actor: toCleanString(item.actor),
    active: Boolean(item.active),
    unbannedAt: item.unbannedAt ?? item.unbanned_at ?? null,
    unbannedBy: item.unbannedBy ?? item.unbanned_by ?? null,
  };
}

function filterValidRecords(list, normalizer, warnings, label) {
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

function validateStrictL121V1(raw, warnings) {
  const errors = [];
  if (!raw.source || typeof raw.source !== "object") {
    errors.push("missing required object: source");
  }
  const exportedAtMs = toFiniteNumber(raw.exportedAtMs, -1);
  if (exportedAtMs < 0) {
    errors.push("exportedAtMs must be a non-negative finite number");
  }
  if (!raw.policySnapshot || typeof raw.policySnapshot !== "object") {
    errors.push("missing required object: policySnapshot");
  }
  if (!Array.isArray(raw.evidenceChain)) {
    errors.push("evidenceChain must be an array");
  }
  if (!raw.telemetryReport || typeof raw.telemetryReport !== "object") {
    errors.push("missing required object: telemetryReport");
  }
  if (!Array.isArray(raw.marketAuditEvents)) {
    errors.push("marketAuditEvents must be an array");
  }
  if (!Array.isArray(raw.fundTopologyEdges)) {
    errors.push("fundTopologyEdges must be an array");
  }
  if (errors.length > 0) {
    return { valid: false, errors, warnings, bundle: null };
  }
  const evidenceChain = filterValidRecords(raw.evidenceChain, normalizeEvidenceItem, warnings, "evidenceChain");
  const chainVerifiable = evidenceChain.length > 0 && evidenceChain.every((r) => Boolean(r.previous && r.digest));
  const bundle = {
    schemaVersion: CONTRACT_VERSION,
    sourceSchemaVersion: CONTRACT_VERSION,
    contractFamily: CONTRACT_FAMILIES.L121_BUNDLE_V1,
    contractLabel: CONTRACT_VERSION,
    source: {
      kind: toCleanString(raw.source.kind, "offline_bundle"),
      dbPath: toCleanString(raw.source.dbPath),
      readOnly: raw.source.readOnly !== false,
      exportedBy: toCleanString(raw.source.exportedBy, "unknown"),
      missingTables: Array.isArray(raw.source.missingTables) ? raw.source.missingTables.map(String) : [],
      immutableMode: Boolean(raw.source.immutableMode),
    },
    exportedAtMs: Math.trunc(exportedAtMs),
    policySnapshot: {
      abnormalPriceRatio: toFiniteNumber(raw.policySnapshot.abnormalPriceRatio, 5.0),
      hardBlockPriceRatio: toFiniteNumber(raw.policySnapshot.hardBlockPriceRatio, 0.0),
    },
    evidenceChain,
    signals: evidenceChain,
    accounts: [],
    telemetryReport: {
      totalEvents: toFiniteNumber(raw.telemetryReport.totalEvents, raw.marketAuditEvents.length),
      totalDeals: toFiniteNumber(raw.telemetryReport.totalDeals, raw.fundTopologyEdges.length),
      totalEvidence: toFiniteNumber(raw.telemetryReport.totalEvidence, raw.evidenceChain.length),
      totalBans: toFiniteNumber(raw.telemetryReport.totalBans, Array.isArray(raw.bans) ? raw.bans.length : 0),
      activeBans: toFiniteNumber(raw.telemetryReport.activeBans, 0),
    },
    marketAuditEvents: filterValidRecords(raw.marketAuditEvents, normalizeAuditEvent, warnings, "marketAuditEvents"),
    fundTopologyNodes: [],
    fundTopologyEdges: filterValidRecords(raw.fundTopologyEdges, normalizeTopologyEdge, warnings, "fundTopologyEdges"),
    bans: Array.isArray(raw.bans) ? filterValidRecords(raw.bans, normalizeBanItem, warnings, "bans") : [],
    forensicsModules: { l116: null, l117: null, l118: null, l119: null, l120: null },
    chainVerifiable,
  };
  return { valid: true, errors, warnings, bundle };
}

export function validateForensicsBundle(raw) {
  const warnings = [];
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) {
    return { valid: false, errors: ["bundle root must be a JSON object"], warnings, bundle: null };
  }
  if (raw.schemaVersion === CONTRACT_VERSION) {
    return validateStrictL121V1(raw, warnings);
  }
  const detected = detectForensicsContract(raw);
  if (!detected.supported) {
    return {
      valid: false,
      errors: [`unsupported schemaVersion: ${String(raw.schemaVersion ?? detected.label)}`],
      warnings,
      bundle: null,
    };
  }
  let normalized;
  try {
    normalized = normalizeForensicsPayload(raw);
  } catch (err) {
    return {
      valid: false,
      errors: [err instanceof Error ? err.message : String(err)],
      warnings,
      bundle: null,
    };
  }
  warnings.push(...normalized.warnings);
  const evidenceChain = filterValidRecords(normalized.evidenceChain, normalizeEvidenceItem, warnings, "evidenceChain");
  const marketAuditEvents = filterValidRecords(normalized.marketAuditEvents, normalizeAuditEvent, warnings, "marketAuditEvents");
  const fundTopologyEdges = filterValidRecords(normalized.fundTopologyEdges, normalizeTopologyEdge, warnings, "fundTopologyEdges");
  const bans = filterValidRecords(normalized.bans, normalizeBanItem, warnings, "bans");
  const activeBans = bans.filter((b) => b.active).length;
  const bundle = {
    schemaVersion: CONTRACT_VERSION,
    sourceSchemaVersion: normalized.sourceSchemaVersion,
    contractFamily: normalized.contractFamily,
    contractLabel: normalized.contractLabel,
    source: {
      kind: toCleanString(normalized.source?.kind, normalized.contractFamily.toLowerCase()),
      dbPath: toCleanString(normalized.source?.dbPath),
      readOnly: normalized.source?.readOnly !== false,
      exportedBy: toCleanString(normalized.source?.exportedBy, "unknown"),
      missingTables: Array.isArray(normalized.source?.missingTables) ? normalized.source.missingTables : [],
      immutableMode: Boolean(normalized.source?.immutableMode),
    },
    exportedAtMs: Math.trunc(toFiniteNumber(normalized.exportedAtMs, 0)),
    policySnapshot: {
      ...(normalized.policySnapshot || {}),
      abnormalPriceRatio: toFiniteNumber(normalized.policySnapshot?.abnormalPriceRatio, 5.0),
      hardBlockPriceRatio: toFiniteNumber(normalized.policySnapshot?.hardBlockPriceRatio, 0.0),
    },
    evidenceChain,
    signals: normalized.signals,
    accounts: normalized.accounts,
    telemetryReport: {
      ...(normalized.telemetryReport || {}),
      totalEvents: toFiniteNumber(normalized.telemetryReport?.totalEvents, marketAuditEvents.length),
      totalDeals: toFiniteNumber(normalized.telemetryReport?.totalDeals, fundTopologyEdges.length),
      totalEvidence: toFiniteNumber(normalized.telemetryReport?.totalEvidence, evidenceChain.length),
      totalBans: toFiniteNumber(normalized.telemetryReport?.totalBans, bans.length),
      activeBans: toFiniteNumber(normalized.telemetryReport?.activeBans, activeBans),
    },
    marketAuditEvents,
    fundTopologyNodes: normalized.fundTopologyNodes,
    fundTopologyEdges,
    bans,
    forensicsModules: normalized.forensicsModules,
    chainVerifiable: normalized.chainVerifiable,
  };
  return { valid: true, errors: [], warnings, bundle };
}

export function normalizeForensicsBundle(raw) {
  const result = validateForensicsBundle(raw);
  if (!result.valid) {
    throw new Error(`Invalid forensics bundle: ${result.errors.join("; ")}`);
  }
  return result.bundle;
}
