// 【职责】协调作战大屏主控状态机：集成弹性只读适配器，提供 LIVE/OFFLINE/MOCK 三态切换与 401 降级引导。
// 【上下游】上游订阅 l121_live_adapter.js 与本地取证包；下游驱动 warroom_render.js 更新界面。
// 【不变量】严禁发起任何写操作；切换模式前清理旧定时器与实盘流；401 时可一键无缝转入 MOCK 或 OFFLINE。
// 【验证入口】执行 node --test admin-console/warroom/test_warroom.mjs 并通过本地代理启动浏览器联调。

import { L121LiveAdapter } from './l121_live_adapter.js';
import { createMockSnapshot, parseOfflineBundle } from './warroom_mock.js';
import {
  formatRemaining,
  renderKpis,
  renderSparkline,
  renderWorldHeatmap,
  renderRestrictedOrTable,
  renderTelemetry,
} from './warroom_render.js';

const MAX_SAMPLES = 40;
const $ = (sel) => document.querySelector(sel);

const state = {
  sourceMode: 'LIVE',
  adapter: null,
  unsubscribe: null,
  mockTimer: null,
  mockTick: 0,
  samples: [],
  latest: null,
};

function pushSample(live) {
  if (!live) {
    return;
  }
  state.samples.push({
    at: Date.now(),
    online: Number(live.online || 0),
    heapMiB: Number(live.heapMiB || 0),
  });
  if (state.samples.length > MAX_SAMPLES) {
    state.samples.shift();
  }
}

function updateSourceButtons(mode) {
  for (const btn of document.querySelectorAll('[data-source-mode]')) {
    const active = btn.getAttribute('data-source-mode') === mode;
    btn.setAttribute('aria-pressed', active ? 'true' : 'false');
    btn.classList.toggle('is-active', active);
  }
}

function renderStatusHeader(snap) {
  const pill = $('#conn-status');
  pill.textContent = snap.status + ' · ' + snap.statusDetail;
  pill.className = 'status-pill status-' + String(snap.status || 'idle').toLowerCase();

  const identity = snap.session
    ? snap.session.user + ' · ' + snap.session.role + ' · ' + snap.session.mode
    : '未识别会话';
  $('#identity-badge').textContent = identity;
  $('#mesh-badge').textContent = '通道：' + (snap.meshRole || 'STANDALONE');

  const countdown = $('#countdown-badge');
  countdown.textContent = formatRemaining(snap.remainingSec);
  countdown.classList.toggle('is-warning', Boolean(snap.expiringSoon));

  $('#updated-at').textContent = snap.updatedAt
    ? '更新于 ' + new Date(snap.updatedAt).toLocaleTimeString()
    : '等待数据';

  const expiredBanner = $('#expired-banner');
  expiredBanner.hidden = snap.status !== 'SESSION_EXPIRED';
}

function renderSnapshot(snap) {
  state.latest = snap;
  pushSample(snap.live);
  renderStatusHeader(snap);
  renderKpis($('#kpi-grid'), snap.live);
  renderSparkline($('#trend-canvas'), state.samples);
  renderWorldHeatmap(
    $('#world-heatmap'),
    $('#world-truncation-badge'),
    snap.views.world,
    snap.worldTruncated,
  );
  renderRestrictedOrTable(
    $('#fairplay-panel'),
    snap.viewStates.fairplay,
    snap.views.fairplay,
    [['owner', '对象'], ['category', '类别'], ['score', '分值'], ['verdict', '建议'], ['detail', '详情']],
    '当前无 FairPlay 告警记录',
  );
  renderRestrictedOrTable(
    $('#bans-panel'),
    snap.viewStates.bans,
    snap.views.bans,
    [['owner', '账号'], ['reason', '原因'], ['active', '生效']],
    '当前无封禁记录',
  );
  renderRestrictedOrTable(
    $('#tuning-panel'),
    snap.viewStates.tuning,
    snap.views.tuning,
    [['key', '参数键'], ['default', '当前倍率']],
    '暂无调优参数数据',
  );
  renderTelemetry($('#telemetry-panel'), snap.viewStates.telemetry, snap.views.telemetry);
}

