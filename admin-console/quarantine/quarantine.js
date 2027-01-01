// 【职责】黑金应急隔离台统一控制层（纯 ESM）：完整绑定 index.html 全部交互与展示节点，封装 Maker-Checker 双人复核控制器与 6 字段本地防篡改审计哈希链工作台。
// 【上下游】由 admin-console/quarantine/index.html 与 test_quarantine.mjs 加载；仅调用同目录 rehearsal_engine.js 纯离线计算模块。
// 【线程/不变量】纯内存只读运行，强制锁定 DRY-RUN REHEARSAL；严禁直连 SQLite、发起网络写请求或向浏览器持久化存储写入敏感凭据。
// 【修改后的验证入口】node admin-console/quarantine/test_quarantine.mjs

import {
  ALLOWED_OPERATOR_ROLES,
  ALLOWED_TRANSITIONS,
  AUDIT_ACTIONS,
  DEFAULT_MODE,
  ERROR_CODES,
  GENESIS_HASH,
  OPERATOR_ROLES,
  QuarantineError,
  TICKET_STATES,
  approveTicket,
  buildSampleIncidentSnapshot,
  canonicalJson,
  computePayloadSha256,
  createAuditLedger,
  createDraftTicket,
  createRehearsalSession,
  deepClone,
  deepFreeze,
  exportSignedPackage,
  normalizeOperatorId,
  rehearseAssetQuarantine,
  rehearseCircuitBreaker,
  rehearsePointInTimeRollback,
  rejectTicket,
  runQuarantineRehearsal,
  sha256Hex,
  submitTicket,
  verifyAuditChainJson,
} from './rehearsal_engine.js';

