// 【职责】维护同源多标签页 BroadcastChannel 主从租约，保证仅由唯一 Leader 打开上游 SSE。
// 【上下游】被 l121_live_adapter.js 组合使用；在无 BroadcastChannel 环境自动退化为单实例模式。
// 【线程/不变量】任一时刻最多 1 个 Leader 持有 SSE；leader_bye 接管引入随机抖动防多标签建连风暴。
// 【修改验证入口】执行 node --test admin-console/warroom/test_warroom.mjs 验证单 SSE 复用与抖动接管。

export const CHANNEL_NAME = 'l121-warroom-sse-v1';

const DEFAULT_FAILOVER_MIN_MS = 80;
const DEFAULT_FAILOVER_MAX_MS = 320;

export class L121SseMesh {
  constructor(options) {
    this.tabId = options.tabId;
    this.BroadcastChannelImpl = options.BroadcastChannelImpl;
    this.now = options.now || (() => Date.now());
    this.rng = options.random || Math.random;
    this.heartbeatMs = options.heartbeatMs ?? 2000;
    this.leaseTimeoutMs = options.leaseTimeoutMs ?? 6000;
    this.electionDelayMs = options.electionDelayMs ?? 120;
    this.failoverMinMs = options.failoverMinMs ?? DEFAULT_FAILOVER_MIN_MS;
    this.failoverMaxMs = options.failoverMaxMs ?? DEFAULT_FAILOVER_MAX_MS;
    this.onBecomeLeader = options.onBecomeLeader;
    this.onBecomeFollower = options.onBecomeFollower;
    this.onStepDown = options.onStepDown;
    this.onFrame = options.onFrame;
    this.onStatus = options.onStatus;
    this.getStatus = options.getStatus;
    this.channel = null;
    this.role = 'STANDALONE';
    this.leaderId = null;
    this.lastLeaderBeat = 0;
    this.heartbeatTimer = null;
    this.leaseTimer = null;
    this.failoverTimer = null;
    this.active = false;
  }

  async start() {
    this.active = true;
    if (!this.BroadcastChannelImpl) {
      this.role = 'STANDALONE';
      this.onBecomeLeader('STANDALONE');
      return;
    }
    this.channel = new this.BroadcastChannelImpl(CHANNEL_NAME);
    this.channel.onmessage = (evt) => this._onMessage(evt.data);
    this.post({ type: 'hello', tabId: this.tabId, ts: this.now() });
    await new Promise((resolve) => setTimeout(resolve, this.electionDelayMs));
    if (!this.active) {
      return;
    }
    if (this.leaderId && this.leaderId !== this.tabId) {
      this._enterFollower(this.leaderId);
      return;
    }
    this._enterLeader();
  }

  stop() {
    const wasLeader = this.role === 'LEADER';
    this.active = false;
    this._clearTimers();
    if (this.channel) {
      if (wasLeader) {
        this.post({ type: 'leader_bye', tabId: this.tabId });
      }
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

  _onMessage(msg) {
    if (!msg || msg.tabId === this.tabId || !this.active) {
      return;
    }
    if (msg.type === 'hello' && this.role === 'LEADER') {
      this._sendHeartbeat();
      return;
    }
    if (msg.type === 'heartbeat' || msg.type === 'leader_claim') {
      this._handleLeaderSignal(msg);
      return;
    }
    if (msg.type === 'sse_frame' && this.role === 'FOLLOWER') {
      this.onFrame(msg.payload, msg.frameCount);
      return;
    }
    if (msg.type === 'status_sync' && this.role === 'FOLLOWER') {
      this.onStatus(msg.status, msg.statusDetail);
      return;
    }
    if (msg.type === 'leader_bye' && this.role === 'FOLLOWER') {
      this._scheduleJitteredFailover();
    }
  }

  _scheduleJitteredFailover() {
    this.leaderId = null;
    if (this.failoverTimer !== null) {
      clearTimeout(this.failoverTimer);
      this.failoverTimer = null;
    }
    const span = Math.max(0, this.failoverMaxMs - this.failoverMinMs);
    const delayMs = this.failoverMinMs + Math.floor(this.rng() * (span + 1));
    this.failoverTimer = setTimeout(() => {
      this.failoverTimer = null;
      if (!this.active || this.role !== 'FOLLOWER' || this.leaderId !== null) {
        return;
      }
      this._enterLeader();
    }, delayMs);
  }

  _handleLeaderSignal(msg) {
    const incomingId = msg.leaderId || msg.tabId;
    if (this.failoverTimer !== null) {
      clearTimeout(this.failoverTimer);
      this.failoverTimer = null;
    }
    if (this.role === 'LEADER' && incomingId < this.tabId) {
      this._clearTimers();
      this.onStepDown();
      this._enterFollower(incomingId);
      return;
    }
    if (this.role !== 'LEADER') {
      this.leaderId = incomingId;
      this.lastLeaderBeat = this.now();
      this.role = 'FOLLOWER';
    }
  }

  _enterLeader() {
    this.role = 'LEADER';
    this.leaderId = this.tabId;
    this._clearTimers();
    this.post({ type: 'leader_claim', tabId: this.tabId, leaderId: this.tabId });
    this._sendHeartbeat();
    this.heartbeatTimer = setInterval(() => this._sendHeartbeat(), this.heartbeatMs);
    this.onBecomeLeader('LEADER');
  }

  _enterFollower(leaderId) {
    this.role = 'FOLLOWER';
    this.leaderId = leaderId;
    this.lastLeaderBeat = this.now();
    this._clearTimers();
    this.onBecomeFollower(leaderId);
    const checkMs = Math.max(200, Math.floor(this.heartbeatMs / 2));
    this.leaseTimer = setInterval(() => {
      if (!this.active || this.role !== 'FOLLOWER') {
        return;
      }
      if (this.now() - this.lastLeaderBeat > this.leaseTimeoutMs) {
        this._scheduleJitteredFailover();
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

  _clearTimers() {
    if (this.heartbeatTimer !== null) {
      clearInterval(this.heartbeatTimer);
      this.heartbeatTimer = null;
    }
    if (this.leaseTimer !== null) {
      clearInterval(this.leaseTimer);
      this.leaseTimer = null;
    }
    if (this.failoverTimer !== null) {
      clearTimeout(this.failoverTimer);
      this.failoverTimer = null;
    }
  }
}
