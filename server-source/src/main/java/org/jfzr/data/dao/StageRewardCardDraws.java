// 【模块职责】沿用原版随机源、卡牌、金币及装备定义采样每张卡的内容。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.balance.EnhanceService;
import org.jfzr.balance.RunMetrics;
import org.jfzr.balance.SoloLootPolicy;

final class StageRewardCardDraws {
  private StageRewardCardDraws() {}

  static void drawSettlementCards(StageSettlementDao owner, Connection db, long character,
      String runId, String stageId, String difficulty, String rank, int cardCount,
      RunMetrics.Snapshot stats, StageSettlementDao.SettlementStage stage,
      StageSettlementDao.SettlementRules rules) throws Exception {
    for (int card = 0; card < cardCount; card++) {
      for (int slot = 0; slot < rules.count(); slot++) {
        int rewardType = slot == 0 ? 0 : 2;
        var rule = slot == 0 ? rules.base() : rules.vip();
        var reward = owner.sample(db, rule, stageId, stage.level(), rank,
            stage.levelRange(), rewardType, character);
        if (owner.db.solo().enabled()) {
          reward = soloReward(owner, db, character, stageId, difficulty, rank, stats, stage, slot, reward);
        }
        StageSettlementHistory.save(owner, db, character, runId, card, slot, reward);
      }
    }
  }

  private static StageSettlementDao.Reward soloReward(StageSettlementDao owner, Connection db,
      long character, String stageId, String difficulty, String clearRank, RunMetrics.Snapshot stats,
      StageSettlementDao.SettlementStage stage, int slot, StageSettlementDao.Reward reward) throws Exception {
    int tier = SoloLootPolicy.difficulty(difficulty);
    int rating = SoloLootPolicy.rank(stats == null ? clearRank : stats.tier());
    boolean template = reward.kind().equals("ITEM") && owner.soloLoot.template(db, reward.itemId());
    boolean empty = reward.kind().equals("NONE");
    if ((template || empty) && stageId.matches("Ep0[456]Stage[0-9A-F]{2}")
        && stage.levelRange() != null && !stage.levelRange().isBlank()) {
      int[] levels = StageSettlementRules.range(stage.levelRange());
      var setGear = owner.soloLoot.clearSet(db, character, stageId, levels[0], levels[1], tier, owner.random);
      if (setGear != null) {
        return fromSoloGear(setGear, slot);
      }
    }
    if (template || (empty && owner.random.nextInt(100) < 30 + 7 * tier + 6 * rating)) {
      var gearOwner = SoloLootPolicy.owner(db, character);
      var ticket = SoloLootPolicy.ticket(owner.random, owner.db.solo().world(), tier, rating, 0, false);
      var gear = owner.soloLoot.pick(db, gearOwner, stage.level(), ticket, owner.random);
      return gear == null ? reward : fromSoloGear(gear, slot);
    }
    if (empty && owner.random.nextInt(100) < 20 + tier * 4 + rating * 3) {
      return StageSettlementRules.specific(owner, db, EnhanceService.MATERIAL, 1, slot == 0 ? 0 : 2);
    }
    return reward;
  }

  static StageSettlementDao.Reward sampleSettlementGold(StageSettlementDao owner, Connection db,
      QuestRulesDao.Value rule, int level, String rank, int rewardType) throws Exception {
    String range = rule.child("Gold").value("AmountRange");
    if (range.isBlank()) {
      range = originalGoldRange(db, level, rank);
    }
    long amount = StageSettlementRules.between(owner, range);
    return new StageSettlementDao.Reward("GOLD", "", 0, amount, "", 0, 0L, rewardType, null, Map.of());
  }

