// 【模块职责】为分解回购归还材料提供与 RewardInventory 同构的未过期堆叠 UID 映射守卫。
// 【上游入口与下游输出】供 SalvageRecoveryVault.returnMaterial 在写事务内调用，输出 rowId 到唯一序列 UID 的映射。
// 【线程模型与不变量】必须在调用方 BEGIN IMMEDIATE 事务内执行；自动兼容无 expire_time 列的旧表，缺料或非法堆叠即拒绝。
// 【安全修改指南】过滤谓词须与 RewardInventory.NOT_EXPIRED 保持一致，修改后须运行 JewelImprintCraftFuzzTest 与旧库回归。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.StockIdentity;

public final class L065_SalvageVaultGuard {
  private static final String NOT_EXPIRED_CLAUSE =
      " AND (COALESCE(expire_time,'')='' OR julianday(expire_time)>julianday('now'))";

  private L065_SalvageVaultGuard() {}

  public static Map<Long, Long> boundNonExpiredMaterialUids(
      Connection connection, long owner, String itemId, int qty) throws SQLException {
    validateInputs(connection, owner, itemId, qty);
    String expiryClause = TradeModels.columnExists(connection, "character_inventory", "expire_time")
        ? NOT_EXPIRED_CLAUSE
        : "";
    String sql = "SELECT id,stack_count FROM character_inventory "
        + "WHERE character_id=? AND item_id=? AND equipped=0 AND slot_index>=0"
        + expiryClause
        + " ORDER BY tab,slot_index,id";
    return scanMaterialStacks(connection, sql, owner, itemId, qty);
  }

  private static void validateInputs(
      Connection connection, long owner, String itemId, int qty) {
    if (connection == null) {
      throw new IllegalArgumentException("Database connection is required");
    }
    if (owner <= 0) {
      throw new IllegalArgumentException("Invalid owner id");
    }
    if (itemId == null || itemId.isBlank()) {
      throw new IllegalArgumentException("Missing material item id");
    }
    if (qty <= 0) {
      throw new IllegalArgumentException("Invalid requested material quantity");
    }
  }

  private static Map<Long, Long> scanMaterialStacks(
      Connection connection, String sql, long owner, String itemId, int requested)
      throws SQLException {
    var known = new HashMap<Long, Long>();
    int left = requested;
    try (var scan = connection.prepareStatement(sql)) {
      scan.setLong(1, owner);
      scan.setString(2, itemId);
      try (var rows = scan.executeQuery()) {
        while (left > 0 && rows.next()) {
          left = recordStack(connection, owner, rows.getLong(1), rows.getInt(2), left, known);
        }
      }
    }
    if (left != 0) {
      throw new IllegalArgumentException("Missing granted materials to return");
    }
    return known;
  }

  private static int recordStack(
      Connection connection,
      long owner,
      long rowId,
      int amount,
      int left,
      Map<Long, Long> known) throws SQLException {
    if (amount <= 0) {
      throw new IllegalArgumentException("Invalid material stack");
    }
    known.put(rowId, StockIdentity.owned(connection, owner, rowId));
    return left - Math.min(left, amount);
  }
}
