// 职责：离线只读黑金应急演练引擎，提供三类预案计算、Maker-Checker 双人复核与 SHA-256 审计链。
// 上下游：供 admin-console/quarantine/quarantine.js 与 test_quarantine.mjs 导入，不依赖任何外部包或网络。
// 线程/不变量：纯内存只读计算，强制锁定 mode="DRY-RUN REHEARSAL"，严禁任何数据库写操作。
// 修改后的验证入口：node admin-console/quarantine/test_quarantine.mjs

export const DEFAULT_MODE = "DRY-RUN REHEARSAL";
export const GENESIS_HASH = "0".repeat(64);
export const SUPPORTED_CHANNELS = Object.freeze(["AUCTION_HOUSE", "P2P_TRADE", "GUILD_STORAGE"]);

const CHANNEL_LABELS = Object.freeze({
  AUCTION_HOUSE: "拍卖行 (AUCTION_HOUSE)",
  P2P_TRADE: "点对点交易 (P2P_TRADE)",
  GUILD_STORAGE: "公会仓库 (GUILD_STORAGE)",
});

const DEFAULT_RELEASE_CONDITIONS = Object.freeze([
  "确认刷金漏洞补丁已上线",
  "黑金批次冻结清单已完成复核",
  "双人 GM 签核解除熔断",
]);

const SHA256_K = new Uint32Array([
  0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
  0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
  0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
  0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
  0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
  0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
  0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
  0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
]);
const SHA256_INIT = [0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19];
const rotr = (val, bits) => (val >>> bits) | (val << (32 - bits));

function sha256CompressBlock(state, view, offset, w) {
  for (let i = 0; i < 16; i += 1) { w[i] = view.getUint32(offset + i * 4, false); }
  for (let i = 16; i < 64; i += 1) {
    const s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^ (w[i - 15] >>> 3);
    const s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^ (w[i - 2] >>> 10);
    w[i] = (w[i - 16] + s0 + w[i - 7] + s1) >>> 0;
  }
  let [a, b, c, d, e, f, g, h] = state;
  for (let i = 0; i < 64; i += 1) {
    const s1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
    const t1 = (h + s1 + ((e & f) ^ (~e & g)) + SHA256_K[i] + w[i]) >>> 0;
    const s0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
    const t2 = (s0 + ((a & b) ^ (a & c) ^ (b & c))) >>> 0;
    h = g; g = f; f = e; e = (d + t1) >>> 0;
    d = c; c = b; b = a; a = (t1 + t2) >>> 0;
  }
  const next = [a, b, c, d, e, f, g, h];
  for (let i = 0; i < 8; i += 1) { state[i] = (state[i] + next[i]) >>> 0; }
}

export function sha256FallbackHex(text) {
  const bytes = new TextEncoder().encode(String(text));
  const paddedLen = Math.ceil((bytes.length + 9) / 64) * 64;
  const buf = new Uint8Array(paddedLen);
  buf.set(bytes);
  buf[bytes.length] = 0x80;
  const view = new DataView(buf.buffer);
  const bitLen = BigInt(bytes.length) * 8n;
  view.setUint32(paddedLen - 8, Number((bitLen >> 32n) & 0xffffffffn), false);
  view.setUint32(paddedLen - 4, Number(bitLen & 0xffffffffn), false);
  const state = new Uint32Array(SHA256_INIT);
  const w = new Uint32Array(64);
  for (let off = 0; off < paddedLen; off += 64) { sha256CompressBlock(state, view, off, w); }
  return Array.from(state, (n) => n.toString(16).padStart(8, "0")).join("");
}

export async function sha256Hex(text) {
  const payload = String(text);
  if (globalThis.crypto && globalThis.crypto.subtle) {
    const digest = await globalThis.crypto.subtle.digest("SHA-256", new TextEncoder().encode(payload));
    return Array.from(new Uint8Array(digest), (b) => b.toString(16).padStart(2, "0")).join("");
  }
  return sha256FallbackHex(payload);
}

