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
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.VipEffectsDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.FeaturePackets;
import org.jfzr.feature.Phase3Gear;
import org.jfzr.feature.TitleSelection;
import org.jfzr.game.PlayerStatusCalculator.Metadata;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class StatusItemProjection {
  private static final Logger LOG = LoggerFactory.getLogger(StatusItemProjection.class);
  private final Database db;
  private final Map<Long, Set<String>> equipmentKeys = new HashMap<>();
  private final Set<String> enhancementWarnings = new HashSet<>();
  private final Set<String> skipped = new HashSet<>();

  StatusItemProjection(Database db) {
    this.db = db;
  }

  Set<String> initializeStatusKeys(Map<String, Double> stats, Map<String, Metadata> fields,
      Map<String, String> types, VipEffectsDao vip, EquipmentSnapshot equipment) {
    for (String key : vip.allStatusKeys()) {
      stats.putIfAbsent(key, 0.0);
    }
    var keys = equipmentKeys.computeIfAbsent(equipment.characterId(), ignored -> new TreeSet<>());
    for (var item : equipment.items()) {
      keys.addAll(item.status().keySet());
      keys.addAll(item.baseStatus().keySet());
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
    apply(0L, stats, fields, types, item, rank);
  }

  void apply(long characterId, Map<String, Double> stats, Map<String, Metadata> fields,
      Map<String, String> types, EquipmentSnapshot.Item item, int rank) {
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
  }

  static long nextExpiryEpochMs(Database db, long characterId, Phase3Gear.Revision rev,
      List<TitleSelection.SelectedDetail> titles) throws Exception {
    long earliest = earliestEquippedExpiryMs(db, characterId);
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
