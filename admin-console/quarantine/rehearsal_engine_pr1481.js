// 【模块职责】提供应急隔离台双人复核（Maker-Checker）状态机、规范化 JSON 序列化与 SHA-256 载荷摘要校验。
// 【上游入口与下游输出】由 quarantine.js 与测试套件调用，输出深冻结工单快照与离线 JSON 签核执行包。
// 【线程模型与不变量】纯内存无状态转换，绝不访问 SQLite 或网络；所有提交后快照均深冻结且三方摘要逐字校验。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 node --test admin-console/quarantine/test_quarantine.mjs 验证全部守卫用例。

const HEX_SHA256_PATTERN = /^[0-9a-f]{64}$/;

export const TICKET_STATES = Object.freeze({
  DRAFT: "DRAFT",
  SUBMITTED: "SUBMITTED",
  APPROVED: "APPROVED",
  REJECTED: "REJECTED",
  EXPORTED: "EXPORTED",
});

export const OPERATOR_ROLES = Object.freeze({
  SUPER_ADMIN: "SUPER_ADMIN",
  GM_OPERATOR: "GM_OPERATOR",
  VIEWER: "VIEWER",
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
  SELF_APPROVAL_FORBIDDEN: "SELF_APPROVAL_FORBIDDEN",
  CHECKER_APPROVAL_REQUIRED: "CHECKER_APPROVAL_REQUIRED",
  PAYLOAD_TAMPERED: "PAYLOAD_TAMPERED",
  FINGERPRINT_MISMATCH: "FINGERPRINT_MISMATCH",
  INSUFFICIENT_ROLE: "INSUFFICIENT_ROLE",
  INVALID_STATE_TRANSITION: "INVALID_STATE_TRANSITION",
  INVALID_TICKET: "INVALID_TICKET",
  INVALID_ACTOR: "INVALID_ACTOR",
  REASON_REQUIRED: "REASON_REQUIRED",
  INVALID_PAYLOAD: "INVALID_PAYLOAD",
  SHA256_UNAVAILABLE: "SHA256_UNAVAILABLE",
});

export class QuarantineError extends Error {
  constructor(code, message, details = {}) {
    super(message);
    this.name = "QuarantineError";
    this.code = code;
    this.details = Object.freeze({ ...details });
  }
}

function fail(code, message, details = {}) {
  throw new QuarantineError(code, message, details);
}

export function normalizeOperatorId(account) {
  return typeof account === "string" ? account.trim().toLowerCase() : "";
}

export function normalizeRole(role) {
  return typeof role === "string" ? role.trim().toUpperCase() : "";
}