export function canonicalJson(value) {
  if (value === null || typeof value !== "object") {
    return JSON.stringify(value);
  }
  if (Array.isArray(value)) {
    return `[${value.map((item) => canonicalJson(item)).join(",")}]`;
  }
  const keys = Object.keys(value).sort();
  return `{${keys.map((k) => `${JSON.stringify(k)}:${canonicalJson(value[k])}`).join(",")}}`;
}

export function createRehearsalSession() {
  return Object.freeze({
    mode: DEFAULT_MODE,
    readOnly: true,
    allowProductionWrites: false,
    createdAt: new Date().toISOString(),
  });
}

function assertValidSnapshot(snapshot) {
  if (!snapshot || typeof snapshot !== "object" || !Array.isArray(snapshot.transactions)) {
    throw new Error("快照数据无效：必须包含 transactions 数组");
  }
}

function parseTimestampMs(raw) {
  if (typeof raw === "number" && Number.isFinite(raw)) {
    return raw;
  }
  const parsed = Date.parse(String(raw));
  if (Number.isNaN(parsed)) {
    throw new Error(`无效时间戳: ${raw}`);
  }
  return parsed;
}

export function rehearseCircuitBreaker(snapshot, options = {}) {
  assertValidSnapshot(snapshot);
  const rawChannels = Array.isArray(options.channels) ? options.channels : SUPPORTED_CHANNELS;
  const channels = rawChannels.filter((ch) => SUPPORTED_CHANNELS.includes(ch));
  if (channels.length === 0) {
    throw new Error("至少需要选择一个合法熔断渠道");
  }
  const scope = String(options.scope || "全服经济节点").trim();
  const durationMinutes = Math.max(5, Number(options.durationMinutes) || 60);
  const releaseConditions = Array.isArray(options.releaseConditions) && options.releaseConditions.length > 0
    ? options.releaseConditions
    : [...DEFAULT_RELEASE_CONDITIONS];

  const statsMap = new Map(channels.map((ch) => [ch, { count: 0, gold: 0, diamonds: 0, actors: new Set() }]));
  for (const tx of snapshot.transactions) {
    const bucket = statsMap.get(tx.channel);
    if (!bucket) { continue; }
    bucket.count += 1;
    bucket.gold += Number(tx.gold) || 0;
    bucket.diamonds += Number(tx.diamonds) || 0;
    if (tx.fromChar) { bucket.actors.add(tx.fromChar); }
    if (tx.toChar) { bucket.actors.add(tx.toChar); }
  }

  const allActors = new Set();
  const frozenChannels = channels.map((ch) => {
    const st = statsMap.get(ch);
    st.actors.forEach((a) => allActors.add(a));
    return {
      channel: ch, label: CHANNEL_LABELS[ch], scope, durationMinutes,
      affectedTxCount: st.count, blockedGold: st.gold, blockedDiamonds: st.diamonds,
      affectedPlayers: st.actors.size, releaseConditions,
    };
  });
  return {
    planType: "CIRCUIT_BREAKER", mode: DEFAULT_MODE, scope, durationMinutes, releaseConditions, frozenChannels,
    summary: {
      channelCount: frozenChannels.length,
      affectedTxCount: frozenChannels.reduce((s, r) => s + r.affectedTxCount, 0),
      blockedGold: frozenChannels.reduce((s, r) => s + r.blockedGold, 0),
      blockedDiamonds: frozenChannels.reduce((s, r) => s + r.blockedDiamonds, 0),
      affectedPlayers: allActors.size,
    },
  };
}

