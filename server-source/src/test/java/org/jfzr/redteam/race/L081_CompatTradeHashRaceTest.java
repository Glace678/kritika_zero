/* 【模块职责】实弹回归测试 L081_CompatTradeHashGuard，验证四重 Compat 交易调包绕过全部被阻断。
 * 【上下游】独立 main 入口在临时 SQLite 库上执行，对照基线 PoC-1A/1B 验证胶囊拦截与 fail-closed 持久化校验。
 * 【线程模型与不变量】每次运行使用独立临时目录 SQLite 库，验证单连接事务回滚不留脏锁且只读校验不建表。
 * 【修改指南】变更 L081_CompatTradeHashGuard 后重新编译 server.jar 并运行本类确认 4 项用例全绿。
 */
package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;
import java.util.Set;
import org.jfzr.balance.EnhanceService;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12SocialService.TradeEscrowState;
import org.jfzr.redteam.guards.L081_CompatTradeHashGuard;

public final class L081_CompatTradeHashRaceTest {
  private static final int SELLER_ID = 1001;
  private static final int BUYER_ID = 1002;
  private static final long WEAPON_ROW_ID = 5001L;
  private static final long WEAPON_SERIAL = 900001L;

  private L081_CompatTradeHashRaceTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l081-compat-trade-hash-");
    try {
      Database db = new Database(dir.resolve("l081.db").toString());
      P12WaveStateDao stateDao = new P12WaveStateDao(db);
      seedSchemaAndFixture(db);
      testCaseA_EscrowAndTradeSessionsBlocked(db);
      testCaseB_EnchantStatDowngradeAndMetaMutationsChangeHash(db);
      testCaseC_RestartRecoveryAndFailClosedOnMissingHash(db);
      testCaseD_FirstConfirmFailureRollsBackWithoutDirtyLock(stateDao);
      System.out.println("PASS: L081_CompatTradeHashRaceTest all 4 live-fire cases verified");
    } finally {
      deleteTree(dir);
    }
  }

  /**
   * Case (a): ESCROW state in p12_trade_escrow and active trade_sessions (PENDING/OPEN/FIRST_CONFIRMED)
   * must be blocked by L081_CompatTradeHashGuard.assertNoActiveTrade, contrasting with baseline PoC-1A.
   */
  private static void testCaseA_EscrowAndTradeSessionsBlocked(Database db) throws Exception {
    try (Connection conn = db.open()) {
      upsertP12Escrow(conn, "tr-poc1a", SELLER_ID, BUYER_ID, "ESCROW");
      // Baseline PoC-1A contrast: EnhanceService.assertNoActiveTradeEscrow fails to block ESCROW
      EnhanceService.assertNoActiveTradeEscrow(conn, SELLER_ID);

      // Guard must block ESCROW, OPEN, LOCKED for both initiator and partner
      for (String activeState : new String[] {"ESCROW", "OPEN", "LOCKED"}) {
        upsertP12Escrow(conn, "tr-poc1a", SELLER_ID, BUYER_ID, activeState);
        expectIllegalArg(
            () -> L081_CompatTradeHashGuard.assertNoActiveTrade(conn, SELLER_ID),
            "p12_trade_escrow " + activeState + " must block initiator");
        expectIllegalArg(
            () -> L081_CompatTradeHashGuard.assertNoActiveTrade(conn, BUYER_ID),
            "p12_trade_escrow " + activeState + " must block partner");
      }

      // Terminal states in p12_trade_escrow must allow mutations
      for (String terminal : new String[] {"COMMITTED", "ROLLED_BACK"}) {
        upsertP12Escrow(conn, "tr-poc1a", SELLER_ID, BUYER_ID, terminal);
        L081_CompatTradeHashGuard.assertNoActiveTrade(conn, SELLER_ID);
      }

      // Active states in live trade_sessions must block both initiator and partner
      for (String liveState : new String[] {"PENDING", "OPEN", "FIRST_CONFIRMED"}) {
        upsertTradeSession(conn, "live-tr-1", SELLER_ID, BUYER_ID, liveState);
        expectIllegalArg(
            () -> L081_CompatTradeHashGuard.assertNoActiveTrade(conn, SELLER_ID),
            "trade_sessions " + liveState + " must block initiator");
        expectIllegalArg(
            () -> L081_CompatTradeHashGuard.assertNoActiveTrade(conn, BUYER_ID),
            "trade_sessions " + liveState + " must block partner");
      }

      // Terminal states in trade_sessions must allow mutations
      upsertTradeSession(conn, "live-tr-1", SELLER_ID, BUYER_ID, "ROLLED_BACK");
      L081_CompatTradeHashGuard.assertNoActiveTrade(conn, SELLER_ID);
    }
    System.out.println("  [OK] Case (a): ESCROW & trade_sessions active states 100% blocked");
  }

  /**
   * Case (b): In LOCKED state, downgrading character_item_enchants.stat_value (120.0 -> 1.0) or
   * mutating stat_key/increase_type/relative_rate/grade/dice/status must change SHA-256 and reject.
   */
  private static void testCaseB_EnchantStatDowngradeAndMetaMutationsChangeHash(Database db)
      throws Exception {
    TradeEscrowState locked = new TradeEscrowState(
        "tr-poc1b", SELLER_ID, BUYER_ID, "Buyer",
        0L, 0L, 10000L, 0L, Set.of(WEAPON_SERIAL), Set.of(), "LOCKED");
    Map<Long, Integer> quantities = Map.of(WEAPON_SERIAL, 1);

    try (Connection conn = db.open()) {
      String baselineHash =
          L081_CompatTradeHashGuard.computeFullSnapshotHash(conn, locked, quantities);
      L081_CompatTradeHashGuard.lockAndPersistHashInTx(conn, locked.tradeId(), baselineHash);
      L081_CompatTradeHashGuard.verifyLockedHashFailClosed(conn, locked.tradeId(), baselineHash);

      // PoC-1B core attack: downgrade stat_value from 120.0 to 1.0
      execUpdate(conn,
          "UPDATE character_item_enchants SET stat_value = 1.0 WHERE inventory_id = " + WEAPON_ROW_ID);
      String afterStatValue =
          L081_CompatTradeHashGuard.computeFullSnapshotHash(conn, locked, quantities);
      check(!baselineHash.equals(afterStatValue),
          "PoC-1B collision must be false after stat_value 120.0 -> 1.0");
      expectBusinessReject(
          () -> L081_CompatTradeHashGuard.verifyLockedHashFailClosed(
              conn, locked.tradeId(), afterStatValue),
          "verifyLockedHashFailClosed must reject stat_value downgrade");

      // Restore and verify remaining enchant columns + dice reforge + equipment_instance_status
      execUpdate(conn,
          "UPDATE character_item_enchants SET stat_value = 120.0 WHERE inventory_id = " + WEAPON_ROW_ID);
      assertMutationBreaksHash(conn, locked, quantities, baselineHash,
          "UPDATE character_item_enchants SET stat_key = 'MP' WHERE inventory_id = " + WEAPON_ROW_ID,
          "UPDATE character_item_enchants SET stat_key = 'ATK' WHERE inventory_id = " + WEAPON_ROW_ID,
          "enchant stat_key");
      assertMutationBreaksHash(conn, locked, quantities, baselineHash,
          "UPDATE character_item_enchants SET increase_type = 'RATE' WHERE inventory_id = " + WEAPON_ROW_ID,
          "UPDATE character_item_enchants SET increase_type = 'PLUS' WHERE inventory_id = " + WEAPON_ROW_ID,
          "enchant increase_type");
      assertMutationBreaksHash(conn, locked, quantities, baselineHash,
          "UPDATE character_item_enchants SET relative_rate = 0.05 WHERE inventory_id = " + WEAPON_ROW_ID,
          "UPDATE character_item_enchants SET relative_rate = 0.15 WHERE inventory_id = " + WEAPON_ROW_ID,
          "enchant relative_rate");
      assertMutationBreaksHash(conn, locked, quantities, baselineHash,
          "UPDATE character_item_enchants SET grade = 'NORMAL' WHERE inventory_id = " + WEAPON_ROW_ID,
          "UPDATE character_item_enchants SET grade = 'LEGEND' WHERE inventory_id = " + WEAPON_ROW_ID,
          "enchant grade");
      assertMutationBreaksHash(conn, locked, quantities, baselineHash,
          "UPDATE p12_dice_reforge_state SET event_option_id = 'OPT_LOW' WHERE instance_id = " + WEAPON_ROW_ID,
          "UPDATE p12_dice_reforge_state SET event_option_id = 'OPT_GOD' WHERE instance_id = " + WEAPON_ROW_ID,
          "p12_dice_reforge_state");
      assertMutationBreaksHash(conn, locked, quantities, baselineHash,
          "UPDATE equipment_instance_status SET value = 1.0 WHERE instance_id = " + WEAPON_ROW_ID,
          "UPDATE equipment_instance_status SET value = 250.0 WHERE instance_id = " + WEAPON_ROW_ID,
          "equipment_instance_status");
    }
    System.out.println("  [OK] Case (b): stat_value 120.0->1.0 & all enchant/meta mutations rejected (collision=false)");
  }

  /**
   * Case (c): Simulating restart (fresh connection, no in-memory map) verifies persisted hash works
   * AND missing hash triggers fail-closed BusinessRejectionException (never fail-open).
   */
  private static void testCaseC_RestartRecoveryAndFailClosedOnMissingHash(Database db)
      throws Exception {
    TradeEscrowState locked = new TradeEscrowState(
        "tr-poc1b", SELLER_ID, BUYER_ID, "Buyer",
        0L, 0L, 10000L, 0L, Set.of(WEAPON_SERIAL), Set.of(), "LOCKED");
    Map<Long, Integer> quantities = Map.of(WEAPON_SERIAL, 1);

    // Open a brand new connection simulating post-restart recovery with zero in-memory state
    try (Connection freshConn = db.open()) {
      String actual =
          L081_CompatTradeHashGuard.computeFullSnapshotHash(freshConn, locked, quantities);
      // Persisted hash from Case (b) survives restart and validates cleanly
      L081_CompatTradeHashGuard.verifyLockedHashFailClosed(freshConn, locked.tradeId(), actual);

      // Missing hash for a LOCKED trade must fail-closed (never return/allow like fail-open)
      expectBusinessReject(
          () -> L081_CompatTradeHashGuard.verifyLockedHashFailClosed(
              freshConn, "tr-locked-missing-hash", actual),
          "missing persisted hash must fail-closed");

      // After deleting persisted hash, verification must fail-closed
      L081_CompatTradeHashGuard.deleteLockedHashInTx(freshConn, locked.tradeId());
      expectBusinessReject(
          () -> L081_CompatTradeHashGuard.verifyLockedHashFailClosed(
              freshConn, locked.tradeId(), actual),
          "deleted persisted hash must fail-closed");
    }

    // Also verify read-only fail-closed on a fresh DB without l081_trade_snapshot_hash table
    Path freshDir = Files.createTempDirectory("l081-fresh-");
    try {
      Database emptyDb = new Database(freshDir.resolve("empty.db").toString());
      try (Connection emptyConn = emptyDb.open()) {
        expectBusinessReject(
            () -> L081_CompatTradeHashGuard.verifyLockedHashFailClosed(
                emptyConn, "tr-no-table", "deadbeef"),
            "missing table must fail-closed");
        check(!TradeModels.tableExists(emptyConn, L081_CompatTradeHashGuard.SNAPSHOT_HASH_TABLE),
            "read-only verifyLockedHashFailClosed must not create table");
      }
    } finally {
      deleteTree(freshDir);
    }
    System.out.println("  [OK] Case (c): post-restart persisted verify & fail-closed on missing hash verified");
  }

  /**
   * Case (d): If first-confirm fails (e.g. offered UID missing during snapshot hash computation),
   * the single transaction rolls back both p12_trade_escrow and l081_trade_snapshot_hash (no dirty lock).
   */
  private static void testCaseD_FirstConfirmFailureRollsBackWithoutDirtyLock(
      P12WaveStateDao stateDao) throws Exception {
    String tradeId = "tr-first-confirm-rollback";
    try (Connection conn = stateDao.database().open()) {
      upsertP12Escrow(conn, tradeId, SELLER_ID, BUYER_ID, "ESCROW");
    }

    // Offer includes a missing UID (999999L) to force snapshot hash failure inside first-confirm tx
    TradeEscrowState badLock = new TradeEscrowState(
        tradeId, SELLER_ID, BUYER_ID, "Buyer",
        0L, 0L, 5000L, 0L, Set.of(999999L), Set.of(), "LOCKED");

    boolean rejected = false;
    try {
      stateDao.runAtomic(
          true,
          conn -> {
            L081_CompatTradeHashGuard.lockEscrowAndPersistHashInTx(
                conn, badLock, Map.of(999999L, 1));
            return null;
          });
    } catch (BusinessRejectionException expected) {
      rejected = true;
    }
    check(rejected, "first-confirm with missing item UID must throw BusinessRejectionException");

    // Verify DB state rolled back cleanly: still ESCROW (NOT LOCKED) and no orphan hash row
    try (Connection conn = stateDao.database().open()) {
      String dbState = querySingleString(
          conn, "SELECT state FROM p12_trade_escrow WHERE trade_id = ?", tradeId);
      check("ESCROW".equals(dbState),
          "p12_trade_escrow must remain ESCROW after rollback, got: " + dbState);
      String storedHash = querySingleString(
          conn, "SELECT snapshot_hash FROM l081_trade_snapshot_hash WHERE trade_id = ?", tradeId);
      check(storedHash == null,
          "l081_trade_snapshot_hash must have no dirty row after rollback");
    }
    System.out.println("  [OK] Case (d): first-confirm tx failure rolled back cleanly with zero dirty lock");
  }

  private static void assertMutationBreaksHash(
      Connection conn, TradeEscrowState locked, Map<Long, Integer> quantities,
      String baselineHash, String mutateSql, String restoreSql, String label) throws Exception {
    execUpdate(conn, mutateSql);
    try {
      String mutatedHash =
          L081_CompatTradeHashGuard.computeFullSnapshotHash(conn, locked, quantities);
      check(!baselineHash.equals(mutatedHash), label + " mutation must change snapshot hash");
      expectBusinessReject(
          () -> L081_CompatTradeHashGuard.verifyLockedHashFailClosed(
              conn, locked.tradeId(), mutatedHash),
          label + " mutation must be rejected by verifyLockedHashFailClosed");
    } finally {
      execUpdate(conn, restoreSql);
    }
  }

  private static void seedSchemaAndFixture(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character ("
              + "id INTEGER PRIMARY KEY, name TEXT NOT NULL, gold INTEGER NOT NULL DEFAULT 0, "
              + "dia INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory ("
              + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
              + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL, grade TEXT NOT NULL, "
              + "stack_count INTEGER NOT NULL DEFAULT 1, enhance_level INTEGER NOT NULL DEFAULT 0, "
              + "option_choice TEXT NOT NULL DEFAULT '', durability REAL NOT NULL DEFAULT 100.0, "
              + "is_bound INTEGER NOT NULL DEFAULT 0, expire_time TEXT NOT NULL DEFAULT '', "
              + "equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0, "
              + "slot_index INTEGER NOT NULL DEFAULT 0, slot_key INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_item_enchants ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "inventory_id INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
              + "enchant_id TEXT NOT NULL, scroll_item_id TEXT NOT NULL, "
              + "grade TEXT NOT NULL DEFAULT '', stat_key TEXT NOT NULL DEFAULT '', "
              + "increase_type TEXT NOT NULL DEFAULT 'PLUS', "
              + "stat_value REAL NOT NULL DEFAULT 0.0, relative_rate REAL NOT NULL DEFAULT 0.0, "
              + "market_product_id INTEGER NOT NULL DEFAULT 0, applied_at INTEGER NOT NULL, "
              + "UNIQUE(inventory_id, slot_index))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_dice_reforge_state ("
              + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, "
              + "option_slot INTEGER NOT NULL, event_option_id TEXT NOT NULL, "
              + "reforge_count INTEGER NOT NULL DEFAULT 1, updated_at INTEGER NOT NULL, "
              + "PRIMARY KEY (character_id, instance_id, option_slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS equipment_instance_status ("
              + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, "
              + "value REAL NOT NULL, source TEXT NOT NULL, "
              + "PRIMARY KEY (instance_id, kind, status_key))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_trade_escrow ("
              + "trade_id TEXT PRIMARY KEY, initiator_id INTEGER NOT NULL, "
              + "partner_id INTEGER NOT NULL, gold_a INTEGER NOT NULL DEFAULT 0, "
              + "gold_b INTEGER NOT NULL DEFAULT 0, dia_a INTEGER NOT NULL DEFAULT 0, "
              + "dia_b INTEGER NOT NULL DEFAULT 0, items_a TEXT NOT NULL DEFAULT '', "
              + "items_b TEXT NOT NULL DEFAULT '', state TEXT NOT NULL, "
              + "updated_at INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS trade_sessions ("
              + "trade_id TEXT PRIMARY KEY, initiator_id INTEGER NOT NULL, "
              + "partner_id INTEGER NOT NULL DEFAULT 0, target_name TEXT NOT NULL, "
              + "status TEXT NOT NULL, first_confirmer_id INTEGER NOT NULL DEFAULT 0, "
              + "version INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL, "
              + "updated_at INTEGER NOT NULL, offer_updated_ms INTEGER NOT NULL DEFAULT 0)");

      st.execute("INSERT INTO game_character (id, name, gold, dia) VALUES (1001, 'Seller', 50000, 0)");
      st.execute("INSERT INTO game_character (id, name, gold, dia) VALUES (1002, 'Buyer', 50000, 0)");
      st.execute(
          "INSERT INTO character_inventory "
              + "(id, character_id, item_serial, item_serial_hi, item_id, item_row_id, grade, "
              + "stack_count, enhance_level, option_choice, durability, is_bound, expire_time, equipped) "
              + "VALUES (5001, 1001, 900001, 0, 'Weapon_Mythic_01', 101, 'LEGEND', 1, 15, 'CRIT', 100.0, 0, '', 0)");
      st.execute(
          "INSERT INTO character_item_enchants "
              + "(character_id, inventory_id, slot_index, enchant_id, scroll_item_id, grade, "
              + "stat_key, increase_type, stat_value, relative_rate, applied_at) "
              + "VALUES (1001, 5001, 0, 'ENC_ATK_01', 'SCROLL_01', 'LEGEND', 'ATK', 'PLUS', 120.0, 0.15, 1700000000)");
      st.execute(
          "INSERT INTO p12_dice_reforge_state "
              + "(character_id, instance_id, option_slot, event_option_id, reforge_count, updated_at) "
              + "VALUES (1001, 5001, 0, 'OPT_GOD', 3, 1700000000)");
      st.execute(
          "INSERT INTO equipment_instance_status (instance_id, kind, status_key, value, source) "
              + "VALUES (5001, 'STATUS', 'ATK_BONUS', 250.0, 'IDENTIFY')");
    }
  }

  private static void upsertP12Escrow(
      Connection conn, String tradeId, int initiatorId, int partnerId, String state)
      throws Exception {
    String sql =
        "INSERT INTO p12_trade_escrow "
            + "(trade_id, initiator_id, partner_id, state, updated_at) VALUES (?, ?, ?, ?, ?) "
            + "ON CONFLICT(trade_id) DO UPDATE SET state = excluded.state, updated_at = excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tradeId);
      ps.setInt(2, initiatorId);
      ps.setInt(3, partnerId);
      ps.setString(4, state);
      ps.setLong(5, System.currentTimeMillis());
      ps.executeUpdate();
    }
  }

  private static void upsertTradeSession(
      Connection conn, String tradeId, int initiatorId, int partnerId, String status)
      throws Exception {
    String sql =
        "INSERT INTO trade_sessions "
            + "(trade_id, initiator_id, partner_id, target_name, status, created_at, updated_at) "
            + "VALUES (?, ?, ?, 'Buyer', ?, 1, 1) "
            + "ON CONFLICT(trade_id) DO UPDATE SET status = excluded.status";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tradeId);
      ps.setInt(2, initiatorId);
      ps.setInt(3, partnerId);
      ps.setString(4, status);
      ps.executeUpdate();
    }
  }

  private static void execUpdate(Connection conn, String sql) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.executeUpdate(sql);
    }
  }

  private static String querySingleString(Connection conn, String sql, String param)
      throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, param);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void expectIllegalArg(ThrowingAction action, String message) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + message);
  }

  private static void expectBusinessReject(ThrowingAction action, String message) throws Exception {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException: " + message);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }

  private static void deleteTree(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort temp cleanup
        }
      });
    } catch (Exception ignored) {
      // Best-effort temp cleanup
    }
  }
}
