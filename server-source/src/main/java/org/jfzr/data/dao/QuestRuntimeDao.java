package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.DayOfWeek;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.Map.Entry;
import org.jfzr.data.Database;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.FeatureDb;
import org.jfzr.protocol.SdbSectorReader;

public final class QuestRuntimeDao {
  private final Database db;

  public QuestRuntimeDao(Database var1) {
    this.db = var1;
  }

  private static QuestRuntimeDao.Role role(Connection var0, long var1) throws Exception {
    QuestRuntimeDao.Role var5;
    try (PreparedStatement var3 = var0.prepareStatement(
        "SELECT ch.level,ci.Id,ci.EquipCategories,ch.gold FROM game_character ch JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id WHERE ch.id=? LIMIT 1"
      )) {
      var3.setLong(1, var1);

      try (ResultSet var4 = var3.executeQuery()) {
        if (!var4.next()) {
          throw new IllegalArgumentException("Unknown quest character");
        }

        var5 = new QuestRuntimeDao.Role(var4.getInt(1), var4.getString(2), var4.getString(3), var4.getLong(4));
      }
    }

    return var5;
  }

  private static boolean hasHistory(Connection var0, long var1, String var3) throws Exception {
    return number(var0, "SELECT COUNT(*) FROM character_quest_history WHERE character_id=? AND quest_id=?", var1, var3) > 0L;
  }

  private static String cycle(Connection var0, long var1, QuestRulesDao.Rule var3) throws Exception {
    String var4 = var3.category();

    return switch (var4) {
      case "DAILY", "LIMIT_DAILY" -> DailyGrants.businessDay().toString();
      case "WEEKLY" -> DailyGrants.businessDay().with(DayOfWeek.MONDAY).toString();
      case "REPEAT" -> Long.toString(
      number(var0, "SELECT COUNT(*) FROM character_quest_reward_event WHERE character_id=? AND quest_id=? AND event='COMPLETE'", var1, var3.id())
    );
      default -> "once";
    };
  }

  private static boolean eligible(Connection var0, long var1, QuestRulesDao.Rule var3, boolean var4) throws Exception {
    return eligibilityFailure(var0, var1, var3, var4).isEmpty();
  }

