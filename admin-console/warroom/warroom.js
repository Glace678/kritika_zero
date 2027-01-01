// 【职责】作战大屏主控入口，串联证据链验真器与 FairPlay 健康度面板并管理实盘/离线/mock 三态切换。
// 【上下游】调用 l121_evidence_verifier.js 与 l121_health_panel.js；实盘模式仅发起只读 GET 请求与可选 SSE。
// 【不变量】全链路使用 document.createElement/textContent/replaceChildren，零写请求、零外链、兼容严格 CSP。
// 【修改指南】新增数据源模式时须确保所有记录先经 verifyEvidenceChain 验真，再交由 computeHealthPanelState 渲染。

import {
  GENESIS_HASH,
  VERIFY_STATUS,
  javaDouble,
  serializeAdminSupportJson,
  sha256Hex,
  verifyEvidenceChain,
} from './l121_evidence_verifier.js';
import {
  SseRenderLatencyTracker,
  computeHealthPanelState,
  renderHealthPanel,
} from './l121_health_panel.js';
import { normalizeForensicsPayload } from './l121_forensics_normalizer.js';

export const FORENSICS_BUNDLE_SCHEMA = 'l121-forensics-bundle/v1';

const MOCK_SAMPLES = Object.freeze([
  { id: 1, at: 1735560000100, owner: 10001, category: 'SPEED', observed: 1120, allowance: 1000, hard: false, score: 22.5, verdict: 'PASS', detectLatencyMs: 1.4 },
  { id: 2, at: 1735560001200, owner: 10002, category: 'DAMAGE', observed: 4200, allowance: 3500, hard: false, score: 38, verdict: 'OBSERVE', detectLatencyMs: 2.1 },
  { id: 3, at: 1735560002300, owner: 10003, category: 'CURRENCY', observed: 9000, allowance: 5000, hard: false, score: 64.5, verdict: 'CORRECT', detectLatencyMs: 3.6 },
  { id: 4, at: 1735560003400, owner: 10004, category: 'FLIGHT', observed: 1850, allowance: 600, hard: false, score: 88, verdict: 'QUARANTINE', detectLatencyMs: 5.2 },
  { id: 5, at: 1735560004500, owner: 10005, category: 'COOLDOWN', observed: 15000, allowance: 1000, hard: true, score: 100, verdict: 'AUTO_SUSPEND', detectLatencyMs: 9.8 },
]);

/** 构造通过完整 SHA-256 链校验的内置演练取证包。 */
export async function createMockBundle() {
  let prev = GENESIS_HASH;
  const evidenceChain = [];
  for (const item of MOCK_SAMPLES) {
    const detail = serializeAdminSupportJson([
      javaDouble(item.observed),
      javaDouble(item.allowance),
      Boolean(item.hard),
    ]);
    const payload = serializeAdminSupportJson([
      item.at,
      item.owner,
      item.category,
      javaDouble(item.score),
      item.verdict,
      detail,
      prev,
    ]);
    const digest = await sha256Hex(payload);
    evidenceChain.push({
      id: item.id,
      at: item.at,
      owner: item.owner,
      category: item.category,
      score: item.score,
      verdict: item.verdict,
      detail,
      previous: prev,
      digest,
      detectLatencyMs: item.detectLatencyMs,
    });
    prev = digest;
  }
  return {
    schema: FORENSICS_BUNDLE_SCHEMA,
    generatedAt: '2026-12-30T12:00:00Z',
    policySnapshot: { watch: 30, correct: 60, quarantine: 85, suspend: 100, halfLifeMs: 30000 },
    reviewReport: { streams: 64, tested: 512, observed: 7, bh: 4, by: 2, reviewStreams: 2 },
    evidenceChain,
  };
}

/** 安全解析多契约离线取证包 JSON 文本（支持 L116–L120 与 l121-forensics-bundle/v1）。 */
export function parseForensicsBundleJson(rawText) {
  const normalized = normalizeForensicsPayload(rawText);
  return {
    ...normalized,
    schema: normalized.sourceSchemaVersion,
  };
}

function makeEl(doc, tag, text, className) {
  const node = doc.createElement(tag);
  if (text !== null && text !== undefined) {
    node.textContent = String(text);
  }
  if (className) {
    node.className = className;
  }
  return node;
}

function shortHash(value) {
  if (typeof value !== 'string' || value.length === 0) {
    return '—';
  }
  return value.length > 12 ? `${value.slice(0, 12)}…` : value;
}

function resolveBadgeClass(status) {
  if (status === VERIFY_STATUS.VERIFIED) {
    return 'wr-badge wr-badge-verified';
  }
  if (status === VERIFY_STATUS.PARTIAL_DB_FALLBACK) {
    return 'wr-badge wr-badge-fallback';
  }
  return 'wr-badge wr-badge-broken';
}

