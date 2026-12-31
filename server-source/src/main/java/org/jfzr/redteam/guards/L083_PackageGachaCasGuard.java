/* 【模块职责】提供礼包、扭蛋、库存扣栈与成长金币发放的 SQL 级 CAS 纵深防线胶囊与台账唯一索引初始化。
 * 【上游入口与下游输出】供 P12GachaBoardService、RewardInventory 与 ProgressionRewardGrantor 在写事务内按行接线；操作传入 JDBC Connection。
 * 【线程模型与不变量】无状态静态工具类，不自行提交或回滚事务；所有写操作均带 SQL 级 CAS 谓词并断言 executeUpdate() == 1，失败即 fail-closed 抛 SQLException。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 python3 server-source/build.py 与 java -ea org.jfzr.redteam.guards.L083_PackageGachaCasGuard 验证四项 SQL 拦截单测。
 */

package org.jfzr.redteam.guards;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Objects;

/**
 * L083 SQL-level Compare-And-Swap (CAS) defense capsule for package, gacha, inventory stack,
 * and progression gold hot paths.
 */
public final class L083_PackageGachaCasGuard {
  public static final long DEFAULT_MAX_GOLD = Integer.MAX_VALUE;
  public static final String UX_GACHA_LEDGER_CELL = "ux_gacha_ledger_cell";

  private static final String DDL_GACHA_LEDGER_UNIQUE_INDEX =
      "CREATE UNIQUE INDEX IF NOT EXISTS " + UX_GACHA_LEDGER_CELL
          + " ON p12_gacha_board_reward_ledger(character_id, event_id, reset_count, cell_index)";

  private static final String SQL_CAS_OPEN_GACHA_CELL =
      "UPDATE p12_gacha_board SET opened_mask = opened_mask | ?, updated_at = ? "
          + "WHERE character_id = ? AND event_id = ? AND reset_count = ? AND (opened_mask & ?) = 0";

  private static final String SQL_CAS_DEDUCT_STACK =
      "UPDATE character_inventory SET stack_count = stack_count - ? "
          + "WHERE id = ? AND character_id = ? AND equipped = 0 AND stack_count >= ?";

  private static final String SQL_SELECT_STACK =
      "SELECT stack_count FROM character_inventory WHERE id = ? AND character_id = ?";

  private static final String SQL_DELETE_EMPTY_STACK =
      "DELETE FROM character_inventory "
          + "WHERE id = ? AND character_id = ? AND equipped = 0 AND stack_count = 0";

  private static final String SQL_CAS_ADD_GOLD =
      "UPDATE game_character SET gold = gold + ? WHERE id = ? AND gold BETWEEN 0 AND ?";

  private static final String SQL_SELECT_GOLD =
      "SELECT gold FROM game_character WHERE id = ?";

  private L083_PackageGachaCasGuard() {}

