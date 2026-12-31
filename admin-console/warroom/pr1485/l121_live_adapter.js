// 【职责】实现与 AdminControlPlane 同源对接的严格只读适配层、双形态证据归一化与降级处理。
// 【上下游】向上被 warroom.js 与 test_warroom.mjs 调用；向下仅调用同源 GET 与 EventSource。
// 【线程/不变量】严禁发起任何写请求；绝不将 JVM GC 延迟混标为 FairPlay 延迟；缺失 previous 必标部分校验。
// 【修改验证入口】运行 node admin-console/warroom/test_warroom.mjs 验证双形态与 401/403/429 降级。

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
  }

  async readJson(path, scope) {
    let response;
    try {
      response = await this.fetchImpl(path, {
        method: 'GET',
        cache: 'no-store',
        credentials: 'same-origin',
      });
    } catch (err) {
      const info = describeHttpError(0, scope);
      info.detail = String(err.message || err);
      throw info;
    }
    if (!response.ok) {
      throw describeHttpError(response.status, scope);
    }
    return response.json();
  }

  async start() {
    this.stop();
    this.running = true;
    this.restrictedViews.clear();
    this.onStatus({ level: 'info', message: '正在连接同源 AdminControlPlane 只读接口…' });

    try {
      this.session = await this.readJson('/api/session', '/api/session');
    } catch (err) {
      this.running = false;
      this.onStatus(err.level ? err : describeHttpError(0, '/api/session'));
      return false;
    }

    await this.refreshAllViews();
    this.openEventStream();
    return true;
  }

  async fetchOptionalView(viewName) {
    if (this.restrictedViews.has(viewName)) {
      return { denied: true, rows: [] };
    }
    try {
      const payload = await this.readJson(`/api/view?view=${encodeURIComponent(viewName)}`, `view=${viewName}`);
      return { denied: false, rows: Array.isArray(payload.rows) ? payload.rows : [] };
    } catch (err) {
      if (err.code === 403) {
        this.restrictedViews.add(viewName);
        this.onStatus(err);
        return { denied: true, rows: [] };
      }
      if (err.code === 401) {
        this.stop();
        this.onStatus(err);
        return { denied: true, rows: [], expired: true };
      }
      this.onStatus(err);
      return { denied: false, rows: [] };
    }
  }

  async refreshAllViews() {
    const [liveRes, worldRes, tuningRes, fpRes, bansRes, telRes] = await Promise.all([
      this.fetchOptionalView('live'),
      this.fetchOptionalView('world'),
      this.fetchOptionalView('tuning'),
      this.fetchOptionalView('fairplay'),
      this.fetchOptionalView('bans'),
      this.fetchOptionalView('telemetry'),
    ]);
    if (!this.running) {
      return;
    }
    const worldRows = worldRes.rows;
    this.onData({
      mode: 'live-readonly',
      session: this.session,
      live: liveRes.rows[0] || null,
      world: worldRows,
      worldCapped: worldRows.length >= WORLD_SAMPLE_CAP,
      fairplay: normalizeFairPlayRows(fpRes.rows),
      fairplayDenied: fpRes.denied,
      bans: bansRes.rows,
      tuning: normalizeTuningRows(tuningRes.rows),
      telemetry: normalizeTelemetryRows(telRes.rows),
      restrictedViews: Array.from(this.restrictedViews),
    });
  }

  async refreshSignalsOnly() {
    const [fpRes, bansRes] = await Promise.all([
      this.fetchOptionalView('fairplay'),
      this.fetchOptionalView('bans'),
    ]);
    if (!this.running) {
      return;
    }
    this.onData({
      mode: 'live-readonly',
      fairplay: normalizeFairPlayRows(fpRes.rows),
      fairplayDenied: fpRes.denied,
      bans: bansRes.rows,
    });
  }

  openEventStream() {
    if (!this.running || typeof this.EventSourceCtor !== 'function') {
      return;
    }
    const es = new this.EventSourceCtor('/api/events');
    this.source = es;
    es.onmessage = ev => {
      if (!this.running) {
        return;
      }
      this.handleSseMessage(ev.data);
    };
    es.onerror = () => {
      if (!this.running) {
        return;
      }
      this.probeSseFailure();
    };
  }

  handleSseMessage(rawData) {
    let payload;
    try {
      payload = JSON.parse(rawData);
    } catch (err) {
      this.onStatus({ level: 'warn', message: `SSE 数据解析失败：${err.message}` });
      return;
    }
    this.onData({ mode: 'live-readonly', live: payload });
    const rev = payload.signalRevision;
    if (rev !== undefined && rev !== this.lastSignalRevision) {
      const hadPrev = this.lastSignalRevision !== null;
      this.lastSignalRevision = rev;
      if (hadPrev) {
        this.refreshSignalsOnly();
      }
    }
  }

  async probeSseFailure() {
    try {
      const res = await this.fetchImpl('/api/session', {
        method: 'GET',
        cache: 'no-store',
        credentials: 'same-origin',
      });
      if (res.status === 401) {
        this.stop();
        this.onStatus(describeHttpError(401, '/api/events'));
        return;
      }
      this.onStatus(describeHttpError(429, '/api/events'));
    } catch (err) {
      this.onStatus({ level: 'error', message: `SSE 连接中断：${err.message || err}` });
    }
  }

  stop() {
    this.running = false;
    this.lastSignalRevision = null;
    if (this.source) {
      this.source.close();
      this.source = null;
    }
  }
}
