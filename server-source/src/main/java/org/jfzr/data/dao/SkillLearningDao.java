/*
 * 【模块职责】校验技能学习请求并事务化修改技能等级和 SP。
 * 【上游入口与下游输出】SkillActions 传入 SkillActionCodec.Request，消费 Change 或拒绝结果。
 * 【线程模型与不变量】BEGIN IMMEDIATE 内定价与扣点，技能写入和剩余点数一起提交。
 * 【安全修改指南（供人类与轻量 AI 阅读）】合成库验证未启用标签页、负配置 SP 成本、余额不足和多项回滚。
 */
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.protocol.SkillActionCodec;

public final class SkillLearningDao {
  private final Database db;

  public SkillLearningDao(Database inputDb) {
    this.db = inputDb;
  }

  public SkillLearningDao.Change learn(long learnId, SkillActionCodec.Request request) {
    if (request.tab() != 0) {
      throw new SkillLearningDao.Rejected("Skill tab is not enabled", 4);
    }

    try (Connection connection = this.db.open();
        Statement statement = connection.createStatement(); ) {
      statement.execute("PRAGMA busy_timeout=5000");
      statement.execute("BEGIN IMMEDIATE");

      try {
        CharacterProgressionDao.State state = CharacterProgressionDao.state(connection, learnId);

        String text = readSkillClass(connection, learnId);
        HashMap<String, Integer> lookup = readLearnedSkills(connection, learnId);
        HashMap<Integer, SkillLearningDao.Definition> definitionByKey =
            loadSkillDefinitions(connection);
        LinkedHashMap orderedLookup = new LinkedHashMap();
        LinkedHashMap currentOrderedLookup = new LinkedHashMap();
        HashMap<String, Integer> currentLookup = new HashMap<>(lookup);

        planSkillTargets(
            connection,
            request,
            state,
            text,
            definitionByKey,
            lookup,
            currentLookup,
            orderedLookup,
            currentOrderedLookup);

        validateSkillDependencies(connection, request, definitionByKey, currentLookup);

        int number2 = 0;

        for (int number3 :
            (java.lang.Iterable<Integer>) (java.lang.Iterable<?>) (currentOrderedLookup.values())) {
          number2 = Math.addExact(number2, number3);
        }

        if (number2 > state.skillPoints()) {
          throw new SkillLearningDao.Rejected("Not enough SP", 1);
        }

        persistLearnedSkillChanges(
            connection, learnId, orderedLookup, currentOrderedLookup, lookup);

        int number4 = state.skillPoints() - number2;

        try (PreparedStatement insertCharacterProgression =
            connection.prepareStatement(
                "INSERT INTO character_progression(character_id,skill_points) VALUES(?,?) ON CONFLICT(character_id) DO UPDATE SET skill_points=excluded.skill_points,updated_at=CURRENT_TIMESTAMP")) {
          insertCharacterProgression.setLong(1, learnId);
          insertCharacterProgression.setInt(2, number4);
          insertCharacterProgression.executeUpdate();
        }

        statement.execute("COMMIT");
        return new SkillLearningDao.Change(
            Collections.unmodifiableMap(orderedLookup),
            state.skillPoints(),
            number4,
            request.tab());

      } catch (Exception failure) {
        statement.execute("ROLLBACK");
        throw failure;
      }
    } catch (SkillLearningDao.Rejected rejected) {
      throw rejected;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Learn skill transaction failed", currentFailure);
    }
  }

  private static int cost(
      Connection connection, SkillLearningDao.Definition definition, int inputResult)
      throws Exception {
    int currentCost = definition.cost();

    try (PreparedStatement findOverrideSkillInfo =
        connection.prepareStatement(
            "SELECT SkillLevelRange,SpToLearn FROM OverrideSkillInfo WHERE _parent_table='Skill' AND _parent_row_id=? ORDER BY row_id")) {
      findOverrideSkillInfo.setString(1, Long.toString(definition.row()));

      try (ResultSet rows = findOverrideSkillInfo.executeQuery()) {
        while (rows.next()) {
          double[] amounts = SdbSectorReader.parseVec(rows.getString(1));
          if (amounts != null
              && amounts.length == 2
              && (double) inputResult >= amounts[0]
              && (double) inputResult <= amounts[1]
              && rows.getString(2) != null) {
            currentCost = rows.getInt(2);
          }
        }
      }
    }

    if (currentCost < 0) {
      throw new IllegalStateException("Negative configured SP cost");
    } else {
      return currentCost;
    }
  }

  public static record Change(Map<String, Integer> levels, int oldSp, int newSp, int tab) {}

  private static record Definition(
      long row,
      String id,
      String owner,
      String usable,
      int maximum,
      int minimum,
      int interval,
      int limited,
      int cost,
      String incompatible,
      boolean gated) {}

