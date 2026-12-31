// 职责：黑金应急只读演练隔离台零依赖 Node.js 自动化测试与 10,000 笔回滚性能压测套件。
// 上下游：直接导入同目录 rehearsal_engine.js，并静态审计 admin-console/quarantine/ 五项交付物。
// 线程/不变量：单进程顺序执行，全部断言零外部依赖、零网络访问、零生产库写入。
// 修改后的验证入口：node admin-console/quarantine/test_quarantine.mjs

import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

import {
  DEFAULT_MODE,
  SUPPORTED_CHANNELS,
  appendAuditEntry,
  buildSampleIncidentSnapshot,
  createRehearsalSession,
  createRehearsalTicket,
  exportApprovedPackage,
  rehearseAssetQuarantine,
  rehearseCircuitBreaker,
  rehearsePointInTimeRollback,
  reviewRehearsalTicket,
  sha256FallbackHex,
  sha256Hex,
  verifyAuditChain,
} from "./rehearsal_engine.js";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
let passedCount = 0;

async function runCase(name, fn) {
  await fn();
  passedCount += 1;
  console.log(`[PASS] ${name}`);
}

async function testReadOnlyDefaultsAndStaticAudit() {
  const session = createRehearsalSession();
  assert.equal(session.mode, "DRY-RUN REHEARSAL");
  assert.equal(session.readOnly, true);
  assert.equal(session.allowProductionWrites, false);
  assert.equal(Object.isFrozen(session), true);

  const requiredFiles = [
    "index.html",
    "quarantine.css",
    "rehearsal_engine.js",
    "quarantine.js",
    "test_quarantine.mjs",
  ];
  for (const file of requiredFiles) {
    const fullPath = path.join(__dirname, file);
    assert.equal(fs.existsSync(fullPath), true, `缺少交付文件: ${file}`);
    const content = fs.readFileSync(fullPath, "utf8");
    assert.ok(content.trim().length > 0, `交付文件为空: ${file}`);
    if (file.endsWith(".js") || file.endsWith(".mjs")) {
      const lineCount = content.split("\n").length;
      assert.ok(lineCount <= 450, `${file} 行数 ${lineCount} 超过 450 行上限`);
    }
    if (file !== "test_quarantine.mjs") {
      assert.equal(content.includes("/api/gm"), false, `${file} 禁止包含 /api/gm 写接口`);
      assert.equal(content.includes("jdbc:sqlite"), false, `${file} 禁止直连 SQLite`);
      assert.equal(/\bfetch\s*\(/.test(content), false, `${file} 禁止发起网络 fetch`);
    }
  }
}

async function testSha256Parity() {
  const samples = ["", "DRY-RUN REHEARSAL", "黑金隔离预演-SHA256-校验-2026"];
  for (const text of samples) {
    const expected = crypto.createHash("sha256").update(text, "utf8").digest("hex");
    assert.equal(await sha256Hex(text), expected);
    assert.equal(sha256FallbackHex(text), expected);
  }
}

async function testThreeEmergencyPlans() {
  const snapshot = buildSampleIncidentSnapshot();

  const breaker = rehearseCircuitBreaker(snapshot, {
    channels: SUPPORTED_CHANNELS,
    scope: "Realm-01",
    durationMinutes: 90,
  });
  assert.equal(breaker.mode, DEFAULT_MODE);
  assert.equal(breaker.frozenChannels.length, 3);
  assert.equal(breaker.summary.affectedTxCount, 5);
  assert.equal(breaker.summary.blockedGold, 100900000);
  assert.ok(breaker.releaseConditions.length >= 3);

  const quarantine = rehearseAssetQuarantine(snapshot, { maxHops: 3 });
  assert.equal(quarantine.mode, DEFAULT_MODE);
  assert.equal(quarantine.freezeBatches.length, 5);
  assert.equal(quarantine.innocentCompensations.length, 2);
  assert.equal(quarantine.summary.totalCompensateGold, 30900000);
  assert.equal(quarantine.summary.totalCompensateDiamonds, 500);

  const rollback = rehearsePointInTimeRollback(snapshot, {
    targetTimestamp: "2026-12-30T10:02:00.000Z",
  });
  assert.equal(rollback.mode, DEFAULT_MODE);
  assert.equal(rollback.revertedTxCount, 4);
  assert.equal(rollback.summary.affectedCharactersCount, 7);
  assert.equal(rollback.summary.totalGoldDelta, 70900000);
  assert.equal(rollback.summary.totalDiamondDelta, 5500);
  assert.equal(rollback.itemFlows.length, 4);
}

async function testMakerCheckerHardRejections() {
  const snapshot = buildSampleIncidentSnapshot();
  const planResult = rehearseAssetQuarantine(snapshot, { maxHops: 3 });
  const ticket = await createRehearsalTicket({
    makerId: "GM-Alpha",
    reason: "紧急隔离工作室黑金批次",
    planResult,
    snapshotDigest: "SNAP-DIGEST-001",
  });
  assert.equal(ticket.status, "PENDING_REVIEW");
  assert.equal(ticket.locked, true);

  await assert.rejects(
    () => reviewRehearsalTicket({
      ticket, checkerId: "gm-alpha", decision: "APPROVE",
      reviewReason: "尝试自审", confirmFingerprint: ticket.fingerprint,
    }),
    /复核人不能与发起人为同一人/
  );
  await assert.rejects(
    () => reviewRehearsalTicket({
      ticket, checkerId: "GM-Bravo", decision: "APPROVE",
      reviewReason: "错误指纹", confirmFingerprint: "f".repeat(64),
    }),
    /指纹校验不匹配/
  );
  const tamperedTicket = { ...ticket, reason: "被偷偷改写的工单理由" };
  await assert.rejects(
    () => reviewRehearsalTicket({
      ticket: tamperedTicket, checkerId: "GM-Bravo", decision: "APPROVE",
      reviewReason: "载荷被篡改", confirmFingerprint: ticket.fingerprint,
    }),
    /载荷已被篡改/
  );
  await assert.rejects(
    () => exportApprovedPackage({ ticket, auditChain: [] }),
    /仅已通过双人复核/
  );
}

async function testMakerCheckerApprovalAndExport() {
  const snapshot = buildSampleIncidentSnapshot();
  const planResult = rehearseAssetQuarantine(snapshot, { maxHops: 3 });
  const ticket = await createRehearsalTicket({
    makerId: "GM-Alpha", reason: "双人签核导出验证", planResult, snapshotDigest: "SNAP-DIGEST-002",
  });
  const approved = await reviewRehearsalTicket({
    ticket, checkerId: "GM-Bravo", decision: "APPROVE",
    reviewReason: "核对无误同意签核", confirmFingerprint: ticket.fingerprint,
  });
  assert.equal(approved.status, "APPROVED");

  await assert.rejects(
    () => reviewRehearsalTicket({
      ticket: approved, checkerId: "GM-Charlie", decision: "REJECT",
      reviewReason: "重复复核", confirmFingerprint: approved.fingerprint,
    }),
    /仅待复核/
  );

  let chain = [];
  chain = await appendAuditEntry(chain, {
    actor: "GM-Alpha", action: "CREATE_TICKET", ticketId: approved.ticketId, payload: { fp: approved.fingerprint },
  });
  chain = await appendAuditEntry(chain, {
    actor: "GM-Bravo", action: "APPROVE_TICKET", ticketId: approved.ticketId, payload: { decision: "APPROVED" },
  });
  const pkg = await exportApprovedPackage({ ticket: approved, auditChain: chain });
  assert.equal(pkg.mode, DEFAULT_MODE);
  assert.equal(pkg.executionPolicy, "OFFLINE_MANUAL_CHANGE_ONLY");
  assert.equal(pkg.packageDigest.length, 64);
}

async function testAuditChainTamperLocalization() {
  let chain = [];
  for (let i = 0; i < 4; i += 1) {
    chain = await appendAuditEntry(chain, {
      actor: `GM-${i}`,
      action: `STEP_${i}`,
      ticketId: `QRT-${i}`,
      payload: { seq: i },
    });
  }
  const okCheck = await verifyAuditChain(chain);
  assert.equal(okCheck.valid, true);
  assert.equal(okCheck.brokenIndex, -1);

  const tampered = chain.map((entry, idx) => (idx === 2 ? { ...entry, actor: "ATTACKER" } : entry));
  const badCheck = await verifyAuditChain(tampered);
  assert.equal(badCheck.valid, false);
  assert.equal(badCheck.brokenIndex, 2);

  await assert.rejects(
    () => exportApprovedPackage({
      ticket: { status: "APPROVED" },
      auditChain: tampered,
    }),
    /位置 #2/
  );
}

async function testTenThousandRollbackPerformance() {
  const baseMs = Date.parse("2026-12-30T10:00:00.000Z");
  const transactions = new Array(10000);
  for (let i = 0; i < 10000; i += 1) {
    const channel = SUPPORTED_CHANNELS[i % 3];
    transactions[i] = {
      id: `PERF-${i}`,
      ts: baseMs + i * 1000,
      channel,
      fromChar: `Char_${i % 400}`,
      toChar: `Char_${(i + 17) % 400}`,
      gold: 5000 + (i % 100) * 100,
      diamonds: i % 10 === 0 ? 50 : 0,
      items: i % 20 === 0 ? [{ itemId: 70000 + (i % 50), itemName: "强化结晶", quantity: 2 }] : [],
    };
  }
  const result = rehearsePointInTimeRollback(
    { snapshotId: "PERF-10K", transactions },
    { targetTimestamp: baseMs - 1 }
  );
  assert.equal(result.scannedTxCount, 10000);
  assert.equal(result.revertedTxCount, 10000);
  assert.equal(result.summary.affectedCharactersCount, 400);
  assert.equal(result.itemFlows.length, 500);
  assert.ok(result.elapsedMs <= 200, `10,000 笔回滚耗时 ${result.elapsedMs} ms 超过 200 ms 阈值`);
  console.log(`       10,000 笔回滚预演实测耗时: ${result.elapsedMs} ms (阈值 <= 200 ms)`);
}

async function main() {
  await runCase("默认只读模式锁定与五项交付物静态审计", testReadOnlyDefaultsAndStaticAudit);
  await runCase("WebCrypto 与纯 JS 回退 SHA-256 一致性", testSha256Parity);
  await runCase("三类应急预案离线计算准确性", testThreeEmergencyPlans);
  await runCase("Maker-Checker 硬拒绝策略验证", testMakerCheckerHardRejections);
  await runCase("Maker-Checker 双人签核与策略包导出", testMakerCheckerApprovalAndExport);
  await runCase("SHA-256 审计链防篡改精确位置定位", testAuditChainTamperLocalization);
  await runCase("10,000 笔交易时间点回滚压测 (<= 200 ms)", testTenThousandRollbackPerformance);
  console.log(`\n全部 ${passedCount} 项测试通过！`);
}

await main();