function teardownCurrentMode() {
  if (state.unsubscribe) {
    state.unsubscribe();
    state.unsubscribe = null;
  }
  if (state.adapter) {
    state.adapter.stop();
    state.adapter = null;
  }
  if (state.mockTimer) {
    clearInterval(state.mockTimer);
    state.mockTimer = null;
  }
}

function enterLiveMode() {
  teardownCurrentMode();
  state.sourceMode = 'LIVE';
  state.samples = [];
  updateSourceButtons('LIVE');
  $('#offline-dropzone').hidden = true;
  state.adapter = new L121LiveAdapter();
  state.unsubscribe = state.adapter.subscribe((snap) => renderSnapshot(snap));
  state.adapter.start();
}

function enterMockMode() {
  teardownCurrentMode();
  state.sourceMode = 'MOCK';
  state.samples = [];
  state.mockTick = 0;
  updateSourceButtons('MOCK');
  $('#offline-dropzone').hidden = true;
  renderSnapshot(createMockSnapshot(state.mockTick));
  state.mockTimer = setInterval(() => {
    state.mockTick += 1;
    renderSnapshot(createMockSnapshot(state.mockTick));
  }, 1500);
}

function enterOfflineMode() {
  teardownCurrentMode();
  state.sourceMode = 'OFFLINE';
  state.samples = [];
  updateSourceButtons('OFFLINE');
  $('#offline-dropzone').hidden = false;
  renderStatusHeader({
    status: 'OFFLINE_READY',
    statusDetail: '请拖拽或选择本地 JSON 取证包开始只读回放',
    meshRole: 'OFFLINE',
    session: { user: 'offline-viewer', role: 'VIEWER', mode: 'offline-bundle' },
    remainingSec: null,
    expiringSoon: false,
    updatedAt: null,
  });
}

async function handleBundleFile(file) {
  if (!file) {
    return;
  }
  try {
    const text = await file.text();
    const snap = parseOfflineBundle(text, file.name);
    teardownCurrentMode();
    state.sourceMode = 'OFFLINE';
    state.samples = [];
    updateSourceButtons('OFFLINE');
    $('#offline-dropzone').hidden = false;
    $('#offline-error').textContent = '';
    renderSnapshot(snap);
  } catch (err) {
    $('#offline-error').textContent = '取证包解析失败：' + err.message;
  }
}

function bindEvents() {
  for (const btn of document.querySelectorAll('[data-source-mode]')) {
    btn.addEventListener('click', () => {
      const mode = btn.getAttribute('data-source-mode');
      if (mode === 'LIVE') {
        enterLiveMode();
      } else if (mode === 'MOCK') {
        enterMockMode();
      } else {
        enterOfflineMode();
      }
    });
  }

  $('#btn-retry-session').addEventListener('click', () => enterLiveMode());
  $('#btn-switch-mock').addEventListener('click', () => enterMockMode());
  $('#btn-switch-offline').addEventListener('click', () => enterOfflineMode());

  const fileInput = $('#bundle-file-input');
  fileInput.addEventListener('change', (evt) => {
    const file = evt.target.files && evt.target.files[0];
    handleBundleFile(file);
  });

  const dropzone = $('#offline-dropzone');
  dropzone.addEventListener('dragover', (evt) => {
    evt.preventDefault();
    dropzone.classList.add('is-dragover');
  });
  dropzone.addEventListener('dragleave', () => {
    dropzone.classList.remove('is-dragover');
  });
  dropzone.addEventListener('drop', (evt) => {
    evt.preventDefault();
    dropzone.classList.remove('is-dragover');
    const file = evt.dataTransfer && evt.dataTransfer.files && evt.dataTransfer.files[0];
    handleBundleFile(file);
  });

  window.addEventListener('pagehide', () => teardownCurrentMode());
}

function boot() {
  bindEvents();
  const params = new URLSearchParams(window.location.search);
  const initialMode = (params.get('mode') || 'LIVE').toUpperCase();
  if (initialMode === 'MOCK') {
    enterMockMode();
  } else if (initialMode === 'OFFLINE') {
    enterOfflineMode();
  } else {
    enterLiveMode();
  }
}

boot();
