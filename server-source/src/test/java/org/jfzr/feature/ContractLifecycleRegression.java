/* 【模块职责】核对已移除契约的迟到到期通知、重复通知、重新授权与人物隔离。
 * 【上游入口与下游输出】运行正式契约接口，并从同一隔离 SQLite 读取状态和最后变更时间。
 * 【线程模型与不变量】通知按测试指定顺序到达；重放不可改变已生效的决定。
 * 【安全修改指南】两种移除与两种到期消息均须覆盖，勿用内存替代数据库断言。 */
package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import static org.jfzr.feature.ContractAndLuckyService.OP_CONTRACT_EXPIRED;
import static org.jfzr.feature.ContractAndLuckyService.OP_CONTRACT_REMOVE;
import static org.jfzr.feature.ContractAndLuckyService.OP_ITEM_PERIOD_EXPIRED;
import static org.jfzr.feature.ContractAndLuckyService.OP_ITEM_PERIOD_REMOVE;
import static org.jfzr.feature.ContractAndLuckyService.OP_LUCKY_CHANGE_NUMBER;
import static org.jfzr.feature.ContractAndLuckyService.OP_LUCKY_DRAW;
import static org.jfzr.feature.ContractAndLuckyService.OP_LUCKY_EVENT_EXPIRED;
import static org.jfzr.feature.ContractAndLuckyService.OP_LUCKY_RANK_INFO;
import static org.jfzr.feature.ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX;

public final class ContractLifecycleRegression {
  private static final long OWNER = 101L;
  private static final String ID = "timed-public-event";
  private ContractLifecycleRegression() {}

