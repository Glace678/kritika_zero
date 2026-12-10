package org.jfzr.data.dao;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.Map.Entry;
import java.util.random.RandomGenerator;
import org.jfzr.data.Database;
import org.jfzr.balance.SoloLootPolicy;
import org.jfzr.feature.FeatureDb;
import org.jfzr.protocol.NpcClassifier;

public final class MonsterLootDao {
  public static final int SERIAL_BASE = 1610612736;
  private final Database db;
  private final SoloLootPolicy soloLoot = new SoloLootPolicy();
  private final RandomGenerator random;

  public MonsterLootDao(Database var1) {
    this(var1, new SecureRandom());
  }

  public MonsterLootDao(Database var1, RandomGenerator var2) {
    this.db = var1;
    this.random = var2;
  }

  public List<MonsterLootDao.Ground> ground(long var1, String var3, String var4) {
    if (var3 != null && var4 != null) {
      try {
        List var18;
        try (
          Connection var5 = this.db.open();
          PreparedStatement var6 = var5.prepareStatement(
            "SELECT id FROM monster_ground_loot WHERE character_id=? AND run_id=? AND sector_id=? AND state='GROUND' ORDER BY id"
          );
        ) {
          var6.setLong(1, var1);
          var6.setString(2, var3);
          var6.setString(3, var4);
          ArrayList var7 = new ArrayList();

          try (ResultSet var8 = var6.executeQuery()) {
            while (var8.next()) {
              var7.add(load(var5, var8.getLong(1)));
            }
          }

          var18 = List.copyOf(var7);
        }

        return var18;
      } catch (Exception var17) {
        throw new IllegalStateException("Restore current-sector ground loot failed", var17);
      }
    } else {
      return List.of();
    }
  }

