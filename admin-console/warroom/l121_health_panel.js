// 【职责】计算并安全渲染 FairPlay 策略健康度面板，严格隔离后端触发延迟与前端 SSE 观测延迟。
// 【上下游】接收归一化证据流、tuning/policySnapshot 与 ReviewFamily.Report，输出结构化面板状态与安全 DOM。
// 【不变量】实盘缺失 detectLatencyMs 时必须显式标注 N/A（实盘未上报），严禁将 JVM GC 暂停指标混入反外挂延迟。
// 【修改指南】新增战区分类或 Grade 枚举时须与 Signal.Kind 和 FairPlayEnforcementEngine.Grade 保持同步。

export const LIVE_LATENCY_NA_TEXT = 'N/A（实盘未上报）';
export const LIVE_LATENCY_TOOLTIP =
  '实盘 FairPlayEnforcementEngine 与 FairPlayReportBridge 未采集触发延迟分位，此处严格隔离，不以 JVM GC 暂停或前端渲染耗时替代。';
export const LIVE_REVIEW_UNAVAILABLE_TEXT =
  '未暴露 HTTP 视图（仅游戏内 /gm audit 可用，支持导入离线取证包查看）';

export const GRADES = Object.freeze([
  'PASS',
  'OBSERVE',
  'CORRECT',
  'QUARANTINE',
  'AUTO_SUSPEND',
]);

export const DEFAULT_POLICY = Object.freeze({
  watch: 30,
  correct: 60,
  quarantine: 85,
  suspend: 100,
  halfLifeMs: 30000,
});

const MOVEMENT_KINDS = new Set(['SPEED', 'DISCONTINUITY', 'FLIGHT', 'GEOMETRY', 'CLOCK']);
const COMBAT_KINDS = new Set(['DAMAGE', 'COOLDOWN', 'RANGE', 'HP', 'RESOURCE']);
const ECONOMY_KINDS = new Set(['DUPLICATE_OID', 'CURRENCY', 'PHASE', 'SEQUENCE', 'RATE']);

/** 最近秩分位算法，与 RuntimeTelemetry.java:L107 口径一致。 */
export function computePercentile(samples, percentile) {
  const valid = samples.filter((v) => typeof v === 'number' && Number.isFinite(v) && v >= 0);
  if (valid.length === 0) {
    return null;
  }
  const sorted = [...valid].sort((a, b) => a - b);
  const rank = Math.ceil((percentile / 100) * sorted.length) - 1;
  const clamped = Math.max(0, Math.min(sorted.length - 1, rank));
  return sorted[clamped];
}

/** 256 帧环形缓冲区，记录前端 SSE 帧到达至 DOM/Canvas 提交耗时。 */
export class SseRenderLatencyTracker {
  constructor(capacity = 256) {
    this.capacity = Math.max(1, capacity);
    this.buffer = new Array(this.capacity);
    this.cursor = 0;
    this.count = 0;
  }

  record(durationMs) {
    if (typeof durationMs !== 'number' || !Number.isFinite(durationMs) || durationMs < 0) {
      return;
    }
    this.buffer[this.cursor] = durationMs;
    this.cursor = (this.cursor + 1) % this.capacity;
    if (this.count < this.capacity) {
      this.count += 1;
    }
  }

  measure(arrivalTimestamp, commitTimestamp) {
    const end = typeof commitTimestamp === 'number' ? commitTimestamp : performance.now();
    const delta = end - arrivalTimestamp;
    if (Number.isFinite(delta) && delta >= 0) {
      this.record(delta);
    }
    return delta;
  }

  snapshot() {
    const values = this.buffer.slice(0, this.count);
    const p50Ms = computePercentile(values, 50);
    const p99Ms = computePercentile(values, 99);
    return {
      sampleCount: this.count,
      capacity: this.capacity,
      p50Ms,
      p99Ms,
      p50Text: p50Ms === null ? '待采样' : `${p50Ms.toFixed(2)} ms`,
      p99Text: p99Ms === null ? '待采样' : `${p99Ms.toFixed(2)} ms`,
    };
  }

  reset() {
    this.cursor = 0;
    this.count = 0;
  }
}

/** 将 Signal.Kind 归入 4 大战区分类。 */
export function classifyTheater(category) {
  if (MOVEMENT_KINDS.has(category)) {
    return 'movement';
  }
  if (COMBAT_KINDS.has(category)) {
    return 'combat';
  }
  if (ECONOMY_KINDS.has(category)) {
    return 'economy';
  }
  return 'other';
}

function parseFiniteThreshold(raw) {
  if (raw === null || raw === undefined || raw === '') {
    return null;
  }
  const val = Number(raw);
  return Number.isFinite(val) ? val : null;
}

