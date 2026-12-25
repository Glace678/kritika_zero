/* 【模块职责】校验技能学习请求并事务化修改技能等级和 SP。
 * 【上游入口与下游输出】SkillActions 传入 SkillActionCodec.Request，消费 Change 或拒绝结果。
 * 【线程模型与不变量】BEGIN IMMEDIATE 内定价与扣点，技能写入和剩余点数一起提交。
 * 【安全修改指南（供人类与轻量 AI 阅读）】合成库验证未启用标签页、负配置 SP 成本、余额不足和多项回滚。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.protocol.SkillActionCodec;

public final class SkillLearningDao {
  private final Database db;

  public SkillLearningDao(Database inputDb) {
    this.db = inputDb;
  }

  public Change learn(long characterId, SkillActionCodec.Request request) {
    if (request.tab() != 0) {
      throw new Rejected("Skill tab is not enabled", 4);
    }
    try (var connection = db.open(); var transaction = connection.createStatement()) {
      transaction.execute("PRAGMA busy_timeout=5000");
      transaction.execute("BEGIN IMMEDIATE");
      try {
        var change = learnInTransaction(connection, characterId, request);
        transaction.execute("COMMIT");
        return change;
      } catch (Exception failure) {
        TransactionRollback.statement(transaction, failure);
        throw failure;
      }
    } catch (Rejected rejected) {
      throw rejected;
    } catch (Exception failure) {
      throw new IllegalStateException("Learn skill transaction failed", failure);
    }
  }

  private static Change learnInTransaction(Connection db, long characterId, SkillActionCodec.Request request)
      throws Exception {
    var state = CharacterProgressionDao.state(db, characterId);
    String characterClass = readSkillClass(db, characterId);
    var known = readLearnedSkills(db, characterId);
    var definitions = loadSkillDefinitions(db);
    var requested = new LinkedHashMap<String, Integer>();
    var costs = new LinkedHashMap<String, Integer>();
    var result = new HashMap<>(known);
    planSkillTargets(db, request, state, characterClass, definitions, known, result, requested, costs);
    validateSkillDependencies(db, request, definitions, result);
    int spent = 0;
    for (int cost : costs.values()) {
      spent = Math.addExact(spent, cost);
    }
    if (spent > state.skillPoints()) {
      throw new Rejected("Not enough SP", 1);
    }
    persistLearnedSkillChanges(db, characterId, requested, costs, known);
    int remaining = state.skillPoints() - spent;
    try (var write = db.prepareStatement(
        "INSERT INTO character_progression(character_id,skill_points) VALUES(?,?) ON CONFLICT(character_id)"
            + " DO UPDATE SET skill_points=excluded.skill_points,updated_at=CURRENT_TIMESTAMP")) {
      write.setLong(1, characterId);
      write.setInt(2, remaining);
      write.executeUpdate();
    }
    return new Change(Collections.unmodifiableMap(requested), state.skillPoints(), remaining, request.tab());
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
          currentCost = overrideCost(rows, inputResult, currentCost);
        }
      }
    }

    if (currentCost < 0) {
      throw new IllegalStateException("Negative configured SP cost");
    }
    return currentCost;
  }

  private static int overrideCost(ResultSet row, int level, int fallback) throws java.sql.SQLException {
    double[] range = SdbSectorReader.parseVec(row.getString(1));
    boolean matches = range != null && range.length == 2 && level >= range[0] && level <= range[1];
    return matches && row.getString(2) != null ? row.getInt(2) : fallback;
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
        if (currentText == null) {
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
      Map<String, Integer> orderedLookup,
      Map<String, Integer> currentOrderedLookup)
      throws Exception {
    for (SkillActionCodec.Target target : request.targets()) {
      SkillLearningDao.Definition localDefinition =
          definitionByKey.get(target.hash());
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
          definitionByKey.get(currentTarget.hash());

      checkPrecedingSkills(connection, definition2, currentLookup);

      for (String localText :
          Objects.<String>requireNonNullElse(definition2.incompatible(), "").split("\\|")) {
        if (!localText.isBlank() && currentLookup.getOrDefault(localText, 0) > 0) {
          throw new SkillLearningDao.Rejected("Incompatible skill " + localText, 4);
        }
      }
    }
  }

  private static void persistLearnedSkillChanges(Connection db, long characterId,
      Map<String, Integer> requested, Map<String, Integer> costs, Map<String, Integer> known) throws Exception {
    if (requested.isEmpty()) {
      return;
    }
    try (var skill = db.prepareStatement(
        "INSERT INTO character_skill(character_id,skill_id,level,source,created_at,updated_at)"
            + " VALUES(?,?,?,'skill-learn',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP) ON CONFLICT(character_id,skill_id)"
            + " DO UPDATE SET level=excluded.level,updated_at=CURRENT_TIMESTAMP");
        var receipt = db.prepareStatement(
            "INSERT INTO character_skill_spending(character_id,skill_id,old_level,new_level,sp_cost) VALUES(?,?,?,?,?)")) {
      for (var target : requested.entrySet()) {
        String id = target.getKey();
        int level = target.getValue();
        SkillInstanceDao.value(db, characterId, id, level);
        skill.setLong(1, characterId);
        skill.setString(2, id);
        skill.setInt(3, level);
        skill.executeUpdate();
        receipt.setLong(1, characterId);
        receipt.setString(2, id);
        receipt.setInt(3, known.getOrDefault(id, 0));
        receipt.setInt(4, level);
        receipt.setInt(5, costs.get(id));
        receipt.executeUpdate();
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
        requirePrecedingLevels(rows2, currentLookup);
      }
    }
  }

  private static void requirePrecedingLevels(ResultSet rows, Map<String, Integer> levels)
      throws java.sql.SQLException {
    while (rows.next()) {
      String skill = rows.getString(1);
      if (levels.getOrDefault(skill, 0) < rows.getInt(2)) {
        throw new Rejected("Missing preceding skill " + skill, 4);
      }
    }
  }
}
