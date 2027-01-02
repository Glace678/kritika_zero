/* 【职责】把远征表当前支持的“序列号 / 角色+宠物名”和 ACTIVE 口径集中在一处。
 * 【上下游】宠物详情与整页名单读取同一 SQLite 快照；调用者提供角色和已持有的宠物。
 * 【不变量】整页和单查必须同义；老表没有状态时不凭空推断它已结束。
 * 【修改指南】改匹配规则时核对序列为零的图鉴宠物、正常收队后的名单与点查。 */
package org.jfzr.feature;

import static org.jfzr.economy.TradeModels.tableExists;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

record PetExpeditionBindings(String withoutName, String withName, String activeClause) {
  private static final PetExpeditionBindings NONE = new PetExpeditionBindings("0", "0", "");
  private static final String SERIAL = "b.pet_serial > 0 AND b.pet_serial = p.pet_serial";

  static PetExpeditionBindings read(Connection connection) throws SQLException {
    Set<String> fields = new HashSet<>();
    try (var statement = connection.createStatement();
         var rows = statement.executeQuery(
             "SELECT col.name FROM main.sqlite_master m, pragma_table_info(m.name, 'main') col"
                 + " WHERE m.type='table' AND m.name='p9_explore_pet_binding'")) {
      while (rows.next()) {
        fields.add(rows.getString("name").toLowerCase(Locale.ROOT));
      }
    }
    if (fields.isEmpty()) {
      return NONE;
    }
    String active = fields.contains("state") ? " AND UPPER(COALESCE(b.state, '')) = 'ACTIVE'" : "";
    String plain = SERIAL;
    if (fields.contains("character_id")) {
      plain += " AND b.character_id = p.character_id";
    }
    String owner = nameOwner(fields);
    String named = plain;
    if (owner != null && fields.contains("pet_id")) {
      String fallback = "b." + owner + " = p.character_id AND b.pet_id = p.pet_id";
      if (!owner.equals("owner")) {
        fallback = "b.pet_serial = 0 AND " + fallback;
      }
      named = SERIAL + " OR (" + fallback + ")";
    }
    return new PetExpeditionBindings(exists(plain, active), exists(named, active), active);
  }

  static boolean bySerial(Connection connection, long serial) throws SQLException {
    PetExpeditionBindings bindings = read(connection);
    if (bindings == NONE) {
      return false;
    }
    if (tableExists(connection, "p19_pet_instance")) {
      try (var stmt = connection.prepareStatement(
          "SELECT character_id, pet_id FROM p19_pet_instance WHERE pet_serial=?")) {
        stmt.setLong(1, serial);
        try (var row = stmt.executeQuery()) {
          if (row.next()) {
            return bindings.contains(connection, row.getLong(1), row.getString(2), serial);
          }
        }
      }
    }
    // Expired or removed pets can still have history. Only active rows reserve a serial.
    String sql = "SELECT 1 FROM p9_explore_pet_binding b WHERE b.pet_serial=?" + bindings.activeClause
        + " LIMIT 1";
    try (var stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, serial);
      try (var row = stmt.executeQuery()) {
        return row.next();
      }
    }
  }

  private static String nameOwner(Set<String> fields) {
    for (String key : new String[] {"owner_character_id", "owner", "character_id"}) {
      if (fields.contains(key)) {
        return key;
      }
    }
    return null;
  }

  private static String exists(String match, String active) {
    return "EXISTS (SELECT 1 FROM p9_explore_pet_binding b WHERE (" + match + ")" + active + ")";
  }

  boolean contains(Connection connection, long characterId, String name, long serial)
      throws SQLException {
    if (this == NONE) {
      return false;
    }
    String predicate = usable(name) ? withName : withoutName;
    String sql = "SELECT " + predicate + " FROM (SELECT ? AS character_id, ? AS pet_id, ? AS pet_serial) p";
    try (var statement = connection.prepareStatement(sql)) {
      statement.setLong(1, characterId);
      statement.setString(2, name);
      statement.setLong(3, serial);
      try (var row = statement.executeQuery()) {
        return row.next() && row.getInt(1) != 0;
      }
    }
  }

  // 1 also matches without a usable Java name. 2 needs the same nonblank name as a point lookup.
  String rosterColumn() {
    if (withoutName.equals(withName)) {
      return withoutName;
    }
    return "CASE WHEN " + withoutName + " THEN 1 WHEN " + withName + " THEN 2 ELSE 0 END";
  }

  static boolean rosterMatch(int code, String name) {
    return code == 1 || code == 2 && usable(name);
  }

  private static boolean usable(String name) {
    return name != null && !name.isBlank();
  }
}
