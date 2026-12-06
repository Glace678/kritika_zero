package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Map.Entry;
import org.jfzr.data.Database;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.protocol.SkillActionCodec;

public final class SkillLearningDao {
  private final Database db;

  public SkillLearningDao(Database var1) {
    this.db = var1;
  }

  public SkillLearningDao.Change learn(long var1, SkillActionCodec.Request var3) {
    if (var3.tab() != 0) {
      throw new SkillLearningDao.Rejected("Skill tab is not enabled", 4);
    } else {
      try (
        Connection var4 = this.db.open();
        Statement var5 = var4.createStatement();
      ) {
        var5.execute("PRAGMA busy_timeout=5000");
        var5.execute("BEGIN IMMEDIATE");

        try {
          CharacterProgressionDao.State var6 = CharacterProgressionDao.state(var4, var1);

          String var7;
          try (PreparedStatement var8 = var4.prepareStatement(
              "SELECT ci.Id FROM game_character ch JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id WHERE ch.id=? ORDER BY ci.row_id LIMIT 1"
            )) {
            var8.setLong(1, var1);

            try (ResultSet var9 = var8.executeQuery()) {
              if (!var9.next()) {
                throw new SkillLearningDao.Rejected("Unknown character", 4);
              }

              var7 = var9.getString(1);
            }
          }

          HashMap<String, Integer> var49 = new HashMap<>();

          try (PreparedStatement var50 = var4.prepareStatement("SELECT skill_id,level FROM character_skill WHERE character_id=?")) {
            var50.setLong(1, var1);

            try (ResultSet var10 = var50.executeQuery()) {
              while (var10.next()) {
                var49.put(var10.getString(1), var10.getInt(2));
              }
            }
          }

          HashMap<Integer, SkillLearningDao.Definition> var51 = new HashMap<>();

          try (
            PreparedStatement var52 = var4.prepareStatement(
              "SELECT row_id,Id,OwnerClassType,UsableClassTypeList,SkillDetailInfo_MaxLevel,SkillDetailInfo_MinLevelToLearn,SkillDetailInfo_LearnInterval,SkillDetailInfo_LimitedLevel,SkillDetailInfo_SpToLearn,IncompatibleSkills,BeAwakenToLearn,IsAwakeningSkill,IsDeadlySkill,IsOvercome,SkillDetailInfo_AwakeningPointToLearn,SkillDetailInfo_TierAttackPowerToLearn FROM Skill ORDER BY row_id"
            );
            ResultSet var11 = var52.executeQuery();
          ) {
            while (var11.next()) {
              String var12 = var11.getString(2);
              if (var12 != null) {
                boolean var13 = false;

                for (int var14 = 11; var14 <= 14; var14++) {
                  var13 |= "true".equalsIgnoreCase(var11.getString(var14));
                }

                var13 |= var11.getInt(15) > 0 || var11.getInt(16) > 0;
                int var60 = SkillInstanceDao.hash(var12);
                SkillLearningDao.Definition var15 = new SkillLearningDao.Definition(
                  var11.getLong(1),
                  var12,
                  var11.getString(3),
                  var11.getString(4),
                  var11.getInt(5),
                  var11.getInt(6),
                  var11.getInt(7),
                  var11.getInt(8),
                  var11.getInt(9),
                  var11.getString(10),
                  var13
                );
                SkillLearningDao.Definition var16 = var51.putIfAbsent(var60, var15);
                if (var16 != null && !var16.id().equals(var12)) {
                  throw new IllegalStateException("Ambiguous skill hash");
                }
              }
            }
          }

          LinkedHashMap var53 = new LinkedHashMap();
          LinkedHashMap var54 = new LinkedHashMap();
          HashMap<String, Integer> var55 = new HashMap<>(var49);

          for (SkillActionCodec.Target var65 : var3.targets()) {
            SkillLearningDao.Definition var71 = (SkillLearningDao.Definition)var51.get(var65.hash());
            if (var71 == null) {
              throw new SkillLearningDao.Rejected("Unknown skill hash", 4);
            }

            if (!var7.equals(var71.owner()) && !Arrays.asList(Objects.<String>requireNonNullElse(var71.usable(), "").split("\\|")).contains(var7)) {
              throw new SkillLearningDao.Rejected("Skill not usable by class", 4);
            }

            int var76 = var49.getOrDefault(var71.id(), 0);
            int var78 = var65.level() < 0 ? var76 + 1 : var65.level();
            if (var78 < var76 || var78 < 1 || var78 > var71.maximum() || var71.limited() > 0 && var78 > var71.limited() || var65.overclock() != 0) {
              throw new SkillLearningDao.Rejected("Invalid skill level or unsupported overclock", 4);
            }

            if ((long)var6.level() < (long)var71.minimum() + (long)(var78 - 1) * (long)var71.interval()) {
              throw new SkillLearningDao.Rejected("Character level is too low", 4);
            }

            if (var71.gated()) {
              throw new SkillLearningDao.Rejected("Special skill requires its own unlock and points", 4);
            }

            int var79 = 0;

            for (int var80 = var76 + 1; var80 <= var78; var80++) {
              var79 = Math.addExact(var79, cost(var4, var71, var80));
            }

            var55.put(var71.id(), var78);
            if (var78 != var76) {
              var53.put(var71.id(), Integer.valueOf(var78));
              var54.put(var71.id(), Integer.valueOf(var79));
            }
          }

          for (SkillActionCodec.Target var61 : var3.targets()) {
            SkillLearningDao.Definition var66 = (SkillLearningDao.Definition)var51.get(var61.hash());

            try (PreparedStatement var72 = var4.prepareStatement(
                "SELECT SkillId,Level FROM PrecedingSkill WHERE _parent_table='Skill' AND _parent_row_id=? ORDER BY row_id"
              )) {
              var72.setString(1, Long.toString(var66.row()));

              try (ResultSet var17 = var72.executeQuery()) {
                while (var17.next()) {
                  if (var55.getOrDefault(var17.getString(1), 0) < var17.getInt(2)) {
                    throw new SkillLearningDao.Rejected("Missing preceding skill " + var17.getString(1), 4);
                  }
                }
              }
            }

            for (String var19 : Objects.<String>requireNonNullElse(var66.incompatible(), "").split("\\|")) {
              if (!var19.isBlank() && var55.getOrDefault(var19, 0) > 0) {
                throw new SkillLearningDao.Rejected("Incompatible skill " + var19, 4);
              }
            }
          }

          int var59 = 0;

          for (int var67 : (java.lang.Iterable<Integer>)(java.lang.Iterable<?>)(var54.values())) {
            var59 = Math.addExact(var59, var67);
          }

          if (var59 > var6.skillPoints()) {
            throw new SkillLearningDao.Rejected("Not enough SP", 1);
          } else {
            for (Entry var68 : (java.lang.Iterable<Entry>)(java.lang.Iterable<?>)(var53.entrySet())) {
              SkillInstanceDao.value(var4, var1, (String)var68.getKey(), (Integer)var68.getValue());

              try (PreparedStatement var74 = var4.prepareStatement(
                  "INSERT INTO character_skill(character_id,skill_id,level,source,created_at,updated_at) VALUES(?,?,?,'skill-learn',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP) ON CONFLICT(character_id,skill_id) DO UPDATE SET level=excluded.level,updated_at=CURRENT_TIMESTAMP"
                )) {
                var74.setLong(1, var1);
                var74.setString(2, (String)var68.getKey());
                var74.setInt(3, (Integer)var68.getValue());
                var74.executeUpdate();
              }

              try (PreparedStatement var75 = var4.prepareStatement(
                  "INSERT INTO character_skill_spending(character_id,skill_id,old_level,new_level,sp_cost) VALUES(?,?,?,?,?)"
                )) {
                var75.setLong(1, var1);
                var75.setString(2, (String)var68.getKey());
                var75.setInt(3, var49.getOrDefault(var68.getKey(), 0));
                var75.setInt(4, (Integer)var68.getValue());
                var75.setInt(5, (Integer)var54.get(var68.getKey()));
                var75.executeUpdate();
              }
            }

            int var64 = var6.skillPoints() - var59;

            try (PreparedStatement var69 = var4.prepareStatement(
                "INSERT INTO character_progression(character_id,skill_points) VALUES(?,?) ON CONFLICT(character_id) DO UPDATE SET skill_points=excluded.skill_points,updated_at=CURRENT_TIMESTAMP"
              )) {
              var69.setLong(1, var1);
              var69.setInt(2, var64);
              var69.executeUpdate();
            }

            var5.execute("COMMIT");
            return new SkillLearningDao.Change(Collections.unmodifiableMap(var53), var6.skillPoints(), var64, var3.tab());
          }
        } catch (Exception var44) {
          var5.execute("ROLLBACK");
          throw var44;
        }
      } catch (SkillLearningDao.Rejected var47) {
        throw var47;
      } catch (Exception var48) {
        throw new IllegalStateException("Learn skill transaction failed", var48);
      }
    }
  }

