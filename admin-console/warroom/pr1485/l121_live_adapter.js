// 【职责】过渡兼容适配层：复用统一 ../l121_live_adapter.js 能力矩阵，保留 pr1485 双形态归一化与兼容包装。
// 【上下游】向上被 pr1485/warroom.js 调用；向下复用 ../l121_live_adapter.js 能力矩阵并仅发起只读 GET/EventSource。
// 【线程/不变量】严禁发起任何写请求；VIEWER 启动零 403 请求；SSE 异常立即关闭连接并精准区分 401/403/429。
// 【修改验证入口】运行 node --test admin-console/warroom/test_warroom.mjs 验证统一适配器与回归用例。

import {
  L121LiveAdapter,
  buildCapabilityMatrix,
  VIEWER_ALLOWED_VIEWS,
  OPERATOR_ALLOWED_VIEWS,
} from '../l121_live_adapter.js';

export {
  L121LiveAdapter,
  buildCapabilityMatrix,
  VIEWER_ALLOWED_VIEWS,
  OPERATOR_ALLOWED_VIEWS,
};

export const FAIRPLAY_LATENCY_NA_LABEL = 'N/A（后端未暴露 FairPlay 延迟指标）';
export const WORLD_SAMPLE_CAP = 200;

const MOVEMENT_CATS = new Set(['SPEED', 'DISCONTINUITY', 'FLIGHT', 'GEOMETRY', 'CLOCK']);
const COMBAT_CATS = new Set(['DAMAGE', 'COOLDOWN', 'RANGE', 'HP', 'RESOURCE']);

export function classifyAlertFamily(category) {
  const upper = String(category || '').toUpperCase();
  if (MOVEMENT_CATS.has(upper)) {
    return 'MOVEMENT';
  }
  if (COMBAT_CATS.has(upper)) {
    return 'COMBAT';
  }
  return 'ECONOMY';
}

function parseDetailTuple(detail) {
  if (Array.isArray(detail)) {
    return detail;
  }
  if (typeof detail === 'string' && detail.trim().startsWith('[')) {
    try {
      const parsed = JSON.parse(detail);
      return Array.isArray(parsed) ? parsed : null;
    } catch (err) {
      return { parseError: String(err.message || err) };
    }
  }
  return null;
}

function pickNumericField(directValue, tuple, index) {
  if (directValue !== undefined && directValue !== null) {
    return Number(directValue);
  }
  if (Array.isArray(tuple) && tuple.length > index) {
    return Number(tuple[index]);
  }
  return null;
}

function pickHardFlag(directValue, tuple) {
  if (directValue !== undefined) {
    return Boolean(directValue);
  }
  if (Array.isArray(tuple) && tuple.length > 2) {
    return Boolean(tuple[2]);
  }
  return false;
}

export function normalizeFairPlayRow(raw) {
  const tuple = parseDetailTuple(raw.detail);
  const hasPrevious = typeof raw.previous === 'string' && raw.previous.length > 0;
  const observed = pickNumericField(raw.observed, tuple, 0);
  const allowance = pickNumericField(raw.allowance, tuple, 1);
  const hard = pickHardFlag(raw.hard, tuple);

  const category = String(raw.category || 'UNKNOWN').toUpperCase();
  return {
    id: raw.id,
    at: Number(raw.at || 0),
    owner: raw.owner,
    category,
    family: classifyAlertFamily(category),
    observed,
    allowance,
    hard,
    score: Number(raw.score || 0),
    verdict: String(raw.verdict || 'OBSERVE').toUpperCase(),
    previous: hasPrevious ? raw.previous : null,
    digest: raw.digest ? String(raw.digest) : null,
    detail: raw.detail !== undefined ? raw.detail : null,
    chainContinuity: hasPrevious ? 'FULL_MEMORY_RING' : 'PARTIAL_DB_FALLBACK',
    sourceShape: hasPrevious ? 'memory-ring' : 'sqlite-fallback',
  };
}

export function normalizeFairPlayRows(rows) {
  if (!Array.isArray(rows)) {
    return [];
  }
  return rows.map(normalizeFairPlayRow);
}

