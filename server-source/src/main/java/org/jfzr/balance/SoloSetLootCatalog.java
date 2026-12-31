// 【模块职责】以套装、部位、等级和已有部件组织结算掉落候选。
// 【上游入口与下游输出】SoloLootPolicy 传入连接及角色装备条件，结果供原有随机抽取使用。
// 【线程模型与不变量】每次查询构建自己的有序集合，共享的正则不可变；不消费随机数。
// 【安全修改指南（供人类与轻量 AI 阅读）】比较固定种子抽取顺序和已拥有部位权重；不改库中等级或概率。

package org.jfzr.balance;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.jfzr.balance.SoloLootPolicy.Owner;

final class SoloSetLootCatalog {
  private SoloSetLootCatalog() {}

  record Piece(long row, String id, String set, String part, int level, boolean owned) {}

  private static final Pattern LEVELS =
      Pattern.compile("\\s*\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)\\s*");

  static java.util.regex.Matcher levels(String text) {
    return LEVELS.matcher(text);
  }

  static Map<String, Map<String, List<Piece>>> preferIncompleteSets(
      Map<String, Map<String, List<Piece>>> chosen) {
    // Prioritise completion of an already owned, still incomplete set, without selecting a set
    // by its number of contributing item variants. Within the chosen set draw *parts* first.
    var partial = new TreeMap<String, Map<String, List<Piece>>>();
    var fresh = new TreeMap<String, Map<String, List<Piece>>>();
    var complete = new TreeMap<String, Map<String, List<Piece>>>();
    for (var set : chosen.entrySet()) {
      long have =
          set.getValue().values().stream()
              .filter(pieceList -> pieceList.getFirst().owned())
              .count();
      if (have == 0) {
        fresh.put(set.getKey(), set.getValue());
      } else if (have == set.getValue().size()) {
        complete.put(set.getKey(), set.getValue());
      } else {
        partial.put(set.getKey(), set.getValue());
      }
    }
    if (!partial.isEmpty()) {
      return partial;
    }
    return fresh.isEmpty() ? complete : fresh;
  }

  private static boolean wearableSetLevel(String limits, int ownerLevel) {
    if (limits == null || limits.isBlank()) {
      return true;
    }
    var matcher = LEVELS.matcher(limits);
    return matcher.matches()
        && ownerLevel >= Integer.parseInt(matcher.group(1))
        && ownerLevel <= Integer.parseInt(matcher.group(2));
  }

  static Map<String, Map<String, List<Piece>>> setPool(
      Connection connection, long role, Owner owner, int floor, int ceiling, String grade)
      throws SQLException {
    var owned = new HashSet<String>();
    try (var findItemInfo =
        connection.prepareStatement(
            """
      SELECT i.EquipInfo_EquipmentSetInfoId,i.EquipInfo_EquipPart FROM ItemInfo i JOIN
      (SELECT item_row_id AS rid FROM character_inventory WHERE character_id=? AND stack_count>0
       UNION SELECT equip_id FROM character_equipment WHERE character_id=?) o ON o.rid=i.row_id
      WHERE i.EquipInfo_EquipmentSetInfoId IS NOT NULL
      """)) {
      findItemInfo.setLong(1, role);
      findItemInfo.setLong(2, role);
      try (var rows = findItemInfo.executeQuery()) {
        while (rows.next()) {
          owned.add(rows.getString(1) + "/" + rows.getString(2));
        }
      }
    }
    // These are statically defined equipment, not random templates that need generated stats.
    try (var statement =
        connection.prepareStatement(
            """
      SELECT i.row_id,i.Id,i.EquipInfo_EquipmentSetInfoId,i.EquipInfo_EquipPart,CAST(i.ItemLevel AS INTEGER),i.EquipInfo_LimitLevel
      FROM ItemInfo i JOIN EquipmentSetInfo e ON e.Id=i.EquipInfo_EquipmentSetInfoId AND e.src_file='Item/EquipmentSetInfo.xml'
      WHERE i.InventoryTab='EQUIPMENT_TAB' AND i.Grade=? AND CAST(i.ItemLevel AS INTEGER) BETWEEN ? AND ?
      AND COALESCE(i.EquipInfo_EquipPart,'')<>'' AND COALESCE(i.StatusCondition_key,'')=''
      AND lower(COALESCE(i.NoDropFromStageClear,'')) NOT IN ('true','1')
      AND lower(COALESCE(i.EquipInfo_IsTemplateItem,'')) NOT IN ('true','1')
      AND (COALESCE(i.EquipInfo_EquipCategory,'')='' OR EXISTS
      (SELECT 1 FROM class_equip_category ce WHERE ce.class_type=? AND ce.category=i.EquipInfo_EquipCategory))
      ORDER BY CAST(i.ItemLevel AS INTEGER) DESC,i.row_id
      """)) {
      statement.setString(1, grade);
      statement.setInt(2, floor);
      statement.setInt(3, ceiling);
      statement.setInt(4, owner.cls());
      try (var currentRows = statement.executeQuery()) {
        return readSetPool(currentRows, owner.level(), owned);
      }
    }
  }

  private static Map<String, Map<String, List<Piece>>> readSetPool(
      ResultSet rows, int ownerLevel, Set<String> owned) throws SQLException {
    var out = new TreeMap<String, Map<String, List<Piece>>>();
    int best = -1;
    while (rows.next()) {
      int level = rows.getInt(5);
      if (best >= 0 && level < best) {
        break;
      }
      if (!wearableSetLevel(rows.getString(6), ownerLevel)) {
        continue;
      }
      String set = rows.getString(3);
      String part = rows.getString(4);
      best = level;
      var piece = new Piece(rows.getLong(1), rows.getString(2), set, part, level,
          owned.contains(set + "/" + part));
      out.computeIfAbsent(set, ignoredSet -> new TreeMap<>())
          .computeIfAbsent(part, ignoredPart -> new ArrayList<>())
          .add(piece);
    }
    return out;
  }
}
