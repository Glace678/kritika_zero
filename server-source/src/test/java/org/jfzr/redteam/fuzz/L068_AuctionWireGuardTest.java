// 【模块职责】验证 L068 拍卖 Wire 事务外拦截审计落盘与 character_inventory.is_bound 实例级绑定校验。
// 【上游入口与下游输出】隔离临时 SQLite 上覆盖 L068_AuctionWireAuditAndBindGuard 与 P12MarketAudit 审计落盘路径。
// 【线程模型与不变量】单测独占临时目录，结束时恢复系统属性并清理临时文件，不触碰存量数据库或存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】以 java -ea org.jfzr.redteam.fuzz.L068_AuctionWireGuardTest 运行。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.P12MarketAudit;
import org.jfzr.redteam.guards.L068_AuctionWireAuditAndBindGuard;

public final class L068_AuctionWireGuardTest {
  private static int assertions;

  private L068_AuctionWireGuardTest() {}

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("L068_AuctionWireGuardTest failed: " + label);
    }
  }

  private static <T extends Throwable> T expectThrows(
      Class<T> expected, ThrowingRunnable action, String label) {
    assertions++;
    try {
      action.run();
    } catch (Throwable caught) {
      if (expected.isInstance(caught)) {
        return expected.cast(caught);
      }
      throw new AssertionError(
          "Expected " + expected.getSimpleName() + " for [" + label + "] but got " + caught,
          caught);
    }
    throw new AssertionError("Expected " + expected.getSimpleName() + " for [" + label + "]");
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

  private static void seedSchema(Database db, boolean withIsBoundColumn) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
        + " name TEXT, gold INTEGER NOT NULL DEFAULT 0)");
    exec(db, "INSERT INTO game_character VALUES(101,1,'AliceMain',100000),"
        + "(102,1,'AliceAlt',100000),(201,2,'BobMain',100000)");
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT,"
        + " InventoryTab TEXT, MarketCategory TEXT, MaxStackCount INTEGER DEFAULT 99)");
    exec(db, "INSERT INTO ItemInfo VALUES"
        + "(13,'Material_Ore_01','NONE','MATERIAL_TAB','040500',99)");
    String boundCol = withIsBoundColumn ? ", is_bound INTEGER" : "";
    exec(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " character_id INTEGER NOT NULL, item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL,"
        + " stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0,"
        + " tab INTEGER NOT NULL DEFAULT 3, slot_index INTEGER NOT NULL DEFAULT 0"
        + boundCol + ")");
  }

  private static void testSameAccountRollbackPersistsAudit(Path dir) throws Exception {
    Path dbFile = dir.resolve("same_account.db");
    try (Database db = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      seedSchema(db, true);
      try (Connection conn = db.open()) {
        P12MarketAudit.ensureAuditSchema(conn);
        conn.setAutoCommit(false);
        P12MarketAudit.SameAccountTradeException thrown = expectThrows(
            P12MarketAudit.SameAccountTradeException.class,
            () -> L068_AuctionWireAuditAndBindGuard.runWithOutOfTxAudit(
                db,
                conn,
                () -> {
                  try (Statement st = conn.createStatement()) {
                    st.executeUpdate("UPDATE game_character SET gold = gold - 5000 WHERE id = 102");
                  }
                  if (P12MarketAudit.isSameAccount(conn, 101L, 102L)) {
                    P12MarketAudit.logSameAccountBlocked(conn, "AUCTION_ESCROW", 101L, 102L, 7001L);
                    throw new P12MarketAudit.SameAccountTradeException(
                        "AUCTION_ESCROW", 7001L, 101L, 102L);
                  }
                  return 1;
                }),
            "same-account trade in autoCommit=false tx must throw SameAccountTradeException");
        check(thrown.refId() == 7001L && thrown.sellerId() == 101L && thrown.buyerId() == 102L,
            "original SameAccountTradeException metadata must be preserved");
      }
      long buyerGold = queryLong(db, "SELECT gold FROM game_character WHERE id=102");
      check(buyerGold == 100000L, "business gold deduction must be rolled back");
      long auditRows = queryLong(
          db,
          "SELECT count(*) FROM p12_market_audit_log WHERE event_type='SAME_ACCOUNT_BLOCK'"
              + " AND channel='AUCTION_ESCROW' AND ref_id=7001 AND seller_id=101"
              + " AND buyer_id=102 AND blocked=1");
      check(auditRows == 1L, "exactly 1 SAME_ACCOUNT_BLOCK audit row must be persisted out-of-tx");
    }
  }

  private static void testAbnormalPriceRollbackPersistsAudit(Path dir) throws Exception {
    Path dbFile = dir.resolve("abnormal_price.db");
    String prevHard = System.getProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP);
    System.setProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP, "10.0");
    try (Database db = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      seedSchema(db, true);
      try (Connection conn = db.open()) {
        P12MarketAudit.ensureAuditSchema(conn);
        try (Statement st = conn.createStatement()) {
          st.execute("INSERT INTO p12_market_deal_history"
              + "(channel,ref_id,item_id,unit_price,quantity,seller_id,buyer_id,settled_at)"
              + " VALUES('AUCTION_ESCROW',1,'Material_Ore_01',1000,1,101,201,1000),"
              + "('AUCTION_ESCROW',2,'Material_Ore_01',1000,1,101,301,1001),"
              + "('AUCTION_ESCROW',3,'Material_Ore_01',1000,1,101,401,1002)");
        }
        conn.setAutoCommit(false);
        P12MarketAudit.AbnormalPriceBlockedException thrown = expectThrows(
            P12MarketAudit.AbnormalPriceBlockedException.class,
            () -> L068_AuctionWireAuditAndBindGuard.runWithOutOfTxAudit(
                db,
                conn,
                () -> {
                  try (Statement st = conn.createStatement()) {
                    st.executeUpdate("UPDATE game_character SET gold = gold - 50000 WHERE id = 201");
                  }
                  P12MarketAudit.auditAuctionDealPrice(
                      conn, "AUCTION_BUYOUT", 8002L, 101L, 201L,
                      "Material_Ore_01", 50000L, 1, 2000L, true);
                  return 1;
                }),
            "abnormal price in autoCommit=false tx must throw AbnormalPriceBlockedException");
        check(thrown.refId() == 8002L && thrown.unitPrice() == 50000L
                && thrown.referencePrice() == 1000L,
            "original AbnormalPriceBlockedException metadata must be preserved");
      }
      long buyerGold = queryLong(db, "SELECT gold FROM game_character WHERE id=201");
      check(buyerGold == 100000L, "business gold deduction must be rolled back on abnormal price");
      long auditRows = queryLong(
          db,
          "SELECT count(*) FROM p12_market_audit_log WHERE event_type='ABNORMAL_PRICE'"
              + " AND channel='AUCTION_BUYOUT' AND ref_id=8002 AND item_id='Material_Ore_01'"
              + " AND unit_price=50000 AND reference_price=1000 AND blocked=1");
      check(auditRows == 1L, "exactly 1 ABNORMAL_PRICE audit row must be persisted out-of-tx");
    } finally {
      restoreProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP, prevHard);
    }
  }

  private static void testAuditWriteFailureNeverSwallowsSecurityException(Path dir)
      throws Exception {
    Path dbFile = dir.resolve("closed_audit.db");
    Database closedDb = new Database(dbFile.toString(), SoloBalance.VANILLA);
    closedDb.close();
    expectThrows(
        P12MarketAudit.SameAccountTradeException.class,
        () -> L068_AuctionWireAuditAndBindGuard.runWithOutOfTxAudit(
            closedDb,
            () -> {
              throw new P12MarketAudit.SameAccountTradeException(
                  "AUCTION_ESCROW", 9001L, 101L, 102L);
            }),
        "closed db audit failure must still rethrow SameAccountTradeException");
    expectThrows(
        P12MarketAudit.AbnormalPriceBlockedException.class,
        () -> L068_AuctionWireAuditAndBindGuard.runWithOutOfTxAudit(
            null,
            () -> {
              throw new P12MarketAudit.AbnormalPriceBlockedException(
                  "AUCTION_BUYOUT", 9002L, 101L, 201L, "Material_Ore_01", 50000L, 1000L, 50.0);
            }),
        "null db audit failure must still rethrow AbnormalPriceBlockedException");
    int ok = L068_AuctionWireAuditAndBindGuard.runWithOutOfTxAudit(null, () -> 42);
    check(ok == 42, "normal non-blocked action must return value directly");
  }

  private static void testMaterialBindGuardAndSplitIsolation(Path dir) throws Exception {
    Path dbFile = dir.resolve("material_bind.db");
    try (Database db = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      seedSchema(db, true);
      exec(db, "INSERT INTO character_inventory(id,character_id,item_id,item_row_id,stack_count,tab,slot_index,is_bound) VALUES"
          + "(10,101,'Material_Ore_01',13,5,3,0,1),"
          + "(11,101,'Material_Ore_01',13,5,3,1,0),"
          + "(12,101,'Material_Ore_01',13,3,3,2,NULL),"
          + "(13,101,'Material_Ore_01',13,3,3,3,-1),"
          + "(14,101,'Material_Ore_01',13,3,3,4,'bound')");
      try (Connection conn = db.open()) {
        expectThrows(
            IllegalArgumentException.class,
            () -> L068_AuctionWireAuditAndBindGuard.assertMaterialUnbound(conn, 101L, 10L),
            "BindType=NONE with is_bound=1 must be 100% blocked");
        L068_AuctionWireAuditAndBindGuard.assertMaterialUnbound(conn, 101L, 11L);
        check(true, "same-template unbound stack (rowId=11, is_bound=0) must be allowed");
        expectThrows(
            IllegalArgumentException.class,
            () -> L068_AuctionWireAuditAndBindGuard.assertMaterialUnbound(conn, 101L, 12L),
            "NULL is_bound must fail-closed");
        expectThrows(
            IllegalArgumentException.class,
            () -> L068_AuctionWireAuditAndBindGuard.assertMaterialUnbound(conn, 101L, 13L),
            "negative is_bound=-1 must fail-closed");
        expectThrows(
            IllegalArgumentException.class,
            () -> L068_AuctionWireAuditAndBindGuard.assertMaterialUnbound(conn, 101L, 14L),
            "non-integer text is_bound='bound' must fail-closed");
        expectThrows(
            IllegalArgumentException.class,
            () -> L068_AuctionWireAuditAndBindGuard.assertMaterialUnbound(conn, 201L, 11L),
            "wrong ownerId for rowId=11 must fail-closed");
        expectThrows(
            IllegalArgumentException.class,
            () -> L068_AuctionWireAuditAndBindGuard.assertMaterialUnbound(conn, 101L, 999L),
            "non-existent rowId must fail-closed");
      }
    }
  }

  private static void testMissingIsBoundColumnFailClosed(Path dir) throws Exception {
    Path dbFile = dir.resolve("missing_col.db");
    try (Database db = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      seedSchema(db, false);
      exec(db, "INSERT INTO character_inventory(id,character_id,item_id,item_row_id,stack_count,tab,slot_index)"
          + " VALUES(20,101,'Material_Ore_01',13,5,3,0)");
      try (Connection conn = db.open()) {
        expectThrows(
            IllegalArgumentException.class,
            () -> L068_AuctionWireAuditAndBindGuard.assertMaterialUnbound(conn, 101L, 20L),
            "missing character_inventory.is_bound column must fail-closed");
      }
    }
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void deleteTree(Path dir) {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // 临时测试目录清理失败不影响测试结果判定。
        }
      });
    } catch (Exception ignored) {
      // 临时测试目录遍历失败不影响测试结果判定。
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l068-auction-wire-guard-");
    try {
      testSameAccountRollbackPersistsAudit(tempDir);
      testAbnormalPriceRollbackPersistsAudit(tempDir);
      testAuditWriteFailureNeverSwallowsSecurityException(tempDir);
      testMaterialBindGuardAndSplitIsolation(tempDir);
      testMissingIsBoundColumnFailClosed(tempDir);
      System.out.println("L068_AuctionWireGuardTest PASSED (" + assertions + " assertions)");
    } finally {
      deleteTree(tempDir);
    }
  }
}
