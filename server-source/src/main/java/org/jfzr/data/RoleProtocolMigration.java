package org.jfzr.data;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.protocol.RoleProtocolDefaults;

public final class RoleProtocolMigration {
  private RoleProtocolMigration() {
  }

  public static void apply(Database var0) {
    apply(var0, var0.file().getParent().resolve("../../Resource").normalize().toString());
  }

  public static void apply(Database var0, String var1) {
    try {
      try (
        Connection var2 = var0.open();
        Statement var3 = var2.createStatement();
      ) {
        var2.setAutoCommit(false);
        var3.execute(
          "CREATE TABLE IF NOT EXISTS character_protocol_identity(character_id INTEGER PRIMARY KEY,player_serial INTEGER NOT NULL UNIQUE CHECK(player_serial>0),source TEXT NOT NULL,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)"
        );
        var3.execute(
          "CREATE TABLE IF NOT EXISTS character_protocol_customizing(character_id INTEGER NOT NULL,part_type TEXT NOT NULL,mesh_index INTEGER NOT NULL,color1_index INTEGER NOT NULL,color2_index INTEGER NOT NULL,source TEXT NOT NULL,PRIMARY KEY(character_id,part_type))"
        );
        var3.execute(
          "CREATE TABLE IF NOT EXISTS character_protocol_customizing_state(character_id INTEGER PRIMARY KEY,skin_index INTEGER NOT NULL,source TEXT NOT NULL)"
        );
        var3.execute(
          "CREATE TABLE IF NOT EXISTS character_protocol_skill(oid INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,skill_id TEXT NOT NULL,bonus_point INTEGER NOT NULL DEFAULT 0,bonus_cooldown REAL NOT NULL DEFAULT 0,catalapis_consume_count INTEGER NOT NULL DEFAULT 0,overclock_point INTEGER NOT NULL DEFAULT 0,UNIQUE(character_id,skill_id))"
        );
        var3.execute(
          "INSERT OR IGNORE INTO character_protocol_skill(character_id,skill_id,catalapis_consume_count) SELECT cs.character_id,cs.skill_id,CASE WHEN lower(COALESCE(s.IsCatalapisSkill,'false'))='true' THEN 1 ELSE 0 END FROM character_skill cs JOIN Skill s ON s.row_id=(SELECT MIN(x.row_id) FROM Skill x WHERE x.Id=cs.skill_id) WHERE cs.level>0"
        );
        var3.execute(
          "CREATE TABLE IF NOT EXISTS role_protocol_default(scope TEXT NOT NULL,field_path TEXT NOT NULL,value_type TEXT NOT NULL,value TEXT NOT NULL,source TEXT NOT NULL,PRIMARY KEY(scope,field_path))"
        );
        var3.execute(
          "CREATE TABLE IF NOT EXISTS character_protocol_value(character_id INTEGER NOT NULL,scope TEXT NOT NULL,field_path TEXT NOT NULL,value_type TEXT NOT NULL,value TEXT NOT NULL,source TEXT NOT NULL,PRIMARY KEY(character_id,scope,field_path))"
        );
        var3.execute(
          "CREATE TABLE IF NOT EXISTS role_protocol_equipment_group(tab_index INTEGER PRIMARY KEY CHECK(tab_index>=0),slot_count INTEGER NOT NULL CHECK(slot_count>=0),source TEXT NOT NULL)"
        );
        var3.execute("CREATE TABLE IF NOT EXISTS role_protocol_status_type(status_key TEXT PRIMARY KEY,status_type TEXT NOT NULL,source TEXT NOT NULL)");
        var3.execute(
          "CREATE TABLE IF NOT EXISTS role_protocol_actor_status_default(status_key TEXT PRIMARY KEY,status_type TEXT NOT NULL,value TEXT NOT NULL,source TEXT NOT NULL)"
        );
        var3.execute("CREATE TABLE IF NOT EXISTS role_protocol_scene_rule(key TEXT PRIMARY KEY,value TEXT NOT NULL,source TEXT NOT NULL)");

        try (PreparedStatement var8 = var2.prepareStatement("INSERT OR IGNORE INTO role_protocol_scene_rule VALUES(?,?,?)")) {
          for (String[] var7 : new String[][]{
            {"object_type", "0", "Native Player object type PLAYER"},
            {"collision_group", "12906", "Player ctor0057CC10 -> DAT02BEBD5C u32 0x326A; role-property/literals.txt"},
            {"team", "PLAYER", "Player/Stage team literal and Formula/GetCriticalDamageRate.lua"},
            {"scale_x", "1", "Native identity scale default"},
            {"scale_y", "1", "Native identity scale default"},
            {"scale_z", "1", "Native identity scale default"},
            {"direction_x", "0", "Explicit absent gate direction policy"},
            {"direction_y", "0", "Explicit absent gate direction policy"},
            {"direction_z", "1", "Explicit absent gate direction policy"}
          }) {
            for (int var9 = 0; var9 < 3; var9++) {
              var8.setString(var9 + 1, var7[var9]);
            }
            var8.addBatch();
          }
          var8.executeBatch();
        }

        var3.execute(
          "INSERT OR IGNORE INTO role_protocol_status_type SELECT Key,StatusType,'DefaultStatusData SDB' FROM DefaultStatusData WHERE Key IS NOT NULL AND StatusType IS NOT NULL"
        );
        var3.execute(
          "INSERT OR IGNORE INTO character_protocol_identity(character_id,player_serial,source) SELECT id,id,'game_character primary identity; independent of Actor.Serial' FROM game_character WHERE id>0"
        );

        for (String var24 : List.of("head", "upper", "lower", "hand", "foot", "face", "eye")) {
          var3.execute(
            "INSERT OR IGNORE INTO character_protocol_customizing SELECT id,'"
              + var24.toUpperCase(java.util.Locale.ROOT)
              + "',((COALESCE(color_"
              + var24
              + ",0)>>16)&255),((COALESCE(color_"
              + var24
              + ",0)>>8)&255),(COALESCE(color_"
              + var24
              + ",0)&255),'legacy business-column wire projection; not a resource hash' FROM game_character"
          );
        }

        var3.execute(
          "INSERT OR IGNORE INTO role_protocol_equipment_group SELECT 0,COALESCE(MAX(slot_index)+1,0),'equipment_slot_map BASIC bounds' FROM equipment_slot_map WHERE tab_index=0"
        );

        try (
          PreparedStatement var26 = var2.prepareStatement(
            "INSERT OR IGNORE INTO role_protocol_equipment_group VALUES(?,?,'native006640B0 equipment tab capacity')"
          );
          PreparedStatement var27 = var2.prepareStatement(
            "UPDATE role_protocol_equipment_group SET slot_count=?,source='native006640B0 equipment tab capacity' WHERE tab_index=? AND slot_count<? AND source IN ('empty business equipment group; no persisted equipped entries','equipment_slot_map BASIC bounds')"
          );
        ) {
          for (int var23 = 0; var23 < RoleProtocolDefaults.equipmentGroupSlots().size(); var23++) {
            int var25 = RoleProtocolDefaults.equipmentGroupSlots().get(var23);
            var26.setInt(1, var23);
            var26.setInt(2, var25);
            var26.addBatch();
            var27.setInt(1, var25);
            var27.setInt(2, var23);
            var27.setInt(3, var25);
            var27.addBatch();
          }
          var26.executeBatch();
          var27.executeBatch();
        }

        try (PreparedStatement seedPs = var2.prepareStatement("INSERT OR IGNORE INTO role_protocol_default VALUES(?,?,?,?,?)")) {
          seedBatch(seedPs, "Dynamic", "", RoleProtocolDefaults.dynamic());
          seedBatch(seedPs, "Etc", "", RoleProtocolDefaults.etc());
          seedPs.executeBatch();
        }
        importStatusScript(var2, Path.of(var1).resolve("Common/Script/Formula/UpdateStatus.lua"));
        var2.commit();
      }
    } catch (Exception var21) {
      throw new IllegalStateException("Role protocol migration failed", var21);
    }
  }