function resolvePolicyScale(policySnapshot, tuningRows) {
  const scale = { ...DEFAULT_POLICY };
  if (Array.isArray(tuningRows)) {
    let observeApplied = false;
    for (const row of tuningRows) {
      if (!row || typeof row.key !== 'string') {
        continue;
      }
      const val = parseFiniteThreshold(row.default);
      if (val === null) {
        continue;
      }
      if (row.key.endsWith('observe')) {
        scale.watch = val;
        observeApplied = true;
      } else if (row.key.endsWith('watch') && !observeApplied) {
        scale.watch = val;
      } else if (row.key.endsWith('correct')) {
        scale.correct = val;
      } else if (row.key.endsWith('quarantine')) {
        scale.quarantine = val;
      } else if (row.key.endsWith('suspend')) {
        scale.suspend = val;
      }
    }
  }
  if (policySnapshot && typeof policySnapshot === 'object') {
    const explicitWatch = parseFiniteThreshold(policySnapshot.watch);
    const snapshotObserve = parseFiniteThreshold(policySnapshot.observe);
    if ((explicitWatch === null || explicitWatch <= 0) && snapshotObserve !== null && snapshotObserve > 0) {
      scale.watch = snapshotObserve;
    }
    for (const key of ['watch', 'correct', 'quarantine', 'suspend', 'halfLifeMs']) {
      const val = parseFiniteThreshold(policySnapshot[key]);
      if (val !== null && val > 0) {
        scale[key] = val;
      }
    }
  }
  return scale;
}

function aggregateRecords(records) {
  const gradeCounts = { PASS: 0, OBSERVE: 0, CORRECT: 0, QUARANTINE: 0, AUTO_SUSPEND: 0 };
  const theaterCounts = { movement: 0, combat: 0, economy: 0, other: 0 };
  const latencySamples = [];

  for (const rec of records) {
    if (Object.hasOwn(gradeCounts, rec.verdict)) {
      gradeCounts[rec.verdict] += 1;
    }
    const theater = classifyTheater(rec.category);
    theaterCounts[theater] += 1;
    if (typeof rec.detectLatencyMs === 'number' && Number.isFinite(rec.detectLatencyMs) && rec.detectLatencyMs >= 0) {
      latencySamples.push(rec.detectLatencyMs);
    }
  }
  return { gradeCounts, theaterCounts, latencySamples };
}

function normalizeReviewReport(reviewReport) {
  if (!reviewReport || typeof reviewReport !== 'object') {
    return {
      available: false,
      note: LIVE_REVIEW_UNAVAILABLE_TEXT,
      metrics: null,
    };
  }
  const fields = ['streams', 'tested', 'observed', 'bh', 'by', 'reviewStreams'];
  const metrics = {};
  for (const key of fields) {
    const val = Number(reviewReport[key]);
    if (!Number.isFinite(val)) {
      return {
        available: false,
        note: LIVE_REVIEW_UNAVAILABLE_TEXT,
        metrics: null,
      };
    }
    metrics[key] = val;
  }
  return {
    available: true,
    note: '匿名序贯复核统计（ReviewFamily.Report，非处分建议）',
    metrics,
  };
}

/**
 * 计算 FairPlay 策略健康度面板状态。
 * 注意：故意不读取任何 telemetrySnapshot 中的 JVM GC 暂停字段，彻底杜绝指标混绑。
 */
export function computeHealthPanelState({
  records = [],
  tuningRows = [],
  policySnapshot = null,
  reviewReport = null,
  sseLatencyStats = null,
  mode = 'live',
} = {}) {
  const safeRecords = Array.isArray(records) ? records : [];
  const { gradeCounts, theaterCounts, latencySamples } = aggregateRecords(safeRecords);
  const p50 = computePercentile(latencySamples, 50);
  const p99 = computePercentile(latencySamples, 99);
  const hasBackendLatency = p50 !== null && p99 !== null;

  const sse = sseLatencyStats ?? {
    sampleCount: 0,
    capacity: 256,
    p50Ms: null,
    p99Ms: null,
    p50Text: '待采样',
    p99Text: '待采样',
  };

  return {
    mode,
    totalRecords: safeRecords.length,
    backendLatencyAvailable: hasBackendLatency,
    backendLatencySampleCount: latencySamples.length,
    backendLatencyP50Ms: p50,
    backendLatencyP99Ms: p99,
    backendLatencyP50Text: hasBackendLatency ? `${p50.toFixed(2)} ms` : LIVE_LATENCY_NA_TEXT,
    backendLatencyP99Text: hasBackendLatency ? `${p99.toFixed(2)} ms` : LIVE_LATENCY_NA_TEXT,
    backendLatencyTooltip: hasBackendLatency
      ? `基于 ${latencySamples.length} 条含 detectLatencyMs 样本计算（最近秩分位）`
      : LIVE_LATENCY_TOOLTIP,
    sseRenderLatency: sse,
    gradeCounts,
    theaterCounts,
    policyScale: resolvePolicyScale(policySnapshot, tuningRows),
    reviewFamily: normalizeReviewReport(reviewReport),
  };
}

