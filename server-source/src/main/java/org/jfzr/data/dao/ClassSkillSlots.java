// 【模块职责】读取与保存角色装备的技能栏
// 【上游入口与下游输出】ClassSkillDao 将角色编号与已选技能传入；读写沿用同一事务。
// 【线程模型与不变量】不跨角色共用槽位缓存；空槽与未解锁是不同状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】对照保存、重读以及非法位置回滚，别调整流派或技能等级。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.data.Database;

final class ClassSkillSlots {
  private final Database db;

  ClassSkillSlots(Database db) { this.db = db; }

  List<String> slotOrderSkills(long slotOrderSkillsId) {
    ArrayList entries = new ArrayList();

    try (Connection connection = this.db.open();
        PreparedStatement findCharacterSkill =
            connection.prepareStatement(
                "SELECT skill_id FROM character_skill WHERE character_id = ? AND level > 0"
                    + " AND slot_order IS NOT NULL ORDER BY slot_order, skill_id"); ) {
      findCharacterSkill.setLong(1, slotOrderSkillsId);

      try (ResultSet rows = findCharacterSkill.executeQuery()) {
        while (rows.next()) {
          entries.add(rows.getString(1));
        }
      }
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u6280\u80fd\u680f\u4f4d\u987a\u5e8f\u5931\u8d25: " + slotOrderSkillsId, failure);
    }
    return entries;
  }

