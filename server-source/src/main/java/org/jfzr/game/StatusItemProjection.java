// 【职责】只把真实已穿戴装备上的可识别数值字段合入角色面板。
// 【上下游】数值目录和已验证角色穿戴快照输入；结果加入现有面板，不生成物品。
// 【边界】忽略并记录未知/非数值附加字段，不让一个可选字段吞掉整份有效装备；不改变奖励、所有权、上限或服务器校验。
// 【复核】Phase19StatusProjectionProof，现有 WornOptionAudit 共享同一条装备贡献定义。
package org.jfzr.game;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.VipEffectsDao;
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
    for (var field : item.baseStatus().entrySet()) {
      String key = field.getKey();
      if (usable(key, field.getValue(), fields, types)) {
        double value = db.solo().equipment(key, ZenithWeaponCurve.statRank(item, key, rank), field.getValue());
        stats.merge(key, value, Double::sum);
      }
    }
    Double panelAttackPower = item.panelAttackPower();
    if (panelAttackPower != null) {
      if (Double.isFinite(panelAttackPower) && panelAttackPower >= 0.0) {
        stats.merge("AttackPower", db.solo().equipment("AttackPower", rank, panelAttackPower), Double::sum);
      } else if (skipped.add("panelAttackPower:" + item.definitionId())) {
        LOG.warn("Omitting invalid panelAttackPower={} for equipment {}", panelAttackPower, item.definitionId());
      }
    }
    for (var field : item.status().entrySet()) {
      String key = field.getKey();
      if (usesItemStatus(item, key) && usable(key, field.getValue(), fields, types)) {
        stats.merge(key, effectiveItemStatus(db, item, rank, key, field.getValue()), Double::sum);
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
