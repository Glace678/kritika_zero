// 【职责】只把真实已穿戴装备上的可识别数值字段合入角色面板。
// 【上下游】数值目录和已验证角色穿戴快照输入；结果加入现有面板，不生成物品。
// 【边界】忽略并记录未知/非数值附加字段，不让一个可选字段吞掉整份有效装备；不改变奖励、所有权、上限或服务器校验。
// 【复核】Phase19StatusProjectionProof，现有 WornOptionAudit 共享同一条装备贡献定义。
package org.jfzr.game;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.VipEffectsDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.JewelRuleCatalog;
import org.jfzr.feature.JewelSocketService;
import org.jfzr.feature.ReforgeDiceService;
import org.jfzr.feature.StarEngraveRuleCatalog;
import org.jfzr.feature.StarEngraveService;
import org.jfzr.game.PlayerStatusCalculator.Metadata;
import org.jfzr.protocol.P12ItemWireHelper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class StatusItemProjection {
  private static final Logger LOG = LoggerFactory.getLogger(StatusItemProjection.class);
  private final Database db;
  private final Map<Long, Set<String>> equipmentKeys = new HashMap<>();
  private final Set<String> enhancementWarnings = new HashSet<>();
  private final Set<String> skipped = new HashSet<>();

  record P12Context(
      Map<Long, JewelSocketService.ItemSocketState> sockets,
      Map<Long, P12ItemWireHelper.StarEngraveData> starEngraves,
      Map<Long, Map<Integer, String>> diceOptions,
      JewelRuleCatalog.Rules jewelRules,
      Optional<StarEngraveRuleCatalog.RuleSet> starRules) {
    static final P12Context EMPTY =
        new P12Context(Map.of(), Map.of(), Map.of(), JewelRuleCatalog.Rules.EMPTY, Optional.empty());
  }

  StatusItemProjection(Database db) {
    this.db = db;
  }

  String p12Revision(long characterId) throws SQLException {
    if (characterId <= 0L || characterId > Integer.MAX_VALUE) {
      return "0";
    }
    int cid = (int) characterId;
    try (Connection conn = db.open()) {
      String j = aggregateRevision(
          conn,
          "p12_item_jewel_sockets",
          "SELECT COUNT(*), COALESCE(MAX(updated_at), 0), COALESCE(SUM(socket_count), 0), "
              + "COALESCE(SUM(LENGTH(primary_jewel_id) + LENGTH(secondary_jewel_id)), 0) "
              + "FROM p12_item_jewel_sockets WHERE character_id = ?",
          cid);
      String s = aggregateRevision(
          conn,
          "p12_item_star_engrave",
          "SELECT COUNT(*), COALESCE(MAX(updated_at), 0), COALESCE(SUM(star_level), 0), 0 "
              + "FROM p12_item_star_engrave WHERE character_id = ?",
          cid);
      String d = aggregateRevision(
          conn,
          "p12_dice_reforge_state",
          "SELECT COUNT(*), COALESCE(MAX(updated_at), 0), COALESCE(SUM(reforge_count), 0), 0 "
              + "FROM p12_dice_reforge_state WHERE character_id = ?",
          cid);
      return "j=" + j + "|s=" + s + "|d=" + d;
    }
  }

  private static String aggregateRevision(Connection conn, String table, String sql, int cid)
      throws SQLException {
    if (!TradeModels.tableExists(conn, table)) {
      return "0";
    }
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setInt(1, cid);
      try (ResultSet rs = query.executeQuery()) {
        if (!rs.next()) {
          return "0";
        }
        return rs.getLong(1) + ":" + rs.getLong(2) + ":" + rs.getLong(3) + ":" + rs.getLong(4);
      }
    }
  }

  P12Context loadP12Context(long characterId) throws SQLException {
    if (characterId <= 0L || characterId > Integer.MAX_VALUE) {
      return P12Context.EMPTY;
    }
    int cid = (int) characterId;
    try (Connection conn = db.open()) {
      Map<Long, JewelSocketService.ItemSocketState> sockets =
          JewelSocketService.loadCharacterSocketStates(conn, cid);
      Map<Long, P12ItemWireHelper.StarEngraveData> stars =
          StarEngraveService.loadCharacterStarEngraveData(conn, cid);
      Map<Long, Map<Integer, String>> dice =
          ReforgeDiceService.loadCharacterDiceEventOptions(conn, cid);
      if (sockets.isEmpty() && stars.isEmpty() && dice.isEmpty()) {
        return P12Context.EMPTY;
      }
      return new P12Context(
          sockets, stars, dice, JewelRuleCatalog.current(), StarEngraveRuleCatalog.current());
    }
  }

  Set<String> initializeStatusKeys(Map<String, Double> stats, Map<String, Metadata> fields,
      Map<String, String> types, VipEffectsDao vip, EquipmentSnapshot equipment) {
    return initializeStatusKeys(stats, fields, types, vip, equipment, P12Context.EMPTY);
  }

  Set<String> initializeStatusKeys(Map<String, Double> stats, Map<String, Metadata> fields,
      Map<String, String> types, VipEffectsDao vip, EquipmentSnapshot equipment, P12Context p12) {
    for (String key : vip.allStatusKeys()) {
      stats.putIfAbsent(key, 0.0);
    }
    var keys = equipmentKeys.computeIfAbsent(equipment.characterId(), ignored -> new TreeSet<>());
    for (var item : equipment.items()) {
      keys.addAll(item.status().keySet());
      keys.addAll(item.baseStatus().keySet());
      keys.addAll(collectItemP12Bonuses(item, p12).keySet());
      if (!db.solo().enabled() && item.enhanceLevel() != 0 && enhancementWarnings.add(item.definitionId())) {
        LOG.warn("Unknown resolved enhancement contribution for equipment {}", item.definitionId());
      }
    }
    for (String key : keys) {
      Metadata field = fields.get(key);
      if (field != null && field.numeric() || types.containsKey(key)) {
        stats.putIfAbsent(key, 0.0);
      }
    }
    return keys;
  }

  void apply(Map<String, Double> stats, Map<String, Metadata> fields, Map<String, String> types,
      EquipmentSnapshot.Item item, int rank) {
    apply(stats, fields, types, item, rank, P12Context.EMPTY);
  }

  void apply(Map<String, Double> stats, Map<String, Metadata> fields, Map<String, String> types,
      EquipmentSnapshot.Item item, int rank, P12Context p12) {
    for (var field : item.baseStatus().entrySet()) {
      String key = field.getKey();
      if (usable(key, field.getValue(), fields, types)) {
        double value = db.solo().equipment(key, ZenithWeaponCurve.statRank(item, key, rank), field.getValue());
        stats.merge(key, value, Double::sum);
      }
    }
    if (item.panelAttackPower() != null) {
      stats.merge("AttackPower", db.solo().equipment("AttackPower", rank, item.panelAttackPower()), Double::sum);
    }
    for (var field : item.status().entrySet()) {
      String key = field.getKey();
      if (usesItemStatus(item, key) && usable(key, field.getValue(), fields, types)) {
        stats.merge(key, effectiveItemStatus(db, item, rank, key, field.getValue()), Double::sum);
      }
    }
    for (var bonus : collectItemP12Bonuses(item, p12).entrySet()) {
      String key = bonus.getKey();
      if (usable(key, bonus.getValue(), fields, types)) {
        stats.merge(key, bonus.getValue().doubleValue(), Double::sum);
      }
    }
  }

  private Map<String, Float> collectItemP12Bonuses(EquipmentSnapshot.Item item, P12Context p12) {
    if (item == null || item.inventoryId() <= 0L || p12 == null) {
      return Map.of();
    }
    Map<String, Float> bonuses = new LinkedHashMap<>();
    addJewelBonuses(bonuses, p12.sockets().get(item.inventoryId()), p12.jewelRules());
    addStarEngraveBonuses(bonuses, p12.starEngraves().get(item.inventoryId()), p12.starRules());
    addDiceOptionBonuses(bonuses, p12.diceOptions().get(item.inventoryId()));
    return bonuses;
  }

  private static void addJewelBonuses(
      Map<String, Float> out, JewelSocketService.ItemSocketState state, JewelRuleCatalog.Rules rules) {
    if (state == null || rules == null) {
      return;
    }
    mergeJewelSpec(out, rules.findJewel(state.primaryJewelId()));
    mergeJewelSpec(out, rules.findJewel(state.secondaryJewelId()));
  }

  private static void mergeJewelSpec(Map<String, Float> out, JewelRuleCatalog.JewelSpec spec) {
    if (spec == null || spec.statusBonuses().isEmpty()) {
      return;
    }
    for (var entry : spec.statusBonuses().entrySet()) {
      out.merge(entry.getKey(), entry.getValue(), Float::sum);
    }
  }

  private static void addStarEngraveBonuses(
      Map<String, Float> out,
      P12ItemWireHelper.StarEngraveData data,
      Optional<StarEngraveRuleCatalog.RuleSet> ruleSet) {
    if (data == null || data.level() <= 0 || ruleSet == null || ruleSet.isEmpty()) {
      return;
    }
    for (var entry : ruleSet.get().statusBonusesForLevel(data.level()).entrySet()) {
      out.merge(entry.getKey(), entry.getValue(), Float::sum);
    }
  }

  private void addDiceOptionBonuses(Map<String, Float> out, Map<Integer, String> options) {
    if (options == null || options.isEmpty()) {
      return;
    }
    for (String optionId : options.values()) {
      for (var entry : ReforgeDiceService.resolveEventOptionBonuses(db, optionId).entrySet()) {
        out.merge(entry.getKey(), entry.getValue(), Float::sum);
      }
    }
  }

  private boolean usable(String key, float value, Map<String, Metadata> fields, Map<String, String> types) {
    var known = fields.get(key);
    String type = known == null ? types.get(key) : known.type();
    if (Float.isFinite(value) && PlayerStatusCalculator.numeric(type)) {
      return true;
    }
    if (skipped.add(key)) {
      LOG.warn("Omitting unsupported optional equipment field: {}", key);
    }
    return false;
  }

  static boolean usesItemStatus(EquipmentSnapshot.Item item, String key) {
    // A separately sourced primary AttackPower overrides the generic option map.
    return !"AttackPower".equals(key) || item.panelAttackPower() == null;
  }

  static double effectiveItemStatus(
      Database db, EquipmentSnapshot.Item item, int primaryRank, String key, float input) {
    return db.solo().equipment(key, ZenithWeaponCurve.statRank(item, key, primaryRank), input);
  }

}
