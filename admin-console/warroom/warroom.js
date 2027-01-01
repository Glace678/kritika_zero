// 【职责】作战大屏统一主控入口，串联四视口、拓扑引擎、双形态 WebCrypto 验真与只读实盘适配。
// 【上下游】消费 mock_feed.js、l121_live_adapter.js 与离线取证包，驱动 topology.js 与 l121_health_panel.js。
// 【线程/不变量】零 XSS、零写请求、切入实盘必清 Mock 拓扑、抽屉异步验真防竞态、同帧采样 SSE 延迟。
// 【修改验证入口】运行 node --test admin-console/warroom/test_warroom.mjs 并通过只读代理访问 / 验收。

import {
  IncrementalList,
  RafBatcher,
  clearNode,
  createEl,
  on,
  setAttrs,
  setText,
} from './l121_dom_safe.js';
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
  classifyTheater,
  computeHealthPanelState,
  renderHealthPanel,
} from './l121_health_panel.js';
import {
  CONTRACT_VERSION,
  formatEpochTime,
  normalizeBanItem,
  parseForensicsBundleJson,
} from './l121_forensics_contract.js';
import { L121LiveAdapter } from './l121_live_adapter.js';
import { MockFeedController } from './mock_feed.js';
import { mountTopology } from './topology.js';

export const FORENSICS_BUNDLE_SCHEMA = CONTRACT_VERSION;
export { parseForensicsBundleJson };

const MOCK_BUNDLE_SAMPLES = Object.freeze([
  { id: 1, at: 1735560000100, owner: 10001, category: 'SPEED', observed: 1120, allowance: 1000, hard: false, score: 22.5, verdict: 'PASS', detectLatencyMs: 1.4 },
  { id: 2, at: 1735560001200, owner: 10002, category: 'DAMAGE', observed: 4200, allowance: 3500, hard: false, score: 38, verdict: 'OBSERVE', detectLatencyMs: 2.1 },
  { id: 3, at: 1735560002300, owner: 10003, category: 'CURRENCY', observed: 9000, allowance: 5000, hard: false, score: 64.5, verdict: 'CORRECT', detectLatencyMs: 3.6 },
  { id: 4, at: 1735560003400, owner: 10004, category: 'FLIGHT', observed: 1850, allowance: 600, hard: false, score: 88, verdict: 'QUARANTINE', detectLatencyMs: 5.2 },
  { id: 5, at: 1735560004500, owner: 10005, category: 'COOLDOWN', observed: 15000, allowance: 1000, hard: true, score: 100, verdict: 'AUTO_SUSPEND', detectLatencyMs: 9.8 },
]);