  public List<MonsterLootDao.Ground> death(
    long var1, String var3, String var4, String var5, String var6, int var7, String var8, float var9, float var10, float var11
  ) {
    if (var1 > 0L && var3 != null && !var3.isBlank() && var6 != null && NpcClassifier.kindOf(var8) == NpcClassifier.Kind.HOSTILE) {
      try {
        List var74;
        try (
          Connection var12 = this.db.open();
          Statement var13 = var12.createStatement();
        ) {
          var13.execute("PRAGMA busy_timeout=5000");
          var13.execute("BEGIN IMMEDIATE");

          try {
            try (PreparedStatement var14 = var12.prepareStatement(
                "SELECT 1 FROM monster_loot_death WHERE character_id=? AND run_id=? AND sector_id=? AND npc_serial=?"
              )) {
              identity(var14, var1, var3, var6, var7);

              try (ResultSet var15 = var14.executeQuery()) {
                if (var15.next()) {
                  var13.execute("COMMIT");
                  return List.of();
                }
              }
            }

            QuestRulesDao.Value var62 = npcDefinition(var12, var8, new LinkedHashSet<>());
            if (var62.empty()) {
              throw new IllegalArgumentException("Missing NPC drop definition: " + var8);
            }

            ArrayList var63 = new ArrayList();
            String var64 = var62.value("Rank");
            if (var64.isBlank()) {
              var64 = "NORMAL";
            }

            int var17 = (int)var62.number("Level", 0L);

            String var18;
            String var19;
            try (PreparedStatement var20 = var12.prepareStatement(
                "SELECT Level,ItemDropRule_Id,ItemDropRule_EquipableItemLevelRange FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1"
              )) {
              var20.setString(1, var4);

              try (ResultSet var21 = var20.executeQuery()) {
                if (!var21.next()) {
                  throw new IllegalArgumentException("Missing drop stage");
                }

                if (var17 <= 0) {
                  var17 = Math.max(1, var21.getInt(1) + (int)var62.number("DeltaLevel", 0L));
                }

                var18 = var21.getString(2);
                var19 = var21.getString(3);
              }
            }

            int var65;
            try (PreparedStatement var66 = var12.prepareStatement("SELECT wire_rank FROM monster_loot_rank WHERE rank=?")) {
              var66.setString(1, var64);

              try (ResultSet var22 = var66.executeQuery()) {
                if (!var22.next()) {
                  throw new IllegalArgumentException("Missing native NPC rank");
                }

                var65 = var22.getInt(1);
              }
            }

            if (!var62.value("DropItemWhenDie").equalsIgnoreCase("false")) {
              QuestRulesDao.Value var67 = definition(var12, "monster_loot_npc", "npc_id", var8);
              if (var67.empty()) {
                var67 = var62;
              }

              QuestRulesDao.Value var70 = var67.child("ItemDropInfo");

              for (QuestRulesDao.Value var24 : var67.child("ItemDropInfoByStageDifficulty").children()) {
                if (Arrays.asList(var24.value("DifficultyRange").split("[|, ]+")).contains(var5)) {
                  var70 = var24;
                }
              }

              if (var70.value("DropByType").equals("BY_NPC_ITEM_LIST")) {
                this.npcList(var12, var70, var63, var17, var62);
                this.categoryDrops(var12, var67.child("CategoryDropInfoIds").strings(), var63, var4, var17, var62);
              } else {
                if (!var70.value("DropByType").isBlank()) {
                  throw new UnsupportedOperationException("Unverified NPC drop policy: " + var70.value("DropByType"));
                }

                QuestRulesDao.Value var72;
                try (PreparedStatement var75 = var12.prepareStatement(
                    "SELECT definition_xml FROM monster_loot_rule WHERE rule_id=? AND difficulty=? AND rank=?"
                  )) {
                  var75.setString(1, var18);
                  var75.setString(2, var5);
                  var75.setString(3, var64);

                  try (ResultSet var25 = var75.executeQuery()) {
                    if (!var25.next()) {
                      throw new IllegalArgumentException("Missing enabled CN loot rule: " + var18 + "/" + var5 + "/" + var64);
                    }

                    var72 = QuestRulesDao.parse(var25.getString(1));
                  }
                }

                this.randomDrops(var12, var72.child("RandomDropInfo"), var63, var4, var17, var19, var62);
                this.sureDrops(var12, var72.child("SurelyDropInfo"), var63, var4, var17, var19, var62);
                LinkedHashSet var76 = new LinkedHashSet<>(var72.child("CategoryDropInfoIds").strings());
                var76.addAll(var67.child("CategoryDropInfoIds").strings());
                this.categoryDrops(var12, var76, var63, var4, var17, var62);
              }
            }

            if(db.solo().enabled() && !var62.value("DropItemWhenDie").equalsIgnoreCase("false"))
              tuneGround(var12,var1,var17,var64,var5,var63);

            QuestRuntimeDao.appendCollectibles(var12,var1,var3,var6,var4,var5,var8,var64,var63,random);

            try (PreparedStatement var68 = var12.prepareStatement("INSERT INTO monster_loot_death VALUES(?,?,?,?,?)")) {
              identity(var68, var1, var3, var6, var7);
              var68.setString(5, var8);
              var68.executeUpdate();
            }

            ArrayList var69 = new ArrayList();
            int var71 = 0;

            for (MonsterLootDao.Item var77 : (java.lang.Iterable<MonsterLootDao.Item>)(java.lang.Iterable<?>)(var63)) {
              if (var77.count() > 0 && (!var77.id().equals("Gold") || var77.gold() > 0L)) {
                long var78;
                try (PreparedStatement var27 = var12.prepareStatement(
                    "INSERT INTO monster_ground_loot(character_id,run_id,sector_id,npc_serial,ordinal,item_id,quantity,gold,grade,status_xml,x,y,z,npc_rank,enhance_level) VALUES(?,?,?,?,?,?,?,?,?,'',?,?,?,?,?)",
                    1
                  )) {
                  identity(var27, var1, var3, var6, var7);
                  var27.setInt(5, var71++);
                  var27.setString(6, var77.id());
                  var27.setInt(7, var77.count());
                  var27.setLong(8, var77.gold());
                  var27.setString(9, var77.grade());
                  var27.setFloat(10, var9);
                  var27.setFloat(11, var10);
                  var27.setFloat(12, var11);
                  var27.setInt(13, var65);
                  var27.setInt(14, var77.enhanceLevel());
                  var27.executeUpdate();

                  try (ResultSet var28 = var27.getGeneratedKeys()) {
                    if (!var28.next()) {
                      throw new IllegalStateException("Missing loot identity");
                    }

                    var78 = var28.getLong(1);
                  }
                }

                for (Entry var81 : var77.status().entrySet()) {
                  try (PreparedStatement var29 = var12.prepareStatement("INSERT INTO monster_ground_status VALUES(?,?,?)")) {
                    var29.setLong(1, var78);
                    var29.setString(2, (String)var81.getKey());
                    var29.setDouble(3, (Double)var81.getValue());
                    var29.executeUpdate();
                  }
                }

                MonsterLootDao.Ground var80 = new MonsterLootDao.Ground(var78, var1, var3, var6, var7, var77, var9, var10, var11, var65, "GROUND");
                var80.serial();
                var69.add(var80);
              }
            }

            var13.execute("COMMIT");
            var74 = List.copyOf(var69);
          } catch (Exception var58) {
            var13.execute("ROLLBACK");
            throw var58;
          }
        }

        return var74;
      } catch (Exception var61) {
        throw new IllegalStateException("Generate configured monster loot failed: " + var4 + "/" + var8, var61);
      }
    } else {
      return List.of();
    }
  }

