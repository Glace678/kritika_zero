// 【模块职责】生成外观自定义、衣橱标识和配置值。
// 【上游入口与下游输出】角色列表和外观帧从此处取得现有值。
// 【线程模型与不变量】只读本次角色及原有配置，保持缺省值和顺序。
// 【安全修改指南（供人类与轻量 AI 阅读）】用常规职业和非 ASCII 名称比对输出。
// Customization, wardrobe identity and configuration field values.
package org.jfzr.protocol;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.TransactionRollback;
import org.jfzr.game.GameContext;

final class RoleAppearanceValues {
  private final GameContext ctx;

  RoleAppearanceValues(GameContext ctx) {
    this.ctx = ctx;
  }

  Map<String, Object> customizing(
      Connection connection, CharacterDao.Character inputCharacter, int customizingIndex)
      throws SQLException {
    try (PreparedStatement findCharacterProtocolCustomizingState =
        connection.prepareStatement(
            "SELECT skin_index FROM character_protocol_customizing_state WHERE character_id=?")) {
      findCharacterProtocolCustomizingState.setLong(1, inputCharacter.id());

      try (ResultSet rows = findCharacterProtocolCustomizingState.executeQuery()) {
        if (rows.next()) {
          customizingIndex = rows.getInt(1);
        }
      }
    }

    var entries = new ArrayList<Map<String, Object>>();

    try (PreparedStatement findCharacterProtocolCustomizing =
        connection.prepareStatement(
            "SELECT part_type,mesh_index,color1_index,color2_index FROM"
                + " character_protocol_customizing WHERE character_id=? ORDER BY CASE part_type"
                + " WHEN 'HEAD' THEN 0 WHEN 'UPPER' THEN 1 WHEN 'LOWER' THEN 2 WHEN 'HAND' THEN 3"
                + " WHEN 'FOOT' THEN 4 WHEN 'FACE' THEN 5 WHEN 'EYE' THEN 6 END")) {
      findCharacterProtocolCustomizing.setLong(1, inputCharacter.id());

      try (ResultSet currentRows = findCharacterProtocolCustomizing.executeQuery()) {
        while (currentRows.next()) {
          entries.add(
              m(
                  "Value",
                  m(
                      "PartType",
                      currentRows.getString(1),
                      "SelectedMeshInfoIndex",
                      (long) ((byte) currentRows.getInt(2)),
                      "SelectedPart1ColorIndex",
                      (long) ((byte) currentRows.getInt(3)),
                      "SelectedPart2ColorIndex",
                      (long) ((byte) currentRows.getInt(4)))));
        }
      }
    }

    return m("CustomizingPartDatas", entries, "SelectedSkinColorIndex", (long) customizingIndex);
  }

  void saveCustomizing(long characterId, List<Map<String, Object>> entries) {
    saveAppearance(characterId, entries, null);
  }

  void saveCustomizing(long characterId, PlayerManagement.Customizing customizing) {
    saveAppearance(characterId, customizing.parts(), customizing.skinIndex());
  }

