import test from "node:test";
import assert from "node:assert/strict";

import {
  ERROR_CODES,
  OPERATOR_ROLES,
  QuarantineError,
  TICKET_STATES,
  approveTicket,
  canonicalJson,
  computePayloadSha256,
  createDraftTicket,
  createQuarantineController,
  deepClone,
  exportSignedPackage,
  rejectTicket,
  sha256Hex,
  submitTicket,
} from "./quarantine.js";

function samplePayload() {
  return {
    operation: "BLACK_GOLD_CIRCUIT_BREAKER",
    scope: {
      zone: "channel_01",
      target_accounts: ["acct_bad_01", "acct_bad_02"],
      freeze_market: true,
    },
    compensation: {
      currency: "gold",
      amount: 500000,
    },
    rollback_window_sec: 3600,
  };
}

function assertQuarantineError(error, expectedCode) {
  assert.ok(error instanceof QuarantineError, `应抛出 QuarantineError，实际为 ${error}`);
  assert.equal(error.code, expectedCode);
  return true;
}

test("正常双人签核导出流程：Maker + 不同 Checker + 正确指纹 -> 成功导出且三方摘要一致", async () => {
  const controller = createQuarantineController({
    now: () => "2026-12-30T12:00:00.000Z",
  });
  const payload = samplePayload();

  const draft = controller.createDraft({
    ticketId: "QT-2026-0001",
    actionPayload: payload,
    makerId: "gm_alice",
    makerRole: OPERATOR_ROLES.GM_OPERATOR,
    summary: "黑金熔断与临时隔离演练",
  });
  assert.equal(draft.state, TICKET_STATES.DRAFT);
  assert.equal(draft.payload_sha256, null);

  // 修改原始输入对象不得影响已创建的工单草稿
  payload.compensation.amount = 99999999;

  const submitted = await controller.submit("QT-2026-0001");
  assert.equal(submitted.state, TICKET_STATES.SUBMITTED);
  assert.match(submitted.payload_sha256, /^[0-9a-f]{64}$/);
  assert.equal(submitted.action_payload.compensation.amount, 500000);

  const approved = await controller.approve("QT-2026-0001", {
    checkerId: "gm_bob",
    checkerRole: OPERATOR_ROLES.SUPER_ADMIN,
    reason: "已核对涉事账号与赔付金额，确认离线执行",
    confirmedHash: submitted.payload_sha256,
  });
  assert.equal(approved.state, TICKET_STATES.APPROVED);
  assert.equal(approved.checker_confirmed_hash, submitted.payload_sha256);

  const { ticket, signedPackage, serializedJson } = await controller.exportPackage(
    "QT-2026-0001"
  );
  assert.equal(ticket.state, TICKET_STATES.EXPORTED);
  assert.equal(signedPackage.offline_only, true);
  assert.equal(signedPackage.state, TICKET_STATES.EXPORTED);
  assert.equal(signedPackage.payload_sha256, submitted.payload_sha256);
  assert.equal(signedPackage.checker.confirmed_hash, submitted.payload_sha256);

  const recomputed = await computePayloadSha256(signedPackage.action_payload);
  assert.equal(recomputed, signedPackage.payload_sha256);
  assert.equal(signedPackage.canonical_payload_json, canonicalJson(signedPackage.action_payload));
  assert.equal(JSON.parse(serializedJson).payload_sha256, submitted.payload_sha256);
});

test("规范化 JSON 键序无关性 & Node node:crypto 与 WebCrypto crypto.subtle.digest 一致性", async () => {
  const payloadA = {
    z: 1,
    a: { d: true, b: [3, 2, 1], c: "ok" },
    m: null,
  };
  const payloadB = {
    m: null,
    a: { c: "ok", b: [3, 2, 1], d: true },
    z: 1,
  };

  assert.equal(canonicalJson(payloadA), canonicalJson(payloadB));
  const nodeHash = await computePayloadSha256(payloadA);
  const webCryptoHash = await computePayloadSha256(payloadB, { preferWebCrypto: true });
  assert.match(nodeHash, /^[0-9a-f]{64}$/);
  assert.equal(nodeHash, webCryptoHash);

  const emptySha256 = await sha256Hex("");
  assert.equal(
    emptySha256,
    "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
  );
});