  private void tuneGround(Connection c,long role,int stage,String rank,String difficulty,List<Item> drops)throws Exception {
    boolean boss="BOSS".equalsIgnoreCase(rank); int d=SoloLootPolicy.difficulty(difficulty);
    // Only trim ordinary generated low-grade clutter. Keep every native fixed/quest/gold drop.
    for(var it=drops.iterator();it.hasNext();){Item item=it.next();
      if(("LOW".equals(item.grade())||"MIDDLE".equals(item.grade())) && random.nextInt(100)<65 && soloLoot.template(c,item.id()))it.remove();
    }
    if(!boss)return;
    var tuning=db.solo().world();int misses=SoloLootPolicy.misses(c,role);
    var owner=SoloLootPolicy.owner(c,role);
    boolean natural=false;
    for(var item:drops)if(SoloLootPolicy.premium(item.grade()) && soloLoot.nativeWearable(c,owner,item.id())){natural=true;break;}
    var gear=soloLoot.pick(c,owner,stage,SoloLootPolicy.ticket(random,tuning,d,0,natural?0:misses,true),random);
    if(gear!=null)drops.add(new Item(gear.id(),1,0,gear.grade(),gear.stats()));
    SoloLootPolicy.record(c,role,misses,natural||(gear!=null&&gear.wearable()&&SoloLootPolicy.premium(gear.grade())),tuning.pityLimit());
    if(random.nextInt(100)<20+d*8)drops.add(specific(c,org.jfzr.balance.EnhanceService.MATERIAL,1));
    if(random.nextInt(100)<18+d*5)drops.add(specific(c,"ep_1_manapotion_1",1));
  }

  public MonsterLootDao.Claim claim(long var1, String var3, String var4, int var5) {
    if (var5 <= 1610612736) {
      return new MonsterLootDao.Claim(2, false, null, List.of(), 0L, 0L);
    } else {
      try {
        MonsterLootDao.Claim var38;
        try (
          Connection var6 = this.db.open();
          Statement var7 = var6.createStatement();
        ) {
          var7.execute("PRAGMA busy_timeout=5000");
          var7.execute("BEGIN IMMEDIATE");

          try {
            MonsterLootDao.Ground var8 = load(var6, (long)(var5 - 1610612736));
            long var9 = gold(var6, var1);
            if (var8 != null && var8.character() == var1 && var8.run().equals(var3) && var8.sector().equals(var4)) {
              if (var8.state().equals("PICKED")) {
                var7.execute("COMMIT");
                return new MonsterLootDao.Claim(0, true, var8, List.of(), var9, var9);
              }

              if (!var8.state().equals("GROUND")) {
                var7.execute("COMMIT");
                return new MonsterLootDao.Claim(2, false, var8, List.of(), var9, var9);
              }

              long var12 = var9;
              List var11;
              if (var8.item().id().equals("Gold")) {
                var11 = List.of();
                var12 = Math.addExact(var9, var8.item().gold());

                try (PreparedStatement var39 = var6.prepareStatement("UPDATE game_character SET gold=? WHERE id=?")) {
                  var39.setLong(1, var12);
                  var39.setLong(2, var1);
                  if (var39.executeUpdate() != 1) {
                    throw new IllegalArgumentException("Missing pickup owner");
                  }
                }
              } else {
                try {
                  var11 = RewardInventory.give(var6, var1, var8.item().id(), var8.item().count());
                } catch (RewardInventory.Full var30) {
                  var7.execute("ROLLBACK");
                  return new MonsterLootDao.Claim(3, false, var8, List.of(), var9, var9);
                }

                for (FeatureDb.InventoryChange var42 : (java.lang.Iterable<FeatureDb.InventoryChange>)(java.lang.Iterable<?>)(var11)) {
                  if (!var8.item().grade().isBlank()) {
                    try (PreparedStatement var16 = var6.prepareStatement("UPDATE character_inventory SET grade=?,enhance_level=? WHERE character_id=? AND id=?")) {
                      var16.setString(1, var8.item().grade());
                      var16.setInt(2, var8.item().enhanceLevel());
                      var16.setLong(3, var1);
                      var16.setLong(4, var42.item().id());
                      var16.executeUpdate();
                    }
                  }

                  for (Entry var17 : var8.item().status().entrySet()) {
                    try (PreparedStatement var18 = var6.prepareStatement(
                        "INSERT OR REPLACE INTO equipment_instance_status(instance_id,kind,status_key,value,source) VALUES(?,'STATUS',?,?,'monster-loot')"
                      )) {
                      var18.setLong(1, var42.item().id());
                      var18.setString(2, (String)var17.getKey());
                      var18.setDouble(3, (Double)var17.getValue());
                      var18.executeUpdate();
                    }
                  }
                }
              }

              try (PreparedStatement var40 = var6.prepareStatement("UPDATE monster_ground_loot SET state='PICKED',inventory_id=? WHERE id=? AND state='GROUND'")) {
                if (var11.isEmpty()) {
                  var40.setNull(1, 4);
                } else {
                  var40.setLong(1, ((FeatureDb.InventoryChange)var11.getFirst()).item().id());
                }

                var40.setLong(2, var8.id());
                if (var40.executeUpdate() != 1) {
                  throw new IllegalStateException("Concurrent ground transfer");
                }
              }

              if(!var11.isEmpty())QuestRuntimeDao.refreshInventoryItem(var6,var1,var8.item().id());
              var7.execute("COMMIT");
              return new MonsterLootDao.Claim(0, false, var8, List.copyOf(var11), var9, var12);
            }

            var7.execute("COMMIT");
            var38 = new MonsterLootDao.Claim(2, false, null, List.of(), var9, var9);
          } catch (Exception var32) {
            var7.execute("ROLLBACK");
            throw var32;
          }
        }

        return var38;
      } catch (Exception var35) {
        throw new IllegalStateException("Claim monster ground loot failed", var35);
      }
    }
  }

