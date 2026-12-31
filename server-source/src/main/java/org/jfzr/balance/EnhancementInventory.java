// 读取装备与已赚取材料，在同一写事务核对费用、等级、材料余量与祝福记录。
package org.jfzr.balance;

import java.sql.*;
import java.util.Set;
import org.jfzr.balance.EnhanceService.EnhanceTarget;
import org.jfzr.economy.EconomyTransaction;
import org.jfzr.economy.TradeModels;
import org.jfzr.util.InventoryTabIndex;
import static org.jfzr.balance.EnhanceService.isEnhanceStone;

final class EnhancementInventory {
  private EnhancementInventory() {}

  static final int EQUIPMENT_TAB = InventoryTabIndex.of("EQUIPMENT_TAB");
  private static final int CONSUME_TAB = InventoryTabIndex.of("CONSUME_TAB");
  private static final int MATERIAL_TAB = InventoryTabIndex.of("MATERIAL_TAB");
  private static final Set<String> ENHANCEABLE_PARTS = Set.of(
      "MAIN_WEAPON", "SUB_WEAPON", "HEAD", "UPPER", "LOWER", "HAND", "FOOT",
      "SHOULDER", "BELT", "EAR", "NECK", "FINGER", "RING", "BRACELET");

  record EarnedMaterial(long item, String itemId, int quantity, int tab) {}

  static String gradeColumnExpr(Connection connection) throws SQLException {
    boolean hasInvGrade = TradeModels.columnExists(connection, "character_inventory", "grade");
    boolean hasItemGrade = TradeModels.columnExists(connection, "ItemInfo", "Grade");
    if (hasInvGrade && hasItemGrade) {
      return "COALESCE(NULLIF(v.grade,''),NULLIF(i.Grade,''),'LOW')";
    }
    if (hasItemGrade) {
      return "COALESCE(NULLIF(i.Grade,''),'LOW')";
    }
    if (hasInvGrade) {
      return "COALESCE(NULLIF(v.grade,''),'LOW')";
    }
    return "'LOW'";
  }

