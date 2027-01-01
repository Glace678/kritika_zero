// 【职责】实现 L116–L120 与 L121 各契约家族的字段映射辅助函数，输出统一内部取证模型。
// 【上下游】被 l121_forensics_normalizer.js 调用，无任何外部依赖或副作用。
// 【线程/不变量】纯函数式映射，严禁伪造哈希链或静默吞错；保留原始 detail/previous/digest。
// 【验证入口】运行 node --test admin-console/warroom/l121_forensics_normalizer_test.mjs。

export function isPlainObject(value) {
  return Boolean(value) && typeof value === 'object' && !Array.isArray(value);
}

export function toFinite(value, fallback = 0) {
  if (typeof value === 'number' && Number.isFinite(value)) {
    return value;
  }
  if (typeof value === 'string' && value.trim().length > 0) {
    const parsed = Number(value);
    if (Number.isFinite(parsed)) {
      return parsed;
    }
  }
  return fallback;
}

export function toStr(value, fallback = '') {
  if (typeof value === 'string') {
    return value;
  }
  if (value === null || value === undefined) {
    return fallback;
  }
  return String(value);
}

export function parseTimestampMs(raw) {
  if (typeof raw === 'number' && Number.isFinite(raw) && raw >= 0) {
    return Math.trunc(raw);
  }
  if (typeof raw === 'string' && raw.trim().length > 0) {
    const parsed = Date.parse(raw);
    if (Number.isFinite(parsed) && parsed >= 0) {
      return Math.trunc(parsed);
    }
  }
  return 0;
}

export function buildUnifiedResult(detected, overrides) {
  return {
    contractFamily: detected.contractFamily,
    sourceSchemaVersion: detected.sourceSchemaVersion,
    contractLabel: detected.label,
    exportedAtMs: 0,
    policySnapshot: null,
    evidenceChain: [],
    signals: [],
    bans: [],
    accounts: [],
    fundTopologyNodes: [],
    fundTopologyEdges: [],
    telemetryReport: null,
    reviewReport: null,
    marketAuditEvents: [],
    forensicsModules: { l116: null, l117: null, l118: null, l119: null, l120: null },
    source: { kind: 'offline_bundle', readOnly: true, exportedBy: 'unknown', missingTables: [] },
    warnings: [],
    chainVerifiable: false,
    ...overrides,
  };
}

export function normalizeBanRow(item, index) {
  const createdAt = Math.trunc(toFinite(item.createdAtMs ?? item.createdAt ?? item.created_at, 0));
  const expiresAt = Math.trunc(toFinite(item.expiresAtMs ?? item.expiresAt ?? item.expires_at, 0));
  const targetType = toStr(item.targetType ?? item.target_type, 'ACCOUNT');
  const targetValue = toStr(item.targetValue ?? item.target_value ?? item.owner);
  return {
    id: Math.trunc(toFinite(item.id, index + 1)),
    createdAt,
    created_at: createdAt,
    expiresAt,
    expires_at: expiresAt,
    targetType,
    target_type: targetType,
    targetValue,
    target_value: targetValue,
    owner: targetValue,
    reason: toStr(item.reason),
    actor: toStr(item.actor),
    active: Boolean(item.active),
    unbannedAt: item.unbannedAtMs ?? item.unbannedAt ?? item.unbanned_at ?? null,
    unbannedBy: item.unbannedBy ?? item.unbanned_by ?? null,
  };
}

function inferEdgeType(channel, operatorTag) {
  const upperTag = toStr(operatorTag).toUpperCase();
  const upperChan = toStr(channel).toUpperCase();
  if (upperTag.includes('CYCLE') || upperTag.includes('LAUNDER')) {
    return 'CYCLE_LAUNDERING';
  }
  if (upperTag.includes('AUCTION') || upperChan === 'AUCTION') {
    return 'INFLATED_AUCTION';
  }
  return 'STAR_AGGREGATION';
}