  public static void main(String[] args) throws Exception {
    var file = Files.createTempFile("phase22-contract-lifecycle-", ".db");
    try (var db = new Database(file.toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      if (args.length == 1) {
        submissionFault(db, args[0]);
      } else {
        run(db);
      }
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
    verifyRenewalAndExpiryGuard(db, now);
    verifyNobleMembershipRevokeSyncsAccountVip(db);
    verifyLuckyRoundScopedExpiryRecovery(db, now + 5000L);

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
    require(!earlyItem.accepted()
            && ("not_expired".equals(earlyItem.reason()) || "kind_mismatch".equals(earlyItem.reason())),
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

  private static void ensureFixtureCharacterTable(java.sql.Statement st) throws java.sql.SQLException {
    st.execute("CREATE TABLE IF NOT EXISTS game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
        + " delete_at TEXT, name TEXT, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, updated_at TEXT)");
  }

  private static void verifyNobleMembershipRevokeSyncsAccountVip(Database db) throws Exception {
    DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    long nowSec = System.currentTimeMillis() / 1000L;
    long charA = 701L;
    long charB = 702L;
    long accountId = 77L;
    try (var conn = db.open(); var st = conn.createStatement()) {
      ensureFixtureCharacterTable(st);
      st.execute("CREATE TABLE IF NOT EXISTS account_vip("
          + "account_id INTEGER PRIMARY KEY, vip_step INTEGER NOT NULL DEFAULT 1,"
          + " membership_expire TEXT DEFAULT '', noble_ticket_expire TEXT DEFAULT '')");
      st.execute("INSERT OR REPLACE INTO game_character(id, account_id, delete_at) VALUES"
          + "(" + charA + "," + accountId + ",NULL),(" + charB + "," + accountId + ",NULL)");
    }

    // 1. Single active noble membership -> 0xDC79 removes contract and invalidates account_vip.membership_expire
    long expA = ContractStore.extend(
        db, charA, "contract_noble_membership", "NOBLE_MEMBERSHIP", 30L * 86_400L, nowSec);
    String expAStr = Instant.ofEpochSecond(expA).atZone(DailyGrants.ZONE).toLocalDateTime().format(fmt);
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("INSERT OR REPLACE INTO account_vip(account_id, vip_step, membership_expire, noble_ticket_expire)"
          + " VALUES(" + accountId + ",1,'" + expAStr + "','')");
      require(CashShopCatalogPolicy.hasActiveVip(conn, accountId, DailyGrants.now()),
          "VIP active after noble membership contract granted");
    }

    var removedA = ContractStore.transition(
        db, charA, OP_CONTRACT_REMOVE, "contract_noble_membership", nowSec + 5L);
    require(removedA.accepted() && "REMOVED".equals(removedA.fields().get("Status")),
        "0xDC79 removes charA noble membership");
    try (var conn = db.open()) {
      require(!CashShopCatalogPolicy.hasActiveVip(conn, accountId, DailyGrants.now()),
          "CashShopCatalogPolicy.hasActiveVip returns false immediately after removing last noble contract");
      try (var q = conn.prepareStatement("SELECT membership_expire FROM account_vip WHERE account_id=?")) {
        q.setLong(1, accountId);
        try (var rs = q.executeQuery()) {
          require(rs.next() && rs.getString(1).isEmpty(),
              "account_vip.membership_expire cleared when no active noble contract remains");
        }
      }
    }

    // 2. Two characters hold active noble membership -> removing charA retains charB's expiry
    long expA2 = ContractStore.extend(
        db, charA, "contract_noble_membership", "NOBLE_MEMBERSHIP", 30L * 86_400L, nowSec + 10L);
    long expB = ContractStore.extend(
        db, charB, "contract_noble_membership", "NOBLE_MEMBERSHIP", 10L * 86_400L, nowSec + 10L);
    String expA2Str = Instant.ofEpochSecond(expA2).atZone(DailyGrants.ZONE).toLocalDateTime().format(fmt);
    String expBStr = Instant.ofEpochSecond(expB).atZone(DailyGrants.ZONE).toLocalDateTime().format(fmt);
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("UPDATE account_vip SET membership_expire='" + expA2Str + "' WHERE account_id=" + accountId);
    }

    var removedA2 = ContractStore.transition(
        db, charA, OP_CONTRACT_REMOVE, "contract_noble_membership", nowSec + 20L);
    require(removedA2.accepted(), "0xDC79 removes charA noble membership while charB remains active");
    try (var conn = db.open()) {
      require(CashShopCatalogPolicy.hasActiveVip(conn, accountId, DailyGrants.now()),
          "VIP remains active when another character on same account still holds noble membership");
      try (var q = conn.prepareStatement("SELECT membership_expire FROM account_vip WHERE account_id=?")) {
        q.setLong(1, accountId);
        try (var rs = q.executeQuery()) {
          require(rs.next() && expBStr.equals(rs.getString(1)),
              "account_vip.membership_expire updated to remaining charB expiry");
        }
      }
    }

    // 3. Removing remaining charB noble membership -> VIP immediately becomes false
    var removedB = ContractStore.transition(
        db, charB, OP_CONTRACT_REMOVE, "contract_noble_membership", nowSec + 30L);
    require(removedB.accepted(), "0xDC79 removes charB noble membership");
    try (var conn = db.open()) {
      require(!CashShopCatalogPolicy.hasActiveVip(conn, accountId, DailyGrants.now()),
          "VIP becomes false once last character's noble membership is removed");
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

  private static void submissionFault(Database db, String mode) throws Exception {
    boolean report = mode.startsWith("report-");
    String table = report ? "e2_user_reports" : "e2_cash_item_inputs";
    try (var conn = db.open(); var sql = conn.createStatement()) {
      ContractAndLuckySchema.ensure(conn);
      sql.execute("CREATE TRIGGER owned_submission_fault " + submissionTrigger(mode, table));
    }
    try {
      submit(db, report, 2000, false);
      throw new AssertionError("submission returned instead of reporting failed write " + mode);
    } catch (java.sql.SQLException expected) {
      require(expected.getMessage().contains("not recorded exactly"), "ordinary receipt failure lost");
    }
    try (var conn = db.open();
        var sql = conn.createStatement();
        var rows = sql.executeQuery("SELECT count(*) FROM " + table)) {
      require(rows.next() && rows.getInt(1) == 0, "partial submission survived");
    }
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("DROP TRIGGER owned_submission_fault");
    }
    require(submit(db, report, 2000, false).accepted(), "real retry");
    var repeat = submit(db, report, 3000, true);
    require(!repeat.accepted() && repeat.reason().equals(report ? "duplicate_report" : "duplicate_code"),
        "ordinary duplicate key");
    verifySubmission(db, report, table);
    System.out.println("PASS ordinary submission " + mode
        + " rollback, retry, duplicate and exact original fields");
  }

  private static String submissionTrigger(String mode, String table) {
    return switch (mode) {
      case "report-ignore", "cash-ignore" -> "BEFORE INSERT ON " + table + " BEGIN SELECT RAISE(IGNORE); END";
      case "report-reason" -> "AFTER INSERT ON " + table + " BEGIN UPDATE " + table + " SET reason='wrong'; END";
      case "report-status", "cash-status" ->
          "AFTER INSERT ON " + table + " BEGIN UPDATE " + table + " SET status='wrong'; END";
      case "cash-quantity" -> "AFTER INSERT ON " + table + " BEGIN UPDATE " + table + " SET quantity=999; END";
      case "cash-product" -> "AFTER INSERT ON " + table + " BEGIN UPDATE " + table + " SET product_key='wrong'; END";
      case "report-delete", "cash-delete" -> "AFTER INSERT ON " + table + " BEGIN DELETE FROM " + table + "; END";
      default -> throw new IllegalArgumentException(mode);
    };
  }

  private static ContractAndLuckyService.ActionResult submit(Database db, boolean report,
      long now, boolean alternate) throws java.sql.SQLException {
    if (report) {
      return ContractAndLuckyService.submitUserReport(db, 909L, "OwnedFixture", 2,
          alternate ? "different" : "普通𠀋文字", now);
    }
    return ContractAndLuckyService.submitCashItemInput(db, 909L, alternate ? "other" : "fixture-product",
        "owned synthetic input", alternate ? 9 : 2, now);
  }

  private static void verifySubmission(Database db, boolean report, String table) throws java.sql.SQLException {
    String fields = report ? "target_name,category,reason,status,created_at"
        : "product_key,quantity,input_code,status,created_at";
    try (var conn = db.open();
        var sql = conn.createStatement();
        var row = sql.executeQuery("SELECT " + fields + " FROM " + table)) {
      require(row.next(), "missing ordinary submission");
      require(row.getString(1).equals(report ? "OwnedFixture" : "fixture-product")
          && row.getInt(2) == 2
          && row.getString(3).equals(report ? "普通𠀋文字" : "owned synthetic input")
          && row.getString(4).equals(report ? "OPEN" : "RECORDED")
          && row.getLong(5) == 2000 && !row.next(), "ordinary submission mutated or duplicated");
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

  private static void verifyLuckyRoundScopedExpiryRecovery(Database db, long now) throws Exception {
    try (var conn = db.open(); var st = conn.createStatement()) {
      ensureFixtureCharacterTable(st);
      st.execute("INSERT OR REPLACE INTO game_character(id,account_id,name,gold,dia,updated_at)"
          + " VALUES(" + OWNER + ",1,'LuckyHero',10000,0,'now')");
      st.execute("INSERT OR REPLACE INTO p12_lucky_config(round_id,min_number,max_number,draw_cost_gold,fix_cost_gold,active)"
          + " VALUES(1,1,100,100,200,1)");
    }
    byte[] pick42 = new PacketWriter().u32(42).toByteArray();
    require(ContractAndLuckyService.handlePacket(db, OWNER, new Packet(OP_LUCKY_CHANGE_NUMBER, pick42), now).accepted(),
        "round 1 change number accepted");
    require(ContractAndLuckyService.handlePacket(db, OWNER, new Packet(OP_LUCKY_DRAW, new byte[0]), now + 1).accepted(),
        "round 1 draw accepted");

    // 第 1 轮触发过期后，同轮次写操作与榜单同步均应拦截
    var expired = ContractAndLuckyService.handlePacket(db, OWNER, new Packet(OP_LUCKY_EVENT_EXPIRED, new byte[0]), now + 2);
    require(expired.accepted() && Integer.valueOf(1).equals(expired.fields().get("ExpiredRoundId")),
        "round 1 expiry recorded");
    assertLuckyEventActive(db, 0, 1);
    assertLuckyOpRejected(db, OP_LUCKY_CHANGE_NUMBER, pick42, now + 3);
    assertLuckyOpRejected(db, OP_LUCKY_DRAW, new byte[0], now + 4);
    assertLuckyOpRejected(db, OP_LUCKY_REROLL_AFFIX, new byte[0], now + 5);
    var rankR1 = ContractAndLuckyService.handlePacket(db, OWNER, new Packet(OP_LUCKY_RANK_INFO, new byte[0]), now + 6);
    require(rankR1.accepted() && Boolean.FALSE.equals(rankR1.fields().get("SyncUI"))
        && Integer.valueOf(0).equals(rankR1.fields().get("_luckyRankCount")),
        "inactive rank request must still emit the official empty reply");

    // 切换至第 2 轮后，角色可正常改号、抽奖与重掷，并自动恢复 event_active=1
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("UPDATE p12_lucky_config SET active=0 WHERE round_id=1");
      st.execute("INSERT OR REPLACE INTO p12_lucky_config(round_id,min_number,max_number,draw_cost_gold,fix_cost_gold,active)"
          + " VALUES(2,1,100,100,200,1)");
    }
    var rankR2 = ContractAndLuckyService.handlePacket(db, OWNER, new Packet(OP_LUCKY_RANK_INFO, new byte[0]), now + 7);
    require(rankR2.accepted() && Boolean.TRUE.equals(rankR2.fields().get("SyncUI")), "round 2 rank active");
    require(ContractAndLuckyService.handlePacket(db, OWNER, new Packet(OP_LUCKY_CHANGE_NUMBER, pick42), now + 8).accepted(),
        "round 2 change number recovered");
    assertLuckyEventActive(db, 1, 1);
    require(ContractAndLuckyService.handlePacket(db, OWNER, new Packet(OP_LUCKY_DRAW, new byte[0]), now + 9).accepted(),
        "round 2 draw recovered");
    require(ContractAndLuckyService.handlePacket(db, OWNER, new Packet(OP_LUCKY_REROLL_AFFIX, new byte[0]), now + 10).accepted(),
        "round 2 reroll recovered");

    // 无活跃轮次时触发过期不得写入 -1 永久锁死未来新轮次
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("UPDATE p12_lucky_config SET active=0");
    }
    var idleExpired = ContractAndLuckyService.handlePacket(db, OWNER, new Packet(OP_LUCKY_EVENT_EXPIRED, new byte[0]), now + 11);
    require(idleExpired.accepted() && Integer.valueOf(0).equals(idleExpired.fields().get("ExpiredRoundId")),
        "unconfigured expiry does not lock future rounds");
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("INSERT OR REPLACE INTO p12_lucky_config(round_id,min_number,max_number,draw_cost_gold,fix_cost_gold,active)"
          + " VALUES(3,1,100,100,200,1)");
    }
    require(ContractAndLuckyService.handlePacket(db, OWNER, new Packet(OP_LUCKY_CHANGE_NUMBER, pick42), now + 12).accepted(),
        "round 3 remains open after idle expiry");
  }

  private static void assertLuckyOpRejected(Database db, int op, byte[] body, long now) throws Exception {
    var res = ContractAndLuckyService.handlePacket(db, OWNER, new Packet(op, body), now);
    require(!res.accepted() && "event_expired".equals(res.reason()),
        "same round must reject op 0x" + Integer.toHexString(op));
  }

  private static void assertLuckyEventActive(Database db, int expectedActive, int expectedExpiredRound) throws Exception {
    try (var conn = db.open();
         var q1 = conn.prepareStatement("SELECT event_active FROM e2_lucky_state WHERE character_id=?");
         var q2 = conn.prepareStatement("SELECT expired_round_id FROM e2_lucky_affix_state WHERE character_id=?")) {
      q1.setLong(1, OWNER);
      try (var rs = q1.executeQuery()) {
        require(rs.next() && rs.getInt(1) == expectedActive, "e2_lucky_state.event_active=" + expectedActive);
      }
      q2.setLong(1, OWNER);
      try (var rs = q2.executeQuery()) {
        require(rs.next() && rs.getInt(1) == expectedExpiredRound,
            "e2_lucky_affix_state.expired_round_id=" + expectedExpiredRound);
      }
    }
  }

  private static void require(boolean condition, String fact) {
    if (!condition) {
      throw new AssertionError(fact);
    }
  }
}