function makeEl(doc, tag, text, className) {
  const node = doc.createElement(tag);
  if (text !== null && text !== undefined) {
    node.textContent = String(text);
  }
  if (className) {
    node.className = className;
  }
  return node;
}

function buildLatencySection(doc, state) {
  const section = makeEl(doc, 'section', null, 'wr-latency-grid');

  const backendCard = makeEl(doc, 'div', null, 'wr-card wr-backend-latency');
  backendCard.setAttribute('title', state.backendLatencyTooltip);
  backendCard.append(
    makeEl(doc, 'div', '后端触发延迟（FairPlay 引擎）', 'wr-card-title'),
    makeEl(doc, 'div', `P50: ${state.backendLatencyP50Text}`, 'wr-metric-line'),
    makeEl(doc, 'div', `P99: ${state.backendLatencyP99Text}`, 'wr-metric-line'),
    makeEl(doc, 'div', state.backendLatencyTooltip, 'wr-card-note'),
  );

  const sseCard = makeEl(doc, 'div', null, 'wr-card wr-sse-latency');
  sseCard.append(
    makeEl(doc, 'div', '前端观测延迟（SSE-to-Render）', 'wr-card-title'),
    makeEl(doc, 'div', `P50: ${state.sseRenderLatency.p50Text}`, 'wr-metric-line'),
    makeEl(doc, 'div', `P99: ${state.sseRenderLatency.p99Text}`, 'wr-metric-line'),
    makeEl(
      doc,
      'div',
      `环形缓冲 ${state.sseRenderLatency.sampleCount}/${state.sseRenderLatency.capacity} 帧`,
      'wr-card-note',
    ),
  );

  section.append(backendCard, sseCard);
  return section;
}

function buildDistributionSection(doc, state) {
  const section = makeEl(doc, 'section', null, 'wr-dist-grid');

  const gradeCard = makeEl(doc, 'div', null, 'wr-card wr-grades');
  gradeCard.append(makeEl(doc, 'div', '五级 Grade 实时分布', 'wr-card-title'));
  const gradeList = makeEl(doc, 'ul', null, 'wr-kv-list');
  for (const grade of GRADES) {
    gradeList.append(makeEl(doc, 'li', `${grade}: ${state.gradeCounts[grade]}`));
  }
  gradeCard.append(gradeList);

  const theaterCard = makeEl(doc, 'div', null, 'wr-card wr-theaters');
  theaterCard.append(makeEl(doc, 'div', '四大战区告警分类', 'wr-card-title'));
  const theaterLabels = [
    ['移动异常', state.theaterCounts.movement],
    ['战斗异常', state.theaterCounts.combat],
    ['经济协议', state.theaterCounts.economy],
    ['其他', state.theaterCounts.other],
  ];
  const theaterList = makeEl(doc, 'ul', null, 'wr-kv-list');
  for (const [label, count] of theaterLabels) {
    theaterList.append(makeEl(doc, 'li', `${label}: ${count}`));
  }
  theaterCard.append(theaterList);

  const policyCard = makeEl(doc, 'div', null, 'wr-card wr-policy');
  policyCard.append(makeEl(doc, 'div', '策略阈值刻度（view=tuning / policySnapshot）', 'wr-card-title'));
  const p = state.policyScale;
  policyCard.append(
    makeEl(
      doc,
      'div',
      `OBSERVE ≥ ${p.watch} | CORRECT ≥ ${p.correct} | QUARANTINE ≥ ${p.quarantine} | AUTO_SUSPEND ≥ ${p.suspend}`,
      'wr-metric-line',
    ),
  );

  section.append(gradeCard, theaterCard, policyCard);
  return section;
}

function buildReviewSection(doc, state) {
  const card = makeEl(doc, 'section', null, 'wr-card wr-review-family');
  card.append(makeEl(doc, 'div', 'ReviewFamily.Report 匿名序贯复核', 'wr-card-title'));
  if (!state.reviewFamily.available) {
    card.append(makeEl(doc, 'div', state.reviewFamily.note, 'wr-card-note'));
    return card;
  }
  const m = state.reviewFamily.metrics;
  const items = [
    `streams: ${m.streams}`,
    `tested: ${m.tested}`,
    `observed: ${m.observed}`,
    `bh: ${m.bh}`,
    `by: ${m.by}`,
    `reviewStreams: ${m.reviewStreams}`,
  ];
  const list = makeEl(doc, 'ul', null, 'wr-kv-list');
  for (const text of items) {
    list.append(makeEl(doc, 'li', text));
  }
  card.append(list, makeEl(doc, 'div', state.reviewFamily.note, 'wr-card-note'));
  return card;
}

/** 使用纯安全 DOM API 渲染健康度面板。 */
export function renderHealthPanel(container, state) {
  if (!container || !container.ownerDocument) {
    return;
  }
  const doc = container.ownerDocument;
  container.replaceChildren(
    buildLatencySection(doc, state),
    buildDistributionSection(doc, state),
    buildReviewSection(doc, state),
  );
}
