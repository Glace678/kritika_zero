/*
 * 【模块职责】读写角色道具或技能快捷栏。
 * 【上游入口与下游输出】RoleBusinessFrames 读快捷栏，SkillActions 传入角色、标签页、槽与指令。
 * 【线程模型与不变量】BEGIN IMMEDIATE 内写人工改过标记和槽内容，拒绝未学技能和未持有道具。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用空槽、非法槽和未拥有项目做反例，不以客户端请求当授权。
 */
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.jfzr.data.Database;

public final class QuickSlotDao {
  private final Database db;

  public QuickSlotDao(Database inputDb) {
    this.db = inputDb;
  }

  public Map<Integer, QuickSlotDao.Entry> entries(long entriesId) {
    TreeMap sortedLookup = new TreeMap();
    new ClassSkillDao(this.db)
        .slotOrderMap(entriesId)
        .forEach(
            (number, entriesKey) ->
                sortedLookup.put(number, new QuickSlotDao.Entry("SKILL", entriesKey)));

    try {
      TreeMap currentSortedLookup;
      try (Connection connection = this.db.open();
          PreparedStatement findCharacterItemQuickSlot =
              connection.prepareStatement(
                  "SELECT slot,item_id FROM character_item_quick_slot WHERE character_id=? AND"
                      + " skill_tab=0 ORDER BY slot"); ) {
        findCharacterItemQuickSlot.setLong(1, entriesId);

        try (ResultSet rows = findCharacterItemQuickSlot.executeQuery()) {
          while (rows.next()) {
            sortedLookup.put(rows.getInt(1), new QuickSlotDao.Entry("ITEM", rows.getString(2)));
          }
        }

        currentSortedLookup = sortedLookup;
      }

      return currentSortedLookup;
    } catch (Exception failure) {
      throw new IllegalStateException("Read item quick slots failed", failure);
    }
  }

  public void set(long setId, int setIndex, int inputSetIndex, int localSetIndex, String setKey) {
    if (!(setId > 0L
        && inputSetIndex == 0
        && setIndex >= 0
        && setIndex <= 32
        && localSetIndex >= -1
        && localSetIndex <= 1)) {
      throw new IllegalArgumentException("Invalid quick slot");
    }

    try (Connection connection = this.db.open();
        Statement statement = connection.createStatement(); ) {
      statement.execute("PRAGMA busy_timeout=5000");
      statement.execute("BEGIN IMMEDIATE");

      try {
        assignSkillQuickSlot(localSetIndex, setKey, connection, setId);

        applyQuickSlotChange(localSetIndex, connection, setId, setKey, setIndex, inputSetIndex);

        try (PreparedStatement insertCharacterQuickSlotState =
            connection.prepareStatement(
                "INSERT INTO character_quick_slot_state(character_id,manually_changed)"
                    + " VALUES(?,1) ON CONFLICT(character_id) DO UPDATE SET"
                    + " manually_changed=1")) {
          insertCharacterQuickSlotState.setLong(1, setId);
          insertCharacterQuickSlotState.executeUpdate();
        }

        statement.execute("COMMIT");
      } catch (Exception failure) {
        statement.execute("ROLLBACK");
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Set quick slot failed", currentFailure);
    }
  }

  private void assignSkillQuickSlot(
      int localSetIndex, String setKey, Connection connection, long setId) throws Exception {
    if (localSetIndex == 1 && !Objects.<String>requireNonNullElse(setKey, "").isBlank()) {
      try (PreparedStatement findCharacterSkill =
          connection.prepareStatement(
              "SELECT 1 FROM character_skill WHERE character_id=? AND skill_id=? AND"
                  + " level>0")) {
        findCharacterSkill.setLong(1, setId);
        findCharacterSkill.setString(2, setKey);

        try (ResultSet rows = findCharacterSkill.executeQuery()) {
          if (!rows.next()) {
            throw new IllegalArgumentException("Unlearned quick slot skill");
          }
        }
      }
    } else if (localSetIndex == 0 && !Objects.<String>requireNonNullElse(setKey, "").isBlank()) {
      try (PreparedStatement findCharacterInventory =
          connection.prepareStatement(
              "SELECT 1 FROM character_inventory WHERE character_id=? AND item_id=? AND"
                  + " stack_count>0 AND equipped=0")) {
        findCharacterInventory.setLong(1, setId);
        findCharacterInventory.setString(2, setKey);

        try (ResultSet currentRows = findCharacterInventory.executeQuery()) {
          if (!currentRows.next()) {
            throw new IllegalArgumentException("Missing quick slot item");
          }
        }
      }
    }
  }

  private void applyQuickSlotChange(
      int localSetIndex,
      Connection connection,
      long setId,
      String setKey,
      int setIndex,
      int inputSetIndex)
      throws Exception {
    Integer number = null;
    String text = null;
    Integer currentNumber = null;
    if (localSetIndex == 1) {
      try (PreparedStatement currentFindCharacterSkill =
          connection.prepareStatement(
              "SELECT slot_order FROM character_skill WHERE character_id=? AND skill_id=?")) {
        currentFindCharacterSkill.setLong(1, setId);
        currentFindCharacterSkill.setString(2, setKey);

        try (ResultSet localRows = currentFindCharacterSkill.executeQuery()) {
          if (localRows.next()) {
            number = (Integer) localRows.getObject(1);
          }
        }
      }
    }

    if (setIndex > 0) {
      try (PreparedStatement localFindCharacterSkill =
          connection.prepareStatement(
              "SELECT skill_id FROM character_skill WHERE character_id=? AND slot_order=?")) {
        localFindCharacterSkill.setLong(1, setId);
        localFindCharacterSkill.setInt(2, setIndex);

        try (ResultSet rows2 = localFindCharacterSkill.executeQuery()) {
          if (rows2.next()) {
            text = rows2.getString(1);
            currentNumber = 1;
          }
        }
      }

      try (PreparedStatement findCharacterItemQuickSlot =
          connection.prepareStatement(
              "SELECT item_id FROM character_item_quick_slot WHERE character_id=? AND slot=?"
                  + " AND skill_tab=?")) {
        findCharacterItemQuickSlot.setLong(1, setId);
        findCharacterItemQuickSlot.setInt(2, setIndex);
        findCharacterItemQuickSlot.setInt(3, inputSetIndex);

        try (ResultSet rows3 = findCharacterItemQuickSlot.executeQuery()) {
          if (rows3.next()) {
            text = rows3.getString(1);
            currentNumber = 0;
          }
        }
      }

      clear(connection, setId, setIndex, inputSetIndex);
    }

    if (localSetIndex == 1) {
      try (PreparedStatement updateCharacterSkill =
          connection.prepareStatement(
              "UPDATE character_skill SET slot_order=NULL,updated_at=CURRENT_TIMESTAMP WHERE"
                  + " character_id=? AND skill_id=?")) {
        updateCharacterSkill.setLong(1, setId);
        updateCharacterSkill.setString(2, setKey);
        updateCharacterSkill.executeUpdate();
      }
    }

    if (number != null && number != setIndex && text != null && localSetIndex == 1) {
      clear(connection, setId, number, inputSetIndex);
      put(connection, setId, number, inputSetIndex, currentNumber, text);
    }

    if (setIndex > 0
        && localSetIndex >= 0
        && !Objects.<String>requireNonNullElse(setKey, "").isBlank()) {
      put(connection, setId, setIndex, inputSetIndex, localSetIndex, setKey);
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
