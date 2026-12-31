/* 【模块职责】提供职业技能目录、角色拥有技能及快捷栏顺序。
 * 【上游入口与下游输出】GameContext、RolePanelValues 和 RoleBusinessFrames 读取 class_skill 与 character_skill。
 * 【线程模型与不变量】初始化使用 BEGIN IMMEDIATE，既有快捷栏状态不能当作未初始化。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用已有手动槽、重复初始化和无匹配职业回归。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.TreeMap;
import org.jfzr.data.Database;

public final class ClassSkillDao {
  private final Database db;
  private final ClassSkillCatalog catalogQueries;
  private final ClassSkillSlots quickSlots;

  public ClassSkillDao(Database inputDb) {
    this.db = inputDb;
    this.catalogQueries = new ClassSkillCatalog(inputDb);
    this.quickSlots = new ClassSkillSlots(inputDb);
  }

  public ClassSkillDao.SkillState stateOf(long stateOfId, String stateOfKey) {
    Map<String, Integer> sortedLookup = new TreeMap<>();

    try (Connection connection = this.db.open();
        PreparedStatement findCharacterSkill =
            connection.prepareStatement(
                "SELECT cs.skill_id,cs.level FROM character_skill cs WHERE cs.character_id=? AND"
                    + " cs.level>0 AND cs.skill_id NOT LIKE 'RoleSkill\\_%' ESCAPE '\\' ORDER BY"
                    + " cs.skill_id"); ) {
      findCharacterSkill.setLong(1, stateOfId);

      try (ResultSet rows = findCharacterSkill.executeQuery()) {
        while (rows.next()) {
          sortedLookup.put(rows.getString(1), rows.getInt(2));
        }
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Read character skill state failed", failure);
    }

    if (sortedLookup.isEmpty()) {
      for (String text : this.initialSkillIds(stateOfKey, 1)) {
        sortedLookup.put(text, 1);
      }
    }

    List<String> entries = List.copyOf(sortedLookup.keySet());
    Map<String, String> lookup = this.skillTypesOf(entries);
    return new ClassSkillDao.SkillState(
        entries,
        entries.stream().map(sortedLookup::get).toList(),
        entries.stream()
            .map(
                value ->
                    !"ACTIVE".equals(lookup.get(value)) && !"SPECIAL".equals(lookup.get(value))
                        ? 0
                        : 1)
            .toList());
  }

  public void ensureInitialSkills(long ensureInitialSkillsId, String ensureInitialSkillsKey) {
    List<String> entries = new ArrayList<>(this.initialSkillIds(ensureInitialSkillsKey, 1));
    Map<String, Integer> orderedLookup = new LinkedHashMap<>();
    List<String> currentEntries = this.defaultQuickSlotSkills(ensureInitialSkillsKey);

    for (int index = 0; index < currentEntries.size(); index++) {
      orderedLookup.put(currentEntries.get(index), index + 1);
      if (!entries.contains(currentEntries.get(index))) {
        entries.add(currentEntries.get(index));
      }
    }

    try (Connection connection = this.db.open();
        java.sql.Statement tx = connection.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");

      try {
        if (repairExistingSkills(connection, tx, ensureInitialSkillsId, entries, orderedLookup)) {
          return;
        }

        seedInitialSkills(connection, ensureInitialSkillsId, entries, orderedLookup);

        SkillGrowthDao.synchronize(connection, ensureInitialSkillsId);
        initializeMissingDefaultSlots(connection, ensureInitialSkillsId, orderedLookup);
        tx.execute("COMMIT");
      } catch (Exception failure) {
        TransactionRollback.statement(tx, failure);
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Initialize character skills failed", currentFailure);
    }
  }

  private static void repairInitialSkillRows(
      Connection connection, long repairInitialSkillRowsId, List<String> entries) throws Exception {
    try (PreparedStatement findCharacterQuickSlotState =
        connection.prepareStatement(
            "SELECT 1 FROM character_quick_slot_state WHERE character_id=? UNION ALL SELECT 1 FROM"
                + " character_skill WHERE character_id=? AND source NOT IN"
                + " ('initial','Skill.initial','skill-auto-growth') LIMIT 1")) {
      findCharacterQuickSlotState.setLong(1, repairInitialSkillRowsId);
      findCharacterQuickSlotState.setLong(2, repairInitialSkillRowsId);

      try (ResultSet rows = findCharacterQuickSlotState.executeQuery()) {
        if (rows.next()) {
          return;
        }
      }
    }

    try (PreparedStatement insertCharacterSkill =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO"
                + " character_skill(character_id,skill_id,level,source,created_at,updated_at)"
                + " VALUES(?,?,1,'Skill.initial',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)")) {
      for (String text : entries) {
        insertCharacterSkill.setLong(1, repairInitialSkillRowsId);
        insertCharacterSkill.setString(2, text);
        insertCharacterSkill.addBatch();
      }

      insertCharacterSkill.executeBatch();
    }
  }

  private List<String> defaultQuickSlotSkills(String defaultQuickSlotSkillsKey) {
    List<String> entries = new ArrayList<>();

    List<String> currentEntries;
    try (Connection connection = this.db.open();
        PreparedStatement findPromotionDefaultQuickSlot =
            connection.prepareStatement(
                "SELECT skill_id FROM promotion_default_quick_slot WHERE class_id=? ORDER"
                    + " BY slot"); ) {
      findPromotionDefaultQuickSlot.setString(1, defaultQuickSlotSkillsKey);

      try (ResultSet rows = findPromotionDefaultQuickSlot.executeQuery()) {
        while (rows.next()) {
          entries.add(rows.getString(1));
        }
      }

      currentEntries = entries;
    } catch (Exception failure) {
      throw new IllegalStateException("Read default quick slots failed", failure);
    }
    return currentEntries;
  }

  private static void initializeMissingDefaultSlots(
      Connection connection, long identifier, Map<String, Integer> lookup) throws Exception {
    try (PreparedStatement findCharacterQuickSlotState =
        connection.prepareStatement(
            "SELECT 1 FROM character_quick_slot_state WHERE character_id=?")) {
      findCharacterQuickSlotState.setLong(1, identifier);

      try (ResultSet rows = findCharacterQuickSlotState.executeQuery()) {
        if (rows.next()) {
          return;
        }
      }
    }

    boolean enabled;
    try (PreparedStatement findCharacterSkill =
        connection.prepareStatement(
            "SELECT 1 FROM character_skill WHERE character_id=? AND slot_order IS NOT NULL UNION"
                + " ALL SELECT 1 FROM character_item_quick_slot WHERE character_id=? LIMIT 1")) {
      findCharacterSkill.setLong(1, identifier);
      findCharacterSkill.setLong(2, identifier);

      try (ResultSet currentRows = findCharacterSkill.executeQuery()) {
        enabled = currentRows.next();
      }
    }

    if (!enabled) {
      enabled = hasUserAdjustedDefaultSlots(connection, identifier, lookup);
    }

    if (!enabled) {
      for (Entry<String, Integer> entry : lookup.entrySet()) {
        try (PreparedStatement updateCharacterSkill =
            connection.prepareStatement(
                "UPDATE character_skill SET slot_order=? WHERE character_id=? AND skill_id=? AND"
                    + " level>0")) {
          updateCharacterSkill.setInt(1, entry.getValue());
          updateCharacterSkill.setLong(2, identifier);
          updateCharacterSkill.setString(3, entry.getKey());
          updateCharacterSkill.executeUpdate();
        }
      }
    }

    try (PreparedStatement insertCharacterQuickSlotState =
        connection.prepareStatement(
            "INSERT INTO character_quick_slot_state(character_id) VALUES(?)")) {
      insertCharacterQuickSlotState.setLong(1, identifier);
      insertCharacterQuickSlotState.executeUpdate();
    }
  }

  public List<ClassSkillDao.Skill> listByClass(String listByClassKey) {
    return catalogQueries.listByClass(listByClassKey);
  }

  public List<ClassSkillDao.Skill> listDefaults(String listDefaultsKey) {
    return catalogQueries.listDefaults(listDefaultsKey);
  }

  public Map<String, List<String>> defaultSkillNamesByClass() {
    return catalogQueries.defaultSkillNamesByClass();
  }

  public String findSpecial(String findSpecialKey, String inputFindSpecialKey) {
    return catalogQueries.findSpecial(findSpecialKey, inputFindSpecialKey);
  }

  public List<String> initialSkillIds(String initialSkillIdsKey, int initialSkillIdsIndex) {
    return catalogQueries.initialSkillIds(initialSkillIdsKey, initialSkillIdsIndex);
  }

  public String findSpecialFromSkillTable(
      String findSpecialFromSkillTableKey, String inputFindSpecialFromSkillTableKey) {
    return catalogQueries.findSpecialFromSkillTable(
        findSpecialFromSkillTableKey, inputFindSpecialFromSkillTableKey);
  }

  public List<String> slotSkillIds(String slotSkillIdsKey, int slotSkillIdsIndex) {
    return catalogQueries.slotSkillIds(slotSkillIdsKey, slotSkillIdsIndex);
  }

  public static boolean isSystemSkill(String key) {
    return ClassSkillCatalog.isSystemSkill(key);
  }

  public String ownerClassOf(String ownerClassOfKey) {
    return catalogQueries.ownerClassOf(ownerClassOfKey);
  }

  public List<String> transferSkillIds(long transferSkillIdsId, String transferSkillIdsKey) {
    return catalogQueries.transferSkillIds(transferSkillIdsId, transferSkillIdsKey);
  }

  public Map<String, String> skillTypesOf(List<String> entries) {
    return catalogQueries.skillTypesOf(entries);
  }

  public List<String> slotOrderSkills(long slotOrderSkillsId) {
    return quickSlots.slotOrderSkills(slotOrderSkillsId);
  }

  public void setSlotOrder(long setSlotOrderId, String setSlotOrderKey, int setSlotOrderIndex) {
    quickSlots.setSlotOrder(setSlotOrderId, setSlotOrderKey, setSlotOrderIndex);
  }

  public void clearSlotOrder(long clearSlotOrderId, String clearSlotOrderKey) {
    quickSlots.clearSlotOrder(clearSlotOrderId, clearSlotOrderKey);
  }

  public Map<Integer, String> slotOrderMap(long slotOrderMapId) {
    return quickSlots.slotOrderMap(slotOrderMapId);
  }

  public String clearSlotAt(long clearSlotAtId, int clearSlotAtIndex) {
    return quickSlots.clearSlotAt(clearSlotAtId, clearSlotAtIndex);
  }

  public static record Skill(
      String classCode, String skillId, int skillHash, String source, int sortIdx) {}

  public static record SkillState(
      List<String> ids, List<Integer> levels, List<Integer> activeFlags) {}

  private static boolean repairExistingSkills(
      Connection connection,
      java.sql.Statement tx,
      long ensureInitialSkillsId,
      List<String> entries,
      Map<String, Integer> orderedLookup)
      throws Exception {
    try (PreparedStatement findCharacterSkill =
        connection.prepareStatement("SELECT 1 FROM character_skill WHERE character_id=? LIMIT 1")) {
      findCharacterSkill.setLong(1, ensureInitialSkillsId);

      try (ResultSet rows = findCharacterSkill.executeQuery()) {
        if (rows.next()) {
          repairInitialSkillRows(connection, ensureInitialSkillsId, entries);
          initializeMissingDefaultSlots(connection, ensureInitialSkillsId, orderedLookup);
          SkillGrowthDao.synchronize(connection, ensureInitialSkillsId);
          tx.execute("COMMIT");
          return true;
        }
      }
    }
    return false;
  }

  private static void seedInitialSkills(
      Connection connection,
      long ensureInitialSkillsId,
      List<String> entries,
      Map<String, Integer> orderedLookup)
      throws Exception {
    try (PreparedStatement insertCharacterSkill =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO"
                + " character_skill(character_id,skill_id,level,source,slot_order,created_at,updated_at)"
                + " VALUES(?,?,1,'Skill.initial',?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)")) {
      for (String text : entries) {
        insertCharacterSkill.setLong(1, ensureInitialSkillsId);
        insertCharacterSkill.setString(2, text);
        Integer number = orderedLookup.get(text);
        if (number == null) {
          insertCharacterSkill.setNull(3, 4);
        } else {
          insertCharacterSkill.setInt(3, number);
        }

        insertCharacterSkill.addBatch();
      }

      insertCharacterSkill.executeBatch();
    }
  }

  private static boolean hasUserAdjustedDefaultSlots(
      Connection connection, long identifier, Map<String, Integer> lookup) throws Exception {
    if (lookup.isEmpty()) {
      return false;
    }
    try (PreparedStatement findAdjusted = connection.prepareStatement(
        "SELECT 1 FROM character_skill WHERE character_id=? AND skill_id=? AND"
            + " updated_at>created_at")) {
      findAdjusted.setLong(1, identifier);
      for (String skillId : lookup.keySet()) {
        findAdjusted.setString(2, skillId);
        if (hasAdjustedRow(findAdjusted)) {
          return true;
        }
      }
    }
    return false;
  }


  private static boolean hasAdjustedRow(PreparedStatement statement) throws SQLException {
    try (ResultSet rows = statement.executeQuery()) {
      return rows.next();
    }
  }
}