  static EnhanceTarget readTarget(
      Connection connection, long id, int tab, int slot, boolean worn) throws SQLException {
    if (!worn && tab != EQUIPMENT_TAB) {
      throw new IllegalArgumentException("Unsupported enhance target tab: " + tab);
    }
    String target =
        worn
            ? " JOIN character_equipment e ON e.character_id=v.character_id AND e.instance_id=v.id"
                + " JOIN equipment_slot_map m ON m.slot=e.slot AND m.enabled=1 AND m.equip_tab='BASIC'"
                + " WHERE v.character_id=? AND m.tab_index=? AND m.slot_index=? AND v.equipped=1"
            : " WHERE v.character_id=? AND v.tab=? AND v.slot_index=? AND v.equipped=0";
    String projection =
        "SELECT v.id,v.enhance_level,CAST(COALESCE(NULLIF(i.ItemLevel,''),'1') AS INTEGER),"
            + "i.EquipInfo_EquipPart,i.EnhanceInfo_Enable,ch.gold,"
            + (worn ? "m.slot," : "NULL,")
            + gradeColumnExpr(connection);
    String inventoryTabFilter =
        TradeModels.columnExists(connection, "ItemInfo", "InventoryTab")
            ? " AND i.InventoryTab='EQUIPMENT_TAB'"
            : "";
    String expireFilter = expireFilter(connection, "v.");
    try (var findCharacterInventory =
        connection.prepareStatement(
            projection
                + " FROM character_inventory v JOIN game_character ch ON ch.id=v.character_id"
                + EconomyTransaction.activeCharacterClause(connection, "ch")
                + " JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id"
                + target
                + inventoryTabFilter
                + " AND v.stack_count=1"
                + expireFilter)) {
      findCharacterInventory.setLong(1, id);
      findCharacterInventory.setInt(2, worn ? tab : EQUIPMENT_TAB);
      findCharacterInventory.setInt(3, slot);
      try (var rows = findCharacterInventory.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("No eligible equipment");
        }

        long item = rows.getLong(1);
        int enhancement = rows.getInt(2);
        int itemLevel = rows.getInt(3);
        String part = rows.getString(4), flag = rows.getString(5);
        long gold = rows.getLong(6);
        String wornSlot = rows.getString(7);
        String grade = rows.getString(8);
        if (rows.next()) {
          throw new IllegalArgumentException("Ambiguous equipment location");
        }

        validateEnhanceablePart(part, flag, enhancement);
        return new EnhanceTarget(item, enhancement, itemLevel, grade, gold, wornSlot, part);
      }
    }
  }

  static void validateEnhanceablePart(String part, String flag, int enhancement) {
    String normalizedFlag = flag == null ? null : flag.trim();
    if (part == null
        || !ENHANCEABLE_PARTS.contains(part)
        || "false".equalsIgnoreCase(normalizedFlag)
        || "0".equals(normalizedFlag)
        || enhancement < 0
        || enhancement >= 20) {
      throw new IllegalArgumentException("Unsupported part or at cap");
    }
  }

  static EarnedMaterial readMaterial(
      Connection connection, long id, int materialTab, int stoneSlot, String stoneId,
      EnhanceTarget target) throws SQLException {
    if (materialTab >= 0 && materialTab != CONSUME_TAB && materialTab != MATERIAL_TAB) {
      throw new IllegalArgumentException("Unsupported material tab");
    }
    String tabFilter = materialTab >= 0 ? " AND tab=?" : " AND tab IN (?,?)";
    String sql =
        "SELECT id,item_id,stack_count,tab,item_row_id FROM character_inventory"
            + " WHERE character_id=? AND item_id=?"
            + tabFilter
            + " AND slot_index=? AND equipped=0"
            + expireFilter(connection, "");
    try (var ps = connection.prepareStatement(sql)) {
      ps.setLong(1, id);
      ps.setString(2, stoneId);
      int idx = 3;
      if (materialTab >= 0) {
        ps.setInt(idx++, materialTab);
      } else {
        ps.setInt(idx++, CONSUME_TAB);
        ps.setInt(idx++, MATERIAL_TAB);
      }
      ps.setInt(idx, stoneSlot);
      try (var currentRows = ps.executeQuery()) {
        if (!currentRows.next()) {
          throw new IllegalArgumentException("No earned material");
        }
        long stone = currentRows.getLong(1);
        String actualItemId = currentRows.getString(2);
        int qty = currentRows.getInt(3);
        int stoneTab = currentRows.getInt(4);
        long itemRowId = currentRows.getLong(5);
        if (currentRows.next() || stone == target.item() || qty < 1) {
          throw new IllegalArgumentException("Invalid material");
        }
        if (!isEnhanceStone(
            connection, itemRowId, actualItemId, target.itemLevel(), target.equipPart())) {
          throw new IllegalArgumentException("Unsupported enhance stone: " + actualItemId);
        }
        return new EarnedMaterial(stone, actualItemId, qty, stoneTab);
      }
    }
  }


  static String expireFilter(Connection connection, String prefix) throws SQLException {
    if (!TradeModels.columnExists(connection, "character_inventory", "expire_time")) {
      return "";
    }
    return " AND (COALESCE(" + prefix + "expire_time,'')='' OR julianday(" + prefix
        + "expire_time)>julianday('now'))";
  }

  static int misses(Connection connection, long item, long id) throws SQLException {
    try (var findSoloEnhanceBlessing =
        connection.prepareStatement(
            "SELECT misses FROM solo_enhance_blessing WHERE instance_id=? AND character_id=?")) {
      findSoloEnhanceBlessing.setLong(1, item);
      findSoloEnhanceBlessing.setLong(2, id);
      try (var localRows = findSoloEnhanceBlessing.executeQuery()) {
        if (localRows.next()) {
          return localRows.getInt(1);
        }
      }
    }
    return 0;
  }

  private static void execOneUpdate(
      Connection connection, String sql, String err, boolean sqlEx, Object... args)
      throws SQLException {
    try (var ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      if (ps.executeUpdate() != 1) {
        if (sqlEx) {
          throw new SQLException(err);
        }
        throw new IllegalStateException(err);
      }
    }
  }

  static void debitGold(Connection connection, long id, int fee) throws SQLException {
    execOneUpdate(
        connection,
        "UPDATE game_character SET gold=gold-? WHERE id=? AND gold>=?"
            + EconomyTransaction.activeCharacterClause(connection, ""),
        "Gold changed", false, fee, id, fee);
  }

  static void consumeMaterial(Connection connection, long id, long stone, int qty)
      throws SQLException {
    String sql = qty == 1
        ? "DELETE FROM character_inventory WHERE id=? AND character_id=? AND stack_count=?"
        : "UPDATE character_inventory SET stack_count=stack_count-1 WHERE id=? AND character_id=? AND stack_count=?";
    execOneUpdate(connection, sql, "Material changed", false, stone, id, qty);
  }

  static void updateEnhancement(Connection connection, long id, long item, int e, int next)
      throws SQLException {
    execOneUpdate(
        connection,
        "UPDATE character_inventory SET enhance_level=? WHERE id=? AND character_id=? AND enhance_level=?",
        "Equipment changed", false, next, item, id, e);
  }

  static void saveBlessing(Connection connection, long id, long item, int blessing)
      throws SQLException {
    execOneUpdate(
        connection,
        "INSERT INTO solo_enhance_blessing(instance_id,character_id,misses) VALUES(?,?,?) "
            + "ON CONFLICT(instance_id) DO UPDATE SET misses=excluded.misses,character_id=excluded.character_id",
        "Enhancement blessing write failed", true, item, id, blessing);
    verifyBlessing(connection, id, item, blessing);
  }

  private static void verifyBlessing(Connection connection, long owner, long item, int blessing)
      throws SQLException {
    try (var read = connection.prepareStatement(
        "SELECT 1 FROM solo_enhance_blessing WHERE instance_id=? AND character_id=? AND misses=?")) {
      read.setLong(1, item);
      read.setLong(2, owner);
      read.setInt(3, blessing);
      try (var rows = read.executeQuery()) {
        if (!rows.next()) {
          throw new SQLException("Enhancement blessing was not persisted");
        }
      }
    }
  }

  static void verifyLegacySettlement(Connection connection, long owner,
      EnhanceTarget target, EarnedMaterial material, int level, int fee) throws SQLException {
    String sql = """
        SELECT ch.gold,v.enhance_level,m.id,m.character_id,m.stack_count
        FROM game_character ch
        JOIN character_inventory v ON v.character_id=ch.id AND v.id=?
        LEFT JOIN character_inventory m ON m.id=?
        WHERE ch.id=?
        """;
    try (var read = connection.prepareStatement(sql)) {
      read.setLong(1, target.item());
      read.setLong(2, material.item());
      read.setLong(3, owner);
      try (var row = read.executeQuery()) {
        if (!row.next() || row.getLong(1) != target.gold() - fee || row.getInt(2) != level
            || !legacyMaterialMatches(row, owner, material)) {
          throw new SQLException("Divergent enhancement receipt");
        }
      }
    }
  }

  private static boolean legacyMaterialMatches(ResultSet row, long owner, EarnedMaterial material)
      throws SQLException {
    if (material.quantity() == 1) {
      return row.getObject(3) == null;
    }
    return row.getLong(3) == material.item() && row.getLong(4) == owner
        && row.getInt(5) == material.quantity() - 1;
  }
}
