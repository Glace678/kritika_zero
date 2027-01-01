// 【职责】实现只读实盘大屏弹性适配器：并发视图拉取、角色矩阵、单 SSE 复用、双形态验真与容错降级。
// 【上下游】上游接入只读代理 /api/session|/api/view|/api/events；下游向 warroom.js 推送状态快照。
// 【线程/不变量】全程仅允许 GET；JSON 解析异常隔离；/api/events 探测具超时保护；401 立即停机清定时器。
// 【修改验证入口】执行 node --test admin-console/warroom/test_warroom.mjs 验证状态机与双标签复用。

import { L121SseMesh, CHANNEL_NAME } from './l121_sse_mesh.js';
import { verifyEvidenceChain } from './l121_evidence_verifier.js';
import { normalizeBanItem } from './l121_forensics_contract.js';

export { CHANNEL_NAME };
export const WORLD_SAMPLE_LIMIT = 200;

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
  failoverMinMs: 80,
  failoverMaxMs: 320,
  reconnectMinMs: 500,
  reconnectMaxMs: 1500,
  pollBaseMs: 3000,
  pollMaxMs: 15000,
  sseRecoveryMs: 60000,
  eventsProbeTimeoutMs: 3000,
  expiringSoonSec: 120,
  countdownMs: 1000,
});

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

async function safeParseJson(res) {
  try {
    return { ok: true, data: await res.json(), error: null };
  } catch (err) {
    return { ok: false, data: null, error: err instanceof Error ? err.message : String(err) };
  }
}

export class L121LiveAdapter {
  constructor(options = {}) {
    this.opts = { ...DEFAULT_OPTS, ...options };
    this.fetchImpl = options.fetch || globalThis.fetch?.bind(globalThis);
    this.EventSourceImpl = options.EventSource !== undefined ? options.EventSource : globalThis.EventSource;
    this.BroadcastChannelImpl = options.BroadcastChannel !== undefined
      ? options.BroadcastChannel
      : globalThis.BroadcastChannel;
    this.now = options.now || (() => Date.now());
    this.rng = options.random || Math.random;
    this.tabId = options.tabId || ('tab-' + Math.floor(this.rng() * 1e9).toString(36));
    this.listeners = new Set();
    this.verifySeq = 0;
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
      evidenceReport: null,
      worldTruncated: false,
      frameCount: 0,
      lastSignalRevision: null,
      remainingSec: null,
      expiringSoon: false,
      pollDelayMs: this.opts.pollBaseMs,
      updatedAt: null,
      lastFrameArrivalAt: null,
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
    const parsed = await safeParseJson(res);
    if (!parsed.ok || !parsed.data || typeof parsed.data !== 'object') {
      this._setStatus('OFFLINE_ERROR', '会话响应 JSON 解析失败：' + (parsed.error || '空对象'));
      return false;
    }
    const info = parsed.data;
    const caps = buildCapabilityMatrix(info.role);
    this.state.session = {
      user: info.user,
      role: info.role,
      expires: info.expires,
      mode: info.mode || 'read-only',
    };
    this.state.capabilities = caps;
    this.state.viewStates = { ...caps.viewStates };
    this._updateCountdown();
    this._emit();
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
    const parsed = await safeParseJson(res);
    if (!parsed.ok || !parsed.data || typeof parsed.data !== 'object') {
      this.state.viewStates[viewKey] = { status: 'ERROR', reason: 'JSON 解析失败：' + (parsed.error || '空响应') };
      this._emit();
      return null;
    }
    await this._applyViewPayload(viewKey, parsed.data);
    return parsed.data;
  }