function mapL116Edge(edge, idx) {
  const amount = Math.max(0, Math.trunc(toFinite(edge.amount, 0)));
  const taintedAmount = Math.max(0, Math.trunc(toFinite(edge.taintedAmount, 0)));
  const src = toStr(edge.sourceAccountId);
  const dst = toStr(edge.targetAccountId);
  const channel = toStr(edge.channel, 'UNKNOWN').toUpperCase();
  const operatorTag = toStr(edge.operatorTag);
  const taintScore = amount > 0 ? Math.min(1, taintedAmount / amount) : 0;
  return {
    edgeId: toStr(edge.edgeId, `l116_edge_${idx + 1}`),
    dealId: idx + 1,
    src,
    dst,
    source: src,
    target: dst,
    sourceAccountId: src,
    targetAccountId: dst,
    buyerId: src,
    sellerId: dst,
    channel,
    type: inferEdgeType(channel, operatorTag),
    amount,
    taintedAmount,
    unitPrice: amount,
    quantity: 1,
    settledAt: Math.trunc(toFinite(edge.timestampMs, 0)),
    timestampMs: Math.trunc(toFinite(edge.timestampMs, 0)),
    deviationRatio: operatorTag ? 5.0 : 1.0,
    abnormalPrice: operatorTag.length > 0 || taintScore >= 0.5,
    taintScore,
    operatorTag,
  };
}

export function mapL116Report(raw, detected, makeError) {
  if (!Array.isArray(raw.accounts)) {
    throw makeError('MISSING_FIELD', 'l116.risk-report.v1 缺少必填 accounts 数组', { field: 'accounts' });
  }
  const sub = raw.evidenceSubgraph;
  if (!isPlainObject(sub) || !Array.isArray(sub.nodes) || !Array.isArray(sub.edges)) {
    throw makeError('MISSING_FIELD', 'l116.risk-report.v1 缺少 evidenceSubgraph.nodes/edges 数组', { field: 'evidenceSubgraph' });
  }
  const accounts = raw.accounts.map((acc) => ({
    accountId: toStr(acc.accountId),
    riskScore: toFinite(acc.riskScore, 0),
    taintRatio: toFinite(acc.taintRatio, 0),
    riskLevel: toStr(acc.riskLevel, 'LOW'),
    taintedGold: Math.trunc(toFinite(acc.taintedGold, 0)),
    totalGold: Math.trunc(toFinite(acc.totalGold, 0)),
    matchedOperators: Array.isArray(acc.matchedOperators) ? acc.matchedOperators.map(String) : [],
  }));
  const fundTopologyNodes = sub.nodes.map((node) => ({
    id: toStr(node.accountId),
    accountId: toStr(node.accountId),
    label: `${toStr(node.accountId)} (${toStr(node.role, 'UNKNOWN')})`,
    role: toStr(node.role, 'UNKNOWN'),
    riskScore: toFinite(node.riskScore, 0),
    taint: toFinite(node.taintRatio, 0),
    taintRatio: toFinite(node.taintRatio, 0),
    riskLevel: toStr(node.riskLevel, 'LOW'),
    gold: Math.trunc(toFinite(node.totalInflow, 0) + toFinite(node.totalOutflow, 0)),
    totalInflow: Math.trunc(toFinite(node.totalInflow, 0)),
    totalOutflow: Math.trunc(toFinite(node.totalOutflow, 0)),
    matchedOperators: Array.isArray(node.matchedOperators) ? node.matchedOperators.map(String) : [],
  }));
  const fundTopologyEdges = sub.edges.map(mapL116Edge);
  return buildUnifiedResult(detected, {
    exportedAtMs: parseTimestampMs(raw.generatedAtMs),
    accounts,
    fundTopologyNodes,
    fundTopologyEdges,
    telemetryReport: isPlainObject(raw.summary) ? raw.summary : null,
    forensicsModules: {
      l116: {
        reportId: toStr(raw.reportId),
        readOnlyGuarantee: raw.readOnlyGuarantee !== false,
        summary: isPlainObject(raw.summary) ? raw.summary : null,
        nodesTruncated: Boolean(sub.nodesTruncated),
        edgesTruncated: Boolean(sub.edgesTruncated),
      },
      l117: null,
      l118: null,
      l119: null,
      l120: null,
    },
    source: { kind: 'l116_risk_report', reportId: toStr(raw.reportId), readOnly: raw.readOnlyGuarantee !== false, exportedBy: 'L116RiskReportExporter', missingTables: [] },
    warnings: ['l116.risk-report.v1 不含 FairPlay 逐行 SHA-256 证据链，已无损映射风险账号与资金子图'],
  });
}

