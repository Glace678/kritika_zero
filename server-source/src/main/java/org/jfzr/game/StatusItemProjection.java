// 【职责】只把真实已穿戴装备上的可识别数值字段合入角色面板。
// 【上下游】数值目录和已验证角色穿戴快照输入；结果加入现有面板，不生成物品。
// 【边界】忽略并记录未知/非数值附加字段，不让一个可选字段吞掉整份有效装备；不改变奖励、所有权、上限或服务器校验。
// 【复核】Phase19StatusProjectionProof，现有 WornOptionAudit 共享同一条装备贡献定义。
package org.jfzr.game;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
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
import org.jfzr.feature.FeaturePackets;
import org.jfzr.feature.Phase3Gear;
import org.jfzr.feature.TitleSelection;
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

  String guildSkillRevision(long characterId) throws SQLException {
    if (characterId <= 0L) {
      return "0";
    }
    try (Connection conn = db.open()) {
      if (!TradeModels.tableExists(conn, "guild_member")
          || !TradeModels.tableExists(conn, "guild_skill_state")) {
        return "0";
      }
      String sql = "SELECT m.guild_id, COUNT(s.skill_id), COALESCE(SUM(s.level), 0), "
          + "COALESCE(SUM(s.buff_active), 0), COALESCE(SUM(s.expiration_time_ms), 0), "
          + "COALESCE(MAX(s.expiration_time_ms), 0), COALESCE(MAX(s.updated_at), 0) "
          + "FROM guild_member m LEFT JOIN guild_skill_state s ON s.guild_id = m.guild_id "
          + "WHERE m.character_id = ? GROUP BY m.guild_id";
      try (PreparedStatement query = conn.prepareStatement(sql)) {
        query.setLong(1, characterId);
        try (ResultSet rs = query.executeQuery()) {
          return rs.next()
              ? rs.getLong(1) + ":" + rs.getLong(2) + ":" + rs.getLong(3) + ":" + rs.getLong(4)
                  + ":" + rs.getLong(5) + ":" + rs.getLong(6) + ":" + rs.getLong(7)
              : "0";
        }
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
    apply(0L, stats, fields, types, item, rank, P12Context.EMPTY);
  }

  void apply(long characterId, Map<String, Double> stats, Map<String, Metadata> fields,
      Map<String, String> types, EquipmentSnapshot.Item item, int rank) {
    apply(characterId, stats, fields, types, item, rank, P12Context.EMPTY);
  }

  void apply(long characterId, Map<String, Double> stats, Map<String, Metadata> fields,
      Map<String, String> types, EquipmentSnapshot.Item item, int rank, P12Context p12) {
    if (item.maxDurability() > 0.0F && item.durability() <= 0.0F) {
      return;
    }
    for (var field : item.baseStatus().entrySet()) {
      String key = field.getKey();
      float raw = field.getValue();
      if (!usable(characterId, item, "BASE", key, raw, fields, types)) {
        continue;
      }
      double value = db.solo().equipment(key, ZenithWeaponCurve.statRank(item, key, rank), raw);
      if (usable(characterId, item, "BASE", key, value, fields, types)) {
        stats.merge(key, value, Double::sum);
      }
    }
    applyPanelAttackPower(characterId, stats, fields, types, item, rank);
    for (var field : item.status().entrySet()) {
      String key = field.getKey();
      float raw = field.getValue();
      if (!usesItemStatus(item, key)
          || !usable(characterId, item, "STATUS", key, raw, fields, types)) {
        continue;
      }
      double effective = effectiveItemStatus(db, item, rank, key, raw);
      if (usable(characterId, item, "STATUS", key, effective, fields, types)) {
        stats.merge(key, effective, Double::sum);
      }
    }
    for (var bonus : collectItemP12Bonuses(item, p12).entrySet()) {
      String key = bonus.getKey();
      if (usable(characterId, item, "P12", key, bonus.getValue(), fields, types)) {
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

  static long nextExpiryEpochMs(Database db, long characterId, Phase3Gear.Revision rev,
      List<TitleSelection.SelectedDetail> titles) throws Exception {
    return nextExpiryEpochMs(db, characterId, rev, titles, System.currentTimeMillis());
  }

  static long nextExpiryEpochMs(Database db, long characterId, Phase3Gear.Revision rev,
      List<TitleSelection.SelectedDetail> titles, long nowMs) throws Exception {
    long earliest = earliestEquippedExpiryMs(db, characterId);
    earliest = Math.min(earliest, earliestGuildSkillExpiryMs(db, characterId, nowMs));
    for (TitleSelection.SelectedDetail detail : titles) {
      if (detail.expiresAt() > 0L) {
        earliest = Math.min(earliest, detail.expiresAt() * 1000L);
      }
    }
    if (rev != null && rev.active() && rev.expiry() != null) {
      LocalDateTime vipExpire = FeaturePackets.parseExpire(rev.expiry());
      if (vipExpire != null) {
        long vipMs = vipExpire.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        earliest = Math.min(earliest, vipMs);
      }
    }
    return earliest;
  }

  private static long earliestGuildSkillExpiryMs(Database db, long characterId, long nowMs)
      throws SQLException {
    if (characterId <= 0L) {
      return Long.MAX_VALUE;
    }
    try (Connection conn = db.open()) {
      if (!TradeModels.tableExists(conn, "guild_member")
          || !TradeModels.tableExists(conn, "guild_skill_state")) {
        return Long.MAX_VALUE;
      }
      String sql = "SELECT MIN(s.expiration_time_ms) FROM guild_member m "
          + "JOIN guild_skill_state s ON s.guild_id = m.guild_id "
          + "WHERE m.character_id = ? AND s.level > 0 AND s.buff_active <> 0 "
          + "AND s.expiration_time_ms > ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, characterId);
        ps.setLong(2, nowMs);
        try (ResultSet rows = ps.executeQuery()) {
          return rows.next() && rows.getObject(1) != null ? rows.getLong(1) : Long.MAX_VALUE;
        }
      }
    }
  }

  private static long earliestEquippedExpiryMs(Database db, long characterId) throws Exception {
    try (Connection conn = db.open()) {
      if (!TradeModels.tableExists(conn, "character_equipment")
          || !TradeModels.tableExists(conn, "character_inventory")
          || !TradeModels.columnExists(conn, "character_inventory", "expire_time")) {
        return Long.MAX_VALUE;
      }
      String sql = "SELECT MIN(CAST((julianday(v.expire_time) - 2440587.5) * 86400000.0 AS"
          + " INTEGER)) FROM character_equipment e JOIN character_inventory v ON"
          + " v.id=e.instance_id AND v.character_id=e.character_id WHERE e.character_id=? AND"
          + " v.equipped=1 AND coalesce(v.expire_time,'')<>'' AND"
          + " julianday(v.expire_time)>julianday('now')";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, characterId);
        try (ResultSet rows = ps.executeQuery()) {
          if (rows.next() && rows.getObject(1) != null) {
            return rows.getLong(1);
          }
        }
      }
    }
    return Long.MAX_VALUE;
  }

  private void applyPanelAttackPower(long characterId, Map<String, Double> stats,
      Map<String, Metadata> fields, Map<String, String> types,
      EquipmentSnapshot.Item item, int rank) {
    Double rawPanel = item.panelAttackPower();
    if (rawPanel == null) {
      return;
    }
    if (!usable(characterId, item, "PANEL", "AttackPower", rawPanel, fields, types)) {
      return;
    }
    if (rawPanel < 0.0) {
      if (skipped.add("panelAttackPower:" + item.definitionId())) {
        LOG.warn("Omitting invalid panelAttackPower={} for equipment {}", rawPanel, item.definitionId());
      }
      return;
    }
    double scaled = db.solo().equipment("AttackPower", rank, rawPanel);
    if (usable(characterId, item, "PANEL", "AttackPower", scaled, fields, types)) {
      stats.merge("AttackPower", scaled, Double::sum);
    }
  }

  private boolean usable(long characterId, EquipmentSnapshot.Item item, String kind, String key,
      double value, Map<String, Metadata> fields, Map<String, String> types) {
    StatusStatBounds.CheckResult check =
        StatusStatBounds.checkItemValue(key, value, fields.get(key), types.get(key), true);
    if (check.ok()) {
      return true;
    }
    if (check.disposition() == StatusStatBounds.Disposition.REJECTED_UNSUPPORTED_TYPE) {
      if (skipped.add(key)) {
        LOG.warn("Omitting unsupported optional equipment field: {}", key);
      }
      return false;
    }
    LOG.warn(
        "[StatusItemProjection] characterId={} instanceId={} slot={} kind={} stat={} rawValue={} min={} max={} disposition={}",
        characterId, item.inventoryId(), item.slot(), kind, key, value, check.min(), check.max(),
        check.disposition());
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
