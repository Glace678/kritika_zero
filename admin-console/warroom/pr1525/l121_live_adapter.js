// 【职责】实现只读实盘大屏弹性适配器：角色能力矩阵、跨标签单 SSE 复用、300 帧无感重连与 429/401 降级。
// 【上下游】上游接入只读控制面或本地代理 /api/session|/api/view|/api/events；下游向 warroom.js 推送状态快照。
// 【不变量】全程仅允许 GET 只读请求；断线重连不清空既有视图缓存；401 立即停机并清理全部定时器。
// 【验证入口】执行 node --test admin-console/warroom/test_warroom.mjs 验证状态机与双标签频道复用。

import { L121SseMesh, CHANNEL_NAME } from './l121_sse_mesh.js';
import { normalizeViewRows } from './warroom_contract.js';

export { CHANNEL_NAME };
export const WORLD_SAMPLE_LIMIT = 200;

export const SECTION_KEYS = Object.freeze([
  'header', 'live', 'world', 'fairplay', 'bans', 'tuning', 'telemetry',
]);
const SECTION_KEY_SET = new Set(SECTION_KEYS);
const POLL_ROTATION_VIEWS = Object.freeze(['world', 'fairplay', 'bans', 'telemetry', 'tuning']);

export const VIEWER_ALLOWED_VIEWS = Object.freeze([
  'live', 'world', 'tuning', 'patches', 'zenith',
]);

export const OPERATOR_ALLOWED_VIEWS = Object.freeze([
  'live', 'world', 'tuning', 'patches', 'zenith',
  'fairplay', 'bans', 'telemetry', 'audit',
]);

const DEFAULT_OPTS = Object.freeze({
  heartbeatMs: 2000,
  leaseTimeoutMs: 6000,
  electionDelayMs: 120,
  reconnectMinMs: 500,
  reconnectMaxMs: 1500,
  pollBaseMs: 3000,
  pollMaxMs: 15000,
  sseRecoveryMs: 60000,
  expiringSoonSec: 120,
  countdownMs: 1000,
  worldRefreshMs: 15000,
  telemetryRefreshMs: 15000,
  tuningRefreshMs: 60000,
});

function createInitialSectionRevisions() {
  return {
    header: 0,
    live: 0,
    world: 0,
    fairplay: 0,
    bans: 0,
    tuning: 0,
    telemetry: 0,
  };
}

export function buildCapabilityMatrix(role) {
  const isViewer = role === 'VIEWER';
  const allowed = isViewer ? VIEWER_ALLOWED_VIEWS : OPERATOR_ALLOWED_VIEWS;
  const viewStates = {};
  for (const name of OPERATOR_ALLOWED_VIEWS) {
    viewStates[name] = allowed.includes(name)
      ? { status: 'ALLOWED', reason: null }
      : { status: 'FORBIDDEN', reason: '当前角色 VIEWER 受后端 ConsoleData 权限策略限制，禁止访问该视图' };
  }
  return {
    role: role || 'VIEWER',
    allowedViews: new Set(allowed),
    hasSignalRevision: !isViewer,
    viewStates,
  };
}

export function computeWorldTruncated(worldRows, liveData) {
  const count = Array.isArray(worldRows) ? worldRows.length : 0;
  const online = liveData && typeof liveData.online === 'number' ? liveData.online : 0;
  return count >= WORLD_SAMPLE_LIMIT || (online > 0 && online > count);
}

function validateReadonlyPath(path, allowEventsProbe = false) {
  if (typeof path !== 'string') {
    throw new Error('readonlyGet requires a string path');
  }
  if (path === '/api/session' || path.startsWith('/api/view?')) {
    return path;
  }
  if (allowEventsProbe && path === '/api/events') {
    return path;
  }
  throw new Error('Blocked non-allowlisted readonly path: ' + path);
}

function randomJitter(minMs, maxMs, rng) {
  return minMs + Math.floor(rng() * (Math.max(0, maxMs - minMs) + 1));
}

export class L121LiveAdapter {
  constructor(options = {}) {
    this.opts = { ...DEFAULT_OPTS, ...options };
    this.fetchImpl = options.fetch || globalThis.fetch.bind(globalThis);
    this.EventSourceImpl = options.EventSource || globalThis.EventSource;
    this.BroadcastChannelImpl = options.BroadcastChannel !== undefined
      ? options.BroadcastChannel
      : globalThis.BroadcastChannel;
    this.now = options.now || (() => Date.now());
    this.rng = options.random || Math.random;
    this.tabId = options.tabId || ('tab-' + Math.floor(this.rng() * 1e9).toString(36));
    this.listeners = new Set();
    this._resetRuntime();
  }

