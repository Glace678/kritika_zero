// 【模块职责】保存角色装备槽是否隐藏的持久偏好。
// 【上游入口与下游输出】P4FeatureRouter、EquipmentVisibilityUplink 与 RoleListBuilder 使用 p4_hidden_equipment。
// 【线程模型与不变量】选择器按角色持久化，即使槽空或更换装备仍保留。
// 【安全修改指南（供人类与轻量 AI 阅读）】改映射先测空槽、复穿与切角不串状态。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.data.Database;

/**
 * Character preferences survive toggling an empty slot and survive replacing the equipped instance.
 */
public final class WearPreferences {
  private WearPreferences() {}

  static void schema(Connection connection) throws SQLException {
    try (var statement = connection.createStatement()) {
      statement.execute(
          """
                CREATE TABLE IF NOT EXISTS p4_avatar_visibility(
                    character_id INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
                    tab INTEGER NOT NULL CHECK(tab IN(1,2)),
                    slot INTEGER NOT NULL CHECK(slot BETWEEN 0 AND 14),
                    visible INTEGER NOT NULL CHECK(visible IN(0,1)),
                    PRIMARY KEY(character_id,tab,slot))
                """);
      statement.execute(
          """
                CREATE TABLE IF NOT EXISTS p4_mail_delivery(
                    owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
                    source_key TEXT NOT NULL,
                    mail_id INTEGER NOT NULL UNIQUE REFERENCES track2_mail(id) ON DELETE CASCADE,
                    PRIMARY KEY(owner,source_key))
                """);
      statement.execute(
          """
                CREATE TABLE IF NOT EXISTS p4_hidden_equipment(
                    character_id INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
                    selector INTEGER NOT NULL CHECK(selector BETWEEN 0 AND 31),
                    hidden INTEGER NOT NULL CHECK(hidden IN(0,1)),
                    PRIMARY KEY(character_id,selector))
                """);
    }
  }

  public static void setHidden(Database db, long owner, Map<Integer, Boolean> entries) {
    if (owner <= 0 || entries.isEmpty() || entries.size() > 32) {
      throw new IllegalArgumentException("Invalid equipment preferences");
    }
    try (var connection = db.open();
        var txn = new WriteTxn(connection);
        var query =
            connection.prepareStatement(
                """
                INSERT INTO p4_hidden_equipment(character_id,selector,hidden)
                SELECT id,?,? FROM game_character WHERE id=? AND delete_at IS NULL
                ON CONFLICT(character_id,selector) DO UPDATE SET hidden=excluded.hidden
                """)) {
      for (var entry : entries.entrySet()) {
        int selector = entry.getKey();
        if (selector < 0 || selector > 31 || entry.getValue() == null) {
          throw new IllegalArgumentException("Unrecognized equipment preference");
        }
        query.setInt(1, selector);
        query.setBoolean(2, entry.getValue());
        query.setLong(3, owner);
        if (query.executeUpdate() != 1) {
          throw new IllegalArgumentException("No owned character");
        }
      }
      txn.commit();
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot save equipment preferences", failure);
    }
  }

  public static List<Map<String, Object>> hidden(Database db, long character) {
    try (var connection = db.open();
        var statement =
            connection.prepareStatement(
                """
            SELECT selector,hidden FROM p4_hidden_equipment WHERE character_id=? ORDER BY selector
            """)) {
      statement.setLong(1, character);
      var entries = new ArrayList<Map<String, Object>>();
      try (var rows = statement.executeQuery()) {
        while (rows.next()) {
          entries.add(Map.of("Key", rows.getInt(1), "Value", rows.getInt(2)));
        }
      }
      return List.copyOf(entries);
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot read hidden equipment", failure);
    }
  }

  private static String buildAvatarQuery(WardrobeStatusBonuses.InventorySchema schema) {
    if (!schema.exists()) {
      return """
          SELECT tab,slot,visible FROM p4_avatar_visibility WHERE character_id=?
          UNION ALL
          SELECT w.tab,w.slot,w.visible FROM p3_worn w
              WHERE w.character_id=? AND w.tab IN(1,2)
              AND NOT EXISTS(SELECT 1 FROM p4_avatar_visibility p
                  WHERE p.character_id=w.character_id AND p.tab=w.tab AND p.slot=w.slot)
          ORDER BY 1,2
          """;
    }
    String expireCondition =
        WardrobeStatusBonuses.activeExpireCondition(schema.hasExpireTime(), "v");
    return """
        SELECT tab,slot,visible FROM p4_avatar_visibility WHERE character_id=?
        UNION ALL
        SELECT w.tab,w.slot,w.visible FROM p3_worn w
            JOIN character_inventory v
                ON v.id=w.instance AND v.character_id=w.character_id AND v.equipped=1
            WHERE w.character_id=? AND w.tab IN(1,2)
        """
        + expireCondition
        + """
            AND NOT EXISTS(SELECT 1 FROM p4_avatar_visibility p
                WHERE p.character_id=w.character_id AND p.tab=w.tab AND p.slot=w.slot)
        ORDER BY 1,2
        """;
  }

  public static List<Map<String, Object>> avatar(Database db, long character) {
    try (var connection = db.open()) {
      var schema = WardrobeStatusBonuses.inspectInventorySchema(connection);
      try (var statement = connection.prepareStatement(buildAvatarQuery(schema))) {
        statement.setLong(1, character);
        statement.setLong(2, character);
        var byTab = new TreeMap<Integer, List<Map<String, Object>>>();
        try (var rows = statement.executeQuery()) {
          while (rows.next()) {
            byTab
                .computeIfAbsent(rows.getInt(1), ignored -> new ArrayList<>())
                .add(Map.of("Key", rows.getInt(2), "Value", rows.getInt(3)));
          }
        }
        return byTab.entrySet().stream()
            .map(
                inputEntry ->
                    Map.<String, Object>of(
                        "Key", inputEntry.getKey(), "Value", List.copyOf(inputEntry.getValue())))
            .toList();
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot read avatar preferences", failure);
    }
  }
}
