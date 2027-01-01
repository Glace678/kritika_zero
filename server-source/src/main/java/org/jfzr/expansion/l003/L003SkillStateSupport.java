/* 【模块职责】封装 L003 旧技能与副表剥离、快捷栏清理、CAS 切职水位线推进与新职业技能初始化。
 * 【上游入口与下游输出】仅由 L003SkillMigrationEngine 在单笔 WriteTxn 内调用，复用 SkillGrowthDao 与 SkillInstanceDao。
 * 【线程模型与不变量】所有变更共享调用方 Connection，严禁调用自建事务的 ClassSkillDao 写方法或 QuickSlotDao.set()。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更剥离、CAS 或技能初始化步骤后必须运行 L003SkillRefundAndConcurrencyTest。
 */

package org.jfzr.expansion.l003;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.jfzr.data.dao.SkillGrowthDao;
import org.jfzr.data.dao.SkillInstanceDao;
import org.jfzr.expansion.l003.L003SkillLedgerSupport.ClassTransition;
import org.jfzr.expansion.l003.L003SkillMigrationEngine.Reason;
import org.jfzr.expansion.l003.L003SkillMigrationEngine.Rejected;

final class L003SkillStateSupport {
  private static final DateTimeFormatter SQLITE_UTC =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);

  private L003SkillStateSupport() {}

  record StripSummary(
      List<String> removedSkills,
      List<Integer> clearedSkillSlots,
      List<Integer> clearedItemSlots) {}

  record InitSummary(
      List<String> grantedSkills,
      Map<String, Long> protocolSkillOids,
      Map<Integer, String> defaultQuickSlots) {}

  static StripSummary stripOldSkillsAndInvalidQuickSlots(
      Connection conn, long characterId, String newClassCode) throws SQLException {
    Set<String> removed = collectNonSystemSkills(conn, characterId);
    List<Integer> clearedSkillSlots = collectNonSystemSkillSlots(conn, characterId);
    deleteFromSkillTable(conn, "character_skill", characterId);
    if (L003SkillLedgerSupport.tableExists(conn, "character_protocol_skill")) {
      deleteFromSkillTable(conn, "character_protocol_skill", characterId);
    }
    if (L003SkillLedgerSupport.tableExists(conn, "character_skill_event")) {
      deleteFromSkillTable(conn, "character_skill_event", characterId);
    }
    if (L003SkillLedgerSupport.tableExists(conn, "character_skill_growth_event")) {
      deleteFromSkillTable(conn, "character_skill_growth_event", characterId);
    }
    List<Integer> clearedItemSlots = cleanInvalidItemQuickSlots(conn, characterId, newClassCode);
    return new StripSummary(List.copyOf(removed), clearedSkillSlots, clearedItemSlots);
  }

  static long casUpdateClassAndAdvanceWatermark(
      Connection conn,
      ClassTransition transition,
      long characterId,
      String changeKey,
      long minLastId)
      throws SQLException {
    casUpdateGameCharacterClass(conn, characterId, transition.oldClassId(), transition.newClassId());
    insertClassChangeRecord(
        conn, characterId, changeKey, transition.oldClassCode(), transition.newClassCode());
    long newLastId = L003SkillLedgerSupport.readResetMarkLastId(conn, characterId);
    if (newLastId < minLastId) {
      throw new SQLException(
          "skill_reset_on_promotion did not advance character_skill_reset_mark.last_id to "
              + minLastId);
    }
    return newLastId;
  }

  static InitSummary initializeNewClassSkills(
      Connection conn, ClassTransition transition, long characterId, String changeKey)
      throws Exception {
    Map<Integer, String> defaultQuickSlots =
        readDefaultQuickSlots(conn, transition.newClassCode());
    Map<String, Integer> skillToSlot = invertQuickSlots(defaultQuickSlots);
    Set<String> defaults = collectNewClassDefaultSkills(conn, transition, skillToSlot);
    List<String> granted =
        upsertDefaultSkills(conn, characterId, defaults, skillToSlot, changeKey);
    SkillGrowthDao.synchronize(conn, characterId);
    Map<String, Long> protocolOids = syncProtocolSkillInstances(conn, characterId);
    return new InitSummary(
        List.copyOf(granted),
        Map.copyOf(protocolOids),
        Collections.unmodifiableMap(new LinkedHashMap<>(defaultQuickSlots)));
  }

  private static Set<String> collectNonSystemSkills(Connection conn, long characterId)
      throws SQLException {
    var removed = new LinkedHashSet<String>();
    collectSkillIdsFromTable(conn, "character_skill", characterId, removed);
    if (L003SkillLedgerSupport.tableExists(conn, "character_protocol_skill")) {
      collectSkillIdsFromTable(conn, "character_protocol_skill", characterId, removed);
    }
    if (L003SkillLedgerSupport.tableExists(conn, "character_skill_event")) {
      collectSkillIdsFromTable(conn, "character_skill_event", characterId, removed);
    }
    return removed;
  }

  private static List<Integer> collectNonSystemSkillSlots(Connection conn, long characterId)
      throws SQLException {
    var slots = new TreeSet<Integer>();
    String sql =
        "SELECT DISTINCT slot_order FROM character_skill"
            + " WHERE character_id=? AND skill_id NOT LIKE 'RoleSkill\\_%' ESCAPE '\\'"
            + " AND slot_order IS NOT NULL AND slot_order >= 1 ORDER BY slot_order";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rows = ps.executeQuery()) {
        while (rows.next()) {
          slots.add(rows.getInt(1));
        }
      }
    }
    return List.copyOf(slots);
  }

  private static void collectSkillIdsFromTable(
      Connection conn, String table, long characterId, Set<String> out) throws SQLException {
    String sql =
        "SELECT DISTINCT skill_id FROM "
            + table
            + " WHERE character_id=? AND skill_id NOT LIKE 'RoleSkill\\_%' ESCAPE '\\'"
            + " ORDER BY skill_id";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rows = ps.executeQuery()) {
        while (rows.next()) {
          out.add(rows.getString(1));
        }
      }
    }
  }

  private static void deleteFromSkillTable(Connection conn, String table, long characterId)
      throws SQLException {
    String sql =
        "DELETE FROM "
            + table
            + " WHERE character_id=? AND skill_id NOT LIKE 'RoleSkill\\_%' ESCAPE '\\'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.executeUpdate();
    }
  }

  private static List<Integer> cleanInvalidItemQuickSlots(
      Connection conn, long characterId, String newClassCode) throws SQLException {
    if (!L003SkillLedgerSupport.tableExists(conn, "character_item_quick_slot")) {
      return List.of();
    }
    var clearedSlots = new TreeSet<Integer>();
    if (L003SkillLedgerSupport.tableExists(conn, "promotion_default_quick_slot")) {
      collectConflictingItemSlots(conn, characterId, newClassCode, clearedSlots);
      String conflictSql =
          "DELETE FROM character_item_quick_slot WHERE character_id=? AND skill_tab=0"
              + " AND slot IN (SELECT slot FROM promotion_default_quick_slot WHERE class_id=?)";
      try (PreparedStatement ps = conn.prepareStatement(conflictSql)) {
        ps.setLong(1, characterId);
        ps.setString(2, newClassCode);
        ps.executeUpdate();
      }
    }
    if (L003SkillLedgerSupport.tableExists(conn, "character_inventory")) {
      collectMissingItemSlots(conn, characterId, clearedSlots);
      String missingItemSql =
          "DELETE FROM character_item_quick_slot WHERE character_id=?"
              + " AND NOT EXISTS (SELECT 1 FROM character_inventory inv"
              + " WHERE inv.character_id=character_item_quick_slot.character_id"
              + " AND inv.item_id=character_item_quick_slot.item_id"
              + " AND inv.stack_count>0 AND inv.equipped=0)";
      try (PreparedStatement ps = conn.prepareStatement(missingItemSql)) {
        ps.setLong(1, characterId);
        ps.executeUpdate();
      }
    }
    return List.copyOf(clearedSlots);
  }

  private static void collectConflictingItemSlots(
      Connection conn, long characterId, String newClassCode, Set<Integer> out)
      throws SQLException {
    String sql =
        "SELECT DISTINCT slot FROM character_item_quick_slot WHERE character_id=? AND skill_tab=0"
            + " AND slot IN (SELECT slot FROM promotion_default_quick_slot WHERE class_id=?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, newClassCode);
      try (ResultSet rows = ps.executeQuery()) {
        while (rows.next()) {
          out.add(rows.getInt(1));
        }
      }
    }
  }

  private static void collectMissingItemSlots(
      Connection conn, long characterId, Set<Integer> out) throws SQLException {
    String sql =
        "SELECT DISTINCT slot FROM character_item_quick_slot WHERE character_id=?"
            + " AND NOT EXISTS (SELECT 1 FROM character_inventory inv"
            + " WHERE inv.character_id=character_item_quick_slot.character_id"
            + " AND inv.item_id=character_item_quick_slot.item_id"
            + " AND inv.stack_count>0 AND inv.equipped=0)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rows = ps.executeQuery()) {
        while (rows.next()) {
          out.add(rows.getInt(1));
        }
      }
    }
  }

  private static void casUpdateGameCharacterClass(
      Connection conn, long characterId, int expectedOldClassId, int targetClassId)
      throws SQLException {
    boolean hasUpdatedAt = L003SkillLedgerSupport.hasColumn(conn, "game_character", "updated_at");
    String sql =
        hasUpdatedAt
            ? "UPDATE game_character SET class_id=?, updated_at=? WHERE id=? AND class_id=?"
            : "UPDATE game_character SET class_id=? WHERE id=? AND class_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = 1;
      ps.setInt(idx++, targetClassId);
      if (hasUpdatedAt) {
        ps.setString(idx++, SQLITE_UTC.format(Instant.now()));
      }
      ps.setLong(idx++, characterId);
      ps.setInt(idx, expectedOldClassId);
      if (ps.executeUpdate() != 1) {
        throw new Rejected(Reason.CLASS_MISMATCH, "CAS game_character.class_id update failed");
      }
    }
  }

  private static void insertClassChangeRecord(
      Connection conn, long characterId, String changeKey, String oldClass, String newClass)
      throws SQLException {
    String sql =
        "INSERT INTO character_class_change(character_id,quest_id,old_class,new_class)"
            + " VALUES(?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, changeKey);
      ps.setString(3, oldClass);
      ps.setString(4, newClass);
      if (ps.executeUpdate() != 1) {
        throw new SQLException("Failed to record character_class_change");
      }
    }
  }

  private static Map<Integer, String> readDefaultQuickSlots(Connection conn, String newClassCode)
      throws SQLException {
    var slots = new LinkedHashMap<Integer, String>();
    if (!L003SkillLedgerSupport.tableExists(conn, "promotion_default_quick_slot")) {
      return slots;
    }
    String sql =
        "SELECT slot, skill_id FROM promotion_default_quick_slot WHERE class_id=? ORDER BY slot";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, newClassCode);
      try (ResultSet rows = ps.executeQuery()) {
        while (rows.next()) {
          int slot = rows.getInt(1);
          String skillId = rows.getString(2);
          if (slot >= 1 && skillId != null && !skillId.isBlank()) {
            slots.putIfAbsent(slot, skillId.trim());
          }
        }
      }
    }
    return slots;
  }

  private static Map<String, Integer> invertQuickSlots(Map<Integer, String> slotToSkill) {
    var skillToSlot = new LinkedHashMap<String, Integer>();
    for (Map.Entry<Integer, String> entry : slotToSkill.entrySet()) {
      skillToSlot.putIfAbsent(entry.getValue(), entry.getKey());
    }
    return skillToSlot;
  }

  private static Set<String> collectNewClassDefaultSkills(
      Connection conn, ClassTransition transition, Map<String, Integer> defaultSlots)
      throws SQLException {
    var defaults = new LinkedHashSet<String>();
    if (L003SkillLedgerSupport.tableExists(conn, "promotion_default_skill")) {
      String sql = "SELECT skill_id FROM promotion_default_skill WHERE class_id=? ORDER BY rowid";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, transition.newClassCode());
        try (ResultSet rows = ps.executeQuery()) {
          while (rows.next()) {
            addIfNotBlank(defaults, rows.getString(1));
          }
        }
      }
    }
    appendPipeSeparated(defaults, transition.initialSkills());
    appendPipeSeparated(defaults, transition.defaultSkills());
    defaults.addAll(defaultSlots.keySet());
    return defaults;
  }

  private static List<String> upsertDefaultSkills(
      Connection conn,
      long characterId,
      Set<String> defaults,
      Map<String, Integer> defaultSlots,
      String changeKey)
      throws SQLException {
    var granted = new ArrayList<String>();
    if (defaults.isEmpty()) {
      return granted;
    }
    String upsert =
        "INSERT INTO character_skill"
            + "(character_id,skill_id,level,source,slot_order,created_at,updated_at)"
            + " VALUES(?,?,1,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)"
            + " ON CONFLICT(character_id,skill_id) DO UPDATE SET"
            + " level=MAX(character_skill.level,excluded.level),"
            + " slot_order=COALESCE(excluded.slot_order,character_skill.slot_order),"
            + " updated_at=CURRENT_TIMESTAMP";
    try (PreparedStatement exists = conn.prepareStatement("SELECT 1 FROM Skill WHERE Id=? LIMIT 1");
        PreparedStatement save = conn.prepareStatement(upsert)) {
      for (String skillId : defaults) {
        requireSkillDefined(exists, skillId);
        save.setLong(1, characterId);
        save.setString(2, skillId);
        save.setString(3, "l003:" + changeKey);
        bindSlotOrder(save, 4, defaultSlots.get(skillId));
        save.executeUpdate();
        granted.add(skillId);
      }
    }
    return granted;
  }

  private static void bindSlotOrder(PreparedStatement ps, int index, Integer slot)
      throws SQLException {
    if (slot == null) {
      ps.setNull(index, Types.INTEGER);
    } else {
      ps.setInt(index, slot);
    }
  }

  private static Map<String, Long> syncProtocolSkillInstances(Connection conn, long characterId)
      throws Exception {
    var oids = new LinkedHashMap<String, Long>();
    String sql =
        "SELECT cs.skill_id, cs.level FROM character_skill cs"
            + " WHERE cs.character_id=? AND cs.level>0"
            + " AND EXISTS (SELECT 1 FROM Skill s WHERE s.Id=cs.skill_id)"
            + " ORDER BY cs.skill_id";
    var skills = new LinkedHashMap<String, Integer>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rows = ps.executeQuery()) {
        while (rows.next()) {
          skills.put(rows.getString(1), rows.getInt(2));
        }
      }
    }
    for (var entry : skills.entrySet()) {
      Map<String, Object> instance =
          SkillInstanceDao.value(conn, characterId, entry.getKey(), entry.getValue());
      oids.put(entry.getKey(), (Long) instance.get("OidSkill"));
    }
    return oids;
  }

  private static void requireSkillDefined(PreparedStatement exists, String skillId)
      throws SQLException {
    exists.setString(1, skillId);
    try (ResultSet rows = exists.executeQuery()) {
      if (!rows.next()) {
        throw new IllegalStateException("Unknown new-class default skill: " + skillId);
      }
    }
  }

  private static void appendPipeSeparated(Set<String> target, String raw) {
    if (raw == null || raw.isBlank()) {
      return;
    }
    for (String part : raw.split("\\|")) {
      addIfNotBlank(target, part);
    }
  }

  private static void addIfNotBlank(Set<String> target, String value) {
    if (value != null && !value.isBlank()) {
      target.add(value.trim());
    }
  }
}