  // Both cosmetic parts and skin are one user-visible appearance change.
  private void saveAppearance(long characterId, List<Map<String, Object>> entries,
      Integer skinIndex) {
    try (Connection connection = ctx.database().open()) {
      connection.setAutoCommit(false);
      try {
        saveParts(connection, characterId, entries);
        if (skinIndex != null) {
          saveSkin(connection, characterId, skinIndex);
        }
        connection.commit();
      } catch (SQLException | RuntimeException failure) {
        TransactionRollback.connection(connection, failure);
        throw failure;
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Save role customizing transaction failed", failure);
    }
  }

  private static final String PART_SOURCE = "verified create request customizing indices";
  private static final String SKIN_SOURCE = "verified create request";

  private static void saveParts(Connection connection, long characterId,
      List<Map<String, Object>> entries) throws SQLException {
    try (var write = connection.prepareStatement("""
            INSERT INTO character_protocol_customizing VALUES(?,?,?,?,?,?)
            ON CONFLICT(character_id,part_type) DO UPDATE SET
              mesh_index=excluded.mesh_index,color1_index=excluded.color1_index,
              color2_index=excluded.color2_index,source=excluded.source
            """);
        var read = connection.prepareStatement("""
            SELECT 1 FROM character_protocol_customizing
            WHERE character_id=? AND part_type=? AND mesh_index=? AND color1_index=?
              AND color2_index=? AND source=? COLLATE BINARY
            """)) {
      write.setLong(1, characterId);
      read.setLong(1, characterId);
      for (var part : entries) {
        String partType = (String) part.get("PartType");
        int mesh = ((Number) part.get("SelectedMeshInfoIndex")).intValue();
        int color1 = ((Number) part.get("SelectedPart1ColorIndex")).intValue();
        int color2 = ((Number) part.get("SelectedPart2ColorIndex")).intValue();
        write.setString(2, partType);
        write.setInt(3, mesh);
        write.setInt(4, color1);
        write.setInt(5, color2);
        write.setString(6, PART_SOURCE);
        if (write.executeUpdate() != 1) {
          throw new SQLException("Appearance part was not written: " + partType);
        }
        read.setString(2, partType);
        read.setInt(3, mesh);
        read.setInt(4, color1);
        read.setInt(5, color2);
        read.setString(6, PART_SOURCE);
        verifyWritten(read, "Appearance part was not persisted: " + partType);
      }
    }
  }

  private static void saveSkin(Connection connection, long characterId, int skinIndex)
      throws SQLException {
    try (var write = connection.prepareStatement("""
            INSERT INTO character_protocol_customizing_state VALUES(?,?,?)
            ON CONFLICT(character_id) DO UPDATE SET
              skin_index=excluded.skin_index,source=excluded.source
            """);
        var read = connection.prepareStatement("""
            SELECT 1 FROM character_protocol_customizing_state
            WHERE character_id=? AND skin_index=? AND source=? COLLATE BINARY
            """)) {
      write.setLong(1, characterId);
      write.setInt(2, skinIndex);
      write.setString(3, SKIN_SOURCE);
      if (write.executeUpdate() != 1) {
        throw new SQLException("Appearance skin was not written");
      }
      read.setLong(1, characterId);
      read.setInt(2, skinIndex);
      read.setString(3, SKIN_SOURCE);
      verifyWritten(read, "Appearance skin was not persisted");
    }
  }

  private static void verifyWritten(PreparedStatement read, String failure) throws SQLException {
    try (var row = read.executeQuery()) {
      if (!row.next()) {
        throw new SQLException(failure);
      }
    }
  }

  static long ensureIdentity(Connection connection, long ensureIdentityId)
      throws SQLException {
    try (PreparedStatement insertCharacterProtocolIdentity =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO character_protocol_identity(character_id,player_serial,source)"
                + " VALUES(?,?,'persistent character primary key, distinct from scene actor')")) {
      insertCharacterProtocolIdentity.setLong(1, ensureIdentityId);
      insertCharacterProtocolIdentity.setLong(2, ensureIdentityId);
      insertCharacterProtocolIdentity.executeUpdate();
    }

    long identifier;
    try (PreparedStatement findCharacterProtocolIdentity =
        connection.prepareStatement(
            "SELECT player_serial FROM character_protocol_identity WHERE character_id=?")) {
      findCharacterProtocolIdentity.setLong(1, ensureIdentityId);

      try (ResultSet rows = findCharacterProtocolIdentity.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing player identity");
        }

        identifier = rows.getLong(1);
      }
    }