  public static final class Rejected extends IllegalArgumentException {
    public final int result;

    Rejected(String text, int inputResult) {
      super(text);
      this.result = inputResult;
    }
  }

  private static String readSkillClass(Connection connection, long learnId) throws Exception {
    String text;
    try (PreparedStatement findGameCharacter =
        connection.prepareStatement(
            "SELECT ci.Id FROM game_character ch JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id WHERE ch.id=? ORDER BY ci.row_id LIMIT 1")) {
      findGameCharacter.setLong(1, learnId);

      try (ResultSet rows = findGameCharacter.executeQuery()) {
        if (!rows.next()) {
          throw new SkillLearningDao.Rejected("Unknown character", 4);
        }

        text = rows.getString(1);
      }
    }

    return text;
  }

  private static HashMap<String, Integer> readLearnedSkills(Connection connection, long learnId)
      throws Exception {
    HashMap<String, Integer> lookup = new HashMap<>();

    try (PreparedStatement findCharacterSkill =
        connection.prepareStatement(
            "SELECT skill_id,level FROM character_skill WHERE character_id=?")) {
      findCharacterSkill.setLong(1, learnId);

      try (ResultSet currentRows = findCharacterSkill.executeQuery()) {
        while (currentRows.next()) {
          lookup.put(currentRows.getString(1), currentRows.getInt(2));
        }
      }
    }

    return lookup;
  }

  private static HashMap<Integer, SkillLearningDao.Definition> loadSkillDefinitions(
      Connection connection) throws Exception {
    HashMap<Integer, SkillLearningDao.Definition> definitionByKey = new HashMap<>();

    try (PreparedStatement currentStatement =
            connection.prepareStatement(
                "SELECT row_id,Id,OwnerClassType,UsableClassTypeList,SkillDetailInfo_MaxLevel,SkillDetailInfo_MinLevelToLearn,SkillDetailInfo_LearnInterval,SkillDetailInfo_LimitedLevel,SkillDetailInfo_SpToLearn,IncompatibleSkills,BeAwakenToLearn,IsAwakeningSkill,IsDeadlySkill,IsOvercome,SkillDetailInfo_AwakeningPointToLearn,SkillDetailInfo_TierAttackPowerToLearn FROM Skill ORDER BY row_id");
        ResultSet localRows = currentStatement.executeQuery(); ) {
      while (localRows.next()) {
        String currentText = localRows.getString(2);
        if (!(currentText != null)) {
          continue;
        }

        boolean currentEnabled = false;

        for (int index = 11; index <= 14; index++) {
          currentEnabled |= "true".equalsIgnoreCase(localRows.getString(index));
        }

        currentEnabled |= localRows.getInt(15) > 0 || localRows.getInt(16) > 0;
        int number = SkillInstanceDao.hash(currentText);
        SkillLearningDao.Definition definition =
            new SkillLearningDao.Definition(
                localRows.getLong(1),
                currentText,
                localRows.getString(3),
                localRows.getString(4),
                localRows.getInt(5),
                localRows.getInt(6),
                localRows.getInt(7),
                localRows.getInt(8),
                localRows.getInt(9),
                localRows.getString(10),
                currentEnabled);
        SkillLearningDao.Definition currentDefinition =
            definitionByKey.putIfAbsent(number, definition);
        if (currentDefinition != null && !currentDefinition.id().equals(currentText)) {
          throw new IllegalStateException("Ambiguous skill hash");
        }
      }
    }

    return definitionByKey;
  }

