package org.jfzr.data.dao;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.Map.Entry;
import java.util.random.RandomGenerator;
import org.jfzr.data.Database;
import org.jfzr.balance.StageLedger;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeaturePackets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class StageSettlementDao {
  private static final Logger log = LoggerFactory.getLogger(StageSettlementDao.class);
  private final Database db;
  private final org.jfzr.balance.SoloLootPolicy soloLoot=new org.jfzr.balance.SoloLootPolicy();
  private final RandomGenerator random;

  public StageSettlementDao(Database var1) {
    this(var1, new SecureRandom());
  }

  public StageSettlementDao(Database var1, RandomGenerator var2) {
    this.db = var1;
    this.random = var2;
  }

  public String defaultRank() {
    try {
      String var4;
      try (
        Connection var1 = this.db.open();
        Statement var2 = var1.createStatement();
        ResultSet var3 = var2.executeQuery("SELECT value FROM stage_settlement_policy WHERE key='default_clear_rank'");
      ) {
        if (!var3.next()) {
          throw new IllegalStateException("Missing default clear rank policy");
        }

        var4 = var3.getString(1);
      }

      return var4;
    } catch (Exception var12) {
      throw new IllegalStateException("Read clear rank policy failed", var12);
    }
  }

  public org.jfzr.balance.RunMetrics.Snapshot findPerformance(long var1, String var3) {
    if (!this.db.solo().enabled() || var3 == null || var3.isBlank()) {
      return null;
    }
    try (
      Connection var4 = this.db.open();
      PreparedStatement var5 = var4.prepareStatement("SELECT kills,hits,deaths,score,tier FROM solo_run_performance WHERE character_id=? AND run_id=?");
    ) {
      var5.setLong(1, var1);
      var5.setString(2, var3);
      try (ResultSet var6 = var5.executeQuery()) {
        if (!var6.next()) {
          return null;
        }
        String var7 = var6.getString(5);
        return new org.jfzr.balance.RunMetrics.Snapshot(
          var6.getLong(1), var6.getLong(2), var6.getLong(3), var6.getLong(4), var7, "SSS".equals(var7) ? "SS" : var7
        );
      }
    } catch (Exception var8) {
      throw new IllegalStateException("Read persisted run performance failed", var8);
    }
  }

  public StageSettlementDao.Run prepare(long var1, String var3, String var4, String var5, String var6, int var7) {
    return prepare(var1,var3,var4,var5,var6,var7,null);
  }
  public StageSettlementDao.Run prepare(long var1, String var3, String var4, String var5, String var6, int var7, org.jfzr.balance.RunMetrics.Snapshot stats) {
    if (var3 != null && !var3.isBlank() && var7 >= 1 && var7 <= 16) {
      try (
        Connection var8 = this.db.open();
        Statement var9 = var8.createStatement();
      ) {
        var9.execute("PRAGMA busy_timeout=5000");
        var9.execute("BEGIN IMMEDIATE");

        try {
          StageSettlementDao.Run var10 = load(var8, var1, var3);
          if (var10 == null) {
            String var12;
            String var13;
            int var14;
            String var34;
            try (PreparedStatement var15 = var8.prepareStatement(
                "SELECT StageClearRewardRule_Id,StageClearRewardRule_EquipableItemLevelRange,Level,StageClearRewardRule_VipAdditionalRewardId FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1"
              )) {
              var15.setString(1, var4);

              try (ResultSet var16 = var15.executeQuery()) {
                if (!var16.next()) {
                  throw new IllegalArgumentException("Unknown settlement stage");
                }

                var34 = var16.getString(1);
                var12 = var16.getString(2);
                var14 = var16.getInt(3);
                var13 = var16.getString(4);
              }
            }

            QuestRulesDao.Value var35 = rule(var8, var34, var5, var6);
            QuestRulesDao.Value var36 = var35;
            boolean var17 = member(var8, var1);
            int var18 = Integer.parseInt(policy(var8, var17 ? "membership_reward_count" : "normal_reward_count"));
            if (var18 >= 1 && var18 <= 16) {
              if (var17 && var13 != null && !var13.isBlank()) {
                QuestRulesDao.Value var19 = optionalRule(var8, var13, var5, var6);
                if (var19 != null) {
                  var36 = var19;
                } else {
                  if (!policy(var8, "missing_vip_rule").equals("BASE_RULE")) {
                    throw new IllegalArgumentException("Missing VIP clear rule: " + var13);
                  }

                  log.warn("[stage-reward] missing VIP clear rule {} for {}, drawing independent base reward from {}", new Object[]{var13, var4, var34});
                }
              }

              try (PreparedStatement var37 = var8.prepareStatement(
                  "INSERT INTO stage_settlement_run(character_id,run_id,stage_id,difficulty,clear_rank,rule_id,stage_level,vip_active,reward_count,card_count) VALUES(?,?,?,?,?,?,?,?,?,?)"
                )) {
                var37.setLong(1, var1);
                var37.setString(2, var3);
                var37.setString(3, var4);
                var37.setString(4, var5);
                var37.setString(5, var6);
                var37.setString(6, var34);
                var37.setInt(7, var14);
                var37.setInt(8, var17 ? 1 : 0);
                var37.setInt(9, var18);
                var37.setInt(10, var7);
                var37.executeUpdate();
              }

              if (this.db.solo().enabled() && stats!=null) {
                try(var q=var8.prepareStatement("INSERT INTO solo_run_performance(character_id,run_id,kills,hits,deaths,score,tier) VALUES(?,?,?,?,?,?,?)")){
                  q.setLong(1,var1);q.setString(2,var3);q.setLong(3,stats.kills());q.setLong(4,stats.hitsTaken());q.setLong(5,stats.deaths());q.setLong(6,stats.score());q.setString(7,stats.tier());q.executeUpdate();
                }
              }
              for (int var38 = 0; var38 < var7; var38++) {
                for (int var20 = 0; var20 < var18; var20++) {
                  StageSettlementDao.Reward var21 = this.sample(var8, var20 == 0 ? var35 : var36, var4, var14, var6, var12, var20 == 0 ? 0 : 2,var1);
                  if(db.solo().enabled()){
                    int d=org.jfzr.balance.SoloLootPolicy.difficulty(var5);
                    int rating=org.jfzr.balance.SoloLootPolicy.rank(stats!=null?stats.tier():var6);
                    boolean template=var21.kind().equals("ITEM") && soloLoot.template(var8,var21.itemId());
                    boolean empty=var21.kind().equals("NONE");
                    var setGear=(template||empty)&&var4.matches("Ep0[456]Stage[0-9A-F]{2}")&&var12!=null&&!var12.isBlank()?soloLoot.clearSet(var8,var1,var4,range(var12)[0],range(var12)[1],d,random):null;
                    if(setGear!=null){
                      var21=new Reward("ITEM",setGear.id(),1,0,setGear.grade(),setGear.level(),setGear.row(),var20==0?0:2,null,setGear.stats());
                    } else if(template || (empty && random.nextInt(100)<30+7*d+6*rating)){
                      var gear=soloLoot.pick(var8,org.jfzr.balance.SoloLootPolicy.owner(var8,var1),var14,
                        org.jfzr.balance.SoloLootPolicy.ticket(random,db.solo().world(),d,rating,0,false),random);
                      if(gear!=null)var21=new Reward("ITEM",gear.id(),1,0,gear.grade(),gear.level(),gear.row(),var20==0?0:2,null,gear.stats());
                    } else if(empty && random.nextInt(100)<20+d*4+rating*3){
                      var21=this.specific(var8,org.jfzr.balance.EnhanceService.MATERIAL,1,var20==0?0:2);
                    }
                  }
                  this.save(var8, var1, var3, var38, var20, var21);
                }
              }

              StageSettlementDao.Run var39 = load(var8, var1, var3);
              var9.execute("COMMIT");
              return var39;
            } else {
              throw new IllegalArgumentException("Invalid settlement reward count policy");
            }
          } else if (!var10.stageId().equals(var4) || !var10.difficulty().equals(var5) || !var10.rank().equals(var6) || var10.cards().size() != var7) {
            throw new IllegalArgumentException("Dungeon run identity reused for another settlement");
          } else {
            var9.execute("COMMIT");
            return var10;
          }
        } catch (Exception var30) {
          var9.execute("ROLLBACK");
          throw var30;
        }
      } catch (Exception var33) {
        throw new IllegalStateException("Prepare stage settlement failed", var33);
      }
    } else {
      throw new IllegalArgumentException("Invalid settlement run/card identity");
    }
  }

  public StageSettlementDao.Run find(long var1, String var3) {
    try {
      StageSettlementDao.Run var5;
      try (Connection var4 = this.db.open()) {
        var5 = load(var4, var1, var3);
      }

      return var5;
    } catch (Exception var9) {
      throw new IllegalStateException("Read stage settlement failed", var9);
    }
  }

  public byte[] receipt(long var1, String var3, int var4) {
    try {
      byte[] var8;
      try (
        Connection var5 = this.db.open();
        PreparedStatement var6 = var5.prepareStatement("SELECT body FROM stage_settlement_receipt WHERE character_id=? AND run_id=? AND card_index=?");
      ) {
        var6.setLong(1, var1);
        var6.setString(2, var3);
        var6.setInt(3, var4);

        try (ResultSet var7 = var6.executeQuery()) {
          var8 = var7.next() ? var7.getBytes(1) : null;
        }
      }

      return var8;
    } catch (Exception var16) {
      throw new IllegalStateException("Read settlement receipt failed", var16);
    }
  }

  public byte[] saveReceipt(long var1, String var3, int var4, byte[] var5) {
    try (
      Connection var6 = this.db.open();
      PreparedStatement var7 = var6.prepareStatement(
        "INSERT OR IGNORE INTO stage_settlement_receipt(character_id,run_id,card_index,body) SELECT character_id,run_id,chosen_index,? FROM stage_settlement_run WHERE character_id=? AND run_id=? AND chosen_index=?"
      );
    ) {
      var7.setBytes(1, var5);
      var7.setLong(2, var1);
      var7.setString(3, var3);
      var7.setInt(4, var4);
      var7.executeUpdate();
    } catch (Exception var14) {
      throw new IllegalStateException("Persist settlement receipt failed", var14);
    }

    byte[] var15 = this.receipt(var1, var3, var4);
    if (var15 == null) {
      throw new IllegalStateException("Receipt has no committed selection");
    } else {
      return var15;
    }
  }

  public StageSettlementDao.Claim claim(long var1, String var3, int var4) {
    try {
      StageSettlementDao.Claim var42;
      try (
        Connection var5 = this.db.open();
        Statement var6 = var5.createStatement();
      ) {
        var6.execute("PRAGMA busy_timeout=5000");
        var6.execute("BEGIN IMMEDIATE");

        try {
          StageSettlementDao.Run var7 = load(var5, var1, var3);
          long var8 = gold(var5, var1);
          if (var7 == null) {
            var6.execute("ROLLBACK");
            return new StageSettlementDao.Claim("NOT_PREPARED", false, null, List.of(), var8, var8);
          }

          if (var4 >= 0 && var4 < var7.cards().size()) {
            if (var7.chosenIndex() != null) {
              var6.execute("COMMIT");
              return new StageSettlementDao.Claim(var7.chosenIndex() == var4 ? "OK" : "ALREADY_CHOSEN", var7.chosenIndex() == var4, var7, List.of(), var8, var8);
            }

            ArrayList var10 = new ArrayList();
            long var11 = 0L;
            StageSettlementDao.Card var13 = var7.cards().get(var4);

            try {
              for (int var14 = 0; var14 < var13.rewards().size(); var14++) {
                StageSettlementDao.Reward var45 = var13.rewards().get(var14);
                if (var45.kind().equals("GOLD")) {
                  var11 = Math.addExact(var11, var45.gold());
                } else if (!var45.kind().equals("NONE")) {
                  // Older saves may already contain an item card with a sampled quantity of zero.
                  if ("ITEM".equals(var45.kind()) && var45.count() == 0) continue;
                  List var16 = RewardInventory.give(var5, var1, var45.itemId(), var45.count());
                  var10.addAll(var16);

                  for (FeatureDb.InventoryChange var18 : (java.lang.Iterable<FeatureDb.InventoryChange>)(java.lang.Iterable<?>)(var16)) {
                    if (!var45.grade().isBlank()) {
                      try (PreparedStatement var19 = var5.prepareStatement("UPDATE character_inventory SET grade=? WHERE id=? AND character_id=?")) {
                        var19.setString(1, var45.grade());
                        var19.setLong(2, var18.item().id());
                        var19.setLong(3, var1);
                        var19.executeUpdate();
                      }
                    }

                    for (Entry var20 : var45.statuses().entrySet()) {
                      try (PreparedStatement var21 = var5.prepareStatement(
                          "INSERT OR REPLACE INTO equipment_instance_status(instance_id,kind,status_key,value,source) VALUES(?,'STATUS',?,?,'stage-settlement')"
                        )) {
                        var21.setLong(1, var18.item().id());
                        var21.setString(2, (String)var20.getKey());
                        var21.setDouble(3, (Double)var20.getValue());
                        var21.executeUpdate();
                      }
                    }
                  }

                  try (PreparedStatement var49 = var5.prepareStatement(
                      "UPDATE stage_settlement_reward SET inventory_id=? WHERE character_id=? AND run_id=? AND card_index=? AND reward_index=?"
                    )) {
                    var49.setLong(1, ((FeatureDb.InventoryChange)var16.getFirst()).item().id());
                    var49.setLong(2, var1);
                    var49.setString(3, var3);
                    var49.setInt(4, var4);
                    var49.setInt(5, var14);
                    var49.executeUpdate();
                  }
                }
              }
              if(db.solo().enabled()) var10.addAll(RewardInventory.give(var5,var1,org.jfzr.balance.EnhanceService.MATERIAL,2));
            } catch (RewardInventory.Full var36) {
              var6.execute("ROLLBACK");
              return new StageSettlementDao.Claim("INVENTORY_FULL", false, var7, List.of(), var8, var8);
            }

            long cardGold=var11;
            var walletBefore=StageLedger.wallet(var5,var1);
            var xpBefore=CharacterProgressionDao.state(var5,var1);
            var spec=StageLedger.read(var5,var7.stageId(),var7.difficulty());
            if(spec.netXp()>0)CharacterProgressionDao.grant(var5,var1,"stage:clear:"+var3,spec.netXp(),"STAGE_CLEAR");
            var extra=db.solo().enabled()?creditSolo(var5,var1,var3,var7):new org.jfzr.balance.SoloBalance.Bonus(0,0,0);
            var11=Math.addExact(var11,Math.addExact(spec.netGold(),extra.gold()));
            long var44 = Math.addExact(var8, var11);
            if(var44>Integer.MAX_VALUE)throw new IllegalStateException("Settlement exceeds native gold range");

            try (PreparedStatement var46 = var5.prepareStatement("UPDATE game_character SET gold=? WHERE id=?")) {
              var46.setLong(1, var44);
              var46.setLong(2, var1);
              if (var46.executeUpdate() != 1) {
                throw new IllegalStateException("Settlement character disappeared");
              }
            }

            try (PreparedStatement var47 = var5.prepareStatement(
                "UPDATE stage_settlement_run SET chosen_index=?,claimed_at=CURRENT_TIMESTAMP WHERE character_id=? AND run_id=? AND chosen_index IS NULL"
              )) {
              var47.setInt(1, var4);
              var47.setLong(2, var1);
              var47.setString(3, var3);
              if (var47.executeUpdate() != 1) {
                throw new IllegalStateException("Settlement claimed concurrently");
              }
            }

            StageSettlementDao.Run var48 = load(var5, var1, var3);
            long var50 = gold(var5, var1);
            long bridge=0;
            try(var q=var5.prepareStatement("SELECT amount FROM character_exp_event WHERE character_id=? AND event_key=? AND source='SOLO_STAGE_BRIDGE'")){
              q.setLong(1,var1);q.setString(2,"solo:clear:"+var3);try(var rs=q.executeQuery()){if(rs.next())bridge=rs.getLong(1);}
            }
            var walletAfter=StageLedger.wallet(var5,var1);
            StageLedger.write(var5,var1,var3,walletBefore,walletAfter,spec,cardGold,extra.gold(),extra.cash(),extra.bound(),bridge);
            var xpAfter=CharacterProgressionDao.state(var5,var1);
            var xp=new CharacterProgressionDao.Change(true,xpBefore,xpAfter,walletAfter.xp()-walletBefore.xp());
            var6.execute("COMMIT");
            return new StageSettlementDao.Claim("OK", false, var48, List.copyOf(var10), var8, var50,xp);
          }

          var6.execute("ROLLBACK");
          var42 = new StageSettlementDao.Claim("INVALID_INDEX", false, var7, List.of(), var8, var8);
        } catch (Exception var37) {
          var6.execute("ROLLBACK");
          throw var37;
        }
      }

      return var42;
    } catch (Exception var40) {
      throw new IllegalStateException("Claim stage settlement failed", var40);
    }
  }

  private StageSettlementDao.Reward sample(Connection var1, QuestRulesDao.Value var2, String var3, int var4, String var5, String var6, int var7,long character) throws Exception {
    if (!var2.child("CategoryDropInfoIds").strings().isEmpty()) {
      throw new UnsupportedOperationException("CategoryDropInfo clear rewards require a verified category adapter for " + var3);
    } else {
      QuestRulesDao.Value var8 = var2.child("RandomDropInfo");
      double var9 = number(var8.value("DropCount"), 0.0);
      if (var9 == 0.0) {
        return new StageSettlementDao.Reward("NONE", "", 0, 0L, "", 0, 0L, var7, null, Map.of());
      } else {
        double var11 = number(var8.value("DropNothingProbability"), 0.0);
        double var13 = number(var8.child("Gold").value("Probability"), 0.0);
        double var15 = number(var8.child("Equipable").value("Probability"), 0.0);
        List var17 = var8.child("DropInfos").children();
        ArrayList var18 = new ArrayList<>(List.of(var11, var13, var15));

        for (QuestRulesDao.Value var20 : (java.lang.Iterable<QuestRulesDao.Value>)(java.lang.Iterable<?>)(var17)) {
          var18.add(number(var20.value("Probability"), 0.0));
        }

        int var65 = this.choose(var18);
        if (var65 == 0) {
          return new StageSettlementDao.Reward("NONE", "", 0, 0L, "", 0, 0L, var7, null, Map.of());
        } else if (var65 == 1) {
          String var68 = var8.child("Gold").value("AmountRange");
          if (var68.isBlank()) {
            try (PreparedStatement var70 = var1.prepareStatement(
                "SELECT GoldRange FROM StageRewardGoldElement WHERE CAST(StageLevel AS INTEGER)=? AND ClearRank=? ORDER BY row_id LIMIT 1"
              )) {
              var70.setInt(1, var4);
              var70.setString(2, var5);

              try (ResultSet var72 = var70.executeQuery()) {
                if (!var72.next()) {
                  throw new IllegalStateException("Missing stage reward gold range");
                }

                var68 = var72.getString(1);
              }
            }
          }

          return new StageSettlementDao.Reward("GOLD", "", 0, this.between(var68), "", 0, 0L, var7, null, Map.of());
        } else if (var65 > 2) {
          QuestRulesDao.Value var67 = (QuestRulesDao.Value)var17.get(var65 - 3);
          QuestRulesDao.Value var69 = var67.child("DropCondition");
          List var71 = var69.child("StageIds").strings();
          String var73 = var69.value("StageIds");
          if ((var71.isEmpty() || var71.contains(var3)) && (var73.isBlank() || Arrays.asList(var73.split("\\|")).contains(var3))) {
            if (!var69.value("StageLevelRange").isBlank()) {
              int[] var74 = range(var69.value("StageLevelRange"));
              if (var4 < var74[0] || var4 > var74[1]) {
                return new StageSettlementDao.Reward("NONE", "", 0, 0L, "", 0, 0L, var7, null, Map.of());
              }
            }

            String var75 = var67.value("Id");
            if (var75.isBlank()) {
              var75 = var67.value("ItemId");
            }

            int var76 = (int)this.between(var67.value("DropCount").isBlank() ? "(1,1)" : var67.value("DropCount"));
            if (var76 == 0) return new StageSettlementDao.Reward("NONE", "", 0, 0L, "", 0, 0L, var7, null, Map.of());
            return this.specific(var1, var75, var76, var7);
          } else {
            return new StageSettlementDao.Reward("NONE", "", 0, 0L, "", 0, 0L, var7, null, Map.of());
          }
        } else {
          QuestRulesDao.Value var66 = var8.child("Equipable");
          List<QuestRulesDao.Value> var21 = var66.child("EquipPartProbabilities").children();
          List<QuestRulesDao.Value> var22 = var66.child("GradeProbability").children();
          String var23 = ((QuestRulesDao.Value)var21.get(this.choose(var21.stream().map(var0 -> number(var0.value("Probability"), 0.0)).toList())))
            .value("EquipPart");
          String var24 = ((QuestRulesDao.Value)var22.get(this.choose(var22.stream().map(var0 -> number(var0.value("Probability"), 0.0)).toList())))
            .value("ItemGrade");
          double var25 = number(var66.child("CreateTypeProbabilities").value("UniqueType"), 0.0);
          double var27 = number(var66.child("CreateTypeProbabilities").value("RandomType"), 0.0);
          boolean var29 = this.choose(List.of(var27, var25)) == 0;
          int[] var30 = range(var6);
          ArrayList var31 = new ArrayList();
          String var32 = var29
            ? "SELECT row_id FROM ItemInfo WHERE src_file='Item/Equipment_Random.xml' AND EquipInfo_EquipPart=? AND CAST(ItemLevel AS INTEGER) BETWEEN ? AND ? ORDER BY row_id"
            : "SELECT row_id FROM ItemInfo WHERE EquipInfo_EquipPart=? AND CAST(ItemLevel AS INTEGER) BETWEEN ? AND ? AND Grade=? AND COALESCE(lower(NoDropFromStageClear),'false') NOT IN ('true','1') AND COALESCE(lower(EquipInfo_IsTemplateItem),'false') NOT IN ('true','1') ORDER BY row_id";

          if (this.db.solo().enabled()) {
            var32=var32.replace(" ORDER BY row_id"," AND (COALESCE(EquipInfo_EquipCategory,'')='' OR EXISTS(SELECT 1 FROM game_character ch JOIN class_equip_category ce ON ce.class_type=ch.class_id WHERE ch.id=? AND ce.category=ItemInfo.EquipInfo_EquipCategory)) ORDER BY row_id");
          }
          try (PreparedStatement var33 = var1.prepareStatement(var32)) {
            var33.setString(1, var23);
            var33.setInt(2, var30[0]);
            var33.setInt(3, var30[1]);
            if (!var29) {
              var33.setString(4, var24);
            }

            if (this.db.solo().enabled()) var33.setLong(var29?4:5,character);
            try (ResultSet var34 = var33.executeQuery()) {
              while (var34.next()) {
                var31.add(var34.getLong(1));
              }
            }
          }

          if (var31.isEmpty()) {
            if (db.solo().enabled()) return this.specific(var1,org.jfzr.balance.EnhanceService.MATERIAL,2,var7);
            throw new IllegalStateException("No configured settlement equipment: " + var23 + "/" + var24 + "/" + var6);
          } else {
            long var77 = (Long)var31.get(this.random.nextInt(var31.size()));

            String var35;
            int var36;
            try (PreparedStatement var37 = var1.prepareStatement("SELECT Id,ItemLevel FROM ItemInfo WHERE row_id=?")) {
              var37.setLong(1, var77);

              try (ResultSet var38 = var37.executeQuery()) {
                var38.next();
                var35 = var38.getString(1);
                var36 = var38.getInt(2);
              }
            }

            TreeMap var78 = new TreeMap();
            if (var29) {
              int var79 = 0;

              try (PreparedStatement var39 = var1.prepareStatement(
                  "SELECT BonusItemLevel FROM ItemGrade WHERE src_file='Item/ItemGrade.xml' AND Id=? ORDER BY row_id LIMIT 1"
                )) {
                var39.setString(1, var24);

                try (ResultSet var40 = var39.executeQuery()) {
                  if (var40.next()) {
                    var79 = var40.getInt(1);
                  }
                }
              }

              try (PreparedStatement var80 = var1.prepareStatement(
                  "SELECT t.status_key,t.weight,l.factor FROM stage_settlement_template_status t LEFT JOIN equipment_level_status l ON l.status_key=t.status_key AND l.level=? WHERE t.item_id=?"
                )) {
                var80.setInt(1, var36 + var79);
                var80.setString(2, var35);

                try (ResultSet var81 = var80.executeQuery()) {
                  while (var81.next()) {
                    double var41 = var81.getDouble(2);
                    double var43 = var81.getDouble(3);
                    if (var81.wasNull()) {
                      throw new IllegalStateException("Missing equipment level/grade status factor");
                    }

                    var78.put(var81.getString(1), var41 * var43);
                  }
                }
              }
            }

            return new StageSettlementDao.Reward("ITEM", var35, 1, 0L, var24, var36, var77, var7, null, Map.copyOf(var78));
          }
        }
      }
    }
  }

  private StageSettlementDao.Reward specific(Connection var1, String var2, int var3, int var4) throws Exception {
    StageSettlementDao.Reward var7;
    try (PreparedStatement var5 = var1.prepareStatement("SELECT row_id,Grade,ItemLevel FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1")) {
      var5.setString(1, var2);

      try (ResultSet var6 = var5.executeQuery()) {
        if (!var6.next()) {
          throw new IllegalArgumentException("Unknown specific stage reward" + var2);
        }

        var7 = new StageSettlementDao.Reward(
          "ITEM", var2, var3, 0L, Objects.requireNonNullElse(var6.getString(2), ""), var6.getInt(3), var6.getLong(1), var4, null, Map.of()
        );
      }
    }

    return var7;
  }

  private static QuestRulesDao.Value rule(Connection var0, String var1, String var2, String var3) throws Exception {
    QuestRulesDao.Value var4 = optionalRule(var0, var1, var2, var3);
    if (var4 == null) {
      throw new IllegalArgumentException("No canonical stage clear reward rule for " + var1 + "/" + var2 + "/" + var3);
    } else {
      return var4;
    }
  }

  private static QuestRulesDao.Value optionalRule(Connection var0, String var1, String var2, String var3) throws Exception {
    QuestRulesDao.Value var6;
    try (PreparedStatement var4 = var0.prepareStatement("SELECT definition_xml FROM stage_settlement_rule WHERE rule_id=? AND difficulty=? AND clear_rank=?")) {
      var4.setString(1, var1);
      var4.setString(2, var2);
      var4.setString(3, var3);

      try (ResultSet var5 = var4.executeQuery()) {
        var6 = var5.next() ? QuestRulesDao.parse(var5.getString(1)) : null;
      }
    }

    return var6;
  }

  private org.jfzr.balance.SoloBalance.Bonus creditSolo(Connection c,long character,String run,Run stage) throws Exception {
    org.jfzr.balance.SoloProgressionPolicy.clear(c,character,run,stage.stageId(),stage.stageLevel());
    String tier=stage.rank();
    try(var q=c.prepareStatement("SELECT tier FROM solo_run_performance WHERE character_id=? AND run_id=?")){
      q.setLong(1,character);q.setString(2,run);try(var r=q.executeQuery()){if(r.next())tier=r.getString(1);}
    }
    boolean first;
    try(var q=c.prepareStatement("SELECT 1 FROM solo_clear_income WHERE character_id=? AND stage_id=? LIMIT 1")){
      q.setLong(1,character);q.setString(2,stage.stageId());try(var r=q.executeQuery()){first=!r.next();}
    }
    var b=db.solo().bonus(tier,stage.stageLevel(),first);
    try(var q=c.prepareStatement("INSERT INTO solo_clear_income(character_id,run_id,stage_id,tier,first_clear,gold,cash,bound) VALUES(?,?,?,?,?,?,?,?)")){
      q.setLong(1,character);q.setString(2,run);q.setString(3,stage.stageId());q.setString(4,tier);q.setInt(5,first?1:0);
      q.setInt(6,b.gold());q.setInt(7,b.cash());q.setInt(8,b.bound());q.executeUpdate();
    }
    try(var q=c.prepareStatement("UPDATE account SET cash_point=cash_point+?,bound_cash_point=bound_cash_point+? WHERE id=(SELECT account_id FROM game_character WHERE id=?) AND cash_point<=2147483647-? AND bound_cash_point<=2147483647-?")){
      q.setInt(1,b.cash());q.setInt(2,b.bound());q.setLong(3,character);q.setInt(4,b.cash());q.setInt(5,b.bound());
      if(q.executeUpdate()!=1)throw new IllegalStateException("No settlement wallet owner or native balance range exceeded");
    }
    return b;
  }

  private static String policy(Connection var0, String var1) throws Exception {
    String var4;
    try (PreparedStatement var2 = var0.prepareStatement("SELECT value FROM stage_settlement_policy WHERE key=?")) {
      var2.setString(1, var1);

      try (ResultSet var3 = var2.executeQuery()) {
        if (!var3.next()) {
          throw new IllegalStateException("Missing settlement policy: " + var1);
        }

        var4 = var3.getString(1);
      }
    }

    return var4;
  }

  private boolean member(Connection var0, long var1) throws Exception {
    boolean var6;
    try (PreparedStatement var3 = var0.prepareStatement(
        "SELECT v.membership_expire,ch.account_id FROM game_character ch LEFT JOIN account_vip v ON v.account_id=ch.account_id WHERE ch.id=?"
      )) {
      var3.setLong(1, var1);

      try (ResultSet var4 = var3.executeQuery()) {
        if (!var4.next()) {
          throw new IllegalArgumentException("Unknown settlement owner");
        }

        LocalDateTime var5 = FeaturePackets.parseExpire(org.jfzr.balance.SoloQuality.effectiveMembership(var0,this.db.solo(),var4.getLong(2),var4.getString(1)));
        var6 = var5 != null && var5.isAfter(LocalDateTime.now());
      }
    }

    return var6;
  }

  private void save(Connection var1, long var2, String var4, int var5, int var6, StageSettlementDao.Reward var7) throws Exception {
    try (PreparedStatement var8 = var1.prepareStatement(
        "INSERT INTO stage_settlement_reward(character_id,run_id,card_index,reward_index,reward_type,kind,item_id,item_row_id,quantity,gold,grade,item_level) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)"
      )) {
      var8.setLong(1, var2);
      var8.setString(2, var4);
      var8.setInt(3, var5);
      var8.setInt(4, var6);
      var8.setInt(5, var7.rewardType());
      var8.setString(6, var7.kind());
      var8.setString(7, var7.itemId());
      var8.setLong(8, var7.itemRowId());
      var8.setInt(9, var7.count());
      var8.setLong(10, var7.gold());
      var8.setString(11, var7.grade());
      var8.setInt(12, var7.itemLevel());
      var8.executeUpdate();
    }

    for (Entry var9 : var7.statuses().entrySet()) {
      try (PreparedStatement var10 = var1.prepareStatement("INSERT INTO stage_settlement_reward_status VALUES(?,?,?,?,?,?)")) {
        var10.setLong(1, var2);
        var10.setString(2, var4);
        var10.setInt(3, var5);
        var10.setInt(4, var6);
        var10.setString(5, (String)var9.getKey());
        var10.setDouble(6, (Double)var9.getValue());
        var10.executeUpdate();
      }
    }
  }

  private static StageSettlementDao.Run load(Connection var0, long var1, String var3) throws Exception {
    StageSettlementDao.Run var31;
    try (PreparedStatement var4 = var0.prepareStatement("SELECT * FROM stage_settlement_run WHERE character_id=? AND run_id=?")) {
      var4.setLong(1, var1);
      var4.setString(2, var3);

      try (ResultSet var5 = var4.executeQuery()) {
        if (!var5.next()) {
          return null;
        }

        ArrayList var28 = new ArrayList();

        for (int var7 = 0; var7 < var5.getInt("card_count"); var7++) {
          ArrayList var8 = new ArrayList();

          try (PreparedStatement var9 = var0.prepareStatement(
              "SELECT * FROM stage_settlement_reward WHERE character_id=? AND run_id=? AND card_index=? ORDER BY reward_index"
            )) {
            var9.setLong(1, var1);
            var9.setString(2, var3);
            var9.setInt(3, var7);

            try (ResultSet var10 = var9.executeQuery()) {
              while (var10.next()) {
                TreeMap var11 = new TreeMap();

                try (PreparedStatement var12 = var0.prepareStatement(
                    "SELECT status_key,value FROM stage_settlement_reward_status WHERE character_id=? AND run_id=? AND card_index=? AND reward_index=?"
                  )) {
                  var12.setLong(1, var1);
                  var12.setString(2, var3);
                  var12.setInt(3, var7);
                  var12.setInt(4, var10.getInt("reward_index"));

                  try (ResultSet var13 = var12.executeQuery()) {
                    while (var13.next()) {
                      var11.put(var13.getString(1), var13.getDouble(2));
                    }
                  }
                }

                Long var33 = var10.getObject("inventory_id") instanceof Number var34 ? var34.longValue() : null;
                var8.add(
                  new StageSettlementDao.Reward(
                    var10.getString("kind"),
                    var10.getString("item_id"),
                    var10.getInt("quantity"),
                    var10.getLong("gold"),
                    var10.getString("grade"),
                    var10.getInt("item_level"),
                    var10.getLong("item_row_id"),
                    var10.getInt("reward_type"),
                    var33,
                    Map.copyOf(var11)
                  )
                );
              }
            }
          }

          var28.add(new StageSettlementDao.Card(var7, List.copyOf(var8)));
        }

        Integer var29 = var5.getObject("chosen_index") instanceof Number var30 ? var30.intValue() : null;
        var31 = new StageSettlementDao.Run(
          var1,
          var3,
          var5.getString("stage_id"),
          var5.getString("difficulty"),
          var5.getString("clear_rank"),
          var5.getString("rule_id"),
          var5.getInt("stage_level"),
          var5.getInt("vip_active") != 0,
          var5.getInt("reward_count"),
          List.copyOf(var28),
          var29
        );
      }
    }

    return var31;
  }

  private int choose(List<Double> var1) {
    double var2 = 0.0;

    for (double var5 : var1) {
      if (!Double.isFinite(var5) || var5 < 0.0) {
        throw new IllegalArgumentException("Invalid clear-drop weight");
      }

      var2 += var5;
    }

    if (var2 <= 0.0) {
      throw new IllegalArgumentException("Empty clear-drop distribution");
    } else {
      double var7 = this.random.nextDouble() * var2;

      for (int var6 = 0; var6 < var1.size(); var6++) {
        var7 -= var1.get(var6);
        if (var7 < 0.0) {
          return var6;
        }
      }

      return var1.size() - 1;
    }
  }

  private long between(String var1) {
    int[] var2 = range(var1);
    return this.random.nextLong((long)var2[0], (long)var2[1] + 1L);
  }

  private static int[] range(String var0) {
    if (var0 != null && !var0.isBlank()) {
      String[] var1 = var0.replace("(", "").replace(")", "").split(",");
      if (var1.length == 1) {
        int var4 = (int)number(var1[0], 0.0);
        return new int[]{var4, var4};
      } else if (var1.length != 2) {
        throw new IllegalArgumentException("Invalid clear-drop range");
      } else {
        int var2 = (int)number(var1[0], 0.0);
        int var3 = (int)number(var1[1], 0.0);
        if (var2 >= 0 && var3 >= var2) {
          return new int[]{var2, var3};
        } else {
          throw new IllegalArgumentException("Invalid clear-drop range");
        }
      }
    } else {
      throw new IllegalArgumentException("Missing clear-drop range");
    }
  }

  private static double number(String var0, double var1) {
    return var0 != null && !var0.isBlank() ? Double.parseDouble(var0.trim().replaceAll("[fFdD]$", "")) : var1;
  }

  private static long gold(Connection var0, long var1) throws Exception {
    long var5;
    try (PreparedStatement var3 = var0.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      var3.setLong(1, var1);

      try (ResultSet var4 = var3.executeQuery()) {
        if (!var4.next()) {
          throw new IllegalArgumentException("Unknown settlement character");
        }

        var5 = var4.getLong(1);
      }
    }

    return var5;
  }

  public static record Card(int index, List<StageSettlementDao.Reward> rewards) {
  }

  public static record Claim(String code, boolean replay, StageSettlementDao.Run run, List<FeatureDb.InventoryChange> changes, long goldBefore, long goldAfter,CharacterProgressionDao.Change progression) {
    public Claim(String code,boolean replay,Run run,List<FeatureDb.InventoryChange> changes,long goldBefore,long goldAfter){
      this(code,replay,run,changes,goldBefore,goldAfter,null);
    }
    public boolean ok() {
      return this.code.equals("OK");
    }
  }

  public static record Reward(
    String kind,
    String itemId,
    int count,
    long gold,
    String grade,
    int itemLevel,
    long itemRowId,
    int rewardType,
    Long inventoryId,
    Map<String, Double> statuses
  ) {
  }

  public static record Run(
    long characterId,
    String runId,
    String stageId,
    String difficulty,
    String rank,
    String ruleId,
    int stageLevel,
    boolean vip,
    int rewardCount,
    List<StageSettlementDao.Card> cards,
    Integer chosenIndex
  ) {
  }
}
