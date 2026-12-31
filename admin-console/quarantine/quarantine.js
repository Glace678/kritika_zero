// 【职责】离线应急隔离台前端控制器，负责关键动作自动记链、一键完整性校验、篡改定位展示与 JSON 导出复验。
// 【上下游】调用 rehearsal_engine.js 完成哈希链计算与校验；对接离线应急隔离台页面 DOM 事件。
// 【不变量】仅在本地内存维护审计哈希链，绝不向 localStorage/sessionStorage/cookie 持久化任何敏感凭据。
// 【修改指南】新增应急动作类型时需同步更新 AUDIT_ACTIONS 与 test_quarantine.mjs 中的控制器验证用例。

import {
  AUDIT_ACTIONS,
  GENESIS_HASH,
  createAuditLedger,
  verifyAuditChainJson,
} from './rehearsal_engine.js';

function formatStatusSummary(report) {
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

function renderReportToDom(doc, summary) {
  if (!doc) {
    return;
  }
  const statusEl = doc.querySelector('#audit-chain-status');
  if (statusEl) {
    statusEl.textContent = summary.ok
      ? `${summary.headline} | 尾哈希: ${summary.tailHash}`
      : summary.headline;
    statusEl.dataset.status = summary.level;
  }
  const errorListEl = doc.querySelector('#audit-chain-errors');
  if (!errorListEl) {
    return;
  }
  errorListEl.textContent = summary.errors
    .map((err) => `[index=${err.index}, seq=${err.seq}] ${err.code}: expected=${err.expected} actual=${err.actual}`)
    .join('\n');
}

function bindWorkbenchDom(activeDoc, handlers) {
  if (!activeDoc) {
    return;
  }
  const verifyBtn = activeDoc.querySelector('#btn-verify-audit');
  if (verifyBtn) {
    verifyBtn.addEventListener('click', () => {
      void handlers.verifyChain();
    });
  }
  const exportBtn = activeDoc.querySelector('#btn-export-audit');
  if (exportBtn) {
    exportBtn.addEventListener('click', () => {
      handlers.exportChainJson();
    });
  }
  const importInput = activeDoc.querySelector('#input-import-audit');
  if (importInput) {
    importInput.addEventListener('change', async (event) => {
      const file = event.target?.files?.[0];
      if (file && typeof file.text === 'function') {
        const text = await file.text();
        await handlers.verifyImportedJson(text);
      }
    });
  }
}

export function createQuarantineWorkbench(options = {}) {
  const ledger = createAuditLedger({ nowUtc: options.nowUtc });
  const doc = options.document || null;
  const urlApi = options.urlApi || (typeof URL !== 'undefined' ? URL : null);
  const downloadHandler = options.downloadHandler || null;

  async function verifyChain() {
    const report = await ledger.verify();
    const summary = formatStatusSummary(report);
    renderReportToDom(doc, summary);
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
    const summary = formatStatusSummary(report);
    renderReportToDom(doc, summary);
    return { report, summary };
  }

  const record = (actionType, details, actors) => ledger.recordAction(actionType, details, actors);
  const bindDom = (targetDoc) => bindWorkbenchDom(targetDoc || doc, {
    verifyChain,
    exportChainJson,
    verifyImportedJson,
  });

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
    bindDom,
  };
}

if (typeof document !== 'undefined') {
  document.addEventListener('DOMContentLoaded', () => {
    const workbench = createQuarantineWorkbench({ document });
    workbench.bindDom(document);
    globalThis.__quarantineWorkbench = workbench;
  });
}