  async _applyViewPayload(viewKey, payload) {
    const rawRows = Array.isArray(payload.rows) ? payload.rows : [];
    const rows = viewKey === 'bans'
      ? rawRows.map((item, idx) => normalizeBanItem(item, idx)).filter(Boolean)
      : rawRows;
    this.state.views[viewKey] = rows;
    this.state.viewStates[viewKey] = { status: 'READY', reason: null };
    this.state.updatedAt = payload.at ? (payload.at < 1e12 ? payload.at * 1000 : payload.at) : this.now();
    if (viewKey === 'live' && rows[0]) {
      this.state.live = rows[0];
    }
    if (viewKey === 'world' || viewKey === 'live') {
      this.state.worldTruncated = computeWorldTruncated(this.state.views.world, this.state.live);
    }
    if (viewKey === 'fairplay') {
      const seq = ++this.verifySeq;
      const report = await verifyEvidenceChain(rows);
      if (seq === this.verifySeq && this.running) {
        this.state.evidenceReport = report;
        this.state.views.fairplay = report.records;
      }
    }
    this._emit();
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
    await Promise.allSettled(targets.map((key) => this.fetchView(key)));
  }

  async _startMesh() {
    this.mesh = new L121SseMesh({
      tabId: this.tabId,
      BroadcastChannelImpl: this.BroadcastChannelImpl,
      now: this.now,
      random: this.rng,
      heartbeatMs: this.opts.heartbeatMs,
      leaseTimeoutMs: this.opts.leaseTimeoutMs,
      electionDelayMs: this.opts.electionDelayMs,
      failoverMinMs: this.opts.failoverMinMs,
      failoverMaxMs: this.opts.failoverMaxMs,
      getStatus: () => this.state.status,
      onBecomeLeader: (role) => {
        this.state.meshRole = role;
        this._openEventSource();
      },
      onBecomeFollower: () => {
        this.state.meshRole = 'FOLLOWER';
        this._closeEventSource();
        this._setStatus('FOLLOWER_SYNC', '已复用主标签页 SSE 通道');
      },
      onStepDown: () => this._closeEventSource(),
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
    if (!this.running || this.state.status === 'SESSION_EXPIRED' || !this.EventSourceImpl) {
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
    this.state.live = payload;
    this.state.frameCount = frameCount;
    this.state.updatedAt = this.now();
    this.state.lastFrameArrivalAt = performance.now();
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
    if (payload.signalRevision === undefined || payload.signalRevision === null) {
      return;
    }
    const prev = this.lastSignalRevision;
    this.lastSignalRevision = payload.signalRevision;
    this.state.lastSignalRevision = payload.signalRevision;
    if (prev !== null && payload.signalRevision !== prev) {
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
      const timeoutId = setTimeout(() => controller.abort(), this.opts.eventsProbeTimeoutMs);
      try {
        const res = await this.readonlyGet('/api/events', {
          allowEventsProbe: true,
          signal: controller.signal,
        });
        controller.abort();
        return res.status;
      } catch (_err) {
        return 0;
      } finally {
        clearTimeout(timeoutId);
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
    if (!this.running || this.state.status !== 'POLLING_FALLBACK' || this.pollInFlight) {
      return;
    }
    this.pollInFlight = true;
    try {
      const result = await this.fetchView('live');
      if (!this.running || this.state.status === 'SESSION_EXPIRED') {
        return;
      }
      this.pollDelayMs = result && result.rateLimited
        ? Math.min(this.opts.pollMaxMs, this.pollDelayMs * 2)
        : this.opts.pollBaseMs;
      this.state.pollDelayMs = this.pollDelayMs;
      this._emit();
    } finally {
      this.pollInFlight = false;
    }
    if (this.running && this.state.status === 'POLLING_FALLBACK') {
      this._scheduleNextPoll();
    }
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

  _updateCountdown() {
    const exp = this.state.session && this.state.session.expires;
    if (!exp) {
      return;
    }
    const remaining = Math.max(0, Math.floor(exp - this.now() / 1000));
    this.state.remainingSec = remaining;
    this.state.expiringSoon = remaining > 0 && remaining <= this.opts.expiringSoonSec;
    this._emit();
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
