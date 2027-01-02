/* 【模块职责】提供无状态限时经济守卫胶囊，统一阻断限时道具进入装备分解、NPC 合成与分解恢复仓退料路径。
 * 【上游入口与下游输出】供 DisassembleService、CraftingService 与 SalvageRecoveryVault 在写事务内调用；返回永久性 SQL 片段或永久道具候选集。
 * 【线程模型与不变量】纯静态无状态守卫，线程安全；任何非空白 expire_time 一律拒绝，缺 expire_time 列的历史老库保持兼容放行。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更永久性判定或 SQL 过滤后须编译并运行 L065_TimeLimitedEconomyTest 与 DisassembleAndSalvageLegacyExpireRegression。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.feature.FeatureDb;

/**
 * L065 独立限时经济守卫胶囊（零冲突交付）。
 *
 * <p>统一收敛装备分解（0x6F6B）、NPC 合成（0xE4E4）与分解恢复仓退料三条经济路径的永久性不变量：
 * 仅允许 {@code expire_time} 为 {@code NULL} 或空白的永久道具参与转换，并对不含 {@code expire_time}
 * 列的历史老库自动降级放行。
 */
public final class L065_TimeLimitedEconomyGuard {
  private static final String TABLE_INVENTORY = "character_inventory";
  private static final String COL_EXPIRE_TIME = "expire_time";
  private static final Pattern SAFE_ALIAS = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

  private L065_TimeLimitedEconomyGuard() {}

  /** 判断当前数据库连接中的 {@code character_inventory} 表是否包含 {@code expire_time} 列。 */
  public static boolean hasExpireTimeColumn(Connection connection) throws SQLException {
    requireConnection(connection);
    return TradeModels.columnExists(connection, TABLE_INVENTORY, COL_EXPIRE_TIME);
  }

  /** 判断给定的 {@code expire_time} 值是否属于限时道具（任意非空白时间戳均视为限时）。 */
  public static boolean isTimedExpireValue(String expireTime) {
    return expireTime != null && !expireTime.isBlank();
  }

  /**
   * 生成兼容老库的永久性 SQL 过滤片段（含前导 {@code " AND "}）。
   *
   * <p>历史老库缺失 {@code expire_time} 列时返回空串 {@code ""}；现代库返回 {@code " AND
   * COALESCE(TRIM([alias.]expire_time),'')=''"}。
   */
  public static String permanentOnlySqlClause(Connection connection, String tableAlias)
      throws SQLException {
    if (!hasExpireTimeColumn(connection)) {
      return "";
    }
    String columnRef = resolveExpireColumnRef(tableAlias);
    return " AND COALESCE(TRIM(" + columnRef + "),'')=''";
  }