function buildL120MetaNodes(accounts, fundTopologyEdges, finalScore) {
  const nodeMap = new Map();
  for (const acc of accounts) {
    if (acc.accountId) {
      nodeMap.set(acc.accountId, {
        id: acc.accountId,
        accountId: acc.accountId,
        label: `${acc.accountId} (${acc.role})`,
        role: acc.role,
        taint: Math.min(1, toFinite(finalScore, 50) / 100),
        riskScore: acc.riskScore,
        gold: 0,
      });
    }
  }
  for (const edge of fundTopologyEdges) {
    for (const id of [edge.src, edge.dst]) {
      if (id && !nodeMap.has(id)) {
        nodeMap.set(id, { id, accountId: id, label: id, role: 'ACCOUNT', taint: 0.75, riskScore: 75, gold: edge.amount });
      }
    }
  }
  return Array.from(nodeMap.values());
}

export function mapL120Meta(raw, detected, makeError) {
  if (!Array.isArray(raw.signals)) {
    throw makeError('MISSING_FIELD', 'L120-v1 (meta) 缺少必填 signals 数组', { field: 'signals' });
  }
  if (!isPlainObject(raw.policySnapshot)) {
    throw makeError('MISSING_FIELD', 'L120-v1 (meta) 缺少必填 policySnapshot 对象', { field: 'policySnapshot' });
  }
  const subject = isPlainObject(raw.subject) ? raw.subject : {};
  const verdict = isPlainObject(raw.verdict) ? raw.verdict : {};
  const owner = subject.subjectCharacterId || subject.subjectAccountId || 0;
  const signals = raw.signals.map((sig, idx) => {
    const observed = toFinite(sig.observed, 0);
    const allowed = toFinite(sig.allowed, 0);
    const hard = Boolean(sig.hard);
    const kind = toStr(sig.kind, 'UNKNOWN');
    const fallbackVerdict = hard ? 'AUTO_SUSPEND' : 'OBSERVE';
    return {
      id: idx + 1,
      at: Math.trunc(toFinite(sig.at, 0)),
      owner,
      category: kind,
      kind,
      weight: toFinite(sig.weight, 0),
      observed,
      allowed,
      allowance: allowed,
      hard,
      score: toFinite(verdict.finalScore, toFinite(sig.weight, 0)),
      verdict: toStr(verdict.finalGrade, fallbackVerdict),
      detail: JSON.stringify([observed, allowed, hard]),
      previous: null,
      digest: null,
    };
  });
  const rmtEdges = Array.isArray(raw.rmtSubgraph) ? raw.rmtSubgraph : [];
  const fundTopologyEdges = rmtEdges.map((edge, idx) => {
    const src = toStr(edge.fromAccountId || edge.fromCharacterId);
    const dst = toStr(edge.toAccountId || edge.toCharacterId);
    const amount = Math.max(0, Math.trunc(toFinite(edge.amount, 0)));
    return {
      edgeId: `rmt_${idx + 1}`, dealId: idx + 1, src, dst, source: src, target: dst, buyerId: src, sellerId: dst,
      channel: 'RMT', type: 'STAR_AGGREGATION', amount, unitPrice: amount, quantity: 1,
      settledAt: Math.trunc(toFinite(edge.at, 0)), deviationRatio: 1.0, abnormalPrice: true, taintScore: 0.75, note: toStr(edge.note),
    };
  });
  const cluster = isPlainObject(raw.studioCluster) ? raw.studioCluster : null;
  const members = Array.isArray(cluster?.members) ? cluster.members : [];
  const accounts = members.map((m) => ({
    accountId: toStr(m.accountId || m.characterId), characterId: m.characterId ?? 0, role: toStr(m.role, 'MEMBER'),
    remoteIp: toStr(m.remoteIp), riskScore: toFinite(verdict.finalScore, 0), riskLevel: toStr(verdict.finalGrade, 'OBSERVE'),
  }));
  return buildUnifiedResult(detected, {
    exportedAtMs: parseTimestampMs(raw.meta.exportedAtEpochMs),
    policySnapshot: raw.policySnapshot,
    evidenceChain: signals,
    signals,
    bans: Array.isArray(raw.bans) ? raw.bans.map(normalizeBanRow) : [],
    accounts,
    fundTopologyNodes: buildL120MetaNodes(accounts, fundTopologyEdges, verdict.finalScore),
    fundTopologyEdges,
    telemetryReport: verdict.finalGrade ? { signalCount: signals.length, finalScore: verdict.finalScore, finalGrade: verdict.finalGrade } : null,
    forensicsModules: { l116: null, l117: null, l118: null, l119: null, l120: { variant: 'meta-v1', meta: raw.meta, subject, verdict, studioCluster: cluster, integrity: isPlainObject(raw.integrity) ? raw.integrity : null } },
    source: { kind: 'l120_meta_v1', caseId: toStr(raw.meta.caseId), redactionMode: toStr(raw.meta.redactionMode), readOnly: true, exportedBy: 'L120EvidenceBundleExporter', missingTables: [] },
    warnings: ['L120-v1 (meta) 采用整包封签哈希，不含逐行 FairPlay previous/digest 哈希链'],
  });
}

