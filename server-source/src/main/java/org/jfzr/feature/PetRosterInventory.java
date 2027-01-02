/* 【职责】一次解析背包结构，让整页宠物在同一个 SQLite 快照中判断物品是否仍在。
 * 【上下游】生命周期服务的实例与投影列表读取；单只查询复用相同的序列号匹配。
 * 【不变量】没有背包关系的历史宠物继续显示；有绑定或物品痕迹的宠物须有本角色的有效物品。
 * 【修改指南】核对旧行号、单字序列、双字序列、到期和已售出；不要跨连接缓存结构。 */
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.economy.TradeModels;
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

  static boolean itemStillPresent(Connection connection, long owner, long serial) throws SQLException {
    if (!TradeModels.tableExists(connection, "character_inventory")) {
      return true;
    }
    boolean linked = hasRecordedLink(connection, serial);
    var item = ItemLayout.read(connection);
    if (!linked && !item.hasRow(connection, serial)) {
      return true;
    }
    return item.hasLiveRow(connection, owner, serial);
  }

  static boolean hasLiveItem(Connection connection, long owner, long serial) throws SQLException {
    return TradeModels.tableExists(connection, "character_inventory")
        && ItemLayout.read(connection).hasLiveRow(connection, owner, serial);
  }

  private static boolean hasRecordedLink(Connection connection, long serial) throws SQLException {
    if (!TradeModels.tableExists(connection, "p19_pet_inventory_link")) {
      return false;
    }
    try (var query = connection.prepareStatement(
        "SELECT 1 FROM p19_pet_inventory_link WHERE pet_serial = ? LIMIT 1")) {
      query.setLong(1, serial);
      try (var row = query.executeQuery()) {
        return row.next();
      }
    }
  }

  // Bind the same SQLite parameter at every occurrence, including the optional high word.
  private record ItemLayout(String serialPredicate, String stillCurrent) {
    static ItemLayout read(Connection connection) throws SQLException {
      boolean low = false, high = false, hasExpiry = false;
      try (var query = connection.createStatement();
           var columns = query.executeQuery("PRAGMA table_info(character_inventory)")) {
        while (columns.next()) {
          switch (columns.getString("name")) {
            case "item_serial" -> low = true;
            case "item_serial_hi" -> high = true;
            case "expire_time" -> hasExpiry = true;
          }
        }
      }
      return new ItemLayout(sameSerial(low, high, "?1"), expiry(hasExpiry));
    }

    boolean hasRow(Connection connection, long serial) throws SQLException {
      String sql = "SELECT 1 FROM character_inventory i WHERE " + serialPredicate + " LIMIT 1";
      try (var query = connection.prepareStatement(sql)) {
        query.setLong(1, serial);
        try (var row = query.executeQuery()) {
          return row.next();
        }
      }
    }

    boolean hasLiveRow(Connection connection, long owner, long serial) throws SQLException {
      String sql = "SELECT 1 FROM character_inventory i WHERE character_id = ?2 AND "
          + serialPredicate + " AND slot_index >= 0 AND stack_count > 0" + stillCurrent + " LIMIT 1";
      try (var query = connection.prepareStatement(sql)) {
        query.setLong(1, serial);
        query.setLong(2, owner);
        try (var row = query.executeQuery()) {
          return row.next();
        }
      }
    }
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

  static String expiry(Connection connection) throws SQLException {
    return expiry(TradeModels.columnExists(connection, "character_inventory", "expire_time"));
  }

  static boolean ownsServant(
      Connection connection, long characterId, String servantId, long servantSerial)
      throws SQLException {
    if (matchesOwnedPetInstance(connection, characterId, servantId, servantSerial)) {
      return true;
    }
    if (PetInstanceRows.hasSerial(connection, servantSerial)
        || characterHasPetInstance(connection, characterId, servantId)) {
      return false;
    }
    long accountId = lookupAccountId(connection, characterId);
    if (accountId <= 0L) {
      return false;
    }
    if (hasAccountCollectionEntry(connection, accountId, servantId)) {
      return matchesInventorySerialOrCollectionOnly(
          connection, characterId, servantId, servantSerial);
    }
    return hasPermanentVehicleEntry(connection, accountId, servantId);
  }

  private static boolean matchesOwnedPetInstance(
      Connection connection, long characterId, String servantId, long servantSerial)
      throws SQLException {
    String petSql =
        """
        SELECT 1
          FROM p19_pet_instance
         WHERE pet_serial = ? AND character_id = ? AND pet_id = ?
         LIMIT 1
        """;
    boolean matched;
    try (var ps = connection.prepareStatement(petSql)) {
      ps.setLong(1, servantSerial);
      ps.setLong(2, characterId);
      ps.setString(3, servantId);
      try (var rs = ps.executeQuery()) {
        matched = rs.next();
      }
    }
    return matched && PetAndServantLifecycleService.isPetInventoryAliveInTx(connection, characterId, servantSerial);
  }

  private static boolean characterHasPetInstance(
      Connection connection, long characterId, String petId) throws SQLException {
    String sql =
        """
        SELECT 1
          FROM p19_pet_instance
         WHERE character_id = ? AND pet_id = ?
         LIMIT 1
        """;
    return hasOwnedName(connection, sql, characterId, petId);
  }

  private static boolean hasAccountCollectionEntry(
      Connection connection, long accountId, String servantId) throws SQLException {
    if (!TradeModels.tableExists(connection, "p4_account_collection")) {
      return false;
    }
    String collectionSql =
        """
        SELECT 1
          FROM p4_account_collection
         WHERE account_id = ? AND collection_id = ? AND category IN ('SERVANT', 'PET', 'VEHICLE')
         LIMIT 1
        """;
    return hasOwnedName(connection, collectionSql, accountId, servantId);
  }

  private static boolean matchesInventorySerialOrCollectionOnly(
      Connection connection, long characterId, String servantId, long servantSerial)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "character_inventory")) {
      return true;
    }
    boolean hasSerialHi = TradeModels.columnExists(connection, "character_inventory", "item_serial_hi");
    String existsPredicate =
        hasSerialHi
            ? "(item_serial > 0 OR COALESCE(item_serial_hi, 0) > 0)"
            : "item_serial > 0";
    String existsSql =
        "SELECT 1 FROM character_inventory"
            + " WHERE character_id = ? AND item_id = ? AND "
            + existsPredicate
            + " LIMIT 1";
    if (!hasOwnedName(connection, existsSql, characterId, servantId)) {
      return true;
    }
    String serialClause =
        hasSerialHi
            ? "((COALESCE(item_serial_hi, 0) = 0 AND item_serial = ?)"
                + " OR ((COALESCE(item_serial_hi, 0) << 32) | (item_serial & 4294967295)) = ?)"
            : "item_serial = ?";
    String matchSql =
        "SELECT 1 FROM character_inventory"
            + " WHERE character_id = ? AND item_id = ? AND "
            + serialClause
            + " AND slot_index >= 0 AND stack_count > 0"
            + expiry(connection)
            + " LIMIT 1";
    try (var ps = connection.prepareStatement(matchSql)) {
      ps.setLong(1, characterId);
      ps.setString(2, servantId);
      ps.setLong(3, servantSerial);
      if (hasSerialHi) {
        ps.setLong(4, servantSerial);
      }
      try (var rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasPermanentVehicleEntry(
      Connection connection, long accountId, String servantId) throws SQLException {
    if (!TradeModels.tableExists(connection, "p14_permanent_vehicle")) {
      return false;
    }
    String vehicleSql =
        """
        SELECT 1
          FROM p14_permanent_vehicle
         WHERE account_id = ? AND vehicle_id = ?
         LIMIT 1
        """;
    return hasOwnedName(connection, vehicleSql, accountId, servantId);
  }

  private static long lookupAccountId(Connection connection, long characterId) throws SQLException {
    if (!TradeModels.tableExists(connection, "game_character")) {
      return -1L;
    }
    String sql = "SELECT account_id FROM game_character WHERE id = ? AND delete_at IS NULL";
    try (var ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (var rs = ps.executeQuery()) {
        if (!rs.next()) {
          return -1L;
        }
        return rs.getLong(1);
      }
    }
  }

  private static boolean hasOwnedName(Connection connection, String sql, long owner, String name)
      throws SQLException {
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, owner);
      query.setString(2, name);
      try (var row = query.executeQuery()) {
        return row.next();
      }
    }
  }
}
