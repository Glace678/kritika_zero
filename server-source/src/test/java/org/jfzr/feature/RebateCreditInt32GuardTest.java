// 【模块职责】验证 0x1BAD 返利入账 SQL 32 位上限守卫与 CashShopStore 记账上限校验的原子回滚闭环。
// 【上游入口与下游输出】在隔离临时 SQLite 上调用 P12WaveRouter.dispatch、P12EconomyService 与 CashShopStore。
// 【线程模型与不变量】单测独占临时库，验证恰好 2147483647 成功、单笔/多笔超限与关账本超限均全量回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】以 java -ea org.jfzr.feature.RebateCreditInt32GuardTest 运行，不触碰正式存档。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class RebateCreditInt32GuardTest {
  private static final long ACCOUNT_ID = 20L;
  private static final int CHAR_ID = 2001;
  private static int assertions;

  private RebateCreditInt32GuardTest() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("RebateCreditInt32GuardTest failed: " + label);
    }
  }

  private static Session makeSession(int charId, long accountId, String name) {
    Session s = new Session("rebate-int32-" + charId, null, null);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 10);
    s.account(name);
    return s;
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static String queryString(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static int dispatchRebateClaim(Database db, Session actor) {
    List<Packet> sink = new ArrayList<>();
    byte[] body = new PacketWriter().u32(1).toByteArray();
    P12WaveRouter.dispatch(
        db, actor, new Packet(P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST, body), sink::add);
    check(!sink.isEmpty(), "0x1BAD must return a reply packet");
    Packet reply = sink.get(0);
    check(reply.opcode() == 0x3E6F, "0x1BAD reply opcode must be 0x3E6F");
    return (int) new PacketReader(reply.body()).u32();
  }

  private static void seedSchema(Database db, P12WaveStateDao dao) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, bound_cash_point INTEGER NOT NULL DEFAULT 0,"
        + " banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
        + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 70,"
        + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
        + " delete_at TEXT, updated_at TEXT)");
    exec(db, "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " account_id INTEGER, character_id INTEGER, product_id TEXT,"
        + " price_point INTEGER, cash_point_after INTEGER, result TEXT)");
    exec(db, "INSERT INTO account(id,login,cash_point,bound_cash_point,banned)"
        + " VALUES(" + ACCOUNT_ID + ",'Int32GuardUser',0,0,0)");
    exec(db, "INSERT INTO game_character(id,account_id,name,class_id,level,gold,dia,delete_at,updated_at)"
        + " VALUES(" + CHAR_ID + "," + ACCOUNT_ID + ",'Int32GuardUser',1,70,10000,0,NULL,'now')");
    P12EntitlementTransactions.ensurePointLedgerSchema(dao);
  }

  private static void insertPendingRebate(Database db, long purchaseLogId, long rebatePoints)
      throws Exception {
    long now = System.currentTimeMillis();
    exec(db, "INSERT INTO p12_cashshop_point_ledger("
        + "purchase_log_id,account_id,character_id,oid_product,spent_points,rebate_points,"
        + "status,created_at,claimed_at,updated_at) VALUES("
        + purchaseLogId + "," + ACCOUNT_ID + "," + CHAR_ID + ",2001,1000," + rebatePoints
        + ",'PENDING'," + now + ",0," + now + ")");
  }

  private static void verifyExactInt32Boundary(Database db, Session actor) throws Exception {
    exec(db, "UPDATE account SET cash_point = " + (Integer.MAX_VALUE - 25L)
        + " WHERE id = " + ACCOUNT_ID);
    insertPendingRebate(db, 1001L, 25L);

    int res = dispatchRebateClaim(db, actor);
    check(res == 0, "exact int32 boundary 0x1BAD succeeds with Result=0");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id = ?", ACCOUNT_ID)
            == (long) Integer.MAX_VALUE,
        "exact int32 boundary sets cash_point to 2147483647");
    check("CLAIMED".equals(queryString(db,
            "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id = 1001")),
        "exact int32 boundary transitions ledger row to CLAIMED");
    check(queryLong(db, "SELECT COUNT(*) FROM economy_cash_double_entry_journal"
            + " WHERE source_account='system:p12_cashshop_rebate' AND sink_account='account:20'"
            + " AND asset_type='CASH' AND reason_opcode=?",
            P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST) == 2L,
        "exact int32 boundary writes double-entry journal pair");
    check(queryLong(db, "SELECT count(*) FROM (SELECT tx_id,pair_no FROM economy_cash_double_entry_journal"
            + " GROUP BY tx_id,pair_no HAVING count(*)<>2 OR sum(delta_amount)<>0)") == 0L,
        "exact int32 boundary keeps all cash journal pairs balanced");
  }

  private static void verifySingleRowOverflowRollback(
      Database db, P12WaveStateDao dao, Session actor) throws Exception {
    long histBefore = queryLong(db,
        "SELECT COUNT(*) FROM p12_cashshop_point_history WHERE account_id = ?", ACCOUNT_ID);
    long journalBefore = queryLong(db,
        "SELECT COUNT(*) FROM economy_cash_double_entry_journal WHERE sink_account='account:20'");

    exec(db, "UPDATE account SET cash_point = 2147483640 WHERE id = " + ACCOUNT_ID);
    insertPendingRebate(db, 1002L, 10L);
    P12EconomyService.RebateClaimResult res = P12EconomyService.claimCashShopPointRebates(dao, CHAR_ID);
    check(!res.claimed() && res.resultCode() == 1,
        "2147483640 + 10 rejected with claimed=false, resultCode=1");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id = ?", ACCOUNT_ID) == 2147483640L,
        "2147483640 + 10 leaves cash_point unchanged");
    check("PENDING".equals(queryString(db,
            "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id = 1002")),
        "2147483640 + 10 rolls back ledger row to PENDING");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_point_history WHERE account_id = ?",
            ACCOUNT_ID) == histBefore,
        "2147483640 + 10 inserts no history row");
    check(queryLong(db, "SELECT COUNT(*) FROM economy_cash_double_entry_journal"
            + " WHERE sink_account='account:20'") == journalBefore,
        "2147483640 + 10 inserts no double-entry journal row");

    exec(db, "DELETE FROM p12_cashshop_point_ledger WHERE purchase_log_id = 1002");
    exec(db, "UPDATE account SET cash_point = " + Integer.MAX_VALUE + " WHERE id = " + ACCOUNT_ID);
    insertPendingRebate(db, 1003L, 1L);
    int plusOne = dispatchRebateClaim(db, actor);
    check(plusOne == 1, "2147483647 + 1 via 0x1BAD returns Result=1");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id = ?", ACCOUNT_ID)
            == (long) Integer.MAX_VALUE,
        "2147483647 + 1 leaves cash_point at 2147483647");
    check("PENDING".equals(queryString(db,
            "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id = 1003")),
        "2147483647 + 1 keeps ledger row PENDING");
    exec(db, "DELETE FROM p12_cashshop_point_ledger WHERE purchase_log_id = 1003");
  }

  private static void verifyMultiRowOverflowRollback(Database db, P12WaveStateDao dao)
      throws Exception {
    long histBefore = queryLong(db,
        "SELECT COUNT(*) FROM p12_cashshop_point_history WHERE account_id = ?", ACCOUNT_ID);
    long journalBefore = queryLong(db,
        "SELECT COUNT(*) FROM economy_cash_double_entry_journal WHERE sink_account='account:20'");

    exec(db, "UPDATE account SET cash_point = 100 WHERE id = " + ACCOUNT_ID);
    insertPendingRebate(db, 1004L, 1_500_000_000L);
    insertPendingRebate(db, 1005L, 1_500_000_000L);

    P12EconomyService.RebateClaimResult res = P12EconomyService.claimCashShopPointRebates(dao, CHAR_ID);
    check(!res.claimed() && res.resultCode() == 1,
        "multi-row sum > Integer.MAX_VALUE rejected with claimed=false, resultCode=1");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id = ?", ACCOUNT_ID) == 100L,
        "multi-row overflow leaves cash_point unchanged");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger"
            + " WHERE account_id = ? AND status = 'PENDING'", ACCOUNT_ID) == 2L,
        "multi-row overflow rolls back all ledger rows to PENDING");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_point_history WHERE account_id = ?",
            ACCOUNT_ID) == histBefore,
        "multi-row overflow inserts no history row");
    check(queryLong(db, "SELECT COUNT(*) FROM economy_cash_double_entry_journal"
            + " WHERE sink_account='account:20'") == journalBefore,
        "multi-row overflow inserts no double-entry journal row");
    exec(db, "DELETE FROM p12_cashshop_point_ledger WHERE purchase_log_id IN (1004, 1005)");
  }

  private static void verifyOverflowWithLedgerDisabled(Database db, P12WaveStateDao dao)
      throws Exception {
    long histBefore = queryLong(db,
        "SELECT COUNT(*) FROM p12_cashshop_point_history WHERE account_id = ?", ACCOUNT_ID);
    exec(db, "UPDATE account SET cash_point = 2147483640 WHERE id = " + ACCOUNT_ID);
    insertPendingRebate(db, 1006L, 10L);

    String prev = System.getProperty("jfzr.ledger.legacyFallback");
    System.setProperty("jfzr.ledger.legacyFallback", "true");
    try {
      P12EconomyService.RebateClaimResult res = P12EconomyService.claimCashShopPointRebates(dao, CHAR_ID);
      check(!res.claimed() && res.resultCode() == 1,
          "SQL guard rejects overflow even when double-entry ledger is disabled");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id = ?", ACCOUNT_ID) == 2147483640L,
          "ledger-disabled overflow leaves cash_point unchanged");
      check("PENDING".equals(queryString(db,
              "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id = 1006")),
          "ledger-disabled overflow rolls back ledger row to PENDING");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_point_history WHERE account_id = ?",
              ACCOUNT_ID) == histBefore,
          "ledger-disabled overflow inserts no history row");
    } finally {
      if (prev == null) {
        System.clearProperty("jfzr.ledger.legacyFallback");
      } else {
        System.setProperty("jfzr.ledger.legacyFallback", prev);
      }
      exec(db, "DELETE FROM p12_cashshop_point_ledger WHERE purchase_log_id = 1006");
    }
  }

  private static void verifyCreditJournalUpperBoundCheck(Database db) throws Exception {
    try (Connection conn = db.open()) {
      boolean cashRejected = false;
      try {
        CashShopStore.recordCashCreditJournalInTx(
            conn,
            P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST,
            null,
            ACCOUNT_ID,
            "p12_cashshop_rebate",
            10L,
            0L,
            (long) Integer.MAX_VALUE + 1L,
            0L);
      } catch (BusinessRejectionException expected) {
        cashRejected = true;
      }
      check(cashRejected, "validateCreditJournalArgs rejects cashAfter > Integer.MAX_VALUE");

      boolean boundRejected = false;
      try {
        CashShopStore.recordCashCreditJournalInTx(
            conn,
            P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
            null,
            ACCOUNT_ID,
            "cash_shop",
            0L,
            10L,
            0L,
            (long) Integer.MAX_VALUE + 1L);
      } catch (BusinessRejectionException expected) {
        boundRejected = true;
      }
      check(boundRejected, "validateCreditJournalArgs rejects boundAfter > Integer.MAX_VALUE");
    }
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("rebate-int32-guard-");
    Path dbPath = tmpDir.resolve("rebate-guard.db");
    Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      seedSchema(db, dao);
      Session actor = makeSession(CHAR_ID, ACCOUNT_ID, "Int32GuardUser");

      verifyExactInt32Boundary(db, actor);
      verifySingleRowOverflowRollback(db, dao, actor);
      verifyMultiRowOverflowRollback(db, dao);
      verifyOverflowWithLedgerDisabled(db, dao);
      verifyCreditJournalUpperBoundCheck(db);

      System.out.println("RebateCreditInt32GuardTest PASSED (" + assertions + " assertions)");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tmpDir);
    }
  }
}