  private void npcList(Connection var1, QuestRulesDao.Value var2, List<MonsterLootDao.Item> var3, int var4, QuestRulesDao.Value var5) throws Exception {
    List<QuestRulesDao.Value> var6 = var2.child("Items").children().stream().filter(var0 -> !var0.value("Id").isBlank()).toList();
    ArrayList var7 = new ArrayList();
    var7.add(number(var2.value("DropNothingProbability"), 0.0));
    var6.forEach(var1x -> var7.add(number(var1x.value("Probability"), 0.0)));
    int var8 = this.drawCount(number(var2.value("ItemDropCount"), 1.0));

    for (int var9 = 0; var9 < var8; var9++) {
      int var10 = this.choose(var7);
      if (var10 != 0) {
        QuestRulesDao.Value var11 = (QuestRulesDao.Value)var6.get(var10 - 1);
        String var12 = var11.value("Id");
        if (!var12.equals("DropNothing")) {
          var3.add(
            var12.equals("Gold")
              ? this.gold(var1, QuestRulesDao.EMPTY, var4, var5)
              : this.enhance(var1, specific(var1, var12, this.between(var11.value("DropCount"), 1)), var11.value("RandomEnhanceInfoId"))
          );
        }
      }
    }
  }

  private void categoryDrops(Connection var1, Collection<String> var2, List<MonsterLootDao.Item> var3, String var4, int var5, QuestRulesDao.Value var6) throws Exception {
    for (String var8 : var2) {
      QuestRulesDao.Value var9 = definition(var1, "monster_loot_category", "category_id", var8);
      if (var9.empty()) {
        throw new IllegalArgumentException("Missing active CN category drop: " + var8);
      }

      double var10 = number(var9.value("DropProbability"), 0.0);
      double var12 = number(var9.value("DropCount"), 0.0);
      if (!Double.isFinite(var10) || var10 < 0.0) {
        throw new IllegalArgumentException("Invalid category drop percent: " + var8);
      }

      if (var10 != 0.0 && var12 != 0.0 && !(this.random.nextDouble() * 100.0 >= var10)) {
        List<QuestRulesDao.Value> var14 = var9.child("DropInfos").children();
        ArrayList var15 = new ArrayList();
        var15.add(number(var9.child("Gold").value("Probability"), 0.0));
        var14.forEach(var1x -> var15.add(number(var1x.value("Probability"), 0.0)));
        int var16 = 0;

        for (int var17 = this.drawCount(var12); var16 < var17; var16++) {
          int var18 = this.choose(var15);
          if (var18 == 0) {
            int var21 = 0;

            for (int var22 = this.between(var9.child("Gold").value("DropCount"), 0); var21 < var22; var21++) {
              var3.add(this.gold(var1, var9.child("Gold"), var5, var6));
            }
          } else {
            int var19 = var3.size();
            QuestRulesDao.Value var20 = (QuestRulesDao.Value)var14.get(var18 - 1);
            this.addSpecific(var1, var20, var3, var4, var5);
            if (var3.size() > var19 && var20.value("RandomEnhanceInfoId").isBlank()) {
              var3.set(var19, this.enhance(var1, (MonsterLootDao.Item)var3.get(var19), var9.value("RandomEnhanceInfoId")));
            }
          }
        }
      }
    }
  }

