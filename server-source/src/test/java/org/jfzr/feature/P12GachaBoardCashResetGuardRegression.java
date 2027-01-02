/* 【模块职责】定向回归 0x8A88 扭蛋棋盘付费重置的活动窗守卫、重置上限守恒、严格阶梯 SKU 绑定与账本唯一性。
 * 【上游入口与下游输出】在隔离临时 SQLite 库上调用 P12EntitlementTransactions 与 P12WaveRouter，核对余额、销量、日志、账本与棋盘状态。
 * 【线程模型与不变量】所有用例独占临时数据库并在 finally 清理，不读写玩家正式存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 0x8A88 事务守卫后以 java -ea org.jfzr.feature.P12GachaBoardCashResetGuardRegression 运行。
 */

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class P12GachaBoardCashResetGuardRegression {
  private static final long TIER_1_OID = 104100901L;
  private static final long TIER_2_OID = 104100902L;
  private static int assertions;

  private P12GachaBoardCashResetGuardRegression() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("P12GachaBoardCashResetGuardRegression failed: " + label);
    }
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

  private static Session makeSession(int charId, long accountId, String account) {
    Session session = new Session("gacha-reset-guard-" + charId, null, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.playerSerial(charId * 10);
    session.account(account);
    return session;
  }

  private static int dispatchReset(P12WaveStateDao dao, Session actor, long oidProduct) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    Packet req =
        new Packet(
            P12EconomyService.OP_CASHSHOP_RESET_GACHA_BOARD,
            new PacketWriter().u32(oidProduct).toByteArray());
    P12EconomyService.handleWave2(
        dao, actor.characterId(), actor, "CashShopSystem", req, overrides);
    int result = ((Number) overrides.get("Result")).intValue();
    boolean synced = Boolean.TRUE.equals(overrides.get(P12StockSaveBridge.STOCK_CASH_SYNC_KEY));
    check(result == 0 ? synced : !synced, "0x8A88 STOCK_CASH_SYNC_KEY 与 Result 一致");
    return result;
  }

  private static void seedSchema(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
            + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
            + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, gold INTEGER NOT NULL DEFAULT 0,"
            + " dia INTEGER NOT NULL DEFAULT 0, delete_at TEXT, updated_at TEXT)");
    exec(
        db,
        "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " account_id INTEGER, character_id INTEGER, product_id TEXT,"
            + " price_point INTEGER, cash_point_after INTEGER, result TEXT,"
            + " created_at TEXT DEFAULT CURRENT_TIMESTAMP)");
    exec(
        db,
        "CREATE TABLE direct_purchase_product(oid_product INTEGER PRIMARY KEY,"
            + " product_id TEXT, price INTEGER, discount_price INTEGER, is_cash_usable INTEGER,"
            + " is_gold_usable INTEGER DEFAULT 0, usable_class INTEGER DEFAULT 0,"
            + " is_buyable_vip INTEGER DEFAULT 0, sale_period_start TEXT DEFAULT '',"
            + " sale_period_end TEXT DEFAULT '', sale_period_micros INTEGER DEFAULT 0,"
            + " limit_week TEXT DEFAULT '', limit_time TEXT DEFAULT '',"
            + " purchase_limit INTEGER DEFAULT 0, account_max_quantity INTEGER DEFAULT 0,"
            + " purchase_interval INTEGER DEFAULT 0, limit_product_count INTEGER DEFAULT 0,"
            + " sold_count INTEGER DEFAULT 0, enabled INTEGER DEFAULT 1)");
    exec(
        db,
        "INSERT INTO direct_purchase_product(oid_product,product_id,price,discount_price,"
            + "is_cash_usable,is_gold_usable,limit_product_count,sold_count,enabled) VALUES"
            + "(104100901,'#direct#',500,500,1,0,10,0,1),"
            + "(104100902,'#direct#',1000,1000,1,0,10,0,1)");
  }

  private static void verifyOriginalProbeInversion(Path dir) throws Exception {
    Path dbPath = dir.resolve("probe_inversion.db");
    Database db = new Database(dbPath.toString());
    try {
      seedSchema(db);
      P12WaveStateDao stateDao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      P12GachaBoardService.ensureSchema(stateDao);
      exec(db, "INSERT INTO account VALUES(200, 'gacha_tester', 10000, 0)");
      exec(db, "INSERT INTO game_character VALUES(2001, 200, 'gacha_tester', 1, 0, 0, NULL, 'now')");
      P12GachaBoardService.configureEventWindow(
          stateDao, P12GachaBoardService.DEFAULT_EVENT_ID, false, 0L, 0L);
      exec(
          db,
          "INSERT INTO p12_gacha_board(character_id, event_id, board_size, opened_mask,"
              + " grand_prize_mask, reset_count, max_reset_count, cell_rewards_json, updated_at)"
              + " VALUES(2001, 'P12_GACHA_DEFAULT', 16, 0, 1, 3, 3, '[]', 1000)");

      boolean ok =
          P12EntitlementTransactions.resetGachaBoardAtomic(
              stateDao, 2001, TIER_1_OID, P12GachaBoardService.DEFAULT_EVENT_ID, "gacha_tester");
      check(!ok, "原探针反转：活动关闭且已达 3/3 上限时 resetGachaBoardAtomic 必须返回 false");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=200") == 10000L,
          "原探针反转：账号点券严格保持 10000");
      check(queryLong(db, "SELECT reset_count FROM p12_gacha_board WHERE character_id=2001") == 3L,
          "原探针反转：reset_count 严格保持 3");
      check(queryLong(db, "SELECT max_reset_count FROM p12_gacha_board WHERE character_id=2001") == 3L,
          "原探针反转：max_reset_count 严格保持 3 不被抬高");
      check(queryLong(db, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=104100901") == 0L,
          "原探针反转：sold_count 保持 0");
      check(queryLong(db, "SELECT COUNT(*) FROM cash_purchase_log") == 0L,
          "原探针反转：cash_purchase_log 零新增");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
    }
  }

  private static void verifyWindowTierAndCapClosure(Path dir) throws Exception {
    Path dbPath = dir.resolve("window_tier_cap.db");
    Database db = new Database(dbPath.toString());
    try {
      seedSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      exec(db, "INSERT INTO account VALUES(1, 'alice', 5000, 0)");
      exec(db, "INSERT INTO game_character VALUES(101, 1, 'Alice', 1, 0, 0, NULL, 'now')");
      Session alice = makeSession(101, 1L, "alice");

      // 1. 活动未配置、关闭、过期均返回 Result=1 且零副作用
      check(dispatchReset(dao, alice, TIER_1_OID) == 1, "未配置 p12_event_config 时 0x8A88 返回 Result=1");
      P12GachaBoardService.configureEventWindow(
          dao, P12GachaBoardService.DEFAULT_EVENT_ID, false, 0L, 0L);
      check(dispatchReset(dao, alice, TIER_1_OID) == 1, "活动 enabled=0 时 0x8A88 返回 Result=1");
      long expiredEnd = System.currentTimeMillis() - 60_000L;
      P12GachaBoardService.configureEventWindow(
          dao, P12GachaBoardService.DEFAULT_EVENT_ID, true, expiredEnd - 60_000L, expiredEnd);
      check(dispatchReset(dao, alice, TIER_1_OID) == 1, "活动已过期时 0x8A88 返回 Result=1");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 5000L, "活动窗拦截零扣款");
      check(queryLong(db, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=104100901") == 0L,
          "活动窗拦截零销量递增");
      check(queryLong(db, "SELECT COUNT(*) FROM cash_purchase_log") == 0L, "活动窗拦截零购买日志");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_gacha_board WHERE character_id=101") == 0L,
          "活动窗拦截零棋盘写入");

      // 2. 开启活动窗
      P12GachaBoardService.configureEventWindow(
          dao, P12GachaBoardService.DEFAULT_EVENT_ID, true, 0L, 0L);

      // 3. reset_count == 0 错传次档 104100902 拒绝且零副作用
      check(dispatchReset(dao, alice, TIER_2_OID) == 1, "reset_count=0 错传 104100902 返回 Result=1");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 5000L, "reset_count=0 错档零扣款");
      check(queryLong(db, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=104100902") == 0L,
          "reset_count=0 错档零销量递增");

      // 4. reset_count == 0 传首档 104100901 成功：扣 500，reset_count=1, max_reset_count=3
      check(dispatchReset(dao, alice, TIER_1_OID) == 0, "reset_count=0 传 104100901 返回 Result=0");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 4500L, "首档扣 500 点券");
      check(queryLong(db, "SELECT reset_count FROM p12_gacha_board WHERE character_id=101") == 1L,
          "首档重置后 reset_count=1");
      check(queryLong(db, "SELECT max_reset_count FROM p12_gacha_board WHERE character_id=101") == 3L,
          "首档重置后 max_reset_count=3");
      check(queryLong(db, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=104100901") == 1L,
          "首档 sold_count 仅递增 1");
      check(queryLong(db, "SELECT COUNT(*) FROM cash_purchase_log WHERE result='OK'") == 1L,
          "首档购买日志仅写入 1 条");
      if (UnifiedGameLedgerRepository.enabled()) {
        check(
            queryLong(
                    db,
                    "SELECT COUNT(*) FROM economy_cash_double_entry_journal"
                        + " WHERE reason_opcode=? AND side=-1",
                    P12EconomyService.OP_CASHSHOP_RESET_GACHA_BOARD)
                == 1L,
            "首档 CashPointJournal 借方分录仅 1 条");
        check(
            queryLong(
                    db,
                    "SELECT COUNT(*) FROM economy_cash_double_entry_journal"
                        + " WHERE reason_opcode=? AND side=1",
                    P12EconomyService.OP_CASHSHOP_RESET_GACHA_BOARD)
                == 1L,
            "首档 CashPointJournal 贷方分录仅 1 条");
      }

      // 5. reset_count == 1 错传首档 104100901 拒绝且零副作用
      check(dispatchReset(dao, alice, TIER_1_OID) == 1, "reset_count=1 错传 104100901 返回 Result=1");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 4500L, "reset_count=1 错档零扣款");
      check(queryLong(db, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=104100901") == 1L,
          "reset_count=1 错档不递增 sold_count");
      check(queryLong(db, "SELECT reset_count FROM p12_gacha_board WHERE character_id=101") == 1L,
          "reset_count=1 错档不改变 reset_count");

      // 6. reset_count == 1 传次档 104100902 成功：扣 1000，reset_count=2, max_reset_count=3
      check(dispatchReset(dao, alice, TIER_2_OID) == 0, "reset_count=1 传 104100902 返回 Result=0");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 3500L, "第 2 次重置扣 1000 点券");
      check(queryLong(db, "SELECT reset_count FROM p12_gacha_board WHERE character_id=101") == 2L,
          "第 2 次重置后 reset_count=2");
      check(queryLong(db, "SELECT max_reset_count FROM p12_gacha_board WHERE character_id=101") == 3L,
          "第 2 次重置后 max_reset_count=3");
      check(queryLong(db, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=104100902") == 1L,
          "次档 sold_count 递增至 1");

      // 7. reset_count == 2 传次档 104100902 成功：扣 1000，reset_count=3, max_reset_count=3
      check(dispatchReset(dao, alice, TIER_2_OID) == 0, "reset_count=2 传 104100902 返回 Result=0");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 2500L, "第 3 次重置扣 1000 点券");
      check(queryLong(db, "SELECT reset_count FROM p12_gacha_board WHERE character_id=101") == 3L,
          "第 3 次重置后 reset_count=3");
      check(queryLong(db, "SELECT max_reset_count FROM p12_gacha_board WHERE character_id=101") == 3L,
          "第 3 次重置后 max_reset_count=3");
      check(queryLong(db, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=104100902") == 2L,
          "次档 sold_count 递增至 2");
      check(queryLong(db, "SELECT COUNT(*) FROM cash_purchase_log WHERE result='OK'") == 3L,
          "3 次成功重置共 3 条购买日志");
      if (UnifiedGameLedgerRepository.enabled()) {
        check(
            queryLong(
                    db,
                    "SELECT COUNT(*) FROM economy_cash_double_entry_journal"
                        + " WHERE reason_opcode=? AND side=-1",
                    P12EconomyService.OP_CASHSHOP_RESET_GACHA_BOARD)
                == 3L,
            "3 次成功重置 CashPointJournal 借方分录共 3 条");
        check(
            queryLong(
                    db,
                    "SELECT COUNT(*) FROM economy_cash_double_entry_journal"
                        + " WHERE reason_opcode=? AND side=1",
                    P12EconomyService.OP_CASHSHOP_RESET_GACHA_BOARD)
                == 3L,
            "3 次成功重置 CashPointJournal 贷方分录共 3 条");
      }

      // 8. reset_count == 3 达上限后，首档与次档均拒绝且不抬高 max_reset_count
      check(dispatchReset(dao, alice, TIER_1_OID) == 1, "达上限后传 104100901 返回 Result=1");
      check(dispatchReset(dao, alice, TIER_2_OID) == 1, "达上限后传 104100902 返回 Result=1");
      check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 2500L, "达上限拦截零扣款");
      check(queryLong(db, "SELECT reset_count FROM p12_gacha_board WHERE character_id=101") == 3L,
          "达上限拦截 reset_count 保持 3");
      check(queryLong(db, "SELECT max_reset_count FROM p12_gacha_board WHERE character_id=101") == 3L,
          "达上限拦截 max_reset_count 保持 3 不被抬高");
      check(queryLong(db, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=104100901") == 1L
              && queryLong(db, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=104100902") == 2L,
          "达上限拦截零销量递增");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p12-gacha-cash-reset-guard-");
    try {
      verifyOriginalProbeInversion(dir);
      verifyWindowTierAndCapClosure(dir);
    } finally {
      Files.deleteIfExists(dir);
    }
    System.out.println(
        "{\"p12GachaBoardCashResetGuardAssertions\":" + assertions + ",\"status\":\"PASS\"}");
  }
}