test("单人自审（含大小写与前后空白归一化）-> 100% 抛出 SELF_APPROVAL_FORBIDDEN 并记录拒绝审计", async () => {
  const controller = createQuarantineController();
  controller.createDraft({
    ticketId: "QT-2026-SELF",
    actionPayload: samplePayload(),
    makerId: "gm_alice",
    makerRole: OPERATOR_ROLES.GM_OPERATOR,
  });
  const submitted = await controller.submit("QT-2026-SELF");

  await assert.rejects(
    () =>
      controller.approve("QT-2026-SELF", {
        checkerId: " GM_ALICE  ",
        checkerRole: OPERATOR_ROLES.SUPER_ADMIN,
        reason: "尝试自审通过",
        confirmedHash: submitted.payload_sha256,
      }),
    (err) => assertQuarantineError(err, ERROR_CODES.SELF_APPROVAL_FORBIDDEN)
  );

  // 驳回同样禁止单人自审
  await assert.rejects(
    () =>
      controller.reject("QT-2026-SELF", {
        checkerId: "  Gm_AlIcE\t",
        checkerRole: OPERATOR_ROLES.GM_OPERATOR,
        reason: "尝试自行驳回",
      }),
    (err) => assertQuarantineError(err, ERROR_CODES.SELF_APPROVAL_FORBIDDEN)
  );

  assert.equal(controller.getTicket("QT-2026-SELF").state, TICKET_STATES.SUBMITTED);
  const denials = controller
    .getAuditEvents()
    .filter((ev) => ev.event_type === "DENIED");
  assert.equal(denials.length, 2);
  assert.equal(denials[0].error_code, ERROR_CODES.SELF_APPROVAL_FORBIDDEN);
  assert.equal(denials[1].error_code, ERROR_CODES.SELF_APPROVAL_FORBIDDEN);
});

test("跳过 Checker 在 DRAFT / SUBMITTED / REJECTED 态导出 -> 100% 抛出 CHECKER_APPROVAL_REQUIRED", async () => {
  const controller = createQuarantineController();

  // 1. DRAFT 态直接导出
  controller.createDraft({
    ticketId: "QT-SKIP-DRAFT",
    actionPayload: samplePayload(),
    makerId: "gm_alice",
    makerRole: OPERATOR_ROLES.GM_OPERATOR,
  });
  await assert.rejects(
    () => controller.exportPackage("QT-SKIP-DRAFT"),
    (err) => assertQuarantineError(err, ERROR_CODES.CHECKER_APPROVAL_REQUIRED)
  );

  // 2. SUBMITTED 态直接导出
  await controller.submit("QT-SKIP-DRAFT");
  await assert.rejects(
    () => controller.exportPackage("QT-SKIP-DRAFT"),
    (err) => assertQuarantineError(err, ERROR_CODES.CHECKER_APPROVAL_REQUIRED)
  );

  // 3. REJECTED 态直接导出
  const rejected = await controller.reject("QT-SKIP-DRAFT", {
    checkerId: "gm_bob",
    checkerRole: OPERATOR_ROLES.SUPER_ADMIN,
    reason: "影响范围过大，驳回工单",
  });
  assert.equal(rejected.state, TICKET_STATES.REJECTED);
  await assert.rejects(
    () => controller.exportPackage("QT-SKIP-DRAFT"),
    (err) => assertQuarantineError(err, ERROR_CODES.CHECKER_APPROVAL_REQUIRED)
  );

  const denials = controller
    .getAuditEvents()
    .filter((ev) => ev.event_type === "DENIED");
  assert.equal(denials.length, 3);
  for (const denial of denials) {
    assert.equal(denial.error_code, ERROR_CODES.CHECKER_APPROVAL_REQUIRED);
  }
});

