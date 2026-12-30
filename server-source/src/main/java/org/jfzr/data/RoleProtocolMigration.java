/* 【模块职责】建立原生角色协议字段类型、默认值和身份映射。
 * 【上游入口与下游输出】GameContext 与 GameplayMigration 调 apply，读取 DefaultStatusData 和 UpdateStatus.lua。
 * 【线程模型与不变量】同一连接持有迁移事务；基础身份和默认规则不由未核实的客户端自报决定。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用合成身份行和更新脚本测重入、默认字段以及已存身份保留。
 */

package org.jfzr.data;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.protocol.RoleProtocolDefaults;

public final class RoleProtocolMigration {
  private RoleProtocolMigration() {}

  public static void apply(Database database) {
    apply(database, database.file().getParent().resolve("../../Resource").normalize().toString());
  }

  public static void apply(Database database, String resourceRoot) {
    try (Connection connection = database.open();
        Statement statement = connection.createStatement(); ) {
      connection.setAutoCommit(false);
      createRoleProtocolTables(statement);
      seedSceneRules(connection);

      statement.execute(
          "INSERT OR IGNORE INTO role_protocol_status_type SELECT Key,StatusType,'DefaultStatusData"
              + " SDB' FROM DefaultStatusData WHERE Key IS NOT NULL AND StatusType IS NOT NULL");
      statement.execute(
          "INSERT OR IGNORE INTO character_protocol_identity(character_id,player_serial,source)"
              + " SELECT id,id,'game_character primary identity; independent of Actor.Serial' FROM"
              + " game_character WHERE id>0");

      for (String statusName : List.of("head", "upper", "lower", "hand", "foot", "face", "eye")) {
        statement.execute(
            "INSERT OR IGNORE INTO character_protocol_customizing SELECT id,'"
                + statusName.toUpperCase(java.util.Locale.ROOT)
                + "',((COALESCE(color_"
                + statusName
                + ",0)>>16)&255),((COALESCE(color_"
                + statusName
                + ",0)>>8)&255),(COALESCE(color_"
                + statusName
                + ",0)&255),'legacy business-column wire projection; not a resource hash' FROM"
                + " game_character");
      }

      statement.execute(
          "INSERT OR IGNORE INTO role_protocol_equipment_group SELECT"
              + " 0,COALESCE(MAX(slot_index)+1,0),'equipment_slot_map BASIC bounds' FROM"
              + " equipment_slot_map WHERE tab_index=0");

      seedEquipmentTabBounds(connection);

      try (PreparedStatement seedPs =
          connection.prepareStatement(
              "INSERT OR IGNORE INTO role_protocol_default VALUES(?,?,?,?,?)")) {
        seedBatch(seedPs, "Dynamic", "", RoleProtocolDefaults.dynamic());
        seedBatch(seedPs, "Etc", "", RoleProtocolDefaults.etc());
        seedPs.executeBatch();
      }
      importStatusScript(
          connection, Path.of(resourceRoot).resolve("Common/Script/Formula/UpdateStatus.lua"));
      connection.commit();
    } catch (Exception failure) {
      throw new IllegalStateException("Role protocol migration failed", failure);
    }
  }

  private static void importStatusScript(Connection connection, Path sourcePath) throws Exception {
    String stampKey = "role-protocol-update-status-v2";
    String stampVal =
        sourcePath.toAbsolutePath().normalize()
            + ":"
            + Files.getLastModifiedTime(sourcePath).toMillis()
            + ":"
            + Files.size(sourcePath);
    boolean hasStateTable = false;
    try (Statement statement = connection.createStatement();
        var rs =
            statement.executeQuery(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND"
                    + " name='gameplay_import_state'")) {
      hasStateTable = rs.next();
    }
    if (hasStateTable && matchingImportedStatus(connection, stampKey, stampVal)) {
      return;
    }
    String scriptSource = new String(Files.readAllBytes(sourcePath), StandardCharsets.ISO_8859_1);
    Matcher matcher =
        Pattern.compile("local\\s+(PlayerStatusList|hasFloatStatusList)\\s*=\\s*\\{([^}]+)}")
            .matcher(scriptSource);
    var statusKeys = new LinkedHashSet<String>();
    var floatKeys = new HashSet<String>();

    while (matcher.find()) {
      Matcher quotedKey = Pattern.compile("\"([^\"]+)\"").matcher(matcher.group(2));

      while (quotedKey.find()) {
        (matcher.group(1).equals("PlayerStatusList") ? statusKeys : floatKeys)
            .add(quotedKey.group(1));
      }
    }

    writeStatusDefinitions(connection, statusKeys, floatKeys, scriptSource);
    if (hasStateTable) {
      try (PreparedStatement ps =
          connection.prepareStatement(
              "INSERT INTO gameplay_import_state(source,stamp) VALUES(?,?) ON CONFLICT(source) DO"
                  + " UPDATE SET stamp=excluded.stamp")) {
        ps.setString(1, stampKey);
        ps.setString(2, stampVal);
        if (ps.executeUpdate() != 1) {
          throw new SQLException("Status script import did not persist its marker");
        }
      }
    }
  }

