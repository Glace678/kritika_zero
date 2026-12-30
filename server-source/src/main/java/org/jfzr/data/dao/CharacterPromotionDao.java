/* 【模块职责】校验转职并在调用方事务内搬迁等级技能与职业。
 * 【上游入口与下游输出】QuestRuntimeDao 授予转职，PromotionTrialSync 查询导师，ClassPromotionSync 消费 Change。
 * 【线程模型与不变量】grant 复用调用连接，人物变更与技能/SP 备份不能分开提交。
 * 【安全修改指南（供人类与轻量 AI 阅读）】测跨职业族的非法目标及重放，不把本地 NPC 存在当成已转职。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import org.jfzr.data.Database;

public final class CharacterPromotionDao {
  private final Database db;

  public CharacterPromotionDao(Database inputDb) {
    this.db = inputDb;
  }

  public static Change grant(Connection db, long characterId, QuestRulesDao.Rule rule) throws Exception {
    String nextClass = rule.reward("COMPLETE").value("ChangeClass");
    if (nextClass.isBlank()) {
      return null;
    }
    var transition = readPromotionTransition(db, characterId, nextClass, rule);
    var state = CharacterProgressionDao.state(db, characterId);
    int skillPoints = Math.max(state.skillPoints(),
        CharacterProgressionDao.initialSp(db, characterId, state.level()));
    var removedSkills = new ArrayList<String>();
    var oldSlots = new ArrayList<Integer>();
    capturePromotionSkillBackup(db, characterId, rule, state, skillPoints, removedSkills, oldSlots);
    var grantedSkills = new ArrayList<String>();
    insertConfiguredPromotionSkills(db, characterId, rule, transition.defaultSkills(), grantedSkills);
    commitPromotionState(db, characterId, rule, nextClass, transition.previousId(),
        transition.previousType(), transition.nextType(), skillPoints);
    removeOldClassOffers(db, characterId, transition.previousId(), nextClass);
    return new Change(transition.previousId(), nextClass, transition.previousType(), transition.nextType(),
        List.copyOf(grantedSkills), List.copyOf(removedSkills), List.copyOf(oldSlots),
        state.skillPoints(), skillPoints);
  }

  private static void removeOldClassOffers(Connection db, long characterId, String oldClass, String nextClass)
      throws Exception {
    var offers = new ArrayList<String>();
    try (var query = db.prepareStatement(
        "SELECT q.quest_id FROM character_quest q JOIN quest_rule_definition d ON d.quest_id=q.quest_id"
            + " WHERE q.character_id=? AND q.state='AVAILABLE' AND d.definition_xml LIKE '%<ChangeClass%'")) {
      query.setLong(1, characterId);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          offers.add(rows.getString(1));
        }
      }
    }
    if (offers.isEmpty()) {
      return;
    }
    try (var remove = db.prepareStatement(
        "DELETE FROM character_quest WHERE character_id=? AND quest_id=? AND state='AVAILABLE'")) {
      for (String questId : offers) {
        var allowed = QuestRulesDao.find(db, questId).accept().child("Classes").strings();
        if (!allowed.contains(oldClass) || allowed.contains(nextClass)) {
          continue;
        }
        remove.setLong(1, characterId);
        remove.setString(2, questId);
        remove.executeUpdate();
      }
    }
  }

  public boolean blocksMain(long characterId, String questId) {
    try (var connection = db.open()) {
      String base = creatableClass(connection, characterId);
      if (base == null) {
        return false;
      }
      var advanced = advancedClasses(connection, base);
      var pending = new ArrayDeque<String>();
      pending.add(questId);
      var visited = new HashSet<String>();
      while (!pending.isEmpty() && visited.size() < 128) {
        String id = pending.removeFirst();
        if (!visited.add(id) || completedPromotionAncestor(connection, characterId, id)) {
          continue;
        }
        var rule = QuestRulesDao.find(connection, id);
        if (rule == null) {
          continue;
        }
        var accept = rule.accept();
        var classes = accept.child("Classes").strings();
        if (!classes.contains(base) && classes.stream().anyMatch(advanced::contains)) {
          return true;
        }
        pending.addAll(accept.child("PrecedingQuests").strings());
        pending.addAll(accept.child("PrecedingQuestsTypeOr").strings());
      }
      return false;
    } catch (Exception failure) {
      throw new IllegalStateException("Read main promotion gate failed", failure);
    }
  }

  private static String creatableClass(Connection db, long characterId) throws java.sql.SQLException {
    try (var query = db.prepareStatement(
        "SELECT ci.Id FROM game_character ch JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id"
            + " WHERE ch.id=? AND lower(ci.IsCreateableClass)='true'")) {
      query.setLong(1, characterId);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  private static HashSet<String> advancedClasses(Connection db, String base) throws java.sql.SQLException {
    var result = new HashSet<String>();
    try (var query = db.prepareStatement(
        "SELECT Id FROM ClassInfo WHERE ActionListId=? AND Id<>? AND lower(COALESCE(IsCreateableClass,'false'))<>'true'")) {
      query.setString(1, base);
      query.setString(2, base);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          result.add(rows.getString(1));
        }
      }
    }
    return result;
  }

  public String requiredMessage() {
    return PromotionNpcRules.requiredMessage(db);
  }

  public boolean localNpc(String questId, String stageId, String npcId) {
    return PromotionNpcRules.localNpc(db, questId, stageId, npcId);
  }

  public boolean mentor(String mentorKey, String inputMentorKey) {
    return this.summonAllowed(mentorKey, inputMentorKey, null);
  }

  public boolean summonAllowed(String stageId, String npcId, String trainerId) {
    return PromotionNpcRules.summonAllowed(db, stageId, npcId, trainerId);
  }

  public boolean canSummonTrialTrainer(
      long characterId, String stageId, String mentorNpcId, String trainerNpcId) {
    if (characterId <= 0 || isBlank(stageId) || isBlank(mentorNpcId) || isBlank(trainerNpcId)
        || !summonAllowed(stageId, mentorNpcId, trainerNpcId)) {
      return false;
    }
    try (var connection = db.open()) {
      String baseClass = creatableClass(connection, characterId);
      if (baseClass == null) {
        return false;
      }
      int level = eligibleCharacterLevel(connection, characterId);
      if (level < 0) {
        return false;
      }
      for (String questId : localNpcQuests(connection, stageId, trainerNpcId)) {
        if (trialQuestEligible(connection, characterId, baseClass, level, questId)) {
          return true;
        }
      }
      return false;
    } catch (Exception failure) {
      throw new IllegalStateException("Read trial trainer eligibility failed", failure);
    }
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }

  private static int eligibleCharacterLevel(Connection connection, long characterId)
      throws java.sql.SQLException {
    try (var query = connection.prepareStatement(
        "SELECT ch.level FROM game_character ch WHERE ch.id=?"
            + " AND NOT EXISTS(SELECT 1 FROM character_class_change cc WHERE cc.character_id=ch.id)")) {
      query.setLong(1, characterId);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getInt(1) : -1;
      }
    }
  }

  private static List<String> localNpcQuests(
      Connection connection, String stageId, String trainerNpcId) throws java.sql.SQLException {
    var quests = new ArrayList<String>();
    try (var query = connection.prepareStatement(
        "SELECT quest_id FROM promotion_local_npc WHERE stage_id=? AND npc_id=?")) {
      query.setString(1, stageId);
      query.setString(2, trainerNpcId);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          quests.add(rows.getString(1));
        }
      }
    }
    return quests;
  }

  private static boolean trialQuestEligible(
      Connection connection, long characterId, String baseClass, int level, String questId)
      throws Exception {
    if (completedPromotionAncestor(connection, characterId, questId)) {
      return false;
    }
    var rule = QuestRulesDao.find(connection, questId);
    if (rule == null || level < rule.level()) {
      return false;
    }
    var classes = rule.accept().child("Classes").strings();
    if (!classes.isEmpty() && !classes.contains(baseClass)) {
      return false;
    }
    String state = characterQuestState(connection, characterId, questId);
    if (state != null) {
      return "AVAILABLE".equals(state) || "ACCEPTED".equals(state) || "COMPLETABLE".equals(state);
    }
    return precedingQuestsCompleted(connection, characterId, rule.accept());
  }

  private static String characterQuestState(
      Connection connection, long characterId, String questId) throws java.sql.SQLException {
    try (var query = connection.prepareStatement(
        "SELECT state FROM character_quest WHERE character_id=? AND quest_id=?")) {
      query.setLong(1, characterId);
      query.setString(2, questId);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  private static boolean precedingQuestsCompleted(
      Connection connection, long characterId, QuestRulesDao.Value accept) throws java.sql.SQLException {
    for (String prior : accept.child("PrecedingQuests").strings()) {
      if (!completedPromotionAncestor(connection, characterId, prior)) {
        return false;
      }
    }
    var alternatives = accept.child("PrecedingQuestsTypeOr").strings();
    if (alternatives.isEmpty()) {
      return true;
    }
    for (String alternative : alternatives) {
      if (completedPromotionAncestor(connection, characterId, alternative)) {
        return true;
      }
    }
    return false;
  }

  public String templateClass(String templateClassKey) {
    try (Connection connection = this.db.open();
        PreparedStatement findClassInfo =
            connection.prepareStatement(
                "SELECT ActionListId FROM ClassInfo WHERE Id=? ORDER BY row_id LIMIT 1"); ) {
      findClassInfo.setString(1, templateClassKey);

      try (ResultSet rows = findClassInfo.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Read promotion template family failed", failure);
    }
  }

  public static record Change(
      String oldClass,
      String newClass,
      int oldType,
      int newType,
      List<String> grantedSkills,
      List<String> removedSkills,
      List<Integer> oldSlots,
      int oldSp,
      int newSp) {}

  private static boolean completedPromotionAncestor(
      Connection connection, long blocksMainId, String removeFirst) throws java.sql.SQLException {
    try (PreparedStatement findCharacterQuestHistory =
        connection.prepareStatement(
            "SELECT 1 FROM character_quest_history WHERE character_id=? AND quest_id=?")) {
      findCharacterQuestHistory.setLong(1, blocksMainId);
      findCharacterQuestHistory.setString(2, removeFirst);

      try (ResultSet localRows = findCharacterQuestHistory.executeQuery()) {
        return localRows.next();
      }
    }
  }

  private static void capturePromotionSkillBackup(
      Connection connection,
      long grantId,
      QuestRulesDao.Rule rule,
      CharacterProgressionDao.State currentState,
      int localNumber,
      List<String> entries,
      List<Integer> currentEntries)
      throws java.sql.SQLException {
    try (PreparedStatement findCharacterSkill =
        connection.prepareStatement(
            "SELECT skill_id,slot_order FROM character_skill WHERE character_id=? AND skill_id NOT LIKE 'RoleSkill_%'")) {
      findCharacterSkill.setLong(1, grantId);

      try (ResultSet currentRows = findCharacterSkill.executeQuery()) {
        collectPreviousSkills(currentRows, entries, currentEntries);
      }
    }

    try (PreparedStatement insertCharacterPromotionSkillBackup =
        connection.prepareStatement(
            "INSERT INTO character_promotion_skill_backup SELECT character_id,?,skill_id,level,source,slot_order FROM character_skill WHERE character_id=?")) {
      insertCharacterPromotionSkillBackup.setString(1, rule.id());
      insertCharacterPromotionSkillBackup.setLong(2, grantId);
      insertCharacterPromotionSkillBackup.executeUpdate();
    }

    try (PreparedStatement insertCharacterPromotionSpBackup =
        connection.prepareStatement("INSERT INTO character_promotion_sp_backup VALUES(?,?,?,?)")) {
      insertCharacterPromotionSpBackup.setLong(1, grantId);
      insertCharacterPromotionSpBackup.setString(2, rule.id());
      insertCharacterPromotionSpBackup.setInt(3, currentState.skillPoints());
      insertCharacterPromotionSpBackup.setInt(4, localNumber);
      insertCharacterPromotionSpBackup.executeUpdate();
    }

    try (PreparedStatement deleteCharacterSkill =
        connection.prepareStatement(
            "DELETE FROM character_skill WHERE character_id=? AND skill_id NOT LIKE 'RoleSkill_%'")) {
      deleteCharacterSkill.setLong(1, grantId);
      deleteCharacterSkill.executeUpdate();
    }
  }

  private static void collectPreviousSkills(ResultSet rows, List<String> skills, List<Integer> slots)
      throws java.sql.SQLException {
    while (rows.next()) {
      skills.add(rows.getString(1));
      int slot = rows.getInt(2);
      if (!rows.wasNull()) {
        slots.add(slot);
      }
    }
  }

  private static PromotionTransition readPromotionTransition(
      Connection connection, long grantId, String currentValue, QuestRulesDao.Rule rule)
      throws java.sql.SQLException {
    try (PreparedStatement findGameCharacter =
        connection.prepareStatement(
            "SELECT old.Id,old.ClassType,old.ActionListId,old.IsCreateableClass,next.ClassType,next.ActionListId,next.DefaultSkills FROM game_character ch JOIN ClassInfo old ON CAST(old.ClassType AS INTEGER)=ch.class_id JOIN ClassInfo next ON next.Id=? WHERE ch.id=? ORDER BY old.row_id,next.row_id LIMIT 1")) {
      findGameCharacter.setString(1, currentValue);
      findGameCharacter.setLong(2, grantId);

      try (ResultSet rows = findGameCharacter.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown promotion character/target: " + currentValue);
        }

        String text = rows.getString(1);
        int number = rows.getInt(2);
        String localText = rows.getString(3);
        int currentNumber = rows.getInt(5);
        String currentText = rows.getString(7);
        if (!"true".equalsIgnoreCase(rows.getString(4))
            || !Objects.equals(localText, rows.getString(6))
            || number == currentNumber
            || !rule.accept().child("Classes").strings().contains(text)) {
          throw new IllegalArgumentException("Invalid promotion class transition");
        }
        return new PromotionTransition(text, number, currentNumber, currentText);
      }
    }
  }

  private record PromotionTransition(
      String previousId, int previousType, int nextType, String defaultSkills) {}

  private static void insertConfiguredPromotionSkills(Connection db, long characterId,
      QuestRulesDao.Rule rule, String defaults, List<String> granted) throws java.sql.SQLException {
    if (defaults == null || defaults.isBlank()) {
      return;
    }
    try (var exists = db.prepareStatement("SELECT 1 FROM Skill WHERE Id=? LIMIT 1");
        var insert = db.prepareStatement(
            "INSERT OR IGNORE INTO character_skill(character_id,skill_id,level,source,slot_order,"
                + "created_at,updated_at)"
                + " VALUES(?,?,1,?,NULL,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)")) {
      for (String id : defaults.split("\\|")) {
        if (id.isBlank()) {
          continue;
        }
        requireConfiguredSkill(exists, id);
        insert.setLong(1, characterId);
        insert.setString(2, id);
        insert.setString(3, "promotion:" + rule.id());
        if (insert.executeUpdate() > 0) {
          granted.add(id);
        }
      }
    }
  }

  private static void requireConfiguredSkill(PreparedStatement exists, String id) throws java.sql.SQLException {
    exists.setString(1, id);
    try (var rows = exists.executeQuery()) {
      if (!rows.next()) {
        throw new IllegalStateException("Unknown configured promotion skill: " + id);
      }
    }
  }

  private static void commitPromotionState(
      Connection connection,
      long grantId,
      QuestRulesDao.Rule rule,
      String currentValue,
      String text,
      int number,
      int currentNumber,
      int localNumber)
      throws Exception {
    try (PreparedStatement updateCharacterSkill =
        connection.prepareStatement(
            "UPDATE character_skill SET slot_order=(SELECT slot FROM promotion_default_quick_slot WHERE class_id=? AND skill_id=character_skill.skill_id) WHERE character_id=? AND source=?")) {
      updateCharacterSkill.setString(1, currentValue);
      updateCharacterSkill.setLong(2, grantId);
      updateCharacterSkill.setString(3, "promotion:" + rule.id());
      updateCharacterSkill.executeUpdate();
    }

    try (PreparedStatement insertCharacterProgression =
        connection.prepareStatement(
            "INSERT INTO character_progression(character_id,skill_points) VALUES(?,?) ON CONFLICT(character_id) DO UPDATE SET skill_points=excluded.skill_points,updated_at=CURRENT_TIMESTAMP")) {
      insertCharacterProgression.setLong(1, grantId);
      insertCharacterProgression.setInt(2, localNumber);
      insertCharacterProgression.executeUpdate();
    }

    try (PreparedStatement updateGameCharacter =
        connection.prepareStatement(
            "UPDATE game_character SET class_id=?,updated_at=CURRENT_TIMESTAMP WHERE id=? AND class_id=?")) {
      updateGameCharacter.setInt(1, currentNumber);
      updateGameCharacter.setLong(2, grantId);
      updateGameCharacter.setInt(3, number);
      if (updateGameCharacter.executeUpdate() != 1) {
        throw new IllegalStateException("Promotion source class changed");
      }
    }

    SkillGrowthDao.synchronize(connection, grantId);

    try (PreparedStatement insertCharacterClassChange =
        connection.prepareStatement(
            "INSERT INTO character_class_change(character_id,quest_id,old_class,new_class) VALUES(?,?,?,?)")) {
      insertCharacterClassChange.setLong(1, grantId);
      insertCharacterClassChange.setString(2, rule.id());
      insertCharacterClassChange.setString(3, text);
      insertCharacterClassChange.setString(4, currentValue);
      insertCharacterClassChange.executeUpdate();
    }
  }
}