  private void randomDrops(
    Connection var1, QuestRulesDao.Value var2, List<MonsterLootDao.Item> var3, String var4, int var5, String var6, QuestRulesDao.Value var7
  ) throws Exception {
    List<QuestRulesDao.Value> var8 = var2.child("DropInfos").children();
    ArrayList var9 = new ArrayList();
    var9.add(number(var2.value("DropNothingProbability"), 0.0));
    var9.add(number(var2.child("Gold").value("Probability"), 0.0));
    var9.add(number(var2.child("Equipable").value("Probability"), 0.0));
    var8.forEach(var1x -> var9.add(number(var1x.value("Probability"), 0.0)));
    int var10 = this.drawCount(number(var2.value("DropCount"), 0.0));

    for (int var11 = 0; var11 < var10; var11++) {
      int var12 = this.choose(var9);
      if (var12 != 0) {
        if (var12 == 1) {
          int var13 = 0;

          for (int var14 = this.between(var2.child("Gold").value("DropCount"), 1); var13 < var14; var13++) {
            var3.add(this.gold(var1, var2.child("Gold"), var5, var7));
          }
        } else if (var12 == 2) {
          var3.add(this.equipment(var1, var2.child("Equipable"), var6));
        } else {
          this.addSpecific(var1, (QuestRulesDao.Value)var8.get(var12 - 3), var3, var4, var5);
        }
      }
    }
  }

  private void sureDrops(
    Connection var1, QuestRulesDao.Value var2, List<MonsterLootDao.Item> var3, String var4, int var5, String var6, QuestRulesDao.Value var7
  ) throws Exception {
    int var8 = 0;

    for (int var9 = this.between(var2.child("Gold").value("DropCount"), 0); var8 < var9; var8++) {
      var3.add(this.gold(var1, var2.child("Gold"), var5, var7));
    }

    var8 = 0;

    for (int var14 = this.between(var2.child("Equipable").value("DropCount"), 0); var8 < var14; var8++) {
      var3.add(this.equipment(var1, var2.child("Equipable"), var6));
    }

    QuestRulesDao.Value var13 = var2.child("Specific");
    List<QuestRulesDao.Value> var15 = var13.child("DropInfos").children();
    int var10 = var15.isEmpty() ? 0 : this.between(var13.value("DropCount"), 0);

    for (int var11 = 0; var11 < var10; var11++) {
      this.addSpecific(
        var1, (QuestRulesDao.Value)var15.get(this.choose(var15.stream().map(var0 -> number(var0.value("Probability"), 0.0)).toList())), var3, var4, var5
      );
    }
  }

  private void addSpecific(Connection var1, QuestRulesDao.Value var2, List<MonsterLootDao.Item> var3, String var4, int var5) throws Exception {
    QuestRulesDao.Value var6 = var2.child("DropCondition");
    List var7 = var6.child("StageIds").strings();
    String var8 = var6.value("StageIds");
    if ((var7.isEmpty() || var7.contains(var4)) && (var8.isBlank() || Arrays.asList(var8.split("[|,]")).contains(var4))) {
      String var9 = var6.value("StageLevelRange");
      if (!var9.isBlank()) {
        int[] var10 = range(var9);
        if (var5 < var10[0] || var5 > var10[1]) {
          return;
        }
      }

      String var11 = var2.value("Id");
      if (var11.isBlank()) {
        var11 = var2.value("ItemId");
      }

      if (!var11.equals("DropNothing")) {
        var3.add(this.enhance(var1, specific(var1, var11, this.between(var2.value("DropCount"), 1)), var2.value("RandomEnhanceInfoId")));
      }
    }
  }

  private MonsterLootDao.Item gold(Connection var1, QuestRulesDao.Value var2, int var3, QuestRulesDao.Value var4) throws Exception {
    long var5;
    if (!var2.value("AmountRange").isBlank()) {
      var5 = (long)this.between(var2.value("AmountRange"), 0);
    } else {
      HashMap var7 = new HashMap();

      try (
        Statement var8 = var1.createStatement();
        ResultSet var9 = var8.executeQuery("SELECT key,value FROM monster_loot_gold");
      ) {
        while (var9.next()) {
          var7.put(var9.getString(1), var9.getDouble(2));
        }
      }

      String var19 = var4.value("ClassType");
      String var20 = var4.value("Rank");
      double var10 = (required(var7, "Basis") + required(var7, "Increment") * (double)(var3 - 1)) * required(var7, var19);

      String var12 = switch (var20) {
        case "ELITE" -> "EliteRate";
        case "CHAMPION" -> "ChampionRate";
        case "NAMED" -> "NamedRate";
        case "BOSS" -> "BossRate";
        default -> null;
      };
      if (var12 != null) {
        var10 *= required(var7, var12);
      }

      String var13 = var4.child("AbsoulteStatusValue").pairs().get("Gold");
      if (var13 != null) {
        var10 = number(var13, 0.0);
      }

      var10 *= number(var4.child("IncreaseStatusRate").pairs().get("Gold"), 1.0);
      var5 = (long)var10;
    }

    if (var5 >= 0L && var5 <= 2147483647L) {
      return new MonsterLootDao.Item("Gold", 1, var5, "LOW", Map.of());
    } else {
      throw new IllegalArgumentException("Drop gold outside native int32");
    }
  }