export function mapL120Pr1444(raw, detected, makeError) {
  if (!isPlainObject(raw.signals) || !Array.isArray(raw.signals.items)) {
    throw makeError('MISSING_FIELD', 'L120.v1 (PR1444) 缺少必填 signals.items 数组', { field: 'signals.items' });
  }
  if (!isPlainObject(raw.policySnapshot)) {
    throw makeError('MISSING_FIELD', 'L120.v1 (PR1444) 缺少必填 policySnapshot 对象', { field: 'policySnapshot' });
  }
  const items = raw.signals.items.map((row, idx) => ({
    id: Math.trunc(toFinite(row.id, idx + 1)),
    at: Math.trunc(toFinite(row.atMs ?? row.at, 0)),
    atMs: Math.trunc(toFinite(row.atMs ?? row.at, 0)),
    owner: row.owner ?? raw.meta.characterId ?? raw.meta.accountId ?? 0,
    category: toStr(row.category, 'UNKNOWN'),
    kind: toStr(row.category, 'UNKNOWN'),
    score: toFinite(row.score, 0),
    verdict: toStr(row.verdict, 'OBSERVE'),
    detail: typeof row.detail === 'string' ? row.detail : '',
    previous: typeof row.previous === 'string' ? row.previous : null,
    digest: typeof row.digest === 'string' ? row.digest : null,
  }));
  const hasHashes = items.length > 0 && items.every((r) => Boolean(r.previous && r.digest));
  const review = isPlainObject(raw.telemetryReview) ? raw.telemetryReview : null;
  return buildUnifiedResult(detected, {
    exportedAtMs: parseTimestampMs(raw.meta.exportedAtMs),
    policySnapshot: raw.policySnapshot,
    evidenceChain: items,
    signals: items,
    bans: Array.isArray(raw.bans?.items) ? raw.bans.items.map(normalizeBanRow) : [],
    accounts: raw.meta.accountId ? [{ accountId: toStr(raw.meta.accountId), characterId: raw.meta.characterId ?? 0 }] : [],
    telemetryReport: review,
    reviewReport: review && review.present ? review : null,
    forensicsModules: {
      l116: null, l117: null, l118: null, l119: null,
      l120: { variant: 'pr1444-v1', meta: raw.meta, sessionSummary: isPlainObject(raw.sessionSummary) ? raw.sessionSummary : null, telemetryReview: review, forensicsExtensions: isPlainObject(raw.forensicsExtensions) ? raw.forensicsExtensions : null },
    },
    source: { kind: 'l120_pr1444_v1', caseId: toStr(raw.meta.caseId), redactionMode: toStr(raw.meta.redactionMode), readOnly: true, exportedBy: 'L120EvidenceBundleExporter_PR1444', missingTables: [] },
    warnings: hasHashes ? [] : ['L120.v1 (PR1444) 部分记录缺少 previous/digest，跳过完整逐行哈希链验真'],
    chainVerifiable: hasHashes,
  });
}

