// 【模块职责】封装应急隔离台双人复核工作台控制器与拒绝/迁移审计日志记录，提供纯离线签核导出门面。
// 【上游入口与下游输出】上游为管理台交互或自动化脚本，下游调用 rehearsal_engine.js 执行状态迁移与摘要校验。
// 【线程模型与不变量】纯内存单实例维护冻结工单映射与只增审计流；任何违规操作必记拒绝审计并原样抛出错误，绝不写库或发网。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 node --test admin-console/quarantine/test_quarantine.mjs 验证状态流转与拒绝审计。

import {
  ALLOWED_OPERATOR_ROLES,
  ALLOWED_TRANSITIONS,
  ERROR_CODES,
  OPERATOR_ROLES,
  QuarantineError,
  TICKET_STATES,
  approveTicket,
  canonicalJson,
  computePayloadSha256,
  createDraftTicket,
  deepClone,
  deepFreeze,
  exportSignedPackage,
  normalizeOperatorId,
  rejectTicket,
  sha256Hex,
  submitTicket,
} from "./rehearsal_engine.js";

export {
  ALLOWED_OPERATOR_ROLES,
  ALLOWED_TRANSITIONS,
  ERROR_CODES,
  OPERATOR_ROLES,
  QuarantineError,
  TICKET_STATES,
  approveTicket,
  canonicalJson,
  computePayloadSha256,
  createDraftTicket,
  deepClone,
  deepFreeze,
  exportSignedPackage,
  normalizeOperatorId,
  rejectTicket,
  sha256Hex,
  submitTicket,
};

function recordEvent(ctx, params) {
  const entry = deepFreeze({
    event_type: params.eventType,
    action: params.action,
    ticket_id: params.ticketId || null,
    actor_id: params.actorId || null,
    actor_role: params.actorRole || null,
    from_state: params.fromState || null,
    to_state: params.toState || null,
    payload_sha256: params.payloadSha256 || null,
    error_code: params.errorCode || null,
    message: params.message || null,
    timestamp: params.timestamp || ctx.now(),
  });
  ctx.auditEvents.push(entry);
  return entry;
}

function recordDenial(ctx, action, ticketId, actorId, actorRole, error) {
  const errorCode = error instanceof QuarantineError ? error.code : "UNEXPECTED_ERROR";
  const message = error instanceof Error ? error.message : String(error);
  return recordEvent(ctx, {
    eventType: "DENIED",
    action,
    ticketId,
    actorId,
    actorRole,
    errorCode,
    message,
  });
}

function resolveStoredTicket(tickets, ticketId) {
  if (typeof ticketId !== "string" || ticketId.trim().length === 0) {
    throw new QuarantineError(ERROR_CODES.INVALID_TICKET, "ticketId 不能为空");
  }
  const cleanId = ticketId.trim();
  const ticket = tickets.get(cleanId);
  if (!ticket) {
    throw new QuarantineError(ERROR_CODES.INVALID_TICKET, `未找到工单: ${cleanId}`, {
      ticket_id: cleanId,
    });
  }
  return ticket;
}

function extractTicketId(ticketOrId) {
  if (typeof ticketOrId === "string") {
    return ticketOrId.trim();
  }
  if (ticketOrId && typeof ticketOrId.ticket_id === "string") {
    return ticketOrId.ticket_id.trim();
  }
  return "";
}

function createDraftAction(ctx, params) {
  const ticketId = params && typeof params.ticketId === "string" ? params.ticketId.trim() : "";
  try {
    if (ticketId && ctx.tickets.has(ticketId)) {
      throw new QuarantineError(ERROR_CODES.INVALID_TICKET, `工单编号已存在: ${ticketId}`, {
        ticket_id: ticketId,
      });
    }
    const createdAt = (params && params.createdAt) || ctx.now();
    const draft = createDraftTicket({ ...params, createdAt });
    ctx.tickets.set(draft.ticket_id, draft);
    recordEvent(ctx, {
      eventType: "TRANSITION",
      action: "CREATE_DRAFT",
      ticketId: draft.ticket_id,
      actorId: draft.maker_id,
      actorRole: draft.maker_role,
      toState: draft.state,
      timestamp: createdAt,
    });
    return draft;
  } catch (error) {
    recordDenial(ctx, "CREATE_DRAFT", ticketId, params?.makerId, params?.makerRole, error);
    throw error;
  }
}

async function submitAction(ctx, ticketOrId, options = {}) {
  const ticketId = extractTicketId(ticketOrId);
  try {
    const current =
      typeof ticketOrId === "string"
        ? resolveStoredTicket(ctx.tickets, ticketOrId)
        : ticketOrId;
    const submittedAt = options.submittedAt || ctx.now();
    const next = await submitTicket(current, {
      submittedAt,
      cryptoOptions: options.cryptoOptions || ctx.cryptoOptions,
    });
    ctx.tickets.set(next.ticket_id, next);
    recordEvent(ctx, {
      eventType: "TRANSITION",
      action: "SUBMIT",
      ticketId: next.ticket_id,
      actorId: next.maker_id,
      actorRole: next.maker_role,
      fromState: current.state,
      toState: next.state,
      payloadSha256: next.payload_sha256,
      timestamp: submittedAt,
    });
    return next;
  } catch (error) {
    const existing = ctx.tickets.get(ticketId);
    recordDenial(ctx, "SUBMIT", ticketId, existing?.maker_id, existing?.maker_role, error);
    throw error;
  }
}