  private static void seedBatch(
      PreparedStatement statement, String scope, String group, Map<?, ?> values)
      throws SQLException {
    for (var entry : values.entrySet()) {
      String key = (String) entry.getKey();
      String path = group.isEmpty() ? key : group + "." + key;
      Object value = entry.getValue();
      if (value instanceof Map<?, ?> child) {
        seedBatch(statement, scope, path, child);
        continue;
      }
      if (value instanceof List<?>) {
        continue;
      }
      statement.setString(1, scope);
      statement.setString(2, path);
      statement.setString(3, defaultWireType(value));
      statement.setString(4, value.toString());
      statement.setString(
          5, "008DEF50 native ctor and nested ctors; empty absent-system business state, ISSUE-056");
      statement.addBatch();
    }
  }

  private static String defaultWireType(Object value) {
    if (value instanceof String) {
      return "string";
    }
    if (value instanceof Float || value instanceof Double) {
      return "float";
    }
    return "integer";
  }

  private static void createRoleProtocolTables(Statement statement) throws Exception {
    statement.execute(
        "CREATE TABLE IF NOT EXISTS character_protocol_identity(character_id INTEGER PRIMARY"
            + " KEY,player_serial INTEGER NOT NULL UNIQUE CHECK(player_serial>0),source TEXT NOT"
            + " NULL,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS character_protocol_customizing(character_id INTEGER NOT"
            + " NULL,part_type TEXT NOT NULL,mesh_index INTEGER NOT NULL,color1_index INTEGER NOT"
            + " NULL,color2_index INTEGER NOT NULL,source TEXT NOT NULL,PRIMARY"
            + " KEY(character_id,part_type))");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS character_protocol_customizing_state(character_id INTEGER"
            + " PRIMARY KEY,skin_index INTEGER NOT NULL,source TEXT NOT NULL)");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS character_protocol_skill(oid INTEGER PRIMARY KEY"
            + " AUTOINCREMENT,character_id INTEGER NOT NULL,skill_id TEXT NOT NULL,bonus_point"
            + " INTEGER NOT NULL DEFAULT 0,bonus_cooldown REAL NOT NULL DEFAULT"
            + " 0,catalapis_consume_count INTEGER NOT NULL DEFAULT 0,overclock_point INTEGER NOT"
            + " NULL DEFAULT 0,UNIQUE(character_id,skill_id))");
    statement.execute(
        "INSERT OR IGNORE INTO"
            + " character_protocol_skill(character_id,skill_id,catalapis_consume_count) SELECT"
            + " cs.character_id,cs.skill_id,CASE WHEN"
            + " lower(COALESCE(s.IsCatalapisSkill,'false'))='true' THEN 1 ELSE 0 END FROM"
            + " character_skill cs JOIN Skill s ON s.row_id=(SELECT MIN(x.row_id) FROM Skill x"
            + " WHERE x.Id=cs.skill_id) WHERE cs.level>0");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS role_protocol_default(scope TEXT NOT NULL,field_path TEXT NOT"
            + " NULL,value_type TEXT NOT NULL,value TEXT NOT NULL,source TEXT NOT NULL,PRIMARY"
            + " KEY(scope,field_path))");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS character_protocol_value(character_id INTEGER NOT NULL,scope"
            + " TEXT NOT NULL,field_path TEXT NOT NULL,value_type TEXT NOT NULL,value TEXT NOT"
            + " NULL,source TEXT NOT NULL,PRIMARY KEY(character_id,scope,field_path))");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS role_protocol_equipment_group(tab_index INTEGER PRIMARY KEY"
            + " CHECK(tab_index>=0),slot_count INTEGER NOT NULL CHECK(slot_count>=0),source TEXT"
            + " NOT NULL)");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS role_protocol_status_type(status_key TEXT PRIMARY"
            + " KEY,status_type TEXT NOT NULL,source TEXT NOT NULL)");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS role_protocol_actor_status_default(status_key TEXT PRIMARY"
            + " KEY,status_type TEXT NOT NULL,value TEXT NOT NULL,source TEXT NOT NULL)");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS role_protocol_scene_rule(key TEXT PRIMARY KEY,value TEXT NOT"
            + " NULL,source TEXT NOT NULL)");
  }

