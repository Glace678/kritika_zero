// 【模块职责】提供 L081 破损装备即插即用静态校验胶囊，统一拦截 maxDurability > 0 且 durability <= 0.0 的装备操作。
// 【上游入口与下游输出】供强化、符文强化、附魔、鉴定/重鉴定、骰子洗练、交易托管与存仓读目标方法单行接线；只读 character_inventory 与 ItemInfo。
// 【线程模型与不变量】无状态纯静态方法；复用调用方 SQLite 写事务连接，非有限值抛 IllegalArgumentException，破损装备抛 IllegalStateException，非耐久道具（maxDurability <= 0）100% 放行。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改判定条件后运行 L081_BrokenGearGuard.selfTest() 与 EnhanceReidentifyRaceTest，严禁误杀无耐久材料或时装。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Drop-in broken-equipment guard for L081.
 *
 * <p>Rejects any equipment whose {@code maxDurability > 0} and {@code currentDurability <= 0.0}
 * while leaving consumables, materials, and non-durability items ({@code maxDurability <= 0})
 * unaffected.
 */
public final class L081_BrokenGearGuard {
  private static final String DEFAULT_OP = "equipment_operation";

  private L081_BrokenGearGuard() {}

  public static boolean isBroken(double maxDurability, double currentDurability) {
    if (!Double.isFinite(maxDurability) || !Double.isFinite(currentDurability)) {
      throw new IllegalArgumentException(
          "Non-finite durability values: max=" + maxDurability + ", current=" + currentDurability);
    }
    return maxDurability > 0.0 && currentDurability <= 0.0;
  }

  public static void requireNotBroken(
      double maxDurability, double currentDurability, String opName) {
    if (!isBroken(maxDurability, currentDurability)) {
      return;
    }
    String label = (opName == null || opName.isBlank()) ? DEFAULT_OP : opName.trim();
    throw new IllegalStateException(
        "Broken gear rejected for "
            + label
            + " (durability="
            + currentDurability
            + ", maxDurability="
            + maxDurability
            + "); repair required");
  }

  public static void requireNotBroken(Connection conn, long characterId, long inventoryId)
      throws SQLException {
    requireNotBroken(conn, characterId, inventoryId, DEFAULT_OP);
  }

  public static void requireNotBroken(
      Connection conn, long characterId, long inventoryId, String opName) throws SQLException {
    if (conn == null || characterId <= 0L || inventoryId <= 0L) {
      throw new IllegalArgumentException(
          "Invalid guard arguments: characterId=" + characterId + ", inventoryId=" + inventoryId);
    }
    if (!hasColumn(conn, "character_inventory", "durability")
        || !hasColumn(conn, "ItemInfo", "EquipInfo_MaxDurability")) {
      return;
    }
    String sql =
        "SELECT COALESCE("
            + "NULLIF(TRIM(CAST(i.EquipInfo_MaxDurability AS TEXT)), ''), "
            + "(SELECT NULLIF(TRIM(CAST(i2.EquipInfo_MaxDurability AS TEXT)), '') "
            + " FROM ItemInfo i2 WHERE i2.Id = v.item_id ORDER BY i2.row_id LIMIT 1), "
            + "'0'), "
            + "COALESCE(v.durability, 0.0) "
            + "FROM character_inventory v "
            + "LEFT JOIN ItemInfo i ON i.row_id = v.item_row_id AND i.Id = v.item_id "
            + "WHERE v.id = ? AND v.character_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, inventoryId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException(
              "Inventory item not owned by character: inventoryId="
                  + inventoryId
                  + ", characterId="
                  + characterId);
        }
        double maxDurability = parseDoubleOrZero(rs.getString(1));
        double currentDurability = rs.getDouble(2);
        requireNotBroken(maxDurability, currentDurability, opName);
      }
    }
  }

  private static double parseDoubleOrZero(String raw) {
    if (raw == null || raw.isBlank()) {
      return 0.0;
    }
    try {
      return Double.parseDouble(raw.trim());
    } catch (NumberFormatException ignored) {
      return 0.0;
    }
  }

  private static boolean hasColumn(Connection conn, String table, String column)
      throws SQLException {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rs.next()) {
        if (column.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  public static void selfTest() {
    assertThrows(IllegalStateException.class, () -> requireNotBroken(100.0, 0.0, "enhance"));
    assertThrows(IllegalStateException.class, () -> requireNotBroken(100.0, -0.5, "enchant"));
    assertThrows(IllegalArgumentException.class, () -> requireNotBroken(Double.NaN, 10.0, "nan"));
    assertThrows(
        IllegalArgumentException.class, () -> requireNotBroken(100.0, Double.POSITIVE_INFINITY, "inf"));
    assertThrows(
        IllegalArgumentException.class, () -> requireNotBroken(100.0, Double.NEGATIVE_INFINITY, "ninf"));
    requireNotBroken(100.0, 0.01, "healthy_low");
    requireNotBroken(100.0, 100.0, "healthy_full");
    requireNotBroken(0.0, 0.0, "consumable_or_material");
    requireNotBroken(-1.0, 0.0, "non_durability_costume");
  }

  private static void assertThrows(Class<? extends Throwable> expected, Runnable action) {
    try {
      action.run();
    } catch (Throwable ex) {
      if (expected.isInstance(ex)) {
        return;
      }
      throw new AssertionError("Expected " + expected.getName() + " but got " + ex, ex);
    }
    throw new AssertionError("Expected " + expected.getName() + " to be thrown");
  }

  public static void main(String[] args) {
    selfTest();
    System.out.println("PASS L081_BrokenGearGuard.selfTest");
  }
}