  private MonsterLootDao.Item equipment(Connection var1, QuestRulesDao.Value var2, String var3) throws Exception {
    List<QuestRulesDao.Value> var4 = var2.child("EquipPartProbabilities").children();
    List<QuestRulesDao.Value> var5 = var2.child("GradeProbability").children();
    String var6 = ((QuestRulesDao.Value)var4.get(this.choose(var4.stream().map(var0 -> number(var0.value("Probability"), 0.0)).toList()))).value("EquipPart");
    String var7 = ((QuestRulesDao.Value)var5.get(this.choose(var5.stream().map(var0 -> number(var0.value("Probability"), 0.0)).toList()))).value("ItemGrade");
    QuestRulesDao.Value var8 = var2.child("CreateTypeProbabilities");
    boolean var9 = this.choose(List.of(number(var8.value("RandomType"), 0.0), number(var8.value("UniqueType"), 0.0))) == 0;
    int[] var10 = range(var2.value("LevelRange").isBlank() ? var3 : var2.value("LevelRange"));
    ArrayList var11 = new ArrayList();
    String var12 = var9
      ? "SELECT Id FROM ItemInfo WHERE src_file='Item/Equipment_Random.xml' AND EquipInfo_EquipPart=? AND CAST(ItemLevel AS INTEGER) BETWEEN ? AND ? ORDER BY row_id"
      : "SELECT DISTINCT Id FROM ItemInfo WHERE EquipInfo_EquipPart=? AND CAST(ItemLevel AS INTEGER) BETWEEN ? AND ? AND Grade=? AND COALESCE(lower(NoDropFromNpc),'false') NOT IN ('true','1') AND COALESCE(lower(EquipInfo_IsTemplateItem),'false') NOT IN ('true','1') ORDER BY Id";

    try (PreparedStatement var13 = var1.prepareStatement(var12)) {
      var13.setString(1, var6);
      var13.setInt(2, var10[0]);
      var13.setInt(3, var10[1]);
      if (!var9) {
        var13.setString(4, var7);
      }

      try (ResultSet var14 = var13.executeQuery()) {
        while (var14.next()) {
          var11.add(var14.getString(1));
        }
      }
    }

    if (var11.isEmpty()) {
      throw new IllegalArgumentException("No DB equipment for " + var6 + "/" + var7 + "/" + Arrays.toString(var10));
    } else {
      String var27 = (String)var11.get(this.random.nextInt(var11.size()));
      TreeMap var28 = new TreeMap();
      if (var9) {
        try (PreparedStatement var15 = var1.prepareStatement(
            "SELECT t.status_key,t.weight,l.factor FROM stage_settlement_template_status t JOIN ItemInfo i ON i.Id=t.item_id AND i.src_file='Item/Equipment_Random.xml' JOIN ItemGrade g ON g.Id=? AND g.src_file='Item/ItemGrade.xml' LEFT JOIN equipment_level_status l ON l.status_key=t.status_key AND l.level=CAST(i.ItemLevel AS INTEGER)+CAST(g.BonusItemLevel AS INTEGER) WHERE t.item_id=?"
          )) {
          var15.setString(1, var7);
          var15.setString(2, var27);

          try (ResultSet var16 = var15.executeQuery()) {
            while (var16.next()) {
              double var17 = var16.getDouble(3);
              if (var16.wasNull()) {
                throw new IllegalArgumentException("Missing template equipment factor");
              }

              var28.put(var16.getString(1), var16.getDouble(2) * var17);
            }
          }
        }
      }

      return this.enhance(var1, new MonsterLootDao.Item(var27, 1, 0L, var7, Map.copyOf(var28)), var2.value("RandomEnhanceInfoId"));
    }
  }

  private MonsterLootDao.Item enhance(Connection var1, MonsterLootDao.Item var2, String var3) throws Exception {
    if (var3 != null && !var3.isBlank() && !var2.id().equals("Gold")) {
      ArrayList var4 = new ArrayList();
      ArrayList var5 = new ArrayList();

      try (PreparedStatement var6 = var1.prepareStatement(
          "SELECT p.EnhanceLevel,p.Probability FROM RandomEnhanceInfo i JOIN EnhanceProbability p ON p._parent_table='RandomEnhanceInfo' AND p._parent_row_id=CAST(i.row_id AS TEXT) WHERE i.Id=? ORDER BY CAST(p._ordinal AS INTEGER),p.row_id"
        )) {
        var6.setString(1, var3);

        try (ResultSet var7 = var6.executeQuery()) {
          while (var7.next()) {
            var4.add(var7.getInt(1));
            var5.add(number(var7.getString(2), 0.0));
          }
        }
      }

      if (var4.isEmpty()) {
        throw new IllegalArgumentException("Missing random enhancement distribution: " + var3);
      } else {
        int var14 = (Integer)var4.get(this.choose(var5));
        if (var14 < 0) {
          throw new IllegalArgumentException("Negative random enhancement level");
        } else {
          return new MonsterLootDao.Item(var2.id(), var2.count(), var2.gold(), var2.grade(), var2.status(), var14);
        }
      }
    } else {
      return var2;
    }
  }

