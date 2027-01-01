/* 【职责】一次解析背包结构，让整页宠物在同一个 SQLite 快照中判断物品是否仍在。
 * 【上下游】生命周期服务的实例与投影列表读取；单只查询复用相同的序列号匹配。
 * 【不变量】没有背包关系的历史宠物继续显示；有绑定或物品痕迹的宠物须有本角色的有效物品。
 * 【修改指南】核对旧行号、单字序列、双字序列、到期和已售出；不要跨连接缓存结构。 */
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

record PetRosterInventory(String where, boolean needsIndividualCheck) {
  private static final Set<String> LIVE_COLUMNS =
      Set.of("id", "character_id", "slot_index", "stack_count");
  private static final String INVENTORY_EXISTS = "EXISTS (SELECT 1 FROM character_inventory i WHERE ";

  static PetRosterInventory read(Connection connection) throws SQLException {
    var inventory = new HashSet<String>();
    var links = new HashSet<String>();
    String query = """
        SELECT m.name, col.name FROM main.sqlite_master m, pragma_table_info(m.name, 'main') col
        WHERE m.type='table' AND m.name IN ('character_inventory', 'p19_pet_inventory_link')
        """;
    try (var statement = connection.createStatement(); var rows = statement.executeQuery(query)) {
      while (rows.next()) {
        var columns = "character_inventory".equals(rows.getString(1)) ? inventory : links;
        columns.add(rows.getString(2).toLowerCase(Locale.ROOT));
      }
    }
    if (inventory.isEmpty()) {
      return new PetRosterInventory(" AND p.pet_serial > 0", false);
    }
    // A partial migration can lack a live-row column. Preserve the old conditional read/error:
    // a completely unlinked pet never needed to read that column.
    if (!inventory.containsAll(LIVE_COLUMNS) || (!links.isEmpty() && !links.contains("pet_serial"))) {
      return new PetRosterInventory("", true);
    }
    String same = sameSerial(inventory.contains("item_serial"), inventory.contains("item_serial_hi"),
                             "p.pet_serial");
    String live = INVENTORY_EXISTS + same + " AND i.character_id = p.character_id"
        + " AND i.slot_index >= 0 AND i.stack_count > 0" + expiry(inventory.contains("expire_time")) + ")";
    String untouched = "NOT " + INVENTORY_EXISTS + same + ")";
    if (!links.isEmpty()) {
      untouched += " AND NOT EXISTS (SELECT 1 FROM p19_pet_inventory_link l WHERE l.pet_serial=p.pet_serial)";
    }
    return new PetRosterInventory(" AND p.pet_serial > 0 AND (" + live + " OR (" + untouched + "))", false);
  }

  boolean visible(Connection connection, long characterId, long serial) throws SQLException {
    return !needsIndividualCheck
        || PetAndServantLifecycleService.isPetInventoryAliveInTx(connection, characterId, serial);
  }

  static String parameterMatch(boolean serial, boolean high) {
    return sameSerial(serial, high, "?");
  }

  private static String sameSerial(boolean serial, boolean high, String key) {
    if (!serial) {
      return "i.id = " + key;
    }
    if (!high) {
      return "((COALESCE(i.item_serial, 0) = 0 AND i.id = " + key + ") OR i.item_serial = " + key + ")";
    }
    return "((COALESCE(i.item_serial_hi, 0) = 0 AND COALESCE(i.item_serial, 0) = 0 AND i.id = " + key + ")"
        + " OR (COALESCE(i.item_serial_hi, 0) = 0 AND i.item_serial = " + key + ")"
        + " OR ((COALESCE(i.item_serial_hi, 0) << 32) | (i.item_serial & 4294967295)) = " + key + ")";
  }

  static String expiry(boolean hasExpiry) {
    return hasExpiry ? " AND (COALESCE(expire_time, '') = '' OR julianday(expire_time) > julianday('now'))" : "";
  }
}
