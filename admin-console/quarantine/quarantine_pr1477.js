// 职责：黑金应急演练隔离台前端交互控制器，负责快照导入、三类预案渲染、双人复核与策略包导出。
// 上下游：由 admin-console/quarantine/index.html 加载，调用同目录 rehearsal_engine.js 纯离线计算模块。
// 线程/不变量：浏览器主线程执行；强制锁定 DRY-RUN REHEARSAL，禁止任何 fetch 或生产库写请求。
// 修改后的验证入口：node admin-console/quarantine/test_quarantine.mjs

import {
  DEFAULT_MODE,
  appendAuditEntry,
  buildSampleIncidentSnapshot,
  canonicalJson,
  createRehearsalSession,
  createRehearsalTicket,
  exportApprovedPackage,
  rehearseAssetQuarantine,
  rehearseCircuitBreaker,
  rehearsePointInTimeRollback,
  reviewRehearsalTicket,
  sha256Hex,
  verifyAuditChain,
} from "./rehearsal_engine.js";

const session = createRehearsalSession();
const state = {
  snapshot: null,
  snapshotDigest: "",
  activePlan: "CIRCUIT_BREAKER",
  planResult: null,
  ticket: null,
  auditChain: [],
};

function byId(id) {
  return document.getElementById(id);
}

function fmtNum(val) {
  return Number(val || 0).toLocaleString("zh-CN");
}

function showError(message) {
  const banner = byId("errorBanner");
  banner.textContent = String(message);
  banner.hidden = false;
}

function clearError() {
  const banner = byId("errorBanner");
  banner.textContent = "";
  banner.hidden = true;
}

function renderKpis(containerId, items) {
  const root = byId(containerId);
  root.replaceChildren();
  for (const item of items) {
    const card = document.createElement("div");
    card.className = item.tone ? `kpi-card ${item.tone}` : "kpi-card";
    const lbl = document.createElement("div");
    lbl.className = "k-label";
    lbl.textContent = item.label;
    const val = document.createElement("div");
    val.className = "k-val";
    val.textContent = item.value;
    card.append(lbl, val);
    root.append(card);
  }
}

