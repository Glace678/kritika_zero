/* 【模块职责】提供衣柜（AVATAR/AVATAR_LOOK）、宠物（PET）与时装快捷栏穿戴的事务内显式装绑守卫胶囊。
 * 【上游入口与下游输出】供 Phase3Gear.equipBagItem 与 P12TownAvatarQuickSlotService.swapSingleAvatar 接线，读写 SQLite ItemInfo 与 character_inventory。
 * 【线程模型与不变量】无状态纯函数与调用方连接事务内原子写；仅对已穿戴（equipped=1）的 BIND_ON_EQUIP 实例置 is_bound=1，失败随事务回滚，缺列安全降级。
 * 【修改后的验证入口】构建 server-source/build.py 后运行 org.jfzr.redteam.fuzz.L063_EquipmentSwapStatFuzzTest_Phase3Boe。
 */
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import org.jfzr.economy.TradeModels;

/**
 * 事务内显式装绑防御胶囊（L063）。
 *
 * <p>复刻 {@code EquipmentActionDao.java:L191-L266} 的 {@code BIND_ON_EQUIP} 契约：
 * 复用调用方 {@link Connection} 事务，探测 {@code ItemInfo.BindType} 与
 * {@code character_inventory.is_bound} 列存在性；在精简历史测试库缺列时安全降级为无操作，
 * 在标准库中对匹配且已穿戴（{@code equipped=1}）的装绑实例原子置位 {@code is_bound=1}。
 */
public final class L063_Phase3GearBoeGuard {
  public static final String BIND_ON_EQUIP = "BIND_ON_EQUIP";

  private static final String QUERY_BY_ROW_AND_ID =
      "SELECT BindType FROM ItemInfo WHERE row_id=? AND Id=? LIMIT 1";
  private static final String QUERY_BY_ID =
      "SELECT BindType FROM ItemInfo WHERE Id=? LIMIT 1";
  private static final String QUERY_BY_ROW =
      "SELECT BindType FROM ItemInfo WHERE row_id=? LIMIT 1";
  private static final String QUERY_EQUIPPED_ITEM_REF =
      "SELECT item_row_id, item_id FROM character_inventory"
          + " WHERE id=? AND character_id=? AND equipped=1 LIMIT 1";
  private static final String UPDATE_IS_BOUND =
      "UPDATE character_inventory SET is_bound=1"
          + " WHERE id=? AND character_id=? AND equipped=1";

  private L063_Phase3GearBoeGuard() {}

  /**
   * 判定 {@code ItemInfo.BindType} 是否属于穿戴绑定（{@code BIND_ON_EQUIP}）。
   *
   * <p>与 {@code EquipmentActionDao} 保持完全一致：{@code trim} 后大小写不敏感精确匹配
   * {@code "BIND_ON_EQUIP"}。
   */
  public static boolean isBindOnEquip(String bindType) {
    return bindType != null && BIND_ON_EQUIP.equalsIgnoreCase(bindType.trim());
  }

  /**
   * 在调用方连接内判定目标道具模板是否为 {@code BIND_ON_EQUIP}。
   *
   * <p>当精简测试库缺少 {@code ItemInfo.BindType} 列或未命中模板时安全返回 {@code false}。
   */
  public static boolean shouldBindOnEquip(Connection conn, long itemRowId, String itemId)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    boolean hasItemId = itemId != null && !itemId.isBlank();
    if (itemRowId <= 0L && !hasItemId) {
      return false;
    }
    if (!TradeModels.columnExists(conn, "ItemInfo", "BindType")) {
      return false;
    }
    String bindType = queryBindType(conn, itemRowId, itemId, hasItemId);
    return isBindOnEquip(bindType);
  }

  /**
   * 在调用方事务内对已穿戴的 {@code BIND_ON_EQUIP} 实例原子置位 {@code is_bound=1}。
   *
   * <p>仅更新满足 {@code id=? AND character_id=? AND equipped=1} 的行；若缺列、非装绑、
   * 未穿戴或归属不匹配则安全降级为无操作并返回 {@code false}。
   */
  public static boolean applyBindOnEquip(
      Connection conn, long characterId, long inventoryId, long itemRowId, String itemId)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (characterId <= 0L || inventoryId <= 0L) {
      return false;
    }
    if (!TradeModels.columnExists(conn, "character_inventory", "is_bound")) {
      return false;
    }
    if (!shouldBindOnEquip(conn, itemRowId, itemId)) {
      return false;
    }
    return markEquippedInstanceBound(conn, characterId, inventoryId);
  }

  /**
   * 便捷重载：面向仅持有 {@code (characterId, inventoryId)} 的调用方（如
   * {@code P12TownAvatarQuickSlotService.swapSingleAvatar}），在同事务内解析已穿戴实例的
   * {@code (item_row_id, item_id)} 并委托 {@link #applyBindOnEquip(Connection, long, long, long, String)}。
   */
  public static boolean applyBindOnEquip(Connection conn, long characterId, long inventoryId)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (characterId <= 0L || inventoryId <= 0L) {
      return false;
    }
    if (!TradeModels.columnExists(conn, "character_inventory", "is_bound")) {
      return false;
    }
    try (PreparedStatement stmt = conn.prepareStatement(QUERY_EQUIPPED_ITEM_REF)) {
      stmt.setLong(1, inventoryId);
      stmt.setLong(2, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return false;
        }
        return applyBindOnEquip(
            conn, characterId, inventoryId, rows.getLong(1), rows.getString(2));
      }
    }
  }

  private static String queryBindType(
      Connection conn, long itemRowId, String itemId, boolean hasItemId) throws SQLException {
    if (itemRowId > 0L && hasItemId) {
      return querySingleString(conn, QUERY_BY_ROW_AND_ID, itemRowId, itemId);
    }
    if (hasItemId) {
      return querySingleString(conn, QUERY_BY_ID, null, itemId);
    }
    return querySingleString(conn, QUERY_BY_ROW, itemRowId, null);
  }

  private static String querySingleString(
      Connection conn, String sql, Long itemRowId, String itemId) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      int idx = 1;
      if (itemRowId != null) {
        stmt.setLong(idx++, itemRowId);
      }
      if (itemId != null) {
        stmt.setString(idx, itemId);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  private static boolean markEquippedInstanceBound(
      Connection conn, long characterId, long inventoryId) throws SQLException {
    try (PreparedStatement update = conn.prepareStatement(UPDATE_IS_BOUND)) {
      update.setLong(1, inventoryId);
      update.setLong(2, characterId);
      return update.executeUpdate() == 1;
    }
  }
}
