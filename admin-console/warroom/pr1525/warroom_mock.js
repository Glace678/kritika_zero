// 【职责】提供 MOCK 演练数据生成器与 OFFLINE 取证包解析校验逻辑。
// 【上下游】被 warroom.js 调用，用于无网络/401 降级演练与本地 JSON 取证包回放。
// 【不变量】纯内存只读数据转换，不发起任何网络请求，不持久化敏感凭据。
// 【验证入口】在浏览器切换 MOCK / OFFLINE 模式或执行 node --test admin-console/warroom/test_warroom.mjs。

import { buildCapabilityMatrix, computeWorldTruncated } from './l121_live_adapter.js';
import { normalizeViewRows } from './warroom_contract.js';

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

  const fairplay = normalizeViewRows('fairplay', [
    {
      id: 901,
      at: Math.floor(Date.now() / 1000) - 45,
      owner: 'char_8821',
      category: 'SPEED_ANOMALY',
      observed: 22.5,
      allowance: 11.0,
      score: 86,
      verdict: 'REVIEW',
      previous: '0000000000000000',
      digest: 'mock_digest_901',
    },
    {
      id: 902,
      at: Math.floor(Date.now() / 1000) - 120,
      owner: 'char_4410',
      category: 'COOLDOWN_DRIFT',
      observed: 14.8,
      allowance: 10.0,
      score: 64,
      verdict: 'WATCH',
      previous: 'mock_digest_901',
      digest: 'mock_digest_902',
    },
  ]);

  const bans = normalizeViewRows('bans', [
    {
      id: 301,
      created_at: Math.floor(Date.now() / 1000) - 3600,
      expires_at: 0,
      target_type: 'ACCOUNT',
      target_value: 'acct_3019',
      reason: 'verified_packet_replay',
      actor: 'fairplay-auto',
      active: 1,
    },
  ]);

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

export function parseOfflineBundle(rawText, fileName = 'bundle.json') {
  const parsed = JSON.parse(rawText);
  if (!parsed || typeof parsed !== 'object') {
    throw new Error('取证包格式无效：顶层必须为 JSON 对象');
  }
  const live = Array.isArray(parsed.live) ? parsed.live[0] : parsed.live;
  const world = Array.isArray(parsed.world) ? parsed.world : [];
  const fairplay = normalizeViewRows('fairplay', Array.isArray(parsed.fairplay) ? parsed.fairplay : []);
  const bans = normalizeViewRows('bans', Array.isArray(parsed.bans) ? parsed.bans : []);
  const tuning = Array.isArray(parsed.tuning) ? parsed.tuning : [];
  const telemetry = Array.isArray(parsed.telemetry) ? parsed.telemetry : [];
  const role = parsed.role || 'GM_OPERATOR';
  const caps = buildCapabilityMatrix(role);

  return {
    status: 'OFFLINE_REPLAY',
    statusDetail: '取证包回放：' + fileName,
    meshRole: 'OFFLINE',
    session: {
      user: parsed.user || 'forensic-replay',
      role,
      expires: null,
      mode: 'offline-bundle',
    },
    capabilities: caps,
    live: live || null,
    views: { live: live ? [live] : [], world, fairplay, bans, tuning, telemetry },
    viewStates: {
      live: { status: live ? 'READY' : 'EMPTY', reason: null },
      world: { status: 'READY', reason: null },
      fairplay: { status: 'READY', reason: null },
      bans: { status: 'READY', reason: null },
      tuning: { status: 'READY', reason: null },
      telemetry: { status: 'READY', reason: null },
    },
    worldTruncated: computeWorldTruncated(world, live),
    frameCount: 0,
    lastSignalRevision: live && live.signalRevision !== undefined ? live.signalRevision : null,
    remainingSec: null,
    expiringSoon: false,
    pollDelayMs: 0,
    updatedAt: parsed.at ? parsed.at * 1000 : Date.now(),
  };
}
