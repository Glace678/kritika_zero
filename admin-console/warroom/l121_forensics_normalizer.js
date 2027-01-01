// 【职责】提供浏览器端零依赖多契约取证归一化适配器，统一识别并映射 L116–L120 与 L121 离线取证包。
// 【上下游】被根 warroom.js、pr1501、pr1485、pr1525 的离线导入入口调用；委托 l121_forensics_mappers.js 执行映射。
// 【线程/不变量】无状态纯函数，零外部依赖、零网络写请求；严禁静默吞错、伪造哈希链或回退假拓扑。
// 【验证入口】运行 node --test admin-console/warroom/l121_forensics_normalizer_test.mjs 与全部 warroom 测试。

import {
  buildUnifiedResult,
  isPlainObject,
  mapL116Report,
  mapL120Meta,
  mapL120Pr1444,
  mapL120Wt6,
  normalizeBanRow,
  parseTimestampMs,
  toFinite,
  toStr,
} from './l121_forensics_mappers.js';

export const CONTRACT_FAMILIES = Object.freeze({
  L121_BUNDLE_V1: 'L121_BUNDLE_V1',
  L116_RISK_REPORT_V1: 'L116_RISK_REPORT_V1',
  L120_META_V1: 'L120_META_V1',
  L120_PR1444_V1: 'L120_PR1444_V1',
  L120_WT6_HEADER_V1: 'L120_WT6_HEADER_V1',
  L117_FORENSIC_REPORT: 'L117_FORENSIC_REPORT',
  L118_OUTLIER_VERDICT: 'L118_OUTLIER_VERDICT',
  L119_CLUSTER_REPORT: 'L119_CLUSTER_REPORT',
  UNKNOWN: 'UNKNOWN',
});

export const SUPPORTED_CONTRACT_LABELS = Object.freeze([
  'l121-forensics-bundle/v1',
  'l116.risk-report.v1',
  'L120-v1 (meta)',
  'L120.v1 (PR1444)',
  'L120-v1 (header/WT6)',
  'l117.forensic-report.v1',
  'l118.outlier-verdict.v1',
  'l119.cluster-report.v1',
]);

export class ForensicsNormalizationError extends Error {
  constructor(code, message, details = {}) {
    super(message);
    this.name = 'ForensicsNormalizationError';
    this.code = code;
    this.details = details;
    this.supportedContracts = SUPPORTED_CONTRACT_LABELS;
  }
}

function makeError(code, message, details = {}) {
  return new ForensicsNormalizationError(code, message, details);
}

function isL117Shape(raw) {
  return (
    typeof raw.totalSamples === 'number'
    && typeof raw.validSamples === 'number'
    && typeof raw.clockDriftSlope === 'number'
    && Array.isArray(raw.anomalies)
  );
}

function isL118VerdictItem(item) {
  return (
    isPlainObject(item)
    && typeof item.runId === 'string'
    && item.accountId !== undefined
    && typeof item.clearTimeMs === 'number'
    && typeof item.flagged === 'boolean'
    && Array.isArray(item.reasons)
  );
}

function isL119ClusterItem(item) {
  return (
    isPlainObject(item)
    && typeof item.clusterId === 'string'
    && Array.isArray(item.members)
    && typeof item.confidence === 'number'
    && Array.isArray(item.topPairs)
    && isPlainObject(item.features)
  );
}

function detectL117To119(raw, topSchema) {
  if (topSchema === 'l117.forensic-report.v1' || (!topSchema && isL117Shape(raw))) {
    return { contractFamily: CONTRACT_FAMILIES.L117_FORENSIC_REPORT, sourceSchemaVersion: topSchema || 'l117.forensic-report.v1', label: 'L117 ForensicReport', supported: true };
  }
  const hasL118 = isL118VerdictItem(raw) || (Array.isArray(raw.verdicts) && raw.verdicts.length > 0 && isL118VerdictItem(raw.verdicts[0]));
  if (topSchema === 'l118.outlier-verdict.v1' || (!topSchema && hasL118)) {
    return { contractFamily: CONTRACT_FAMILIES.L118_OUTLIER_VERDICT, sourceSchemaVersion: topSchema || 'l118.outlier-verdict.v1', label: 'L118 OutlierVerdict', supported: true };
  }
  const hasL119 = isL119ClusterItem(raw) || (Array.isArray(raw.clusters) && raw.clusters.length > 0 && isL119ClusterItem(raw.clusters[0]));
  if (topSchema === 'l119.cluster-report.v1' || (!topSchema && hasL119)) {
    return { contractFamily: CONTRACT_FAMILIES.L119_CLUSTER_REPORT, sourceSchemaVersion: topSchema || 'l119.cluster-report.v1', label: 'L119 ClusterReport', supported: true };
  }
  return null;
}