  _resetRuntime() {
    this.running = false;
    this.mesh = null;
    this.eventSource = null;
    this.timers = new Set();
    this.pollTimer = null;
    this.recoveryTimer = null;
    this.countdownTimer = null;
    this.reconnectTimer = null;
    this.worldRefreshTimer = null;
    this.telemetryRefreshTimer = null;
    this.tuningRefreshTimer = null;
    this.periodicQueue = Promise.resolve();
    this.pollDelayMs = this.opts.pollBaseMs;
    this.pollInFlight = false;
    this.pollViewCursor = 0;
    this.frameCount = 0;
    this.lastSignalRevision = null;
    const baseCaps = buildCapabilityMatrix('VIEWER');
    this.state = {
      status: 'IDLE',
      statusDetail: '未连接',
      meshRole: 'STANDALONE',
      session: null,
      capabilities: baseCaps,
      live: null,
      views: {},
      viewStates: { ...baseCaps.viewStates },
      sectionRevisions: createInitialSectionRevisions(),
      changedSections: [],
      worldTruncated: false,
      frameCount: 0,
      lastSignalRevision: null,
      remainingSec: null,
      expiringSoon: false,
      pollDelayMs: this.opts.pollBaseMs,
      updatedAt: null,
    };
  }

  subscribe(listener) {
    this.listeners.add(listener);
    listener(this.getSnapshot());
    return () => this.listeners.delete(listener);
  }

  getSnapshot() {
    return {
      ...this.state,
      views: { ...this.state.views },
      viewStates: { ...this.state.viewStates },
      sectionRevisions: { ...this.state.sectionRevisions },
      changedSections: [...this.state.changedSections],
    };
  }

  _emit(sections = ['header']) {
    const list = [];
    const seen = new Set();
    for (const sec of sections) {
      if (SECTION_KEY_SET.has(sec) && !seen.has(sec)) {
        seen.add(sec);
        list.push(sec);
        this.state.sectionRevisions[sec] += 1;
      }
    }
    this.state.changedSections = list;
    const snap = this.getSnapshot();
    for (const fn of this.listeners) {
      fn(snap);
    }
  }

  async readonlyGet(path, opts = {}) {
    if (opts && Object.prototype.hasOwnProperty.call(opts, 'method')) {
      throw new Error('readonlyGet forbids overriding HTTP method');
    }
    const safePath = validateReadonlyPath(path, Boolean(opts.allowEventsProbe));
    const init = { method: 'GET', cache: 'no-store', credentials: 'same-origin' };
    if (opts.signal) {
      init.signal = opts.signal;
    }
    return this.fetchImpl(safePath, init);
  }

  async start() {
    this.stop();
    this.running = true;
    this._setStatus('CONNECTING', '正在探测只读会话...');
    const sessionOk = await this._probeSession();
    if (!sessionOk || !this.running) {
      return this.getSnapshot();
    }
    this._startCountdown();
    await this.refreshAllowedViews();
    if (!this.running || this.state.status === 'SESSION_EXPIRED') {
      return this.getSnapshot();
    }
    await this._startMesh();
    return this.getSnapshot();
  }

  stop() {
    this.running = false;
    this._closeEventSource();
    this._clearAllTimers();
    if (this.mesh) {
      this.mesh.stop();
      this.mesh = null;
    }
  }

  async _probeSession() {
    let res;
    try {
      res = await this.readonlyGet('/api/session');
    } catch (err) {
      this._setStatus('OFFLINE_ERROR', '会话探测失败：' + err.message);
      return false;
    }
    if (res.status === 401) {
      this._handleSessionExpired();
      return false;
    }
    if (res.status === 429) {
      this._enterPollingFallback('会话探测触发 429 限流，已切换只读轮询');
      return false;
    }
    if (!res.ok) {
      this._setStatus('OFFLINE_ERROR', '会话探测异常 HTTP ' + res.status);
      return false;
    }
    const info = await res.json();
    const caps = buildCapabilityMatrix(info.role);
    this.state.session = {
      user: info.user,
      role: info.role,
      expires: info.expires,
      mode: info.mode || 'read-only',
    };
    this.state.capabilities = caps;
    this.state.viewStates = { ...caps.viewStates };
    this._syncCountdownState();
    this._emit(SECTION_KEYS);
    return true;
  }