  private static void importStatusScript(Connection var0, Path var1) throws Exception {
    String stampKey = "role-protocol-update-status-v1";
    String stampVal = var1.toAbsolutePath().normalize() + ":" + Files.getLastModifiedTime(var1).toMillis() + ":" + Files.size(var1);
    boolean hasStateTable = false;
    try (Statement s = var0.createStatement(); var rs = s.executeQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='gameplay_import_state'")) {
      hasStateTable = rs.next();
    }
    if (hasStateTable) {
      boolean hasRows = false;
      try (Statement s = var0.createStatement(); var rs = s.executeQuery("SELECT 1 FROM role_protocol_actor_status_default LIMIT 1")) {
        hasRows = rs.next();
      }
      if (hasRows) {
        try (PreparedStatement ps = var0.prepareStatement("SELECT stamp FROM gameplay_import_state WHERE source=?")) {
          ps.setString(1, stampKey);
          try (var rs = ps.executeQuery()) {
            if (rs.next() && stampVal.equals(rs.getString(1))) return;
          }
        }
      }
    }
    String var2 = new String(Files.readAllBytes(var1), StandardCharsets.ISO_8859_1);
    Matcher var3 = Pattern.compile("local\\s+(PlayerStatusList|hasFloatStatusList)\\s*=\\s*\\{([^}]+)}").matcher(var2);
    LinkedHashSet var4 = new LinkedHashSet();
    HashSet var5 = new HashSet();

    while (var3.find()) {
      Matcher var6 = Pattern.compile("\"([^\"]+)\"").matcher(var3.group(2));

      while (var6.find()) {
        (var3.group(1).equals("PlayerStatusList") ? var4 : var5).add(var6.group(1));
      }
    }

    try (
      PreparedStatement typePs = var0.prepareStatement("INSERT OR IGNORE INTO role_protocol_status_type VALUES(?,?,?)");
      PreparedStatement defPs = var0.prepareStatement("INSERT OR IGNORE INTO role_protocol_actor_status_default VALUES(?,?,?,?)");
    ) {
      for (String var7 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var4)) {
        typePs.setString(1, var7);
        typePs.setString(2, var7.equals("MaxHp") ? "Int64" : (var5.contains(var7) ? "Float" : "Int"));
        typePs.setString(3, "UpdateStatus.lua PlayerStatusList/hasFloatStatusList");
        typePs.addBatch();
      }

      for (String var22 : List.of("CalculatePlayerStatus", "CommonStatusInit")) {
        int var8 = var2.indexOf("function " + var22 + "(");
        if (var8 < 0) {
          throw new IllegalStateException("Missing status initializer " + var22);
        }

        int var9 = var2.indexOf("\nfunction ", var8 + 1);
        String var10 = var2.substring(var8, var9 < 0 ? var2.length() : var9);
        Matcher var11 = Pattern.compile(
            "actor:Set(Int64|Int|Float|Boolean|String)\\(\\s*\"([^\"]+)\"\\s*,\\s*(\"[^\"]*\"|true|false|[-+]?[0-9]+(?:\\.[0-9]+)?)\\s*\\)"
          )
          .matcher(var10);

        while (var11.find()) {
          String var12 = var11.group(1).equals("Boolean") ? "Bool" : var11.group(1);
          String var13 = var11.group(2);
          String var14 = var11.group(3);
          if (var12.equals("String")) {
            var14 = var14.substring(1, var14.length() - 1);
          } else if (var12.equals("Bool")) {
            var14 = var14.equals("true") ? "1" : "0";
          }

          typePs.setString(1, var13);
          typePs.setString(2, var12);
          typePs.setString(3, "UpdateStatus.lua " + var22);
          typePs.addBatch();

          defPs.setString(1, var13);
          defPs.setString(2, var12);
          defPs.setString(3, var14);
          defPs.setString(4, "UpdateStatus.lua " + var22);
          defPs.addBatch();
        }
      }
      typePs.executeBatch();
      defPs.executeBatch();
    }
    if (hasStateTable) {
      try (PreparedStatement ps = var0.prepareStatement("INSERT INTO gameplay_import_state(source,stamp) VALUES(?,?) ON CONFLICT(source) DO UPDATE SET stamp=excluded.stamp")) {
        ps.setString(1, stampKey);
        ps.setString(2, stampVal);
        ps.executeUpdate();
      }
    }
  }

  private static void seedBatch(PreparedStatement ps, String var1, String var2, Map<String, Object> var3) throws SQLException {
    for (Entry var5 : var3.entrySet()) {
      String var6 = var2.isEmpty() ? (String)var5.getKey() : var2 + "." + (String)var5.getKey();
      Object var7 = var5.getValue();
      if (var7 instanceof Map var8) {
        seedBatch(ps, var1, var6, var8);
      } else if (!(var7 instanceof List)) {
        ps.setString(1, var1);
        ps.setString(2, var6);
        ps.setString(3, var7 instanceof String ? "string" : (!(var7 instanceof Float) && !(var7 instanceof Double) ? "integer" : "float"));
        ps.setString(4, var7.toString());
        ps.setString(5, "008DEF50 native ctor and nested ctors; empty absent-system business state, ISSUE-056");
        ps.addBatch();
      }
    }
  }
}