    return identifier;
  }

  static Map<String, Object> metadata(Connection connection, long metadataId)
      throws SQLException {
    Map<String, Object> orderedLookup;
    try (PreparedStatement findGameCharacter =
        connection.prepareStatement(
            "SELECT"
                + " gender,created_at,updated_at,delete_at,revive_stone,revive_stone_daily,"
                + "revive_stone_pccafe,daily_time"
                + " FROM game_character WHERE id=?")) {
      findGameCharacter.setLong(1, metadataId);

      try (ResultSet rows = findGameCharacter.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown character");
        }

        var currentOrderedLookup = new LinkedHashMap<String, Object>();

        for (String text : List.of("created_at", "updated_at", "delete_at", "daily_time")) {
          currentOrderedLookup.put(text, rows.getString(text));
        }

        for (String currentText :
            List.of("gender", "revive_stone", "revive_stone_daily", "revive_stone_pccafe")) {
          currentOrderedLookup.put(currentText, Long.valueOf(rows.getLong(currentText)));
        }

        orderedLookup = currentOrderedLookup;
      }
    }

    return orderedLookup;
  }

  static Map<String, Object> configured(
      Connection connection, long configuredId, String configuredKey, Map<String, Object> lookup)
      throws SQLException {
    for (String text :
        List.of(
            "SELECT field_path,value_type,value FROM role_protocol_default WHERE scope=? ORDER BY"
                + " field_path",
            "SELECT field_path,value_type,value FROM character_protocol_value WHERE scope=? AND"
                + " character_id=? ORDER BY field_path")) {
      applyRoleConfiguration(connection, configuredId, configuredKey, lookup, text);
    }

    return lookup;
  }

  private static void applyRoleConfiguration(
      Connection connection,
      long configuredId,
      String configuredKey,
      Map<String, Object> lookup,
      String text)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(text)) {
      statement.setString(1, configuredKey);
      if (text.contains("character_id")) {
        statement.setLong(2, configuredId);
      }

      try (ResultSet rows = statement.executeQuery()) {
        applyConfiguredRows(rows, lookup);
      }
    }
  }

  private static void applyConfiguredRows(ResultSet rows, Map<String, Object> lookup)
      throws SQLException {
    while (rows.next()) {
      String field = rows.getString(1);
      String type = rows.getString(2);
      Object value = switch (type) {
        case "string" -> rows.getString(3);
        case "float" -> Float.parseFloat(rows.getString(3));
        case "integer" -> Long.parseLong(rows.getString(3));
        default -> throw new IllegalStateException("Unknown role scalar type");
      };
      set(lookup, field, value);
    }
  }

  private static void set(Map<String, Object> lookup, String setKey, Object inputValue) {
    String[] split = setKey.split("\\.");

    for (int currentIndex = 0; currentIndex < split.length - 1; currentIndex++) {
      if (!(lookup.get(split[currentIndex]) instanceof Map<?, ?> child)) {
        throw new IllegalArgumentException("Unknown role scalar path " + setKey);
      }
      @SuppressWarnings("unchecked")
      var next = (Map<String, Object>) child;
      lookup = next;
    }

    if (!lookup.containsKey(split[split.length - 1])) {
      throw new IllegalArgumentException("Unknown role scalar " + setKey);
    } else {
      lookup.put(split[split.length - 1], inputValue);
    }
  }

  static Map<String, Object> identity(
      RoleBusinessFrames.Snapshot inputSnapshot, Object... arguments) {
    Map<String, Object> lookup = m("AccountId", inputSnapshot.account(),
        "PlayerId", inputSnapshot.character().name());
    lookup.putAll(m(arguments));
    return lookup;
  }

  static Map<String, Object> withIdentity(
      RoleBusinessFrames.Snapshot inputSnapshot, Map<String, Object> lookup) {
    Map<String, Object> currentLookup = identity(inputSnapshot);
    currentLookup.putAll(lookup);
    return currentLookup;
  }

  static Map<String, Object> vec(float amount, float inputAmount, float localAmount) {
    return m("X", amount, "Y", inputAmount, "Z", localAmount);
  }

  static Map<String, Object> m(Object... arguments) {
    return RoleProtocolDefaults.map(arguments);
  }

  static long maximum(RoleBusinessFrames.Snapshot inputSnapshot, String maximumKey) {
    Double doubleValue = inputSnapshot.statuses().get(maximumKey);
    if (doubleValue != null && Double.isFinite(doubleValue) && !(doubleValue < 0.0)) {
      return doubleValue.longValue();
    } else {
      throw new IllegalStateException("Missing final actor " + maximumKey);
    }
  }

  static String gender(int genderIndex) {
    return switch (genderIndex) {
      case 1 -> "MALE";
      case 2 -> "FEMALE";
      default -> "UNKNOWN";
    };
  }

  static long date(Object inputValue) {
    return inputValue != null && !inputValue.toString().isBlank()
        ? RoleProtocolDefaults.micros(LocalDateTime.parse(inputValue.toString().replace(' ', 'T')))
        : 0L;
  }
}