export function mapL120Wt6(raw, detected, makeError) {
  if (!Array.isArray(raw.signals)) {
    throw makeError('MISSING_FIELD', 'L120-v1 (header/WT6) 缺少必填 signals 数组', { field: 'signals' });
  }
  if (!isPlainObject(raw.policySnapshot)) {
    throw makeError('MISSING_FIELD', 'L120-v1 (header/WT6) 缺少必填 policySnapshot 对象', { field: 'policySnapshot' });
  }
  const signals = raw.signals.map((sig, idx) => {
    const observed = toFinite(sig.observed, 0);
    const allowed = toFinite(sig.allowed, 0);
    const hard = Boolean(sig.hard);
    const kind = toStr(sig.kind, 'UNKNOWN');
    return {
      id: idx + 1, at: Math.trunc(toFinite(sig.at, 0)), owner: sig.owner ?? raw.header.owner ?? 0, category: kind, kind,
      weight: toFinite(sig.weight, 0), observed, allowed, allowance: allowed, hard,
      score: toFinite(sig.recordedScore ?? sig.score, 0), verdict: toStr(sig.recordedVerdict ?? sig.verdict, 'OBSERVE'),
      weightSource: toStr(sig.weightSource, 'EXACT_SIGNAL'), detail: JSON.stringify([observed, allowed, hard]), previous: null, digest: null,
    };
  });
  let crossEvidence = [];
  if (Array.isArray(raw.crossEvidence)) {
    crossEvidence = raw.crossEvidence;
  } else if (Array.isArray(raw.crossModuleEvidence)) {
    crossEvidence = raw.crossModuleEvidence;
  }
  return buildUnifiedResult(detected, {
    exportedAtMs: parseTimestampMs(raw.header.exportedAt),
    policySnapshot: raw.policySnapshot,
    evidenceChain: signals,
    signals,
    accounts: raw.header.owner ? [{ accountId: String(raw.header.owner) }] : [],
    telemetryReport: { signalCount: signals.length, crossEvidenceCount: crossEvidence.length },
    forensicsModules: { l116: null, l117: null, l118: null, l119: null, l120: { variant: 'wt6-header-v1', header: raw.header, crossModuleEvidence: crossEvidence, integrity: isPlainObject(raw.integrity) ? raw.integrity : null } },
    source: { kind: 'l120_wt6_header_v1', caseId: toStr(raw.header.caseId), owner: raw.header.owner ?? 0, readOnly: true, exportedBy: 'L120EvidenceBundleExporter_WT6', missingTables: [] },
    warnings: ['L120-v1 (header/WT6) 采用分节哈希清单，不含逐行 FairPlay previous/digest 哈希链'],
  });
}