/** 构造通过完整 SHA-256 链校验的轻量演练取证包。 */
export async function createMockBundle() {
  let prev = GENESIS_HASH;
  const evidenceChain = [];
  for (const item of MOCK_BUNDLE_SAMPLES) {
    const detail = serializeAdminSupportJson([javaDouble(item.observed), javaDouble(item.allowance), Boolean(item.hard)]);
    const payload = serializeAdminSupportJson([item.at, item.owner, item.category, javaDouble(item.score), item.verdict, detail, prev]);
    const digest = await sha256Hex(payload);
    evidenceChain.push({
      id: item.id, at: item.at, owner: item.owner, category: item.category,
      score: item.score, verdict: item.verdict, detail, previous: prev, digest,
      detectLatencyMs: item.detectLatencyMs,
    });
    prev = digest;
  }
  return {
    schema: FORENSICS_BUNDLE_SCHEMA,
    schemaVersion: FORENSICS_BUNDLE_SCHEMA,
    generatedAt: '2026-12-30T12:00:00Z',
    policySnapshot: { watch: 30, correct: 60, quarantine: 85, suspend: 100, halfLifeMs: 30000 },
    reviewReport: { streams: 64, tested: 512, observed: 7, bh: 4, by: 2, reviewStreams: 2 },
    evidenceChain,
  };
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

export function renderEvidenceBadge(container, report) {
  if (!container || !container.ownerDocument || !report) {
    return;
  }
  const doc = container.ownerDocument;
  const badge = createEl('div', resolveBadgeClass(report.status), null, doc);
  badge.setAttribute('data-verify-status', report.status);
  badge.append(
    createEl('strong', 'wr-badge-status', report.status, doc),
    createEl('span', 'wr-badge-meta', `已校验 ${report.checkedCount} 条 · ${report.sourceShape}`, doc),
    createEl('div', 'wr-badge-reason', report.reason, doc),
  );
  container.replaceChildren(badge);
}

export function renderBrokenDrawer(container, report) {
  if (!container || !container.ownerDocument || !report) {
    return;
  }
  const doc = container.ownerDocument;
  if (report.status !== VERIFY_STATUS.BROKEN) {
    container.replaceChildren();
    container.hidden = true;
    return;
  }
  container.hidden = false;
  const drawer = createEl('aside', 'wr-broken-drawer', null, doc);
  drawer.setAttribute('role', 'alert');
  drawer.append(
    createEl('strong', 'wr-card-title', '证据链校验异常 · 断链定位', doc),
    createEl('span', 'wr-metric-line', `首条断链 ID: #${report.brokenRecordId ?? '未知'}`, doc),
    createEl('span', 'wr-metric-line', `期望: ${shortHash(report.expectedDigest)}`, doc),
    createEl('span', 'wr-metric-line', `实际: ${shortHash(report.actualDigest)}`, doc),
    createEl('span', 'wr-card-note', report.reason, doc),
  );
  container.replaceChildren(drawer);
}

/** 渲染只读封禁账本，严格绑定 target_type 与 target_value 字段。 */
export function renderBanLedger(container, bans) {
  if (!container) {
    return;
  }
  const doc = container.ownerDocument || document;
  clearNode(container);
  const list = Array.isArray(bans) ? bans : [];
  if (list.length === 0) {
    container.appendChild(createEl('div', 'metric-note', '暂无封禁账本记录或无读取权限', doc));
    return;
  }
  for (const raw of list.slice(0, 16)) {
    const ban = normalizeBanItem(raw);
    if (!ban) {
      continue;
    }
    const row = createEl('div', 'ban-row', null, doc);
    row.appendChild(createEl('span', 'mono', `${ban.target_type}:${ban.target_value || '-'}`, doc));
    row.appendChild(createEl('span', '', ban.reason, doc));
    row.appendChild(createEl('span', ban.active ? 'badge badge-live' : 'badge', ban.active ? '生效中' : '已解除', doc));
    container.appendChild(row);
  }
}

/** 创建无 DOM 依赖也可运行的控制器（供单测与嵌入式调用）。 */
export function createWarroomController(root, options = {}) {
  const fetchFn = options.fetchFn ?? globalThis.fetch?.bind(globalThis);
  const tracker = new SseRenderLatencyTracker(256);
  let activeMode = 'live';

  async function renderSnapshot(evidenceInput, extra = {}) {
    const startAt = extra.arrivalAt ?? performance.now();
    const report = await verifyEvidenceChain(evidenceInput, {
      suspendThreshold: extra.policySnapshot?.suspend,
    });
    if (extra.measureSse) {
      tracker.measure(startAt, performance.now());
    }
    const healthState = computeHealthPanelState({
      records: report.records,
      tuningRows: extra.tuningRows ?? [],
      policySnapshot: extra.policySnapshot ?? null,
      reviewReport: extra.reviewReport ?? null,
      sseLatencyStats: tracker.snapshot(),
      mode: activeMode,
    });
    if (root && root.ownerDocument) {
      renderHealthPanel(root, healthState);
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
    return renderSnapshot(fpJson.rows ?? [], { tuningRows: tuningJson.rows ?? [] });
  }

  async function loadMock() {
    activeMode = 'mock';
    const bundle = await createMockBundle();
    return renderSnapshot(bundle, {
      policySnapshot: bundle.policySnapshot,
      reviewReport: bundle.reviewReport,
    });
  }

  async function loadOfflineBundleText(rawText) {
    activeMode = 'offline';
    const bundle = parseForensicsBundleJson(rawText);
    return renderSnapshot(bundle, {
      policySnapshot: bundle.policySnapshot ?? null,
      reviewReport: bundle.reviewReport ?? null,
    });
  }

  return { loadLive, loadMock, loadOfflineBundleText, renderSnapshot, getTracker: () => tracker };
}

function formatBytesPerSec(val) {
  const num = Number(val || 0);
  if (num >= 1048576) {
    return `${(num / 1048576).toFixed(1)} MB/s`;
  }
  if (num >= 1024) {
    return `${(num / 1024).toFixed(1)} KB/s`;
  }
  return `${num} B/s`;
}

function formatCountdown(sec) {
  if (sec === null || sec === undefined) {
    return '会话剩余 --:--';
  }
  const mins = Math.floor(sec / 60);
  const rem = sec % 60;
  return `会话剩余 ${mins}:${rem < 10 ? '0' + rem : rem}`;
}

function riskLevelForCount(count, highRiskCount) {
  if (highRiskCount >= 3 || count >= 30) {
    return 'suspend';
  }
  if (highRiskCount >= 2 || count >= 22) {
    return 'quarantine';
  }
  if (highRiskCount >= 1 || count >= 15) {
    return 'correct';
  }
  return count >= 8 ? 'observe' : 'pass';
}

function drawSparkline(canvas, samples) {
  if (!canvas || typeof canvas.getContext !== 'function') {
    return;
  }
  const dpr = Math.min(window.devicePixelRatio || 1, 2);
  const rect = canvas.getBoundingClientRect();
  const cssW = Math.max(120, Math.round(rect.width || 520));
  const cssH = Math.max(40, Math.round(rect.height || 58));
  const targetW = Math.round(cssW * dpr);
  const targetH = Math.round(cssH * dpr);
  if (canvas.width !== targetW || canvas.height !== targetH) {
    canvas.width = targetW;
    canvas.height = targetH;
  }
  const ctx = canvas.getContext('2d');
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  ctx.clearRect(0, 0, cssW, cssH);
  ctx.strokeStyle = '#1f3240';
  ctx.lineWidth = 1;
  ctx.beginPath();
  ctx.moveTo(0, cssH * 0.5);
  ctx.lineTo(cssW, cssH * 0.5);
  ctx.stroke();
  if (!samples || samples.length < 2) {
    return;
  }
  for (const [key, color] of [['online', '#34d399'], ['heapMiB', '#60a5fa']]) {
    const vals = samples.map((s) => Number(s[key] || 0));
    const max = Math.max(1, ...vals) * 1.15;
    ctx.strokeStyle = color;
    ctx.lineWidth = 2;
    ctx.beginPath();
    samples.forEach((s, idx) => {
      const x = (idx / (samples.length - 1)) * (cssW - 12) + 6;
      const y = cssH - 8 - ((Number(s[key] || 0) / max) * (cssH - 16));
      if (idx === 0) {
        ctx.moveTo(x, y);
      } else {
        ctx.lineTo(x, y);
      }
    });
    ctx.stroke();
  }
}

function bootstrapWarroom() {
  const $ = (id) => document.getElementById(id);
  const tracker = new SseRenderLatencyTracker(256);
  let drawerRequestSeq = 0;

  const state = {
    mode: 'mock',
    live: null,
    sparklineSamples: [],
    world: [],
    worldCapped: false,
    fairplay: [],
    fairplayDenied: false,
    evidenceReport: null,
    bans: [],
    tuningRows: [],
    policySnapshot: null,
    reviewReport: null,
    meshRole: 'STANDALONE',
    remainingSec: null,
    filterFamily: 'ALL',
    filterGrade: 'ALL',
    linkedOwner: null,
    selectedAlertId: null,
    drawerOpen: false,
    status: { level: 'info', message: '离线模拟演示模式运行中（2,000 节点 / 5,000 边确定性拓扑）' },
  };

  function renderStatusBar() {
    const banner = $('status-banner');
    banner.className = state.status.level === 'warn'
      ? 'status-banner is-warn'
      : state.status.level === 'error'
        ? 'status-banner is-error'
        : 'status-banner';
    setText($('status-text'), state.status.message);
    setText($('status-clock'), `刷新 ${formatEpochTime(Date.now())}`);
    const isLive = state.mode === 'live-readonly';
    $('mode-badge').className = isLive ? 'badge badge-live' : 'badge badge-mock';
    setText($('mode-badge'), isLive ? 'LIVE-READONLY 实盘只读' : state.mode === 'offline' ? 'OFFLINE 离线取证' : 'MOCK 离线演示');
    setText($('btn-toggle-mode'), isLive ? '切回模拟模式' : '切换实盘只读');
    $('mock-controls').hidden = isLive;
    setText($('mesh-role-badge'), state.meshRole);
    $('session-countdown').hidden = !isLive || state.remainingSec === null;
    if (state.remainingSec !== null) {
      setText($('session-countdown'), formatCountdown(state.remainingSec));
    }
    if (state.evidenceReport) {
      renderEvidenceBadge($('evidence-badge-slot'), state.evidenceReport);
      renderBrokenDrawer($('broken-drawer-slot'), state.evidenceReport);
    }
  }

  function renderViewport1() {
    const live = state.live || {};
    setText($('kpi-online'), live.online !== undefined ? String(live.online) : 'N/A');
    setText($('kpi-conn'), `连接 ${live.connections !== undefined ? live.connections : 'N/A'}`);
    setText($('kpi-throughput'), `${live.framesPerSec || 0} fps`);
    setText($('kpi-net'), `RX ${formatBytesPerSec(live.rxPerSec)} / TX ${formatBytesPerSec(live.txPerSec)}`);
    setText($('kpi-mem'), `${live.heapMiB || 0} MiB`);
    setText($('kpi-rss'), `RSS ${live.rssMiB !== undefined ? live.rssMiB : 'N/A'} MiB`);
    setText($('kpi-queue'), String(live.queue || 0));
    setText($('kpi-commits'), `提交 ${live.commits || 0} · 错 ${live.errors || 0}`);
    $('world-cap-badge').hidden = !state.worldCapped;
    drawSparkline($('kpi-sparkline'), state.sparklineSamples);

    const grouped = new Map();
    for (const row of state.world) {
      const stage = String(row.stage || '未知场景');
      const cur = grouped.get(stage) || { stage, count: 0, frames: 0 };
      cur.count += 1;
      cur.frames += Number(row.frames || 0);
      grouped.set(stage, cur);
    }
    const highRisk = state.fairplay.filter((a) => a.verdict === 'QUARANTINE' || a.verdict === 'AUTO_SUSPEND').length;
    const heatRoot = $('heatmap-grid');
    clearNode(heatRoot);
    const stages = Array.from(grouped.values()).sort((a, b) => b.count - a.count);
    if (stages.length === 0) {
      heatRoot.appendChild(createEl('div', 'metric-note', '暂无在线场景分布数据'));
      return;
    }
    const maxCount = Math.max(1, stages[0].count);
    for (const item of stages) {
      const cell = createEl('div', 'heat-cell');
      setAttrs(cell, { 'data-level': riskLevelForCount(item.count, highRisk) });
      const head = createEl('div', 'heat-head');
      head.append(createEl('span', 'heat-name', item.stage), createEl('span', 'heat-score', `${item.count} 人`));
      const track = createEl('div', 'heat-bar-track');
      const fill = createEl('div', 'heat-bar-fill');
      fill.style.width = `${Math.round((item.count / maxCount) * 100)}%`;
      track.appendChild(fill);
      cell.append(head, track, createEl('div', 'kpi-sub', `累计帧 ${item.frames}`));
      heatRoot.appendChild(cell);
    }
  }

  async function openEvidenceDrawer(id) {
    const entry = state.fairplay.find((item) => String(item.id) === String(id));
    if (!entry) {
      return;
    }
    const seq = ++drawerRequestSeq;
    state.selectedAlertId = entry.id;
    state.drawerOpen = true;
    $('drawer-backdrop').className = 'drawer-backdrop is-open';
    batcher.request();

    const kv = $('drawer-kv');
    clearNode(kv);
    const fields = [
      ['证据编号', `#${entry.id}`],
      ['发生时间', formatEpochTime(entry.at)],
      ['归属账号', String(entry.owner)],
      ['检测类别', `${entry.category} (${classifyTheater(entry.category)})`],
      ['观测 / 阈值', `${entry.observed ?? 'N/A'} / ${entry.allowance ?? 'N/A'}`],
      ['风险分值', `${Number(entry.score || 0).toFixed(2)} (${entry.verdict})`],
      ['数据形态', entry.sourceShape || 'UNKNOWN'],
    ];
    for (const [k, v] of fields) {
      kv.append(createEl('div', 'kv-key', k), createEl('div', 'kv-val', v));
    }
    setText($('drawer-prev-hash'), entry.previous || '缺失（SQLite 回退视图未返回 previous，诚实降级）');
    setText($('drawer-curr-hash'), entry.digest || 'N/A');
    setText($('drawer-verify-status'), '正在执行浏览器端 WebCrypto SHA-256 连续性校验…');

    const report = await verifyEvidenceChain(state.fairplay, {
      suspendThreshold: state.policySnapshot?.suspend,
    });
    if (!state.drawerOpen || seq !== drawerRequestSeq) {
      return;
    }
    setText($('drawer-verify-status'), `[${report.status}] verified=${report.verified} · ${report.reason}`);
  }

  let alertList = null;
  alertList = new IncrementalList($('alert-list'), {
    maxItems: 200,
    getKey: (item) => String(item.id),
    createRow: () => {
      const btn = createEl('button', 'alert-row');
      setAttrs(btn, { type: 'button' });
      btn.append(
        createEl('span', 'mono'),
        createEl('span', 'sev-pill'),
        createEl('span', 'mono'),
        createEl('span', 'mono'),
        createEl('span', 'mono'),
      );
      on(btn, 'click', () => {
        openEvidenceDrawer(btn.getAttribute('data-alert-id')).catch((err) => {
          setStatus({ level: 'error', message: `证据抽屉验真失败：${err.message}` });
        });
      });
      return btn;
    },
    updateRow: (node, item) => {
      setAttrs(node, { 'data-alert-id': String(item.id) });
      const selected = String(item.id) === String(state.selectedAlertId);
      const linked = state.linkedOwner && String(item.owner) === String(state.linkedOwner);
      node.className = 'alert-row' + (selected ? ' is-selected' : '') + (linked ? ' is-linked' : '');
      const cells = node.childNodes;
      setText(cells[0], formatEpochTime(item.at));
      cells[1].className = `sev-pill sev-${item.verdict}`;
      setText(cells[1], item.verdict);
      setText(cells[2], `${item.category} · 账号 ${item.owner}`);
      setText(cells[3], `分 ${Number(item.score || 0).toFixed(1)}`);
      setText(cells[4], item.sourceShape === 'SQLITE_FALLBACK' ? 'DB回退' : '链式环');
    },
  });

  function renderViewport2() {
    const filtered = state.fairplay.filter((item) => {
      if (state.filterFamily !== 'ALL' && classifyTheater(item.category) !== state.filterFamily) {
        return false;
      }
      if (state.filterGrade !== 'ALL' && item.verdict !== state.filterGrade) {
        return false;
      }
      if (state.linkedOwner && String(item.owner) !== String(state.linkedOwner)) {
        return false;
      }
      return true;
    }).slice().reverse();
    setText($('alert-count-badge'), `${filtered.length} / 上限 200`);
    const linkBadge = $('linked-owner-badge');
    linkBadge.hidden = !state.linkedOwner;
    if (state.linkedOwner) {
      setText(linkBadge, `拓扑联动: ${state.linkedOwner} (点击清除)`);
    }
    if (state.fairplayDenied) {
      alertList.clear();
      setText($('alert-empty-note'), '当前身份（VIEWER）无权读取 view=fairplay，已保持降级只读状态。');
      $('alert-empty-note').hidden = false;
      return;
    }
    $('alert-empty-note').hidden = filtered.length > 0;
    if (filtered.length === 0) {
      setText($('alert-empty-note'), '当前筛选条件下暂无告警记录。');
    }
    alertList.sync(filtered);
  }

  function renderViewport4() {
    const healthState = computeHealthPanelState({
      records: state.fairplay,
      tuningRows: state.tuningRows,
      policySnapshot: state.policySnapshot,
      reviewReport: state.reviewReport,
      sseLatencyStats: tracker.snapshot(),
      mode: state.mode,
    });
    renderHealthPanel($('health-panel-slot'), healthState);
    renderBanLedger($('ban-list'), state.bans);
  }

  const batcher = new RafBatcher(() => {
    renderStatusBar();
    renderViewport1();
    renderViewport2();
    renderViewport4();
  });

  function setStatus(nextStatus) {
    state.status = nextStatus;
    batcher.request();
  }

  const topo = mountTopology($('topo-canvas'), null, {
    onSelect: (details) => {
      state.linkedOwner = details ? details.accountId : null;
      batcher.request();
    },
    onMetrics: (m) => {
      const text = m.totalNodes === 0
        ? '实盘模式暂无黑金拓扑边（可导入离线取证包查看）'
        : `${m.fps} FPS (${m.avgFrameMs}ms) · 节点 ${m.visibleNodes}/${m.totalNodes} · 边 ${m.visibleEdges}/${m.totalEdges} · 星${m.starHubs}/环${m.cycleEdges}/拍${m.auctionEdges}${m.sleeping ? ' · 休眠' : ''}`;
      setText($('topo-status'), text);
    },
  });

  function pushSparklineSample(live) {
    if (!live) {
      return;
    }
    state.sparklineSamples.push({ online: Number(live.online || 0), heapMiB: Number(live.heapMiB || 0) });
    if (state.sparklineSamples.length > 40) {
      state.sparklineSamples.shift();
    }
  }

  async function applyBundleSnapshot(bundle, reloadTopology) {
    const report = await verifyEvidenceChain(bundle, {
      suspendThreshold: bundle.policySnapshot?.suspend,
    });
    state.evidenceReport = report;
    state.fairplay = report.records;
    state.fairplayDenied = false;
    state.policySnapshot = bundle.policySnapshot || null;
    state.reviewReport = bundle.reviewReport || null;
    state.bans = Array.isArray(bundle.bans) ? bundle.bans : [];
    state.world = Array.isArray(bundle.world) ? bundle.world : state.world;
    state.worldCapped = Boolean(bundle.worldCapped);
    if (bundle.live) {
      state.live = bundle.live;
      pushSparklineSample(bundle.live);
    }
    if (reloadTopology) {
      topo.setBundle(bundle);
    }
    batcher.request();
  }

  const mockFeed = new MockFeedController({
    onUpdate: (snap, reloadTopo) => {
      if (state.mode !== 'mock') {
        return;
      }
      applyBundleSnapshot(snap, reloadTopo).catch((err) => {
        setStatus({ level: 'error', message: `模拟快照验真异常：${err.message}` });
      });
    },
  });

  const liveAdapter = new L121LiveAdapter();
  liveAdapter.subscribe((snap) => {
    if (state.mode !== 'live-readonly') {
      return;
    }
    const arrivalAt = snap.lastFrameArrivalAt;
    state.meshRole = snap.meshRole || 'STANDALONE';
    state.remainingSec = snap.remainingSec;
    state.live = snap.live;
    if (snap.live) {
      pushSparklineSample(snap.live);
    }
    state.world = Array.isArray(snap.views.world) ? snap.views.world : [];
    state.worldCapped = Boolean(snap.worldTruncated);
    state.tuningRows = Array.isArray(snap.views.tuning) ? snap.views.tuning : [];
    state.bans = Array.isArray(snap.views.bans) ? snap.views.bans : [];
    state.fairplayDenied = snap.viewStates.fairplay?.status === 'FORBIDDEN';
    if (snap.evidenceReport) {
      state.evidenceReport = snap.evidenceReport;
      state.fairplay = snap.evidenceReport.records;
    } else if (Array.isArray(snap.views.fairplay)) {
      state.fairplay = snap.views.fairplay;
    }
    const level = snap.status === 'SESSION_EXPIRED' || snap.status === 'OFFLINE_ERROR'
      ? 'error'
      : snap.status === 'POLLING_FALLBACK' || snap.status === 'RECONNECTING'
        ? 'warn'
        : 'info';
    state.status = { level, message: `[${snap.status}] ${snap.statusDetail}` };
    if (arrivalAt !== null) {
      tracker.measure(arrivalAt, performance.now());
    }
    batcher.request();
  });

  async function switchMode(nextMode) {
    mockFeed.stop();
    liveAdapter.stop();
    state.mode = nextMode;
    state.linkedOwner = null;
    state.fairplayDenied = false;
    state.sparklineSamples = [];
    if (nextMode === 'mock') {
      state.meshRole = 'STANDALONE';
      state.remainingSec = null;
      setStatus({ level: 'info', message: '离线模拟演示模式运行中（2,000 节点 / 5,000 边确定性拓扑）' });
      await mockFeed.start();
    } else {
      topo.clear();
      state.fairplay = [];
      state.evidenceReport = null;
      state.bans = [];
      state.policySnapshot = null;
      state.reviewReport = null;
      setStatus({ level: 'info', message: '已切换至实盘只读模式，清空残留 Mock 拓扑，正在探测同源会话…' });
      await liveAdapter.start();
    }
  }

  on($('btn-toggle-mode'), 'click', () => {
    const next = state.mode === 'live-readonly' ? 'mock' : 'live-readonly';
    switchMode(next).catch((err) => {
      setStatus({ level: 'error', message: `模式切换失败：${err.message}` });
    });
  });
  on($('btn-mock-pause'), 'click', () => {
    const next = !mockFeed.paused;
    mockFeed.setPaused(next);
    setText($('btn-mock-pause'), next ? '继续回放' : '暂停回放');
  });
  on($('select-mock-speed'), 'change', (ev) => mockFeed.setSpeed(Number(ev.target.value)));
  on($('btn-mock-reset'), 'click', () => {
    mockFeed.reset().then(() => mockFeed.start()).catch((err) => {
      setStatus({ level: 'error', message: `重置种子失败：${err.message}` });
    });
  });
  on($('btn-import-json'), 'click', () => $('file-import-json').click());
  on($('file-import-json'), 'change', async (ev) => {
    const input = ev.target;
    const file = input.files && input.files[0];
    if (!file) {
      return;
    }
    try {
      const bundle = parseForensicsBundleJson(await file.text());
      liveAdapter.stop();
      mockFeed.stop();
      state.mode = 'offline';
      state.meshRole = 'OFFLINE';
      state.remainingSec = null;
      await applyBundleSnapshot(bundle, true);
      setStatus({ level: 'info', message: `已加载离线取证包：${file.name}（${bundle.evidenceChain.length} 条证据 · ${bundle.fundTopologyEdges.length} 条资金边）` });
    } catch (err) {
      setStatus({ level: 'error', message: `离线取证包解析失败：${err.message}` });
    } finally {
      input.value = '';
    }
  });
  on($('filter-family'), 'change', (ev) => {
    state.filterFamily = ev.target.value;
    batcher.request();
  });
  on($('filter-grade'), 'change', (ev) => {
    state.filterGrade = ev.target.value;
    batcher.request();
  });
  on($('linked-owner-badge'), 'click', () => {
    state.linkedOwner = null;
    topo.resetView();
    batcher.request();
  });
  on($('topo-search'), 'input', (ev) => {
    topo.setFilter({ accountId: ev.target.value.trim(), hops: Number($('topo-hops').value) });
  });
  on($('topo-hops'), 'change', (ev) => {
    topo.setFilter({ accountId: $('topo-search').value.trim(), hops: Number(ev.target.value) });
  });
  on($('topo-taint'), 'input', (ev) => {
    const v = Number(ev.target.value);
    setText($('topo-taint-val'), v.toFixed(2));
    topo.setFilter({ taintThreshold: v });
  });
  on($('btn-topo-reset'), 'click', () => {
    $('topo-search').value = '';
    $('topo-taint').value = '0';
    setText($('topo-taint-val'), '0.00');
    state.linkedOwner = null;
    topo.setFilter({ accountId: '', taintThreshold: 0, onlyPatterns: false });
    topo.resetView();
    batcher.request();
  });
  for (const [id, key] of [['legend-star', 'star'], ['legend-cycle', 'cycle'], ['legend-auction', 'auction']]) {
    on($(id), 'change', (ev) => topo.setHighlights({ [key]: ev.target.checked }));
  }
  on($('btn-close-drawer'), 'click', () => {
    state.drawerOpen = false;
    $('drawer-backdrop').className = 'drawer-backdrop';
  });
  on($('drawer-backdrop'), 'click', (ev) => {
    if (ev.target === $('drawer-backdrop')) {
      state.drawerOpen = false;
      $('drawer-backdrop').className = 'drawer-backdrop';
    }
  });

  switchMode('mock').catch((err) => {
    setStatus({ level: 'error', message: `作战大屏启动失败：${err.message}` });
  });
}

if (typeof document !== 'undefined' && document.getElementById('warroom-app')) {
  bootstrapWarroom();
}