function seedTaintedAccounts(seeds) {
  const taintedAccounts = new Map();
  const freezeMap = new Map();
  for (const seed of seeds) {
    const charName = typeof seed === "string" ? seed : seed.characterName;
    const isObj = typeof seed === "object" && seed !== null;
    const seedBatch = isObj && seed.batchId ? seed.batchId : `SEED-${charName}`;
    taintedAccounts.set(charName, 0);
    freezeMap.set(seedBatch, {
      batchId: seedBatch,
      accountId: (isObj && seed.accountId) || charName,
      characterName: charName,
      taintDepth: 0,
      frozenGold: isObj ? Number(seed.gold) || 0 : 0,
      frozenDiamonds: isObj ? Number(seed.diamonds) || 0 : 0,
      frozenItems: isObj && Array.isArray(seed.items) ? [...seed.items] : [],
      reason: "黑金源头批次直接隔离",
    });
  }
  return { taintedAccounts, freezeMap };
}

function classifyQuarantineFlow(tx, taintedAccounts, maxHops, freezeMap, compList) {
  const srcDepth = taintedAccounts.get(tx.fromChar);
  if (srcDepth === undefined || srcDepth >= maxHops) { return; }
  const gold = Number(tx.gold) || 0;
  const diamonds = Number(tx.diamonds) || 0;
  if (tx.channel === "AUCTION_HOUSE" && tx.bonaFideThirdParty === true) {
    compList.push({
      accountId: tx.toAccount || tx.toChar,
      characterName: tx.toChar,
      originalTxId: tx.id,
      taintedGoldSeized: gold,
      compensateGold: gold,
      compensateDiamonds: diamonds,
      restoreItems: Array.isArray(tx.items) ? tx.items : [],
      basis: "拍卖行市价正常成交，属无辜善意第三方，追缴黑金后等额赔付",
    });
    return;
  }
  const nextDepth = srcDepth + 1;
  const prevDepth = taintedAccounts.get(tx.toChar);
  if (prevDepth === undefined || nextDepth < prevDepth) {
    taintedAccounts.set(tx.toChar, nextDepth);
  }
  const batchKey = tx.batchId || `BATCH-${tx.toChar}`;
  const entry = freezeMap.get(batchKey) || {
    batchId: batchKey, accountId: tx.toAccount || tx.toChar, characterName: tx.toChar,
    taintDepth: nextDepth, frozenGold: 0, frozenDiamonds: 0, frozenItems: [],
    reason: `污点传播第 ${nextDepth} 跳 (${tx.channel})`,
  };
  entry.frozenGold += gold;
  entry.frozenDiamonds += diamonds;
  if (Array.isArray(tx.items)) { entry.frozenItems.push(...tx.items); }
  freezeMap.set(batchKey, entry);
}

export function rehearseAssetQuarantine(snapshot, options = {}) {
  assertValidSnapshot(snapshot);
  const seeds = Array.isArray(options.taintSeeds) && options.taintSeeds.length > 0
    ? options.taintSeeds
    : (snapshot.taintSeeds || []);
  if (seeds.length === 0) {
    throw new Error("资产隔离预演需要至少一个污点源账号 (taintSeeds)");
  }
  const maxHops = Math.max(1, Number(options.maxHops) || 3);
  const { taintedAccounts, freezeMap } = seedTaintedAccounts(seeds);
  const innocentCompensations = [];
  const sortedTxs = [...snapshot.transactions].sort((a, b) => parseTimestampMs(a.ts) - parseTimestampMs(b.ts));
  for (const tx of sortedTxs) {
    classifyQuarantineFlow(tx, taintedAccounts, maxHops, freezeMap, innocentCompensations);
  }
  const freezeBatches = Array.from(freezeMap.values());
  return {
    planType: "ASSET_QUARANTINE", mode: DEFAULT_MODE, maxHops, freezeBatches, innocentCompensations,
    summary: {
      freezeBatchCount: freezeBatches.length,
      totalFrozenGold: freezeBatches.reduce((s, b) => s + b.frozenGold, 0),
      totalFrozenDiamonds: freezeBatches.reduce((s, b) => s + b.frozenDiamonds, 0),
      innocentThirdPartyCount: innocentCompensations.length,
      totalCompensateGold: innocentCompensations.reduce((s, c) => s + c.compensateGold, 0),
      totalCompensateDiamonds: innocentCompensations.reduce((s, c) => s + c.compensateDiamonds, 0),
    },
  };
}