/** 探测输入取证 JSON 对象的来源契约家族与版本。 */
export function detectForensicsContract(raw) {
  if (!isPlainObject(raw)) {
    return { contractFamily: CONTRACT_FAMILIES.UNKNOWN, sourceSchemaVersion: '', label: 'UNKNOWN', supported: false };
  }
  const topSchema = toStr(raw.schemaVersion || raw.schema).trim();
  if (topSchema === 'l121-forensics-bundle/v1') {
    return { contractFamily: CONTRACT_FAMILIES.L121_BUNDLE_V1, sourceSchemaVersion: topSchema, label: 'l121-forensics-bundle/v1', supported: true };
  }
  if (topSchema === 'l116.risk-report.v1') {
    return { contractFamily: CONTRACT_FAMILIES.L116_RISK_REPORT_V1, sourceSchemaVersion: topSchema, label: 'l116.risk-report.v1', supported: true };
  }
  if (isPlainObject(raw.meta) && raw.meta.schemaVersion === 'L120-v1') {
    return { contractFamily: CONTRACT_FAMILIES.L120_META_V1, sourceSchemaVersion: 'L120-v1', label: 'L120-v1 (meta)', supported: true };
  }
  if (isPlainObject(raw.meta) && raw.meta.schemaVersion === 'L120.v1') {
    return { contractFamily: CONTRACT_FAMILIES.L120_PR1444_V1, sourceSchemaVersion: 'L120.v1', label: 'L120.v1 (PR1444)', supported: true };
  }
  if (isPlainObject(raw.header) && raw.header.schemaVersion === 'L120-v1') {
    return { contractFamily: CONTRACT_FAMILIES.L120_WT6_HEADER_V1, sourceSchemaVersion: 'L120-v1', label: 'L120-v1 (header/WT6)', supported: true };
  }
  const ext = detectL117To119(raw, topSchema);
  if (ext) {
    return ext;
  }
  const unknownVer = topSchema || toStr(raw.meta?.schemaVersion || raw.header?.schemaVersion);
  return { contractFamily: CONTRACT_FAMILIES.UNKNOWN, sourceSchemaVersion: unknownVer, label: unknownVer || 'UNKNOWN', supported: false };
}

