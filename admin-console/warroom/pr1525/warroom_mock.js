// 【职责】提供 MOCK 演练数据生成器与 OFFLINE 取证包解析校验逻辑。
// 【上下游】被 warroom.js 调用，用于无网络/401 降级演练与本地 JSON 取证包回放。
// 【不变量】纯内存只读数据转换，不发起任何网络请求，不持久化敏感凭据。
// 【验证入口】在浏览器切换 MOCK / OFFLINE 模式或执行 node --test admin-console/warroom/test_warroom.mjs。

import { buildCapabilityMatrix, computeWorldTruncated } from './l121_live_adapter.js';
import { CONTRACT_FAMILIES, normalizeForensicsPayload } from '../l121_forensics_normalizer.js';

const MOCK_STAGES = [
  'village_wind_valley',
  'stage_ruins_hard',
  'stage_crimson_citadel',
  'stage_abyss_rift',
  'village_port_aether',
  'stage_zenith_spire',
];

export function createMockSnapshot(tick = 0) {
  const wave = Math.round(Math.sin(tick / 3) * 18);
  const online = 236 + wave;
  const live = {
    online,
    connections: online + 14,
    heapMiB: 612 + (tick % 17) * 3,
    rssMiB: 1088 + (tick % 11) * 4,
    queue: tick % 5,
    commits: 14820 + tick * 19,
    errors: 0,
    queueScope: 'p9-gameplay',
    rxPerSec: 184200 + wave * 640,
    txPerSec: 392400 + wave * 1120,
    framesPerSec: 2840 + wave * 12,
    uptime: 18420 + tick * 2,
    signalRevision: 7 + Math.floor(tick / 10),
  };

  const world = Array.from({ length: 200 }, (_, i) => ({
    id: 10001 + i,
    stage: MOCK_STAGES[i % MOCK_STAGES.length],
    frames: 120 + ((i * 37 + tick * 5) % 480),
  }));

  const fairplay = [
    {
      id: 901,
      at: Math.floor(Date.now() / 1000) - 45,
      owner: 'char_8821',
      category: 'SPEED_ANOMALY',
      score: 86,
      verdict: 'REVIEW',
      detail: '连续 4 帧位移速率超阈值 1.42x',
    },
    {
      id: 902,
      at: Math.floor(Date.now() / 1000) - 120,
      owner: 'char_4410',
      category: 'COOLDOWN_DRIFT',
      score: 64,
      verdict: 'WATCH',
      detail: '技能窗间隔偏离 140ms',
    },
  ];

  const bans = [
    {
      owner: 'acct_3019',
      reason: 'verified_packet_replay',
      active: true,
      at: Math.floor(Date.now() / 1000) - 3600,
    },
  ];

  const tuning = [
    { key: 'exp_rate', default: 1.0 },
    { key: 'drop_rate', default: 1.0 },
    { key: 'gold_rate', default: 1.0 },
    { key: 'stamina_regen', default: 1.25 },
  ];

  const telemetry = [{
    gcPauseMs: 8.4,
    tickP99Ms: 11.2,
    activeWorkers: 6,
    dbWalMiB: 24.5,
  }];

  const caps = buildCapabilityMatrix('GM_OPERATOR');
  return {
    status: 'MOCK_ACTIVE',
    statusDetail: '离线演练模式（本地仿真数据，0 网络请求）',
    meshRole: 'MOCK',
    session: {
      user: 'drill-operator',
      role: 'GM_OPERATOR',
      expires: Math.floor(Date.now() / 1000) + 1800,
      mode: 'mock-drill',
    },
    capabilities: caps,
    live,
    views: { live: [live], world, fairplay, bans, tuning, telemetry },
    viewStates: {
      live: { status: 'READY', reason: null },
      world: { status: 'READY', reason: null },
      fairplay: { status: 'READY', reason: null },
      bans: { status: 'READY', reason: null },
      tuning: { status: 'READY', reason: null },
      telemetry: { status: 'READY', reason: null },
    },
    worldTruncated: computeWorldTruncated(world, live),
    frameCount: tick,
    lastSignalRevision: live.signalRevision,
    remainingSec: 1800,
    expiringSoon: false,
    pollDelayMs: 3000,
    updatedAt: Date.now(),
  };
}