/** 渲染右上角证据链验真徽章。 */
export function renderEvidenceBadge(container, report) {
  if (!container || !container.ownerDocument) {
    return;
  }
  const doc = container.ownerDocument;
  const badge = makeEl(doc, 'div', null, resolveBadgeClass(report.status));
  badge.setAttribute('data-verify-status', report.status);
  badge.append(
    makeEl(doc, 'strong', report.status, 'wr-badge-status'),
    makeEl(
      doc,
      'span',
      `已校验 ${report.checkedCount} 条 · 形态 ${report.sourceShape}`,
      'wr-badge-meta',
    ),
    makeEl(doc, 'div', report.reason, 'wr-badge-reason'),
  );
  container.replaceChildren(badge);
}

/** 渲染断链定位抽屉（仅在 BROKEN 时高亮首条断链记录详情）。 */
export function renderBrokenDrawer(container, report) {
  if (!container || !container.ownerDocument) {
    return;
  }
  const doc = container.ownerDocument;
  if (report.status !== VERIFY_STATUS.BROKEN) {
    container.replaceChildren();
    container.hidden = true;
    return;
  }
  container.hidden = false;
  const drawer = makeEl(doc, 'aside', null, 'wr-broken-drawer');
  drawer.setAttribute('role', 'alert');
  drawer.append(
    makeEl(doc, 'div', '证据链校验异常 · 断链定位', 'wr-card-title'),
    makeEl(doc, 'div', `首条断链记录 ID: ${report.brokenRecordId ?? '未知'}`, 'wr-metric-line'),
    makeEl(doc, 'div', `期望前驱/摘要 (前12位): ${shortHash(report.expectedDigest)}`, 'wr-metric-line'),
    makeEl(doc, 'div', `实际记录值 (前12位): ${shortHash(report.actualDigest)}`, 'wr-metric-line'),
    makeEl(doc, 'div', report.reason, 'wr-card-note'),
  );
  container.replaceChildren(drawer);
}

function buildToolbar(doc, controller) {
  const bar = makeEl(doc, 'div', null, 'wr-toolbar');
  const modes = [
    ['live', '实盘只读'],
    ['mock', 'Mock 演练'],
    ['offline', '离线取证包'],
  ];
  for (const [modeKey, label] of modes) {
    const btn = makeEl(doc, 'button', label, 'wr-mode-btn');
    btn.type = 'button';
    btn.setAttribute('data-mode', modeKey);
    btn.addEventListener('click', () => {
      if (modeKey === 'live') {
        controller.loadLive();
      } else if (modeKey === 'mock') {
        controller.loadMock();
      }
    });
    bar.append(btn);
  }
  const fileInput = doc.createElement('input');
  fileInput.type = 'file';
  fileInput.accept = '.json,application/json';
  fileInput.setAttribute('aria-label', '导入离线取证包 JSON');
  fileInput.addEventListener('change', async () => {
    const file = fileInput.files?.[0];
    if (!file) {
      return;
    }
    try {
      const text = await file.text();
      await controller.loadOfflineBundleText(text);
    } catch (err) {
      controller.setStatusMessage(`离线取证包解析失败：${err instanceof Error ? err.message : String(err)}`);
    }
  });
  bar.append(fileInput);
  return bar;
}

