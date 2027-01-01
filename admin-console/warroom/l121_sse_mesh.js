// 【职责】维护同源多标签页 BroadcastChannel 主从租约、防惊群抖动竞选与状态/视图/轮询帧广播。
// 【上下游】被 l121_live_adapter.js 组合使用；在无 BroadcastChannel 环境自动退化为单实例模式。
// 【不变量】任一时刻最多 1 个 Leader 持有 SSE；leader_bye/租约超时经抖动竞选无惊群交接；stop() 清理全部定时器。
// 【验证入口】执行 node --test admin-console/warroom/test_warroom.mjs 验证多标签单 SSE 复用与无惊群切换。

export const CHANNEL_NAME = 'l121-warroom-sse-v1';

function randomJitter(minMs, maxMs, rng) {
  const lo = Math.max(0, Number(minMs) || 0);
  const hi = Math.max(lo, Number(maxMs) || lo);
  return lo + Math.floor(rng() * (hi - lo + 1));
}

function tabPriorityDelay(tabId, maxExtraMs = 20) {
  let hash = 0;
  const s = String(tabId || '');
  for (let i = 0; i < s.length; i += 1) {
    hash = ((hash * 31) + s.charCodeAt(i)) >>> 0;
  }
  return hash % (maxExtraMs + 1);
}

export class L121SseMesh {
  constructor(options) {
    this.tabId = options.tabId;
    this.BroadcastChannelImpl = options.BroadcastChannelImpl;
    this.now = options.now || (() => Date.now());
    this.rng = options.random || Math.random;
    this.heartbeatMs = options.heartbeatMs ?? 2000;
    this.leaseTimeoutMs = options.leaseTimeoutMs ?? 6000;
    this.electionDelayMs = options.electionDelayMs ?? 120;
    this.electionJitterMinMs = options.electionJitterMinMs ?? 80;
    this.electionJitterMaxMs = options.electionJitterMaxMs ?? 350;
    this.onBecomeLeader = options.onBecomeLeader;
    this.onBecomeFollower = options.onBecomeFollower;
    this.onStepDown = options.onStepDown;
    this.onFrame = options.onFrame;
    this.onStatus = options.onStatus;
    this.onViewSync = options.onViewSync || (() => {});
    this.onPollFrame = options.onPollFrame || (() => {});
    this.getStatus = options.getStatus || (() => 'IDLE');

    this.channel = null;
    this.role = 'STANDALONE';
    this.leaderId = null;
    this.lastLeaderBeat = 0;
    this.timers = new Set();
    this.heartbeatTimer = null;
    this.leaseTimer = null;
    this.electionTimer = null;
    this.startTimer = null;
    this._startResolve = null;
    this._seenLowerPeer = false;
    this.active = false;
  }

  async start() {
    this.active = true;
    this._seenLowerPeer = false;
    if (!this.BroadcastChannelImpl) {
      this.role = 'STANDALONE';
      this.onBecomeLeader('STANDALONE');
      return;
    }
    this.channel = new this.BroadcastChannelImpl(CHANNEL_NAME);
    this.channel.onmessage = (evt) => this._onMessage(evt.data);
    this.role = 'CANDIDATE';
    this.post({ type: 'hello', tabId: this.tabId, ts: this.now() });

    await new Promise((resolve) => {
      this._startResolve = resolve;
      this.startTimer = this._setTimeout(() => {
        this.startTimer = null;
        if (!this.active) {
          this._resolveStart();
          return;
        }
        if (this.leaderId && this.leaderId !== this.tabId) {
          this._resolveStart();
          return;
        }
        if (this._seenLowerPeer) {
          const yieldMs = Math.max(10, Math.min(this.electionDelayMs, 60));
          this.startTimer = this._setTimeout(() => {
            this.startTimer = null;
            this._resolveStart();
          }, yieldMs);
          return;
        }
        this._resolveStart();
      }, this.electionDelayMs);
    });

    if (!this.active) {
      return;
    }
    if (this.leaderId && this.leaderId !== this.tabId) {
      if (this.role !== 'FOLLOWER') {
        this._enterFollower(this.leaderId);
      }
      return;
    }
    this._enterLeader();
  }

  stop(opts = {}) {
    const wasLeader = this.role === 'LEADER';
    this.active = false;
    this._clearTimers();
    this._resolveStart();
    if (this.channel) {
      if (wasLeader && !opts.silent) {
        this.post({ type: 'leader_bye', tabId: this.tabId });
      }
      this.channel.onmessage = null;
      this.channel.close();
      this.channel = null;
    }
  }

  post(msg) {
    if (this.channel) {
      this.channel.postMessage(msg);
    }
  }

  broadcastFrame(payload, frameCount) {
    this.post({ type: 'sse_frame', tabId: this.tabId, payload, frameCount });
  }

  broadcastStatus(status, statusDetail) {
    this.post({ type: 'status_sync', tabId: this.tabId, status, statusDetail });
  }

  broadcastViewSync(viewKey, payload) {
    this.post({ type: 'view_sync', tabId: this.tabId, viewKey, payload });
  }