function recordDelta(deltaMap, charName, goldChange, diamondChange) {
  let rec = deltaMap.get(charName);
  if (!rec) {
    rec = { characterName: charName, goldDelta: 0, diamondDelta: 0, revertedTxCount: 0 };
    deltaMap.set(charName, rec);
  }
  rec.goldDelta += goldChange;
  rec.diamondDelta += diamondChange;
  rec.revertedTxCount += 1;
}

function pushItemFlows(tx, itemFlows) {
  if (!Array.isArray(tx.items) || tx.items.length === 0) { return; }
  for (let j = 0; j < tx.items.length; j += 1) {
    const item = tx.items[j];
    itemFlows.push({
      txId: tx.id, ts: tx.ts, channel: tx.channel,
      itemId: item.itemId, itemName: item.itemName,
      quantity: Number(item.quantity) || 1,
      fromChar: tx.fromChar, toChar: tx.toChar,
      revertAction: `从 ${tx.toChar} 回收到 ${tx.fromChar}`,
    });
  }
}

export function rehearsePointInTimeRollback(snapshot, options = {}) {
  assertValidSnapshot(snapshot);
  const targetMs = parseTimestampMs(options.targetTimestamp);
  const channelFilter = Array.isArray(options.channels) && options.channels.length > 0
    ? new Set(options.channels)
    : null;
  const startedAt = performance.now();
  const deltaMap = new Map();
  const itemFlows = [];
  let revertedTxCount = 0;
  let grossGoldDelta = 0;
  let grossDiamondDelta = 0;

  for (let i = 0; i < snapshot.transactions.length; i += 1) {
    const tx = snapshot.transactions[i];
    const txMs = typeof tx.ts === "number" ? tx.ts : Date.parse(tx.ts);
    if (txMs <= targetMs) { continue; }
    if (channelFilter && !channelFilter.has(tx.channel)) { continue; }
    revertedTxCount += 1;
    const gold = Number(tx.gold) || 0;
    const diamonds = Number(tx.diamonds) || 0;
    grossGoldDelta += gold;
    grossDiamondDelta += diamonds;
    if (tx.fromChar) { recordDelta(deltaMap, tx.fromChar, gold, diamonds); }
    if (tx.toChar) { recordDelta(deltaMap, tx.toChar, -gold, -diamonds); }
    pushItemFlows(tx, itemFlows);
  }
  const elapsedMs = Number((performance.now() - startedAt).toFixed(2));
  const characterDeltas = Array.from(deltaMap.values());
  return {
    planType: "POINT_IN_TIME_ROLLBACK", mode: DEFAULT_MODE,
    targetTimestamp: new Date(targetMs).toISOString(),
    scannedTxCount: snapshot.transactions.length, revertedTxCount, elapsedMs, characterDeltas, itemFlows,
    summary: {
      affectedCharactersCount: characterDeltas.length, totalGoldDelta: grossGoldDelta,
      totalDiamondDelta: grossDiamondDelta, revertedItemFlowCount: itemFlows.length,
      revertedTxCount, elapsedMs,
    },
  };
}

function ticketCorePayload(src) {
  return {
    ticketId: src.ticketId, mode: src.mode, planType: src.planType,
    makerId: src.makerId, reason: src.reason, snapshotDigest: src.snapshotDigest,
    createdAt: src.createdAt, planResult: src.planResult,
  };
}

