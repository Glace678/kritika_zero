// 【职责】实现统一只读实盘大屏弹性适配器：fail-closed 角色能力矩阵、跨标签单 SSE 复用、300 帧无感重连与 429/403/401 降级。
// 【上下游】上游接入只读控制面或本地代理 /api/session|/api/view|/api/events；下游向 warroom.js 推送状态快照。
// 【不变量】全程仅允许 GET 只读请求；未知角色默认 VIEWER；401/403/TTL 归零立即停机并清零适配器与 Mesh 定时器；
//          signalRevision 与轮询帧仅由 Leader 拉取并向 Follower 广播同步。
// 【验证入口】执行 node --test admin-console/warroom/test_warroom.mjs 验证全部状态机与多标签回归用例。

import { L121SseMesh, CHANNEL_NAME } from './l121_sse_mesh.js';

export { CHANNEL_NAME };
export const WORLD_SAMPLE_LIMIT = 200;

export const VIEWER_ALLOWED_VIEWS = Object.freeze([
  'live', 'world', 'tuning', 'patches', 'zenith',
]);

export const OPERATOR_ALLOWED_VIEWS = Object.freeze([
  'live', 'world', 'tuning', 'patches', 'zenith',
  'fairplay', 'bans', 'telemetry',
]);

const DEFAULT_OPTS = Object.freeze({
  heartbeatMs: 2000,
  leaseTimeoutMs: 6000,
  electionDelayMs: 120,
  electionJitterMinMs: 80,
  electionJitterMaxMs: 350,
  reconnectMinMs: 500,
  reconnectMaxMs: 1500,
  eventsProbeBackoffMs: 1800,
  pollBaseMs: 3000,
  pollMaxMs: 15000,
  sseRecoveryMs: 60000,
  expiringSoonSec: 120,
  countdownMs: 1000,
});