function buildTableBlock(title, headers, rows) {
  const section = document.createElement("div");
  const heading = document.createElement("h3");
  heading.textContent = title;
  const scroll = document.createElement("div");
  scroll.className = "table-scroll";
  const table = document.createElement("table");
  const thead = document.createElement("thead");
  const headRow = document.createElement("tr");
  for (const col of headers) {
    const th = document.createElement("th");
    th.textContent = col;
    headRow.append(th);
  }
  thead.append(headRow);
  const tbody = document.createElement("tbody");
  for (const row of rows) {
    const tr = document.createElement("tr");
    for (const cell of row) {
      const td = document.createElement("td");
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

function renderBreakerResult(res) {
  renderKpis("planKpis", [
    { label: "熔断渠道数", value: `${res.summary.channelCount} 个`, tone: "warn" },
    { label: "拦截流水笔数", value: fmtNum(res.summary.affectedTxCount), tone: "info" },
    { label: "拦截金币总额", value: fmtNum(res.summary.blockedGold), tone: "warn" },
    { label: "拦截钻石总额", value: fmtNum(res.summary.blockedDiamonds), tone: "warn" },
    { label: "影响角色数", value: fmtNum(res.summary.affectedPlayers), tone: "ok" },
  ]);
  const wrap = byId("planResultTables");
  wrap.replaceChildren();
  const rows = res.frozenChannels.map((c) => [
    c.label,
    c.scope,
    `${c.durationMinutes} 分钟`,
    fmtNum(c.affectedTxCount),
    fmtNum(c.blockedGold),
    fmtNum(c.blockedDiamonds),
    c.releaseConditions.join("；"),
  ]);
  wrap.append(buildTableBlock(
    "局部紧急熔断策略清单",
    ["渠道", "生效范围", "时长", "影响流水", "拦截金币", "拦截钻石", "解除条件"],
    rows
  ));
}

function renderQuarantineResult(res) {
  renderKpis("planKpis", [
    { label: "待冻结批次", value: `${res.summary.freezeBatchCount} 批`, tone: "warn" },
    { label: "冻结黑金总额", value: fmtNum(res.summary.totalFrozenGold), tone: "warn" },
    { label: "冻结钻石总额", value: fmtNum(res.summary.totalFrozenDiamonds), tone: "warn" },
    { label: "无辜善意第三方", value: `${res.summary.innocentThirdPartyCount} 人`, tone: "ok" },
    { label: "善意赔付金币", value: fmtNum(res.summary.totalCompensateGold), tone: "ok" },
  ]);
  const wrap = byId("planResultTables");
  wrap.replaceChildren();
  const freezeRows = res.freezeBatches.map((b) => [
    b.batchId,
    `${b.characterName} (${b.accountId})`,
    `第 ${b.taintDepth} 跳`,
    fmtNum(b.frozenGold),
    fmtNum(b.frozenDiamonds),
    b.reason,
  ]);
  const compRows = res.innocentCompensations.map((c) => [
    `${c.characterName} (${c.accountId})`,
    c.originalTxId,
    fmtNum(c.taintedGoldSeized),
    fmtNum(c.compensateGold),
    fmtNum(c.compensateDiamonds),
    c.basis,
  ]);
  wrap.append(
    buildTableBlock("待冻结黑金批次清单", ["批次号", "角色/账号", "污点层级", "冻结金币", "冻结钻石", "隔离依据"], freezeRows),
    buildTableBlock("无辜善意第三方赔付清单", ["善意角色/账号", "原交易号", "追缴黑金", "等额赔付金币", "赔付钻石", "赔付依据"], compRows)
  );
}

function renderRollbackResult(res) {
  renderKpis("planKpis", [
    { label: "受影响角色数", value: fmtNum(res.summary.affectedCharactersCount), tone: "warn" },
    { label: "回滚流水笔数", value: fmtNum(res.summary.revertedTxCount), tone: "info" },
    { label: "金币差额总量", value: fmtNum(res.summary.totalGoldDelta), tone: "warn" },
    { label: "钻石差额总量", value: fmtNum(res.summary.totalDiamondDelta), tone: "warn" },
    { label: "评估耗时", value: `${res.elapsedMs} ms`, tone: "ok" },
  ]);
  const wrap = byId("planResultTables");
  wrap.replaceChildren();
  const deltaRows = res.characterDeltas.map((d) => [
    d.characterName,
    fmtNum(d.goldDelta),
    fmtNum(d.diamondDelta),
    fmtNum(d.revertedTxCount),
  ]);
  const itemRows = res.itemFlows.map((it) => [
    it.txId,
    it.channel,
    `${it.itemName} (#${it.itemId})`,
    fmtNum(it.quantity),
    it.revertAction,
  ]);
  wrap.append(
    buildTableBlock("受影响角色货币差额清单", ["角色名", "金币差额", "钻石差额", "回滚笔数"], deltaRows),
    buildTableBlock("受影响物品流水回滚清单", ["交易号", "渠道", "物品", "数量", "回滚动作"], itemRows)
  );
}

async function recordAudit(actor, action, ticketId, payload) {
  state.auditChain = await appendAuditEntry(state.auditChain, { actor, action, ticketId, payload });
  renderAuditTable();
  await runAuditVerify();
}

function renderAuditTable() {
  const tbody = byId("auditTableBody");
  tbody.replaceChildren();
  for (const item of state.auditChain) {
    const tr = document.createElement("tr");
    const cells = [
      item.index,
      item.timestamp,
      item.actor,
      item.action,
      item.ticketId,
      `${item.prevHash.slice(0, 12)}…`,
      `${item.entryHash.slice(0, 12)}…`,
    ];
    for (const val of cells) {
      const td = document.createElement("td");
      td.textContent = String(val);
      tr.append(td);
    }
    tbody.append(tr);
  }
}

async function runAuditVerify() {
  const check = await verifyAuditChain(state.auditChain);
  const pill = byId("auditStatus");
  const msg = byId("auditVerifyMessage");
  if (check.valid) {
    pill.textContent = `审计链：${check.length} 条 (完好)`;
    pill.className = "meta-pill ok";
    msg.textContent = `哈希链校验通过，共 ${check.length} 条记录，末端哈希 ${check.tipHash.slice(0, 16)}…`;
    return;
  }
  pill.textContent = `审计链异常 (#${check.brokenIndex})`;
  pill.className = "meta-pill danger";
  msg.textContent = `检测到篡改：${check.reason}`;
}

async function applySnapshot(rawObj, sourceLabel) {
  clearError();
  if (!rawObj || !Array.isArray(rawObj.transactions)) {
    throw new Error("快照 JSON 必须包含 transactions 数组");
  }
  state.snapshot = rawObj;
  state.snapshotDigest = await sha256Hex(canonicalJson(rawObj));
  state.ticket = null;
  updateTicketView();
  byId("snapshotStatus").textContent = `已加载：${rawObj.snapshotId || sourceLabel}`;
  byId("snapshotStatus").className = "meta-pill ok";
  renderKpis("snapshotKpis", [
    { label: "演练模式", value: session.mode, tone: "warn" },
    { label: "流水总数", value: fmtNum(rawObj.transactions.length), tone: "info" },
    { label: "污点源账号", value: fmtNum((rawObj.taintSeeds || []).length), tone: "warn" },
    { label: "快照摘要", value: `${state.snapshotDigest.slice(0, 12)}…`, tone: "ok" },
  ]);
  await recordAudit("OPERATOR", "LOAD_SNAPSHOT", "NONE", {
    sourceLabel,
    txCount: rawObj.transactions.length,
    snapshotDigest: state.snapshotDigest,
  });
  runCurrentPlan();
}

function getSelectedChannels() {
  return Array.from(document.querySelectorAll('input[name="channel"]:checked')).map((el) => el.value);
}

function runCurrentPlan() {
  clearError();
  if (!state.snapshot) {
    showError("请先加载离线账本快照或样例数据后再执行预演。");
    return;
  }
  try {
    if (state.activePlan === "CIRCUIT_BREAKER") {
      state.planResult = rehearseCircuitBreaker(state.snapshot, {
        channels: getSelectedChannels(),
        scope: byId("breakerScope").value,
        durationMinutes: Number(byId("breakerDuration").value),
      });
      renderBreakerResult(state.planResult);
      return;
    }
    if (state.activePlan === "ASSET_QUARANTINE") {
      state.planResult = rehearseAssetQuarantine(state.snapshot, {
        maxHops: Number(byId("quarantineHops").value),
      });
      renderQuarantineResult(state.planResult);
      return;
    }
    state.planResult = rehearsePointInTimeRollback(state.snapshot, {
      targetTimestamp: byId("rollbackTargetTs").value,
    });
    renderRollbackResult(state.planResult);
  } catch (err) {
    showError(err.message);
  }
}

function switchTab(planType) {
  state.activePlan = planType;
  for (const btn of document.querySelectorAll('[role="tab"]')) {
    btn.setAttribute("aria-selected", String(btn.dataset.plan === planType));
  }
  byId("panelBreaker").hidden = planType !== "CIRCUIT_BREAKER";
  byId("panelQuarantine").hidden = planType !== "ASSET_QUARANTINE";
  byId("panelRollback").hidden = planType !== "POINT_IN_TIME_ROLLBACK";
  if (state.snapshot) {
    runCurrentPlan();
  }
}

function updateTicketView() {
  const pill = byId("ticketStatusPill");
  const exportBtn = byId("btnExportPackage");
  if (!state.ticket) {
    pill.textContent = "暂无工单";
    pill.className = "meta-pill";
    byId("ticketIdView").textContent = "-";
    byId("ticketFpView").textContent = "-";
    exportBtn.disabled = true;
    return;
  }
  byId("ticketIdView").textContent = state.ticket.ticketId;
  byId("ticketFpView").textContent = state.ticket.fingerprint;
  pill.textContent = `状态：${state.ticket.status}`;
  pill.className = state.ticket.status === "APPROVED" ? "meta-pill ok" : "meta-pill warn";
  exportBtn.disabled = state.ticket.status !== "APPROVED";
}

async function handleCreateTicket() {
  clearError();
  if (!state.planResult) {
    showError("请先运行一项预案预演再生成锁定工单。");
    return;
  }
  try {
    state.ticket = await createRehearsalTicket({
      makerId: byId("makerId").value,
      reason: byId("makerReason").value,
      planResult: state.planResult,
      snapshotDigest: state.snapshotDigest,
    });
    updateTicketView();
    await recordAudit(state.ticket.makerId, "CREATE_TICKET", state.ticket.ticketId, {
      fingerprint: state.ticket.fingerprint,
      planType: state.ticket.planType,
    });
  } catch (err) {
    showError(err.message);
  }
}

async function handleReview(decision) {
  clearError();
  try {
    state.ticket = await reviewRehearsalTicket({
      ticket: state.ticket,
      checkerId: byId("checkerId").value,
      decision,
      reviewReason: byId("checkerReason").value,
      confirmFingerprint: byId("confirmFp").value,
    });
    updateTicketView();
    await recordAudit(state.ticket.review.checkerId, `REVIEW_${state.ticket.status}`, state.ticket.ticketId, {
      decision: state.ticket.status,
      verifiedFingerprint: state.ticket.review.verifiedFingerprint,
    });
  } catch (err) {
    showError(err.message);
  }
}

async function handleExportPackage() {
  clearError();
  try {
    const pkg = await exportApprovedPackage({
      ticket: state.ticket,
      auditChain: state.auditChain,
    });
    await recordAudit(state.ticket.review.checkerId, "EXPORT_PACKAGE", state.ticket.ticketId, {
      packageDigest: pkg.packageDigest,
    });
    const blob = new Blob([JSON.stringify(pkg, null, 2)], { type: "application/json" });
    const url = URL.createObjectURL(blob);
    const link = document.createElement("a");
    link.href = url;
    link.download = `${state.ticket.ticketId}-dryrun-package.json`;
    link.click();
    URL.revokeObjectURL(url);
  } catch (err) {
    showError(err.message);
  }
}

function bindEvents() {
  byId("modeBadge").textContent = DEFAULT_MODE;
  byId("btnLoadSample").addEventListener("click", async () => {
    const sample = buildSampleIncidentSnapshot();
    byId("snapshotInput").value = JSON.stringify(sample, null, 2);
    await applySnapshot(sample, "内置样例快照");
  });
  byId("btnParsePaste").addEventListener("click", async () => {
    try {
      const parsed = JSON.parse(byId("snapshotInput").value);
      await applySnapshot(parsed, "手动粘贴快照");
    } catch (err) {
      showError(`快照 JSON 解析失败：${err.message}`);
    }
  });
  byId("fileSnapshot").addEventListener("change", async (ev) => {
    const file = ev.target.files && ev.target.files[0];
    if (!file) { return; }
    try {
      const text = await file.text();
      byId("snapshotInput").value = text;
      await applySnapshot(JSON.parse(text), file.name);
    } catch (err) {
      showError(`读取快照文件失败：${err.message}`);
    }
  });
  for (const btn of document.querySelectorAll('[role="tab"]')) {
    btn.addEventListener("click", () => switchTab(btn.dataset.plan));
  }
  byId("btnRunBreaker").addEventListener("click", runCurrentPlan);
  byId("btnRunQuarantine").addEventListener("click", runCurrentPlan);
  byId("btnRunRollback").addEventListener("click", runCurrentPlan);
  byId("btnCreateTicket").addEventListener("click", handleCreateTicket);
  byId("btnApproveTicket").addEventListener("click", () => handleReview("APPROVE"));
  byId("btnRejectTicket").addEventListener("click", () => handleReview("REJECT"));
  byId("btnExportPackage").addEventListener("click", handleExportPackage);
  byId("btnVerifyAudit").addEventListener("click", runAuditVerify);
}

if (typeof document !== "undefined") {
  document.addEventListener("DOMContentLoaded", bindEvents);
}
