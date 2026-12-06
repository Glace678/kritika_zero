package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import org.jfzr.data.Database;

public final class CharacterPromotionDao {
  private final Database db;

  public CharacterPromotionDao(Database var1) {
    this.db = var1;
  }

  public static CharacterPromotionDao.Change grant(Connection var0, long var1, QuestRulesDao.Rule var3) throws Exception {
    String var4 = var3.reward("COMPLETE").value("ChangeClass");
    if (var4.isBlank()) {
      return null;
    } else {
      String var5;
      String var7;
      int var8;
      int var9;
      try (PreparedStatement var10 = var0.prepareStatement(
          "SELECT old.Id,old.ClassType,old.ActionListId,old.IsCreateableClass,next.ClassType,next.ActionListId,next.DefaultSkills FROM game_character ch JOIN ClassInfo old ON CAST(old.ClassType AS INTEGER)=ch.class_id JOIN ClassInfo next ON next.Id=? WHERE ch.id=? ORDER BY old.row_id,next.row_id LIMIT 1"
        )) {
        var10.setString(1, var4);
        var10.setLong(2, var1);

        try (ResultSet var11 = var10.executeQuery()) {
          if (!var11.next()) {
            throw new IllegalArgumentException("Unknown promotion character/target: " + var4);
          }

          var5 = var11.getString(1);
          var8 = var11.getInt(2);
          String var6 = var11.getString(3);
          var9 = var11.getInt(5);
          var7 = var11.getString(7);
          if (!"true".equalsIgnoreCase(var11.getString(4))
            || !Objects.equals(var6, var11.getString(6))
            || var8 == var9
            || !var3.accept().child("Classes").strings().contains(var5)) {
            throw new IllegalArgumentException("Invalid promotion class transition");
          }
        }
      }

      CharacterProgressionDao.State var57 = CharacterProgressionDao.state(var0, var1);
      int var58 = Math.max(var57.skillPoints(), CharacterProgressionDao.initialSp(var0, var1, var57.level()));
      ArrayList var12 = new ArrayList();
      ArrayList var13 = new ArrayList();

      try (PreparedStatement var14 = var0.prepareStatement(
          "SELECT skill_id,slot_order FROM character_skill WHERE character_id=? AND skill_id NOT LIKE 'RoleSkill_%'"
        )) {
        var14.setLong(1, var1);

        try (ResultSet var15 = var14.executeQuery()) {
          while (var15.next()) {
            var12.add(var15.getString(1));
            int var16 = var15.getInt(2);
            if (!var15.wasNull()) {
              var13.add(var16);
            }
          }
        }
      }

      try (PreparedStatement var59 = var0.prepareStatement(
          "INSERT INTO character_promotion_skill_backup SELECT character_id,?,skill_id,level,source,slot_order FROM character_skill WHERE character_id=?"
        )) {
        var59.setString(1, var3.id());
        var59.setLong(2, var1);
        var59.executeUpdate();
      }

      try (PreparedStatement var60 = var0.prepareStatement("INSERT INTO character_promotion_sp_backup VALUES(?,?,?,?)")) {
        var60.setLong(1, var1);
        var60.setString(2, var3.id());
        var60.setInt(3, var57.skillPoints());
        var60.setInt(4, var58);
        var60.executeUpdate();
      }

      try (PreparedStatement var61 = var0.prepareStatement("DELETE FROM character_skill WHERE character_id=? AND skill_id NOT LIKE 'RoleSkill_%'")) {
        var61.setLong(1, var1);
        var61.executeUpdate();
      }

      ArrayList var62 = new ArrayList();

      for (String var69 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var7 == null ? List.of() : Arrays.asList(var7.split("\\|")))) {
        if (!var69.isBlank()) {
          try (PreparedStatement var17 = var0.prepareStatement("SELECT 1 FROM Skill WHERE Id=? LIMIT 1")) {
            var17.setString(1, var69);

            try (ResultSet var18 = var17.executeQuery()) {
              if (!var18.next()) {
                throw new IllegalStateException("Unknown configured promotion skill: " + var69);
              }
            }
          }

          try (PreparedStatement var72 = var0.prepareStatement(
              "INSERT OR IGNORE INTO character_skill(character_id,skill_id,level,source,slot_order,created_at,updated_at) VALUES(?,?,1,?,NULL,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)"
            )) {
            var72.setLong(1, var1);
            var72.setString(2, var69);
            var72.setString(3, "promotion:" + var3.id());
            if (var72.executeUpdate() > 0) {
              var62.add(var69);
            }
          }
        }
      }

      try (PreparedStatement var64 = var0.prepareStatement(
          "UPDATE character_skill SET slot_order=(SELECT slot FROM promotion_default_quick_slot WHERE class_id=? AND skill_id=character_skill.skill_id) WHERE character_id=? AND source=?"
        )) {
        var64.setString(1, var4);
        var64.setLong(2, var1);
        var64.setString(3, "promotion:" + var3.id());
        var64.executeUpdate();
      }

      try (PreparedStatement var65 = var0.prepareStatement(
          "INSERT INTO character_progression(character_id,skill_points) VALUES(?,?) ON CONFLICT(character_id) DO UPDATE SET skill_points=excluded.skill_points,updated_at=CURRENT_TIMESTAMP"
        )) {
        var65.setLong(1, var1);
        var65.setInt(2, var58);
        var65.executeUpdate();
      }

      try (PreparedStatement var66 = var0.prepareStatement("UPDATE game_character SET class_id=?,updated_at=CURRENT_TIMESTAMP WHERE id=? AND class_id=?")) {
        var66.setInt(1, var9);
        var66.setLong(2, var1);
        var66.setInt(3, var8);
        if (var66.executeUpdate() != 1) {
          throw new IllegalStateException("Promotion source class changed");
        }
      }

      SkillGrowthDao.synchronize(var0, var1);

      try (PreparedStatement var67 = var0.prepareStatement("INSERT INTO character_class_change(character_id,quest_id,old_class,new_class) VALUES(?,?,?,?)")) {
        var67.setLong(1, var1);
        var67.setString(2, var3.id());
        var67.setString(3, var5);
        var67.setString(4, var4);
        var67.executeUpdate();
      }

      ArrayList var68 = new ArrayList();

      try (PreparedStatement var70 = var0.prepareStatement(
          "SELECT q.quest_id FROM character_quest q JOIN quest_rule_definition d ON d.quest_id=q.quest_id WHERE q.character_id=? AND q.state='AVAILABLE' AND d.definition_xml LIKE '%<ChangeClass%'"
        )) {
        var70.setLong(1, var1);

        try (ResultSet var73 = var70.executeQuery()) {
          while (var73.next()) {
            var68.add(var73.getString(1));
          }
        }
      }

      for (String var74 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var68)) {
        QuestRulesDao.Rule var75 = QuestRulesDao.find(var0, var74);
        List var19 = var75.accept().child("Classes").strings();
        if (var19.contains(var5) && !var19.contains(var4)) {
          try (PreparedStatement var20 = var0.prepareStatement("DELETE FROM character_quest WHERE character_id=? AND quest_id=? AND state='AVAILABLE'")) {
            var20.setLong(1, var1);
            var20.setString(2, var74);
            var20.executeUpdate();
          }
        }
      }