  void setSlotOrder(long setSlotOrderId, String setSlotOrderKey, int setSlotOrderIndex) {
    if (setSlotOrderId <= 0
        || setSlotOrderKey == null
        || setSlotOrderKey.isBlank()
        || setSlotOrderIndex < 0
        || setSlotOrderIndex > 32) {
      return;
    }
    Integer number = setSlotOrderIndex >= 1 ? setSlotOrderIndex : null;

    try (Connection connection = this.db.open();
        java.sql.Statement tx = connection.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        SkillSlotState targetSkill =
            readTargetSkillSlot(connection, setSlotOrderId, setSlotOrderKey);
        if (targetSkill == null || targetSkill.level() <= 0) {
          tx.execute("ROLLBACK");
          return;
        }
        Integer currentNumber = targetSkill.slotOrder();
        String text = findSlotOccupant(connection, setSlotOrderId, setSlotOrderKey, number);
        try (PreparedStatement updateCharacterSkill =
            connection.prepareStatement(
                "UPDATE character_skill SET slot_order = NULL WHERE character_id = ? AND"
                    + " skill_id = ?")) {
          updateCharacterSkill.setLong(1, setSlotOrderId);
          updateCharacterSkill.setString(2, setSlotOrderKey);
          updateCharacterSkill.executeUpdate();
        }
        Integer currentNumber = target.slotOrder();
        String text = findSlotOccupant(connection, setSlotOrderId, setSlotOrderKey, number);
        clearTargetSlot(connection, setSlotOrderId, setSlotOrderKey);

        if (text != null) {
          this.applySlot(connection, setSlotOrderId, text, currentNumber);
        }

        this.applySlot(connection, setSlotOrderId, setSlotOrderKey, number);
        tx.execute("COMMIT");
      } catch (Exception inner) {
        TransactionRollback.statement(tx, inner);
        throw inner;
      }
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u5199\u6280\u80fd\u680f\u4f4d\u5931\u8d25: "
              + setSlotOrderId
              + "/"
              + setSlotOrderKey
              + "/"
              + setSlotOrderIndex,
          failure);
    }
  }

  private static void clearTargetSlot(
      Connection connection, long characterId, String skillId) throws SQLException {
    try (PreparedStatement updateCharacterSkill =
        connection.prepareStatement(
            "UPDATE character_skill SET slot_order = NULL WHERE character_id = ? AND"
                + " skill_id = ? AND level > 0")) {
      updateCharacterSkill.setLong(1, characterId);
      updateCharacterSkill.setString(2, skillId);
      updateCharacterSkill.executeUpdate();
    }
  }

  private void applySlot(
      Connection connection, long applySlotId, String applySlotKey, Integer number)
      throws SQLException {
    if (number == null) {
      try (PreparedStatement updateCharacterSkill =
          connection.prepareStatement(
              "UPDATE character_skill SET slot_order = NULL, updated_at = CURRENT_TIMESTAMP WHERE"
                  + " character_id = ? AND skill_id = ?")) {
        updateCharacterSkill.setLong(1, applySlotId);
        updateCharacterSkill.setString(2, applySlotKey);
        updateCharacterSkill.executeUpdate();
      }
    } else {
      try (PreparedStatement currentUpdateCharacterSkill =
          connection.prepareStatement(
              "UPDATE character_skill SET slot_order = ?, updated_at = CURRENT_TIMESTAMP WHERE"
                  + " character_id = ? AND skill_id = ? AND level > 0")) {
        currentUpdateCharacterSkill.setInt(1, number);
        currentUpdateCharacterSkill.setLong(2, applySlotId);
        currentUpdateCharacterSkill.setString(3, applySlotKey);
        currentUpdateCharacterSkill.executeUpdate();
      }
    }
  }

  void clearSlotOrder(long clearSlotOrderId, String clearSlotOrderKey) {
    try (Connection connection = this.db.open();
        java.sql.Statement tx = connection.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");

      try {
        try (PreparedStatement updateCharacterSkill =
            connection.prepareStatement(
                "UPDATE character_skill SET slot_order = NULL, updated_at = CURRENT_TIMESTAMP WHERE"
                    + " character_id = ? AND skill_id = ?")) {
          updateCharacterSkill.setLong(1, clearSlotOrderId);
          updateCharacterSkill.setString(2, clearSlotOrderKey);
          updateCharacterSkill.executeUpdate();
        }

        tx.execute("COMMIT");
      } catch (Exception inner) {
        TransactionRollback.statement(tx, inner);
        throw inner;
      }
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u6e05\u6280\u80fd\u680f\u4f4d\u5931\u8d25: "
              + clearSlotOrderId
              + "/"
              + clearSlotOrderKey,
          failure);
    }
  }

  Map<Integer, String> slotOrderMap(long slotOrderMapId) {
    TreeMap sortedLookup = new TreeMap();

    try (Connection connection = this.db.open();
        PreparedStatement findCharacterSkill =
            connection.prepareStatement(
                "SELECT slot_order, skill_id FROM character_skill WHERE character_id = ? AND"
                    + " level > 0 AND slot_order IS NOT NULL ORDER BY slot_order"); ) {
      findCharacterSkill.setLong(1, slotOrderMapId);

      try (ResultSet rows = findCharacterSkill.executeQuery()) {
        while (rows.next()) {
          sortedLookup.put(rows.getInt(1), rows.getString(2));
        }
      }
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u6280\u80fd\u69fd\u4f4d\u6620\u5c04\u5931\u8d25: " + slotOrderMapId, failure);
    }
    return sortedLookup;
  }

  String clearSlotAt(long clearSlotAtId, int clearSlotAtIndex) {
    if (clearSlotAtIndex < 1) {
      return null;
    }

    try (Connection connection = this.db.open();
        java.sql.Statement tx = connection.createStatement()) {
      String text;

      tx.execute("BEGIN IMMEDIATE");
      try {
        String currentText = clearAssignedSkillSlot(connection, clearSlotAtId, clearSlotAtIndex);

        tx.execute("COMMIT");
        text = currentText;
      } catch (Exception inner) {
        TransactionRollback.statement(tx, inner);
        throw inner;
      }

      return text;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u6e05\u7a7a\u69fd\u4f4d\u5931\u8d25: " + clearSlotAtId + "/" + clearSlotAtIndex,
          failure);
    }
  }

  private String clearAssignedSkillSlot(
      Connection connection, long clearSlotAtId, int clearSlotAtIndex) throws Exception {
    String currentText = null;

    try (PreparedStatement findCharacterSkill =
        connection.prepareStatement(
            "SELECT skill_id FROM character_skill WHERE character_id = ? AND slot_order"
                + " = ?")) {
      findCharacterSkill.setLong(1, clearSlotAtId);
      findCharacterSkill.setInt(2, clearSlotAtIndex);

      try (ResultSet rows = findCharacterSkill.executeQuery()) {
        if (rows.next()) {
          currentText = rows.getString(1);
        }
      }
    }

    if (currentText != null) {
      try (PreparedStatement updateCharacterSkill =
          connection.prepareStatement(
              "UPDATE character_skill SET slot_order = NULL, updated_at = CURRENT_TIMESTAMP"
                  + " WHERE character_id = ? AND skill_id = ?")) {
        updateCharacterSkill.setLong(1, clearSlotAtId);
        updateCharacterSkill.setString(2, currentText);
        updateCharacterSkill.executeUpdate();
      }
    }
    return currentText;
  }

  private static String findSlotOccupant(
      Connection connection, long setSlotOrderId, String setSlotOrderKey, Integer number)
      throws Exception {
    String text = null;
    if (number != null) {
      try (PreparedStatement currentFindCharacterSkill =
          connection.prepareStatement(
              "SELECT skill_id FROM character_skill WHERE character_id = ? AND level > 0 AND"
                  + " slot_order = ? AND skill_id <> ?")) {
        currentFindCharacterSkill.setLong(1, setSlotOrderId);
        currentFindCharacterSkill.setInt(2, number);
        currentFindCharacterSkill.setString(3, setSlotOrderKey);

        try (ResultSet currentRows = currentFindCharacterSkill.executeQuery()) {
          if (currentRows.next()) {
            text = currentRows.getString(1);
          }
        }
      }
    }

    return text;
  }

  private record SkillSlotState(Integer slotOrder, int level) {}

  private static SkillSlotState readTargetSkillSlot(
      Connection connection, long setSlotOrderId, String setSlotOrderKey)
      throws java.sql.SQLException {
    try (PreparedStatement findCharacterSkill =
        connection.prepareStatement(
            "SELECT slot_order, level FROM character_skill WHERE character_id = ? AND skill_id = ? AND level > 0")) {
      findCharacterSkill.setLong(1, setSlotOrderId);
      findCharacterSkill.setString(2, setSlotOrderKey);

      try (ResultSet rows = findCharacterSkill.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        int slotValue = rows.getInt(1);
        Integer slotOrder = rows.wasNull() ? null : slotValue;
        return new SkillSlotState(slotOrder, rows.getInt(2));
      }
    }
  }
}
