/* 【模块职责】核对已移除契约的迟到到期通知、重复通知、重新授权与人物隔离。
 * 【上游入口与下游输出】运行正式契约接口，并从同一隔离 SQLite 读取状态和最后变更时间。
 * 【线程模型与不变量】通知按测试指定顺序到达；重放不可改变已生效的决定。
 * 【安全修改指南】两种移除与两种到期消息均须覆盖，勿用内存替代数据库断言。 */
package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.protocol.Packet;
import static org.jfzr.feature.ContractAndLuckyService.OP_CONTRACT_EXPIRED;
import static org.jfzr.feature.ContractAndLuckyService.OP_CONTRACT_REMOVE;
import static org.jfzr.feature.ContractAndLuckyService.OP_ITEM_PERIOD_EXPIRED;
import static org.jfzr.feature.ContractAndLuckyService.OP_ITEM_PERIOD_REMOVE;

public final class ContractLifecycleRegression {
  private static final long OWNER = 101L;
  private static final String ID = "timed-public-event";
  private ContractLifecycleRegression() {}

  public static void main(String[] args) throws Exception {
    var file = Files.createTempFile("phase22-contract-lifecycle-", ".db");
    try (var db = new Database(file.toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      run(db);
    } finally {
      Files.delete(file);
    }
  }

  public static void run(Database db) throws Exception {
    long now = 1000L;
    require(ContractAndLuckyService.createContract(db, OWNER, ID, "EVENT", now + 100, now), "create");
    assertChange(db, OP_CONTRACT_REMOVE, now + 1, "REMOVED", now + 1);
    assertChange(db, OP_ITEM_PERIOD_EXPIRED, now + 101, "REMOVED", now + 1);
    assertChange(db, OP_ITEM_PERIOD_REMOVE, now + 102, "REMOVED", now + 1);
    require(ContractAndLuckyService.createContract(db, OWNER, ID, "EVENT", now + 500, now + 200), "renew");
    assertChange(db, OP_CONTRACT_EXPIRED, now + 500, "EXPIRED", now + 500);
    assertChange(db, OP_ITEM_PERIOD_EXPIRED, now + 501, "EXPIRED", now + 500);
    assertChange(db, OP_ITEM_PERIOD_REMOVE, now + 502, "REMOVED", now + 502);
    var absent = ContractAndLuckyService.handleContractOp(db, OWNER + 1, OP_CONTRACT_REMOVE, ID, now);
    require(!absent.accepted() && absent.reason().equals("not_found"), "separate owner");
    var omitted = ContractAndLuckyService.handleContractOp(db, OWNER, 0, ID, now + 503);
    require(!omitted.accepted() && omitted.reason().equals("unsupported"), "non-contract opcode");
    assertChange(db, OP_CONTRACT_REMOVE, now + 504, "REMOVED", now + 502);
    assertPrematureExpiryRejected(db, now + 1000);
    assertCrossKindRejected(db, now + 2000);
    assertActiveRenewalNeverShortens(db, now + 3000);
    assertEmptyPacketRejected(db, now + 4000);
    System.out.println("Contract lifecycle: remove, late expiry, replay, renewal and owner isolation PASS");
  }

  private static void assertPrematureExpiryRejected(Database db, long now) throws Exception {
    require(ContractAndLuckyService.createContract(db, OWNER, "vip-early", "VIP", now + 86400, now), "create vip");
    var earlyContract = ContractAndLuckyService.handleContractOp(db, OWNER, OP_CONTRACT_EXPIRED, "vip-early", now + 100);
    require(!earlyContract.accepted() && "not_expired".equals(earlyContract.reason()), "premature contract expire");
    assertStoredRow(db, OWNER, "vip-early", "VIP", "ACTIVE", now + 86400, now);

    require(ContractAndLuckyService.createContract(db, OWNER, "item-early", "ITEM_PERIOD", now + 3600, now), "create item");
    var earlyItem = ContractAndLuckyService.handleContractOp(db, OWNER, OP_ITEM_PERIOD_EXPIRED, "item-early", now + 100);
    require(!earlyItem.accepted() && "not_expired".equals(earlyItem.reason()), "premature item expire");
    assertStoredRow(db, OWNER, "item-early", "ITEM_PERIOD", "ACTIVE", now + 3600, now);
  }

  private static void assertCrossKindRejected(Database db, long now) throws Exception {
    require(ContractAndLuckyService.createContract(db, OWNER, "std-contract", "CONTRACT", now + 100, now), "create std");
    require(ContractAndLuckyService.createContract(db, OWNER, "vip-contract", "VIP", now + 100, now), "create vip kind");
    require(ContractAndLuckyService.createContract(db, OWNER, "item-contract", "ITEM_PERIOD", now + 100, now), "create item kind");

    assertKindMismatch(db, OP_ITEM_PERIOD_EXPIRED, "std-contract", now + 200);
    assertKindMismatch(db, OP_ITEM_PERIOD_REMOVE, "std-contract", now + 200);
    assertStoredRow(db, OWNER, "std-contract", "CONTRACT", "ACTIVE", now + 100, now);

    assertKindMismatch(db, OP_ITEM_PERIOD_EXPIRED, "vip-contract", now + 200);
    assertKindMismatch(db, OP_ITEM_PERIOD_REMOVE, "vip-contract", now + 200);
    assertStoredRow(db, OWNER, "vip-contract", "VIP", "ACTIVE", now + 100, now);

    assertKindMismatch(db, OP_CONTRACT_EXPIRED, "item-contract", now + 200);
    assertKindMismatch(db, OP_CONTRACT_REMOVE, "item-contract", now + 200);
    assertStoredRow(db, OWNER, "item-contract", "ITEM_PERIOD", "ACTIVE", now + 100, now);
  }

  private static void assertKindMismatch(Database db, int op, String contractId, long eventTime) throws Exception {
    var result = ContractAndLuckyService.handleContractOp(db, OWNER, op, contractId, eventTime);
    require(!result.accepted() && "kind_mismatch".equals(result.reason()), "kind mismatch " + contractId);
  }

  private static void assertActiveRenewalNeverShortens(Database db, long now) throws Exception {
    require(ContractAndLuckyService.createContract(db, OWNER, "vip-renew", "VIP", now + 1000, now), "create renew");
    require(ContractAndLuckyService.createContract(db, OWNER, "vip-renew", "CONTRACT", now + 500, now + 10), "shorter renew");
    assertStoredRow(db, OWNER, "vip-renew", "VIP", "ACTIVE", now + 1000, now + 10);
    require(ContractAndLuckyService.createContract(db, OWNER, "vip-renew", "CONTRACT", now + 2000, now + 20), "longer renew");
    assertStoredRow(db, OWNER, "vip-renew", "VIP", "ACTIVE", now + 2000, now + 20);
  }

  private static void assertEmptyPacketRejected(Database db, long now) throws Exception {
    var emptyExpire = ContractAndLuckyService.handlePacket(db, OWNER, new Packet(OP_CONTRACT_EXPIRED, new byte[0]), now);
    require(!emptyExpire.accepted() && "invalid_contract".equals(emptyExpire.reason()), "empty expire packet");
    var emptyRemove = ContractAndLuckyService.handlePacket(db, OWNER, new Packet(OP_CONTRACT_REMOVE, new byte[0]), now);
    require(!emptyRemove.accepted() && "invalid_contract".equals(emptyRemove.reason()), "empty remove packet");
    var nulOnly = ContractAndLuckyService.handlePacket(db, OWNER, new Packet(OP_CONTRACT_EXPIRED, new byte[8]), now);
    require(!nulOnly.accepted() && "invalid_contract".equals(nulOnly.reason()), "nul-only packet");
    byte[] oversized = "x".repeat(129).getBytes(StandardCharsets.UTF_8);
    var tooLong = ContractAndLuckyService.handlePacket(db, OWNER, new Packet(OP_CONTRACT_REMOVE, oversized), now);
    require(!tooLong.accepted() && "invalid_contract".equals(tooLong.reason()), "oversized packet");
    try (var conn = db.open();
         var query = conn.prepareStatement("SELECT count(*) FROM e2_contracts WHERE contract_id='default'")) {
      try (var rows = query.executeQuery()) {
        require(rows.next() && rows.getInt(1) == 0, "no default contract row");
      }
    }
  }

  private static void assertStoredRow(Database db, long owner, String contractId,
      String kind, String status, long expiresAt, long updatedAt) throws Exception {
    String sql = "SELECT kind,status,expires_at,updated_at FROM e2_contracts WHERE character_id=? AND contract_id=?";
    try (var conn = db.open(); var query = conn.prepareStatement(sql)) {
      query.setLong(1, owner);
      query.setString(2, contractId);
      try (var rows = query.executeQuery()) {
        require(rows.next()
            && kind.equals(rows.getString(1))
            && status.equals(rows.getString(2))
            && rows.getLong(3) == expiresAt
            && rows.getLong(4) == updatedAt, "stored row " + contractId);
      }
    }
  }

  private static void assertChange(Database db, int op, long eventTime, String status, long changedAt)
      throws Exception {
    var result = ContractAndLuckyService.handleContractOp(db, OWNER, op, ID, eventTime);
    require(result.accepted() && status.equals(result.fields().get("Status")), "receipt " + status);
    try (var conn = db.open();
         var query = conn.prepareStatement("SELECT status,updated_at FROM e2_contracts WHERE character_id=? AND contract_id=?")) {
      query.setLong(1, OWNER);
      query.setString(2, ID);
      try (var rows = query.executeQuery()) {
        require(rows.next() && rows.getString(1).equals(status) && rows.getLong(2) == changedAt,
            "stored " + status);
      }
    }
  }

  private static void require(boolean condition, String fact) {
    if (!condition) {
      throw new AssertionError(fact);
    }
  }
}