test("提交后冻结对象不可原地修改，且篡改拷贝中的金额、目标账号或熔断范围 -> 100% 抛出 PAYLOAD_TAMPERED 或 FINGERPRINT_MISMATCH", async () => {
  const draft = createDraftTicket({
    ticketId: "QT-TAMPER-01",
    actionPayload: samplePayload(),
    makerId: "gm_alice",
    makerRole: OPERATOR_ROLES.GM_OPERATOR,
  });
  const submitted = await submitTicket(draft);

  // 1. 深冻结保护：原地修改深层字段直接抛出 TypeError
  assert.throws(() => {
    submitted.action_payload.compensation.amount = 1;
  }, TypeError);
  assert.throws(() => {
    submitted.action_payload.scope.target_accounts.push("acct_innocent");
  }, TypeError);

  // 2. 篡改 SUBMITTED 拷贝中的赔付金额 -> approveTicket 抛出 PAYLOAD_TAMPERED
  const tamperedSubmittedAmount = deepClone(submitted);
  tamperedSubmittedAmount.action_payload.compensation.amount = 999999;
  await assert.rejects(
    () =>
      approveTicket(tamperedSubmittedAmount, {
        checkerId: "gm_bob",
        checkerRole: OPERATOR_ROLES.SUPER_ADMIN,
        reason: "复核",
        confirmedHash: submitted.payload_sha256,
      }),
    (err) => assertQuarantineError(err, ERROR_CODES.PAYLOAD_TAMPERED)
  );

  // 3. 篡改 SUBMITTED 拷贝中的目标账号 -> approveTicket 抛出 PAYLOAD_TAMPERED
  const tamperedSubmittedTarget = deepClone(submitted);
  tamperedSubmittedTarget.action_payload.scope.target_accounts[0] = "acct_victim_99";
  await assert.rejects(
    () =>
      approveTicket(tamperedSubmittedTarget, {
        checkerId: "gm_bob",
        checkerRole: OPERATOR_ROLES.SUPER_ADMIN,
        reason: "复核",
        confirmedHash: submitted.payload_sha256,
      }),
    (err) => assertQuarantineError(err, ERROR_CODES.PAYLOAD_TAMPERED)
  );

  // 4. 正常批准后，篡改 APPROVED 拷贝中的熔断范围 -> exportSignedPackage 抛出 PAYLOAD_TAMPERED
  const approved = await approveTicket(submitted, {
    checkerId: "gm_bob",
    checkerRole: OPERATOR_ROLES.SUPER_ADMIN,
    reason: "复核通过",
    confirmedHash: submitted.payload_sha256,
  });
  const tamperedApprovedScope = deepClone(approved);
  tamperedApprovedScope.action_payload.scope.zone = "all_servers";
  await assert.rejects(
    () => exportSignedPackage(tamperedApprovedScope),
    (err) => assertQuarantineError(err, ERROR_CODES.PAYLOAD_TAMPERED)
  );

  // 5. 伪造 APPROVED 拷贝同时改写 action_payload 与 payload_sha256，但未匹配 checker_confirmed_hash -> FINGERPRINT_MISMATCH
  const forgedApproved = deepClone(approved);
  forgedApproved.action_payload.compensation.amount = 1234567;
  forgedApproved.payload_sha256 = await computePayloadSha256(forgedApproved.action_payload);
  await assert.rejects(
    () => exportSignedPackage(forgedApproved),
    (err) => assertQuarantineError(err, ERROR_CODES.FINGERPRINT_MISMATCH)
  );

  // 6. 复核人输入错误指纹 -> approveTicket 抛出 FINGERPRINT_MISMATCH
  await assert.rejects(
    () =>
      approveTicket(submitted, {
        checkerId: "gm_bob",
        checkerRole: OPERATOR_ROLES.SUPER_ADMIN,
        reason: "指纹输错",
        confirmedHash: "0".repeat(64),
      }),
    (err) => assertQuarantineError(err, ERROR_CODES.FINGERPRINT_MISMATCH)
  );
});

