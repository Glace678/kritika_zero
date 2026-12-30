/* 【模块职责】核对已移除契约的迟到到期通知、重复通知、重新授权与人物隔离。
 * 【上游入口与下游输出】运行正式契约接口，并从同一隔离 SQLite 读取状态和最后变更时间。
 * 【线程模型与不变量】通知按测试指定顺序到达；重放不可改变已生效的决定。
 * 【安全修改指南】两种移除与两种到期消息均须覆盖，勿用内存替代数据库断言。 */
package org.jfzr.feature;

import java.nio.file.Files;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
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
    verifyRenewalAndExpiryGuard(db, now);
    System.out.println("Contract lifecycle: remove, late expiry, replay, renewal and owner isolation PASS");
  }

  private static void verifyRenewalAndExpiryGuard(Database db, long now) throws Exception {
    String extId = "contract_skill_instrument";
    long firstExp = ContractStore.extend(db, OWNER, extId, "SKILL_INSTRUMENT", 1000L, now);
    require(firstExp == now + 1000L, "initial extend sets now + duration");
    long stackedExp = ContractStore.extend(db, OWNER, extId, "SKILL_INSTRUMENT", 300L, now + 100L);
    require(stackedExp == now + 1300L, "active extend stacks remaining duration");
    long recalcExp = ContractStore.extend(db, OWNER, extId, "SKILL_INSTRUMENT", 400L, now + 1500L);
    require(recalcExp == now + 1900L, "expired extend recalculates from nowEpoch");

    // Premature expiry notifications must be rejected without mutating status or updated_at.
    var earlyContract = ContractAndLuckyService.handleContractOp(
        db, OWNER, OP_CONTRACT_EXPIRED, extId, now + 1600L);
    require(!earlyContract.accepted() && "not_expired".equals(earlyContract.reason()),
        "early OP_CONTRACT_EXPIRED rejected");
    var earlyItem = ContractAndLuckyService.handleContractOp(
        db, OWNER, OP_ITEM_PERIOD_EXPIRED, extId, now + 1601L);
    require(!earlyItem.accepted() && "not_expired".equals(earlyItem.reason()),
        "early OP_ITEM_PERIOD_EXPIRED rejected");
    assertStoredRow(db, extId, "ACTIVE", now + 1500L, now + 1900L);

    // Seed linked cashshop entitlement & quota and verify same-tx revocation on valid expiry.
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS p12_cashshop_entitlement("
          + "character_id INTEGER NOT NULL, product_key TEXT NOT NULL, quantity INTEGER NOT NULL,"
          + " expires_at INTEGER NOT NULL, updated_at INTEGER NOT NULL,"
          + " PRIMARY KEY(character_id, product_key))");
      st.execute("CREATE TABLE IF NOT EXISTS p12_cashshop_quota("
          + "character_id INTEGER NOT NULL, quota_key TEXT NOT NULL, used_count INTEGER NOT NULL,"
          + " max_count INTEGER NOT NULL, last_purchased_at INTEGER NOT NULL,"
          + " expires_at INTEGER NOT NULL, updated_at INTEGER NOT NULL,"
          + " PRIMARY KEY(character_id, quota_key))");
      long futureMs = (now + 2500L) * 1000L;
      st.execute("INSERT OR REPLACE INTO p12_cashshop_entitlement VALUES("
          + OWNER + ",'" + extId + "',1," + futureMs + "," + futureMs + ")");
      st.execute("INSERT OR REPLACE INTO p12_cashshop_quota VALUES("
          + OWNER + ",'" + extId + "',1,0," + futureMs + "," + futureMs + "," + futureMs + ")");
    }
    var expiredOk = ContractAndLuckyService.handleContractOp(
        db, OWNER, OP_CONTRACT_EXPIRED, extId, now + 1900L);
    require(expiredOk.accepted() && "EXPIRED".equals(expiredOk.fields().get("Status")),
        "valid expiry accepted at expires_at");
    assertStoredRow(db, extId, "EXPIRED", now + 1900L, now + 1900L);
    long expectedMs = (now + 1900L) * 1000L;
    try (var conn = db.open()) {
      try (var q = conn.prepareStatement(
          "SELECT expires_at FROM p12_cashshop_entitlement WHERE character_id=? AND product_key=?")) {
        q.setLong(1, OWNER);
        q.setString(2, extId);
        try (var rs = q.executeQuery()) {
          require(rs.next() && rs.getLong(1) == expectedMs, "entitlement revoked on expiry");
        }
      }
      try (var q = conn.prepareStatement(
          "SELECT expires_at FROM p12_cashshop_quota WHERE character_id=? AND quota_key=?")) {
        q.setLong(1, OWNER);
        q.setString(2, extId);
        try (var rs = q.executeQuery()) {
          require(rs.next() && rs.getLong(1) == expectedMs, "quota revoked on expiry");
        }
      }
    }
  }

  private static void assertStoredRow(
      Database db, String contractId, String status, long updatedAt, long expiresAt)
      throws Exception {
    try (var conn = db.open();
         var query = conn.prepareStatement(
             "SELECT status,updated_at,expires_at FROM e2_contracts WHERE character_id=? AND contract_id=?")) {
      query.setLong(1, OWNER);
      query.setString(2, contractId);
      try (var rows = query.executeQuery()) {
        require(rows.next()
            && status.equals(rows.getString(1))
            && rows.getLong(2) == updatedAt
            && rows.getLong(3) == expiresAt,
            "stored row " + contractId + " " + status);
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