function mapL121(raw, detected) {
  if (!Array.isArray(raw.evidenceChain)) {
    throw makeError('MISSING_FIELD', 'l121-forensics-bundle/v1 缺少必填 evidenceChain 数组', { field: 'evidenceChain' });
  }
  const evidenceChain = raw.evidenceChain.map((row, idx) => ({
    ...row,
    id: Math.trunc(toFinite(row.id, idx + 1)),
    at: Math.trunc(toFinite(row.at ?? row.atMs, 0)),
    owner: row.owner ?? 0,
    category: toStr(row.category ?? row.kind, 'UNKNOWN'),
    kind: toStr(row.kind ?? row.category, 'UNKNOWN'),
    score: toFinite(row.score, 0),
    verdict: toStr(row.verdict, 'OBSERVE'),
  }));
  const hasHashes = evidenceChain.length > 0 && evidenceChain.every((r) => typeof r.digest === 'string' && r.digest.length > 0);
  const srcObj = isPlainObject(raw.source) ? raw.source : {};
  let telemetryReport = null;
  if (isPlainObject(raw.telemetryReport)) {
    telemetryReport = raw.telemetryReport;
  } else if (isPlainObject(raw.reviewReport)) {
    telemetryReport = raw.reviewReport;
  }
  return buildUnifiedResult(detected, {
    exportedAtMs: parseTimestampMs(raw.exportedAtMs ?? raw.generatedAt),
    policySnapshot: isPlainObject(raw.policySnapshot) ? raw.policySnapshot : null,
    evidenceChain,
    signals: evidenceChain,
    bans: Array.isArray(raw.bans) ? raw.bans.map(normalizeBanRow) : [],
    fundTopologyEdges: Array.isArray(raw.fundTopologyEdges) ? raw.fundTopologyEdges : [],
    telemetryReport,
    reviewReport: isPlainObject(raw.reviewReport) ? raw.reviewReport : null,
    marketAuditEvents: Array.isArray(raw.marketAuditEvents) ? raw.marketAuditEvents : [],
    source: {
      kind: toStr(srcObj.kind, 'offline_bundle'),
      dbPath: toStr(srcObj.dbPath),
      readOnly: srcObj.readOnly !== false,
      exportedBy: toStr(srcObj.exportedBy, 'l121-forensics-bundle'),
      missingTables: Array.isArray(srcObj.missingTables) ? srcObj.missingTables.map(String) : [],
      immutableMode: Boolean(srcObj.immutableMode),
    },
    chainVerifiable: hasHashes,
  });
}

function mapL117(raw, detected) {
  if (!Array.isArray(raw.anomalies)) {
    throw makeError('MISSING_FIELD', 'L117 运动学报告缺少必填 anomalies 数组', { field: 'anomalies' });
  }
  const owner = raw.accountId ?? raw.owner ?? 0;
  const signals = raw.anomalies.map((seg, idx) => {
    const peak = toFinite(seg.peakScore, 0);
    const mult = toFinite(seg.estimatedSpeedMultiplier, 0);
    const ciHigh = toFinite(seg.confidenceIntervalHigh, 1.0);
    return {
      id: idx + 1, at: Math.trunc(toFinite(seg.startServerMs, 0)), owner, category: toStr(seg.type, 'KINEMATIC_ANOMALY'),
      kind: toStr(seg.type, 'KINEMATIC_ANOMALY'), observed: mult, allowed: ciHigh, allowance: ciHigh,
      hard: peak >= 100, score: peak, verdict: peak >= 85 ? 'QUARANTINE' : 'OBSERVE',
      detail: JSON.stringify([mult, ciHigh, peak >= 100]), previous: null, digest: null,
    };
  });
  const l117 = {
    totalSamples: toFinite(raw.totalSamples, 0), validSamples: toFinite(raw.validSamples, 0),
    droppedSamples: toFinite(raw.droppedSamples, 0), clockDriftSlope: toFinite(raw.clockDriftSlope, 0),
    clockDriftConfidenceLow: toFinite(raw.clockDriftConfidenceLow, 0), clockDriftConfidenceHigh: toFinite(raw.clockDriftConfidenceHigh, 0),
    maxPenetrationDistance: toFinite(raw.maxPenetrationDistance, 0), anomalies: raw.anomalies,
  };
  return buildUnifiedResult(detected, {
    exportedAtMs: parseTimestampMs(raw.exportedAtMs ?? raw.generatedAtMs),
    signals,
    accounts: owner ? [{ accountId: String(owner) }] : [],
    telemetryReport: { totalSamples: l117.totalSamples, validSamples: l117.validSamples, anomalyCount: signals.length },
    forensicsModules: { l116: null, l117, l118: null, l119: null, l120: null },
    source: { kind: 'l117_forensic_report', readOnly: true, exportedBy: 'L117ForensicReport', missingTables: [] },
    warnings: ['L117 运动学报告不含 FairPlay 哈希链'],
  });
}