  async fetchView(viewKey, query = '') {
    if (!this.running || this.state.status === 'SESSION_EXPIRED') {
      return null;
    }
    const current = this.state.viewStates[viewKey];
    if (current && current.status === 'FORBIDDEN') {
      return null;
    }
    if (!this.state.capabilities.allowedViews.has(viewKey)) {
      this._markViewForbidden(viewKey, '角色能力矩阵未授权该视图');
      return null;
    }
    return this._executeViewFetch(viewKey, '/api/view?view=' + encodeURIComponent(viewKey) + query);
  }

  async _executeViewFetch(viewKey, path) {
    let res;
    try {
      res = await this.readonlyGet(path);
    } catch (err) {
      this.state.viewStates[viewKey] = { status: 'ERROR', reason: err.message };
      this._emit([viewKey]);
      return null;
    }
    if (res.status === 401) {
      this._handleSessionExpired();
      return null;
    }
    if (res.status === 403) {
      this._markViewForbidden(viewKey, '服务端返回 403：当前身份无权访问该视图');
      return null;
    }
    if (res.status === 429) {
      return { rateLimited: true };
    }
    if (!res.ok) {
      this.state.viewStates[viewKey] = { status: 'ERROR', reason: 'HTTP ' + res.status };
      this._emit([viewKey]);
      return null;
    }
    const payload = await res.json();
    this._applyViewPayload(viewKey, payload);
    return payload;
  }

  _applyViewPayload(viewKey, payload) {
    const rawRows = Array.isArray(payload.rows) ? payload.rows : [];
    const rows = normalizeViewRows(viewKey, rawRows);
    this.state.views[viewKey] = rows;
    this.state.viewStates[viewKey] = { status: 'READY', reason: null };
    this.state.updatedAt = payload.at ? payload.at * 1000 : this.now();
    const changed = ['header', viewKey];
    if (viewKey === 'live' && rows[0]) {
      this.state.live = rows[0];
    }
    if (viewKey === 'world' || viewKey === 'live') {
      const prevTruncated = this.state.worldTruncated;
      this.state.worldTruncated = computeWorldTruncated(this.state.views.world, this.state.live);
      if (this.state.worldTruncated !== prevTruncated && !changed.includes('world')) {
        changed.push('world');
      }
    }
    this._emit(changed);
  }

  _markViewForbidden(viewKey, reason) {
    this.state.viewStates[viewKey] = { status: 'FORBIDDEN', reason };
    this._emit([viewKey]);
  }

  async refreshAllowedViews() {
    const targets = ['live', 'world', 'tuning'];
    if (this.state.capabilities.hasSignalRevision) {
      targets.push('fairplay', 'bans', 'telemetry');
    }
    for (const key of targets) {
      if (!this.running || this.state.status === 'SESSION_EXPIRED') {
        return;
      }
      await this.fetchView(key);
    }
  }

  async _startMesh() {
    this.mesh = new L121SseMesh({
      tabId: this.tabId,
      BroadcastChannelImpl: this.BroadcastChannelImpl,
      now: this.now,
      heartbeatMs: this.opts.heartbeatMs,
      leaseTimeoutMs: this.opts.leaseTimeoutMs,
      electionDelayMs: this.opts.electionDelayMs,
      getStatus: () => this.state.status,
      onBecomeLeader: (role) => {
        this.state.meshRole = role;
        this._openEventSource();
      },
      onBecomeFollower: () => {
        this.state.meshRole = 'FOLLOWER';
        this._stopPeriodicRefreshes();
        this._closeEventSource();
        this._setStatus('FOLLOWER_SYNC', '已复用主标签页 SSE 通道');
      },
      onStepDown: () => {
        this._stopPeriodicRefreshes();
        this._closeEventSource();
      },
      onFrame: (payload, frameCount) => this._applyLiveFrame(payload, frameCount, false),
      onStatus: (status, detail) => {
        if (status === 'SESSION_EXPIRED') {
          this._handleSessionExpired();
        } else {
          this._setStatus(status, detail || '跟随主标签页状态');
        }
      },
    });
    await this.mesh.start();
  }