export async function createRehearsalTicket({ makerId, reason, planResult, snapshotDigest }) {
  const cleanMaker = String(makerId || "").trim();
  const cleanReason = String(reason || "").trim();
  if (!cleanMaker || !cleanReason) {
    throw new Error("发起人身份 (makerId) 与预演工单原因 (reason) 均不能为空");
  }
  if (!planResult || planResult.mode !== DEFAULT_MODE) {
    throw new Error("仅允许对 DRY-RUN REHEARSAL 预演结果生成工单");
  }
  const core = ticketCorePayload({
    ticketId: `QRT-${Date.now()}-${Math.floor(Math.random() * 9000 + 1000)}`,
    mode: DEFAULT_MODE, planType: planResult.planType, makerId: cleanMaker,
    reason: cleanReason, snapshotDigest: String(snapshotDigest || "UNSPECIFIED"),
    createdAt: new Date().toISOString(), planResult,
  });
  const fingerprint = await sha256Hex(canonicalJson(core));
  return Object.freeze({ ...core, fingerprint, status: "PENDING_REVIEW", locked: true, review: null });
}

export async function reviewRehearsalTicket({ ticket, checkerId, decision, reviewReason, confirmFingerprint }) {
  if (!ticket || ticket.status !== "PENDING_REVIEW") {
    throw new Error("仅待复核 (PENDING_REVIEW) 工单可执行签核");
  }
  const cleanChecker = String(checkerId || "").trim();
  const cleanReason = String(reviewReason || "").trim();
  if (!cleanChecker || !cleanReason) {
    throw new Error("复核人身份与复核意见均不能为空");
  }
  if (cleanChecker.toLowerCase() === ticket.makerId.toLowerCase()) {
    throw new Error("Maker-Checker 硬拒绝：复核人不能与发起人为同一人");
  }
  if (String(confirmFingerprint || "").trim() !== ticket.fingerprint) {
    throw new Error("Maker-Checker 硬拒绝：工单 SHA-256 指纹校验不匹配");
  }
  const recomputed = await sha256Hex(canonicalJson(ticketCorePayload(ticket)));
  if (recomputed !== ticket.fingerprint) {
    throw new Error("Maker-Checker 硬拒绝：工单载荷已被篡改，摘要不一致");
  }
  const normalizedDecision = decision === "APPROVE" ? "APPROVED" : "REJECTED";
  return Object.freeze({
    ...ticket, status: normalizedDecision,
    review: Object.freeze({
      checkerId: cleanChecker, decision: normalizedDecision, reviewReason: cleanReason,
      verifiedFingerprint: recomputed, reviewedAt: new Date().toISOString(),
    }),
  });
}

export async function appendAuditEntry(chain, { actor, action, ticketId, payload }) {
  const list = Array.isArray(chain) ? chain : [];
  const prevHash = list.length === 0 ? GENESIS_HASH : list[list.length - 1].entryHash;
  const payloadHash = await sha256Hex(canonicalJson(payload ?? null));
  const record = {
    index: list.length, timestamp: new Date().toISOString(),
    actor: String(actor || "SYSTEM"), action: String(action || "UNKNOWN"),
    ticketId: String(ticketId || "NONE"), payloadHash, prevHash,
  };
  const entryHash = await sha256Hex(canonicalJson(record));
  return [...list, Object.freeze({ ...record, entryHash })];
}

export async function verifyAuditChain(chain) {
  if (!Array.isArray(chain)) {
    return { valid: false, brokenIndex: 0, reason: "审计链非数组结构" };
  }
  let expectedPrev = GENESIS_HASH;
  for (let i = 0; i < chain.length; i += 1) {
    const item = chain[i];
    if (item.index !== i || item.prevHash !== expectedPrev) {
      return { valid: false, brokenIndex: i, reason: `第 ${i} 条审计记录前驱哈希或序号断裂`, expectedPrev, actualPrev: item.prevHash };
    }
    const { entryHash, ...body } = item;
    const expectedHash = await sha256Hex(canonicalJson(body));
    if (expectedHash !== entryHash) {
      return { valid: false, brokenIndex: i, reason: `第 ${i} 条审计记录内容被篡改，哈希校验失败`, expectedHash, actualHash: entryHash };
    }
    expectedPrev = entryHash;
  }
  return { valid: true, brokenIndex: -1, length: chain.length, tipHash: expectedPrev };
}

