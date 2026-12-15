/*
 * 【模块职责】提供职业技能目录、角色拥有技能及快捷栏顺序。
 * 【上游入口与下游输出】GameContext、SkillBuilder 和 RoleBusinessFrames 读取 class_skill 与 character_skill。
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

  public ClassSkillDao(Database inputDb) {
    this.db = inputDb;
  }

  public ClassSkillDao.SkillState stateOf(long stateOfId, String stateOfKey) {
    TreeMap sortedLookup = new TreeMap();

    try (Connection connection = this.db.open();
        PreparedStatement findCharacterSkill =
            connection.prepareStatement(
                "SELECT cs.skill_id,cs.level FROM character_skill cs WHERE cs.character_id=? AND"
                    + " cs.level>0 AND cs.skill_id NOT LIKE 'RoleSkill_%' ORDER BY"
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

    List entries = List.copyOf(sortedLookup.keySet());
    Map lookup = this.skillTypesOf(entries);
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
    ArrayList entries = new ArrayList<>(this.initialSkillIds(ensureInitialSkillsKey, 1));
    LinkedHashMap orderedLookup = new LinkedHashMap();
    List currentEntries = this.defaultQuickSlotSkills(ensureInitialSkillsKey);

    for (int index = 0; index < currentEntries.size(); index++) {
      orderedLookup.put((String) currentEntries.get(index), index + 1);
      if (!entries.contains(currentEntries.get(index))) {
        entries.add((String) currentEntries.get(index));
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
    ArrayList entries = new ArrayList();

    try {
      ArrayList currentEntries;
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
      }

      return currentEntries;
    } catch (Exception failure) {
      throw new IllegalStateException("Read default quick slots failed", failure);
    }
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
      for (Entry entry : lookup.entrySet()) {
        try (PreparedStatement updateCharacterSkill =
            connection.prepareStatement(
                "UPDATE character_skill SET slot_order=? WHERE character_id=? AND skill_id=? AND"
                    + " level>0")) {
          updateCharacterSkill.setInt(1, (Integer) entry.getValue());
          updateCharacterSkill.setLong(2, identifier);
          updateCharacterSkill.setString(3, (String) entry.getKey());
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
    if (!(listByClassKey != null && !listByClassKey.isBlank())) {
      return List.of();
    }

    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = this.db.open();
          PreparedStatement findClassSkill =
              connection.prepareStatement(
                  "SELECT class_code, skill_id, skill_hash, source, sort_idx FROM class_skill"
                      + " WHERE class_code = ? ORDER BY source, sort_idx"); ) {
        findClassSkill.setString(1, listByClassKey);

        try (ResultSet rows = findClassSkill.executeQuery()) {
          while (rows.next()) {
            entries.add(
                new ClassSkillDao.Skill(
                    rows.getString(1),
                    rows.getString(2),
                    parseHash(rows.getString(3)),
                    rows.getString(4),
                    rows.getInt(5)));
          }
        }
      }

      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u804c\u4e1a\u6280\u80fd\u5931\u8d25: " + listByClassKey, failure);
    }
  }

  public List<ClassSkillDao.Skill> listDefaults(String listDefaultsKey) {
    ArrayList entries = new ArrayList();

    for (ClassSkillDao.Skill currentSkill : this.listByClass(listDefaultsKey)) {
      if ("default".equalsIgnoreCase(currentSkill.source())) {
        entries.add(currentSkill);
      }
    }

    return entries;
  }

  public Map<String, List<String>> defaultSkillNamesByClass() {
    LinkedHashMap<String, List<String>> orderedLookup = new LinkedHashMap<>();

    try {
      try (Connection connection = this.db.open();
          PreparedStatement findClassSkill =
              connection.prepareStatement(
                  "SELECT class_code, skill_id FROM class_skill WHERE source = 'default' ORDER BY"
                      + " class_code, sort_idx");
          ResultSet rows = findClassSkill.executeQuery(); ) {
        while (rows.next()) {
          orderedLookup
              .computeIfAbsent(rows.getString(1), defaultSkillNamesByClassKey -> new ArrayList<>())
              .add(rows.getString(2));
        }
      }

      return orderedLookup;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u804c\u4e1a\u521d\u59cb\u6280\u80fd\u5931\u8d25", failure);
    }
  }

  public String findSpecial(String findSpecialKey, String inputFindSpecialKey) {
    List entries = this.listBlanksafe(findSpecialKey);
    String text = null;
    String currentText = null;
    String localText = findSpecialKey == null ? "" : findSpecialKey.toLowerCase();

    for (ClassSkillDao.Skill currentSkill :
        (java.lang.Iterable<ClassSkillDao.Skill>) (java.lang.Iterable<?>) (entries)) {
      String currentSkillId = currentSkill.skillId();
      if (!(currentSkillId != null)) {
        continue;
      }

      boolean enabled;
      if ("mastery".equals(inputFindSpecialKey)) {
        enabled =
            currentSkillId.contains("AtkMastery") || currentSkillId.contains("NormalAtkMastery");
      } else {
        if (!"dodge".equals(inputFindSpecialKey)) {
          continue;
        }

        enabled = currentSkillId.contains("DodgeAction");
      }

      if (enabled) {
        if (!currentSkillId.toLowerCase().startsWith(localText)
            && !currentSkillId.toLowerCase().contains(localText)) {
          if (currentText == null) {
            currentText = currentSkillId;
          }
        } else if (text == null) {
          text = currentSkillId;
        }
      }
    }

    return text != null ? text : currentText;
  }

  private List<ClassSkillDao.Skill> listBlanksafe(String listBlanksafeKey) {
    return listBlanksafeKey != null && !listBlanksafeKey.isBlank()
        ? this.listByClass(listBlanksafeKey)
        : List.of();
  }

  private static int parseHash(String hashKey) {
    if (hashKey != null && !hashKey.isBlank()) {
      hashKey = hashKey.trim();

      try {
        return !hashKey.startsWith("0x") && !hashKey.startsWith("0X")
            ? Integer.parseInt(hashKey)
            : Integer.parseInt(hashKey.substring(2), 16);
      } catch (NumberFormatException numberFormatException) {
        return 0;
      }
    } else {
      return 0;
    }
  }

  public List<String> initialSkillIds(String initialSkillIdsKey, int initialSkillIdsIndex) {
    if (!(initialSkillIdsKey != null && !initialSkillIdsKey.isBlank())) {
      return List.of();
    }

    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = this.db.open();
          PreparedStatement findSkill =
              connection.prepareStatement(
                  "SELECT DISTINCT Id FROM Skill WHERE ( OwnerClassType = ? OR ('|' ||"
                      + " UsableClassTypeList || '|' LIKE '%|' || ? || '|%') ) AND"
                      + " CAST(SkillDetailInfo_MinLevelToLearn AS INTEGER) <= ? ORDER BY"
                      + " CAST(SkillDetailInfo_MinLevelToLearn AS INTEGER), Id"); ) {
        findSkill.setString(1, initialSkillIdsKey);
        findSkill.setString(2, initialSkillIdsKey);
        findSkill.setInt(3, initialSkillIdsIndex);

        try (ResultSet rows = findSkill.executeQuery()) {
          while (rows.next()) {
            entries.add(rows.getString(1));
          }
        }
      }

      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u521d\u59cb\u6280\u80fd\u5931\u8d25: " + initialSkillIdsKey, failure);
    }
  }

  public String findSpecialFromSkillTable(
      String findSpecialFromSkillTableKey, String inputFindSpecialFromSkillTableKey) {
    if (!(findSpecialFromSkillTableKey != null && !findSpecialFromSkillTableKey.isBlank())) {
      return null;
    }

    String text;
    if ("mastery".equals(inputFindSpecialFromSkillTableKey)) {
      text = "%Mastery%";
    } else {
      if ("dodge".equals(inputFindSpecialFromSkillTableKey)) {
        text = "%Dodge%";
      } else {
        text = null;
      }
    }

    if (text == null) {
      return null;
    } else {
      try {
        String currentText;
        try (Connection connection = this.db.open();
            PreparedStatement findSkill =
                connection.prepareStatement(
                    "SELECT Id FROM Skill WHERE OwnerClassType = ? AND Id LIKE ? ORDER BY"
                        + " CAST(SkillDetailInfo_MinLevelToLearn AS INTEGER), LENGTH(Id) DESC"
                        + " LIMIT 1"); ) {
          findSkill.setString(1, findSpecialFromSkillTableKey);
          findSkill.setString(2, text);

          try (ResultSet rows = findSkill.executeQuery()) {
            currentText = rows.next() ? rows.getString(1) : null;
          }
        }

        return currentText;
      } catch (Exception failure) {
        return null;
      }
    }
  }

  public List<String> slotSkillIds(String slotSkillIdsKey, int slotSkillIdsIndex) {
    if (!(slotSkillIdsKey != null && !slotSkillIdsKey.isBlank())) {
      return List.of();
    }

    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = this.db.open();
          PreparedStatement findSkill =
              connection.prepareStatement(
                  "SELECT DISTINCT Id FROM Skill WHERE OwnerClassType IS NOT NULL AND ( '|' ||"
                      + " UsableClassTypeList || '|' LIKE '%|' || ? || '|%' ) AND"
                      + " CAST(SkillDetailInfo_MinLevelToLearn AS INTEGER) <= ? AND"
                      + " lower(IsCatalapisSkill) = 'true' ORDER BY OwnerClassType, Id"); ) {
        findSkill.setString(1, slotSkillIdsKey);
        findSkill.setInt(2, slotSkillIdsIndex);

        try (ResultSet rows = findSkill.executeQuery()) {
          while (rows.next()) {
            entries.add(rows.getString(1));
          }
        }
      }

      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u69fd\u4f4d\u6280\u80fd\u5931\u8d25: " + slotSkillIdsKey, failure);
    }
  }

  public static boolean isSystemSkill(String key) {
    if (key == null) {
      return true;
    } else {
      return key.startsWith("RoleSkill_")
          ? true
          : key.equals("BurstCharge")
              || key.equals("NormalAtkMastery")
              || key.equals("NonOvercomeMastery");
    }
  }

  public String ownerClassOf(String ownerClassOfKey) {
    if (ownerClassOfKey != null && !ownerClassOfKey.isBlank()) {
      try {
        String text;
        try (Connection connection = this.db.open();
            PreparedStatement findSkill =
                connection.prepareStatement("SELECT OwnerClassType FROM Skill WHERE Id = ?"); ) {
          findSkill.setString(1, ownerClassOfKey);

          try (ResultSet rows = findSkill.executeQuery()) {
            text = rows.next() ? rows.getString(1) : null;
          }
        }

        return text;
      } catch (Exception failure) {
        return null;
      }
    } else {
      return null;
    }
  }

  public List<String> transferSkillIds(long transferSkillIdsId, String transferSkillIdsKey) {
    ArrayList entries = new ArrayList();
    if (!(transferSkillIdsKey != null && !transferSkillIdsKey.isBlank())) {
      return entries;
    }

    try (Connection connection = this.db.open();
        PreparedStatement findCharacterSkill =
            connection.prepareStatement(
                "SELECT cs.skill_id, s.OwnerClassType FROM character_skill cs LEFT JOIN Skill s"
                    + " ON s.Id = cs.skill_id WHERE cs.character_id = ? AND cs.skill_id NOT"
                    + " LIKE 'RoleSkill_%' ORDER BY cs.skill_id"); ) {

      findCharacterSkill.setLong(1, transferSkillIdsId);

      try (ResultSet rows = findCharacterSkill.executeQuery()) {
        while (rows.next()) {
          String text = rows.getString(2);
          if (text != null && !text.equals(transferSkillIdsKey) && !"UNKNOWN".equals(text)) {
            entries.add(rows.getString(1));
          }
        }
      }

      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u8f6c\u804c\u6280\u80fd\u5931\u8d25: " + transferSkillIdsId, failure);
    }
  }

  public Map<String, String> skillTypesOf(List<String> entries) {
    HashMap lookup = new HashMap();
    if (!(entries != null && !entries.isEmpty())) {
      return lookup;
    }

    StringBuilder textBuilder = new StringBuilder("SELECT Id, SkillType FROM Skill WHERE Id IN (");

    for (int index = 0; index < entries.size(); index++) {
      textBuilder.append(index == 0 ? "?" : ",?");
    }

    textBuilder.append(')');

    try {
      try (Connection connection = this.db.open();
          PreparedStatement statement = connection.prepareStatement(textBuilder.toString()); ) {
        for (int currentIndex = 0; currentIndex < entries.size(); currentIndex++) {
          statement.setString(currentIndex + 1, (String) entries.get(currentIndex));
        }

        try (ResultSet rows = statement.executeQuery()) {
          while (rows.next()) {
            lookup.put(rows.getString(1), rows.getString(2));
          }
        }
      }

      return lookup;
    } catch (Exception failure) {
      throw new IllegalStateException("\u8bfb\u6280\u80fd\u7c7b\u578b\u5931\u8d25", failure);
    }
  }

  public List<String> slotOrderSkills(long slotOrderSkillsId) {
    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = this.db.open();
          PreparedStatement findCharacterSkill =
              connection.prepareStatement(
                  "SELECT skill_id FROM character_skill WHERE character_id = ? AND slot_order IS"
                      + " NOT NULL ORDER BY slot_order, skill_id"); ) {
        findCharacterSkill.setLong(1, slotOrderSkillsId);

        try (ResultSet rows = findCharacterSkill.executeQuery()) {
          while (rows.next()) {
            entries.add(rows.getString(1));
          }
        }
      }

      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u6280\u80fd\u680f\u4f4d\u987a\u5e8f\u5931\u8d25: " + slotOrderSkillsId, failure);
    }
  }

  public void setSlotOrder(long setSlotOrderId, String setSlotOrderKey, int setSlotOrderIndex) {
    if (setSlotOrderKey == null || setSlotOrderKey.isBlank() || setSlotOrderIndex > 32) {
      return;
    }
    Integer number = setSlotOrderIndex >= 1 ? setSlotOrderIndex : null;

    try (Connection connection = this.db.open();
        java.sql.Statement tx = connection.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        Integer currentNumber = readPreviousSlotOrder(connection, setSlotOrderId, setSlotOrderKey);
        String text = findSlotOccupant(connection, setSlotOrderId, setSlotOrderKey, number);
        try (PreparedStatement updateCharacterSkill =
            connection.prepareStatement(
                "UPDATE character_skill SET slot_order = NULL WHERE character_id = ? AND"
                    + " skill_id = ?")) {
          updateCharacterSkill.setLong(1, setSlotOrderId);
          updateCharacterSkill.setString(2, setSlotOrderKey);
          updateCharacterSkill.executeUpdate();
        }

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
                  + " character_id = ? AND skill_id = ?")) {
        currentUpdateCharacterSkill.setInt(1, number);
        currentUpdateCharacterSkill.setLong(2, applySlotId);
        currentUpdateCharacterSkill.setString(3, applySlotKey);
        currentUpdateCharacterSkill.executeUpdate();
      }
    }
  }

  public void clearSlotOrder(long clearSlotOrderId, String clearSlotOrderKey) {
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

  public Map<Integer, String> slotOrderMap(long slotOrderMapId) {
    TreeMap sortedLookup = new TreeMap();

    try {
      try (Connection connection = this.db.open();
          PreparedStatement findCharacterSkill =
              connection.prepareStatement(
                  "SELECT slot_order, skill_id FROM character_skill WHERE character_id = ? AND"
                      + " slot_order IS NOT NULL ORDER BY slot_order"); ) {
        findCharacterSkill.setLong(1, slotOrderMapId);

        try (ResultSet rows = findCharacterSkill.executeQuery()) {
          while (rows.next()) {
            sortedLookup.put(rows.getInt(1), rows.getString(2));
          }
        }
      }

      return sortedLookup;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u6280\u80fd\u69fd\u4f4d\u6620\u5c04\u5931\u8d25: " + slotOrderMapId, failure);
    }
  }

  public String clearSlotAt(long clearSlotAtId, int clearSlotAtIndex) {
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
        Integer number = (Integer) orderedLookup.get(text);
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
    for (String text : lookup.keySet()) {
      try (PreparedStatement currentFindCharacterSkill =
          connection.prepareStatement(
              "SELECT 1 FROM character_skill WHERE character_id=? AND skill_id=? AND"
                  + " updated_at>created_at")) {
        currentFindCharacterSkill.setLong(1, identifier);
        currentFindCharacterSkill.setString(2, text);

        try (ResultSet localRows = currentFindCharacterSkill.executeQuery()) {
          if (localRows.next()) {
            return true;
          }
        }
      }
    }
    return false;
  }

  private static String findSlotOccupant(
      Connection connection, long setSlotOrderId, String setSlotOrderKey, Integer number)
      throws Exception {
    String text = null;
    if (number != null) {
      try (PreparedStatement currentFindCharacterSkill =
          connection.prepareStatement(
              "SELECT skill_id FROM character_skill WHERE character_id = ? AND slot_order ="
                  + " ? AND skill_id <> ?")) {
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

  private static Integer readPreviousSlotOrder(
      Connection connection, long setSlotOrderId, String setSlotOrderKey)
      throws java.sql.SQLException {
    Integer currentNumber = null;

    try (PreparedStatement findCharacterSkill =
        connection.prepareStatement(
            "SELECT slot_order FROM character_skill WHERE character_id = ? AND skill_id"
                + " = ?")) {
      findCharacterSkill.setLong(1, setSlotOrderId);
      findCharacterSkill.setString(2, setSlotOrderKey);

      try (ResultSet rows = findCharacterSkill.executeQuery()) {
        if (rows.next()) {
          currentNumber = (Integer) rows.getObject(1);
        }
      }
    }

    return currentNumber;
  }
}