  broadcastPollFrame(payload, updatedAt) {
    this.post({ type: 'poll_frame', tabId: this.tabId, payload, updatedAt });
  }

  _onMessage(msg) {
    if (!msg || msg.tabId === this.tabId || !this.active) {
      return;
    }
    if (msg.type === 'hello') {
      if (this.role === 'LEADER') {
        this._sendHeartbeat();
      } else if (this.role === 'CANDIDATE' && msg.tabId < this.tabId) {
        this._seenLowerPeer = true;
      }
      return;
    }
    if (msg.type === 'heartbeat' || msg.type === 'leader_claim') {
      this._handleLeaderSignal(msg);
      return;
    }
    if (msg.type === 'sse_frame' && this.role === 'FOLLOWER') {
      this.lastLeaderBeat = this.now();
      this.onFrame(msg.payload, msg.frameCount);
      return;
    }
    if (msg.type === 'view_sync' && this.role === 'FOLLOWER') {
      this.lastLeaderBeat = this.now();
      this.onViewSync(msg.viewKey, msg.payload);
      return;
    }
    if (msg.type === 'poll_frame' && this.role === 'FOLLOWER') {
      this.lastLeaderBeat = this.now();
      this.onPollFrame(msg.payload, msg.updatedAt);
      return;
    }
    if (msg.type === 'status_sync') {
      if (this.role === 'FOLLOWER' || msg.status === 'SESSION_EXPIRED' || msg.status === 'FORBIDDEN') {
        this.onStatus(msg.status, msg.statusDetail);
      }
      return;
    }
    if (msg.type === 'leader_bye' && this.role === 'FOLLOWER') {
      this.leaderId = null;
      this._scheduleElection();
    }
  }

  _handleLeaderSignal(msg) {
    const incomingId = msg.leaderId || msg.tabId;
    if (this.role === 'LEADER' && incomingId < this.tabId) {
      this._clearTimers();
      this.onStepDown();
      this._enterFollower(incomingId);
      return;
    }
    if (this.role !== 'LEADER') {
      this._clearTimer(this.electionTimer);
      this.electionTimer = null;
      this.leaderId = incomingId;
      this.lastLeaderBeat = this.now();
      const wasFollower = this.role === 'FOLLOWER';
      if (this.startTimer !== null) {
        this._clearTimer(this.startTimer);
        this.startTimer = null;
        this._enterFollower(incomingId);
        this._resolveStart();
        return;
      }
      if (!wasFollower) {
        this._enterFollower(incomingId);
      }
    }
  }

  _scheduleElection() {
    if (!this.active || this.role === 'LEADER' || this.electionTimer !== null) {
      return;
    }
    this._clearTimer(this.leaseTimer);
    this.leaseTimer = null;
    this.role = 'CANDIDATE';
    const baseJitter = randomJitter(this.electionJitterMinMs, this.electionJitterMaxMs, this.rng);
    const delayMs = baseJitter + tabPriorityDelay(this.tabId, Math.min(20, Math.max(0, this.electionJitterMaxMs - this.electionJitterMinMs)));
    this.electionTimer = this._setTimeout(() => {
      this.electionTimer = null;
      if (!this.active) {
        return;
      }
      if (this.leaderId && this.leaderId !== this.tabId) {
        this._enterFollower(this.leaderId);
        return;
      }
      this._enterLeader();
    }, delayMs);
  }

  _enterLeader() {
    this.role = 'LEADER';
    this.leaderId = this.tabId;
    this._clearTimers();
    this.post({ type: 'leader_claim', tabId: this.tabId, leaderId: this.tabId });
    this._sendHeartbeat();
    this.heartbeatTimer = this._setInterval(() => this._sendHeartbeat(), this.heartbeatMs);
    this.onBecomeLeader('LEADER');
  }

  _enterFollower(leaderId) {
    this.role = 'FOLLOWER';
    this.leaderId = leaderId;
    this.lastLeaderBeat = this.now();
    this._clearTimers();
    this.onBecomeFollower(leaderId);
    const checkMs = Math.max(50, Math.min(200, Math.floor(this.heartbeatMs / 2)));
    this.leaseTimer = this._setInterval(() => {
      if (!this.active || this.role !== 'FOLLOWER') {
        return;
      }
      if (this.now() - this.lastLeaderBeat > this.leaseTimeoutMs) {
        this.leaderId = null;
        this._scheduleElection();
      }
    }, checkMs);
  }

  _sendHeartbeat() {
    this.post({
      type: 'heartbeat',
      tabId: this.tabId,
      leaderId: this.tabId,
      status: this.getStatus(),
      ts: this.now(),
    });
  }

  _resolveStart() {
    if (this._startResolve) {
      const fn = this._startResolve;
      this._startResolve = null;
      fn();
    }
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

  _clearTimers() {
    for (const id of this.timers) {
      clearTimeout(id);
      clearInterval(id);
    }
    this.timers.clear();
    this.heartbeatTimer = null;
    this.leaseTimer = null;
    this.electionTimer = null;
    this.startTimer = null;
  }
}