  private static void seedSceneRules(Connection connection) throws Exception {
    try (PreparedStatement insertRoleProtocolSceneRule =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO role_protocol_scene_rule VALUES(?,?,?)")) {
      for (String[] parts :
          new String[][] {
            {"object_type", "0", "Native Player object type PLAYER"},
            {
              "collision_group",
              "12906",
              "Player ctor0057CC10 -> DAT02BEBD5C u32 0x326A; role-property/literals.txt"
            },
            {"team", "PLAYER", "Player/Stage team literal and Formula/GetCriticalDamageRate.lua"},
            {"scale_x", "1", "Native identity scale default"},
            {"scale_y", "1", "Native identity scale default"},
            {"scale_z", "1", "Native identity scale default"},
            {"direction_x", "0", "Explicit absent gate direction policy"},
            {"direction_y", "0", "Explicit absent gate direction policy"},
            {"direction_z", "1", "Explicit absent gate direction policy"}
          }) {
        for (int index = 0; index < 3; index++) {
          insertRoleProtocolSceneRule.setString(index + 1, parts[index]);
        }
        insertRoleProtocolSceneRule.addBatch();
      }
      insertRoleProtocolSceneRule.executeBatch();
    }
  }

  private static void seedEquipmentTabBounds(Connection connection) throws Exception {
    try (PreparedStatement insertRoleProtocolEquipmentGroup =
            connection.prepareStatement(
                "INSERT OR IGNORE INTO role_protocol_equipment_group VALUES(?,?,'native006640B0"
                    + " equipment tab capacity')");
        PreparedStatement updateRoleProtocolEquipmentGroup =
            connection.prepareStatement(
                "UPDATE role_protocol_equipment_group SET slot_count=?,source='native006640B0"
                    + " equipment tab capacity' WHERE tab_index=? AND slot_count<? AND source IN"
                    + " ('empty business equipment group; no persisted equipped"
                    + " entries','equipment_slot_map BASIC bounds')"); ) {
      for (int currentIndex = 0;
          currentIndex < RoleProtocolDefaults.equipmentGroupSlots().size();
          currentIndex++) {
        int slotCount = RoleProtocolDefaults.equipmentGroupSlots().get(currentIndex);
        insertRoleProtocolEquipmentGroup.setInt(1, currentIndex);
        insertRoleProtocolEquipmentGroup.setInt(2, slotCount);
        insertRoleProtocolEquipmentGroup.addBatch();
        updateRoleProtocolEquipmentGroup.setInt(1, slotCount);
        updateRoleProtocolEquipmentGroup.setInt(2, currentIndex);
        updateRoleProtocolEquipmentGroup.setInt(3, slotCount);
        updateRoleProtocolEquipmentGroup.addBatch();
      }
      insertRoleProtocolEquipmentGroup.executeBatch();
      updateRoleProtocolEquipmentGroup.executeBatch();
    }
  }

  private record StatusDefinition(String type, String value, String source) {}

