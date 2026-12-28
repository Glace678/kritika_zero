// 【模块职责】从已穿戴装备与满足门槛的套装部位汇总属性。
// 【上游入口与下游输出】Phase3Gear 提供同一人物快照及连接，返回不可变数值映射。
// 【线程模型与不变量】仅在调用内汇总，不写入背包、装备、角色基础数值。
// 【安全修改指南（供人类与轻量 AI 阅读）】核对外观栏不加成、有效部位去重、套装阈值与原始数值。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import org.jfzr.feature.Phase3Gear.Worn;
import static org.jfzr.feature.Phase3Gear.part;

final class WardrobeStatusBonuses {
  private WardrobeStatusBonuses() {}

  private static void applyAvatarSetRows(
      java.sql.PreparedStatement findEquipmentSetInfo, Set<String> parts, Map<String, Double> stats)
      throws SQLException {
    try (var rows = findEquipmentSetInfo.executeQuery()) {
      while (rows.next()) {
        var eligible = new HashSet<>(parts);
        if (rows.getString(5) != null) {
          eligible.retainAll(List.of(rows.getString(5).split("\\|")));
        }
        if (eligible.size() >= rows.getInt(1) && "ADD".equals(rows.getString(3))) {
          stats.merge(rows.getString(2), rows.getDouble(4), Double::sum);
        }
      }
    }
  }

  private static void applyAvatarSetBonuses(
      Connection connection, Map<String, Set<String>> counts, Map<String, Double> stats)
      throws SQLException {
    if (counts.isEmpty()) {
      return;
    }
    try (var findEquipmentSetInfo =
        connection.prepareStatement(
            "SELECT e.MinEquipedCount,s.Id,s.IncreaseType,s.Value,t.EquipParts FROM"
                + " EquipmentSetInfo t JOIN EquipEffectInfo e ON"
                + " e._parent_table='EquipmentSetInfo' AND e._parent_row_id=CAST(t.row_id AS"
                + " TEXT) JOIN IncreaseStatus s ON s._parent_table='EquipEffectInfo' AND"
                + " s._parent_row_id=CAST(e.row_id AS TEXT) WHERE t.Id=? AND"
                + " t.src_file='Item/EquipmentSetAvatarInfo_CN.xml' ORDER BY"
                + " e.row_id,s.row_id")) {
      for (var ce : counts.entrySet()) {
        findEquipmentSetInfo.setString(1, ce.getKey());
        applyAvatarSetRows(findEquipmentSetInfo, ce.getValue(), stats);
      }
    }
  }

  private static void mergeWornStatus(Worn worn, Map<String, Double> stats)
      throws SQLException {
    if (worn.keys() == null) {
      return;
    }
    String[] keys = worn.keys().split("\\|");
    String[] values = Objects.toString(worn.values(), "").split("\\|");
    if (keys.length != values.length) {
      throw new SQLException("Invalid worn status map");
    }
    for (int index = 0; index < keys.length; index++) {
      double value = Double.parseDouble(values[index]);
      if (!Double.isFinite(value)) {
        throw new SQLException("Nonfinite status");
      }
      stats.merge(keys[index], value, Double::sum);
    }
  }

  static Map<String, Double> bonuses(Connection connection, List<Worn> wear)
      throws SQLException {
    var stats = new TreeMap<String, Double>();
    var counts = new HashMap<String, Set<String>>();
    for (var currentWorn : wear) {
      if (currentWorn.tab() == 2) {
        continue;
      }

      mergeWornStatus(currentWorn, stats);
      if (currentWorn.tab() == 1 && !currentWorn.set().isBlank()) {
        counts
            .computeIfAbsent(currentWorn.set(), unused -> new HashSet<>())
            .add(part(1, currentWorn.slot()));
      }
    }
    applyAvatarSetBonuses(connection, counts, stats);
    return Map.copyOf(stats);
  }
}
