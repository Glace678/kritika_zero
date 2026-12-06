package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.Map.Entry;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureDb;

public final class ConsumableUseDao {
  private final Database db;

  public ConsumableUseDao(Database var1) {
    this.db = var1;
  }

  public ConsumableUseDao.Outcome use(long var1, int var3, int var4, boolean var5, boolean var6) {
    return this.use(var1, var3, var4, var5, var6, null, 1, Map.of());
  }

  public ConsumableUseDao.Outcome open(long var1, int var3, int var4, boolean var5, boolean var6, String var7, int var8, Map<String, Integer> var9) {
    return this.use(var1, var3, var4, var5, var6, var7, var8, var9);
  }

  private ConsumableUseDao.Outcome use(long var1, int var3, int var4, boolean var5, boolean var6, String var7, int var8, Map<String, Integer> var9) {
    try {
      ConsumableUseDao.Outcome var87;
      try (
        Connection var10 = this.db.open();
        Statement var11 = var10.createStatement();
      ) {
        var11.execute("PRAGMA busy_timeout=5000");
        var11.execute("BEGIN IMMEDIATE");

        try {
          if (var6) {
            return reject(var11, "PLAYER_IS_DEAD");
          }

          int var12 = InventoryCapacityDao.capacity(var10, var1, var3);
          if (var4 >= 0 && var4 < var12) {
            String var14;
            FeatureDb.InvRow var88;
            try (PreparedStatement var15 = var10.prepareStatement(
                "SELECT v.id,v.item_row_id,v.item_id,v.stack_count,v.option_choice,d.definition_xml FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id JOIN inventory_tab_map m ON m.tab_value=v.tab AND m.code=i.InventoryTab JOIN consumable_item_definition d ON d.item_id=v.item_id WHERE v.character_id=? AND v.tab=? AND v.slot_index=? AND v.equipped=0"
              )) {
              var15.setLong(1, var1);
              var15.setInt(2, var3);
              var15.setInt(3, var4);

              try (ResultSet var16 = var15.executeQuery()) {
                if (!var16.next()) {
                  return reject(var11, "NO_USABLE_ITEM");
                }

                var88 = new FeatureDb.InvRow(var16.getLong(1), var4, var3, var16.getLong(2), var16.getString(3), var16.getInt(4), false, var16.getString(5));
                var14 = var16.getString(6);
                if (var16.next()) {
                  throw new IllegalStateException("Duplicate inventory slot");
                }
              }
            }

            if (var88.count() < 1) {
              return reject(var11, "NO_USABLE_ITEM");
            }

            if (var7 != null && !var7.equals(var88.itemId())) {
              return reject(var11, "ITEM_MISMATCH");
            }

            if (var8 >= 1 && var8 <= var88.count()) {
              if (var7 != null) {
                int var90;
                try (ResultSet var94 = var11.executeQuery("SELECT value FROM gameplay_setting WHERE key='consumable.max_package_open'")) {
                  if (!var94.next()) {
                    return reject(var11, "UNKNOWN_OPEN_LIMIT");
                  }

                  var90 = var94.getInt(1);
                }

                if (var90 < 1 || var8 > var90) {
                  return reject(var11, "INVALID_OPEN_COUNT");
                }
              }

              QuestRulesDao.Value var91 = QuestRulesDao.parse(var14);
              QuestRulesDao.Value var95 = var91.child("UsableInfo");
              String var97 = var95.value("UseEffect");
              if (var5 && "false".equalsIgnoreCase(var95.value("CanUseInVillage"))) {
                return reject(var11, "CANNOT_USE_IN_VILLAGE");
              }

              if (var95.child("DailyUseCountLimit").empty() && var95.child("PlayerInfoStates").empty()) {
                String var99 = var95.value("LimitLevel");
                if (!var99.isBlank()) {
                  String[] var19 = var99.replace("(", "").replace(")", "").split(",");
                  if (var19.length != 2) {
                    throw new IllegalArgumentException("Invalid item level range");
                  }

                  int var20 = Integer.parseInt(var19[0].trim());
                  int var21 = Integer.parseInt(var19[1].trim());

                  int var22;
                  try (PreparedStatement var23 = var10.prepareStatement("SELECT level FROM game_character WHERE id=?")) {
                    var23.setLong(1, var1);

                    try (ResultSet var24 = var23.executeQuery()) {
                      if (!var24.next()) {
                        return reject(var11, "NO_CHARACTER");
                      }

                      var22 = var24.getInt(1);
                    }
                  }

                  if (var20 > 0 && var22 < var20 || var21 > 0 && var22 > var21) {
                    return reject(var11, "LEVEL_LIMIT");
                  }
                }

                Map var101 = var95.child("Params").pairs();
                ArrayList var102 = new ArrayList();
                String var103 = "";
                String var105 = var95.value("CooldownCategory");
                long var106 = 0L;
                long var108 = System.currentTimeMillis();
                if (!var105.isBlank() && !var105.equals("NONE")) {
                  try (PreparedStatement var27 = var10.prepareStatement(
                      "SELECT Cooldown FROM ItemCooldownInfo WHERE Id=? ORDER BY CASE WHEN src_file='Item/ItemCooldown_CN.xml' THEN 0 ELSE 1 END,row_id LIMIT 1"
                    )) {
                    var27.setString(1, var105);

                    try (ResultSet var28 = var27.executeQuery()) {
                      if (!var28.next()) {
                        return reject(var11, "UNKNOWN_COOLDOWN");
                      }

                      var106 = Math.multiplyExact(var28.getLong(1), 1000);
                    }
                  }

                  try (PreparedStatement var109 = var10.prepareStatement("SELECT expires_ms FROM character_item_cooldown WHERE character_id=? AND category=?")) {
                    var109.setLong(1, var1);
                    var109.setString(2, var105);

                    try (ResultSet var111 = var109.executeQuery()) {
                      if (var111.next() && var111.getLong(1) > var108) {
                        return reject(var11, "COOLDOWN_NOT_FINISHED");
                      }
                    }
                  }
                }

                LinkedHashMap var110 = new LinkedHashMap();
                String var112 = null;
                if (var97.equals("ACTIVE_TITLE")) {
                  if (var7 != null || var8 != 1) {
                    return reject(var11, "UNVERIFIED_EFFECT");
                  }

                  var112 = (String)var101.get("TitleId");
                  if (var112 == null || var101.size() != 1) {
                    return reject(var11, "UNVERIFIED_EFFECT");
                  }

                  try (PreparedStatement var116 = var10.prepareStatement("SELECT definition_xml FROM quest_title_definition WHERE title_id=?")) {
                    var116.setString(1, var112);

                    try (ResultSet var122 = var116.executeQuery()) {
                      if (!var122.next()) {
                        return reject(var11, "UNKNOWN_TITLE");
                      }

                      QuestRulesDao.Value var133 = QuestRulesDao.parse(var122.getString(1));
                      if (!var133.child("PeriodOption").empty() || !var133.child("EventOptionList").empty()) {
                        return reject(var11, "UNVERIFIED_TITLE");
                      }
                    }
                  }

                  try (PreparedStatement var117 = var10.prepareStatement("SELECT 1 FROM character_quest_title WHERE character_id=? AND title_id=?")) {
                    var117.setLong(1, var1);
                    var117.setString(2, var112);

                    try (ResultSet var123 = var117.executeQuery()) {
                      if (var123.next()) {
                        return reject(var11, "TITLE_ALREADY_ACTIVE");
                      }
                    }
                  }
                } else {
                  if (!var97.equals("OPEN_ITEMPACKAGE")) {
                    return reject(var11, "UNSUPPORTED_EFFECT");
                  }

                  String var114 = (String)var101.get("ItemPackageId");
                  if (var114 == null || var101.size() != 1) {
                    return reject(var11, "UNVERIFIED_EFFECT");
                  }

                  String var30;
                  try (PreparedStatement var31 = var10.prepareStatement(
                      "SELECT i.Id FROM game_character ch JOIN ClassInfo i ON CAST(i.ClassType AS INTEGER)=ch.class_id WHERE ch.id=? ORDER BY i.row_id LIMIT 1"
                    )) {
                    var31.setLong(1, var1);

                    try (ResultSet var32 = var31.executeQuery()) {
                      if (!var32.next()) {
                        return reject(var11, "NO_CHARACTER");
                      }

                      var30 = var32.getString(1);
                    }
                  }

                  try (PreparedStatement var130 = var10.prepareStatement("SELECT definition_xml FROM consumable_package_definition WHERE package_id=?")) {
                    var130.setString(1, var114);

                    try (ResultSet var137 = var130.executeQuery()) {
                      if (!var137.next()) {
                        return reject(var11, "UNKNOWN_PACKAGE");
                      }

                      packageItems(QuestRulesDao.parse(var137.getString(1)), var30, var8, var9, var7 != null, var110);
                    }
                  }

                  if (var110.isEmpty()) {
                    return reject(var11, "EMPTY_PACKAGE");
                  }

                  if (var110.containsKey(var88.itemId())) {
                    return reject(var11, "SELF_REWARD_PACKAGE");
                  }
                }

                int var118 = var88.count() - var8;

                try (PreparedStatement var124 = var10.prepareStatement(
                    var118 == 0
                      ? "DELETE FROM character_inventory WHERE id=? AND character_id=? AND stack_count=?"
                      : "UPDATE character_inventory SET stack_count=stack_count-" + var8 + " WHERE id=? AND character_id=? AND stack_count=?"
                  )) {
                  var124.setLong(1, var88.id());
                  var124.setLong(2, var1);
                  var124.setInt(3, var88.count());
                  if (var124.executeUpdate() != 1) {
                    throw new IllegalStateException("Input stack changed");
                  }
                }

                if (var112 != null) {
                  try (PreparedStatement var125 = var10.prepareStatement("INSERT INTO character_quest_title(character_id,title_id,source_quest) VALUES(?,?,?)")) {
                    var125.setLong(1, var1);
                    var125.setString(2, var112);
                    var125.setString(3, "item:" + var88.itemId() + ":" + var88.id());
                    var125.executeUpdate();
                  }

                  var103 = var112;
                } else {
                  for (Entry var135 : (java.lang.Iterable<Entry>)(java.lang.Iterable<?>)(var110.entrySet())) {
                    var102.addAll(RewardInventory.give(var10, var1, (String)var135.getKey(), (Integer)var135.getValue()));
                  }

                  var103 = var110.toString();
                }

                if (var106 > 0L) {
                  try (PreparedStatement var127 = var10.prepareStatement(
                      "INSERT INTO character_item_cooldown VALUES(?,?,?) ON CONFLICT(character_id,category) DO UPDATE SET expires_ms=excluded.expires_ms"
                    )) {
                    var127.setLong(1, var1);
                    var127.setString(2, var105);
                    var127.setLong(3, Math.addExact(var108, var106));
                    var127.executeUpdate();
                  }
                }

                try (PreparedStatement var128 = var10.prepareStatement(
                    "INSERT INTO character_item_use_event(event_id,character_id,item_id,inventory_id,effect,result_detail) VALUES(?,?,?,?,?,?)"
                  )) {
                  var128.setString(1, UUID.randomUUID().toString());
                  var128.setLong(2, var1);
                  var128.setString(3, var88.itemId());
                  var128.setLong(4, var88.id());
                  var128.setString(5, var97);
                  var128.setString(6, var103);
                  var128.executeUpdate();
                }

                var11.execute("COMMIT");
                return new ConsumableUseDao.Outcome("OK", var97, var88, var118, List.copyOf(var102), var103);
              }

              return reject(var11, "UNVERIFIED_CONDITION");
            }

            return reject(var11, "INVALID_OPEN_COUNT");
          }

          var87 = reject(var11, "INVALID_SLOT");
        } catch (RewardInventory.Full var79) {
          var11.execute("ROLLBACK");
          return new ConsumableUseDao.Outcome("INVENTORY_FULL", "", null, 0, List.of(), "");
        } catch (UnsupportedOperationException var80) {
          var11.execute("ROLLBACK");
          return new ConsumableUseDao.Outcome("UNSUPPORTED_PACKAGE", "", null, 0, List.of(), var80.getMessage());
        } catch (Exception var81) {
          var11.execute("ROLLBACK");
          throw var81;
        }
      }

      return var87;
    } catch (Exception var84) {
      throw new IllegalStateException("Use consumable rolled back", var84);
    }
  }

