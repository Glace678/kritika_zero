/* 【模块职责】提供职业技能目录、角色拥有技能及快捷栏顺序。
 * 【上游入口与下游输出】GameContext、RolePanelValues 和 RoleBusinessFrames 读取 class_skill 与 character_skill。
 * 【线程模型与不变量】初始化使用 BEGIN IMMEDIATE，既有快捷栏状态不能当作未初始化。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用已有手动槽、重复初始化和无匹配职业回归。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.data.Database;
import org.jfzr.redteam.guards.L089_ClassSkillConsistencyGuard;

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
    TreeMap sortedLookup = new TreeMap();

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
    L089_ClassSkillConsistencyGuard.ensureInitialSkillsConsistent(
        this.db, ensureInitialSkillsId, ensureInitialSkillsKey);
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
    return catalogQueries.findSpecialFromSkillTable(findSpecialFromSkillTableKey, inputFindSpecialFromSkillTableKey);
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
}