export {
  ALLOWED_OPERATOR_ROLES,
  ALLOWED_TRANSITIONS,
  AUDIT_ACTIONS,
  DEFAULT_MODE,
  ERROR_CODES,
  GENESIS_HASH,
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

// ---------- 审计链状态格式化与下载工具 ----------

function formatAuditStatusSummary(report) {
  if (report.valid) {
    return {
      ok: true,
      level: 'ok',
      headline: `审计链完整（共 ${report.total} 条）`,
      tailHash: report.tail_hash || GENESIS_HASH,
      corruptedIndex: null,
      errors: [],
    };
  }
  const firstSeq = report.first_corrupted_index + 1;
  return {
    ok: false,
    level: 'error',
    headline: `检测到审计链篡改：首个异常位置 index=${report.first_corrupted_index}（序号 #${firstSeq}），共 ${report.errors.length} 处异常`,
    tailHash: report.tail_hash,
    corruptedIndex: report.first_corrupted_index,
    errors: report.errors,
  };
}

function triggerBrowserJsonDownload(jsonText, filename, doc, urlApi) {
  if (!doc || !urlApi || typeof Blob === 'undefined') {
    return false;
  }
  const blob = new Blob([jsonText], { type: 'application/json;charset=utf-8' });
  const href = urlApi.createObjectURL(blob);
  const link = doc.createElement('a');
  link.href = href;
  link.download = filename;
  link.click();
  urlApi.revokeObjectURL(href);
  return true;
}

// ---------- PR #1481 + 主干 6 字段审计链统一双人复核控制器 ----------

function recordControllerEvent(ctx, params) {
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

function recordControllerDenial(ctx, action, ticketId, makerId, checkerId, actorRole, error) {
  const errorCode = error instanceof QuarantineError ? error.code : 'UNEXPECTED_ERROR';
  const message = error instanceof Error ? error.message : String(error);
  const tsUtc = ctx.now();
  recordControllerEvent(ctx, {
    eventType: 'DENIED',
    action,
    ticketId,
    actorId: checkerId || makerId || null,
    actorRole,
    errorCode,
    message,
    timestamp: tsUtc,
  });
  ctx.auditLedger.recordActionSync(
    AUDIT_ACTIONS.VIOLATION_BLOCKED,
    { attempted_action: action, ticket_id: ticketId || 'NONE', error_code: errorCode, message },
    { operator: makerId || checkerId || '', reviewer: checkerId || '', tsUtc }
  );
}

function resolveStoredTicket(tickets, ticketId) {
  if (typeof ticketId !== 'string' || ticketId.trim().length === 0) {
    throw new QuarantineError(ERROR_CODES.INVALID_TICKET, 'ticketId 不能为空');
  }
  const cleanId = ticketId.trim();
  const ticket = tickets.get(cleanId);
  if (!ticket) {
    throw new QuarantineError(ERROR_CODES.INVALID_TICKET, `未找到工单: ${cleanId}`, { ticket_id: cleanId });
  }
  return ticket;
}

function extractTicketId(ticketOrId) {
  if (typeof ticketOrId === 'string') {
    return ticketOrId.trim();
  }
  if (ticketOrId && typeof ticketOrId.ticket_id === 'string') {
    return ticketOrId.ticket_id.trim();
  }
  return '';
}

function createDraftAction(ctx, params) {
  const ticketId = params && typeof params.ticketId === 'string' ? params.ticketId.trim() : '';
  try {
    if (ticketId && ctx.tickets.has(ticketId)) {
      throw new QuarantineError(ERROR_CODES.INVALID_TICKET, `工单编号已存在: ${ticketId}`, { ticket_id: ticketId });
    }
    const createdAt = (params && params.createdAt) || ctx.now();
    const draft = createDraftTicket({ ...params, createdAt });
    ctx.tickets.set(draft.ticket_id, draft);
    recordControllerEvent(ctx, {
      eventType: 'TRANSITION',
      action: 'CREATE_DRAFT',
      ticketId: draft.ticket_id,
      actorId: draft.maker_id,
      actorRole: draft.maker_role,
      toState: draft.state,
      timestamp: createdAt,
    });
    return draft;
  } catch (error) {
    recordControllerDenial(ctx, 'CREATE_DRAFT', ticketId, params?.makerId, '', params?.makerRole, error);
    throw error;
  }
}

async function submitAction(ctx, ticketOrId, options = {}) {
  const ticketId = extractTicketId(ticketOrId);
  try {
    const current = typeof ticketOrId === 'string' ? resolveStoredTicket(ctx.tickets, ticketOrId) : ticketOrId;
    const submittedAt = options.submittedAt || ctx.now();
    const next = await submitTicket(current, {
      submittedAt,
      cryptoOptions: options.cryptoOptions || ctx.cryptoOptions,
    });
    ctx.tickets.set(next.ticket_id, next);
    recordControllerEvent(ctx, {
      eventType: 'TRANSITION',
      action: 'SUBMIT',
      ticketId: next.ticket_id,
      actorId: next.maker_id,
      actorRole: next.maker_role,
      fromState: current.state,
      toState: next.state,
      payloadSha256: next.payload_sha256,
      timestamp: submittedAt,
    });
    await ctx.auditLedger.recordAction(
      AUDIT_ACTIONS.TICKET_SUBMITTED,
      { ticket_id: next.ticket_id, payload_sha256: next.payload_sha256, maker_role: next.maker_role },
      { operator: next.maker_id, reviewer: '', tsUtc: submittedAt }
    );
    return next;
  } catch (error) {
    const existing = ctx.tickets.get(ticketId);
    recordControllerDenial(ctx, 'SUBMIT', ticketId, existing?.maker_id, '', existing?.maker_role, error);
    throw error;
  }
}

async function approveAction(ctx, ticketOrId, params) {
  const ticketId = extractTicketId(ticketOrId);
  try {
    const current = typeof ticketOrId === 'string' ? resolveStoredTicket(ctx.tickets, ticketOrId) : ticketOrId;
    const approvedAt = (params && params.approvedAt) || ctx.now();
    const next = await approveTicket(current, {
      ...params,
      approvedAt,
      cryptoOptions: (params && params.cryptoOptions) || ctx.cryptoOptions,
    });
    ctx.tickets.set(next.ticket_id, next);
    recordControllerEvent(ctx, {
      eventType: 'TRANSITION',
      action: 'APPROVE',
      ticketId: next.ticket_id,
      actorId: next.checker_id,
      actorRole: next.checker_role,
      fromState: current.state,
      toState: next.state,
      payloadSha256: next.payload_sha256,
      timestamp: approvedAt,
    });
    await ctx.auditLedger.recordAction(
      AUDIT_ACTIONS.TICKET_APPROVED,
      { ticket_id: next.ticket_id, payload_sha256: next.payload_sha256, checker_role: next.checker_role, reason: next.checker_reason },
      { operator: next.maker_id, reviewer: next.checker_id, tsUtc: approvedAt }
    );
    return next;
  } catch (error) {
    const existing = ctx.tickets.get(ticketId);
    recordControllerDenial(ctx, 'APPROVE', ticketId, existing?.maker_id, params?.checkerId, params?.checkerRole, error);
    throw error;
  }
}

async function rejectAction(ctx, ticketOrId, params) {
  const ticketId = extractTicketId(ticketOrId);
  try {
    const current = typeof ticketOrId === 'string' ? resolveStoredTicket(ctx.tickets, ticketOrId) : ticketOrId;
    const rejectedAt = (params && params.rejectedAt) || ctx.now();
    const next = await rejectTicket(current, {
      ...params,
      rejectedAt,
      cryptoOptions: (params && params.cryptoOptions) || ctx.cryptoOptions,
    });
    ctx.tickets.set(next.ticket_id, next);
    recordControllerEvent(ctx, {
      eventType: 'TRANSITION',
      action: 'REJECT',
      ticketId: next.ticket_id,
      actorId: next.checker_id,
      actorRole: next.checker_role,
      fromState: current.state,
      toState: next.state,
      payloadSha256: next.payload_sha256,
      timestamp: rejectedAt,
    });
    await ctx.auditLedger.recordAction(
      AUDIT_ACTIONS.TICKET_REJECTED,
      { ticket_id: next.ticket_id, payload_sha256: next.payload_sha256, checker_role: next.checker_role, reason: next.checker_reason },
      { operator: next.maker_id, reviewer: next.checker_id, tsUtc: rejectedAt }
    );
    return next;
  } catch (error) {
    const existing = ctx.tickets.get(ticketId);
    recordControllerDenial(ctx, 'REJECT', ticketId, existing?.maker_id, params?.checkerId, params?.checkerRole, error);
    throw error;
  }
}

async function exportPackageAction(ctx, ticketOrId, options = {}) {
  const ticketId = extractTicketId(ticketOrId);
  try {
    const current = typeof ticketOrId === 'string' ? resolveStoredTicket(ctx.tickets, ticketOrId) : ticketOrId;
    const exportedAt = options.exportedAt || ctx.now();
    const result = await exportSignedPackage(current, {
      exportedAt,
      cryptoOptions: options.cryptoOptions || ctx.cryptoOptions,
      auditChain: ctx.auditLedger.getEntries(),
    });
    ctx.tickets.set(result.ticket.ticket_id, result.ticket);
    recordControllerEvent(ctx, {
      eventType: 'TRANSITION',
      action: 'EXPORT',
      ticketId: result.ticket.ticket_id,
      actorId: result.ticket.checker_id,
      actorRole: result.ticket.checker_role,
      fromState: current.state,
      toState: result.ticket.state,
      payloadSha256: result.signedPackage.payload_sha256,
      timestamp: exportedAt,
    });
    await ctx.auditLedger.recordAction(
      AUDIT_ACTIONS.PACKAGE_EXPORTED,
      { ticket_id: result.ticket.ticket_id, payload_sha256: result.signedPackage.payload_sha256 },
      { operator: result.ticket.maker_id, reviewer: result.ticket.checker_id, tsUtc: exportedAt }
    );
    return result;
  } catch (error) {
    const existing = ctx.tickets.get(ticketId);
    recordControllerDenial(ctx, 'EXPORT', ticketId, existing?.maker_id, existing?.checker_id, existing?.checker_role || existing?.maker_role, error);
    throw error;
  }
}

export function createQuarantineController({
  now = () => new Date().toISOString(),
  cryptoOptions = {},
} = {}) {
  const auditLedger = createAuditLedger({ nowUtc: now });
  const ctx = { tickets: new Map(), auditEvents: [], auditLedger, now, cryptoOptions };
  return Object.freeze({
    createDraft: (params) => createDraftAction(ctx, params),
    submit: (ticketOrId, options) => submitAction(ctx, ticketOrId, options),
    approve: (ticketOrId, params) => approveAction(ctx, ticketOrId, params),
    reject: (ticketOrId, params) => rejectAction(ctx, ticketOrId, params),
    exportPackage: (ticketOrId, options) => exportPackageAction(ctx, ticketOrId, options),
    recordRehearsal: (details, actors) => auditLedger.recordAction(AUDIT_ACTIONS.REHEARSAL_RUN, details, actors),
    getTicket: (ticketId) => ctx.tickets.get(ticketId) || null,
    listTickets: () => Object.freeze(Array.from(ctx.tickets.values())),
    getAuditEvents: () => Object.freeze(ctx.auditEvents.slice()),
    getAuditEntries: () => auditLedger.getEntries(),
    verifyAuditChain: () => auditLedger.verify(),
    exportAuditChainJson: (opts) => auditLedger.exportJson(opts),
    verifyImportedAuditJson: (jsonText) => auditLedger.importAndVerifyJson(jsonText),
    exportAuditJson: () => canonicalJson(ctx.auditEvents),
  });
}

// ---------- 主干审计工作台 API 兼容层 ----------

export function createQuarantineWorkbench(options = {}) {
  const ledger = createAuditLedger({ nowUtc: options.nowUtc });
  const doc = options.document || null;
  const urlApi = options.urlApi || (typeof URL !== 'undefined' ? URL : null);
  const downloadHandler = options.downloadHandler || null;

  async function verifyChain() {
    const report = await ledger.verify();
    const summary = formatAuditStatusSummary(report);
    return { report, summary };
  }

  function exportChainJson(exportOptions = {}) {
    const jsonText = ledger.exportJson(exportOptions);
    const filename = exportOptions.filename || 'quarantine-audit-chain.json';
    if (typeof downloadHandler === 'function') {
      downloadHandler(jsonText, filename);
    } else {
      triggerBrowserJsonDownload(jsonText, filename, doc, urlApi);
    }
    return { jsonText, filename };
  }

  async function verifyImportedJson(jsonText) {
    const report = await verifyAuditChainJson(jsonText);
    const summary = formatAuditStatusSummary(report);
    return { report, summary };
  }

  const record = (actionType, details, actors) => ledger.recordAction(actionType, details, actors);
  return {
    actions: AUDIT_ACTIONS,
    recordRehearsal: (details, actors) => record(AUDIT_ACTIONS.REHEARSAL_RUN, details, actors),
    recordTicketSubmitted: (details, actors) => record(AUDIT_ACTIONS.TICKET_SUBMITTED, details, actors),
    recordTicketApproved: (details, actors) => record(AUDIT_ACTIONS.TICKET_APPROVED, details, actors),
    recordTicketRejected: (details, actors) => record(AUDIT_ACTIONS.TICKET_REJECTED, details, actors),
    recordViolationBlocked: (details, actors) => record(AUDIT_ACTIONS.VIOLATION_BLOCKED, details, actors),
    recordPackageExported: (details, actors) => record(AUDIT_ACTIONS.PACKAGE_EXPORTED, details, actors),
    getEntries: () => ledger.getEntries(),
    verifyChain,
    exportChainJson,
    verifyImportedJson,
  };
}

// ---------- 浏览器 UI 控制器（100% 绑定 index.html 全部节点） ----------

export const REQUIRED_DOM_IDS = Object.freeze([
  'modeBadge', 'snapshotStatus', 'auditStatus', 'errorBanner',
  'snapshotHeading', 'btnLoadSample', 'fileSnapshot', 'btnParsePaste', 'snapshotInput', 'snapshotKpis',
  'rehearsalHeading', 'tabBreaker', 'tabQuarantine', 'tabRollback',
  'panelBreaker', 'breakerScope', 'breakerDuration', 'btnRunBreaker',
  'panelQuarantine', 'quarantineHops', 'btnRunQuarantine',
  'panelRollback', 'rollbackTargetTs', 'btnRunRollback',
  'planKpis', 'planResultTables',
  'makerCheckerHeading', 'ticketStatusPill',
  'makerId', 'makerRole', 'makerReason', 'btnCreateTicket', 'ticketIdView', 'ticketFpView',
  'checkerId', 'checkerRole', 'checkerReason', 'confirmFp',
  'btnApproveTicket', 'btnRejectTicket', 'btnExportPackage',
  'auditHeading', 'btnVerifyAudit', 'btnExportAudit', 'fileImportAudit', 'auditVerifyMessage', 'auditTableBody',
]);

const TAB_ID_BY_PLAN = Object.freeze({
  CIRCUIT_BREAKER: 'tabBreaker',
  ASSET_QUARANTINE: 'tabQuarantine',
  POINT_IN_TIME_ROLLBACK: 'tabRollback',
});

function fmtNum(val) {
  return Number(val || 0).toLocaleString('zh-CN');
}

function buildTableBlock(doc, title, headers, rows) {
  const section = doc.createElement('div');
  const heading = doc.createElement('h3');
  heading.textContent = title;
  const scroll = doc.createElement('div');
  scroll.className = 'table-scroll';
  const table = doc.createElement('table');
  const thead = doc.createElement('thead');
  const headRow = doc.createElement('tr');
  for (const col of headers) {
    const th = doc.createElement('th');
    th.textContent = col;
    headRow.append(th);
  }
  thead.append(headRow);
  const tbody = doc.createElement('tbody');
  for (const row of rows) {
    const tr = doc.createElement('tr');
    for (const cell of row) {
      const td = doc.createElement('td');
      td.textContent = String(cell);
      tr.append(td);
    }
    tbody.append(tr);
  }
  table.append(thead, tbody);
  scroll.append(table);
  section.append(heading, scroll);
  return section;
}

function renderKpis(doc, containerEl, items) {
  containerEl.replaceChildren();
  for (const item of items) {
    const card = doc.createElement('div');
    card.className = item.tone ? `kpi-card ${item.tone}` : 'kpi-card';
    const lbl = doc.createElement('div');
    lbl.className = 'k-label';
    lbl.textContent = item.label;
    const val = doc.createElement('div');
    val.className = 'k-val';
    val.textContent = item.value;
    card.append(lbl, val);
    containerEl.append(card);
  }
}

function renderBreakerResult(doc, els, res) {
  renderKpis(doc, els.planKpis, [
    { label: '熔断渠道数', value: `${res.summary.channelCount} 个`, tone: 'warn' },
    { label: '拦截流水笔数', value: fmtNum(res.summary.affectedTxCount), tone: 'info' },
    { label: '拦截金币总额', value: fmtNum(res.summary.blockedGold), tone: 'warn' },
    { label: '拦截钻石总额', value: fmtNum(res.summary.blockedDiamonds), tone: 'warn' },
    { label: '影响角色数', value: fmtNum(res.summary.affectedPlayers), tone: 'ok' },
  ]);
  els.planResultTables.replaceChildren();
  const rows = res.frozenChannels.map((c) => [
    c.label, c.scope, `${c.durationMinutes} 分钟`,
    fmtNum(c.affectedTxCount), fmtNum(c.blockedGold), fmtNum(c.blockedDiamonds),
    c.releaseConditions.join('；'),
  ]);
  els.planResultTables.append(buildTableBlock(
    doc, '局部紧急熔断策略清单',
    ['渠道', '生效范围', '时长', '影响流水', '拦截金币', '拦截钻石', '解除条件'],
    rows
  ));
}

function renderQuarantineResult(doc, els, res) {
  renderKpis(doc, els.planKpis, [
    { label: '待冻结批次', value: `${res.summary.freezeBatchCount} 批`, tone: 'warn' },
    { label: '冻结黑金总额', value: fmtNum(res.summary.totalFrozenGold), tone: 'warn' },
    { label: '冻结钻石总额', value: fmtNum(res.summary.totalFrozenDiamonds), tone: 'warn' },
    { label: '无辜善意第三方', value: `${res.summary.innocentThirdPartyCount} 人`, tone: 'ok' },
    { label: '善意赔付金币', value: fmtNum(res.summary.totalCompensateGold), tone: 'ok' },
  ]);
  els.planResultTables.replaceChildren();
  const freezeRows = res.freezeBatches.map((b) => [
    b.batchId, `${b.characterName} (${b.accountId})`, `第 ${b.taintDepth} 跳`,
    fmtNum(b.frozenGold), fmtNum(b.frozenDiamonds), b.reason,
  ]);
  const compRows = res.innocentCompensations.map((c) => [
    `${c.characterName} (${c.accountId})`, c.originalTxId,
    fmtNum(c.taintedGoldSeized), fmtNum(c.compensateGold), fmtNum(c.compensateDiamonds), c.basis,
  ]);
  els.planResultTables.append(
    buildTableBlock(doc, '待冻结黑金批次清单', ['批次号', '角色/账号', '污点层级', '冻结金币', '冻结钻石', '隔离依据'], freezeRows),
    buildTableBlock(doc, '无辜善意第三方赔付清单', ['善意角色/账号', '原交易号', '追缴黑金', '等额赔付金币', '赔付钻石', '赔付依据'], compRows)
  );
}

function renderRollbackResult(doc, els, res) {
  renderKpis(doc, els.planKpis, [
    { label: '受影响角色数', value: fmtNum(res.summary.affectedCharactersCount), tone: 'warn' },
    { label: '回滚流水笔数', value: fmtNum(res.summary.revertedTxCount), tone: 'info' },
    { label: '金币差额总量', value: fmtNum(res.summary.totalGoldDelta), tone: 'warn' },
    { label: '钻石差额总量', value: fmtNum(res.summary.totalDiamondDelta), tone: 'warn' },
    { label: '评估耗时', value: `${res.elapsedMs} ms`, tone: 'ok' },
  ]);
  els.planResultTables.replaceChildren();
  const deltaRows = res.characterDeltas.map((d) => [
    d.characterName, fmtNum(d.goldDelta), fmtNum(d.diamondDelta), fmtNum(d.revertedTxCount),
  ]);
  const itemRows = res.itemFlows.map((it) => [
    it.txId, it.channel, `${it.itemName} (#${it.itemId})`, fmtNum(it.quantity), it.revertAction,
  ]);
  els.planResultTables.append(
    buildTableBlock(doc, '受影响角色货币差额清单', ['角色名', '金币差额', '钻石差额', '回滚笔数'], deltaRows),
    buildTableBlock(doc, '受影响物品流水回滚清单', ['交易号', '渠道', '物品', '数量', '回滚动作'], itemRows)
  );
}

function renderJournalRehearsalResult(doc, els, res) {
  const q = res.quarantine_and_compensation;
  const rb = res.point_in_time_rollback;
  renderKpis(doc, els.planKpis, [
    { label: '恶意冻结账号', value: `${q.summary.malicious_account_count} 个`, tone: 'warn' },
    { label: '善意第三方角色', value: `${q.summary.bona_fide_character_count} 人`, tone: 'ok' },
    { label: '善意赔付金币', value: fmtNum(q.summary.bona_fide_compensation_gold_total), tone: 'ok' },
    { label: '回滚影响角色', value: fmtNum(rb.affected_characters), tone: 'info' },
    { label: '单遍核算耗时', value: `${res.timing_ms} ms`, tone: 'ok' },
  ]);
  els.planResultTables.replaceChildren();
  const compRows = q.bona_fide_compensation_list.map((c) => [
    c.account, fmtNum(c.freeze_gold), fmtNum(c.compensation_gold), fmtNum(c.compensation_dia), c.tainted_item_uids.join(', ') || '-',
  ]);
  const breakerRows = res.circuit_breaker_recommendations.map((b) => [
    b.channel, b.severity, fmtNum(b.metrics.tainted_tx_count), fmtNum(b.metrics.tainted_gold_volume), b.reason,
  ]);
  els.planResultTables.append(
    buildTableBlock(doc, '复式账本熔断建议清单', ['渠道', '等级', '污点流水数', '污点金币', '触发原因'], breakerRows),
    buildTableBlock(doc, '复式账本善意第三方赔付清单', ['账号', '冻结金币', '赔付金币', '赔付钻石', '涉案物品 UID'], compRows)
  );
}

export function initQuarantineApp(doc = globalThis.document) {
  if (!doc) {
    return null;
  }
  const els = {};
  for (const id of REQUIRED_DOM_IDS) {
    els[id] = doc.getElementById(id);
  }
  const session = createRehearsalSession();
  const controller = createQuarantineController();
  const state = {
    snapshot: null,
    snapshotKind: 'transactions',
    snapshotDigest: '',
    activePlan: 'CIRCUIT_BREAKER',
    planResult: null,
    ticket: null,
  };

  els.modeBadge.textContent = session.mode;
  els.snapshotHeading.dataset.bound = 'true';
  els.rehearsalHeading.dataset.bound = 'true';
  els.makerCheckerHeading.dataset.bound = 'true';
  els.auditHeading.dataset.bound = 'true';

  const showError = (message) => {
    els.errorBanner.textContent = String(message);
    els.errorBanner.hidden = false;
  };
  const clearError = () => {
    els.errorBanner.textContent = '';
    els.errorBanner.hidden = true;
  };

  function renderAuditTable() {
    els.auditTableBody.replaceChildren();
    for (const item of controller.getAuditEntries()) {
      const tr = doc.createElement('tr');
      const payload = item.action_payload || {};
      const cells = [
        item.seq,
        item.ts_utc,
        item.operator || '-',
        item.reviewer || '-',
        payload.action || 'UNKNOWN',
        payload.ticket_id || 'NONE',
        `${item.prev_hash.slice(0, 12)}…`,
        `${item.entry_hash.slice(0, 12)}…`,
      ];
      for (const val of cells) {
        const td = doc.createElement('td');
        td.textContent = String(val);
        tr.append(td);
      }
      els.auditTableBody.append(tr);
    }
  }

  async function refreshAuditStatus(reportOverride = null) {
    const report = reportOverride || await controller.verifyAuditChain();
    const summary = formatAuditStatusSummary(report);
    renderAuditTable();
    if (summary.ok) {
      els.auditStatus.textContent = `审计链：${report.total} 条 (完好)`;
      els.auditStatus.className = 'meta-pill ok';
      els.auditVerifyMessage.textContent = `哈希链校验通过，共 ${report.total} 条记录，末端哈希 ${summary.tailHash.slice(0, 16)}…`;
      return report;
    }
    els.auditStatus.textContent = `审计链异常 (#${report.first_corrupted_index})`;
    els.auditStatus.className = 'meta-pill danger';
    els.auditVerifyMessage.textContent = summary.headline;
    return report;
  }

  function updateTicketView() {
    if (!state.ticket) {
      els.ticketStatusPill.textContent = '暂无工单';
      els.ticketStatusPill.className = 'meta-pill';
      els.ticketIdView.textContent = '-';
      els.ticketFpView.textContent = '-';
      els.btnExportPackage.disabled = true;
      return;
    }
    els.ticketIdView.textContent = state.ticket.ticket_id;
    els.ticketFpView.textContent = state.ticket.payload_sha256 || '-';
    els.ticketStatusPill.textContent = `状态：${state.ticket.state}`;
    els.ticketStatusPill.className = state.ticket.state === TICKET_STATES.APPROVED || state.ticket.state === TICKET_STATES.EXPORTED
      ? 'meta-pill ok'
      : 'meta-pill warn';
    els.btnExportPackage.disabled = state.ticket.state !== TICKET_STATES.APPROVED;
  }

  function getSelectedChannels() {
    return Array.from(doc.querySelectorAll('input[name="channel"]:checked')).map((el) => el.value);
  }

  function runCurrentPlan() {
    clearError();
    if (!state.snapshot) {
      showError('请先加载离线账本快照或样例数据后再执行预演。');
      return;
    }
    try {
      if (state.snapshotKind === 'journal') {
        const targetMs = Date.parse(els.rollbackTargetTs.value);
        state.planResult = runQuarantineRehearsal(state.snapshot, {
          rollback_at_ms: Number.isNaN(targetMs) ? 0 : targetMs,
        });
        renderJournalRehearsalResult(doc, els, state.planResult);
        return;
      }
      if (state.activePlan === 'CIRCUIT_BREAKER') {
        state.planResult = rehearseCircuitBreaker(state.snapshot, {
          channels: getSelectedChannels(),
          scope: els.breakerScope.value,
          durationMinutes: Number(els.breakerDuration.value),
        });
        renderBreakerResult(doc, els, state.planResult);
        return;
      }
      if (state.activePlan === 'ASSET_QUARANTINE') {
        state.planResult = rehearseAssetQuarantine(state.snapshot, {
          maxHops: Number(els.quarantineHops.value),
        });
        renderQuarantineResult(doc, els, state.planResult);
        return;
      }
      state.planResult = rehearsePointInTimeRollback(state.snapshot, {
        targetTimestamp: els.rollbackTargetTs.value,
      });
      renderRollbackResult(doc, els, state.planResult);
    } catch (err) {
      showError(err.message);
    }
  }

  async function applySnapshot(rawObj, sourceLabel) {
    clearError();
    const isJournal = rawObj && Array.isArray(rawObj.journal);
    const isTx = rawObj && Array.isArray(rawObj.transactions);
    if (!isJournal && !isTx) {
      throw new Error('快照 JSON 必须包含 transactions 或 journal 数组');
    }
    state.snapshot = rawObj;
    state.snapshotKind = isJournal ? 'journal' : 'transactions';
    state.snapshotDigest = await sha256Hex(canonicalJson(rawObj));
    state.ticket = null;
    updateTicketView();
    const rowCount = isJournal ? rawObj.journal.length : rawObj.transactions.length;
    const seedCount = isJournal
      ? (rawObj.seeds?.seed_accounts || []).length
      : (rawObj.taintSeeds || []).length;
    els.snapshotStatus.textContent = `已加载：${rawObj.snapshotId || sourceLabel}`;
    els.snapshotStatus.className = 'meta-pill ok';
    renderKpis(doc, els.snapshotKpis, [
      { label: '演练模式', value: session.mode, tone: 'warn' },
      { label: '流水总数', value: fmtNum(rowCount), tone: 'info' },
      { label: '污点源账号', value: fmtNum(seedCount), tone: 'warn' },
      { label: '快照摘要', value: `${state.snapshotDigest.slice(0, 12)}…`, tone: 'ok' },
    ]);
    await controller.recordRehearsal(
      { source_label: sourceLabel, row_count: rowCount, snapshot_digest: state.snapshotDigest },
      { operator: els.makerId.value.trim() || 'OPERATOR', reviewer: '' }
    );
    await refreshAuditStatus();
    runCurrentPlan();
  }

  function switchTab(planType) {
    state.activePlan = planType;
    for (const [planKey, tabId] of Object.entries(TAB_ID_BY_PLAN)) {
      els[tabId].setAttribute('aria-selected', String(planKey === planType));
    }
    els.panelBreaker.hidden = planType !== 'CIRCUIT_BREAKER';
    els.panelQuarantine.hidden = planType !== 'ASSET_QUARANTINE';
    els.panelRollback.hidden = planType !== 'POINT_IN_TIME_ROLLBACK';
    if (state.snapshot) {
      runCurrentPlan();
    }
  }

  async function handleCreateTicket() {
    clearError();
    if (!state.planResult) {
      showError('请先运行一项预案预演再生成锁定工单。');
      return;
    }
    try {
      const ticketId = `QRT-${Date.now()}-${Math.floor(Math.random() * 9000 + 1000)}`;
      controller.createDraft({
        ticketId,
        actionPayload: {
          mode: DEFAULT_MODE,
          snapshot_digest: state.snapshotDigest,
          reason: els.makerReason.value.trim(),
          plan_result: state.planResult,
        },
        makerId: els.makerId.value,
        makerRole: els.makerRole.value,
        summary: els.makerReason.value,
      });
      state.ticket = await controller.submit(ticketId);
      updateTicketView();
      await refreshAuditStatus();
    } catch (err) {
      showError(err.message);
      await refreshAuditStatus();
    }
  }

  async function handleReview(decision) {
    clearError();
    if (!state.ticket) {
      showError('请先由发起人生成锁定工单。');
      return;
    }
    try {
      const params = {
        checkerId: els.checkerId.value,
        checkerRole: els.checkerRole.value,
        reason: els.checkerReason.value,
        confirmedHash: els.confirmFp.value,
      };
      state.ticket = decision === 'APPROVE'
        ? await controller.approve(state.ticket.ticket_id, params)
        : await controller.reject(state.ticket.ticket_id, params);
      updateTicketView();
      await refreshAuditStatus();
    } catch (err) {
      showError(err.message);
      await refreshAuditStatus();
    }
  }

  async function handleExportPackage() {
    clearError();
    if (!state.ticket) {
      showError('暂无可导出的工单。');
      return;
    }
    try {
      const exported = await controller.exportPackage(state.ticket.ticket_id);
      state.ticket = exported.ticket;
      updateTicketView();
      await refreshAuditStatus();
      triggerBrowserJsonDownload(
        JSON.stringify(exported.signedPackage, null, 2),
        `${state.ticket.ticket_id}-dryrun-package.json`,
        doc,
        globalThis.URL
      );
    } catch (err) {
      showError(err.message);
      await refreshAuditStatus();
    }
  }

  els.btnLoadSample.addEventListener('click', async () => {
    const sample = buildSampleIncidentSnapshot();
    els.snapshotInput.value = JSON.stringify(sample, null, 2);
    await applySnapshot(sample, '内置样例快照');
  });
  els.btnParsePaste.addEventListener('click', async () => {
    try {
      await applySnapshot(JSON.parse(els.snapshotInput.value), '手动粘贴快照');
    } catch (err) {
      showError(`快照 JSON 解析失败：${err.message}`);
    }
  });
  els.fileSnapshot.addEventListener('change', async (ev) => {
    const file = ev.target.files && ev.target.files[0];
    if (!file) { return; }
    try {
      const text = await file.text();
      els.snapshotInput.value = text;
      await applySnapshot(JSON.parse(text), file.name);
    } catch (err) {
      showError(`读取快照文件失败：${err.message}`);
    }
  });
  els.tabBreaker.addEventListener('click', () => switchTab('CIRCUIT_BREAKER'));
  els.tabQuarantine.addEventListener('click', () => switchTab('ASSET_QUARANTINE'));
  els.tabRollback.addEventListener('click', () => switchTab('POINT_IN_TIME_ROLLBACK'));
  els.btnRunBreaker.addEventListener('click', runCurrentPlan);
  els.btnRunQuarantine.addEventListener('click', runCurrentPlan);
  els.btnRunRollback.addEventListener('click', runCurrentPlan);
  els.btnCreateTicket.addEventListener('click', handleCreateTicket);
  els.btnApproveTicket.addEventListener('click', () => handleReview('APPROVE'));
  els.btnRejectTicket.addEventListener('click', () => handleReview('REJECT'));
  els.btnExportPackage.addEventListener('click', handleExportPackage);
  els.btnVerifyAudit.addEventListener('click', () => { void refreshAuditStatus(); });
  els.btnExportAudit.addEventListener('click', () => {
    const jsonText = controller.exportAuditChainJson();
    triggerBrowserJsonDownload(jsonText, 'quarantine-audit-chain.json', doc, globalThis.URL);
  });
  els.fileImportAudit.addEventListener('change', async (ev) => {
    const file = ev.target.files && ev.target.files[0];
    if (!file) { return; }
    try {
      const text = await file.text();
      const report = await controller.verifyImportedAuditJson(text);
      await refreshAuditStatus(report);
    } catch (err) {
      showError(`导入审计链 JSON 失败：${err.message}`);
    }
  });

  return { session, controller, state, refreshAuditStatus };
}

if (typeof document !== 'undefined') {
  document.addEventListener('DOMContentLoaded', () => {
    globalThis.__quarantineApp = initQuarantineApp(document);
  });
}
