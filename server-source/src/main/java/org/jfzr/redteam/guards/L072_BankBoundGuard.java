// 【模块职责】封装仓库实例级绑定标记探测、共享仓准入校验与扩容金币同步判定。
// 【上游入口与下游输出】供 BankItemTransfers、BankService、BankSync 次日单行接线调用；复用 TradeModels 判定契约。
// 【线程模型与不变量】完全无状态且只读连接；默认库缺失 is_bound 列时安全回退为 0，绝不吞掉 SQL 异常。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 server-source/build.py 并执行 GuildWarBankFuzzTest 验证全部分支。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import org.jfzr.economy.TradeModels;

/**
 * Zero-conflict security guard capsule for L072 (shared bank instance-bound bypass and
 * post-expansion gold UI desync).
 */
public final class L072_BankBoundGuard {
  private static final String INVENTORY_TABLE = "character_inventory";
  private static final String IS_BOUND_COLUMN = "is_bound";
  private static final String REJECT_MESSAGE = "Bound or non-tradable item cannot enter shared bank";

  private L072_BankBoundGuard() {}

  /**
   * Dynamically probes {@code character_inventory.is_bound} and reads the instance-level bound flag
   * for an unequipped bag slot. Safely falls back to {@code 0} when the default schema does not
   * define the {@code is_bound} column or no matching unequipped slot exists.
   */
  public static int readInstanceBoundFlag(
      Connection connection, long characterId, int tab, int slot) throws SQLException {
    Objects.requireNonNull(connection, "connection");
    if (characterId <= 0L || tab < 0 || slot < 0) {
      return 0;
    }
    if (!TradeModels.tableExists(connection, INVENTORY_TABLE)
        || !TradeModels.columnExists(connection, INVENTORY_TABLE, IS_BOUND_COLUMN)) {
      return 0;
    }
    String sql =
        "SELECT COALESCE(is_bound, 0) FROM character_inventory "
            + "WHERE character_id=? AND equipped=0 AND tab=? AND slot_index=? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      stmt.setInt(2, tab);
      stmt.setInt(3, slot);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  /**
   * Evaluates whether an item instance is allowed to enter the shared account bank, reusing
   * {@link TradeModels#isInstanceBoundForTrade(String, int, int)} and the 3-argument
   * {@link TradeModels#isTradable(String, String, boolean)}.
   */
  public static boolean isSharedBankAllowed(
      String bindType, String inventoryTab, int isBound, int enhanceLevel) {
    boolean instanceBound = TradeModels.isInstanceBoundForTrade(bindType, isBound, enhanceLevel);
    return TradeModels.isTradable(bindType, inventoryTab, instanceBound);
  }

  /**
   * Enforces shared account bank eligibility for an item instance, rejecting instance-bound or
   * non-tradable items with {@link IllegalArgumentException}.
   */
  public static void requireSharedBankAllowed(
      String bindType, String inventoryTab, int isBound, int enhanceLevel) {
    if (!isSharedBankAllowed(bindType, inventoryTab, isBound, enhanceLevel)) {
      throw new IllegalArgumentException(REJECT_MESSAGE);
    }
  }

  /**
   * Returns {@code true} when a bank expansion increased capacity and therefore deducted expansion
   * gold that must be synchronized to the client via {@code GoldSender.send}.
   */
  public static boolean shouldPushGoldSyncAfterExpand(int newCapacity, int prevCapacity) {
    return prevCapacity >= 0 && newCapacity > prevCapacity;
  }
}
