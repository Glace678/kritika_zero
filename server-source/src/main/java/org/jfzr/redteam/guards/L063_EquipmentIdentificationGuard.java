/* 【模块职责】提供主装备穿戴入口与装备快照层的双层未鉴定装备拦截胶囊。
 * 【上游入口与下游输出】供 EquipmentActionDao 穿戴校验与 EquipmentLoadoutSnapshot 快照读取接入，读取 SQLite ItemInfo 与 character_inventory。
 * 【线程模型与不变量】无状态纯函数与只读 SQL 校验，复用调用方数据库连接与事务；最小化测试库缺列时默认放行，列存在时对未鉴定装备硬拒绝。
 * 【修改后的验证入口】编译 server-source/build.py 后运行 org.jfzr.redteam.fuzz.L063_EquipmentSwapStatFuzzTest。
 */
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import org.jfzr.economy.TradeModels;

/**
 * 双层未鉴定装备拦截胶囊（L063）。
 *
 * <p>与 {@code org.jfzr.economy.EquipmentIdentificationValues}（{@code SOURCE = "p3:SDB-identify"}）
 * 保持同一鉴定标记契约：当 {@code ItemInfo.EquipInfo_Identified} 为 {@code False}（忽略大小写）时，
 * {@code character_inventory.option_choice} 必须包含已鉴定标记，否则在穿戴入口硬拒绝并在快照层过滤。
 */
public final class L063_EquipmentIdentificationGuard {
  public static final String IDENTIFIED_MARKER = "p3:SDB-identify";
  public static final String UNIDENTIFIED_ERROR_MESSAGE =
      "Equipment must be identified before equipping";

  private static final String EQUIP_QUERY =
      "SELECT i.EquipInfo_Identified, v.option_choice"
          + " FROM character_inventory v"
          + " JOIN ItemInfo i ON i.row_id = v.item_row_id"
          + " WHERE v.character_id = ? AND v.id = ?";

  private static final String SNAPSHOT_QUERY =
      "SELECT i.EquipInfo_Identified, v.option_choice"
          + " FROM character_inventory v"
          + " JOIN ItemInfo i ON i.row_id = v.item_row_id"
          + " WHERE v.id = ?";

  private L063_EquipmentIdentificationGuard() {}

  /**
   * 判定单件装备是否已满足鉴定要求。
   *
   * <p>仅当 {@code equipInfoIdentified} 忽略空白与大小写等于 {@code "false"} 时，
   * 要求 {@code optionChoice} 包含 {@link #IDENTIFIED_MARKER}；其余情况（如 {@code True}、空值）默认放行。
   */
  public static boolean isIdentified(String equipInfoIdentified, String optionChoice) {
    if (equipInfoIdentified == null || !"false".equalsIgnoreCase(equipInfoIdentified.trim())) {
      return true;
    }
    return optionChoice != null && optionChoice.contains(IDENTIFIED_MARKER);
  }

  /**
   * 穿戴入口守卫：要求目标背包装备已完成鉴定，否则抛出 {@link IllegalArgumentException}。
   *
   * <p>当最小化测试库缺少 {@code ItemInfo.EquipInfo_Identified} 或 {@code character_inventory.option_choice}
   * 列时直接放行，避免破坏不涉及鉴定流程的历史测试。
   */
  public static void requireIdentifiedForEquip(
      Connection conn, long characterId, long inventoryId) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (!hasIdentificationColumns(conn)) {
      return;
    }
    try (PreparedStatement stmt = conn.prepareStatement(EQUIP_QUERY)) {
      stmt.setLong(1, characterId);
      stmt.setLong(2, inventoryId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next() || !isIdentified(rows.getString(1), rows.getString(2))) {
          throw new IllegalArgumentException(UNIDENTIFIED_ERROR_MESSAGE);
        }
      }
    }
  }

  /**
   * 快照层防御性过滤守卫：判定已穿戴实例是否允许计入角色装备快照与属性汇总。
   *
   * <p>当最小化测试库缺少鉴定相关列时返回 {@code true}；列存在且查无记录或未鉴定时返回 {@code false}。
   */
  public static boolean isSnapshotItemIdentified(Connection conn, long inventoryId)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (!hasIdentificationColumns(conn)) {
      return true;
    }
    try (PreparedStatement stmt = conn.prepareStatement(SNAPSHOT_QUERY)) {
      stmt.setLong(1, inventoryId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return false;
        }
        return isIdentified(rows.getString(1), rows.getString(2));
      }
    }
  }

  private static boolean hasIdentificationColumns(Connection conn) throws SQLException {
    return TradeModels.columnExists(conn, "ItemInfo", "EquipInfo_Identified")
        && TradeModels.columnExists(conn, "character_inventory", "option_choice");
  }
}