  private static MonsterLootDao.Item specific(Connection var0, String var1, int var2) throws Exception {
    MonsterLootDao.Item var5;
    try (PreparedStatement var3 = var0.prepareStatement("SELECT Grade FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1")) {
      var3.setString(1, var1);

      try (ResultSet var4 = var3.executeQuery()) {
        if (!var4.next()) {
          throw new IllegalArgumentException("Unknown loot item: " + var1);
        }

        var5 = new MonsterLootDao.Item(var1, var2, 0L, Objects.requireNonNullElse(var4.getString(1), ""), Map.of());
      }
    }

    return var5;
  }

  private static QuestRulesDao.Value definition(Connection var0, String var1, String var2, String var3) throws Exception {
    QuestRulesDao.Value var6;
    try (PreparedStatement var4 = var0.prepareStatement("SELECT definition_xml FROM " + var1 + " WHERE " + var2 + "=?")) {
      var4.setString(1, var3);

      try (ResultSet var5 = var4.executeQuery()) {
        var6 = var5.next() ? QuestRulesDao.parse(var5.getString(1)) : QuestRulesDao.EMPTY;
      }
    }

    return var6;
  }

  public static QuestRulesDao.Value npcDefinition(Connection var0, String var1) throws Exception {
    return npcDefinition(var0, var1, new LinkedHashSet<>());
  }

  private static QuestRulesDao.Value npcDefinition(Connection var0, String var1, Set<String> var2) throws Exception {
    if (var2.add(var1) && var2.size() <= 32) {
      QuestRulesDao.Value var3 = definition(var0, "monster_loot_npc_definition", "npc_id", var1);
      if (!var3.empty()) {
        return var3;
      } else {
        try (PreparedStatement var4 = var0.prepareStatement("SELECT BaseNpcId,Rank,Ignorable FROM NamedNpc WHERE Id=? ORDER BY row_id LIMIT 1")) {
          var4.setString(1, var1);

          try (ResultSet var5 = var4.executeQuery()) {
            if (var5.next()) {
              String var16 = var5.getString(1);
              if (var16 != null && !var16.isBlank()) {
                QuestRulesDao.Value var7 = npcDefinition(var0, var16, var2);
                if (var7.empty()) {
                  throw new IllegalArgumentException("Missing named NPC base definition: " + var16);
                } else {
                  LinkedHashMap var8 = new LinkedHashMap();
                  var7.children().forEach(var1x -> var8.put(var1x.name(), var1x));
                  var8.put("Id", new QuestRulesDao.Value("Id", "wstring", var1, List.of()));

                  for (int var9 = 2; var9 <= 3; var9++) {
                    String var10 = var5.getString(var9);
                    String var11 = var9 == 2 ? "Rank" : "Ignorable";
                    if (var10 != null && !var10.isBlank()) {
                      var8.put(var11, new QuestRulesDao.Value(var11, var9 == 2 ? "Rank" : "bool", var10, List.of()));
                    }
                  }

                  return new QuestRulesDao.Value(var7.name(), var7.type(), var7.text(), List.copyOf(var8.values()));
                }
              } else {
                throw new IllegalArgumentException("Missing named NPC base reference: " + var1);
              }
            } else {
              return QuestRulesDao.EMPTY;
            }
          }
        }
      }
    } else {
      throw new IllegalArgumentException("Cyclic or excessive named NPC inheritance: " + var1);
    }
  }