export function buildCapabilityMatrix(role) {
  const isOperator = role === 'GM_OPERATOR' || role === 'SUPER_ADMIN';
  const normalizedRole = isOperator ? role : 'VIEWER';
  const allowed = isOperator ? OPERATOR_ALLOWED_VIEWS : VIEWER_ALLOWED_VIEWS;
  const viewStates = {};
  for (const name of OPERATOR_ALLOWED_VIEWS) {
    viewStates[name] = allowed.includes(name)
      ? { status: 'ALLOWED', reason: null }
      : { status: 'FORBIDDEN', reason: '当前角色 VIEWER 受后端 ConsoleData 权限策略限制，禁止访问该视图' };
  }
  return {
    role: normalizedRole,
    allowedViews: new Set(allowed),
    hasSignalRevision: isOperator,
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
    this.pollDelayMs = this.opts.pollBaseMs;
    this.pollInFlight = false;
    this.frameCount = 0;
    this.lastSignalRevision = null;
    this.lastReconnectDelayMs = null;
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
    };
  }

  _emit() {
    const snap = this.getSnapshot();
    for (const fn of this.listeners) {
      fn(snap);
    }
  }

  _isTerminal() {
    return !this.running
      || this.state.status === 'SESSION_EXPIRED'
      || this.state.status === 'FORBIDDEN';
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
    if (!sessionOk || this._isTerminal()) {
      return this.getSnapshot();
    }
    this._startCountdown();
    await this.refreshAllowedViews();
    if (this._isTerminal()) {
      return this.getSnapshot();
    }
    await this._startMesh();
    return this.getSnapshot();
  }

  stop(opts = {}) {
    this.running = false;
    this._closeEventSource();
    this._clearAllTimers();
    if (this.mesh) {
      this.mesh.stop(opts);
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
    if (res.status === 403) {
      this._handleAccessForbidden('会话探测返回 403 拒绝访问，已停止连接');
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
      role: caps.role,
      expires: info.expires,
      mode: info.mode || 'read-only',
    };
    this.state.capabilities = caps;
    this.state.viewStates = { ...caps.viewStates };
    this._updateCountdown();
    if (this._isTerminal()) {
      return false;
    }
    this._emit();
    return true;
  }

  async fetchView(viewKey, query = '') {
    if (this._isTerminal()) {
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
      this._emit();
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
      this._emit();
      return null;
    }
    const payload = await res.json();
    this._applyViewPayload(viewKey, payload);
    return payload;
  }

  _applyViewPayload(viewKey, payload) {
    const rows = Array.isArray(payload && payload.rows) ? payload.rows : [];
    this.state.views[viewKey] = rows;
    this.state.viewStates[viewKey] = { status: 'READY', reason: null };
    this.state.updatedAt = payload && payload.at ? payload.at * 1000 : this.now();
    if (viewKey === 'live' && rows[0]) {
      this.state.live = rows[0];
    }
    if (viewKey === 'world' || viewKey === 'live') {
      this.state.worldTruncated = computeWorldTruncated(this.state.views.world, this.state.live);
    }
    this._emit();
  }

  _applySyncedView(viewKey, payload) {
    if (this._isTerminal()) {
      return;
    }
    if (!this.state.capabilities.allowedViews.has(viewKey)) {
      return;
    }
    this._applyViewPayload(viewKey, payload);
  }

  _applyPollFrame(livePayload, updatedAt) {
    if (this._isTerminal() || !livePayload) {
      return;
    }
    this.state.live = livePayload;
    this.state.updatedAt = updatedAt || this.now();
    this.state.worldTruncated = computeWorldTruncated(this.state.views.world, livePayload);
    this._emit();
    this._handleSignalRevision(livePayload);
  }

  _markViewForbidden(viewKey, reason) {
    this.state.viewStates[viewKey] = { status: 'FORBIDDEN', reason };
    this._emit();
  }

  async refreshAllowedViews() {
    const targets = ['live', 'world', 'tuning'];
    if (this.state.capabilities.hasSignalRevision) {
      targets.push('fairplay', 'bans', 'telemetry');
    }
    for (const key of targets) {
      if (this._isTerminal()) {
        return;
      }
      await this.fetchView(key);
    }
  }

  async _startMesh() {
    if (this.mesh) {
      this.mesh.stop({ silent: true });
      this.mesh = null;
    }
    this.mesh = new L121SseMesh({
      tabId: this.tabId,
      BroadcastChannelImpl: this.BroadcastChannelImpl,
      now: this.now,
      random: this.rng,
      heartbeatMs: this.opts.heartbeatMs,
      leaseTimeoutMs: this.opts.leaseTimeoutMs,
      electionDelayMs: this.opts.electionDelayMs,
      electionJitterMinMs: this.opts.electionJitterMinMs,
      electionJitterMaxMs: this.opts.electionJitterMaxMs,
      getStatus: () => this.state.status,
      onBecomeLeader: (role) => {
        this.state.meshRole = role;
        this._openEventSource();
      },
      onBecomeFollower: () => {
        this.state.meshRole = 'FOLLOWER';
        this._closeEventSource();
        this._stopPolling();
        this._setStatus('FOLLOWER_SYNC', '已复用主标签页 SSE 通道');
      },
      onStepDown: () => {
        this._closeEventSource();
        this._stopPolling();
      },
      onFrame: (payload, frameCount) => this._applyLiveFrame(payload, frameCount, false),
      onViewSync: (viewKey, payload) => this._applySyncedView(viewKey, payload),
      onPollFrame: (payload, updatedAt) => this._applyPollFrame(payload, updatedAt),
      onStatus: (status, detail) => {
        if (status === 'SESSION_EXPIRED') {
          this._handleSessionExpired(detail, true);
        } else if (status === 'FORBIDDEN') {
          this._handleAccessForbidden(detail, true);
        } else {
          this._setStatus(status, detail || '跟随主标签页状态');
        }
      },
    });
    await this.mesh.start();
  }

  _openEventSource() {
    if (this._isTerminal()) {
      return;
    }
    this._closeEventSource();
    this._stopPolling();
    this.frameCount = 0;
    this.state.frameCount = 0;
    const es = new this.EventSourceImpl('/api/events');
    this.eventSource = es;
    es.onmessage = (evt) => this._onSseMessage(evt);
    es.onerror = (evt) => {
      this._onSseError(evt).catch((err) => {
        if (!this._isTerminal()) {
          this._setStatus('RECONNECTING', '重连处理异常：' + err.message);
        }
      });
    };
  }

  _onSseMessage(evt) {
    if (this._isTerminal()) {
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
    this.state.live = payload;
    this.state.frameCount = frameCount;
    this.state.updatedAt = this.now();
    this.state.worldTruncated = computeWorldTruncated(this.state.views.world, payload);
    const isFollower = this.state.meshRole === 'FOLLOWER';
    const status = isFollower ? 'FOLLOWER_SYNC' : 'LIVE_SSE';
    const detail = isFollower ? '跟随主标签页实时同步' : '实时 SSE 推送中（第 ' + frameCount + ' 帧）';
    this._setStatus(status, detail);
    if (shouldBroadcast && this.mesh) {
      this.mesh.broadcastFrame(payload, frameCount);
    }
    this._handleSignalRevision(payload);
  }

  _handleSignalRevision(payload) {
    if (!this.state.capabilities.hasSignalRevision) {
      return;
    }
    if (!payload || payload.signalRevision === undefined || payload.signalRevision === null) {
      return;
    }
    const prev = this.lastSignalRevision;
    this.lastSignalRevision = payload.signalRevision;
    this.state.lastSignalRevision = payload.signalRevision;
    if (this.state.meshRole === 'FOLLOWER') {
      return;
    }
    if (prev !== null && payload.signalRevision !== prev) {
      this._syncSignalViews().catch(() => {});
    }
  }

  async _syncSignalViews() {
    const [fpPayload, bansPayload] = await Promise.all([
      this.fetchView('fairplay'),
      this.fetchView('bans'),
    ]);
    if (this._isTerminal() || !this.mesh || this.state.meshRole !== 'LEADER') {
      return;
    }
    if (fpPayload && !fpPayload.rateLimited) {
      this.mesh.broadcastViewSync('fairplay', fpPayload);
    }
    if (bansPayload && !bansPayload.rateLimited) {
      this.mesh.broadcastViewSync('bans', bansPayload);
    }
  }

  async _onSseError(evt) {
    if (this._isTerminal()) {
      return;
    }
    const receivedFrames = this.frameCount;
    this._closeEventSource();
    if (evt && evt.status === 401) {
      this._handleSessionExpired();
      return;
    }
    if (evt && evt.status === 403) {
      this._handleAccessForbidden('SSE 接口返回 403 拒绝访问，已停止重连');
      return;
    }
    if (evt && evt.status === 429) {
      this._enterPollingFallback('SSE 配额满，已切换只读轮询');
      return;
    }
    const probe = await this._classifyDisconnect(receivedFrames);
    if (this._isTerminal()) {
      return;
    }
    if (probe.status === 401) {
      this._handleSessionExpired();
      return;
    }
    if (probe.status === 403) {
      this._handleAccessForbidden('断连探测返回 403 拒绝访问，已停止重连');
      return;
    }
    if (probe.status === 429) {
      this._enterPollingFallback('SSE 配额满，已切换只读轮询');
      return;
    }
    this._scheduleSeamlessReconnect(probe.probedEvents);
  }

  async _classifyDisconnect(receivedFrames) {
    let sessionRes;
    try {
      sessionRes = await this.readonlyGet('/api/session');
    } catch (err) {
      this._setStatus('RECONNECTING', '预检网络抖动，准备无感重连：' + err.message);
      return { status: 0, probedEvents: false };
    }
    if (sessionRes.status === 401 || sessionRes.status === 403 || sessionRes.status === 429) {
      return { status: sessionRes.status, probedEvents: false };
    }
    if (receivedFrames === 0 && typeof AbortController !== 'undefined') {
      const controller = new AbortController();
      try {
        const res = await this.readonlyGet('/api/events', {
          allowEventsProbe: true,
          signal: controller.signal,
        });
        controller.abort();
        return { status: res.status, probedEvents: true };
      } catch (_err) {
        return { status: 0, probedEvents: true };
      }
    }
    return { status: sessionRes.status, probedEvents: false };
  }

  _scheduleSeamlessReconnect(probedEvents = false) {
    this._setStatus('RECONNECTING', '服务端断连，保持画面缓存并无感重连中...');
    if (this.mesh) {
      this.mesh.broadcastStatus('RECONNECTING', '主标签页正在无感重连 SSE...');
    }
    const minWait = probedEvents
      ? Math.max(this.opts.reconnectMinMs, this.opts.eventsProbeBackoffMs)
      : this.opts.reconnectMinMs;
    const maxWait = Math.max(minWait, this.opts.reconnectMaxMs);
    const waitMs = randomJitter(minWait, maxWait, this.rng);
    this.lastReconnectDelayMs = waitMs;
    this._clearTimer(this.reconnectTimer);
    this.reconnectTimer = this._setTimeout(() => {
      this.reconnectTimer = null;
      if (!this._isTerminal()) {
        this._openEventSource();
      }
    }, waitMs);
  }

  _enterPollingFallback(detail) {
    this._closeEventSource();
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

  async _runPollTick() {
    if (this._isTerminal() || this.state.status !== 'POLLING_FALLBACK' || this.pollInFlight) {
      return;
    }
    this.pollInFlight = true;
    try {
      const result = await this.fetchView('live');
      if (this._isTerminal()) {
        return;
      }
      if (result && !result.rateLimited && Array.isArray(result.rows) && result.rows[0]) {
        const liveRow = result.rows[0];
        if (this.mesh && this.state.meshRole === 'LEADER') {
          this.mesh.broadcastPollFrame(liveRow, this.state.updatedAt);
        }
        this._handleSignalRevision(liveRow);
      }
      this.pollDelayMs = result && result.rateLimited
        ? Math.min(this.opts.pollMaxMs, this.pollDelayMs * 2)
        : this.opts.pollBaseMs;
      this.state.pollDelayMs = this.pollDelayMs;
      this._emit();
    } finally {
      this.pollInFlight = false;
    }
    if (!this._isTerminal() && this.state.status === 'POLLING_FALLBACK') {
      this._scheduleNextPoll();
    }
  }

  _scheduleSseRecovery() {
    this._clearTimer(this.recoveryTimer);
    this.recoveryTimer = this._setTimeout(() => {
      this.recoveryTimer = null;
      this._runSseRecovery().catch(() => {});
    }, this.opts.sseRecoveryMs);
  }

  async _runSseRecovery() {
    if (this._isTerminal() || this.state.status !== 'POLLING_FALLBACK') {
      return;
    }
    if (this.state.session === null) {
      const sessionOk = await this._probeSession();
      if (!sessionOk || this._isTerminal()) {
        return;
      }
      this._stopPolling();
      this._startCountdown();
      await this.refreshAllowedViews();
      if (this._isTerminal()) {
        return;
      }
      await this._startMesh();
      return;
    }
    if (!this.mesh) {
      this._stopPolling();
      await this._startMesh();
      return;
    }
    this._openEventSource();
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

  _updateCountdown() {
    const exp = this.state.session && this.state.session.expires;
    if (!exp) {
      return;
    }
    const remaining = Math.max(0, Math.floor(exp - this.now() / 1000));
    this.state.remainingSec = remaining;
    this.state.expiringSoon = remaining > 0 && remaining <= this.opts.expiringSoonSec;
    if (remaining === 0 && this.running) {
      this._handleSessionExpired('只读会话 1800s 有效期已到期，已停止全部拉取与重连');
      return;
    }
    this._emit();
  }

  _handleSessionExpired(customDetail, fromBroadcast = false) {
    if (this.state.status === 'SESSION_EXPIRED' && !this.running && !this.mesh) {
      return;
    }
    const detail = customDetail || '只读会话已到期（401），已停止全部拉取与重连';
    const mesh = this.mesh;
    this.mesh = null;
    this.running = false;
    this._closeEventSource();
    this._clearAllTimers();
    this.state.remainingSec = 0;
    this.state.expiringSoon = false;
    this._setStatus('SESSION_EXPIRED', detail);
    if (mesh) {
      if (!fromBroadcast) {
        mesh.broadcastStatus('SESSION_EXPIRED', detail);
      }
      mesh.stop({ silent: true });
    }
  }

  _handleAccessForbidden(customDetail, fromBroadcast = false) {
    if (this.state.status === 'FORBIDDEN' && !this.running && !this.mesh) {
      return;
    }
    const detail = customDetail || '服务端返回 403 拒绝访问，已停止重连';
    const mesh = this.mesh;
    this.mesh = null;
    this.running = false;
    this._closeEventSource();
    this._clearAllTimers();
    this._setStatus('FORBIDDEN', detail);
    if (mesh) {
      if (!fromBroadcast) {
        mesh.broadcastStatus('FORBIDDEN', detail);
      }
      mesh.stop({ silent: true });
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
    this._emit();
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
  }
}
