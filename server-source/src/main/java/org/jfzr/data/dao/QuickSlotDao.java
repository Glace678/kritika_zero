/* 【模块职责】读写角色道具或技能快捷栏。
 * 【上游入口与下游输出】RoleBusinessFrames 读快捷栏，SkillActions 传入角色、标签页、槽与指令。
 * 【线程模型与不变量】BEGIN IMMEDIATE 内写人工改过标记和槽内容，拒绝未学技能和未持有道具。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用空槽、非法槽和未拥有项目做反例，不以客户端请求当授权。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.data.Database;

public final class QuickSlotDao {
  private final Database db;

  public QuickSlotDao(Database inputDb) {
    this.db = inputDb;
  }

  public Map<Integer, Entry> entries(long characterId) {
    var slots = new TreeMap<Integer, Entry>();
    new ClassSkillDao(db).slotOrderMap(characterId)
        .forEach((slot, skill) -> slots.put(slot, new Entry("SKILL", skill)));
    try (var connection = db.open(); var items = connection.prepareStatement(
        "SELECT slot,item_id FROM character_item_quick_slot WHERE character_id=? AND skill_tab=0 ORDER BY slot")) {
      items.setLong(1, characterId);
      try (var rows = items.executeQuery()) {
        while (rows.next()) {
          slots.put(rows.getInt(1), new Entry("ITEM", rows.getString(2)));
        }
      }
      return slots;
    } catch (Exception failure) {
      throw new IllegalStateException("Read item quick slots failed", failure);
    }
  }

  public void set(long characterId, int slot, int tab, int kind, String command) {
    if (characterId <= 0 || tab != 0 || slot < 0 || slot > 32 || kind < -1 || kind > 1) {
      throw new IllegalArgumentException("Invalid quick slot");
    }
    try (var connection = db.open(); var transaction = connection.createStatement()) {
      transaction.execute("PRAGMA busy_timeout=5000");
      transaction.execute("BEGIN IMMEDIATE");
      try {
        validateAssignment(connection, characterId, kind, command);
        changeSlot(connection, characterId, slot, tab, kind, command);
        try (var marker = connection.prepareStatement(
            "INSERT INTO character_quick_slot_state(character_id,manually_changed) VALUES(?,1)"
                + " ON CONFLICT(character_id) DO UPDATE SET manually_changed=1")) {
          marker.setLong(1, characterId);
          marker.executeUpdate();
        }
        transaction.execute("COMMIT");
      } catch (Exception failure) {
        TransactionRollback.statement(transaction, failure);
        throw failure;
      }
    } catch (IllegalArgumentException failure) {
      throw failure;
    } catch (Exception failure) {
      throw new IllegalStateException("Set quick slot failed", failure);
    }
  }

  private static void validateAssignment(Connection db, long characterId, int kind, String command)
      throws java.sql.SQLException {
    if (kind < 0 || command == null || command.isBlank()) {
      return;
    }
    String query = kind == 1
        ? "SELECT 1 FROM character_skill WHERE character_id=? AND skill_id=? AND level>0"
        : "SELECT 1 FROM character_inventory WHERE character_id=? AND item_id=? AND stack_count>0 AND equipped=0";
    try (var owned = db.prepareStatement(query)) {
      owned.setLong(1, characterId);
      owned.setString(2, command);
      try (var rows = owned.executeQuery()) {
        if (rows.next()) {
          return;
        }
      }
    }
    throw new IllegalArgumentException(kind == 1 ? "Unlearned quick slot skill" : "Missing quick slot item");
  }

  private static void changeSlot(Connection db, long characterId, int slot, int tab, int kind,
      String command) throws Exception {
    Integer previous = kind == 1 ? skillSlot(db, characterId, command) : null;
    Entry displaced = null;
    if (slot > 0) {
      if (previous != null && previous != slot) {
        displaced = occupant(db, characterId, slot, tab);
      }
      clear(db, characterId, slot, tab);
    }
    if (kind == 1) {
      try (var clearSkill = db.prepareStatement(
          "UPDATE character_skill SET slot_order=NULL,updated_at=CURRENT_TIMESTAMP WHERE character_id=? AND skill_id=?")) {
        clearSkill.setLong(1, characterId);
        clearSkill.setString(2, command);
        clearSkill.executeUpdate();
      }
    }
    if (displaced != null && displaced.command() != null) {
      clear(db, characterId, previous, tab);
      put(db, characterId, previous, tab, displaced.type().equals("ITEM") ? 0 : 1, displaced.command());
    }
    if (slot > 0 && kind >= 0 && command != null && !command.isBlank()) {
      put(db, characterId, slot, tab, kind, command);
    }
  }

  private static Integer skillSlot(Connection db, long characterId, String command) throws java.sql.SQLException {
    try (var find = db.prepareStatement("SELECT slot_order FROM character_skill WHERE character_id=? AND skill_id=?")) {
      find.setLong(1, characterId);
      find.setString(2, command);
      try (var rows = find.executeQuery()) {
        return rows.next() ? (Integer) rows.getObject(1) : null;
      }
    }
  }

  private static Entry occupant(Connection db, long characterId, int slot, int tab) throws java.sql.SQLException {
    // A stored item wins when historical data names an item and a skill in the same slot.
    try (var item = db.prepareStatement(
        "SELECT item_id FROM character_item_quick_slot WHERE character_id=? AND slot=? AND skill_tab=?")) {
      item.setLong(1, characterId);
      item.setInt(2, slot);
      item.setInt(3, tab);
      try (var rows = item.executeQuery()) {
        if (rows.next()) {
          return new Entry("ITEM", rows.getString(1));
        }
      }
    }
    try (var skill = db.prepareStatement("SELECT skill_id FROM character_skill WHERE character_id=? AND slot_order=?")) {
      skill.setLong(1, characterId);
      skill.setInt(2, slot);
      try (var rows = skill.executeQuery()) {
        return rows.next() ? new Entry("SKILL", rows.getString(1)) : null;
      }
    }
  }

  private static void clear(
      Connection connection, long clearId, int clearIndex, int inputClearIndex) throws Exception {
    try (PreparedStatement updateCharacterSkill =
        connection.prepareStatement(
            "UPDATE character_skill SET slot_order=NULL,updated_at=CURRENT_TIMESTAMP WHERE"
                + " character_id=? AND slot_order=?")) {
      updateCharacterSkill.setLong(1, clearId);
      updateCharacterSkill.setInt(2, clearIndex);
      updateCharacterSkill.executeUpdate();
    }

    try (PreparedStatement deleteCharacterItemQuickSlot =
        connection.prepareStatement(
            "DELETE FROM character_item_quick_slot WHERE character_id=? AND skill_tab=? AND"
                + " slot=?")) {
      deleteCharacterItemQuickSlot.setLong(1, clearId);
      deleteCharacterItemQuickSlot.setInt(2, inputClearIndex);
      deleteCharacterItemQuickSlot.setInt(3, clearIndex);
      deleteCharacterItemQuickSlot.executeUpdate();
    }
  }

  private static void put(
      Connection connection,
      long putId,
      int putIndex,
      int inputPutIndex,
      int localPutIndex,
      String putKey)
      throws Exception {
    if (localPutIndex == 1) {
      try (PreparedStatement updateCharacterSkill =
          connection.prepareStatement(
              "UPDATE character_skill SET slot_order=?,updated_at=CURRENT_TIMESTAMP WHERE"
                  + " character_id=? AND skill_id=?")) {
        updateCharacterSkill.setInt(1, putIndex);
        updateCharacterSkill.setLong(2, putId);
        updateCharacterSkill.setString(3, putKey);
        updateCharacterSkill.executeUpdate();
      }
    } else {
      try (PreparedStatement insertCharacterItemQuickSlot =
          connection.prepareStatement(
              "INSERT INTO character_item_quick_slot(character_id,skill_tab,slot,item_id)"
                  + " VALUES(?,?,?,?)")) {
        insertCharacterItemQuickSlot.setLong(1, putId);
        insertCharacterItemQuickSlot.setInt(2, inputPutIndex);
        insertCharacterItemQuickSlot.setInt(3, putIndex);
        insertCharacterItemQuickSlot.setString(4, putKey);
        insertCharacterItemQuickSlot.executeUpdate();
      }
    }
  }

  public static record Entry(String type, String command) {}
}
