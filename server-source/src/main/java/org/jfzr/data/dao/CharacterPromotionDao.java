/*
 * 【模块职责】校验转职并在调用方事务内搬迁等级技能与职业。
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
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import org.jfzr.data.Database;

public final class CharacterPromotionDao {
  private final Database db;

  public CharacterPromotionDao(Database inputDb) {
    this.db = inputDb;
  }

  public static CharacterPromotionDao.Change grant(
      Connection connection, long grantId, QuestRulesDao.Rule rule) throws Exception {
    String currentValue = rule.reward("COMPLETE").value("ChangeClass");
    if (currentValue.isBlank()) {
      return null;
    }

    String text;
    String currentText;
    int number;
    int currentNumber;
    PromotionTransition transition =
        readPromotionTransition(connection, grantId, currentValue, rule);
    text = transition.previousId();
    number = transition.previousType();
    currentNumber = transition.nextType();
    currentText = transition.defaultSkills();

    CharacterProgressionDao.State currentState = CharacterProgressionDao.state(connection, grantId);
    int localNumber =
        Math.max(
            currentState.skillPoints(),
            CharacterProgressionDao.initialSp(connection, grantId, currentState.level()));
    ArrayList entries = new ArrayList();
    ArrayList currentEntries = new ArrayList();

    capturePromotionSkillBackup(
        connection, grantId, rule, currentState, localNumber, entries, currentEntries);
    ArrayList localEntries = new ArrayList();

    insertConfiguredPromotionSkills(connection, grantId, rule, currentText, localEntries);
    commitPromotionState(
        connection, grantId, rule, currentValue, text, number, currentNumber, localNumber);
    ArrayList entries2 = new ArrayList();

    try (PreparedStatement findCharacterQuest =
        connection.prepareStatement(
            "SELECT q.quest_id FROM character_quest q JOIN quest_rule_definition d ON d.quest_id=q.quest_id WHERE q.character_id=? AND q.state='AVAILABLE' AND d.definition_xml LIKE '%<ChangeClass%'")) {
      findCharacterQuest.setLong(1, grantId);

      try (ResultSet rows2 = findCharacterQuest.executeQuery()) {
        while (rows2.next()) {
          entries2.add(rows2.getString(1));
        }
      }
    }

    for (String text3 : (java.lang.Iterable<String>) (java.lang.Iterable<?>) (entries2)) {
      QuestRulesDao.Rule currentRule = QuestRulesDao.find(connection, text3);
      List entries3 = currentRule.accept().child("Classes").strings();
      if (entries3.contains(text) && !entries3.contains(currentValue)) {
        try (PreparedStatement deleteCharacterQuest =
            connection.prepareStatement(
                "DELETE FROM character_quest WHERE character_id=? AND quest_id=? AND state='AVAILABLE'")) {
          deleteCharacterQuest.setLong(1, grantId);
          deleteCharacterQuest.setString(2, text3);
          deleteCharacterQuest.executeUpdate();
        }
      }
    }

    return new CharacterPromotionDao.Change(
        text,
        currentValue,
        number,
        currentNumber,
        List.copyOf(localEntries),
        List.copyOf(entries),
        List.copyOf(currentEntries),
        currentState.skillPoints(),
        localNumber);
  }

  public boolean blocksMain(long blocksMainId, String blocksMainKey) {
    try (Connection connection = this.db.open()) {
      boolean enabled;

      String text;
      try (PreparedStatement findGameCharacter =
          connection.prepareStatement(
              "SELECT ci.Id FROM game_character ch JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id WHERE ch.id=? AND lower(ci.IsCreateableClass)='true'")) {
        findGameCharacter.setLong(1, blocksMainId);

        try (ResultSet rows = findGameCharacter.executeQuery()) {
          if (!rows.next()) {
            return false;
          }

          text = rows.getString(1);
        }
      }

      HashSet members = new HashSet();

      try (PreparedStatement findClassInfo =
          connection.prepareStatement(
              "SELECT Id FROM ClassInfo WHERE ActionListId=? AND Id<>? AND lower(COALESCE(IsCreateableClass,'false'))<>'true'")) {
        findClassInfo.setString(1, text);
        findClassInfo.setString(2, text);

        try (ResultSet currentRows = findClassInfo.executeQuery()) {
          while (currentRows.next()) {
            members.add(currentRows.getString(1));
          }
        }
      }

      ArrayDeque arrayDeque = new ArrayDeque();
      arrayDeque.add(blocksMainKey);
      HashSet currentMembers = new HashSet();

      while (!arrayDeque.isEmpty() && currentMembers.size() < 128) {
        String removeFirst = (String) arrayDeque.removeFirst();
        if (!(currentMembers.add(removeFirst))) {
          continue;
        }

        if (completedPromotionAncestor(connection, blocksMainId, removeFirst)) {
          continue;
        }

        QuestRulesDao.Rule rule = QuestRulesDao.find(connection, removeFirst);
        if (rule != null) {
          List entries = rule.accept().child("Classes").strings();
          if (!entries.contains(text) && entries.stream().anyMatch(members::contains)) {
            return true;
          }

          arrayDeque.addAll(rule.accept().child("PrecedingQuests").strings());
          arrayDeque.addAll(rule.accept().child("PrecedingQuestsTypeOr").strings());
        }
      }

      enabled = false;

      return enabled;
    } catch (Exception failure) {
      throw new IllegalStateException("Read main promotion gate failed", failure);
    }
  }

  public String requiredMessage() {
    try {
      String text;
      try (Connection connection = this.db.open();
          PreparedStatement findGameplaySetting =
              connection.prepareStatement(
                  "SELECT value FROM gameplay_setting WHERE key='quest.promotion_required_message'");
          ResultSet rows = findGameplaySetting.executeQuery(); ) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing promotion message configuration");
        }

        text = rows.getString(1);
      }

      return text;
    } catch (Exception failure) {
      throw new IllegalStateException("Read promotion message failed", failure);
    }
  }

  public boolean localNpc(String localNpcKey, String inputLocalNpcKey, String localLocalNpcKey) {
    try {
      boolean enabled;
      try (Connection connection = this.db.open();
          PreparedStatement findPromotionLocalNpc =
              connection.prepareStatement(
                  "SELECT 1 FROM promotion_local_npc WHERE quest_id=? AND stage_id=? AND npc_id=?"); ) {
        findPromotionLocalNpc.setString(1, localNpcKey);
        findPromotionLocalNpc.setString(2, inputLocalNpcKey);
        findPromotionLocalNpc.setString(3, localLocalNpcKey);

        try (ResultSet rows = findPromotionLocalNpc.executeQuery()) {
          enabled = rows.next();
        }
      }

      return enabled;
    } catch (Exception failure) {
      throw new IllegalStateException("Read scripted promotion NPC failed", failure);
    }
  }

  public boolean mentor(String mentorKey, String inputMentorKey) {
    return this.summonAllowed(mentorKey, inputMentorKey, null);
  }

  public boolean summonAllowed(
      String summonAllowedKey, String inputSummonAllowedKey, String localSummonAllowedKey) {
    try {
      boolean enabled;
      try (Connection connection = this.db.open();
          PreparedStatement findPromotionTrialMentor =
              connection.prepareStatement(
                  "SELECT 1 FROM promotion_trial_mentor WHERE stage_id=? AND npc_id=? AND (? IS NULL OR trainer_id=?)"); ) {
        findPromotionTrialMentor.setString(1, summonAllowedKey);
        findPromotionTrialMentor.setString(2, inputSummonAllowedKey);
        findPromotionTrialMentor.setString(3, localSummonAllowedKey);
        findPromotionTrialMentor.setString(4, localSummonAllowedKey);

        try (ResultSet rows = findPromotionTrialMentor.executeQuery()) {
          enabled = rows.next();
        }
      }

      return enabled;
    } catch (Exception failure) {
      throw new IllegalStateException("Read trial mentor policy failed", failure);
    }
  }

  public String templateClass(String templateClassKey) {
    try {
      String text;
      try (Connection connection = this.db.open();
          PreparedStatement findClassInfo =
              connection.prepareStatement(
                  "SELECT ActionListId FROM ClassInfo WHERE Id=? ORDER BY row_id LIMIT 1"); ) {
        findClassInfo.setString(1, templateClassKey);

        try (ResultSet rows = findClassInfo.executeQuery()) {
          text = rows.next() ? rows.getString(1) : null;
        }
      }

      return text;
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
      ArrayList entries,
      ArrayList currentEntries)
      throws java.sql.SQLException {
    try (PreparedStatement findCharacterSkill =
        connection.prepareStatement(
            "SELECT skill_id,slot_order FROM character_skill WHERE character_id=? AND skill_id NOT LIKE 'RoleSkill_%'")) {
      findCharacterSkill.setLong(1, grantId);

      try (ResultSet currentRows = findCharacterSkill.executeQuery()) {
        while (currentRows.next()) {
          entries.add(currentRows.getString(1));
          int number2 = currentRows.getInt(2);
          if (!currentRows.wasNull()) {
            currentEntries.add(number2);
          }
        }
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

  private static void insertConfiguredPromotionSkills(
      Connection connection,
      long grantId,
      QuestRulesDao.Rule rule,
      String currentText,
      ArrayList localEntries)
      throws java.sql.SQLException {
    for (String text2 :
        (java.lang.Iterable<String>)
            (java.lang.Iterable<?>)
                (currentText == null ? List.of() : Arrays.asList(currentText.split("\\|")))) {
      if (!(!text2.isBlank())) {
        continue;
      }

      try (PreparedStatement findSkill =
          connection.prepareStatement("SELECT 1 FROM Skill WHERE Id=? LIMIT 1")) {
        findSkill.setString(1, text2);

        try (ResultSet localRows = findSkill.executeQuery()) {
          if (!localRows.next()) {
            throw new IllegalStateException("Unknown configured promotion skill: " + text2);
          }
        }
      }

      try (PreparedStatement insertCharacterSkill =
          connection.prepareStatement(
              ("INSERT OR IGNORE INTO character_skill(character_id,skill_id,level,sourc"
                  + "e,slot_order,created_at,updated_at) "
                  + "VALUES(?,?,1,?,NULL,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)"))) {
        insertCharacterSkill.setLong(1, grantId);
        insertCharacterSkill.setString(2, text2);
        insertCharacterSkill.setString(3, "promotion:" + rule.id());
        if (insertCharacterSkill.executeUpdate() > 0) {
          localEntries.add(text2);
        }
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