async function approveAction(ctx, ticketOrId, params) {
  const ticketId = extractTicketId(ticketOrId);
  try {
    const current =
      typeof ticketOrId === "string"
        ? resolveStoredTicket(ctx.tickets, ticketOrId)
        : ticketOrId;
    const approvedAt = (params && params.approvedAt) || ctx.now();
    const next = await approveTicket(current, {
      ...params,
      approvedAt,
      cryptoOptions: (params && params.cryptoOptions) || ctx.cryptoOptions,
    });
    ctx.tickets.set(next.ticket_id, next);
    recordEvent(ctx, {
      eventType: "TRANSITION",
      action: "APPROVE",
      ticketId: next.ticket_id,
      actorId: next.checker_id,
      actorRole: next.checker_role,
      fromState: current.state,
      toState: next.state,
      payloadSha256: next.payload_sha256,
      timestamp: approvedAt,
    });
    return next;
  } catch (error) {
    recordDenial(ctx, "APPROVE", ticketId, params?.checkerId, params?.checkerRole, error);
    throw error;
  }
}

async function rejectAction(ctx, ticketOrId, params) {
  const ticketId = extractTicketId(ticketOrId);
  try {
    const current =
      typeof ticketOrId === "string"
        ? resolveStoredTicket(ctx.tickets, ticketOrId)
        : ticketOrId;
    const rejectedAt = (params && params.rejectedAt) || ctx.now();
    const next = await rejectTicket(current, {
      ...params,
      rejectedAt,
      cryptoOptions: (params && params.cryptoOptions) || ctx.cryptoOptions,
    });
    ctx.tickets.set(next.ticket_id, next);
    recordEvent(ctx, {
      eventType: "TRANSITION",
      action: "REJECT",
      ticketId: next.ticket_id,
      actorId: next.checker_id,
      actorRole: next.checker_role,
      fromState: current.state,
      toState: next.state,
      payloadSha256: next.payload_sha256,
      timestamp: rejectedAt,
    });
    return next;
  } catch (error) {
    recordDenial(ctx, "REJECT", ticketId, params?.checkerId, params?.checkerRole, error);
    throw error;
  }
}

async function exportPackageAction(ctx, ticketOrId, options = {}) {
  const ticketId = extractTicketId(ticketOrId);
  try {
    const current =
      typeof ticketOrId === "string"
        ? resolveStoredTicket(ctx.tickets, ticketOrId)
        : ticketOrId;
    const exportedAt = options.exportedAt || ctx.now();
    const result = await exportSignedPackage(current, {
      exportedAt,
      cryptoOptions: options.cryptoOptions || ctx.cryptoOptions,
    });
    ctx.tickets.set(result.ticket.ticket_id, result.ticket);
    recordEvent(ctx, {
      eventType: "TRANSITION",
      action: "EXPORT",
      ticketId: result.ticket.ticket_id,
      actorId: result.ticket.checker_id,
      actorRole: result.ticket.checker_role,
      fromState: current.state,
      toState: result.ticket.state,
      payloadSha256: result.signedPackage.payload_sha256,
      timestamp: exportedAt,
    });
    return result;
  } catch (error) {
    const existing = ctx.tickets.get(ticketId);
    const actorId = existing?.checker_id || existing?.maker_id;
    const actorRole = existing?.checker_role || existing?.maker_role;
    recordDenial(ctx, "EXPORT", ticketId, actorId, actorRole, error);
    throw error;
  }
}

export function createQuarantineController({
  now = () => new Date().toISOString(),
  cryptoOptions = {},
} = {}) {
  const ctx = { tickets: new Map(), auditEvents: [], now, cryptoOptions };
  return Object.freeze({
    createDraft: (params) => createDraftAction(ctx, params),
    submit: (ticketOrId, options) => submitAction(ctx, ticketOrId, options),
    approve: (ticketOrId, params) => approveAction(ctx, ticketOrId, params),
    reject: (ticketOrId, params) => rejectAction(ctx, ticketOrId, params),
    exportPackage: (ticketOrId, options) => exportPackageAction(ctx, ticketOrId, options),
    getTicket: (ticketId) => ctx.tickets.get(ticketId) || null,
    listTickets: () => Object.freeze(Array.from(ctx.tickets.values())),
    getAuditEvents: () => Object.freeze(ctx.auditEvents.slice()),
    exportAuditJson: () => canonicalJson(ctx.auditEvents),
  });
}