test("VIEWER 角色尝试发起、复核或驳回 -> 100% 抛出 INSUFFICIENT_ROLE", async () => {
  const controller = createQuarantineController();

  // VIEWER 发起工单
  assert.throws(
    () =>
      controller.createDraft({
        ticketId: "QT-VIEWER-01",
        actionPayload: samplePayload(),
        makerId: "viewer_carol",
        makerRole: OPERATOR_ROLES.VIEWER,
      }),
    (err) => assertQuarantineError(err, ERROR_CODES.INSUFFICIENT_ROLE)
  );

  // 正常发起并提交
  controller.createDraft({
    ticketId: "QT-VIEWER-02",
    actionPayload: samplePayload(),
    makerId: "gm_alice",
    makerRole: OPERATOR_ROLES.GM_OPERATOR,
  });
  const submitted = await controller.submit("QT-VIEWER-02");

  // VIEWER 批准
  await assert.rejects(
    () =>
      controller.approve("QT-VIEWER-02", {
        checkerId: "viewer_carol",
        checkerRole: OPERATOR_ROLES.VIEWER,
        reason: "只读角色尝试复核",
        confirmedHash: submitted.payload_sha256,
      }),
    (err) => assertQuarantineError(err, ERROR_CODES.INSUFFICIENT_ROLE)
  );

  // VIEWER 驳回
  await assert.rejects(
    () =>
      controller.reject("QT-VIEWER-02", {
        checkerId: "viewer_carol",
        checkerRole: OPERATOR_ROLES.VIEWER,
        reason: "只读角色尝试驳回",
      }),
    (err) => assertQuarantineError(err, ERROR_CODES.INSUFFICIENT_ROLE)
  );

  // 伪造 APPROVED 对象中将 checker_role 改为 VIEWER -> exportSignedPackage 拦截
  const approved = await approveTicket(submitted, {
    checkerId: "gm_bob",
    checkerRole: OPERATOR_ROLES.SUPER_ADMIN,
    reason: "正常批准",
    confirmedHash: submitted.payload_sha256,
  });
  const forgedViewerChecker = deepClone(approved);
  forgedViewerChecker.checker_role = OPERATOR_ROLES.VIEWER;
  await assert.rejects(
    () => exportSignedPackage(forgedViewerChecker),
    (err) => assertQuarantineError(err, ERROR_CODES.INSUFFICIENT_ROLE)
  );
});

test("边界约束：空白复核原因与逆向/跨态非法跳转均被硬拒绝", async () => {
  const draft = createDraftTicket({
    ticketId: "QT-EDGE-01",
    actionPayload: samplePayload(),
    makerId: "gm_alice",
    makerRole: OPERATOR_ROLES.GM_OPERATOR,
  });

  // DRAFT 不能直接 approve（跨态）
  await assert.rejects(
    () =>
      approveTicket(draft, {
        checkerId: "gm_bob",
        checkerRole: OPERATOR_ROLES.SUPER_ADMIN,
        reason: "跨态批准",
        confirmedHash: "a".repeat(64),
      }),
    (err) => assertQuarantineError(err, ERROR_CODES.INVALID_STATE_TRANSITION)
  );

  const submitted = await submitTicket(draft);

  // 空白原因必须拒绝
  await assert.rejects(
    () =>
      approveTicket(submitted, {
        checkerId: "gm_bob",
        checkerRole: OPERATOR_ROLES.SUPER_ADMIN,
        reason: "   \t\n ",
        confirmedHash: submitted.payload_sha256,
      }),
    (err) => assertQuarantineError(err, ERROR_CODES.REASON_REQUIRED)
  );

  // 重复提交 SUBMITTED（逆向/原地非法跳转）必须拒绝
  await assert.rejects(
    () => submitTicket(submitted),
    (err) => assertQuarantineError(err, ERROR_CODES.INVALID_STATE_TRANSITION)
  );

  // REJECTED 不能再转 APPROVED
  const rejected = await rejectTicket(submitted, {
    checkerId: "gm_bob",
    checkerRole: OPERATOR_ROLES.SUPER_ADMIN,
    reason: "驳回",
  });
  await assert.rejects(
    () =>
      approveTicket(rejected, {
        checkerId: "gm_charlie",
        checkerRole: OPERATOR_ROLES.SUPER_ADMIN,
        reason: "尝试复活已驳回工单",
        confirmedHash: submitted.payload_sha256,
      }),
    (err) => assertQuarantineError(err, ERROR_CODES.INVALID_STATE_TRANSITION)
  );

  // EXPORTED 不能重复导出
  const approved = await approveTicket(submitted, {
    checkerId: "gm_bob",
    checkerRole: OPERATOR_ROLES.SUPER_ADMIN,
    reason: "批准",
    confirmedHash: submitted.payload_sha256,
  });
  const exported = await exportSignedPackage(approved);
  await assert.rejects(
    () => exportSignedPackage(exported.ticket),
    (err) => assertQuarantineError(err, ERROR_CODES.INVALID_STATE_TRANSITION)
  );
});