  private static String originalGoldRange(Connection db, int level, String rank) throws Exception {
    String sql = """
        SELECT GoldRange FROM StageRewardGoldElement
        WHERE CAST(StageLevel AS INTEGER)=? AND ClearRank=? ORDER BY row_id LIMIT 1
        """;
    try (var query = db.prepareStatement(sql)) {
      query.setInt(1, level);
      query.setString(2, rank);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing stage reward gold range");
        }
        return rows.getString(1);
      }
    }
  }

  static StageSettlementDao.Reward sampleSpecificSettlementReward(StageSettlementDao owner, Connection db,
      List<QuestRulesDao.Value> entries, int choice, String stageId, int level, int rewardType) throws Exception {
    var drop = entries.get(choice - 3);
    if (!permitsStage(drop.child("DropCondition"), stageId, level)) {
      return StageSettlementDao.emptyReward(rewardType);
    }
    String item = drop.value("Id");
    if (item.isBlank()) {
      item = drop.value("ItemId");
    }
    String quantity = drop.value("DropCount");
    int count = (int) StageSettlementRules.between(owner, quantity.isBlank() ? "(1,1)" : quantity);
    if (count == 0) {
      return StageSettlementDao.emptyReward(rewardType);
    }
    return StageSettlementRules.specific(owner, db, item, count, rewardType);
  }

  private static boolean permitsStage(QuestRulesDao.Value condition, String stageId, int level) {
    List<String> ids = condition.child("StageIds").strings();
    String alternatives = condition.value("StageIds");
    if (!ids.isEmpty() && !ids.contains(stageId)) {
      return false;
    }
    if (!alternatives.isBlank() && !Arrays.asList(alternatives.split("\\|")).contains(stageId)) {
      return false;
    }
    String levels = condition.value("StageLevelRange");
    if (levels.isBlank()) {
      return true;
    }
    int[] range = StageSettlementRules.range(levels);
    return level >= range[0] && level <= range[1];
  }

  static StageSettlementDao.Reward sampleSettlementEquipment(StageSettlementDao owner, Connection db,
      QuestRulesDao.Value rule, String equipmentLevels, int rewardType, long character) throws Exception {
    var equip = rule.child("Equipable");
    String part = weightedField(owner, equip.child("EquipPartProbabilities"), "EquipPart");
    String grade = weightedField(owner, equip.child("GradeProbability"), "ItemGrade");
    var creation = equip.child("CreateTypeProbabilities");
    double uniqueWeight = RewardInputs.number(creation.value("UniqueType"), 0.0);
    double randomWeight = RewardInputs.number(creation.value("RandomType"), 0.0);
    boolean randomType = StageSettlementRules.choose(owner, List.of(randomWeight, uniqueWeight)) == 0;
    int[] levels = StageSettlementRules.range(equipmentLevels);
    boolean solo = owner.db.solo().enabled();
    boolean actualRandomType = randomType;
    var candidates = equipmentRows(db, part, grade, levels, character, actualRandomType, solo);
    double alternateWeight = actualRandomType ? uniqueWeight : randomWeight;
    if (candidates.isEmpty() && alternateWeight > 0.0) {
      actualRandomType = !actualRandomType;
      candidates = equipmentRows(db, part, grade, levels, character, actualRandomType, solo);
    }
    if (!candidates.isEmpty()) {
      long row = candidates.get(owner.random.nextInt(candidates.size()));
      return equipmentReward(db, row, actualRandomType, grade, rewardType);
    }
    if (solo) {
      return StageSettlementRules.specific(owner, db, EnhanceService.MATERIAL, 2, rewardType);
    }
    throw new IllegalStateException(
        "No configured settlement equipment: " + part + "/" + grade + "/" + equipmentLevels);
  }

  private static String weightedField(StageSettlementDao owner, QuestRulesDao.Value table, String field) {
    var rows = table.children();
    var weights = rows.stream().map(row -> RewardInputs.number(row.value("Probability"), 0.0)).toList();
    return rows.get(StageSettlementRules.choose(owner, weights)).value(field);
  }

  private static List<Long> equipmentRows(Connection db, String part, String grade, int[] levels,
      long character, boolean randomType, boolean solo) throws Exception {
    if (randomType && !MonsterCategoryDrops.tableExists(db, "stage_settlement_template_status")) {
      return List.of();
    }
    String from = randomType
        ? "src_file='Item/Equipment_Random.xml' AND EquipInfo_EquipPart=?"
        : "EquipInfo_EquipPart=?";
    String filter = buildEquipmentFilter(db, randomType);
    String category = solo ? """
         AND (COALESCE(EquipInfo_EquipCategory,'')='' OR EXISTS(
         SELECT 1 FROM game_character ch JOIN class_equip_category ce ON ce.class_type=ch.class_id
         WHERE ch.id=? AND ce.category=ItemInfo.EquipInfo_EquipCategory))
        """ : "";
    String sql = "SELECT row_id FROM ItemInfo WHERE " + from + " AND CAST(ItemLevel AS INTEGER) BETWEEN ? AND ?"
        + filter + category + " ORDER BY row_id";
    var ids = new ArrayList<Long>();
    try (var query = db.prepareStatement(sql)) {
      query.setString(1, part);
      query.setInt(2, levels[0]);
      query.setInt(3, levels[1]);
      if (!randomType) {
        query.setString(4, grade);
      }
      if (solo) {
        query.setLong(randomType ? 4 : 5, character);
      }
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          ids.add(rows.getLong(1));
        }
      }
    }
    return ids;
  }

  private static String buildEquipmentFilter(Connection db, boolean randomType) throws SQLException {
    if (randomType) {
      String statusCond = hasItemInfoColumn(db, "StatusCondition_key")
          ? " AND COALESCE(trim(StatusCondition_key),'')=''"
          : "";
      return statusCond
          + " AND EXISTS(SELECT 1 FROM stage_settlement_template_status s WHERE s.item_id=ItemInfo.Id)";
    }
    String tabFilter = hasItemInfoColumn(db, "InventoryTab")
        ? " AND COALESCE(InventoryTab,'')='EQUIPMENT_TAB'"
        : "";
    return " AND Grade=?"
        + tabFilter
        + " AND COALESCE(lower(NoDropFromStageClear),'false') NOT IN ('true','1')"
        + " AND COALESCE(lower(EquipInfo_IsTemplateItem),'false') NOT IN ('true','1')";
  }

  private static boolean hasItemInfoColumn(Connection db, String columnName) throws SQLException {
    try (Statement statement = db.createStatement();
        ResultSet rows = statement.executeQuery("PRAGMA table_info(ItemInfo)")) {
      while (rows.next()) {
        if (columnName.equalsIgnoreCase(rows.getString(2))) {
          return true;
        }
      }
    }
    return false;
  }

  private static StageSettlementDao.Reward equipmentReward(Connection db, long row, boolean randomType,
      String grade, int rewardType) throws Exception {
    String item;
    int level;
    try (var query = db.prepareStatement("SELECT Id,ItemLevel FROM ItemInfo WHERE row_id=?")) {
      query.setLong(1, row);
      try (var result = query.executeQuery()) {
        if (!result.next()) {
          throw new IllegalStateException("Missing selected settlement equipment row " + row);
        }
        item = result.getString(1);
        level = result.getInt(2);
      }
    }
    Map<String, Double> statuses = randomType
        ? templateStatuses(db, item, level + gradeBonus(db, grade)) : Map.of();
    return new StageSettlementDao.Reward("ITEM", item, 1, 0L, grade, level, row, rewardType, null, statuses);
  }

  private static int gradeBonus(Connection db, String grade) throws Exception {
    String sql = """
        SELECT BonusItemLevel FROM ItemGrade WHERE src_file='Item/ItemGrade.xml' AND Id=? ORDER BY row_id LIMIT 1
        """;
    try (var query = db.prepareStatement(sql)) {
      query.setString(1, grade);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static Map<String, Double> templateStatuses(Connection db, String itemId, int level) throws Exception {
    String sql = """
        SELECT t.status_key,t.weight,l.factor FROM stage_settlement_template_status t
        LEFT JOIN equipment_level_status l ON l.status_key=t.status_key AND l.level=? WHERE t.item_id=?
        """;
    try (var query = db.prepareStatement(sql)) {
      query.setInt(1, level);
      query.setString(2, itemId);
      try (var rows = query.executeQuery()) {
        return weightedStatuses(db, rows, level);
      }
    }
  }

  private static Map<String, Double> weightedStatuses(Connection db, ResultSet rows, int level) throws Exception {
    var result = new TreeMap<String, Double>();
    while (rows.next()) {
      String statusKey = rows.getString(1);
      double weight = rows.getDouble(2);
      double factor = rows.getDouble(3);
      if (rows.wasNull() || !Double.isFinite(factor)) {
        Double fallback = resolveTemplateFactor(db, statusKey, level);
        if (fallback == null) {
          throw new IllegalStateException("Missing equipment level/grade status factor");
        }
        factor = fallback;
      }
      double resolved = weight * factor;
      if (!Double.isFinite(resolved)) {
        throw new IllegalStateException("Missing equipment level/grade status factor");
      }
      result.put(statusKey, resolved);
    }
    return Map.copyOf(result);
  }

  private static Double resolveTemplateFactor(Connection db, String statusKey, int effectiveLevel) throws Exception {
    if ("AttackPower".equals(statusKey)) {
      Double attackPower = queryAttackPowerFallback(db, effectiveLevel);
      if (attackPower != null) {
        return attackPower;
      }
    }
    return queryMaxLevelFactor(db, statusKey, effectiveLevel);
  }

  private static Double queryAttackPowerFallback(Connection db, int effectiveLevel) throws Exception {
    if (!MonsterCategoryDrops.tableExists(db, "item_status_by_level")) {
      return null;
    }
    String sql = "SELECT attack_power FROM item_status_by_level WHERE level<=? ORDER BY level DESC LIMIT 1";
    try (PreparedStatement query = db.prepareStatement(sql)) {
      query.setInt(1, effectiveLevel);
      return readSingleFiniteDouble(query);
    }
  }

  private static Double queryMaxLevelFactor(Connection db, String statusKey, int effectiveLevel) throws Exception {
    if (!MonsterCategoryDrops.tableExists(db, "equipment_level_status")) {
      return null;
    }
    String sql = "SELECT factor FROM equipment_level_status"
        + " WHERE status_key=? AND level<=? ORDER BY level DESC LIMIT 1";
    try (PreparedStatement query = db.prepareStatement(sql)) {
      query.setString(1, statusKey);
      query.setInt(2, effectiveLevel);
      return readSingleFiniteDouble(query);
    }
  }

  private static Double readSingleFiniteDouble(PreparedStatement query) throws Exception {
    try (ResultSet rows = query.executeQuery()) {
      if (!rows.next()) {
        return null;
      }
      double value = rows.getDouble(1);
      return !rows.wasNull() && Double.isFinite(value) ? value : null;
    }
  }

  private static StageSettlementDao.Reward fromSoloGear(SoloLootPolicy.Gear gear, int slot) {
    return new StageSettlementDao.Reward(
        "ITEM",
        gear.id(),
        1,
        0,
        gear.grade(),
        gear.level(),
        gear.row(),
        slot == 0 ? 0 : 2,
        null,
        gear.stats());
  }
}