function mapL118(raw, detected) {
  let verdicts = null;
  if (Array.isArray(raw.verdicts)) {
    verdicts = raw.verdicts;
  } else if (isL118VerdictItem(raw)) {
    verdicts = [raw];
  }
  if (!verdicts) {
    throw makeError('MISSING_FIELD', 'L118 副本异常判定缺少必填 verdicts 数组或单条记录字段', { field: 'verdicts' });
  }
  const signals = verdicts.map((v, idx) => {
    const reasons = Array.isArray(v.reasons) ? v.reasons.map(String) : [];
    const score = Math.max(Math.abs(toFinite(v.modifiedZLogClearTime, 0)), Math.abs(toFinite(v.modifiedZEffectiveDps, 0))) * 15;
    return {
      id: idx + 1, at: Math.trunc(toFinite(v.clearedAtMs ?? v.at, 0)), owner: v.accountId,
      category: reasons[0] || 'DUNGEON_OUTLIER', kind: reasons[0] || 'DUNGEON_OUTLIER',
      observed: toFinite(v.clearTimeMs, 0), allowed: toFinite(v.minPhysicalTraversalMs, 0), allowance: toFinite(v.minPhysicalTraversalMs, 0),
      hard: Boolean(v.flagged), score: Number(score.toFixed(2)), verdict: v.flagged ? 'QUARANTINE' : 'PASS',
      detail: JSON.stringify([toFinite(v.clearTimeMs, 0), toFinite(v.minPhysicalTraversalMs, 0), Boolean(v.flagged)]),
      previous: null, digest: null, runId: toStr(v.runId), reasons,
    };
  });
  const accountMap = new Map();
  for (const v of verdicts) {
    const key = String(v.accountId);
    const prev = accountMap.get(key) || { accountId: key, flaggedRuns: 0, totalRuns: 0 };
    prev.totalRuns += 1;
    if (v.flagged) {
      prev.flaggedRuns += 1;
    }
    accountMap.set(key, prev);
  }
  return buildUnifiedResult(detected, {
    exportedAtMs: parseTimestampMs(raw.exportedAtMs ?? raw.generatedAtMs),
    signals,
    accounts: Array.from(accountMap.values()),
    telemetryReport: { totalVerdicts: verdicts.length, flaggedCount: verdicts.filter((v) => v.flagged).length },
    forensicsModules: { l116: null, l117: null, l118: { verdicts }, l119: null, l120: null },
    source: { kind: 'l118_outlier_verdict', readOnly: true, exportedBy: 'L118OutlierVerdict', missingTables: [] },
    warnings: ['L118 副本异常判定不含 FairPlay 哈希链'],
  });
}

function appendL119Cluster(cluster, idx, exportedAtMs, acc) {
  const confidence = toFinite(cluster.confidence, 0);
  const members = Array.isArray(cluster.members) ? cluster.members.map(String) : [];
  acc.signals.push({
    id: idx + 1, at: exportedAtMs, owner: members[0] || cluster.clusterId, category: 'STUDIO_CLUSTER', kind: 'STUDIO_CLUSTER',
    observed: members.length, allowed: 2, allowance: 2, hard: confidence >= 0.85, score: Number((confidence * 100).toFixed(2)),
    verdict: confidence >= 0.85 ? 'QUARANTINE' : 'OBSERVE', detail: JSON.stringify([members.length, 2, confidence >= 0.85]),
    previous: null, digest: null, clusterId: toStr(cluster.clusterId),
  });
  for (const memberId of members) {
    acc.accounts.push({ accountId: memberId, clusterId: toStr(cluster.clusterId), riskScore: confidence * 100, riskLevel: confidence >= 0.85 ? 'HIGH' : 'MEDIUM' });
    acc.nodes.push({ id: memberId, accountId: memberId, label: `${memberId} (${cluster.clusterId})`, role: 'BOT', taint: confidence, riskScore: confidence * 100, gold: 0 });
  }
  const pairs = Array.isArray(cluster.topPairs) ? cluster.topPairs : [];
  for (const pair of pairs) {
    acc.edgeSeq += 1;
    const src = toStr(pair.accountA);
    const dst = toStr(pair.accountB);
    const bursts = Math.max(1, Math.trunc(toFinite(pair.alignedBursts, 1)));
    const weight = toFinite(pair.edgeWeight, confidence);
    acc.edges.push({
      edgeId: `l119_pair_${acc.edgeSeq}`, dealId: acc.edgeSeq, src, dst, source: src, target: dst, buyerId: src, sellerId: dst,
      channel: 'SYNC_CLUSTER', type: 'STAR_AGGREGATION', amount: bursts, unitPrice: 1, quantity: bursts,
      settledAt: 0, deviationRatio: weight, abnormalPrice: weight >= 0.5, taintScore: Math.max(0, Math.min(1, weight)),
    });
  }
}