  private static void writeStatusDefinitions(Connection connection, Set<String> statusKeys,
      Set<String> floatKeys, String scriptSource) throws Exception {
    var types = new LinkedHashMap<String, StatusDefinition>();
    var defaults = new LinkedHashMap<String, StatusDefinition>();
    for (String name : statusKeys) {
      String type = playerStatusType(name, floatKeys);
      types.put(name, new StatusDefinition(type, "", "UpdateStatus.lua PlayerStatusList/hasFloatStatusList"));
    }
    for (String initializer : List.of("CalculatePlayerStatus", "CommonStatusInit")) {
      collectStatusInitializers(scriptSource, initializer, types, defaults);
    }
    insertMissingStatuses(connection, "role_protocol_status_type", types, false);
    insertMissingStatuses(connection, "role_protocol_actor_status_default", defaults, true);
  }

  private static String playerStatusType(String key, Set<String> floats) {
    if (key.equals("MaxHp")) {
      return "Int64";
    }
    return floats.contains(key) ? "Float" : "Int";
  }

  private static String initializerBody(String script, String initializer) {
    int start = script.indexOf("function " + initializer + "(");
    if (start < 0) {
      throw new IllegalStateException("Missing status initializer " + initializer);
    }
    int end = script.indexOf("\nfunction ", start + 1);
    return script.substring(start, end < 0 ? script.length() : end);
  }

  private static void collectStatusInitializers(String script, String initializer,
      Map<String, StatusDefinition> types, Map<String, StatusDefinition> defaults) {
    var setter = Pattern.compile(
        "actor:Set(Int64|Int|Float|Boolean|String)\\(\\s*\"([^\"]+)\"\\s*,\\s*("
            + "\"[^\"]*\"|true|false|[-+]?[0-9]+(?:\\.[0-9]+)?)\\s*\\)")
        .matcher(initializerBody(script, initializer));
    while (setter.find()) {
      String type = setter.group(1).equals("Boolean") ? "Bool" : setter.group(1);
      String key = setter.group(2);
      String value = defaultValue(type, setter.group(3));
      var definition = new StatusDefinition(type, value, "UpdateStatus.lua " + initializer);
      // Persisted definitions and the first script occurrence retain their original precedence.
      types.putIfAbsent(key, definition);
      defaults.putIfAbsent(key, definition);
    }
  }

  private static String defaultValue(String type, String value) {
    if (type.equals("String")) {
      return value.substring(1, value.length() - 1);
    }
    if (type.equals("Bool")) {
      return value.equals("true") ? "1" : "0";
    }
    return value;
  }

  private static void insertMissingStatuses(Connection db, String table,
      Map<String, StatusDefinition> expected, boolean hasValue) throws SQLException {
    var existing = new HashSet<String>();
    try (var query = db.createStatement();
        var rows = query.executeQuery("SELECT status_key FROM " + table)) {
      while (rows.next()) {
        existing.add(rows.getString(1));
      }
    }
    String parameters = hasValue ? "?,?,?,?" : "?,?,?";
    try (var insert = db.prepareStatement("INSERT INTO " + table + " VALUES(" + parameters + ")")) {
      for (var entry : expected.entrySet()) {
        if (existing.contains(entry.getKey())) {
          continue;
        }
        insertStatus(insert, table, entry.getKey(), entry.getValue(), hasValue);
      }
    }
  }

  private static void insertStatus(PreparedStatement insert, String table, String key,
      StatusDefinition definition, boolean hasValue) throws SQLException {
    insert.setString(1, key);
    insert.setString(2, definition.type());
    int sourceIndex = 3;
    if (hasValue) {
      insert.setString(3, definition.value());
      sourceIndex = 4;
    }
    insert.setString(sourceIndex, definition.source());
    if (insert.executeUpdate() != 1) {
      throw new SQLException("Status script import did not persist " + table + "/" + key);
    }
  }

  private static boolean matchingImportedStatus(
      Connection connection, String stampKey, String stampVal) throws SQLException {
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery("SELECT 1 FROM role_protocol_actor_status_default LIMIT 1")) {
      if (!rows.next()) {
        return false;
      }
    }
    try (var query = connection.prepareStatement("SELECT stamp FROM gameplay_import_state WHERE source=?")) {
      query.setString(1, stampKey);
      try (var rows = query.executeQuery()) {
        return rows.next() && stampVal.equals(rows.getString(1));
      }
    }
  }
}