  private static String eligibilityFailure(Connection var0, long var1, QuestRulesDao.Rule var3, boolean var4) throws Exception {
    if (var3 == null) {
      return "UNKNOWN_QUEST";
    } else {
      QuestRuntimeDao.Role var5 = role(var0, var1);
      QuestRulesDao.Value var6 = var3.accept();
      List var7 = var6.child("Classes").strings();
      if (!var7.isEmpty() && !var7.contains(var5.classCode())) {
        return "CLASS_REQUIRED|" + var5.classCode();
      } else {
        double[] var8 = SdbSectorReader.parseVec(var6.value("Level"));
        if (var8 == null || !((double)var5.level() < var8[0]) && (var4 || !((double)var5.level() > var8[1]))) {
          if ("once".equals(cycle(var0, var1, var3)) && hasHistory(var0, var1, var3.id())) {
            return "QUEST_ALREADY_COMPLETED";
          } else if (number(
              var0,
              "SELECT COUNT(*) FROM character_quest_reward_event WHERE character_id=? AND quest_id=? AND event='COMPLETE' AND cycle=?",
              var1,
              var3.id(),
              cycle(var0, var1, var3)
            )
            > 0L) {
            return "QUEST_CYCLE_COMPLETED";
          } else {
            for (String var10 : var6.child("PrecedingQuests").strings()) {
              if (!hasHistory(var0, var1, var10)) {
                return "PRECEDING_QUEST_REQUIRED|" + var10;
              }
            }

            List var13 = var6.child("PrecedingQuestsTypeOr").strings();
            if (!var13.isEmpty()) {
              boolean var14 = false;

              for (String var12 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var13)) {
                var14 |= hasHistory(var0, var1, var12);
              }

              if (!var14) {
                return "PRECEDING_QUEST_OR_REQUIRED|" + String.join(",", var13);
              }
            }

            for (String var20 : var6.child("InacceptableWhenCompleted").strings()) {
              if (hasHistory(var0, var1, var20)) {
                return "EXCLUSIVE_QUEST_COMPLETED|" + var20;
              }
            }

            for (String var21 : var6.child("InacceptableQuests").strings()) {
              if (hasHistory(var0, var1, var21)
                || number(var0, "SELECT COUNT(*) FROM character_quest WHERE character_id=? AND quest_id=? AND state IN ('ACCEPTED','COMPLETABLE')", var1, var21)
                  > 0L) {
                return "EXCLUSIVE_QUEST_ACTIVE|" + var21;
              }
            }

            for (Entry var22 : var6.child("Items").pairs().entrySet()) {
              if (RewardInventory.count(var0, var1, (String)var22.getKey()) < Long.parseLong((String)var22.getValue())) {
                return "ACCEPT_ITEM_REQUIRED|" + (String)var22.getKey() + "|" + (String)var22.getValue();
              }
            }

            for (Entry var23 : var6.child("Licenses").pairs().entrySet()) {
              if (number(
                  var0,
                  "SELECT COUNT(*) FROM character_stage_license WHERE character_id=? AND stage_id=? AND difficulty=?",
                  var1,
                  var23.getKey(),
                  var23.getValue()
                )
                == 0L) {
                return "ACCEPT_LICENSE_REQUIRED|" + (String)var23.getKey() + "|" + (String)var23.getValue();
              }
            }

            for (QuestRulesDao.Value var24 : var6.children()) {
              if (!Set.of(
                    "Classes", "Level", "Items", "Licenses", "PrecedingQuests", "PrecedingQuestsTypeOr", "InacceptableQuests", "InacceptableWhenCompleted"
                  )
                  .contains(var24.name())
                && meaningful(var24)) {
                return "ACCEPT_CONDITION_UNSUPPORTED|" + var24.name();
              }
            }

            return "";
          }
        } else {
          return "ACCEPT_LEVEL_REQUIRED|" + var5.level() + "|" + var6.value("Level");
        }
      }
    }
  }

  public int registerAvailable(long var1, List<String> var3) {
    try {
      int var21;
      try (
        Connection var4 = this.db.open();
        Statement var5 = var4.createStatement();
      ) {
        var5.execute("PRAGMA busy_timeout=5000");
        var5.execute("BEGIN IMMEDIATE");
        int var6 = 0;

        try {
          for (String var8 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(new LinkedHashSet(var3))) {
            QuestRulesDao.Rule var9 = QuestRulesDao.find(var4, var8);
            if (eligible(var4, var1, var9, false)) {
              try (PreparedStatement var10 = var4.prepareStatement(
                  "INSERT OR IGNORE INTO character_quest(character_id,quest_id,state,source,on_notice,quest_type) VALUES(?,?,'AVAILABLE','quest-runtime',0,(SELECT zh FROM quest_category_zh WHERE category=?))"
                )) {
                var10.setLong(1, var1);
                var10.setString(2, var8);
                var10.setString(3, var9.category());
                var6 += var10.executeUpdate();
              }
            }
          }

          var5.execute("COMMIT");
          var21 = var6;
        } catch (Exception var17) {
          var5.execute("ROLLBACK");
          throw var17;
        }
      }

      return var21;
    } catch (Exception var20) {
      throw new IllegalStateException("Refresh quest eligibility failed", var20);
    }
  }

  public QuestRuntimeDao.Outcome accept(long var1, String var3) {
    return this.mutate(var1, var3, "", false, true);
  }

  public QuestRuntimeDao.Outcome complete(long var1, String var3, String var4, boolean var5) {
    return this.mutate(var1, var3, var4, var5, false);
  }

  private QuestRuntimeDao.Outcome mutate(long var1, String var3, String var4, boolean var5, boolean var6) {
    try {
      QuestRuntimeDao.Outcome var71;
      try (
        Connection var7 = this.db.open();
        Statement var8 = var7.createStatement();
      ) {
        var8.execute("PRAGMA busy_timeout=5000");
        var8.execute("BEGIN IMMEDIATE");

        try {
          QuestRulesDao.Rule var9 = QuestRulesDao.find(var7, var3);
          if (var9 == null) {
            var8.execute("ROLLBACK");
            return QuestRuntimeDao.Outcome.fail("UNKNOWN_QUEST");
          }

          String var51 = state(var7, var1, var3);
          QuestRuntimeDao.Role var11 = role(var7, var1);
          String var12 = var6 ? "ACCEPT" : "COMPLETE";
          String var13 = cycle(var7, var1, var9);
          if (var6) {
            if (Set.of("ACCEPTED", "COMPLETABLE").contains(var51)) {
              var8.execute("ROLLBACK");
              return new QuestRuntimeDao.Outcome("OK", false, List.of(), List.of(), null, var11.gold(), var11.gold(), null);
            }

            String var14 = eligibilityFailure(var7, var1, var9, false);
            if (!var14.isEmpty()) {
              var8.execute("ROLLBACK");
              return QuestRuntimeDao.Outcome.fail(var14);
            }

            if (!Set.of("", "AVAILABLE", "GIVEN_UP").contains(var51)) {
              var8.execute("ROLLBACK");
              return QuestRuntimeDao.Outcome.fail("QUEST_STATE_INVALID|" + var51);
            }

            if (number(var7, "SELECT COUNT(*) FROM character_quest WHERE character_id=? AND state IN ('ACCEPTED','COMPLETABLE')", var1)
              >= (long)setting(var7, "quest.max_accepted")) {
              var8.execute("ROLLBACK");
              return QuestRuntimeDao.Outcome.fail("QUEST_LIMIT");
            }

            setAccepted(var7, var1, var9);
            initialize(var7, var1, var9);
          } else if (var5) {
            if (!var9.category().equals("MAIN") || var9.level() > var11.level() - setting(var7, "quest.batch_main_level_gap")) {
              var8.execute("ROLLBACK");
              return QuestRuntimeDao.Outcome.fail("LEVEL_REQUIRED");
            }

            if (!eligible(var7, var1, var9, true)) {
              var8.execute("ROLLBACK");
              return QuestRuntimeDao.Outcome.fail("INELIGIBLE");
            }

            if (!Set.of("ACCEPTED", "COMPLETABLE").contains(var51)) {
              setAccepted(var7, var1, var9);
              initialize(var7, var1, var9);
            }

            if (var4 == null || var4.isBlank()) {
              var4 = selectReward(var7, var9.reward(var12), var11);
            }
          } else {
            if (!Set.of("ACCEPTED", "COMPLETABLE").contains(var51)) {
              var8.execute("ROLLBACK");
              return QuestRuntimeDao.Outcome.fail("NOT_ACTIVE");
            }

            initialize(var7, var1, var9);
            if (!ready(var7, var1, var9)) {
              var8.execute("ROLLBACK");
              return QuestRuntimeDao.Outcome.fail("NOT_COMPLETABLE");
            }
          }

          QuestRulesDao.Value var56 = var9.reward(var12);
          Map var61 = var56.child("SelectableItems").pairs();
          var4 = var4 == null ? "" : var4;
          if (!var61.isEmpty() && !var61.containsKey(var4)) {
            var8.execute("ROLLBACK");
            return QuestRuntimeDao.Outcome.fail("INVALID_SELECTION");
          }

          if (var61.isEmpty() && !var4.isBlank()) {
            var8.execute("ROLLBACK");
            return QuestRuntimeDao.Outcome.fail("INVALID_SELECTION");
          }

          ArrayList var16 = new ArrayList();
          ArrayList var17 = new ArrayList();

          int var18;
          try (PreparedStatement var19 = var7.prepareStatement(
              "INSERT OR IGNORE INTO character_quest_reward_event(character_id,quest_id,event,cycle,selected_item) VALUES(?,?,?,?,?)"
            )) {
            var19.setLong(1, var1);
            var19.setString(2, var3);
            var19.setString(3, var12);
            var19.setString(4, var13);
            var19.setString(5, var4);
            var18 = var19.executeUpdate();
          }

          CharacterProgressionDao.Change var64 = null;
          CharacterPromotionDao.Change var20 = null;
          long var21 = var11.gold();
          if (var18 != 0) {
            for (Entry var24 : var56.child("ItemsToRemove").pairs().entrySet()) {
              int var25 = Integer.parseInt((String)var24.getValue());
              if (var5 && var9.complete().child("Items").pairs().containsKey(var24.getKey())) {
                var25 = (int)Math.min((long)var25, RewardInventory.count(var7, var1, (String)var24.getKey()));
              }

              if (var25 > 0) {
                var17.addAll(RewardInventory.remove(var7, var1, (String)var24.getKey(), var25));
              }
            }

            for (Entry var72 : var56.child("ItemsToGive").pairs().entrySet()) {
              var16.addAll(RewardInventory.give(var7, var1, (String)var72.getKey(), Integer.parseInt((String)var72.getValue())));
            }

            if (!var4.isBlank()) {
              var16.addAll(RewardInventory.give(var7, var1, var4, Integer.parseInt((String)var61.get(var4))));
            }

            if (!var6) {
              long var66 = var56.number("BonusExp", 0L);
              long var67;
              long var75 = 0L;

              try (PreparedStatement var27 = var7.prepareStatement("SELECT exp,gold FROM quest_reward_by_level WHERE level=?")) {
                var27.setInt(1, var9.level());

                try (ResultSet var28 = var27.executeQuery()) {
                  if (!var28.next()) {
                    throw new IllegalStateException("Missing quest reward level " + var9.level());
                  }

                  var67 = Math.addExact(var66, var28.getLong(1));
                  var75 = var28.getLong(2);
                }
              }

              String var78 = var56.value("ExpRate");
              if (!var78.isBlank() && Double.parseDouble(var78) > 0.0) {
                var67 = (long)((double)CharacterProgressionDao.required(var7, var11.level()) * Double.parseDouble(var78));
              }

              var64 = CharacterProgressionDao.grant(var7, var1, "quest:" + var3 + ":" + var13, var67, "quest");
              var21 = Math.addExact(var21, Math.addExact(var75, var56.number("Gold", 0L)));
              if (var21 > 2147483647L) {
                throw new IllegalStateException("Quest gold exceeds native range");
              }

              try (PreparedStatement var79 = var7.prepareStatement("UPDATE game_character SET gold=? WHERE id=?")) {
                var79.setLong(1, var21);
                var79.setLong(2, var1);
                var79.executeUpdate();
              }
            }

            grantLicenses(var7, var1, var9, var12);
            QuestAuxiliaryDao.grant(var7, var1, var3, var56);
            if (!var6) {
              var20 = CharacterPromotionDao.grant(var7, var1, var9);
            }

            for (QuestRulesDao.Value var73 : var56.children()) {
              if (!Set.of(
                    "ItemsToGive",
                    "ItemsToRemove",
                    "SelectableItems",
                    "LicensesToGive",
                    "LicensesToRemove",
                    "BonusExp",
                    "Gold",
                    "ExpRate",
                    "Title",
                    "TierAttackPower",
                    "UnlockBasicEquipSlots",
                    "ChangeClass"
                  )
                  .contains(var73.name())
                && meaningful(var73)) {
                throw new UnsupportedOperationException("Unimplemented quest reward: " + var73.name() + " for " + var3);
              }
            }
          }

          if (!var6) {
            try (PreparedStatement var69 = var7.prepareStatement(
                "INSERT INTO character_quest_history(character_id,quest_id,state,reward,accepted_at,completed_at,submitted_at,source,quest_type) SELECT character_id,quest_id,'COMPLETED',?,accepted_at,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,?,quest_type FROM character_quest WHERE character_id=? AND quest_id=? ON CONFLICT(character_id,quest_id) DO UPDATE SET reward=excluded.reward,completed_at=excluded.completed_at,submitted_at=excluded.submitted_at,source=excluded.source"
              )) {
              var69.setString(1, var4);
              var69.setString(2, var5 ? "quest-batch-0xC752" : "quest-submit-0x0138");
              var69.setLong(3, var1);
              var69.setString(4, var3);
              if (var69.executeUpdate() != 1) {
                throw new IllegalStateException("No active quest to archive");
              }
            }

            for (String var74 : List.of("character_quest_objective", "character_quest_counter", "character_quest")) {
              try (PreparedStatement var77 = var7.prepareStatement("DELETE FROM " + var74 + " WHERE character_id=? AND quest_id=?")) {
                var77.setLong(1, var1);
                var77.setString(2, var3);
                var77.executeUpdate();
              }
            }
          } else {
            refresh(var7, var1, var9);
          }

          var8.execute("COMMIT");
          var71 = new QuestRuntimeDao.Outcome("OK", true, List.copyOf(var16), List.copyOf(var17), var64, var11.gold(), var21, var20);
        } catch (RewardInventory.Full var45) {
          var8.execute("ROLLBACK");
          return QuestRuntimeDao.Outcome.fail("INVENTORY_FULL");
        } catch (Exception var46) {
          var8.execute("ROLLBACK");
          throw var46;
        }
      }

      return var71;
    } catch (Exception var49) {
      throw new IllegalStateException("Quest transaction failed: " + var3, var49);
    }
  }

  private static String selectReward(Connection var0, QuestRulesDao.Value var1, QuestRuntimeDao.Role var2) throws Exception {
    for (String var4 : var1.child("SelectableItems").pairs().keySet()) {
      String var7;
      try (PreparedStatement var5 = var0.prepareStatement("SELECT EquipInfo_EquipCategory FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1")) {
        var5.setString(1, var4);

        try (ResultSet var6 = var5.executeQuery()) {
          if (!var6.next()
            || var6.getString(1) != null && !var6.getString(1).isBlank() && !Arrays.asList(var2.categories().split("\\|")).contains(var6.getString(1))) {
            continue;
          }

          var7 = var4;
        }
      }

      return var7;
    }

    return "";
  }

  private static void setAccepted(Connection var0, long var1, QuestRulesDao.Rule var3) throws Exception {
    try (PreparedStatement var4 = var0.prepareStatement(
        "INSERT INTO character_quest(character_id,quest_id,state,state_num,accepted_at,source,on_notice,quest_type) VALUES(?,?,'ACCEPTED',3,CURRENT_TIMESTAMP,'quest-runtime',0,(SELECT zh FROM quest_category_zh WHERE category=?)) ON CONFLICT(character_id,quest_id) DO UPDATE SET state='ACCEPTED',state_num=3,accepted_at=CURRENT_TIMESTAMP,completed_at=NULL,source='quest-runtime'"
      )) {
      var4.setLong(1, var1);
      var4.setString(2, var3.id());
      var4.setString(3, var3.category());
      var4.executeUpdate();
    }

    if (!var3.category().equals("MAIN")
      && number(var0, "SELECT COUNT(*) FROM character_quest WHERE character_id=? AND on_notice<>0 AND state IN ('ACCEPTED','COMPLETABLE')", var1) < 8L) {
      try (PreparedStatement var11 = var0.prepareStatement(
          "UPDATE character_quest SET on_notice=1,notice_order=(SELECT COALESCE(MAX(notice_order),-1)+1 FROM character_quest WHERE character_id=?) WHERE character_id=? AND quest_id=?"
        )) {
        var11.setLong(1, var1);
        var11.setLong(2, var1);
        var11.setString(3, var3.id());
        var11.executeUpdate();
      }
    }
  }

  private static void grantLicenses(Connection var0, long var1, QuestRulesDao.Rule var3, String var4) throws Exception {
    for (Entry var6 : var3.reward(var4).child("LicensesToGive").pairs().entrySet()) {
      try (PreparedStatement var7 = var0.prepareStatement(
          "INSERT OR IGNORE INTO character_stage_license(character_id,stage_id,difficulty,oid,license_type,source) VALUES(?,?,?,(SELECT COALESCE(MAX(oid),0)+1 FROM character_stage_license),0,?)"
        )) {
        var7.setLong(1, var1);
        var7.setString(2, (String)var6.getKey());
        var7.setString(3, (String)var6.getValue());
        var7.setString(4, "quest:" + var3.id());
        var7.executeUpdate();
      }
    }

    for (String var15 : var3.reward(var4).child("LicensesToRemove").strings()) {
      try (PreparedStatement var16 = var0.prepareStatement("DELETE FROM character_stage_license WHERE character_id=? AND stage_id=?")) {
        var16.setLong(1, var1);
        var16.setString(2, var15);
        var16.executeUpdate();
      }
    }
  }

  public List<String> refresh(long var1) {
    try {
      ArrayList var22;
      try (
        Connection var3 = this.db.open();
        Statement var4 = var3.createStatement();
      ) {
        var4.execute("BEGIN IMMEDIATE");
        ArrayList var5 = new ArrayList();

        try {
          ArrayList var6 = new ArrayList();

          try (PreparedStatement var7 = var3.prepareStatement(
              "SELECT quest_id FROM character_quest WHERE character_id=? AND state IN ('ACCEPTED','COMPLETABLE')"
            )) {
            var7.setLong(1, var1);

            try (ResultSet var8 = var7.executeQuery()) {
              while (var8.next()) {
                var6.add(var8.getString(1));
              }
            }
          }

          for (String var23 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var6)) {
            QuestRulesDao.Rule var9 = QuestRulesDao.find(var3, var23);
            if (var9 != null) {
              initialize(var3, var1, var9);
              if (refresh(var3, var1, var9)) {
                var5.add(var23);
              }
            }
          }

          var4.execute("COMMIT");
          var22 = var5;
        } catch (Exception var17) {
          var4.execute("ROLLBACK");
          throw var17;
        }
      }

      return var22;
    } catch (Exception var20) {
      throw new IllegalStateException("Refresh quest conditions failed", var20);
    }
  }

  private static void initialize(Connection var0, long var1, QuestRulesDao.Rule var3) throws Exception {
    try (PreparedStatement var4 = var0.prepareStatement("INSERT OR IGNORE INTO character_quest_objective VALUES(?,?,?,?,?,?,?)")) {
      for (QuestRulesDao.Value var6 : var3.complete().child("NpcConditions").children()) {
        String var7 = var6.value("Type");
        if (!var7.isBlank() && !var7.equals("NONE")) {
          var4.setLong(1, var1);
          var4.setString(2, var3.id());
          var4.setString(3, var7.toUpperCase(Locale.ROOT));
          var4.setString(4, var6.value("Key"));
          int var8 = (int)var6.number("Value", 0L);
          var4.setInt(5, var8);
          var4.setInt(6, var8);
          var4.setString(7, String.join("|", var6.child("ApprovedStages").strings()));
          var4.addBatch();
        }
      }

      var4.executeBatch();
    }

    for (QuestRulesDao.Value var12 : var3.complete().child("StageConditions").children()) {
      QuestRulesDao.Value var13 = var12.child("value");
      String var14 = var12.value("key");
      if (var13.number("EnterCount", 0L) > 0L) {
        counter(var0, var1, var3.id(), "ENTER", var14, (int)var13.number("EnterCount", 0L));
      }

      if (var13.number("ClearCount", 0L) > 0L || truth(var13.value("ClearAllSector"))) {
        counter(var0, var1, var3.id(), "CLEAR", var14, (int)var13.number("ClearCount", 1L));
      }
    }

    if (var3.complete().number("StageEnterCount", 0L) > 0L) {
      counter(var0, var1, var3.id(), "ENTER", "*", (int)var3.complete().number("StageEnterCount", 0L));
    }
  }

  private static void counter(Connection var0, long var1, String var3, String var4, String var5, int var6) throws Exception {
    try (PreparedStatement var7 = var0.prepareStatement("INSERT OR IGNORE INTO character_quest_counter VALUES(?,?,?,?,?,?)")) {
      var7.setLong(1, var1);
      var7.setString(2, var3);
      var7.setString(3, var4);
      var7.setString(4, var5);
      var7.setInt(5, var6);
      var7.setInt(6, var6);
      var7.executeUpdate();
    }
  }

  /** The starter quest is granted after the native level requirement. Its first objective can be
   * an enemy already defeated in the SAME tutorial. Import only recorded, server-granted, eligible
   * kills in that exact run; never grant a free kill from a client clear or from somebody else's run. */
  public void reconcileStarterTutorial(long character,String quest,String run,String stage,int wireDifficulty) {
    if(run==null||stage==null||run.isBlank()||stage.isBlank())return;
    try(var c=this.db.open();var tx=c.createStatement()){
      tx.execute("BEGIN IMMEDIATE");
      try {
        var rule=QuestRulesDao.find(c,quest);
        if(rule==null||!difficulty(c,rule,wireDifficulty)){tx.execute("COMMIT");return;}
        try(var q=c.prepareStatement("UPDATE character_quest_objective AS o SET remaining_count=MIN(remaining_count,MAX(0,required_count-(SELECT COUNT(*) FROM monster_exp_death d WHERE d.character_id=o.character_id AND d.run_id=? AND d.stage_id=? AND d.npc_id=o.condition_key AND d.reason='GRANTED' AND d.amount>0))) WHERE character_id=? AND quest_id=? AND condition_type='ID' AND instr('|'||approved_stages||'|','|'||?||'|')>0 AND EXISTS(SELECT 1 FROM game_character ch JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id JOIN character_quest cq ON cq.character_id=ch.id AND cq.quest_id=ci.DefaultQuest WHERE ch.id=o.character_id AND ci.DefaultQuest=o.quest_id AND cq.state IN ('ACCEPTED','COMPLETABLE'))")){
          q.setString(1,run);q.setString(2,stage);q.setLong(3,character);q.setString(4,quest);q.setString(5,stage);q.executeUpdate();
        }
        refresh(c,character,rule);tx.execute("COMMIT");
      }catch(Exception e){tx.execute("ROLLBACK");throw e;}
    }catch(Exception e){throw new IllegalStateException("Could not reconcile real starter tutorial progress",e);}
  }

  public void stageEvent(long var1, String var3, int var4, boolean var5) {
    try {
      try (
        Connection var6 = this.db.open();
        Statement var7 = var6.createStatement();
      ) {
        var7.execute("BEGIN IMMEDIATE");

        try {
          ArrayList var8 = new ArrayList();

          try (PreparedStatement var9 = var6.prepareStatement("SELECT quest_id FROM character_quest WHERE character_id=? AND state='ACCEPTED'")) {
            var9.setLong(1, var1);

            try (ResultSet var10 = var9.executeQuery()) {
              while (var10.next()) {
                var8.add(var10.getString(1));
              }
            }
          }

          for (String var28 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var8)) {
            QuestRulesDao.Rule var11 = QuestRulesDao.find(var6, var28);
            if (var11 != null && difficulty(var6, var11, var4)) {
              initialize(var6, var1, var11);

              try (PreparedStatement var12 = var6.prepareStatement(
                  "UPDATE character_quest_counter SET remaining_count=MAX(0,remaining_count-1) WHERE character_id=? AND quest_id=? AND kind=? AND target IN (?,?)"
                )) {
                var12.setLong(1, var1);
                var12.setString(2, var28);
                var12.setString(3, var5 ? "CLEAR" : "ENTER");
                var12.setString(4, var3);
                var12.setString(5, "*");
                var12.executeUpdate();
              }

              refresh(var6, var1, var11);
            }
          }

          var7.execute("COMMIT");
        } catch (Exception var23) {
          var7.execute("ROLLBACK");
          throw var23;
        }
      }
    } catch (Exception var26) {
      throw new IllegalStateException("Record quest stage event failed", var26);
    }
  }

  public boolean allowsDifficulty(String var1, int var2) {
    try {
      boolean var5;
      try (Connection var3 = this.db.open()) {
        QuestRulesDao.Rule var4 = QuestRulesDao.find(var3, var1);
        var5 = var4 != null && difficulty(var3, var4, var2);
      }

      return var5;
    } catch (Exception var8) {
      throw new IllegalStateException("Read quest minimum difficulty failed", var8);
    }
  }

  private static boolean difficulty(Connection var0, QuestRulesDao.Rule var1, int var2) throws Exception {
    String var3 = var1.complete().value("MinimumDifficulty");
    if (var3.isBlank()) {
      return true;
    } else {
      boolean var6;
      try (PreparedStatement var4 = var0.prepareStatement("SELECT wire_value FROM stage_difficulty_enum WHERE name=?")) {
        var4.setString(1, var3);

        try (ResultSet var5 = var4.executeQuery()) {
          var6 = var5.next() && var2 >= var5.getInt(1);
        }
      }

      return var6;
    }
  }

  private static boolean refresh(Connection var0, long var1, QuestRulesDao.Rule var3) throws Exception {
    boolean var4 = ready(var0, var1, var3);

    boolean var7;
    try (PreparedStatement var5 = var0.prepareStatement(
        "UPDATE character_quest SET state=?,state_num=?,updated_at=CURRENT_TIMESTAMP WHERE character_id=? AND quest_id=? AND state IN ('ACCEPTED','COMPLETABLE') AND state<>?"
      )) {
      String var6 = var4 ? "COMPLETABLE" : "ACCEPTED";
      var5.setString(1, var6);
      var5.setInt(2, var4 ? 1 : 3);
      var5.setLong(3, var1);
      var5.setString(4, var3.id());
      var5.setString(5, var6);
      var7 = var5.executeUpdate() > 0;
    }

    return var7;
  }

  private static boolean ready(Connection var0, long var1, QuestRulesDao.Rule var3) throws Exception {
    List var4 = var3.complete().child("Classes").strings();
    if (!var4.isEmpty() && !var4.contains(role(var0, var1).classCode())) {
      return false;
    } else if (number(var0, "SELECT COUNT(*) FROM character_quest_objective WHERE character_id=? AND quest_id=? AND remaining_count>0", var1, var3.id()) > 0L) {
      return false;
    } else if (number(var0, "SELECT COUNT(*) FROM character_quest_counter WHERE character_id=? AND quest_id=? AND remaining_count>0", var1, var3.id()) > 0L) {
      return false;
    } else {
      for (Entry var6 : var3.complete().child("Items").pairs().entrySet()) {
        if (RewardInventory.count(var0, var1, (String)var6.getKey()) < Long.parseLong((String)var6.getValue())) {
          return false;
        }
      }

      for (QuestRulesDao.Value var11 : var3.complete().children()) {
        if (!Set.of("MinimumDifficulty", "Classes", "Items", "NpcConditions", "StageConditions", "StageEnterCount", "IsAllowExpirableItems")
            .contains(var11.name())
          && meaningful(var11)) {
          return false;
        }
      }

      for (QuestRulesDao.Value var12 : var3.complete().child("StageConditions").children()) {
        for (QuestRulesDao.Value var8 : var12.child("value").children()) {
          if (!Set.of("EnterCount", "ClearCount", "ClearAllSector").contains(var8.name()) && meaningful(var8)) {
            return false;
          }
        }
      }

      return true;
    }
  }

  public boolean giveUp(long var1, String var3) {
    try {
      int var23;
      try (
        Connection var4 = this.db.open();
        Statement var5 = var4.createStatement();
      ) {
        var5.execute("BEGIN IMMEDIATE");

        try {
          QuestRulesDao.Rule var6 = QuestRulesDao.find(var4, var3);
          if (var6 != null && !truth(var6.root().value("CannotGiveUp")) && !truth(var6.root().value("UnableToGiveUp"))) {
            try (PreparedStatement var8 = var4.prepareStatement(
                "UPDATE character_quest SET state='AVAILABLE',state_num=NULL,on_notice=0,notice_order=NULL,updated_at=CURRENT_TIMESTAMP WHERE character_id=? AND quest_id=? AND state IN ('ACCEPTED','COMPLETABLE')"
              )) {
              var8.setLong(1, var1);
              var8.setString(2, var3);
              var23 = var8.executeUpdate();
            }

            if (var23 > 0) {
              for (String var9 : List.of("character_quest_objective", "character_quest_counter")) {
                try (PreparedStatement var10 = var4.prepareStatement("DELETE FROM " + var9 + " WHERE character_id=? AND quest_id=?")) {
                  var10.setLong(1, var1);
                  var10.setString(2, var3);
                  var10.executeUpdate();
                }
              }
            }

            var5.execute("COMMIT");
            return var23 > 0;
          }

          var5.execute("ROLLBACK");
          var23 = 0;
        } catch (Exception var19) {
          var5.execute("ROLLBACK");
          throw var19;
        }
      }

      return var23 != 0;
    } catch (Exception var22) {
      throw new IllegalStateException("Give up quest failed", var22);
    }
  }

  private static String state(Connection var0, long var1, String var3) throws Exception {
    String var6;
    try (PreparedStatement var4 = var0.prepareStatement("SELECT state FROM character_quest WHERE character_id=? AND quest_id=?")) {
      var4.setLong(1, var1);
      var4.setString(2, var3);

      try (ResultSet var5 = var4.executeQuery()) {
        var6 = var5.next() ? var5.getString(1) : "";
      }
    }

    return var6;
  }

  private static int setting(Connection var0, String var1) throws Exception {
    int var4;
    try (PreparedStatement var2 = var0.prepareStatement("SELECT value FROM gameplay_setting WHERE key=?")) {
      var2.setString(1, var1);

      try (ResultSet var3 = var2.executeQuery()) {
        if (!var3.next()) {
          throw new IllegalStateException("Missing " + var1);
        }

        var4 = Integer.parseInt(var3.getString(1));
      }
    }

    return var4;
  }

  private static long number(Connection var0, String var1, Object... var2) throws Exception {
    long var5;
    try (PreparedStatement var3 = var0.prepareStatement(var1)) {
      for (int var4 = 0; var4 < var2.length; var4++) {
        var3.setObject(var4 + 1, var2[var4]);
      }

      try (ResultSet var11 = var3.executeQuery()) {
        var5 = var11.next() ? var11.getLong(1) : 0L;
      }
    }

    return var5;
  }

  private static boolean truth(String var0) {
    return var0.equalsIgnoreCase("true") || var0.equals("1");
  }

  private static boolean meaningful(QuestRulesDao.Value var0) {
    return !var0.children().isEmpty() || !Set.of("", "0", "false", "NONE", "(0, 0)", "(0,0)").contains(var0.text());
  }

  public static record Outcome(
    String code,
    boolean changed,
    List<FeatureDb.InventoryChange> items,
    List<RewardInventory.Removed> removed,
    CharacterProgressionDao.Change progression,
    long oldGold,
    long gold,
    CharacterPromotionDao.Change promotion
  ) {
    public boolean ok() {
      return this.code.equals("OK");
    }

    static QuestRuntimeDao.Outcome fail(String var0) {
      return new QuestRuntimeDao.Outcome(var0, false, List.of(), List.of(), null, 0L, 0L, null);
    }
  }

  private static record Role(int level, String classCode, String categories, long gold) {
  }
}