  _openEventSource() {
    if (!this.running || this.state.status === 'SESSION_EXPIRED') {
      return;
    }
    this._closeEventSource();
    this._stopPolling();
    this._startPeriodicRefreshes();
    this.frameCount = 0;
    this.state.frameCount = 0;
    const es = new this.EventSourceImpl('/api/events');
    this.eventSource = es;
    es.onmessage = (evt) => this._onSseMessage(evt);
    es.onerror = (evt) => {
      this._onSseError(evt).catch((err) => {
        this._setStatus('RECONNECTING', '重连处理异常：' + err.message);
      });
    };
  }

  _onSseMessage(evt) {
    if (!this.running || this.state.status === 'SESSION_EXPIRED') {
      return;
    }
    let payload;
    try {
      payload = JSON.parse(evt.data);
    } catch (err) {
      this._setStatus('LIVE_SSE', '忽略格式异常 SSE 帧：' + err.message);
      return;
    }
    this.frameCount += 1;
    this._applyLiveFrame(payload, this.frameCount, true);
  }

  _applyLiveFrame(payload, frameCount, shouldBroadcast) {
    const prevTruncated = this.state.worldTruncated;
    this.state.live = payload;
    this.state.frameCount = frameCount;
    this.state.updatedAt = this.now();
    this.state.worldTruncated = computeWorldTruncated(this.state.views.world, payload);
    const isFollower = this.state.meshRole === 'FOLLOWER';
    this.state.status = isFollower ? 'FOLLOWER_SYNC' : 'LIVE_SSE';
    this.state.statusDetail = isFollower
      ? '跟随主标签页实时同步'
      : '实时 SSE 推送中（第 ' + frameCount + ' 帧）';
    const changed = ['header', 'live'];
    if (this.state.worldTruncated !== prevTruncated) {
      changed.push('world');
    }
    this._emit(changed);
    if (shouldBroadcast && this.mesh) {
      this.mesh.broadcastFrame(payload, frameCount);
    }
    this._handleSignalRevision(payload);
  }

  _checkSignalRevisionChanged(payload) {
    if (!this.state.capabilities.hasSignalRevision || !payload) {
      return false;
    }
    if (payload.signalRevision === undefined || payload.signalRevision === null) {
      return false;
    }
    const prev = this.lastSignalRevision;
    this.lastSignalRevision = payload.signalRevision;
    this.state.lastSignalRevision = payload.signalRevision;
    return prev !== null && payload.signalRevision !== prev;
  }

  _handleSignalRevision(payload) {
    if (this._checkSignalRevisionChanged(payload)) {
      this.fetchView('fairplay');
      this.fetchView('bans');
    }
  }

  async _onSseError(evt) {
    if (!this.running || this.state.status === 'SESSION_EXPIRED') {
      return;
    }
    const receivedFrames = this.frameCount;
    this._closeEventSource();
    if (evt && evt.status === 429) {
      this._enterPollingFallback('SSE 配额满，已切换只读轮询');
      return;
    }
    if (evt && evt.status === 401) {
      this._handleSessionExpired();
      return;
    }
    const probeStatus = await this._classifyDisconnect(receivedFrames);
    if (!this.running || this.state.status === 'SESSION_EXPIRED') {
      return;
    }
    if (probeStatus === 401) {
      this._handleSessionExpired();
      return;
    }
    if (probeStatus === 429) {
      this._enterPollingFallback('SSE 配额满，已切换只读轮询');
      return;
    }
    this._scheduleSeamlessReconnect();
  }

  async _classifyDisconnect(receivedFrames) {
    let sessionRes;
    try {
      sessionRes = await this.readonlyGet('/api/session');
    } catch (err) {
      this._setStatus('RECONNECTING', '预检网络抖动，准备无感重连：' + err.message);
      return 0;
    }
    if (sessionRes.status === 401 || sessionRes.status === 429) {
      return sessionRes.status;
    }
    if (receivedFrames === 0 && typeof AbortController !== 'undefined') {
      const controller = new AbortController();
      try {
        const res = await this.readonlyGet('/api/events', {
          allowEventsProbe: true,
          signal: controller.signal,
        });
        controller.abort();
        return res.status;
      } catch (_err) {
        return 0;
      }
    }
    return sessionRes.status;
  }

  _scheduleSeamlessReconnect() {
    this._setStatus('RECONNECTING', '服务端断连，保持画面缓存并无感重连中...');
    if (this.mesh) {
      this.mesh.broadcastStatus('RECONNECTING', '主标签页正在无感重连 SSE...');
    }
    const waitMs = randomJitter(this.opts.reconnectMinMs, this.opts.reconnectMaxMs, this.rng);
    this._clearTimer(this.reconnectTimer);
    this.reconnectTimer = this._setTimeout(() => {
      this.reconnectTimer = null;
      if (this.running && this.state.status !== 'SESSION_EXPIRED') {
        this._openEventSource();
      }
    }, waitMs);
  }