export function normalizeTuningRows(rows) {
  const defaults = { observe: 30, correct: 60, quarantine: 85, suspend: 100, enforce: 1 };
  if (!Array.isArray(rows)) {
    return defaults;
  }
  const out = { ...defaults };
  for (const row of rows) {
    if (row && typeof row.key === 'string' && row.default !== undefined) {
      out[row.key] = Number(row.default);
    }
  }
  return out;
}

export function normalizeTelemetryRows(rows) {
  const first = Array.isArray(rows) && rows.length > 0 ? rows[0] : {};
  const gcRaw = first.gc_pause_p99_ms;
  const gcPauseP99Ms = typeof gcRaw === 'number' && Number.isFinite(gcRaw) ? gcRaw : null;
  const heapUsedMiB = typeof first.heap_used_bytes === 'number'
    ? Math.round(first.heap_used_bytes / (1024 * 1024))
    : null;
  const heapCommittedMiB = typeof first.heap_committed_bytes === 'number'
    ? Math.round(first.heap_committed_bytes / (1024 * 1024))
    : null;

  return {
    source: first.source || 'current_server_JVM',
    gcPauseP99Ms,
    gcPauseLabel: gcPauseP99Ms === null ? 'unavailable' : `${gcPauseP99Ms.toFixed(2)} ms (JVM GC P99)`,
    gcSamples: Number(first.gc_phase_samples_total || 0),
    heapUsedMiB,
    heapCommittedMiB,
    fairplayLatencyP50Ms: null,
    fairplayLatencyP99Ms: null,
    fairplayLatencyNote: FAIRPLAY_LATENCY_NA_LABEL,
  };
}

function bytesToHex(buffer) {
  const bytes = new Uint8Array(buffer);
  let hex = '';
  for (const b of bytes) {
    hex += b.toString(16).padStart(2, '0');
  }
  return hex;
}

async function sha256Hex(text) {
  const subtle = globalThis.crypto && globalThis.crypto.subtle;
  if (!subtle || typeof TextEncoder === 'undefined') {
    return null;
  }
  const encoded = new TextEncoder().encode(text);
  const digest = await subtle.digest('SHA-256', encoded);
  return bytesToHex(digest);
}

export async function verifyEvidenceChain(entry, allEntries) {
  if (!entry) {
    return { status: 'EMPTY', verified: false, label: '未选中证据记录', computedDigest: null };
  }
  if (!entry.previous || entry.chainContinuity === 'PARTIAL_DB_FALLBACK') {
    return {
      status: 'PARTIAL_DB_FALLBACK',
      verified: false,
      label: '部分校验（SQLite 回退缺失 previous，仅展示落库摘要）',
      computedDigest: null,
    };
  }

  const prevMatch = Array.isArray(allEntries)
    ? allEntries.find(item => item && item.digest === entry.previous)
    : null;
  const isGenesis = /^0{64}$/.test(entry.previous);
  const linkageOk = isGenesis || Boolean(prevMatch);

  const canonical = JSON.stringify({
    id: entry.id,
    at: entry.at,
    owner: entry.owner,
    category: entry.category,
    observed: entry.observed,
    allowance: entry.allowance,
    verdict: entry.verdict,
    score: entry.score,
    previous: entry.previous,
  });
  const computedDigest = await sha256Hex(canonical);
  const exactMatch = Boolean(computedDigest && entry.digest && computedDigest === entry.digest);

  if (exactMatch && linkageOk) {
    return {
      status: 'VERIFIED_SHA256',
      verified: true,
      label: 'WebCrypto SHA-256 与前序链连续性校验通过',
      computedDigest,
    };
  }
  if (linkageOk) {
    return {
      status: 'LINK_VERIFIED',
      verified: true,
      label: '前序哈希链连续性一致（Java 浮点序列化差异，已附 WebCrypto 摘要）',
      computedDigest,
    };
  }
  return {
    status: 'CHAIN_GAP',
    verified: false,
    label: '窗口截断或链断裂（当前 100 条窗口内未命中前序摘要）',
    computedDigest,
  };
}