  private static int cost(Connection var0, SkillLearningDao.Definition var1, int var2) throws Exception {
    int var3 = var1.cost();

    try (PreparedStatement var4 = var0.prepareStatement(
        "SELECT SkillLevelRange,SpToLearn FROM OverrideSkillInfo WHERE _parent_table='Skill' AND _parent_row_id=? ORDER BY row_id"
      )) {
      var4.setString(1, Long.toString(var1.row()));

      try (ResultSet var5 = var4.executeQuery()) {
        while (var5.next()) {
          double[] var6 = SdbSectorReader.parseVec(var5.getString(1));
          if (var6 != null && var6.length == 2 && (double)var2 >= var6[0] && (double)var2 <= var6[1] && var5.getString(2) != null) {
            var3 = var5.getInt(2);
          }
        }
      }
    }

    if (var3 < 0) {
      throw new IllegalStateException("Negative configured SP cost");
    } else {
      return var3;
    }
  }

  public static record Change(Map<String, Integer> levels, int oldSp, int newSp, int tab) {
  }

  private static record Definition(
    long row, String id, String owner, String usable, int maximum, int minimum, int interval, int limited, int cost, String incompatible, boolean gated
  ) {
  }

  public static final class Rejected extends IllegalArgumentException {
    public final int result;

    Rejected(String var1, int var2) {
      super(var1);
      this.result = var2;
    }
  }
}