  /**
   * 校验待分解单槽目标是否为永久道具；老库无 {@code expire_time} 列时默认放行。
   *
   * @return 槽位内存在待分解行且全部为永久道具（或老库无限时列）时返回 {@code true}；命中限时行或无匹配行时返回 {@code false}
   */
  public static boolean isPermanentDisassembleSlot(
      Connection connection, long owner, int tab, int slotIndex) throws SQLException {
    validateSlotArgs(connection, owner, tab, slotIndex);
    if (!hasExpireTimeColumn(connection)) {
      return true;
    }
    String sql =
        "SELECT expire_time FROM character_inventory "
            + "WHERE character_id=? AND tab=? AND slot_index=? AND equipped=0 AND stack_count=1 "
            + "LIMIT 2";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, owner);
      query.setInt(2, tab);
      query.setInt(3, slotIndex);
      try (ResultSet rows = query.executeQuery()) {
        return checkPermanentDisassembleRows(rows);
      }
    }
  }

  /**
   * 强制校验待分解单槽目标为永久道具；命中限时道具时抛出 {@link BusinessRejectionException} 触发事务回滚。
   */
  public static void requirePermanentDisassembleSlot(
      Connection connection, long owner, int tab, int slotIndex) throws SQLException {
    validateSlotArgs(connection, owner, tab, slotIndex);
    if (!hasExpireTimeColumn(connection)) {
      return;
    }
    String sql =
        "SELECT expire_time FROM character_inventory "
            + "WHERE character_id=? AND tab=? AND slot_index=? AND equipped=0 AND stack_count=1 "
            + "LIMIT 2";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, owner);
      query.setInt(2, tab);
      query.setInt(3, slotIndex);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          if (isTimedExpireValue(rows.getString(1))) {
            throw new BusinessRejectionException(
                "Time-limited equipment cannot be disassembled into permanent materials");
          }
        }
      }
    }
  }

  /**
   * 筛选仅限永久材料的 NPC 合成候选行（与 {@code CraftingService.readUnexpiredMaterialRows} 签名对齐）。
   */
  public static List<FeatureDb.InvRow> selectPermanentMaterialRows(
      Connection connection, long owner, String itemId) throws SQLException {
    validateMaterialArgs(connection, owner, itemId);
    String expireFilter = permanentOnlySqlClause(connection, null);
    String sql =
        "SELECT id,slot_index,tab,item_row_id,item_id,stack_count,equipped,option_choice"
            + " FROM character_inventory"
            + " WHERE character_id=? AND item_id=? AND equipped=0 AND slot_index>=0"
            + expireFilter
            + " ORDER BY tab,slot_index,id";
    var entries = new ArrayList<FeatureDb.InvRow>();
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, owner);
      query.setString(2, itemId);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          entries.add(readInvRow(rows));
        }
      }
    }
    return List.copyOf(entries);
  }

  /**
   * 筛选仅限永久材料的分解恢复仓退料堆叠并绑定 UID（与 {@code SalvageRecoveryVault.boundMaterialUids} 签名对齐）。
   */
  public static Map<Long, Long> boundPermanentMaterialUids(
      Connection connection, long owner, String itemId, int requested) throws SQLException {
    validateMaterialArgs(connection, owner, itemId);
    if (requested <= 0) {
      throw new IllegalArgumentException("Invalid requested material quantity");
    }
    String expireFilter = permanentOnlySqlClause(connection, null);
    String sql =
        "SELECT id,stack_count FROM character_inventory"
            + " WHERE character_id=? AND item_id=? AND equipped=0 AND slot_index>=0"
            + expireFilter
            + " ORDER BY tab,slot_index,id";
    return scanPermanentMaterialUids(connection, sql, owner, itemId, requested);
  }

  /** 统计角色背包内可用于恢复仓退料的永久材料总数（自动兼容无 {@code expire_time} 列老库）。 */
  public static long countPermanentMaterials(Connection connection, long owner, String itemId)
      throws Exception {
    validateMaterialArgs(connection, owner, itemId);
    return RewardInventory.count(connection, owner, itemId, false);
  }

  /** 仅从永久材料堆叠中扣除指定数量（自动兼容无 {@code expire_time} 列老库，绝不消耗限时材料）。 */
  public static List<RewardInventory.Removed> removePermanentMaterials(
      Connection connection, long owner, String itemId, int quantity) throws Exception {
    validateMaterialArgs(connection, owner, itemId);
    if (quantity <= 0) {
      throw new IllegalArgumentException("Invalid requested material quantity");
    }
    return RewardInventory.remove(connection, owner, itemId, quantity, false);
  }

  private static boolean checkPermanentDisassembleRows(ResultSet rows) throws SQLException {
    boolean found = false;
    while (rows.next()) {
      found = true;
      if (isTimedExpireValue(rows.getString(1))) {
        return false;
      }
    }
    return found;
  }

  private static Map<Long, Long> scanPermanentMaterialUids(
      Connection connection, String sql, long owner, String itemId, int requested)
      throws SQLException {
    var known = new HashMap<Long, Long>();
    int left = requested;
    try (PreparedStatement scan = connection.prepareStatement(sql)) {
      scan.setLong(1, owner);
      scan.setString(2, itemId);
      try (ResultSet rows = scan.executeQuery()) {
        while (left > 0 && rows.next()) {
          left = bindPermanentStack(connection, owner, rows.getLong(1), rows.getInt(2), left, known);
        }
      }
    }
    if (left != 0) {
      throw new IllegalArgumentException("Missing granted materials to return");
    }
    return known;
  }

  private static int bindPermanentStack(
      Connection connection,
      long owner,
      long rowId,
      int amount,
      int left,
      Map<Long, Long> known)
      throws SQLException {
    if (amount <= 0) {
      throw new IllegalArgumentException("Invalid material stack");
    }
    known.put(rowId, StockIdentity.owned(connection, owner, rowId));
    return left - Math.min(left, amount);
  }

  private static FeatureDb.InvRow readInvRow(ResultSet rows) throws SQLException {
    return new FeatureDb.InvRow(
        rows.getLong(1),
        rows.getInt(2),
        rows.getInt(3),
        rows.getLong(4),
        rows.getString(5),
        rows.getInt(6),
        rows.getInt(7) != 0,
        rows.getString(8));
  }

  private static String resolveExpireColumnRef(String tableAlias) {
    if (tableAlias == null || tableAlias.isBlank()) {
      return COL_EXPIRE_TIME;
    }
    String trimmed = tableAlias.trim();
    if (!SAFE_ALIAS.matcher(trimmed).matches()) {
      throw new IllegalArgumentException("Invalid SQL table alias: " + tableAlias);
    }
    return trimmed + "." + COL_EXPIRE_TIME;
  }

  private static void requireConnection(Connection connection) {
    if (connection == null) {
      throw new IllegalArgumentException("Database connection is required");
    }
  }

  private static void validateSlotArgs(Connection connection, long owner, int tab, int slotIndex) {
    requireConnection(connection);
    if (owner <= 0 || tab < 0 || slotIndex < 0) {
      throw new IllegalArgumentException("Invalid disassemble slot coordinates");
    }
  }

  private static void validateMaterialArgs(Connection connection, long owner, String itemId) {
    requireConnection(connection);
    if (owner <= 0) {
      throw new IllegalArgumentException("Invalid owner id");
    }
    if (itemId == null || itemId.isBlank()) {
      throw new IllegalArgumentException("Missing material item id");
    }
  }
}