  _enterPollingFallback(detail) {
    this._closeEventSource();
    this._stopPeriodicRefreshes();
    this._clearTimer(this.reconnectTimer);
    this.reconnectTimer = null;
    this.pollDelayMs = this.opts.pollBaseMs;
    this.state.pollDelayMs = this.pollDelayMs;
    this._setStatus('POLLING_FALLBACK', detail);
    if (this.mesh) {
      this.mesh.broadcastStatus('POLLING_FALLBACK', detail);
    }
    this._scheduleNextPoll();
    this._scheduleSseRecovery();
  }

  _scheduleNextPoll() {
    this._clearTimer(this.pollTimer);
    this.pollTimer = this._setTimeout(() => {
      this.pollTimer = null;
      this._runPollTick();
    }, this.pollDelayMs);
  }

  _isViewAllowed(viewKey) {
    if (!this.state.capabilities.allowedViews.has(viewKey)) {
      return false;
    }
    const viewState = this.state.viewStates[viewKey];
    return !viewState || viewState.status !== 'FORBIDDEN';
  }

  _nextAuthorizedPollView() {
    const candidates = POLL_ROTATION_VIEWS.filter((v) => this._isViewAllowed(v));
    if (candidates.length === 0) {
      return null;
    }
    const viewKey = candidates[this.pollViewCursor % candidates.length];
    this.pollViewCursor = (this.pollViewCursor + 1) % candidates.length;
    return viewKey;
  }

  async _runPollSecondaryViews(liveResult) {
    const liveRow = liveResult && Array.isArray(liveResult.rows) ? liveResult.rows[0] : null;
    if (this._checkSignalRevisionChanged(liveRow)) {
      const fpRes = await this.fetchView('fairplay');
      if (!this.running || this.state.status === 'SESSION_EXPIRED') {
        return { aborted: true, rateLimited: false };
      }
      if (fpRes && fpRes.rateLimited) {
        return { aborted: false, rateLimited: true };
      }
      const bansRes = await this.fetchView('bans');
      if (!this.running || this.state.status === 'SESSION_EXPIRED') {
        return { aborted: true, rateLimited: false };
      }
      return { aborted: false, rateLimited: Boolean(bansRes && bansRes.rateLimited) };
    }
    const nextView = this._nextAuthorizedPollView();
    if (!nextView) {
      return { aborted: false, rateLimited: false };
    }
    const res = await this.fetchView(nextView);
    if (!this.running || this.state.status === 'SESSION_EXPIRED') {
      return { aborted: true, rateLimited: false };
    }
    return { aborted: false, rateLimited: Boolean(res && res.rateLimited) };
  }

  async _runPollTick() {
    if (!this.running || this.state.status !== 'POLLING_FALLBACK' || this.pollInFlight) {
      return;
    }
    this.pollInFlight = true;
    try {
      const liveResult = await this.fetchView('live');
      if (!this.running || this.state.status === 'SESSION_EXPIRED') {
        return;
      }
      let rateLimited = Boolean(liveResult && liveResult.rateLimited);
      if (!rateLimited && this.state.status === 'POLLING_FALLBACK') {
        const secondary = await this._runPollSecondaryViews(liveResult);
        if (secondary.aborted) {
          return;
        }
        rateLimited = secondary.rateLimited;
      }
      const nextDelay = rateLimited
        ? Math.min(this.opts.pollMaxMs, this.pollDelayMs * 2)
        : this.opts.pollBaseMs;
      const delayChanged = nextDelay !== this.pollDelayMs;
      this.pollDelayMs = nextDelay;
      this.state.pollDelayMs = nextDelay;
      if (rateLimited || delayChanged) {
        this._emit(['header']);
      }
    } finally {
      this.pollInFlight = false;
    }
    if (this.running && this.state.status === 'POLLING_FALLBACK') {
      this._scheduleNextPoll();
    }
  }

