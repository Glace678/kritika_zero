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

const HEX_64_RE = /^[0-9a-f]{64}$/i;

function formatJavaInt(value) {
  if (typeof value === 'boolean' || value === null || value === undefined || value === '') {
    return null;
  }
  const num = Number(value);
  if (!Number.isFinite(num) || !Number.isInteger(num)) {
    return null;
  }
  return String(num);
}

// 基线对齐：server-source/.../AdminSupport.java:L30-L64 (c76e293b7)
// 非有限值（NaN/Infinity）与非法类型返回 null，由调用方按 fail-closed 拦截。
function formatJavaDouble(value) {
  if (typeof value === 'boolean' || value === null || value === undefined || value === '') {
    return null;
  }
  const num = Number(value);
  if (!Number.isFinite(num)) {
    return null;
  }
  if (Object.is(num, -0)) {
    return '-0.0';
  }
  if (num === 0) {
    return '0.0';
  }
  const abs = Math.abs(num);
  if (abs >= 1e7 || abs < 1e-3) {
    const [mantissa, exponent] = num.toExponential().split('e');
    const fixedMantissa = mantissa.includes('.') ? mantissa : `${mantissa}.0`;
    const fixedExp = exponent.startsWith('+') ? exponent.slice(1) : exponent;
    return `${fixedMantissa}E${fixedExp}`;
  }
  return Number.isInteger(num) ? `${num}.0` : String(num);
}

function escapeJavaJsonString(value) {
  if (value === null || value === undefined) {
    return 'null';
  }
  const text = String(value);
  let out = '"';
  for (let i = 0; i < text.length; i += 1) {
    const ch = text[i];
    const code = text.charCodeAt(i);
    if (ch === '"' || ch === '\\') {
      out += `\\${ch}`;
    } else if (code < 0x20 || ch === '<' || ch === '>' || ch === '&') {
      out += `\\u${code.toString(16).padStart(4, '0')}`;
    } else {
      out += ch;
    }
  }
  return `${out}"`;
}

// 严格按 SessionObservations.java:L33-L42 9 键顺序与 AdminSupport.java:L30-L64 规则序列化。
export function serializeSessionObservationJavaJson(entry) {
  if (!entry || typeof entry !== 'object') {
    return null;
  }
  const id = formatJavaInt(entry.id);
  const at = formatJavaInt(entry.at);
  const owner = formatJavaInt(entry.owner);
  const observed = formatJavaDouble(entry.observed);
  const allowance = formatJavaDouble(entry.allowance);
  const score = formatJavaDouble(entry.score);
  if (id === null || at === null || owner === null || observed === null || allowance === null || score === null) {
    return null;
  }
  return `{"id":${id},"at":${at},"owner":${owner},"category":${escapeJavaJsonString(entry.category)},"observed":${observed},"allowance":${allowance},"verdict":${escapeJavaJsonString(entry.verdict)},"score":${score},"previous":${escapeJavaJsonString(entry.previous)}}`;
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

async function computeEvidenceDigestMatch(entry, expectedDigest) {
  const javaCanonical = serializeSessionObservationJavaJson(entry);
  if (javaCanonical === null) {
    return { exactMatch: false, computedDigest: null };
  }
  const javaDigest = await sha256Hex(javaCanonical);
  if (javaDigest === expectedDigest) {
    return { exactMatch: true, computedDigest: javaDigest };
  }
  const jsCanonical = JSON.stringify({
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
  const jsDigest = await sha256Hex(jsCanonical);
  if (jsDigest === expectedDigest) {
    return { exactMatch: true, computedDigest: jsDigest };
  }
  return { exactMatch: false, computedDigest: javaDigest };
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
  if (typeof entry.digest !== 'string' || !HEX_64_RE.test(entry.digest)) {
    return {
      status: 'DIGEST_INVALID',
      verified: false,
      label: '摘要缺失或格式非法（非 64 位 SHA-256 十六进制串，已阻断信任）',
      computedDigest: null,
    };
  }
  if (!globalThis.crypto || !globalThis.crypto.subtle || typeof TextEncoder === 'undefined') {
    return {
      status: 'CRYPTO_UNAVAILABLE',
      verified: false,
      label: '当前运行环境不支持 WebCrypto SHA-256（fail-closed 拒绝放行）',
      computedDigest: null,
    };
  }

  const expectedDigest = entry.digest.toLowerCase();
  const { exactMatch, computedDigest } = await computeEvidenceDigestMatch(entry, expectedDigest);
  if (!exactMatch) {
    return {
      status: 'TAMPERED_DIGEST',
      verified: false,
      label: '摘要校验失败（载荷或摘要疑似被篡改，已 fail-closed 拦截）',
      computedDigest,
    };
  }

  const prevLower = entry.previous.toLowerCase();
  const prevMatch = Array.isArray(allEntries)
    ? allEntries.find(item => item && typeof item.digest === 'string' && item.digest.toLowerCase() === prevLower)
    : null;
  const linkageOk = /^0{64}$/.test(prevLower) || Boolean(prevMatch);

  if (linkageOk) {
    return {
      status: 'VERIFIED_SHA256',
      verified: true,
      label: 'WebCrypto SHA-256 与前序链连续性校验通过',
      computedDigest,
    };
  }
  return {
    status: 'CHAIN_GAP',
    verified: false,
    label: '本条 SHA-256 合法但前序不在当前窗口内（窗口截断或链断裂）',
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
