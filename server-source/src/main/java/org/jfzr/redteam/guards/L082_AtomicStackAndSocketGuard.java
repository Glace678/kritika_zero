// 【模块职责】提供库存精确堆叠 CAS 扣减、宝石双孔 CAS 更新与事务内礼包唯一来源定位防御胶囊。
// 【上游入口与下游输出】供 CraftingService、RewardInventory、ImprintingInventory、StarEngraveService、JewelSocketSchema、PackageUseService 在事务内调用。
// 【线程模型与不变量】无共享可变状态，须在调用方 SQLite 写事务内执行；CAS 影响行数 != 1 立即抛 BusinessRejectionException 触发整事务回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 SQL 条件或错误码后运行 org.jfzr.redteam.race.JewelImprintCraftRaceTest 验证单测与 32x150 压测。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

public final class L082_AtomicStackAndSocketGuard {
  public static final String ERR_PACKAGE_SOURCE_NOT_UNIQUE = "PACKAGE_SOURCE_NOT_UNIQUE";

  private static final int MIN_SOCKETS = 0;
  private static final int MAX_SOCKETS = 2;

  private static final String DELETE_EXACT_SQL =
      "DELETE FROM character_inventory "
          + "WHERE id = ? AND character_id = ? AND equipped = 0 AND stack_count = ?";
  private static final String UPDATE_EXACT_SQL =
      "UPDATE character_inventory SET stack_count = stack_count - ? "
          + "WHERE id = ? AND character_id = ? AND equipped = 0 "
          + "AND stack_count = ? AND stack_count >= ?";
  private static final String DELETE_EXACT_TAB_SQL =
      "DELETE FROM character_inventory "
          + "WHERE id = ? AND character_id = ? AND tab = ? AND equipped = 0 AND stack_count = ?";
  private static final String UPDATE_EXACT_TAB_SQL =
      "UPDATE character_inventory SET stack_count = stack_count - ? "
          + "WHERE id = ? AND character_id = ? AND tab = ? AND equipped = 0 "
          + "AND stack_count = ? AND stack_count >= ?";
  private static final String CAS_UPDATE_SOCKET_SQL =
      "UPDATE p12_item_jewel_sockets "
          + "SET socket_count = ?, primary_socket_shape_id = ?, secondary_socket_shape_id = ?, "
          + "primary_jewel_id = ?, secondary_jewel_id = ?, updated_at = ? "
          + "WHERE character_id = ? AND item_row_id = ? AND socket_count = ? "
          + "AND primary_jewel_id = ? AND secondary_jewel_id = ?";
  private static final String INSERT_INITIAL_SOCKET_SQL =
      "INSERT OR IGNORE INTO p12_item_jewel_sockets "
          + "(character_id, item_row_id, socket_count, primary_socket_shape_id, "
          + "secondary_socket_shape_id, primary_jewel_id, secondary_jewel_id, updated_at) "
          + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
  private static final String RESOLVE_PACKAGE_SQL =
      "SELECT id, tab, slot_index, stack_count FROM character_inventory "
          + "WHERE character_id = ? AND item_id = ? AND equipped = 0 "
          + "AND slot_index >= 0 AND stack_count > 0 "
          + "ORDER BY tab ASC, slot_index ASC, id ASC LIMIT 2";

  private L082_AtomicStackAndSocketGuard() {}

  public record PackageSlot(long rowId, int tab, int slot, int stackCount) {}

  public record PackageResolution(boolean ok, String errorCode, PackageSlot slot) {
    public static PackageResolution matched(PackageSlot slot) {
      return new PackageResolution(true, "", slot);
    }

    public static PackageResolution rejected(String errorCode) {
      return new PackageResolution(false, errorCode, null);
    }
  }

  public static int deductExactStackInTx(
      Connection conn, long characterId, long rowId, int expectedStack, int take)
      throws SQLException {
    validateDeductArgs(conn, characterId, rowId, expectedStack, take);
    if (take == expectedStack) {
      executeDeleteCas(conn, DELETE_EXACT_SQL, rowId, characterId, null, expectedStack);
      return 0;
    }
    executeUpdateCas(conn, UPDATE_EXACT_SQL, take, rowId, characterId, null, expectedStack);
    return expectedStack - take;
  }

  public static int deductExactStackInTabInTx(
      Connection conn, long characterId, long rowId, int tab, int expectedStack, int take)
      throws SQLException {
    validateDeductArgs(conn, characterId, rowId, expectedStack, take);
    if (take == expectedStack) {
      executeDeleteCas(conn, DELETE_EXACT_TAB_SQL, rowId, characterId, tab, expectedStack);
      return 0;
    }
    executeUpdateCas(conn, UPDATE_EXACT_TAB_SQL, take, rowId, characterId, tab, expectedStack);
    return expectedStack - take;
  }

  public static void casUpdateJewelSocketInTx(
      Connection conn,
      int characterId,
      long itemRowId,
      int expectedSocketCount,
      String expectedPrimaryJewel,
      String expectedSecondaryJewel,
      int nextSocketCount,
      String nextPrimaryShape,
      String nextSecondaryShape,
      String nextPrimaryJewel,
      String nextSecondaryJewel)
      throws SQLException {
    validateSocketArgs(conn, characterId, itemRowId, expectedSocketCount, nextSocketCount);
    String expPrimary = norm(expectedPrimaryJewel);
    String expSecondary = norm(expectedSecondaryJewel);
    long now = System.currentTimeMillis();
    int updated =
        runSocketCasUpdate(
            conn,
            characterId,
            itemRowId,
            expectedSocketCount,
            expPrimary,
            expSecondary,
            nextSocketCount,
            norm(nextPrimaryShape),
            norm(nextSecondaryShape),
            norm(nextPrimaryJewel),
            norm(nextSecondaryJewel),
            now);
    if (updated == 1) {
      return;
    }
    if (expectedSocketCount == 0 && expPrimary.isEmpty() && expSecondary.isEmpty()) {
      insertInitialSocketCas(
          conn,
          characterId,
          itemRowId,
          nextSocketCount,
          norm(nextPrimaryShape),
          norm(nextSecondaryShape),
          norm(nextPrimaryJewel),
          norm(nextSecondaryJewel),
          now);
      return;
    }
    throw new BusinessRejectionException("Concurrent jewel socket CAS conflict");
  }