  _startPeriodicRefreshes() {
    this._stopPeriodicRefreshes();
    const schedule = (ms, viewKey) => {
      if (!ms || ms <= 0) {
        return null;
      }
      return this._setInterval(() => this._enqueuePeriodicRefresh(viewKey), ms);
    };
    this.worldRefreshTimer = schedule(this.opts.worldRefreshMs, 'world');
    this.telemetryRefreshTimer = schedule(this.opts.telemetryRefreshMs, 'telemetry');
    this.tuningRefreshTimer = schedule(this.opts.tuningRefreshMs, 'tuning');
  }

  _stopPeriodicRefreshes() {
    this._clearTimer(this.worldRefreshTimer);
    this._clearTimer(this.telemetryRefreshTimer);
    this._clearTimer(this.tuningRefreshTimer);
    this.worldRefreshTimer = null;
    this.telemetryRefreshTimer = null;
    this.tuningRefreshTimer = null;
  }

  _canRunPeriodicRefresh(viewKey) {
    if (!this.running || !this._isViewAllowed(viewKey)) {
      return false;
    }
    if (this.state.status === 'SESSION_EXPIRED' || this.state.status === 'POLLING_FALLBACK') {
      return false;
    }
    return this.state.meshRole !== 'FOLLOWER';
  }

  _enqueuePeriodicRefresh(viewKey) {
    if (!this._canRunPeriodicRefresh(viewKey)) {
      return;
    }
    this.periodicQueue = this.periodicQueue.then(async () => {
      if (!this._canRunPeriodicRefresh(viewKey)) {
        return;
      }
      await this.fetchView(viewKey);
    });
  }

  _scheduleSseRecovery() {
    this._clearTimer(this.recoveryTimer);
    this.recoveryTimer = this._setTimeout(() => {
      this.recoveryTimer = null;
      if (this.running && this.state.status === 'POLLING_FALLBACK') {
        this._openEventSource();
      }
    }, this.opts.sseRecoveryMs);
  }

  _stopPolling() {
    this._clearTimer(this.pollTimer);
    this._clearTimer(this.recoveryTimer);
    this.pollTimer = null;
    this.recoveryTimer = null;
  }

  _startCountdown() {
    this._clearTimer(this.countdownTimer);
    this.countdownTimer = this._setInterval(() => this._updateCountdown(), this.opts.countdownMs);
  }

  _syncCountdownState() {
    const exp = this.state.session && this.state.session.expires;
    if (!exp) {
      return false;
    }
    const remaining = Math.max(0, Math.floor(exp - this.now() / 1000));
    const expiringSoon = remaining > 0 && remaining <= this.opts.expiringSoonSec;
    const changed = remaining !== this.state.remainingSec || expiringSoon !== this.state.expiringSoon;
    this.state.remainingSec = remaining;
    this.state.expiringSoon = expiringSoon;
    return changed;
  }

  _updateCountdown() {
    if (this._syncCountdownState()) {
      this._emit(['header']);
    }
  }

  _handleSessionExpired() {
    this._closeEventSource();
    this._clearAllTimers();
    this.state.remainingSec = 0;
    this.state.expiringSoon = false;
    this._setStatus('SESSION_EXPIRED', '只读会话已到期（401），已停止全部拉取与重连');
    if (this.mesh) {
      this.mesh.broadcastStatus('SESSION_EXPIRED', '只读会话已到期（401）');
    }
  }

  _closeEventSource() {
    if (this.eventSource) {
      this.eventSource.onmessage = null;
      this.eventSource.onerror = null;
      this.eventSource.close();
      this.eventSource = null;
    }
  }

  _setStatus(status, detail) {
    this.state.status = status;
    this.state.statusDetail = detail;
    this._emit(['header']);
  }

  _setTimeout(fn, ms) {
    const id = setTimeout(() => {
      this.timers.delete(id);
      fn();
    }, ms);
    this.timers.add(id);
    return id;
  }

  _setInterval(fn, ms) {
    const id = setInterval(fn, ms);
    this.timers.add(id);
    return id;
  }

  _clearTimer(id) {
    if (id !== null && id !== undefined) {
      clearTimeout(id);
      clearInterval(id);
      this.timers.delete(id);
    }
  }

  _clearAllTimers() {
    for (const id of this.timers) {
      clearTimeout(id);
      clearInterval(id);
    }
    this.timers.clear();
    this.pollTimer = null;
    this.recoveryTimer = null;
    this.countdownTimer = null;
    this.reconnectTimer = null;
    this.worldRefreshTimer = null;
    this.telemetryRefreshTimer = null;
    this.tuningRefreshTimer = null;
  }
}