  private static MonsterLootDao.Ground load(Connection var0, long var1) throws Exception {
    MonsterLootDao.Ground var19;
    try (PreparedStatement var3 = var0.prepareStatement("SELECT * FROM monster_ground_loot WHERE id=?")) {
      var3.setLong(1, var1);

      try (ResultSet var4 = var3.executeQuery()) {
        if (!var4.next()) {
          return null;
        }

        TreeMap var18 = new TreeMap();

        try (PreparedStatement var6 = var0.prepareStatement("SELECT status_key,value FROM monster_ground_status WHERE loot_id=?")) {
          var6.setLong(1, var1);

          try (ResultSet var7 = var6.executeQuery()) {
            while (var7.next()) {
              var18.put(var7.getString(1), var7.getDouble(2));
            }
          }
        }

        var19 = new MonsterLootDao.Ground(
          var1,
          var4.getLong("character_id"),
          var4.getString("run_id"),
          var4.getString("sector_id"),
          var4.getInt("npc_serial"),
          new MonsterLootDao.Item(
            var4.getString("item_id"), var4.getInt("quantity"), var4.getLong("gold"), var4.getString("grade"), Map.copyOf(var18), var4.getInt("enhance_level")
          ),
          var4.getFloat("x"),
          var4.getFloat("y"),
          var4.getFloat("z"),
          var4.getInt("npc_rank"),
          var4.getString("state")
        );
      }
    }

    return var19;
  }

  private static void identity(PreparedStatement var0, long var1, String var3, String var4, int var5) throws Exception {
    var0.setLong(1, var1);
    var0.setString(2, var3);
    var0.setString(3, var4);
    var0.setInt(4, var5);
  }

  private int choose(List<Double> var1) {
    double var2 = 0.0;

    for (double var5 : var1) {
      if (!Double.isFinite(var5) || var5 < 0.0) {
        throw new IllegalArgumentException("Invalid DB drop probability");
      }

      var2 += var5;
    }

    if (!(var2 > 0.0) || !Double.isFinite(var2)) {
      throw new IllegalArgumentException("Invalid drop distribution total");
    }
    double remaining = this.random.nextDouble() * var2;
    int lastPositive = -1;
    for (int i = 0; i < var1.size(); i++) {
      double weight = var1.get(i);
      if (weight == 0.0) continue;
      lastPositive = i;
      remaining -= weight;
      if (remaining < 0.0) return i;
    }
    return lastPositive; // Subnormal multiplication or addition rounding: never select a zero-weight tail.
  }

  private int drawCount(double var1) {
    if (Double.isFinite(var1) && !(var1 < 0.0) && !(var1 > 1024.0)) {
      return (int)var1 + (this.random.nextDouble() < var1 - Math.floor(var1) ? 1 : 0);
    } else {
      throw new IllegalArgumentException("Invalid loot count");
    }
  }

  private int between(String var1, int var2) {
    if (var1 != null && !var1.isBlank()) {
      int[] var3 = range(var1);
      return this.random.nextInt(var3[0], var3[1] + 1);
    } else {
      return var2;
    }
  }

  private static int[] range(String var0) {
    if (var0 != null && !var0.isBlank()) {
      String[] var1 = var0.replace("(", "").replace(")", "").split(",", -1);
      if (var1.length < 1 || var1.length > 2) throw new IllegalArgumentException("Invalid loot range");
      double low = number(var1[0], Double.NaN);
      double high = var1.length == 1 ? low : number(var1[1], Double.NaN);
      if (!Double.isFinite(low) || !Double.isFinite(high) || low < 0 || high < low || high > 1000000) {
        throw new IllegalArgumentException("Invalid loot bounds");
      }
      return new int[]{(int)low, (int)high};
    } else {
      throw new IllegalArgumentException("Missing loot level/count range");
    }
  }

  private static double number(String var0, double var1) {
    return var0 != null && !var0.isBlank() ? Double.parseDouble(var0.trim().replaceAll("[fFdD]$", "")) : var1;
  }

  private static double required(Map<String, Double> var0, String var1) {
    Double var2 = (Double)var0.get(var1);
    if (var2 == null) {
      throw new IllegalArgumentException("Missing NPC Gold scalar: " + var1);
    } else {
      return var2;
    }
  }

  private static long gold(Connection var0, long var1) throws Exception {
    long var5;
    try (PreparedStatement var3 = var0.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      var3.setLong(1, var1);

      try (ResultSet var4 = var3.executeQuery()) {
        if (!var4.next()) {
          throw new IllegalArgumentException("Missing loot owner");
        }

        var5 = var4.getLong(1);
      }
    }

    return var5;
  }

  public static record Claim(int result, boolean replay, MonsterLootDao.Ground ground, List<FeatureDb.InventoryChange> changes, long beforeGold, long afterGold) {
  }

  public static record Ground(
    long id, long character, String run, String sector, int npcSerial, MonsterLootDao.Item item, float x, float y, float z, int rank, String state
  ) {
    public int serial() {
      if (this.id > 0L && this.id <= 536870911L) {
        return 1610612736 + (int)this.id;
      } else {
        throw new IllegalStateException("Ground-loot serial space exhausted");
      }
    }
  }

  public static record Item(String id, int count, long gold, String grade, Map<String, Double> status, int enhanceLevel) {
    public Item(String var1, int var2, long var3, String var5, Map<String, Double> var6) {
      this(var1, var2, var3, var5, var6, 0);
    }
  }
}