  public static PackageResolution resolveUniquePackageSlotInTx(
      Connection conn, long characterId, String itemId) throws SQLException {
    if (conn == null) {
      throw new IllegalArgumentException("Connection must not be null");
    }
    if (characterId <= 0L || itemId == null || itemId.isBlank()) {
      return PackageResolution.rejected(ERR_PACKAGE_SOURCE_NOT_UNIQUE);
    }
    try (PreparedStatement query = conn.prepareStatement(RESOLVE_PACKAGE_SQL)) {
      query.setLong(1, characterId);
      query.setString(2, itemId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return PackageResolution.rejected(ERR_PACKAGE_SOURCE_NOT_UNIQUE);
        }
        PackageSlot found =
            new PackageSlot(rows.getLong(1), rows.getInt(2), rows.getInt(3), rows.getInt(4));
        if (rows.next()) {
          return PackageResolution.rejected(ERR_PACKAGE_SOURCE_NOT_UNIQUE);
        }
        return PackageResolution.matched(found);
      }
    }
  }

  private static void validateDeductArgs(
      Connection conn, long characterId, long rowId, int expectedStack, int take) {
    if (conn == null) {
      throw new IllegalArgumentException("Connection must not be null");
    }
    if (characterId <= 0L || rowId <= 0L || take <= 0 || expectedStack < take) {
      throw new BusinessRejectionException("Invalid stack deduction arguments");
    }
  }

  private static void executeDeleteCas(
      Connection conn, String sql, long rowId, long characterId, Integer tab, int expectedStack)
      throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      int idx = 1;
      stmt.setLong(idx++, rowId);
      stmt.setLong(idx++, characterId);
      if (tab != null) {
        stmt.setInt(idx++, tab);
      }
      stmt.setInt(idx, expectedStack);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent inventory stack delete CAS conflict");
      }
    }
  }

  private static void executeUpdateCas(
      Connection conn,
      String sql,
      int take,
      long rowId,
      long characterId,
      Integer tab,
      int expectedStack)
      throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      int idx = 1;
      stmt.setInt(idx++, take);
      stmt.setLong(idx++, rowId);
      stmt.setLong(idx++, characterId);
      if (tab != null) {
        stmt.setInt(idx++, tab);
      }
      stmt.setInt(idx++, expectedStack);
      stmt.setInt(idx, take);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent inventory stack update CAS conflict");
      }
    }
  }

  private static void validateSocketArgs(
      Connection conn, int characterId, long itemRowId, int expectedCount, int nextCount) {
    if (conn == null) {
      throw new IllegalArgumentException("Connection must not be null");
    }
    boolean invalidExpected = expectedCount < MIN_SOCKETS || expectedCount > MAX_SOCKETS;
    boolean invalidNext = nextCount < MIN_SOCKETS || nextCount > MAX_SOCKETS;
    if (characterId <= 0 || itemRowId <= 0L || invalidExpected || invalidNext) {
      throw new BusinessRejectionException("Invalid jewel socket CAS arguments");
    }
  }

  private static int runSocketCasUpdate(
      Connection conn,
      int characterId,
      long itemRowId,
      int expectedSocketCount,
      String expectedPrimaryJewel,
      String expectedSecondaryJewel,
      int nextSocketCount,
      String nextPrimaryShape,
      String nextSecondaryShape,
      String nextPrimaryJewel,
      String nextSecondaryJewel,
      long now)
      throws SQLException {
    try (PreparedStatement update = conn.prepareStatement(CAS_UPDATE_SOCKET_SQL)) {
      update.setInt(1, nextSocketCount);
      update.setString(2, nextPrimaryShape);
      update.setString(3, nextSecondaryShape);
      update.setString(4, nextPrimaryJewel);
      update.setString(5, nextSecondaryJewel);
      update.setLong(6, now);
      update.setInt(7, characterId);
      update.setLong(8, itemRowId);
      update.setInt(9, expectedSocketCount);
      update.setString(10, expectedPrimaryJewel);
      update.setString(11, expectedSecondaryJewel);
      return update.executeUpdate();
    }
  }

  private static void insertInitialSocketCas(
      Connection conn,
      int characterId,
      long itemRowId,
      int nextSocketCount,
      String nextPrimaryShape,
      String nextSecondaryShape,
      String nextPrimaryJewel,
      String nextSecondaryJewel,
      long now)
      throws SQLException {
    try (PreparedStatement insert = conn.prepareStatement(INSERT_INITIAL_SOCKET_SQL)) {
      insert.setInt(1, characterId);
      insert.setLong(2, itemRowId);
      insert.setInt(3, nextSocketCount);
      insert.setString(4, nextPrimaryShape);
      insert.setString(5, nextSecondaryShape);
      insert.setString(6, nextPrimaryJewel);
      insert.setString(7, nextSecondaryJewel);
      insert.setLong(8, now);
      if (insert.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent jewel socket initial insert CAS conflict");
      }
    }
  }

  private static String norm(String value) {
    return value == null ? "" : value;
  }
}
