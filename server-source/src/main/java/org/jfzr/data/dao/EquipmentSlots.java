// 【模块职责】读取角色装备槽实例并在事务内补齐原版空槽。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

final class EquipmentSlots {
  static Long equipIdOf(EquipmentDao owner, long equipIdOfId, String equipIdOfKey) {
    try {
      Long identifier;
      try (Connection connection = owner.db.open();
          PreparedStatement findCharacterEquipment =
              connection.prepareStatement(
                  "SELECT equip_id FROM character_equipment WHERE character_id = ? AND slot = ?"
                      + " LIMIT 1"); ) {
        findCharacterEquipment.setLong(1, equipIdOfId);
        findCharacterEquipment.setString(2, equipIdOfKey);

        try (ResultSet rows = findCharacterEquipment.executeQuery()) {
          identifier = rows.next() ? rows.getLong(1) : null;
        }
      }

      return identifier;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb character_equipment \u5931\u8d25: " + equipIdOfId + "/" + equipIdOfKey, failure);
    }
  }

  static List<Integer> equipIds(EquipmentDao owner, long equipIdsId) {
    ArrayList currentEntries = new ArrayList();

    try {
      try (Connection connection = owner.db.open();
          PreparedStatement findCharacterEquipment =
              connection.prepareStatement(
                  "SELECT equip_id FROM character_equipment WHERE character_id = ? ORDER BY CASE"
                      + " slot WHEN 'MAIN_WEAPON' THEN 0 WHEN 'EVENT_WEAPON' THEN 1 ELSE 2 END,"
                      + " slot"); ) {
        findCharacterEquipment.setLong(1, equipIdsId);

        try (ResultSet rows = findCharacterEquipment.executeQuery()) {
          while (rows.next()) {
            currentEntries.add((int) rows.getLong(1));
          }
        }
      }

      return currentEntries;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u89d2\u8272\u88c5\u5907\u5217\u8868\u5931\u8d25: " + equipIdsId, failure);
    }
  }

  static EquipmentDao.Detail detail(EquipmentDao owner, long detailId) {
    try {
      EquipmentDao.Detail currentDetail;
      try (Connection connection = owner.db.open();
          PreparedStatement findItemDetail =
              connection.prepareStatement(
                  "SELECT equip_id, item_def_id, name_key, name_cn, icon_path, mesh_path,"
                      + " item_level, grade, equip_category, equip_part, drop_model_category,"
                      + " attack_power, uid_lo, uid_mid, uid_hi FROM item_detail WHERE equip_id = ?"
                      + " LIMIT 1"); ) {
        findItemDetail.setLong(1, detailId);

        try (ResultSet rows = findItemDetail.executeQuery()) {
          if (!rows.next()) {
            return null;
          }

          currentDetail =
              new EquipmentDao.Detail(
                  rows.getLong(1),
                  rows.getString(2),
                  rows.getString(3),
                  rows.getString(4),
                  rows.getString(5),
                  rows.getString(6),
                  (Integer) rows.getObject(7),
                  rows.getString(8),
                  rows.getString(9),
                  rows.getString(10),
                  rows.getString(11),
                  (Double) rows.getObject(12),
                  (Integer) rows.getObject(13),
                  (Integer) rows.getObject(14),
                  (Integer) rows.getObject(15));
        }
      }

      return currentDetail;
    } catch (Exception failure) {
      throw new IllegalStateException("\u8bfb item_detail \u5931\u8d25: " + detailId, failure);
    }
  }

  static String defaultEquipment(EquipmentDao owner, int defaultEquipmentIndex, String defaultEquipmentKey) {
    if ("MAIN_WEAPON".equals(defaultEquipmentKey)) {
      try (Connection connection = owner.db.open()) {
        StarterWeapon weapon = StarterWeapon.byType(connection, defaultEquipmentIndex);
        return weapon == null ? null : weapon.itemId();
      } catch (java.sql.SQLException failure) {
        throw new IllegalStateException("Read starting weapon failed", failure);
      }
    }
    try {
      String text;
      try (Connection connection = owner.db.open();
          PreparedStatement findClassDefaultEquipment =
              connection.prepareStatement(
                  "SELECT item_id FROM class_default_equipment WHERE class_type = ? AND slot = ?"
                      + " LIMIT 1"); ) {
        findClassDefaultEquipment.setInt(1, defaultEquipmentIndex);
        findClassDefaultEquipment.setString(2, defaultEquipmentKey);

        try (ResultSet rows = findClassDefaultEquipment.executeQuery()) {
          text = rows.next() ? rows.getString(1) : null;
        }
      }

      return text;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb class_default_equipment \u5931\u8d25: "
              + defaultEquipmentIndex
              + "/"
              + defaultEquipmentKey,
          failure);
    }
  }

  static void ensureDefaults(EquipmentDao owner, long ensureDefaultsId, int ensureDefaultsIndex) {
    try (Connection connection = owner.db.open();
        org.jfzr.feature.WriteTxn tx = new org.jfzr.feature.WriteTxn(connection)) {

      StarterWeapon weapon = StarterWeapon.byType(connection, ensureDefaultsIndex);
      if (weapon != null) {
        String grant = "INSERT OR IGNORE INTO character_equipment(character_id,slot,equip_id,source)"
            + " SELECT id,'MAIN_WEAPON',?,'new-character' FROM game_character"
            + " WHERE id=? AND class_id=? AND level=1";
        try (var statement = connection.prepareStatement(grant)) {
          statement.setInt(1, weapon.itemRow());
          statement.setLong(2, ensureDefaultsId);
          statement.setInt(3, ensureDefaultsIndex);
          statement.executeUpdate();
        }
      }

      EquipmentInstances.prepareInstances(owner, connection, ensureDefaultsId);
      tx.commit();
    } catch (Exception failure) {
      throw new IllegalStateException(
          "Create default equipment failed: " + ensureDefaultsId, failure);
    }
  }

  static Map<String, Integer> readSlotIndices(Connection connection) throws Exception {
    TreeMap sortedLookup = new TreeMap();
    if (EquipmentDefinitionStatus.hasTable(connection, "equipment_slot_map")) {
      try (Statement statement = connection.createStatement();
          ResultSet rows =
              statement.executeQuery(
                  "SELECT slot,slot_index FROM equipment_slot_map WHERE equip_tab='BASIC' AND"
                      + " tab_index=0"); ) {
        while (rows.next()) {
          sortedLookup.put(rows.getString(1), rows.getInt(2));
        }
      }
    } else {
      sortedLookup.put("MAIN_WEAPON", 0);
    }

    return sortedLookup;
  }
}
