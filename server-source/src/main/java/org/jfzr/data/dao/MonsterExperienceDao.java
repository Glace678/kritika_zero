/*
 * 【模块职责】计算怪物死亡事件的经验并记录同一事件只获一次。
 * 【上游入口与下游输出】MonsterExperienceSync 提供角色、副本、扇区和实体身份，查询经验曲线及倍率。
 * 【线程模型与不变量】BEGIN IMMEDIATE 内绑定死亡记录与角色经验，同一键重放不得重复发放。
 * 【安全修改指南（供人类与轻量 AI 阅读）】以虚拟角色测非法身份、缺公式和重复死亡，不能只测正向经验值。
 */
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.protocol.NpcClassifier;

public final class MonsterExperienceDao {
  private final Database db;

  public MonsterExperienceDao(Database inputDb) {
    this.db = inputDb;
  }

  public MonsterExperienceDao.Reward death(
      long deathId,
      String deathKey,
      String inputDeathKey,
      String localDeathKey,
      int deathIndex,
      String deathKey2,
      double inputAmount,
      boolean enabled) {
    if (!(deathId > 0L
        && deathKey != null
        && !deathKey.isBlank()
        && inputDeathKey != null
        && localDeathKey != null
        && deathKey2 != null
        && Double.isFinite(inputAmount)
        && !(inputAmount < 0.0))) {
      throw new IllegalArgumentException("Invalid monster XP identity/bonus");
    }

    try (Connection connection = this.db.open();
        Statement statement = connection.createStatement(); ) {

      statement.execute("PRAGMA busy_timeout=5000");
      statement.execute("BEGIN IMMEDIATE");

      return grantXpInTransaction(
          connection,
          statement,
          deathId,
          deathKey,
          inputDeathKey,
          localDeathKey,
          deathIndex,
          deathKey2,
          inputAmount,
          enabled);

    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "Grant configured monster experience failed: " + inputDeathKey + "/" + deathKey2,
          currentFailure);
    }
  }

  private static void identity(
      PreparedStatement statement,
      long identityId,
      String identityKey,
      String inputIdentityKey,
      String localIdentityKey,
      int identityIndex)
      throws SQLException {
    statement.setLong(1, identityId);
    statement.setString(2, identityKey);
    statement.setString(3, inputIdentityKey);
    statement.setString(4, localIdentityKey);
    statement.setInt(5, identityIndex);
  }

  private static boolean flag(String flagKey, String inputFlagKey) {
    String text = flagKey != null && !flagKey.isBlank() ? flagKey : inputFlagKey;
    if (text.equalsIgnoreCase("true") || text.equals("1")) {
      return true;
    } else if (!text.equalsIgnoreCase("false") && !text.equals("0")) {
      throw new IllegalArgumentException("Invalid configured boolean: " + text);
    } else {
      return false;
    }
  }

  private static String setting(Connection connection, String settingKey) throws SQLException {
    String text;
    try (PreparedStatement findMonsterExpSetting =
        connection.prepareStatement("SELECT value FROM monster_exp_setting WHERE key=?")) {
      findMonsterExpSetting.setString(1, settingKey);

      try (ResultSet rows = findMonsterExpSetting.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing monster XP setting " + settingKey);
        }

        text = rows.getString(1);
      }
    }

    return text;
  }

  private static double number(Connection connection, String numberKey) throws SQLException {
    double doubleValue = Double.parseDouble(setting(connection, numberKey));
    if (!Double.isFinite(doubleValue)) {
      throw new IllegalStateException("Nonfinite XP setting");
    } else {
      return doubleValue;
    }
  }

  private static double multiplier(
      Connection connection, String multiplierKey, String inputMultiplierKey) throws SQLException {
    double currentAmount;
    try (PreparedStatement findMonsterExpMultiplier =
        connection.prepareStatement(
            "SELECT multiplier FROM monster_exp_multiplier WHERE kind=? AND name=?")) {
      findMonsterExpMultiplier.setString(1, multiplierKey);
      findMonsterExpMultiplier.setString(2, inputMultiplierKey);

      try (ResultSet rows = findMonsterExpMultiplier.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException(
              "Missing monster XP multiplier " + multiplierKey + "/" + inputMultiplierKey);
        }

        currentAmount = rows.getDouble(1);
      }
    }

    return currentAmount;
  }

  public static record Reward(
      boolean applied, long amount, String reason, CharacterProgressionDao.Change progression) {}

  private static long calculateMonsterExperience(
      Connection connection,
      QuestRulesDao.Value currentValue,
      int localNumber,
      int currentNumber,
      int playerLevel,
      double inputAmount,
      boolean enabled)
      throws SQLException {
    long identifier = 0L;
    String exp = currentValue.child("DefaultStatus").pairs().get("Exp");
    double currentAmount;
    if (exp != null) {
      currentAmount = Double.parseDouble(exp);
    } else {
      try (PreparedStatement findMonsterExpCurve =
          connection.prepareStatement("SELECT base_exp FROM monster_exp_curve WHERE level=?")) {
        findMonsterExpCurve.setInt(1, localNumber);

        try (ResultSet localRows = findMonsterExpCurve.executeQuery()) {
          if (!localRows.next()) {
            throw new IllegalStateException("Missing NPC XP level " + localNumber);
          }

          currentAmount = (double) localRows.getLong(1);
        }
      }

      String localValue = currentValue.value("Rank");
      if (localValue.isBlank()) {
        localValue = "NORMAL";
      }

      currentAmount *=
          multiplier(connection, "CLASS", currentValue.value("ClassType"))
              * multiplier(connection, "RANK", localValue);
    }

    if (!Double.isFinite(currentAmount) || currentAmount < 0.0) {
      throw new IllegalStateException("Invalid NPC XP value");
    }

    currentAmount = Math.floor(currentAmount);
    int number2 = currentNumber - playerLevel;

    double localAmount;
    try (PreparedStatement findMonsterExpLevelDiff =
        connection.prepareStatement(
            "SELECT slope,intercept FROM monster_exp_level_diff WHERE ? BETWEEN min_difference AND max_difference")) {
      findMonsterExpLevelDiff.setInt(1, number2);

      try (ResultSet rows2 = findMonsterExpLevelDiff.executeQuery()) {
        if (!rows2.next()) {
          throw new IllegalStateException("Missing XP level-difference rule");
        }

        localAmount = rows2.getDouble(1) * (double) number2 + rows2.getDouble(2);
        if (rows2.next()) {
          throw new IllegalStateException("Overlapping XP level-difference rules");
        }
      }
    }

    localAmount =
        Math.max(
            number(connection, "rate_min"), Math.min(number(connection, "rate_max"), localAmount));
    double amount2 =
        currentAmount
            * localAmount
            * (1.0 + inputAmount)
            * (enabled ? number(connection, "dead_player_rate") : 1.0);
    if (!Double.isFinite(amount2) || amount2 < 0.0) {
      throw new IllegalStateException("Invalid final monster XP");
    }

    if (amount2 > 0.0) {
      identifier =
          (long)
              Math.max(
                  number(connection, "grant_min"),
                  Math.min(number(connection, "grant_max"), Math.floor(amount2)));
    }

    return identifier;
  }

  private static boolean commitXpReplay(
      Connection connection,
      Statement statement,
      long deathId,
      String deathKey,
      String inputDeathKey,
      String localDeathKey,
      int deathIndex)
      throws SQLException {
    try (PreparedStatement findMonsterExpDeath =
        connection.prepareStatement(
            "SELECT 1 FROM monster_exp_death WHERE character_id=? AND run_id=? AND stage_id=? AND sector_id=? AND npc_serial=?")) {
      identity(findMonsterExpDeath, deathId, deathKey, inputDeathKey, localDeathKey, deathIndex);

      try (ResultSet rows = findMonsterExpDeath.executeQuery()) {
        if (rows.next()) {
          statement.execute("COMMIT");
          return true;
        }
      }
    }
    return false;
  }

  private static StageXpRules readStageXpRules(
      Connection connection, String inputDeathKey, CharacterProgressionDao.State state)
      throws SQLException {
    try (PreparedStatement findStageInfo =
        connection.prepareStatement(
            "SELECT Level,IsStageLevelByPlayer,EnableGiveExpWhenNpcDie FROM StageInfo WHERE Id=? AND StageType='STAGE' ORDER BY row_id LIMIT 1")) {
      findStageInfo.setString(1, inputDeathKey);

      try (ResultSet currentRows = findStageInfo.executeQuery()) {
        if (!currentRows.next()) {
          throw new IllegalArgumentException("Unknown XP stage");
        }

        int currentNumber =
            "true".equalsIgnoreCase(currentRows.getString(2))
                ? state.level()
                : currentRows.getInt(1);
        boolean currentEnabled =
            flag(currentRows.getString(3), setting(connection, "stage_default_give_exp"));
        return new StageXpRules(currentNumber, currentEnabled);
      }
    }
  }

  private record StageXpRules(int level, boolean enabled) {}

  private static void persistMonsterXpDeath(
      Connection connection,
      long deathId,
      String deathKey,
      String inputDeathKey,
      String localDeathKey,
      int deathIndex,
      String deathKey2,
      int localNumber,
      long identifier,
      String text)
      throws SQLException {
    try (PreparedStatement insertMonsterExpDeath =
        connection.prepareStatement(
            "INSERT INTO monster_exp_death(character_id,run_id,stage_id,sector_id,npc_serial,npc_id,npc_level,amount,reason) VALUES(?,?,?,?,?,?,?,?,?)")) {
      identity(insertMonsterExpDeath, deathId, deathKey, inputDeathKey, localDeathKey, deathIndex);
      insertMonsterExpDeath.setString(6, deathKey2);
      insertMonsterExpDeath.setInt(7, localNumber);
      insertMonsterExpDeath.setLong(8, identifier);
      insertMonsterExpDeath.setString(9, text);
      insertMonsterExpDeath.executeUpdate();
    }
  }

  private static XpEligibility evaluateXpEligibility(
      Connection connection,
      boolean currentEnabled,
      String deathKey2,
      QuestRulesDao.Value currentValue,
      int localNumber,
      int currentNumber,
      int playerLevel,
      double inputAmount,
      boolean enabled)
      throws SQLException {
    String text = "GRANTED";
    long identifier = 0L;
    if (!currentEnabled) {
      text = "STAGE_DISABLED";
    } else if (NpcClassifier.kindOf(deathKey2) != NpcClassifier.Kind.HOSTILE
        || currentValue.value("RaceId").equals("Destructibleobject")) {
      text = "NOT_HOSTILE";
    } else if (!flag(
        currentValue.value("GiveExpWhenDie"), setting(connection, "npc_default_give_exp"))) {
      text = "NPC_DISABLED";
    } else {
      identifier =
          calculateMonsterExperience(
              connection,
              currentValue,
              localNumber,
              currentNumber,
              playerLevel,
              inputAmount,
              enabled);
      if (identifier == 0L) {
        text = "ZERO_REWARD";
      }
    }

    return new XpEligibility(identifier, text);
  }

  private record XpEligibility(long amount, String reason) {}

  private AppliedXp applyMonsterXp(
      Connection connection,
      long deathId,
      String deathKey,
      String inputDeathKey,
      String localDeathKey,
      int deathIndex,
      String deathKey2,
      boolean enabled,
      int currentNumber,
      int playerLevel,
      long identifier)
      throws Exception {
    if (db.solo().enabled() && identifier > 0 && !enabled) {
      identifier =
          org.jfzr.balance.SoloProgressionPolicy.dueOnKill(
              connection, deathId, playerLevel, currentNumber, identifier, db.solo().world());
    }

    CharacterProgressionDao.Change change =
        identifier == 0L
            ? null
            : CharacterProgressionDao.grant(
                connection,
                deathId,
                "monster:"
                    + deathKey
                    + ":"
                    + inputDeathKey
                    + ":"
                    + localDeathKey
                    + ":"
                    + deathIndex,
                identifier,
                "MONSTER:" + deathKey2);
    if (change != null) {
      identifier = change.amount();
    }

    return new AppliedXp(identifier, change);
  }

  private record AppliedXp(long amount, CharacterProgressionDao.Change change) {}

  private MonsterExperienceDao.Reward grantXpInTransaction(
      Connection connection,
      Statement statement,
      long deathId,
      String deathKey,
      String inputDeathKey,
      String localDeathKey,
      int deathIndex,
      String deathKey2,
      double inputAmount,
      boolean enabled)
      throws Exception {
    try {
      if (commitXpReplay(
          connection, statement, deathId, deathKey, inputDeathKey, localDeathKey, deathIndex)) {
        return new MonsterExperienceDao.Reward(false, 0L, "REPLAY", null);
      }

      EvaluatedMonsterXp evaluated =
          evaluateMonsterDeathXp(
              connection, deathId, inputDeathKey, deathKey2, inputAmount, enabled);
      XpEligibility eligibility = evaluated.eligibility();
      int localNumber = evaluated.npcLevel();
      int currentNumber = evaluated.stageLevel();
      String text = eligibility.reason();
      long identifier = eligibility.amount();
      AppliedXp applied =
          applyMonsterXp(
              connection,
              deathId,
              deathKey,
              inputDeathKey,
              localDeathKey,
              deathIndex,
              deathKey2,
              enabled,
              currentNumber,
              evaluated.playerLevel(),
              identifier);
      identifier = applied.amount();
      CharacterProgressionDao.Change change = applied.change();
      persistMonsterXpDeath(
          connection,
          deathId,
          deathKey,
          inputDeathKey,
          localDeathKey,
          deathIndex,
          deathKey2,
          localNumber,
          identifier,
          text);

      statement.execute("COMMIT");
      return new MonsterExperienceDao.Reward(true, identifier, text, change);
    } catch (Exception failure) {
      statement.execute("ROLLBACK");
      throw failure;
    }
  }

  private static EvaluatedMonsterXp evaluateMonsterDeathXp(
      Connection connection,
      long deathId,
      String inputDeathKey,
      String deathKey2,
      double inputAmount,
      boolean enabled)
      throws Exception {
    CharacterProgressionDao.State state = CharacterProgressionDao.state(connection, deathId);

    int currentNumber;
    boolean currentEnabled;
    StageXpRules rules = readStageXpRules(connection, inputDeathKey, state);
    currentNumber = rules.level();
    currentEnabled = rules.enabled();

    QuestRulesDao.Value currentValue = MonsterLootDao.npcDefinition(connection, deathKey2);
    if (currentValue.empty()) {
      throw new IllegalArgumentException("Missing XP NPC definition: " + deathKey2);
    }

    int localNumber = (int) currentValue.number("Level", 0L);
    if (localNumber <= 0) {
      localNumber = Math.max(1, currentNumber + (int) currentValue.number("DeltaLevel", 0L));
    }

    XpEligibility eligibility =
        evaluateXpEligibility(
            connection,
            currentEnabled,
            deathKey2,
            currentValue,
            localNumber,
            currentNumber,
            state.level(),
            inputAmount,
            enabled);
    return new EvaluatedMonsterXp(eligibility, localNumber, currentNumber, state.level());
  }

  private record EvaluatedMonsterXp(
      XpEligibility eligibility, int npcLevel, int stageLevel, int playerLevel) {}
}