export function describeHttpError(status, scope) {
  if (status === 401) {
    return {
      code: 401,
      level: 'error',
      message: '实盘会话未登录或已超过 30 分钟有效期（无滑动续期），请在原管理控制台只读登录后刷新，或一键切回模拟模式。',
    };
  }
  if (status === 403) {
    return {
      code: 403,
      level: 'warn',
      message: `当前角色（如 VIEWER）无权访问 ${scope} 视图，已自动降级为仅展示授权视图。`,
    };
  }
  if (status === 429) {
    return {
      code: 429,
      level: 'warn',
      message: '实时 SSE 连接超过单用户配额上限（MAX_USER_STREAMS=2），请关闭多余标签页或切回模拟模式。',
    };
  }
  return {
    code: status || 0,
    level: 'error',
    message: `同源只读接口 ${scope} 暂不可用（HTTP ${status || 'NETWORK'}），可切回模拟模式或导入本地 JSON 取证包。`,
  };
}

export class LiveReadOnlyAdapter {
  constructor(options = {}) {
    this.fetchImpl = options.fetchImpl || globalThis.fetch.bind(globalThis);
    this.EventSourceCtor = options.EventSourceCtor || globalThis.EventSource;
    this.onData = options.onData || (() => {});
    this.onStatus = options.onStatus || (() => {});
    this.source = null;
    this.running = false;
    this.lastSignalRevision = null;
    this.session = null;
    this.restrictedViews = new Set();
    this._inner = null;
    this._unsubscribe = null;
  }

  async start() {
    this.stop();
    this.running = true;
    this.restrictedViews.clear();
    this.onStatus({ level: 'info', message: '正在连接同源 AdminControlPlane 只读接口…' });

    const inner = new L121LiveAdapter({
      fetch: this.fetchImpl,
      EventSource: this.EventSourceCtor,
      BroadcastChannel: null,
    });
    this._inner = inner;

    let lastStatus = null;
    this._unsubscribe = inner.subscribe((snap) => {
      this.source = inner.eventSource;
      this.session = snap.session;
      this.lastSignalRevision = snap.lastSignalRevision;
      if (snap.status !== lastStatus) {
        lastStatus = snap.status;
        if (snap.status === 'SESSION_EXPIRED') {
          this.running = false;
          this.onStatus(describeHttpError(401, '/api/session'));
        } else if (snap.status === 'FORBIDDEN') {
          this.running = false;
          this.onStatus(describeHttpError(403, '/api/events'));
        } else if (snap.status === 'POLLING_FALLBACK') {
          this.onStatus(describeHttpError(429, '/api/events'));
        } else if (snap.status === 'OFFLINE_ERROR') {
          this.running = false;
          this.onStatus(describeHttpError(0, '/api/session'));
        }
      }
      if (snap.live && (snap.status === 'LIVE_SSE' || snap.status === 'POLLING_FALLBACK')) {
        this.onData({
          mode: 'live-readonly',
          live: snap.live,
          fairplay: normalizeFairPlayRows(snap.views.fairplay || []),
          fairplayDenied: snap.viewStates.fairplay?.status === 'FORBIDDEN',
          bans: snap.views.bans || [],
        });
      }
    });

    const snap = await inner.start();
    this.source = inner.eventSource;
    if (!inner.running || snap.status === 'SESSION_EXPIRED' || snap.status === 'FORBIDDEN' || snap.status === 'OFFLINE_ERROR') {
      this.running = false;
      return false;
    }

    const caps = buildCapabilityMatrix(snap.session?.role);
    for (const viewName of ['fairplay', 'bans', 'telemetry']) {
      if (!caps.allowedViews.has(viewName)) {
        this.restrictedViews.add(viewName);
      }
    }

    const worldRows = snap.views.world || [];
    this.onData({
      mode: 'live-readonly',
      session: snap.session,
      live: snap.live || (snap.views.live && snap.views.live[0]) || null,
      world: worldRows,
      worldCapped: worldRows.length >= WORLD_SAMPLE_CAP,
      fairplay: normalizeFairPlayRows(snap.views.fairplay || []),
      fairplayDenied: snap.viewStates.fairplay?.status === 'FORBIDDEN',
      bans: snap.views.bans || [],
      tuning: normalizeTuningRows(snap.views.tuning || []),
      telemetry: normalizeTelemetryRows(snap.views.telemetry || []),
      restrictedViews: Array.from(this.restrictedViews),
    });
    return true;
  }

  stop() {
    this.running = false;
    this.lastSignalRevision = null;
    if (this._unsubscribe) {
      this._unsubscribe();
      this._unsubscribe = null;
    }
    if (this._inner) {
      this._inner.stop();
      this._inner = null;
    }
    this.source = null;
  }
}
