/* 【模块职责】回归验证 L069_GachaBoardResetGuard 对 0x8A88 抽卡活动时间窗、3 次重置上限与已翻格前置条件的守卫契约。
 * 【上游入口与下游输出】在隔离临时 SQLite 库中驱动 P12EventConfigStore、P12GachaBoardService 与 L069_GachaBoardResetGuard 并核对 CashPointJournal。
 * 【线程模型与不变量】用例独占临时数据库并在 finally 释放连接与批处理引擎；恒保持 0 <= reset_count <= max_reset_count == 3 且拒绝时 0 漂移。
 * 【安全修改指南】修改 L069_GachaBoardResetGuard 或 P12EventConfigStore 后以 java -ea 运行本类 main。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.P12GachaBoardService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.redteam.guards.L069_GachaBoardResetGuard;

public final class L069_GachaResetWindowCapTest {
  private static final String EVENT_ID = "EVT_L069_WIN_CAP";
  private static final int CHAR_ID = 69101;
  private static final long ACCOUNT_ID = 6911L;
  private static final long INITIAL_CASH = 5_000L;
  private static int assertions;

  private L069_GachaResetWindowCapTest() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L069_GachaResetWindowCapTest failed: " + label);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery(sql)) {
      check(rs.next(), "query returned row: " + sql);
      return rs.getLong(1);
    }
  }

  private static void seedSchemaAndData(Database db, P12WaveStateDao dao) throws Exception {
    P12GachaBoardService.ensureSchema(dao);
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS account ("
            + "id INTEGER PRIMARY KEY, cash_point INTEGER NOT NULL DEFAULT 0,"
            + " bound_cash_point INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS game_character ("
            + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
            + " class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 70,"
            + " delete_at TEXT)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS direct_purchase_product ("
            + "oid_product INTEGER PRIMARY KEY, product_id TEXT NOT NULL,"
            + " price INTEGER NOT NULL, discount_price INTEGER NOT NULL DEFAULT 0,"
            + " is_cash_usable INTEGER NOT NULL DEFAULT 1, enabled INTEGER NOT NULL DEFAULT 1,"
            + " sale_period_start TEXT DEFAULT '', sale_period_end TEXT DEFAULT '',"
            + " sale_period_micros INTEGER DEFAULT 0, limit_week TEXT DEFAULT '',"
            + " limit_time TEXT DEFAULT '', purchase_limit INTEGER DEFAULT 0,"
            + " account_max_quantity INTEGER DEFAULT 0, limit_product_count INTEGER DEFAULT 0,"
            + " sold_count INTEGER DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS cash_purchase_log ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER NOT NULL,"
            + " character_id INTEGER NOT NULL, product_id TEXT NOT NULL,"
            + " price_point INTEGER NOT NULL, cash_point_after INTEGER NOT NULL,"
            + " result TEXT NOT NULL, at TEXT)");
    exec(db, "INSERT INTO account(id, cash_point, bound_cash_point) VALUES("
        + ACCOUNT_ID + ", " + INITIAL_CASH + ", 0)");
    exec(db, "INSERT INTO game_character(id, account_id, class_id, level, delete_at) VALUES("
        + CHAR_ID + ", " + ACCOUNT_ID + ", 1, 70, NULL)");
    exec(
        db,
        "INSERT INTO direct_purchase_product(oid_product, product_id, price, discount_price,"
            + " is_cash_usable, enabled, limit_product_count, sold_count) VALUES"
            + "(104100901, 'gacha_reset_tier1', 500, 0, 1, 1, 10, 0),"
            + "(104100902, 'gacha_reset_tier2', 1000, 0, 1, 1, 10, 0)");
  }

  private static void seedBoardRow(
      Database db, int openedMask, int grandPrizeMask, int resetCount, int maxReset)
      throws Exception {
    String sql =
        "INSERT INTO p12_gacha_board(character_id, event_id, board_size, opened_mask,"
            + " grand_prize_mask, reset_count, max_reset_count, cell_rewards_json, updated_at)"
            + " VALUES(?, ?, 16, ?, ?, ?, ?, '[]', ?)"
            + " ON CONFLICT(character_id, event_id) DO UPDATE SET"
            + " opened_mask = excluded.opened_mask,"
            + " grand_prize_mask = excluded.grand_prize_mask,"
            + " reset_count = excluded.reset_count,"
            + " max_reset_count = excluded.max_reset_count,"
            + " updated_at = excluded.updated_at";
    try (Connection conn = db.open();
        PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, CHAR_ID);
      stmt.setString(2, EVENT_ID);
      stmt.setInt(3, openedMask);
      stmt.setInt(4, grandPrizeMask);
      stmt.setInt(5, resetCount);
      stmt.setInt(6, maxReset);
      stmt.setLong(7, System.currentTimeMillis());
      stmt.executeUpdate();
    }
  }

  private static void assertZeroDrift(
      Database db, long expectedCash, long expectedReset, long expectedSold, String phase)
      throws Exception {
    check(
        queryLong(db, "SELECT cash_point FROM account WHERE id=" + ACCOUNT_ID) == expectedCash,
        phase + ": cash_point unchanged");
    check(
        queryLong(db, "SELECT reset_count FROM p12_gacha_board WHERE character_id=" + CHAR_ID)
            == expectedReset,
        phase + ": reset_count unchanged");
    check(
        queryLong(db, "SELECT max_reset_count FROM p12_gacha_board WHERE character_id=" + CHAR_ID)
            == 3L,
        phase + ": max_reset_count preserved at 3");
    check(
        queryLong(db, "SELECT sold_count FROM direct_purchase_product WHERE oid_product=104100901")
            == expectedSold,
        phase + ": sold_count unchanged");
  }

  private static void verifyClosedAndExpiredEventWindowRejected(
      Database db, P12WaveStateDao dao, long now) throws Exception {
    String eventKey = P12GachaBoardService.eventConfigKey(EVENT_ID);
    seedBoardRow(db, 0x0001, 0x0001, 0, 3);

    // 未配置活动窗口：isEventActive 为 false，守卫拒绝
    check(!P12EventConfigStore.isEventActive(dao, eventKey, now), "unconfigured event inactive");
    check(
        !L069_GachaBoardResetGuard.resetGachaBoardGuardedAtomic(
            dao, CHAR_ID, L069_GachaBoardResetGuard.GACHA_RESET_TIER_1_OID, EVENT_ID, now),
        "unconfigured event rejected");

    // 活动关闭（enabled = 0）：isEventActive 为 false，守卫拒绝
    P12GachaBoardService.configureEventWindow(dao, EVENT_ID, false, now - 60_000L, now + 60_000L);
    check(!P12EventConfigStore.isEventActive(dao, eventKey, now), "disabled event inactive");
    check(
        !L069_GachaBoardResetGuard.resetGachaBoardGuardedAtomic(
            dao, CHAR_ID, L069_GachaBoardResetGuard.GACHA_RESET_TIER_1_OID, EVENT_ID, now),
        "disabled event rejected");

    // 活动未开始：isEventActive 为 false，守卫拒绝
    P12GachaBoardService.configureEventWindow(dao, EVENT_ID, true, now + 60_000L, now + 120_000L);
    check(!P12EventConfigStore.isEventActive(dao, eventKey, now), "future event inactive");
    check(
        !L069_GachaBoardResetGuard.resetGachaBoardGuardedAtomic(
            dao, CHAR_ID, L069_GachaBoardResetGuard.GACHA_RESET_TIER_1_OID, EVENT_ID, now),
        "future event rejected");

    // 活动已过期与时钟回拨：isEventActive 为 false，守卫拒绝
    P12GachaBoardService.configureEventWindow(dao, EVENT_ID, true, now - 120_000L, now - 10_000L);
    check(!P12EventConfigStore.isEventActive(dao, eventKey, now), "expired event inactive");
    check(
        !L069_GachaBoardResetGuard.resetGachaBoardGuardedAtomic(
            dao, CHAR_ID, L069_GachaBoardResetGuard.GACHA_RESET_TIER_1_OID, EVENT_ID, now),
        "expired event rejected");
    check(
        !L069_GachaBoardResetGuard.resetGachaBoardGuardedAtomic(
            dao, CHAR_ID, L069_GachaBoardResetGuard.GACHA_RESET_TIER_1_OID, EVENT_ID, now - 30_000L),
        "clock rollback into expired window rejected");

    assertZeroDrift(db, INITIAL_CASH, 0L, 0L, "closed/expired event window");
  }

  private static void verifyUnopenedAndIneligibleBoardRejected(
      Database db, P12WaveStateDao dao, long now) throws Exception {
    P12GachaBoardService.configureEventWindow(dao, EVENT_ID, true, now - 60_000L, now + 3_600_000L);
    String eventKey = P12GachaBoardService.eventConfigKey(EVENT_ID);
    check(P12EventConfigStore.isEventActive(dao, eventKey, now), "active event window ready");

    // 无棋盘记录时拒绝重置
    exec(db, "DELETE FROM p12_gacha_board WHERE character_id=" + CHAR_ID);
    check(
        !L069_GachaBoardResetGuard.resetGachaBoardGuardedAtomic(
            dao, CHAR_ID, L069_GachaBoardResetGuard.GACHA_RESET_TIER_1_OID, EVENT_ID, now),
        "missing board row rejected");

    // 未翻格棋盘（opened_mask == 0）必须拒绝重置
    seedBoardRow(db, 0x0000, 0x0001, 0, 3);
    check(
        !L069_GachaBoardResetGuard.resetGachaBoardGuardedAtomic(
            dao, CHAR_ID, L069_GachaBoardResetGuard.GACHA_RESET_TIER_1_OID, EVENT_ID, now),
        "unopened board (opened_mask=0) rejected");

    // 仅翻普通格且未全翻（grand_prize_mask=0x0001, opened_mask=0x0006）必须拒绝
    seedBoardRow(db, 0x0006, 0x0001, 0, 3);
    check(
        !L069_GachaBoardResetGuard.resetGachaBoardGuardedAtomic(
            dao, CHAR_ID, L069_GachaBoardResetGuard.GACHA_RESET_TIER_1_OID, EVENT_ID, now),
        "partial non-grand-prize board rejected");

    assertZeroDrift(db, INITIAL_CASH, 0L, 0L, "unopened/ineligible board");
  }

  private static void verifyValidThreeResetsAndFourthCapRejected(
      Database db, P12WaveStateDao dao, long now) throws Exception {
    P12GachaBoardService.configureEventWindow(dao, EVENT_ID, true, now - 60_000L, now + 3_600_000L);
    seedBoardRow(db, 0x0001, 0x0001, 0, 3);

    long[] oids = {
      L069_GachaBoardResetGuard.GACHA_RESET_TIER_1_OID,
      L069_GachaBoardResetGuard.GACHA_RESET_TIER_2_OID,
      L069_GachaBoardResetGuard.GACHA_RESET_TIER_1_OID
    };
    long[] costs = {500L, 1000L, 500L};
    int[] openedMasks = {0x0001, 0x0001, 0xFFFF};
    long expectedCash = INITIAL_CASH;

    for (int i = 0; i < 3; i++) {
      exec(
          db,
          "UPDATE p12_gacha_board SET opened_mask = " + openedMasks[i]
              + " WHERE character_id = " + CHAR_ID + " AND event_id = '" + EVENT_ID + "'");
      boolean ok =
          L069_GachaBoardResetGuard.resetGachaBoardGuardedAtomic(
              dao, CHAR_ID, oids[i], EVENT_ID, now + 100L + i);
      check(ok, "legal paid reset #" + (i + 1) + " succeeded");
      expectedCash -= costs[i];
      check(
          queryLong(db, "SELECT cash_point FROM account WHERE id=" + ACCOUNT_ID) == expectedCash,
          "cash_point exact after reset #" + (i + 1));
      check(
          queryLong(db, "SELECT reset_count FROM p12_gacha_board WHERE character_id=" + CHAR_ID)
              == i + 1L,
          "reset_count == " + (i + 1));
      check(
          queryLong(db, "SELECT max_reset_count FROM p12_gacha_board WHERE character_id=" + CHAR_ID)
              == 3L,
          "max_reset_count never inflated after reset #" + (i + 1));
      check(
          queryLong(db, "SELECT opened_mask FROM p12_gacha_board WHERE character_id=" + CHAR_ID)
              == 0L,
          "opened_mask cleared after reset #" + (i + 1));
    }

    verifyFourthResetCapAndJournal(db, dao, now + 500L, expectedCash);
  }

  private static void verifyFourthResetCapAndJournal(
      Database db, P12WaveStateDao dao, long now, long expectedCash) throws Exception {
    // 复式账本 3 笔平衡（6 行，净额和为 0）
    check(
        queryLong(
                db,
                "SELECT COUNT(*) FROM economy_cash_double_entry_journal WHERE reason_opcode="
                    + P12EconomyService.OP_CASHSHOP_RESET_GACHA_BOARD)
            == 6L,
        "CashPointJournal has 6 rows for 3 paid resets");
    check(
        queryLong(
                db,
                "SELECT SUM(delta_amount) FROM economy_cash_double_entry_journal WHERE reason_opcode="
                    + P12EconomyService.OP_CASHSHOP_RESET_GACHA_BOARD)
            == 0L,
        "CashPointJournal double-entry balanced");

    // 已达 3 次上限，即使全格翻开第 4 次也必须 100% 拒绝且禁止抬高 max_reset_count
    exec(
        db,
        "UPDATE p12_gacha_board SET opened_mask = 0xFFFF WHERE character_id = "
            + CHAR_ID + " AND event_id = '" + EVENT_ID + "'");
    check(
        !L069_GachaBoardResetGuard.resetGachaBoardGuardedAtomic(
            dao, CHAR_ID, L069_GachaBoardResetGuard.GACHA_RESET_TIER_1_OID, EVENT_ID, now),
        "4th reset at cap 3 rejected");
    assertZeroDrift(db, expectedCash, 3L, 2L, "4th reset cap block");
    check(
        queryLong(db, "SELECT opened_mask FROM p12_gacha_board WHERE character_id=" + CHAR_ID)
            == 0xFFFFL,
        "4th reset rejection preserves opened_mask");
    check(
        queryLong(
                db,
                "SELECT COUNT(*) FROM economy_cash_double_entry_journal WHERE reason_opcode="
                    + P12EconomyService.OP_CASHSHOP_RESET_GACHA_BOARD)
            == 6L,
        "4th reset rejection writes 0 extra journal rows");

    // 直接验证 computePreservedMaxResetCount 边界契约
    check(
        L069_GachaBoardResetGuard.computePreservedMaxResetCount(3, 0) == 3
            && L069_GachaBoardResetGuard.computePreservedMaxResetCount(3, 2) == 3,
        "computePreservedMaxResetCount preserves cap 3 for resetCount < 3");
    boolean capRejected = false;
    try {
      L069_GachaBoardResetGuard.computePreservedMaxResetCount(3, 3);
    } catch (BusinessRejectionException expected) {
      capRejected = true;
    }
    check(capRejected, "computePreservedMaxResetCount rejects resetCount == maxResetCount");
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l069-wincap-");
    Path dbPath = tempDir.resolve("l069-wincap.db");
    Database db = new Database(dbPath.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      seedSchemaAndData(db, dao);
      long baseNow = System.currentTimeMillis();
      verifyClosedAndExpiredEventWindowRejected(db, dao, baseNow);
      verifyUnopenedAndIneligibleBoardRejected(db, dao, baseNow + 1_000L);
      verifyValidThreeResetsAndFourthCapRejected(db, dao, baseNow + 2_000L);
      System.out.println(
          "{\"l069GachaResetWindowCapAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }
}
