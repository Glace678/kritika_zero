/* 【模块职责】定向回归商城扭蛋盘重置（0x8A88）的下架拦截、复式账本、5% 返点记账、重置硬上限与库存/档期回滚。
 * 【上游入口与下游输出】创建隔离临时 SQLite 库，通过 P12WaveRouter 派发 0x8A88 并核验余额、盘面表与双账本一致性。
 * 【线程模型与不变量】所有用例独占临时数据库并在 finally 清理，不读写正式存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 P12EntitlementTransactions.resetGachaBoardInTx 后以 java -ea 运行本类 main。
 */

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleProtocolDefaults;
import org.jfzr.session.Session;

public final class P12GachaResetHardeningRegression {
  private static final ZoneId SERVER_ZONE = ZoneId.of("Asia/Shanghai");
  private static final int OP_RESET = P12EconomyService.OP_CASHSHOP_RESET_GACHA_BOARD;
  private static int assertions;

  private P12GachaResetHardeningRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("P12GachaResetHardeningRegression failed: " + label);
    }
  }

  private static Session makeSession(int characterId, String account) {
    Session session = new Session("gacha-reset-test-" + characterId, null, null);
    session.characterId(characterId);
    session.playerSerial(characterId + 1000);
    session.account(account);
    return session;
  }

  private static int dispatchResetResult(Database db, Session session, long oidProduct) {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    byte[] body = new PacketWriter().u32((int) oidProduct).toByteArray();
    Map<String, Object> overrides = new LinkedHashMap<>();
    P12EconomyService.handleWave2(
        dao, session.characterId(), session, "CashShopSystem", new Packet(OP_RESET, body), overrides);
    check(overrides.containsKey("Result"), "0x8A88 returns Result override");
    return ((Number) overrides.get("Result")).intValue();
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql, Object... params) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement stmt = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        stmt.setObject(i + 1, params[i]);
      }
      try (ResultSet rs = stmt.executeQuery()) {
        check(rs.next(), "query returned row: " + sql);
        return rs.getLong(1);
      }
    }
  }

  private static long countTableRows(Database db, String table) throws Exception {
    try (Connection conn = db.open()) {
      if (!TradeModels.tableExists(conn, table)) {
        return 0L;
      }
    }
    return queryLong(db, "SELECT COUNT(*) FROM " + table);
  }

  private static void seedSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
        + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, gold INTEGER NOT NULL DEFAULT 0,"
        + " dia INTEGER NOT NULL DEFAULT 0, delete_at TEXT, updated_at TEXT)");
    exec(db, "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " account_id INTEGER, character_id INTEGER, product_id TEXT,"
        + " price_point INTEGER, cash_point_after INTEGER, result TEXT,"
        + " created_at TEXT DEFAULT CURRENT_TIMESTAMP)");
    exec(db, "CREATE TABLE direct_purchase_product(oid_product INTEGER PRIMARY KEY,"
        + " product_id TEXT, price INTEGER, discount_price INTEGER, is_cash_usable INTEGER,"
        + " is_gold_usable INTEGER DEFAULT 0, usable_class INTEGER DEFAULT 0,"
        + " is_buyable_vip INTEGER DEFAULT 0, sale_period_start TEXT DEFAULT '',"
        + " sale_period_end TEXT DEFAULT '', sale_period_micros INTEGER DEFAULT 0,"
        + " limit_week TEXT DEFAULT '', limit_time TEXT DEFAULT '',"
        + " purchase_limit INTEGER DEFAULT 0, account_max_quantity INTEGER DEFAULT 0,"
        + " purchase_interval INTEGER DEFAULT 0, limit_product_count INTEGER DEFAULT 0,"
        + " sold_count INTEGER DEFAULT 0, enabled INTEGER DEFAULT 1)");
    exec(db, "INSERT INTO account VALUES(1,'ResetTester',5000,0)");
    exec(db, "INSERT INTO game_character VALUES(701,1,'ResetTester',1,10000,0,NULL,'now')");
    exec(db, "INSERT INTO direct_purchase_product(oid_product,product_id,price,discount_price,"
        + "is_cash_usable,is_gold_usable,limit_product_count,sold_count,enabled) VALUES"
        + "(104100901,'#direct#',500,500,1,0,10,0,0)");
  }

  private static void verifyDisabledOfferRejected(Database db, Session alice) throws Exception {
    check(dispatchResetResult(db, alice, 104100901L) == 1, "enabled=0 returns Result=1");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 5000L,
        "enabled=0 keeps cash_point unchanged");
    check(countTableRows(db, "p12_gacha_board") == 0L, "enabled=0 creates 0 board rows");
    check(countTableRows(db, "economy_cash_double_entry_journal") == 0L,
        "enabled=0 writes 0 double-entry rows");
    check(countTableRows(db, "p12_cashshop_point_ledger") == 0L,
        "enabled=0 writes 0 point rebate rows");
  }

  private static void verifyEnabledOfferLedgerAndRebate(Database db, Session alice) throws Exception {
    exec(db, "UPDATE direct_purchase_product SET enabled=1 WHERE oid_product=104100901");
    check(dispatchResetResult(db, alice, 104100901L) == 0, "enabled=1 first reset returns Result=0");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 4500L,
        "first reset deducts 500 cash_point");
    check(queryLong(db, "SELECT reset_count FROM p12_gacha_board WHERE character_id=701") == 1L,
        "first reset sets reset_count=1");
    check(queryLong(db, "SELECT max_reset_count FROM p12_gacha_board WHERE character_id=701")
            == P12GachaBoardService.DEFAULT_MAX_RESET_COUNT,
        "first reset preserves max_reset_count=3");
    if (UnifiedGameLedgerRepository.enabled()) {
      check(queryLong(db, "SELECT COUNT(*) FROM economy_cash_double_entry_journal"
              + " WHERE reason_opcode=? AND source_account='account:1'"
              + " AND sink_account='system:p12_cashshop' AND asset_type='CASH'"
              + " AND delta_amount=-500 AND balance_after=4500 AND side=-1", OP_RESET) == 1L,
          "first reset writes -500 debit journal row");
      check(queryLong(db, "SELECT COUNT(*) FROM economy_cash_double_entry_journal"
              + " WHERE reason_opcode=? AND source_account='account:1'"
              + " AND sink_account='system:p12_cashshop' AND asset_type='CASH'"
              + " AND delta_amount=500 AND side=1", OP_RESET) == 1L,
          "first reset writes +500 credit journal row");
    }
    check(queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger"
            + " WHERE account_id=1 AND character_id=701 AND oid_product=104100901"
            + " AND spent_points=500 AND rebate_points=25 AND status='PENDING'") == 1L,
        "first reset writes 5% PENDING point rebate (25)");
  }

  private static void verifyResetHardLimitRollback(Database db, Session alice) throws Exception {
    check(dispatchResetResult(db, alice, 104100901L) == 0, "second reset succeeds");
    check(dispatchResetResult(db, alice, 104100901L) == 0, "third reset succeeds");
    check(queryLong(db, "SELECT reset_count FROM p12_gacha_board WHERE character_id=701") == 3L,
        "reset_count reaches 3");
    check(queryLong(db, "SELECT max_reset_count FROM p12_gacha_board WHERE character_id=701") == 3L,
        "max_reset_count remains 3 after 3 resets");

    long cashBefore = queryLong(db, "SELECT cash_point FROM account WHERE id=1");
    long soldBefore = queryLong(db, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=104100901");
    long journalBefore = countTableRows(db, "economy_cash_double_entry_journal");
    long rebateBefore = countTableRows(db, "p12_cashshop_point_ledger");
    long purchaseLogBefore = countTableRows(db, "cash_purchase_log");

    check(dispatchResetResult(db, alice, 104100901L) == 1, "fourth reset rejected at max_reset_count");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashBefore,
        "over-limit reset rolls back cash_point");
    check(queryLong(db, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=104100901")
            == soldBefore,
        "over-limit reset rolls back sold_count");
    check(countTableRows(db, "economy_cash_double_entry_journal") == journalBefore,
        "over-limit reset writes 0 new double-entry rows");
    check(countTableRows(db, "p12_cashshop_point_ledger") == rebateBefore,
        "over-limit reset writes 0 new point rebate rows");
    check(countTableRows(db, "cash_purchase_log") == purchaseLogBefore,
        "over-limit reset writes 0 new purchase logs");
    check(queryLong(db, "SELECT reset_count FROM p12_gacha_board WHERE character_id=701") == 3L
            && queryLong(db, "SELECT max_reset_count FROM p12_gacha_board WHERE character_id=701") == 3L,
        "over-limit reset does not inflate reset_count or max_reset_count");
  }

  private static void verifyStockAndSaleWindowGuards(Database db) throws Exception {
    exec(db, "INSERT INTO account VALUES(2,'WindowTester',3000,0)");
    exec(db, "INSERT INTO game_character VALUES(702,2,'WindowTester',1,10000,0,NULL,'now')");
    Session bob = makeSession(702, "WindowTester");

    long journalBefore = countTableRows(db, "economy_cash_double_entry_journal");
    long rebateBefore = countTableRows(db, "p12_cashshop_point_ledger");

    // Exhausted global stock.
    exec(db, "UPDATE direct_purchase_product SET limit_product_count=3, sold_count=3 WHERE oid_product=104100901");
    check(dispatchResetResult(db, bob, 104100901L) == 1, "sold-out offer returns Result=1");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=2") == 3000L,
        "sold-out offer does not deduct cash");
    check(queryLong(db, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=104100901") == 3L,
        "sold-out offer does not increment sold_count");

    // Expired sale window.
    long expiredMicros = RoleProtocolDefaults.micros(LocalDateTime.now(SERVER_ZONE).minusHours(1));
    exec(db, "UPDATE direct_purchase_product SET limit_product_count=10, sold_count=3,"
        + " sale_period_micros=" + expiredMicros + " WHERE oid_product=104100901");
    check(dispatchResetResult(db, bob, 104100901L) == 1, "expired sale window returns Result=1");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=2") == 3000L,
        "expired sale window does not deduct cash");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_gacha_board WHERE character_id=702") == 0L,
        "rejected guards create 0 board rows");
    check(countTableRows(db, "economy_cash_double_entry_journal") == journalBefore,
        "rejected guards write 0 double-entry rows");
    check(countTableRows(db, "p12_cashshop_point_ledger") == rebateBefore,
        "rejected guards write 0 point rebate rows");
  }

  public static void main(String[] args) throws Exception {
    Path dbPath = Files.createTempFile("p12_gacha_reset_hardening_", ".db");
    Database db = new Database(dbPath.toString());
    try {
      seedSchema(db);
      Session alice = makeSession(701, "ResetTester");
      verifyDisabledOfferRejected(db, alice);
      verifyEnabledOfferLedgerAndRebate(db, alice);
      verifyResetHardLimitRollback(db, alice);
      verifyStockAndSaleWindowGuards(db);
      System.out.println("P12GachaResetHardeningRegression PASS (" + assertions + " assertions)");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
    }
  }
}