function policyToTuningRows(policySnapshot) {
  if (!policySnapshot || typeof policySnapshot !== 'object') {
    return [];
  }
  return Object.entries(policySnapshot)
    .filter(([, val]) => typeof val === 'number' || typeof val === 'string')
    .map(([key, val]) => ({ key, default: val }));
}

function projectOfflineFairplay(normalized) {
  if (normalized.signals.length > 0) {
    return normalized.signals.map((sig, idx) => ({
      id: sig.id ?? idx + 1,
      at: sig.at,
      owner: sig.owner,
      category: sig.category || sig.kind || 'UNKNOWN',
      score: sig.score ?? 0,
      verdict: sig.verdict || 'OBSERVE',
      detail: sig.detail || '',
      previous: sig.previous ?? null,
      digest: sig.digest ?? null,
    }));
  }
  if (normalized.contractFamily === CONTRACT_FAMILIES.L116_RISK_REPORT_V1 && normalized.accounts.length > 0) {
    return normalized.accounts.map((acc, idx) => ({
      id: idx + 1,
      at: normalized.exportedAtMs || 0,
      owner: acc.accountId,
      category: (acc.matchedOperators && acc.matchedOperators[0]) || 'RMT_RISK',
      score: acc.riskScore,
      verdict: acc.riskLevel,
      detail: `taintRatio=${acc.taintRatio}, taintedGold=${acc.taintedGold}/${acc.totalGold}`,
      previous: null,
      digest: null,
    }));
  }
  return [];
}

export function parseOfflineBundle(rawText, fileName = 'bundle.json') {
  const normalized = normalizeForensicsPayload(rawText);
  const fairplay = projectOfflineFairplay(normalized);
  const bans = normalized.bans.map((b) => ({
    owner: b.targetValue || b.owner || '',
    reason: b.reason || '',
    active: Boolean(b.active),
    at: b.createdAt || 0,
  }));
  const tuning = policyToTuningRows(normalized.policySnapshot);
  const telemetry = normalized.telemetryReport ? [normalized.telemetryReport] : [];
  const role = 'GM_OPERATOR';
  const caps = buildCapabilityMatrix(role);

  return {
    status: 'OFFLINE_REPLAY',
    statusDetail: `取证包回放：${fileName}（${normalized.contractLabel}）`,
    meshRole: 'OFFLINE',
    contractFamily: normalized.contractFamily,
    sourceSchemaVersion: normalized.sourceSchemaVersion,
    contractLabel: normalized.contractLabel,
    chainVerifiable: normalized.chainVerifiable,
    warnings: normalized.warnings,
    accounts: normalized.accounts,
    fundTopologyNodes: normalized.fundTopologyNodes,
    fundTopologyEdges: normalized.fundTopologyEdges,
    forensicsModules: normalized.forensicsModules,
    session: {
      user: 'forensic-replay',
      role,
      expires: null,
      mode: 'offline-bundle',
    },
    capabilities: caps,
    live: null,
    views: { live: [], world: [], fairplay, bans, tuning, telemetry },
    viewStates: {
      live: { status: 'EMPTY', reason: null },
      world: { status: 'READY', reason: null },
      fairplay: { status: 'READY', reason: null },
      bans: { status: 'READY', reason: null },
      tuning: { status: 'READY', reason: null },
      telemetry: { status: 'READY', reason: null },
    },
    worldTruncated: computeWorldTruncated([], null),
    frameCount: 0,
    lastSignalRevision: null,
    remainingSec: null,
    expiringSoon: false,
    pollDelayMs: 0,
    updatedAt: normalized.exportedAtMs || Date.now(),
  };
}