  private static void planSkillTargets(
      Connection connection,
      SkillActionCodec.Request request,
      CharacterProgressionDao.State state,
      String text,
      Map<Integer, SkillLearningDao.Definition> definitionByKey,
      Map<String, Integer> lookup,
      Map<String, Integer> currentLookup,
      Map orderedLookup,
      Map currentOrderedLookup)
      throws Exception {
    for (SkillActionCodec.Target target : request.targets()) {
      SkillLearningDao.Definition localDefinition =
          (SkillLearningDao.Definition) definitionByKey.get(target.hash());
      if (localDefinition == null) {
        throw new SkillLearningDao.Rejected("Unknown skill hash", 4);
      }

      if (!text.equals(localDefinition.owner())
          && !Arrays.asList(
                  Objects.<String>requireNonNullElse(localDefinition.usable(), "").split("\\|"))
              .contains(text)) {
        throw new SkillLearningDao.Rejected("Skill not usable by class", 4);
      }

      int currentNumber = lookup.getOrDefault(localDefinition.id(), 0);
      int currentLevel = target.level() < 0 ? currentNumber + 1 : target.level();
      if (currentLevel < currentNumber
          || currentLevel < 1
          || currentLevel > localDefinition.maximum()
          || localDefinition.limited() > 0 && currentLevel > localDefinition.limited()
          || target.overclock() != 0) {
        throw new SkillLearningDao.Rejected("Invalid skill level or unsupported overclock", 4);
      }

      if ((long) state.level()
          < (long) localDefinition.minimum()
              + (long) (currentLevel - 1) * (long) localDefinition.interval()) {
        throw new SkillLearningDao.Rejected("Character level is too low", 4);
      }

      if (localDefinition.gated()) {
        throw new SkillLearningDao.Rejected("Special skill requires its own unlock and points", 4);
      }

      int localNumber = 0;

      for (int currentIndex = currentNumber + 1; currentIndex <= currentLevel; currentIndex++) {
        localNumber = Math.addExact(localNumber, cost(connection, localDefinition, currentIndex));
      }

      currentLookup.put(localDefinition.id(), currentLevel);
      if (currentLevel != currentNumber) {
        orderedLookup.put(localDefinition.id(), Integer.valueOf(currentLevel));
        currentOrderedLookup.put(localDefinition.id(), Integer.valueOf(localNumber));
      }
    }
  }

  private static void validateSkillDependencies(
      Connection connection,
      SkillActionCodec.Request request,
      Map<Integer, SkillLearningDao.Definition> definitionByKey,
      Map<String, Integer> currentLookup)
      throws Exception {
    for (SkillActionCodec.Target currentTarget : request.targets()) {
      SkillLearningDao.Definition definition2 =
          (SkillLearningDao.Definition) definitionByKey.get(currentTarget.hash());

      checkPrecedingSkills(connection, definition2, currentLookup);

      for (String localText :
          Objects.<String>requireNonNullElse(definition2.incompatible(), "").split("\\|")) {
        if (!localText.isBlank() && currentLookup.getOrDefault(localText, 0) > 0) {
          throw new SkillLearningDao.Rejected("Incompatible skill " + localText, 4);
        }
      }
    }
  }

  private static void persistLearnedSkillChanges(
      Connection connection,
      long learnId,
      Map orderedLookup,
      Map currentOrderedLookup,
      Map<String, Integer> lookup)
      throws Exception {
    for (Entry entry :
        (java.lang.Iterable<Entry>) (java.lang.Iterable<?>) (orderedLookup.entrySet())) {
      SkillInstanceDao.value(
          connection, learnId, (String) entry.getKey(), (Integer) entry.getValue());

      try (PreparedStatement insertCharacterSkill =
          connection.prepareStatement(
              "INSERT INTO character_skill(character_id,skill_id,level,source,created_at,updated_at) VALUES(?,?,?,'skill-learn',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP) ON CONFLICT(character_id,skill_id) DO UPDATE SET level=excluded.level,updated_at=CURRENT_TIMESTAMP")) {
        insertCharacterSkill.setLong(1, learnId);
        insertCharacterSkill.setString(2, (String) entry.getKey());
        insertCharacterSkill.setInt(3, (Integer) entry.getValue());
        insertCharacterSkill.executeUpdate();
      }

      try (PreparedStatement insertCharacterSkillSpending =
          connection.prepareStatement(
              "INSERT INTO character_skill_spending(character_id,skill_id,old_level,new_level,sp_cost) VALUES(?,?,?,?,?)")) {
        insertCharacterSkillSpending.setLong(1, learnId);
        insertCharacterSkillSpending.setString(2, (String) entry.getKey());
        insertCharacterSkillSpending.setInt(3, lookup.getOrDefault(entry.getKey(), 0));
        insertCharacterSkillSpending.setInt(4, (Integer) entry.getValue());
        insertCharacterSkillSpending.setInt(5, (Integer) currentOrderedLookup.get(entry.getKey()));
        insertCharacterSkillSpending.executeUpdate();
      }
    }
  }

  private static void checkPrecedingSkills(
      Connection connection,
      SkillLearningDao.Definition definition2,
      Map<String, Integer> currentLookup)
      throws Exception {
    try (PreparedStatement findPrecedingSkill =
        connection.prepareStatement(
            "SELECT SkillId,Level FROM PrecedingSkill WHERE _parent_table='Skill' AND _parent_row_id=? ORDER BY row_id")) {
      findPrecedingSkill.setString(1, Long.toString(definition2.row()));

      try (ResultSet rows2 = findPrecedingSkill.executeQuery()) {
        while (rows2.next()) {
          if (currentLookup.getOrDefault(rows2.getString(1), 0) < rows2.getInt(2)) {
            throw new SkillLearningDao.Rejected("Missing preceding skill " + rows2.getString(1), 4);
          }
        }
      }
    }
  }
}