/** 创建作战大屏控制器并绑定三态切换与安全 DOM 渲染。 */
export function createWarroomController(root, options = {}) {
  const fetchFn = options.fetchFn ?? globalThis.fetch?.bind(globalThis);
  const tracker = new SseRenderLatencyTracker(256);
  let activeMode = 'live';
  let eventSource = null;

  const doc = root?.ownerDocument ?? null;
  const badgeSlot = doc ? makeEl(doc, 'div', null, 'wr-badge-slot') : null;
  const drawerSlot = doc ? makeEl(doc, 'div', null, 'wr-drawer-slot') : null;
  const panelSlot = doc ? makeEl(doc, 'div', null, 'wr-panel-slot') : null;
  const statusSlot = doc ? makeEl(doc, 'p', '', 'wr-status-line') : null;

  async function renderSnapshot(evidenceInput, extra = {}) {
    const startAt = extra.arrivalAt ?? performance.now();
    const report = await verifyEvidenceChain(evidenceInput, {
      suspendThreshold: extra.policySnapshot?.suspend,
    });
    const healthState = computeHealthPanelState({
      records: report.records,
      tuningRows: extra.tuningRows ?? [],
      policySnapshot: extra.policySnapshot ?? null,
      reviewReport: extra.reviewReport ?? null,
      sseLatencyStats: tracker.snapshot(),
      mode: activeMode,
    });
    if (badgeSlot && drawerSlot && panelSlot) {
      renderEvidenceBadge(badgeSlot, report);
      renderBrokenDrawer(drawerSlot, report);
      renderHealthPanel(panelSlot, healthState);
    }
    if (extra.measureSse) {
      tracker.measure(startAt, performance.now());
    }
    return { report, healthState };
  }

  async function loadLive() {
    activeMode = 'live';
    if (!fetchFn) {
      throw new Error('fetch 不可用，无法读取实盘只读视图');
    }
    const readInit = { method: 'GET', cache: 'no-store', credentials: 'same-origin' };
    const [fpRes, tuningRes] = await Promise.all([
      fetchFn('/api/view?view=fairplay', readInit),
      fetchFn('/api/view?view=tuning', readInit),
    ]);
    if (!fpRes.ok) {
      throw new Error(`读取 view=fairplay 失败: HTTP ${fpRes.status}`);
    }
    const fpJson = await fpRes.json();
    const tuningJson = tuningRes.ok ? await tuningRes.json() : { rows: [] };
    if (statusSlot) {
      statusSlot.textContent = '数据源：实盘只读模式（GET /api/view?view=fairplay）';
    }
    return renderSnapshot(fpJson.rows ?? [], { tuningRows: tuningJson.rows ?? [] });
  }

  async function loadMock() {
    activeMode = 'mock';
    const bundle = await createMockBundle();
    if (statusSlot) {
      statusSlot.textContent = `数据源：内置 Mock 演练包（${bundle.schema}）`;
    }
    return renderSnapshot(bundle, {
      policySnapshot: bundle.policySnapshot,
      reviewReport: bundle.reviewReport,
    });
  }

  async function loadOfflineBundleText(rawText) {
    activeMode = 'offline';
    const bundle = parseForensicsBundleJson(rawText);
    if (statusSlot) {
      statusSlot.textContent = `数据源：离线取证包（${bundle.contractLabel} · ${bundle.sourceSchemaVersion}）`;
    }
    if (!bundle.chainVerifiable) {
      const records = bundle.signals.length > 0 ? bundle.signals : bundle.evidenceChain;
      const report = {
        status: VERIFY_STATUS.PARTIAL_DB_FALLBACK,
        sourceShape: bundle.contractFamily,
        checkedCount: 0,
        brokenRecordId: null,
        expectedDigest: null,
        actualDigest: null,
        windowTruncated: false,
        parseWarnings: [],
        reason: bundle.warnings[0] || `契约 ${bundle.sourceSchemaVersion} 不含逐行 FairPlay 哈希链，未伪造全链验真`,
        records,
      };
      const healthState = computeHealthPanelState({
        records,
        tuningRows: [],
        policySnapshot: bundle.policySnapshot ?? null,
        reviewReport: bundle.reviewReport ?? null,
        sseLatencyStats: tracker.snapshot(),
        mode: activeMode,
      });
      if (badgeSlot && drawerSlot && panelSlot) {
        renderEvidenceBadge(badgeSlot, report);
        renderBrokenDrawer(drawerSlot, report);
        renderHealthPanel(panelSlot, healthState);
      }
      return { report, healthState, bundle };
    }
    const result = await renderSnapshot(bundle, {
      policySnapshot: bundle.policySnapshot ?? null,
      reviewReport: bundle.reviewReport ?? null,
    });
    return { ...result, bundle };
  }

  function setStatusMessage(message) {
    if (statusSlot) {
      statusSlot.textContent = String(message);
    }
  }

  function connectSse(url = '/api/events') {
    if (typeof globalThis.EventSource !== 'function') {
      return null;
    }
    if (eventSource) {
      eventSource.close();
    }
    eventSource = new globalThis.EventSource(url);
    eventSource.onmessage = () => {
      const arrivalAt = performance.now();
      if (activeMode === 'live') {
        loadLive().then(() => tracker.measure(arrivalAt, performance.now())).catch(() => {
          if (statusSlot) {
            statusSlot.textContent = '实盘 SSE 刷新暂不可用，等待下次推送';
          }
        });
      }
    };
    return eventSource;
  }

  function destroy() {
    if (eventSource) {
      eventSource.close();
      eventSource = null;
    }
  }

  const controller = {
    loadLive,
    loadMock,
    loadOfflineBundleText,
    renderSnapshot,
    setStatusMessage,
    connectSse,
    destroy,
    getTracker: () => tracker,
  };

  if (root && doc) {
    const header = makeEl(doc, 'header', null, 'wr-header');
    header.append(makeEl(doc, 'h2', 'FairPlay 作战大屏 · 证据链验真与策略健康度'), badgeSlot);
    root.replaceChildren(header, buildToolbar(doc, controller), statusSlot, drawerSlot, panelSlot);
  }

  return controller;
}
