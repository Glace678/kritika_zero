// 【模块职责】封装个人仓与账号共享仓双向跨仓交换的 MaxPossessionLimit 持有上限防线胶囊。
// 【上游入口与下游输出】供 BankService.moveItemWithSnapshot 在既有写事务 JDBC 连接内单行挂载，只读查询 ItemInfo 与角色总持有量。
// 【线程模型与不变量】无状态且不自开连接或提交事务；双向跨仓换入个人仓后（扣减同 item_id 换出释放量）角色总持有量严格不超过 MaxPossessionLimit。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改持有量核算或同物交换规则后运行 L087_BankSwapPossessionTest 验证正向拦截、反向拦截与 1 换 1 放行。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Objects;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.BankService;

/**
 * Drop-in L087 security guard capsule closing the cross-bank reverse swap possession limit bypass
 * ({@code NEW_4_BANK_SWAP_POSSESSION}) in {@link BankService#moveItem}.
 *
 * <p>All business rejections throw {@link IllegalArgumentException} so {@code BankSync.handle} maps
 * them directly to native bank failure replies.
 */
public final class L087_BankSwapPossessionGuard {
  private static final int PERSONAL_CATEGORY = 0;

  private L087_BankSwapPossessionGuard() {}

  /**
   * 1-line drop-in guard for {@code BankService.moveItemWithSnapshot} right after {@code L551} in
   * the {@code fromCat == 0 && toCat >= 1} branch.
   *
   * <p>When {@code target == null}, the move only exports {@code source} out of personal bank and
   * never increases character possession. When {@code target != null}, {@code swapBankSlots} moves
   * {@code target} into personal bank while releasing {@code source}, so {@code target} must pass
   * {@code MaxPossessionLimit} accounting for any same-{@code item_id} release from {@code source}.
   */
  public static void requireReverseSwapWithinPossessionLimit(
      Connection connection,
      long characterId,
      BankService.BankItem source,
      BankService.BankItem target,
      int count)
      throws Exception {
    requireCrossBankMoveWithinPossessionLimit(
        connection, characterId, PERSONAL_CATEGORY, 1, source, target, count);
  }

  /**
   * Unified bidirectional cross-bank possession limit guard.
   *
   * <ul>
   *   <li>{@code fromCat == 0 && toCat >= 1}: checks incoming {@code target} when {@code target !=
   *       null}, subtracting {@code source.stackCount()} if {@code source} shares the same {@code
   *       item_id}.
   *   <li>{@code fromCat >= 1 && toCat == 0}: checks incoming {@code source} (quantity {@code
   *       count}), subtracting {@code target.stackCount()} if {@code target != null} and shares the
   *       same {@code item_id}.
   *   <li>Same-side moves (personal-to-personal or shared-to-shared): no-op.
   * </ul>
   */
  public static void requireCrossBankMoveWithinPossessionLimit(
      Connection connection,
      long characterId,
      int fromCat,
      int toCat,
      BankService.BankItem source,
      BankService.BankItem target,
      int count)
      throws Exception {
    requireValidInputs(connection, characterId, source, count);
    if (fromCat == PERSONAL_CATEGORY && toCat >= 1) {
      if (target == null) {
        return;
      }
      requireFullStackSwap(source, count);
      requireIncomingWithinLimit(connection, characterId, target, source, target.stackCount());
      return;
    }
    if (fromCat >= 1 && toCat == PERSONAL_CATEGORY) {
      if (target != null) {
        requireFullStackSwap(source, count);
      }
      requireIncomingWithinLimit(connection, characterId, source, target, count);
    }
  }

  private static void requireValidInputs(
      Connection connection, long characterId, BankService.BankItem source, int count) {
    if (connection == null) {
      throw new IllegalArgumentException("Connection is required");
    }
    if (characterId <= 0L) {
      throw new IllegalArgumentException("Invalid characterId: " + characterId);
    }
    if (source == null) {
      throw new IllegalArgumentException("Source bank item missing");
    }
    if (count <= 0 || count > source.stackCount()) {
      throw new IllegalArgumentException("Invalid bank move count: " + count);
    }
  }

  private static void requireFullStackSwap(BankService.BankItem source, int count) {
    if (count != source.stackCount()) {
      throw new IllegalArgumentException("Partial swap unsupported");
    }
  }

  private static void requireIncomingWithinLimit(
      Connection connection,
      long characterId,
      BankService.BankItem incoming,
      BankService.BankItem outgoing,
      int incomingCount)
      throws Exception {
    if (incomingCount <= 0) {
      throw new IllegalArgumentException("Invalid incoming bank item count: " + incomingCount);
    }
    int maxPossession = maxPossessionLimit(connection, incoming);
    if (maxPossession <= 0) {
      return;
    }
    long currentTotal = RewardInventory.totalCount(connection, characterId, incoming.itemId());
    long releasedCount = 0L;
    if (outgoing != null && Objects.equals(incoming.itemId(), outgoing.itemId())) {
      releasedCount = outgoing.stackCount();
    }
    long projected = Math.addExact(Math.subtractExact(currentTotal, releasedCount), incomingCount);
    if (projected > maxPossession) {
      throw new IllegalArgumentException("Bank move exceeds max possession limit");
    }
  }

  private static int maxPossessionLimit(Connection connection, BankService.BankItem item)
      throws SQLException {
    if (!tableExists(connection, "ItemInfo")
        || !hasTableColumn(connection, "ItemInfo", "MaxPossessionLimit")) {
      return 0;
    }
    if (item.itemRowId() > 0L) {
      return queryLimitByRowId(connection, item.itemRowId());
    }
    if (!hasTableColumn(connection, "ItemInfo", "Id")
        || item.itemId() == null
        || item.itemId().isBlank()) {
      return 0;
    }
    return queryLimitByItemId(connection, item.itemId());
  }

  private static int queryLimitByRowId(Connection connection, long itemRowId) throws SQLException {
    String sql = "SELECT MaxPossessionLimit FROM ItemInfo WHERE row_id=? LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, itemRowId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int queryLimitByItemId(Connection connection, String itemId) throws SQLException {
    String sql = "SELECT MaxPossessionLimit FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasTableColumn(Connection connection, String table, String column)
      throws SQLException {
    try (Statement st = connection.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rs.next()) {
        if (column.equalsIgnoreCase(rs.getString(2))) {
          return true;
        }
      }
      return false;
    }
  }
}
