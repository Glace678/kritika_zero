package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Map.Entry;
import org.jfzr.data.Database;

public final class SkillGrowthDao {
  private final Database db;

  public SkillGrowthDao(Database var1) {
    this.db = var1;
  }

  public static int level(int var0, int var1, int var2, int var3, int var4, int var5) {
    if (var1 < 1 || var2 < 0 || var3 < 1 || var4 < 1 || var5 < 1) {
      throw new IllegalArgumentException("Invalid skill growth definition");
    } else if (var0 < var1) {
      return 0;
    } else {
      int var6 = var2 == 0 ? var3 : (var0 - var1) / var2 + 1;
      return Math.min(var6, Math.min(var5, Math.min(var3, var4)));
    }
  }

  private static Map<String, Integer> targets(Connection var0, long var1) throws Exception {
    LinkedHashMap var3 = new LinkedHashMap();

    try (PreparedStatement var4 = var0.prepareStatement(
        "SELECT s.Id,ch.level,s.SkillDetailInfo_MinLevelToLearn,s.SkillDetailInfo_LearnInterval,s.SkillDetailInfo_MaxLevel,s.SkillDetailInfo_AutoLearnSkillLevel,s.SkillDetailInfo_LimitedLevel FROM skill_level_growth_rule rule JOIN Skill s ON s.Id=rule.skill_id JOIN game_character ch ON ch.id=? JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id WHERE rule.enabled=1 AND (s.OwnerClassType=ci.Id OR ('|'||s.UsableClassTypeList||'|') LIKE ('%|'||ci.Id||'|%')) AND s.SkillType='PASSIVE' AND CAST(s.SkillDetailInfo_SpToLearn AS INTEGER)=0 ORDER BY s.Id"
      )) {
      var4.setLong(1, var1);

      try (ResultSet var5 = var4.executeQuery()) {
        while (var5.next()) {
          int var6 = var5.getInt(5);
          int var7 = var5.getInt(7);
          if (var5.wasNull() || var7 == 0) {
            var7 = var6;
          }

          int var8 = level(var5.getInt(2), var5.getInt(3), var5.getInt(4), var6, var5.getInt(6), var7);
          if (var8 > 0) {
            var3.put(var5.getString(1), var8);
          }
        }
      }
    }

    return var3;
  }

  public static void synchronize(Connection var0, long var1) throws Exception {
    for (Entry var4 : targets(var0, var1).entrySet()) {
      Integer var5 = null;

      try (PreparedStatement var6 = var0.prepareStatement("SELECT level FROM character_skill WHERE character_id=? AND skill_id=?")) {
        var6.setLong(1, var1);
        var6.setString(2, (String)var4.getKey());

        try (ResultSet var7 = var6.executeQuery()) {
          if (var7.next()) {
            var5 = var7.getInt(1);
          }
        }
      }

      if (var5 == null || var5 < (Integer)var4.getValue()) {
        try (PreparedStatement var18 = var0.prepareStatement(
            "INSERT INTO character_skill(character_id,skill_id,level,source,created_at,updated_at) VALUES(?,?,?,'skill-auto-growth',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP) ON CONFLICT(character_id,skill_id) DO UPDATE SET level=excluded.level,updated_at=CURRENT_TIMESTAMP"
          )) {
          var18.setLong(1, var1);
          var18.setString(2, (String)var4.getKey());
          var18.setInt(3, (Integer)var4.getValue());
          var18.executeUpdate();
        }

        try (PreparedStatement var19 = var0.prepareStatement(
            "INSERT INTO character_skill_growth_event(character_id,skill_id,old_level,new_level) VALUES(?,?,?,?)"
          )) {
          var19.setLong(1, var1);
          var19.setString(2, (String)var4.getKey());
          if (var5 == null) {
            var19.setNull(3, 4);
          } else {
            var19.setInt(3, var5);
          }

          var19.setInt(4, (Integer)var4.getValue());
          var19.executeUpdate();
        }
      }
    }
  }

  public Map<String, Integer> learned(long var1) {
    try {
      LinkedHashMap var16;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement(
          "SELECT cs.skill_id,cs.level FROM character_skill cs JOIN skill_level_growth_rule rule ON rule.skill_id=cs.skill_id WHERE cs.character_id=? AND rule.enabled=1 ORDER BY cs.skill_id"
        );
      ) {
        LinkedHashMap var5 = new LinkedHashMap();
        var4.setLong(1, var1);

        try (ResultSet var6 = var4.executeQuery()) {
          while (var6.next()) {
            var5.put(var6.getString(1), var6.getInt(2));
          }
        }

        var16 = var5;
      }

      return var16;
    } catch (Exception var15) {
      throw new IllegalStateException("Read automatic skill levels failed", var15);
    }
  }
}