export function validateOperatorRole(role, actorLabel) {
  const normalized = normalizeRole(role);
  if (!ALLOWED_OPERATOR_ROLES.has(normalized)) {
    fail(ERROR_CODES.INSUFFICIENT_ROLE, `${actorLabel} 角色无权执行应急隔离审批操作: ${normalized || "EMPTY"}`, {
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

export function validateReason(reason, label = "复核原因") {
  if (typeof reason !== "string" || reason.trim().length === 0) {
    fail(ERROR_CODES.REASON_REQUIRED, `${label}不能为空或纯空白`, { field: label });
  }
  return reason.trim();
}

function isPlainObject(value) {
  if (value === null || typeof value !== "object" || Array.isArray(value)) {
    return false;
  }
  const proto = Object.getPrototypeOf(value);
  return proto === Object.prototype || proto === null;
}

function serializePrimitive(value) {
  if (value === null) {
    return "null";
  }
  if (typeof value === "boolean" || typeof value === "string") {
    return JSON.stringify(value);
  }
  if (typeof value === "number") {
    if (!Number.isFinite(value)) {
      fail(ERROR_CODES.INVALID_PAYLOAD, "载荷包含非有限数值，无法计算规范化摘要");
    }
    return Object.is(value, -0) ? "0" : JSON.stringify(value);
  }
  fail(ERROR_CODES.INVALID_PAYLOAD, `载荷包含不可序列化类型: ${typeof value}`);
}

function serializeCanonicalObject(obj, ancestors) {
  if (!isPlainObject(obj)) {
    fail(ERROR_CODES.INVALID_PAYLOAD, "载荷仅允许普通 JSON 对象、数组与基础类型");
  }
  const entries = [];
  for (const key of Object.keys(obj).sort()) {
    if (obj[key] !== undefined) {
      entries.push(`${JSON.stringify(key)}:${serializeCanonicalNode(obj[key], ancestors)}`);
    }
  }
  return `{${entries.join(",")}}`;
}

function serializeCanonicalNode(value, ancestors) {
  if (value === null || typeof value !== "object") {
    return serializePrimitive(value);
  }
  if (ancestors.has(value)) {
    fail(ERROR_CODES.INVALID_PAYLOAD, "载荷存在循环引用，无法计算规范化摘要");
  }
  if (value instanceof Date) {
    return JSON.stringify(value.toISOString());
  }
  ancestors.add(value);
  try {
    if (Array.isArray(value)) {
      return `[${value.map((item) => serializeCanonicalNode(item, ancestors)).join(",")}]`;
    }
    return serializeCanonicalObject(value, ancestors);
  } finally {
    ancestors.delete(value);
  }
}

export function canonicalJson(value) {
  if (value === undefined) {
    fail(ERROR_CODES.INVALID_PAYLOAD, "规范化 JSON 输入不能为 undefined");
  }
  return serializeCanonicalNode(value, new Set());
}

function isNodeRuntime() {
  return typeof process !== "undefined" && Boolean(process?.versions?.node);
}

async function sha256WithWebCrypto(text) {
  const bytes = new TextEncoder().encode(text);
  const digest = await globalThis.crypto.subtle.digest("SHA-256", bytes);
  return Array.from(new Uint8Array(digest), (b) => b.toString(16).padStart(2, "0")).join("");
}

export async function sha256Hex(text, options = {}) {
  if (typeof text !== "string") {
    fail(ERROR_CODES.INVALID_PAYLOAD, "SHA-256 输入必须为字符串");
  }
  if (!options.preferWebCrypto && isNodeRuntime()) {
    const nodeCrypto = await import("node:crypto");
    return nodeCrypto.createHash("sha256").update(text, "utf8").digest("hex");
  }
  if (globalThis.crypto && globalThis.crypto.subtle) {
    return sha256WithWebCrypto(text);
  }
  fail(ERROR_CODES.SHA256_UNAVAILABLE, "当前运行环境既无 node:crypto 也无 crypto.subtle.digest");
}

export async function computePayloadSha256(actionPayload, options = {}) {
  if (!isPlainObject(actionPayload)) {
    fail(ERROR_CODES.INVALID_PAYLOAD, "action_payload 必须为非空普通对象");
  }
  return sha256Hex(canonicalJson(actionPayload), options);
}

export function deepClone(value) {
  return JSON.parse(canonicalJson(value));
}

function freezeNode(value, visited) {
  if (value === null || typeof value !== "object" || visited.has(value)) {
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

function assertTicketObject(ticket) {
  if (!ticket || typeof ticket !== "object") {
    fail(ERROR_CODES.INVALID_TICKET, "工单对象不能为空");
  }
  if (typeof ticket.ticket_id !== "string" || ticket.ticket_id.trim().length === 0) {
    fail(ERROR_CODES.INVALID_TICKET, "工单缺少有效的 ticket_id");
  }
}

function assertTransitionAllowed(ticket, targetState) {
  const allowed = ALLOWED_TRANSITIONS[ticket.state];
  if (!allowed || !allowed.includes(targetState)) {
    const from = ticket.state || null;
    fail(ERROR_CODES.INVALID_STATE_TRANSITION, `禁止非法状态迁移: ${from || "UNKNOWN"} -> ${targetState}`, { ticket_id: ticket.ticket_id, from, to: targetState });
  }
}

function assertDistinctOperators(makerNormalized, checkerNormalized, ticketId) {
  if (makerNormalized === checkerNormalized) {
    fail(ERROR_CODES.SELF_APPROVAL_FORBIDDEN, `禁止单人自审: 发起人与复核人归一化身份均为 ${makerNormalized}`, { ticket_id: ticketId, operator_id: makerNormalized });
  }
}

function normalizeDigestInput(hashValue) {
  return typeof hashValue === "string" ? hashValue.trim().toLowerCase() : "";
}

function createAuditRecord(action, fromState, toState, actor, timestamp, extra = {}) {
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
    fail(ERROR_CODES.PAYLOAD_TAMPERED, "检测到已提交工单载荷摘要不一致，疑似提交后篡改", {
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
  const maker = validateActor(ticket.maker_id, ticket.maker_role, "发起人(Maker)");
  const checker = validateActor(params.checkerId, params.checkerRole, "复核人(Checker)");
  const cleanReason = validateReason(params.reason, reasonLabel);
  assertDistinctOperators(maker.normalizedId, checker.normalizedId, ticket.ticket_id);
  const recomputedHash = await verifySubmittedPayloadIntegrity(ticket, params.cryptoOptions || {});
  return { checker, cleanReason, recomputedHash };
}

function applyCheckerDecision(ticket, { state, action, checker, cleanReason, timestamp, extraFields, auditExtra }) {
  const auditLog = appendTicketAudit(
    ticket,
    createAuditRecord(action, ticket.state, state, checker, timestamp, {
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
  summary = "",
  createdAt = new Date().toISOString(),
}) {
  if (typeof ticketId !== "string" || ticketId.trim().length === 0) {
    fail(ERROR_CODES.INVALID_TICKET, "ticketId 不能为空");
  }
  if (!isPlainObject(actionPayload)) {
    fail(ERROR_CODES.INVALID_PAYLOAD, "actionPayload 必须为非空普通对象");
  }
  const maker = validateActor(makerId, makerRole, "发起人(Maker)");
  return deepFreeze({
    ticket_id: ticketId.trim(),
    state: TICKET_STATES.DRAFT,
    summary: typeof summary === "string" ? summary.trim() : "",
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
    audit_log: [createAuditRecord("CREATE_DRAFT", null, TICKET_STATES.DRAFT, maker, createdAt)],
  });
}

export async function submitTicket(
  ticket,
  { submittedAt = new Date().toISOString(), cryptoOptions = {} } = {}
) {
  assertTicketObject(ticket);
  assertTransitionAllowed(ticket, TICKET_STATES.SUBMITTED);
  const maker = validateActor(ticket.maker_id, ticket.maker_role, "发起人(Maker)");
  const payloadCopy = deepClone(ticket.action_payload);
  const payloadSha256 = await computePayloadSha256(payloadCopy, cryptoOptions);
  const auditLog = appendTicketAudit(
    ticket,
    createAuditRecord("SUBMIT", ticket.state, TICKET_STATES.SUBMITTED, maker, submittedAt, {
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
    "复核原因"
  );
  const confirmed = normalizeDigestInput(params.confirmedHash);
  if (!HEX_SHA256_PATTERN.test(confirmed) || confirmed !== recomputedHash) {
    fail(ERROR_CODES.FINGERPRINT_MISMATCH, "复核人确认的 payload_sha256 指纹与工单载荷摘要不匹配", {
      ticket_id: ticket.ticket_id,
      expected_sha256: recomputedHash,
      confirmed_sha256: confirmed || null,
    });
  }
  return applyCheckerDecision(ticket, {
    state: TICKET_STATES.APPROVED,
    action: "APPROVE",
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
    "驳回原因"
  );
  return applyCheckerDecision(ticket, {
    state: TICKET_STATES.REJECTED,
    action: "REJECT",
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
    fail(ERROR_CODES.CHECKER_APPROVAL_REQUIRED, `工单处于 ${ticket.state} 状态，未经复核人批准禁止导出签核执行包`, { ticket_id: ticket.ticket_id, state: ticket.state });
  }
  assertTransitionAllowed(ticket, TICKET_STATES.EXPORTED);
}

async function verifyThreeWayDigest(ticket, cryptoOptions) {
  const recomputedHash = await verifySubmittedPayloadIntegrity(ticket, cryptoOptions);
  const confirmedHash = normalizeDigestInput(ticket.checker_confirmed_hash);
  if (!HEX_SHA256_PATTERN.test(confirmedHash) || confirmedHash !== recomputedHash || confirmedHash !== ticket.payload_sha256) {
    fail(ERROR_CODES.FINGERPRINT_MISMATCH, "导出前二次复验失败：复核确认指纹与载荷摘要三方不一致", {
      ticket_id: ticket.ticket_id,
      payload_sha256: ticket.payload_sha256,
      checker_confirmed_hash: confirmedHash || null,
      recomputed_sha256: recomputedHash,
    });
  }
  return recomputedHash;
}

function buildSignedPackage(exportedTicket, maker, checker, cleanReason, verifiedHash) {
  return deepFreeze({
    schema_version: "quarantine-signed-package/v1",
    offline_only: true,
    ticket_id: exportedTicket.ticket_id,
    state: TICKET_STATES.EXPORTED,
    payload_sha256: verifiedHash,
    canonical_payload_json: canonicalJson(exportedTicket.action_payload),
    action_payload: deepClone(exportedTicket.action_payload),
    maker: { id: maker.rawId, normalized_id: maker.normalizedId, role: maker.role, submitted_at: exportedTicket.submitted_at },
    checker: { id: checker.rawId, normalized_id: checker.normalizedId, role: checker.role, reason: cleanReason, confirmed_hash: verifiedHash, approved_at: exportedTicket.approved_at },
    exported_at: exportedTicket.exported_at,
    audit_log: deepClone(exportedTicket.audit_log),
  });
}

export async function exportSignedPackage(
  ticket,
  { exportedAt = new Date().toISOString(), cryptoOptions = {} } = {}
) {
  assertTicketObject(ticket);
  assertExportableState(ticket);
  const maker = validateActor(ticket.maker_id, ticket.maker_role, "发起人(Maker)");
  const checker = validateActor(ticket.checker_id, ticket.checker_role, "复核人(Checker)");
  const cleanReason = validateReason(ticket.checker_reason, "复核原因");
  assertDistinctOperators(maker.normalizedId, checker.normalizedId, ticket.ticket_id);
  const verifiedHash = await verifyThreeWayDigest(ticket, cryptoOptions);
  const auditLog = appendTicketAudit(
    ticket,
    createAuditRecord("EXPORT", ticket.state, TICKET_STATES.EXPORTED, checker, exportedAt, {
      payload_sha256: verifiedHash,
    })
  );
  const exportedTicket = deepFreeze({
    ...deepClone(ticket),
    state: TICKET_STATES.EXPORTED,
    exported_at: exportedAt,
    audit_log: auditLog,
  });
  const signedPackage = buildSignedPackage(exportedTicket, maker, checker, cleanReason, verifiedHash);
  return deepFreeze({
    ticket: exportedTicket,
    signedPackage,
    serializedJson: canonicalJson(signedPackage),
  });
}