function mapL119(raw, detected) {
  let clusters = null;
  if (Array.isArray(raw.clusters)) {
    clusters = raw.clusters;
  } else if (isL119ClusterItem(raw)) {
    clusters = [raw];
  }
  if (!clusters) {
    throw makeError('MISSING_FIELD', 'L119 工作室聚类报告缺少必填 clusters 数组或单条聚类字段', { field: 'clusters' });
  }
  const exportedAtMs = parseTimestampMs(raw.exportedAtMs ?? raw.generatedAtMs);
  const acc = { signals: [], accounts: [], nodes: [], edges: [], edgeSeq: 0 };
  for (let i = 0; i < clusters.length; i += 1) {
    appendL119Cluster(clusters[i], i, exportedAtMs, acc);
  }
  return buildUnifiedResult(detected, {
    exportedAtMs,
    signals: acc.signals,
    accounts: acc.accounts,
    fundTopologyNodes: acc.nodes,
    fundTopologyEdges: acc.edges,
    telemetryReport: { totalClusters: clusters.length, totalMembers: acc.accounts.length, totalPairs: acc.edges.length },
    forensicsModules: { l116: null, l117: null, l118: null, l119: { clusters }, l120: null },
    source: { kind: 'l119_cluster_report', readOnly: true, exportedBy: 'L119ClusterReportBuilder', missingTables: [] },
    warnings: ['L119 工作室聚类报告不含 FairPlay 哈希链'],
  });
}

/** 将 JSON 文本或原始对象归一化为统一的内部取证模型；不可识别或结构损坏时抛出结构化异常。 */
export function normalizeForensicsPayload(rawOrText) {
  let raw = rawOrText;
  if (typeof rawOrText === 'string') {
    if (rawOrText.trim().length === 0) {
      throw makeError('EMPTY_INPUT', '离线取证包内容为空');
    }
    try {
      raw = JSON.parse(rawOrText);
    } catch (err) {
      throw makeError('INVALID_JSON', `JSON 语法错误: ${err instanceof Error ? err.message : String(err)}`);
    }
  }
  if (!isPlainObject(raw)) {
    throw makeError('INVALID_ROOT', '取证包顶层必须为 JSON 对象');
  }
  const detected = detectForensicsContract(raw);
  if (!detected.supported) {
    throw makeError(
      'UNSUPPORTED_CONTRACT',
      `不支持或无法识别的取证契约版本: ${detected.label}；支持契约: ${SUPPORTED_CONTRACT_LABELS.join(', ')}`,
      { detectedVersion: detected.sourceSchemaVersion },
    );
  }
  switch (detected.contractFamily) {
    case CONTRACT_FAMILIES.L121_BUNDLE_V1:
      return mapL121(raw, detected);
    case CONTRACT_FAMILIES.L116_RISK_REPORT_V1:
      return mapL116Report(raw, detected, makeError);
    case CONTRACT_FAMILIES.L120_META_V1:
      return mapL120Meta(raw, detected, makeError);
    case CONTRACT_FAMILIES.L120_PR1444_V1:
      return mapL120Pr1444(raw, detected, makeError);
    case CONTRACT_FAMILIES.L120_WT6_HEADER_V1:
      return mapL120Wt6(raw, detected, makeError);
    case CONTRACT_FAMILIES.L117_FORENSIC_REPORT:
      return mapL117(raw, detected);
    case CONTRACT_FAMILIES.L118_OUTLIER_VERDICT:
      return mapL118(raw, detected);
    case CONTRACT_FAMILIES.L119_CLUSTER_REPORT:
      return mapL119(raw, detected);
    default:
      throw makeError('UNSUPPORTED_CONTRACT', `未处理的取证契约家族: ${detected.contractFamily}`);
  }
}