export async function exportApprovedPackage({ ticket, auditChain }) {
  if (!ticket || ticket.status !== "APPROVED") {
    throw new Error("仅已通过双人复核 (APPROVED) 的工单允许导出签核执行包");
  }
  const chainCheck = await verifyAuditChain(auditChain || []);
  if (!chainCheck.valid) {
    throw new Error(`审计链校验失败（位置 #${chainCheck.brokenIndex}），禁止导出执行包`);
  }
  const pkg = {
    schemaVersion: "quarantine-rehearsal/v1", mode: DEFAULT_MODE,
    executionPolicy: "OFFLINE_MANUAL_CHANGE_ONLY", exportedAt: new Date().toISOString(),
    ticket, auditTipHash: chainCheck.tipHash, auditLength: chainCheck.length,
  };
  const packageDigest = await sha256Hex(canonicalJson(pkg));
  return Object.freeze({ ...pkg, packageDigest });
}

export function buildSampleIncidentSnapshot() {
  return {
    snapshotId: "SNAP-20261230-AH-SWEEP-01",
    exportedAt: "2026-12-30T10:15:00.000Z",
    incidentNote: "工作室利用副本结算异常刷金并扫货拍卖行高价值强化石",
    taintSeeds: [
      { batchId: "BATCH-DUP-001", accountId: "ACC-9001", characterName: "StudioBot_A1", gold: 85000000, diamonds: 12000, items: [] },
      { batchId: "BATCH-DUP-002", accountId: "ACC-9002", characterName: "StudioBot_A2", gold: 42000000, diamonds: 6000, items: [] },
    ],
    transactions: [
      { id: "TX-1001", ts: "2026-12-30T10:00:10.000Z", channel: "P2P_TRADE", fromChar: "StudioBot_A1", toChar: "Mule_Transfer01", toAccount: "ACC-9010", gold: 30000000, diamonds: 2000, batchId: "BATCH-MULE-01", items: [{ itemId: 51001, itemName: "以太强化石 +15", quantity: 20 }] },
      { id: "TX-1002", ts: "2026-12-30T10:02:45.000Z", channel: "AUCTION_HOUSE", fromChar: "Mule_Transfer01", toChar: "InnocentKnight", toAccount: "ACC-3012", gold: 18500000, diamonds: 0, bonaFideThirdParty: true, items: [{ itemId: 88012, itemName: "极寒魔剑·传说", quantity: 1 }] },
      { id: "TX-1003", ts: "2026-12-30T10:05:20.000Z", channel: "GUILD_STORAGE", fromChar: "StudioBot_A2", toChar: "VaultKeeper_X", toAccount: "ACC-9025", gold: 25000000, diamonds: 3500, batchId: "BATCH-GUILD-02", items: [{ itemId: 62004, itemName: "魔力结晶箱", quantity: 50 }] },
      { id: "TX-1004", ts: "2026-12-30T10:08:00.000Z", channel: "AUCTION_HOUSE", fromChar: "StudioBot_A1", toChar: "InnocentMage", toAccount: "ACC-3088", gold: 12400000, diamonds: 500, bonaFideThirdParty: true, items: [{ itemId: 74009, itemName: "星界护符", quantity: 2 }] },
      { id: "TX-1005", ts: "2026-12-30T10:11:30.000Z", channel: "P2P_TRADE", fromChar: "VaultKeeper_X", toChar: "WashAccount_99", toAccount: "ACC-9099", gold: 15000000, diamonds: 1500, batchId: "BATCH-WASH-03", items: [{ itemId: 62004, itemName: "魔力结晶箱", quantity: 30 }] },
    ],
  };
}