  private static ConsumableUseDao.Outcome reject(Statement var0, String var1) throws Exception {
    var0.execute("ROLLBACK");
    return new ConsumableUseDao.Outcome(var1, "", null, 0, List.of(), "");
  }

  private static void packageItems(QuestRulesDao.Value var0, String var1, int var2, Map<String, Integer> var3, boolean var4, Map<String, Integer> var5) {
    boolean var6 = var0.value("ItemPackageType").equals("SELECTION");
    if ((var0.value("ItemPackageType").isBlank() || var6) && var0.value("ItemPackageOpenType").isBlank()) {
      if (var6 && !var4) {
        throw new UnsupportedOperationException("Selection package requires the client's selected item list");
      } else if (!var6 && !var3.isEmpty()) {
        throw new UnsupportedOperationException("Unexpected selected items on direct package");
      } else {
        List var7 = var0.child("PackageLists").children().stream().filter(var0x -> var0x.child("RequireItemIds").empty()).toList();
        if (var7.size() != 1) {
          throw new UnsupportedOperationException("No unique package branch for the empty required-item key");
        } else {
          LinkedHashMap var8 = new LinkedHashMap();
          long var9 = 0L;

          for (QuestRulesDao.Value var12 : (java.lang.Iterable<QuestRulesDao.Value>)(java.lang.Iterable<?>)(var7)) {
            if (var12.child("RequireItemIds").empty()
              && var12.number("RequiredGold", 0L) == 0L
              && (var6 || var12.number("SelectionCount", 0L) == 0L)
              && var12.child("LevelRange").empty()
              && var12.child("RemainLockExpirationRange").empty()) {
              if (var6) {
                var9 = Math.addExact(var9, var12.number("SelectionCount", 0L));
              }

              ArrayList var13 = new ArrayList();
              ArrayList var14 = new ArrayList();
              double var15 = 0.0;

              for (QuestRulesDao.Value var35 : var12.child("ContainedItems").children()) {
                String var19 = var35.value("Probability");
                if (var19.isBlank()) {
                  throw new UnsupportedOperationException("Missing package probability");
                }

                double var36 = Double.parseDouble(var19);
                if (!Double.isFinite(var36) || var36 < 0.0) {
                  throw new UnsupportedOperationException("Invalid package probability");
                }

                String var37 = var35.value("InfoType");
                if (!Set.of("DEFAULT", "CLASS", "CLASS_BASESTATUS").contains(var37)) {
                  throw new UnsupportedOperationException("Unverified package info type: " + var37);
                }

                QuestRulesDao.Value var39 = var35.child("ItemList");
                if (!var37.equals("CLASS_BASESTATUS") && !var37.equals("CLASS")) {
                  if (!var35.child("ItemIdForClass").empty()) {
                    throw new UnsupportedOperationException("Unexpected class package branch");
                  }
                } else {
                  List var40 = var35.child("ItemIdForClass").children().stream().filter(var1x -> var1x.child("ClassList").strings().contains(var1)).toList();
                  if (var40.size() != 1) {
                    throw new UnsupportedOperationException("No unique package class branch");
                  }

                  var39 = ((QuestRulesDao.Value)var40.getFirst()).child("ItemList");
                }

                if (var35.children()
                  .stream()
                  .anyMatch(var0x -> !Set.of("InfoType", "Probability", "ItemList", "ItemIdForClass").contains(var0x.name()) && !var0x.empty())) {
                  throw new UnsupportedOperationException("Unverified package item modifier");
                }

                LinkedHashMap<String, Integer> var41 = new LinkedHashMap<>();

                for (QuestRulesDao.Value var26 : var39.children()) {
                  String var27 = var26.value("Id");
                  int var28 = Math.toIntExact(var26.number("Count", 0L));
                  if (var27.isBlank()
                    || var28 <= 0
                    || var26.children().stream().anyMatch(var0x -> !Set.of("Id", "Count").contains(var0x.name()) && !var0x.empty())) {
                    throw new UnsupportedOperationException("Unverified package item instance modifier");
                  }

                  var41.merge(var27, var28, Math::addExact);
                  if (var6) {
                    Integer var29 = (Integer)var8.putIfAbsent(var27, var28);
                    if (var29 != null && var29 != var28) {
                      throw new UnsupportedOperationException("Ambiguous selected-item quantity");
                    }
                  }
                }

                if (var41.isEmpty()) {
                  throw new UnsupportedOperationException("Empty package candidate");
                }

                var13.add(Map.copyOf(var41));
                var14.add(var36);
                var15 += var36;
              }

              if (var6) {
                continue;
              }

              if (Double.isFinite(var15) && !(var15 <= 0.0)) {
                for (int var34 = 0; var34 < var2; var34++) {
                  double var18 = ThreadLocalRandom.current().nextDouble(var15);
                  double var20 = 0.0;
                  int var22 = -1;

                  for (int var23 = 0; var23 < var14.size(); var23++) {
                    var20 += (Double)var14.get(var23);
                    if ((Double)var14.get(var23) > 0.0 && var18 < var20) {
                      var22 = var23;
                      break;
                    }
                  }

                  if (var22 < 0) {
                    throw new IllegalStateException("Package weighted selection missed");
                  }

                  for (Entry var24 : (java.lang.Iterable<Entry>)(java.lang.Iterable<?>)(((Map)var13.get(var22)).entrySet())) {
                    var5.merge((String)var24.getKey(), (Integer)var24.getValue(), Math::addExact);
                  }
                }
                continue;
              }

              throw new UnsupportedOperationException("No positive package selection weight");
            }

            throw new UnsupportedOperationException("Package has extra conditions");
          }

          if (var6) {
            long var30 = 0L;
            if (var9 < 1L) {
              throw new UnsupportedOperationException("Missing selected-item count");
            }

            for (Entry var32 : var3.entrySet()) {
              Integer var33 = (Integer)var8.get(var32.getKey());
              if (var33 == null || var33 < 1 || (Integer)var32.getValue() < 1 || (Integer)var32.getValue() % var33 != 0) {
                throw new UnsupportedOperationException("Selected item is not a configured class candidate");
              }

              var30 = Math.addExact(var30, (long)((Integer)var32.getValue() / var33));
              var5.merge((String)var32.getKey(), (Integer)var32.getValue(), Math::addExact);
            }

            if (var30 != Math.multiplyExact(var9, var2)) {
              throw new UnsupportedOperationException("Selected count does not match open count");
            }
          }
        }
      }
    } else {
      throw new UnsupportedOperationException("Package requires a specialized opener");
    }
  }

  public static record Outcome(String code, String effect, FeatureDb.InvRow before, int remaining, List<FeatureDb.InventoryChange> rewards, String detail) {
    public boolean ok() {
      return this.code.equals("OK");
    }
  }
}
