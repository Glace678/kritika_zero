package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.protocol.SdbSectorReader;

public final class SkillInstanceDao {
  private final Database db;

  public SkillInstanceDao(Database var1) {
    this.db = var1;
  }

  public Map<String, Object> value(long var1, String var3, int var4) {
    try {
      Map var6;
      try (Connection var5 = this.db.open(); var tx = new org.jfzr.feature.WriteTxn(var5)) {
        var6 = value(var5, var1, var3, var4);
        tx.commit();
      }

      return var6;
    } catch (Exception var10) {
      throw new IllegalStateException("Read skill instance failed: " + var3, var10);
    }
  }

  public static Map<String, Object> value(Connection var0, long var1, String var3, int var4) throws Exception {
    try (PreparedStatement var5 = var0.prepareStatement(
        "INSERT OR IGNORE INTO character_protocol_skill(character_id,skill_id,catalapis_consume_count) SELECT ?,Id,CASE WHEN lower(COALESCE(IsCatalapisSkill,'false'))='true' THEN 1 ELSE 0 END FROM Skill WHERE Id=? ORDER BY row_id LIMIT 1"
      )) {
      var5.setLong(1, var1);
      var5.setString(2, var3);
      var5.executeUpdate();
    }

    LinkedHashMap var16 = new LinkedHashMap();
    var16.put("Id", var3);
    var16.put("Level", Long.valueOf((long)var4));
    var16.put("EventOptions", var4 > 0 ? events(var0, var1, var3, var4) : List.of());

    try (PreparedStatement var6 = var0.prepareStatement(
        "SELECT oid,bonus_point,bonus_cooldown,catalapis_consume_count,overclock_point FROM character_protocol_skill WHERE character_id=? AND skill_id=?"
      )) {
      var6.setLong(1, var1);
      var6.setString(2, var3);

      try (ResultSet var7 = var6.executeQuery()) {
        if (!var7.next()) {
          throw new IllegalArgumentException("Unknown skill instance " + var3);
        }

        var16.put("BonusPoint", Long.valueOf(var7.getLong(2)));
        var16.put("OidSkill", Long.valueOf(var7.getLong(1)));
        var16.put("BonusCooldown", Float.valueOf(var7.getFloat(3)));
        var16.put("CatalapisConsumeCount", Long.valueOf(var7.getLong(4)));
        var16.put("UseOverClockPoint", Long.valueOf(var7.getLong(5)));
      }
    }

    return var16;
  }

  private static List<Map<String, Object>> events(Connection var0, long var1, String var3, int var4) throws Exception {
    LinkedHashSet var5 = new LinkedHashSet();
    boolean var6 = true;

    try (PreparedStatement var7 = var0.prepareStatement(
        "SELECT e.SkillLevelRange,e.EventOptionIds,s.UseEventOptionInPvp FROM Skill s JOIN EventOptionInfo e ON e._parent_table='Skill' AND e._parent_row_id=CAST(s.row_id AS TEXT) WHERE s.Id=? ORDER BY e.row_id"
      )) {
      var7.setString(1, var3);

      try (ResultSet var8 = var7.executeQuery()) {
        while (var8.next()) {
          double[] var9 = SdbSectorReader.parseVec(var8.getString(1));
          if (var9 != null && var9.length == 2 && !((double)var4 < var9[0]) && !((double)var4 > var9[1])) {
            if (var8.getString(3) != null) {
              var6 = Boolean.parseBoolean(var8.getString(3));
            }

            String var10 = var8.getString(2);
            if (var10 != null) {
              for (String var14 : var10.split("\\|")) {
                if (!var14.isBlank()) {
                  var5.add(var14);
                }
              }
            }
          }
        }
      }
    }

    ArrayList var30 = new ArrayList();

    for (String var32 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var5)) {
      try (PreparedStatement var33 = var0.prepareStatement("SELECT 1 FROM EventOptionInfo WHERE Id=? LIMIT 1")) {
        var33.setString(1, var32);

        try (ResultSet var36 = var33.executeQuery()) {
          if (!var36.next()) {
            throw new IllegalStateException("Missing skill event definition " + var32);
          }
        }
      }

      try (PreparedStatement var34 = var0.prepareStatement("INSERT OR IGNORE INTO character_skill_event(character_id,skill_id,event_id) VALUES(?,?,?)")) {
        var34.setLong(1, var1);
        var34.setString(2, var3);
        var34.setString(3, var32);
        var34.executeUpdate();
      }

      long var35;
      try (PreparedStatement var37 = var0.prepareStatement("SELECT serial FROM character_skill_event WHERE character_id=? AND skill_id=? AND event_id=?")) {
        var37.setLong(1, var1);
        var37.setString(2, var3);
        var37.setString(3, var32);

        try (ResultSet var39 = var37.executeQuery()) {
          var39.next();
          var35 = var39.getLong(1);
        }
      }

      LinkedHashMap var38 = new LinkedHashMap();
      var38.put("Hash", Long.valueOf(Integer.toUnsignedLong(hash(var32))));
      var38.put("SkillId", var3);
      var38.put("SkillLevel", Long.valueOf((long)var4));
      var38.put("Params", List.of());
      var38.put("ParentType", "SKILL");
      var38.put("Serial", Long.valueOf(var35));
      var38.put("UseInPvp", Long.valueOf(var6 ? 1L : 0L));
      var38.put("AbilityEffect", "NONE");
      var38.put("AbilityIncreaseValue", Float.valueOf(0.0F));
      var30.add(Map.of("Value", var38));
    }

    return var30;
  }

  public static int hash(String var0) {
    int var1 = 0;

    for (int var2 = 0; var2 < var0.length(); var2++) {
      var1 = var0.charAt(var2) + (var1 << 6) + (var1 << 16) - var1;
    }

    return var1;
  }
}