  /** Idempotently installs the unique cell-ledger constraint on {@code p12_gacha_board_reward_ledger}. */
  public static void ensureGachaLedgerUniqueIndex(Connection conn) throws SQLException {
    Objects.requireNonNull(conn, "connection");
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(DDL_GACHA_LEDGER_UNIQUE_INDEX);
    }
  }

  /**
   * Atomically flips one unopened gacha cell bit under SQL-level CAS on both {@code reset_count}
   * and {@code (opened_mask & bit) = 0}. Fails closed with {@link SQLException} if 0 rows match.
   */
  public static void casOpenGachaCell(
      Connection conn,
      int characterId,
      String eventId,
      int expectedResetCount,
      int cellIndex,
      long nowMillis)
      throws SQLException {
    Objects.requireNonNull(conn, "connection");
    if (characterId <= 0 || eventId == null || eventId.isBlank()
        || expectedResetCount < 0 || cellIndex < 0 || cellIndex >= 31) {
      throw new IllegalArgumentException("Invalid gacha CAS parameters");
    }
    int bit = 1 << cellIndex;
    try (PreparedStatement ps = conn.prepareStatement(SQL_CAS_OPEN_GACHA_CELL)) {
      ps.setInt(1, bit);
      ps.setLong(2, nowMillis);
      ps.setInt(3, characterId);
      ps.setString(4, eventId);
      ps.setInt(5, expectedResetCount);
      ps.setInt(6, bit);
      if (ps.executeUpdate() != 1) {
        throw new SQLException(
            "CAS rejected gacha cell open: char=" + characterId
                + " event=" + eventId + " reset=" + expectedResetCount + " cell=" + cellIndex);
      }
    }
  }

  /**
   * Atomically deducts {@code taken} units from an unequipped inventory stack belonging to
   * {@code characterId}. Deletes the row if remaining stack reaches 0 and returns the remaining
   * stack count. Fails closed with {@link SQLException} on wrong owner, equipped item, or deficit.
   */
  public static int casDeductInventoryStack(
      Connection conn, long rowId, long characterId, int taken) throws SQLException {
    Objects.requireNonNull(conn, "connection");
    if (rowId <= 0L || characterId <= 0L || taken <= 0) {
      throw new IllegalArgumentException("Invalid inventory stack CAS parameters");
    }
    try (PreparedStatement ps = conn.prepareStatement(SQL_CAS_DEDUCT_STACK)) {
      ps.setInt(1, taken);
      ps.setLong(2, rowId);
      ps.setLong(3, characterId);
      ps.setInt(4, taken);
      if (ps.executeUpdate() != 1) {
        throw new SQLException(
            "CAS rejected inventory stack deduction: rowId=" + rowId
                + " char=" + characterId + " taken=" + taken);
      }
    }
    int remaining = readRemainingStack(conn, rowId, characterId);
    if (remaining == 0) {
      deleteZeroStackRow(conn, rowId, characterId);
    }
    return remaining;
  }

  /**
   * Atomically adds {@code delta} gold using a bounded SQL-level relative update
   * ({@code gold BETWEEN 0 AND maxGold - delta}), preventing lost updates and integer overflow.
   */
  public static long casAddGold(Connection conn, long characterId, long delta)
      throws SQLException {
    return casAddGold(conn, characterId, delta, DEFAULT_MAX_GOLD);
  }

  public static long casAddGold(Connection conn, long characterId, long delta, long maxGold)
      throws SQLException {
    Objects.requireNonNull(conn, "connection");
    if (characterId <= 0L || maxGold < 0L || delta < 0L || delta > maxGold) {
      throw new IllegalArgumentException("Invalid gold CAS parameters");
    }
    long maxBefore = maxGold - delta;
    try (PreparedStatement ps = conn.prepareStatement(SQL_CAS_ADD_GOLD)) {
      ps.setLong(1, delta);
      ps.setLong(2, characterId);
      ps.setLong(3, maxBefore);
      if (ps.executeUpdate() != 1) {
        throw new SQLException(
            "CAS rejected gold addition: char=" + characterId
                + " delta=" + delta + " maxBefore=" + maxBefore);
      }
    }
    return readGoldBalance(conn, characterId);
  }

  private static int readRemainingStack(Connection conn, long rowId, long characterId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(SQL_SELECT_STACK)) {
      ps.setLong(1, rowId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new SQLException("Inventory stack disappeared after CAS update: rowId=" + rowId);
        }
        return rs.getInt(1);
      }
    }
  }

  private static void deleteZeroStackRow(Connection conn, long rowId, long characterId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(SQL_DELETE_EMPTY_STACK)) {
      ps.setLong(1, rowId);
      ps.setLong(2, characterId);
      if (ps.executeUpdate() != 1) {
        throw new SQLException("CAS failed to delete depleted inventory row: rowId=" + rowId);
      }
    }
  }

  private static long readGoldBalance(Connection conn, long characterId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(SQL_SELECT_GOLD)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new SQLException("Character missing after gold CAS update: char=" + characterId);
        }
        return rs.getLong(1);
      }
    }
  }

  /** Built-in fail-closed contract verification for all 4 SQL-level CAS primitives. */
  public static void runSelfTest() throws Exception {
    Path tempDir = Files.createTempDirectory("l083-cas-guard-");
    Path dbPath = tempDir.resolve("cas-guard.db");
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath)) {
      seedSelfTestTables(conn);
      verifyGachaCellCasAndLedgerUnique(conn);
      verifyInventoryStackCas(conn);
      verifyGoldOverflowAndNegativeCas(conn);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }

  private static void seedSelfTestTables(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE p12_gacha_board ("
              + "character_id INTEGER NOT NULL, event_id TEXT NOT NULL, "
              + "opened_mask INTEGER NOT NULL DEFAULT 0, reset_count INTEGER NOT NULL DEFAULT 0, "
              + "updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, event_id))");
      st.execute(
          "CREATE TABLE p12_gacha_board_reward_ledger ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "event_id TEXT NOT NULL, reset_count INTEGER NOT NULL, cell_index INTEGER NOT NULL, "
              + "reward_level INTEGER NOT NULL, item_id TEXT NOT NULL, "
              + "item_stack_count INTEGER NOT NULL, grant_mode TEXT NOT NULL, created_at INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, "
              + "stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE game_character (id INTEGER PRIMARY KEY, gold INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO p12_gacha_board VALUES (1, 'EVT_CAS', 0, 0, 1000)");
      st.execute("INSERT INTO character_inventory VALUES (10, 1, 5, 0), (11, 1, 3, 1)");
      st.execute("INSERT INTO game_character VALUES (1, 2147483600), (2, -5)");
    }
  }

  private static void verifyGachaCellCasAndLedgerUnique(Connection conn) throws SQLException {
    ensureGachaLedgerUniqueIndex(conn);
    casOpenGachaCell(conn, 1, "EVT_CAS", 0, 3, 2000L);
    expectSqlRejection(
        () -> casOpenGachaCell(conn, 1, "EVT_CAS", 0, 3, 2001L),
        "duplicate gacha cell open must be rejected by SQL CAS");
    expectSqlRejection(
        () -> casOpenGachaCell(conn, 1, "EVT_CAS", 1, 4, 2002L),
        "stale reset_count gacha cell open must be rejected by SQL CAS");
    String insertLedger =
        "INSERT INTO p12_gacha_board_reward_ledger"
            + "(character_id, event_id, reset_count, cell_index, reward_level, item_id, "
            + "item_stack_count, grant_mode, created_at) "
            + "VALUES (1, 'EVT_CAS', 0, 3, 1, 'Gacha_Item', 1, 'STOCK_INVENTORY', 2000)";
    try (Statement st = conn.createStatement()) {
      st.executeUpdate(insertLedger);
      expectSqlRejection(
          () -> st.executeUpdate(insertLedger),
          "duplicate gacha ledger row must be rejected by ux_gacha_ledger_cell");
    }
  }

  private static void verifyInventoryStackCas(Connection conn) throws SQLException {
    int left = casDeductInventoryStack(conn, 10L, 1L, 3);
    if (left != 2) {
      throw new AssertionError("Expected 2 remaining in stack, got " + left);
    }
    expectSqlRejection(
        () -> casDeductInventoryStack(conn, 10L, 1L, 3),
        "over-deduction must be rejected by SQL CAS");
    expectSqlRejection(
        () -> casDeductInventoryStack(conn, 10L, 999L, 1),
        "wrong character_id deduction must be rejected by SQL CAS");
    expectSqlRejection(
        () -> casDeductInventoryStack(conn, 11L, 1L, 1),
        "equipped item deduction must be rejected by SQL CAS");
    int depleted = casDeductInventoryStack(conn, 10L, 1L, 2);
    if (depleted != 0) {
      throw new AssertionError("Expected depleted stack 0, got " + depleted);
    }
  }

  private static void verifyGoldOverflowAndNegativeCas(Connection conn) throws SQLException {
    long updated = casAddGold(conn, 1L, 47L);
    if (updated != Integer.MAX_VALUE) {
      throw new AssertionError("Expected exact MAX_VALUE gold, got " + updated);
    }
    expectSqlRejection(
        () -> casAddGold(conn, 1L, 1L),
        "gold overflow beyond Integer.MAX_VALUE must be rejected by SQL CAS");
    expectSqlRejection(
        () -> casAddGold(conn, 2L, 10L),
        "negative starting gold must be rejected by SQL CAS");
  }

  @FunctionalInterface
  private interface SqlAction {
    void run() throws SQLException;
  }

  private static void expectSqlRejection(SqlAction action, String message) {
    try {
      action.run();
    } catch (SQLException expected) {
      return;
    }
    throw new AssertionError("L083_PackageGachaCasGuard self-test failed: " + message);
  }

  public static void main(String[] args) throws Exception {
    runSelfTest();
    System.out.println("PASS L083_PackageGachaCasGuard (4/4 SQL CAS fail-closed checks)");
  }
}