      return new CharacterPromotionDao.Change(var5, var4, var8, var9, List.copyOf(var62), List.copyOf(var12), List.copyOf(var13), var57.skillPoints(), var58);
    }
  }

  public boolean blocksMain(long var1, String var3) {
    try {
      boolean var34;
      try (Connection var4 = this.db.open()) {
        String var5;
        try (PreparedStatement var6 = var4.prepareStatement(
            "SELECT ci.Id FROM game_character ch JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id WHERE ch.id=? AND lower(ci.IsCreateableClass)='true'"
          )) {
          var6.setLong(1, var1);

          try (ResultSet var7 = var6.executeQuery()) {
            if (!var7.next()) {
              return false;
            }

            var5 = var7.getString(1);
          }
        }

        HashSet var29 = new HashSet();

        try (PreparedStatement var30 = var4.prepareStatement(
            "SELECT Id FROM ClassInfo WHERE ActionListId=? AND Id<>? AND lower(COALESCE(IsCreateableClass,'false'))<>'true'"
          )) {
          var30.setString(1, var5);
          var30.setString(2, var5);

          try (ResultSet var8 = var30.executeQuery()) {
            while (var8.next()) {
              var29.add(var8.getString(1));
            }
          }
        }

        ArrayDeque var31 = new ArrayDeque();
        var31.add(var3);
        HashSet var32 = new HashSet();

        while (!var31.isEmpty() && var32.size() < 128) {
          String var9 = (String)var31.removeFirst();
          if (var32.add(var9)) {
            try (PreparedStatement var10 = var4.prepareStatement("SELECT 1 FROM character_quest_history WHERE character_id=? AND quest_id=?")) {
              var10.setLong(1, var1);
              var10.setString(2, var9);

              label220:
              try (ResultSet var11 = var10.executeQuery()) {
                if (!var11.next()) {
                  break label220;
                }
                continue;
              }
            }

            QuestRulesDao.Rule var35 = QuestRulesDao.find(var4, var9);
            if (var35 != null) {
              List var36 = var35.accept().child("Classes").strings();
              if (!var36.contains(var5) && var36.stream().anyMatch(var29::contains)) {
                return true;
              }

              var31.addAll(var35.accept().child("PrecedingQuests").strings());
              var31.addAll(var35.accept().child("PrecedingQuestsTypeOr").strings());
            }
          }
        }

        var34 = false;
      }

      return var34;
    } catch (Exception var28) {
      throw new IllegalStateException("Read main promotion gate failed", var28);
    }
  }

  public String requiredMessage() {
    try {
      String var4;
      try (
        Connection var1 = this.db.open();
        PreparedStatement var2 = var1.prepareStatement("SELECT value FROM gameplay_setting WHERE key='quest.promotion_required_message'");
        ResultSet var3 = var2.executeQuery();
      ) {
        if (!var3.next()) {
          throw new IllegalStateException("Missing promotion message configuration");
        }

        var4 = var3.getString(1);
      }

      return var4;
    } catch (Exception var12) {
      throw new IllegalStateException("Read promotion message failed", var12);
    }
  }

  public boolean localNpc(String var1, String var2, String var3) {
    try {
      boolean var7;
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement("SELECT 1 FROM promotion_local_npc WHERE quest_id=? AND stage_id=? AND npc_id=?");
      ) {
        var5.setString(1, var1);
        var5.setString(2, var2);
        var5.setString(3, var3);

        try (ResultSet var6 = var5.executeQuery()) {
          var7 = var6.next();
        }
      }

      return var7;
    } catch (Exception var15) {
      throw new IllegalStateException("Read scripted promotion NPC failed", var15);
    }
  }

  public boolean mentor(String var1, String var2) {
    return this.summonAllowed(var1, var2, null);
  }

  public boolean summonAllowed(String var1, String var2, String var3) {
    try {
      boolean var7;
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement("SELECT 1 FROM promotion_trial_mentor WHERE stage_id=? AND npc_id=? AND (? IS NULL OR trainer_id=?)");
      ) {
        var5.setString(1, var1);
        var5.setString(2, var2);
        var5.setString(3, var3);
        var5.setString(4, var3);

        try (ResultSet var6 = var5.executeQuery()) {
          var7 = var6.next();
        }
      }

      return var7;
    } catch (Exception var15) {
      throw new IllegalStateException("Read trial mentor policy failed", var15);
    }
  }

  public String templateClass(String var1) {
    try {
      String var5;
      try (
        Connection var2 = this.db.open();
        PreparedStatement var3 = var2.prepareStatement("SELECT ActionListId FROM ClassInfo WHERE Id=? ORDER BY row_id LIMIT 1");
      ) {
        var3.setString(1, var1);

        try (ResultSet var4 = var3.executeQuery()) {
          var5 = var4.next() ? var4.getString(1) : null;
        }
      }

      return var5;
    } catch (Exception var13) {
      throw new IllegalStateException("Read promotion template family failed", var13);
    }
  }

  public static record Change(
    String oldClass,
    String newClass,
    int oldType,
    int newType,
    List<String> grantedSkills,
    List<String> removedSkills,
    List<Integer> oldSlots,
    int oldSp,
    int newSp
  ) {
  }
}
