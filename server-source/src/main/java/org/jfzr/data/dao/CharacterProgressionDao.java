/*
 * 【模块职责】按配置计算并提交经验、等级和技能点变更。
 * 【上游入口与下游输出】QuestSync 等传经验事件，联合 game_character、character_progression 和事件表。
 * 【线程模型与不变量】自管入口 BEGIN IMMEDIATE；带 Connection 重载沿用外层事务和幂等键。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用同键相同或不同经验、缺曲线和 32 位界限验证，不写真实存档。
 */
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.launcher.ExperiencePolicy;
import org.jfzr.protocol.SdbSectorReader;

public final class CharacterProgressionDao {
  private final Database db;

  public CharacterProgressionDao(Database inputDb) {
    this.db = inputDb;
  }

  public CharacterProgressionDao.State state(long stateId) {
    try {
      CharacterProgressionDao.State currentState;
      try (Connection connection = this.db.open()) {
        currentState = state(connection, stateId);
      }

      return currentState;
    } catch (Exception failure) {
      throw new IllegalStateException("Read character progression failed", failure);
    }
  }

  public static CharacterProgressionDao.State state(Connection connection, long stateId)
      throws Exception {
    CharacterProgressionDao.State currentState;
    try (PreparedStatement findGameCharacter =
        connection.prepareStatement(
            "SELECT level,exp,skill_points FROM game_character ch LEFT JOIN character_progression p ON p.character_id=ch.id WHERE ch.id=?")) {
      findGameCharacter.setLong(1, stateId);

      try (ResultSet rows = findGameCharacter.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown character " + stateId);
        }

        int number = rows.getInt(1);
        long identifier = rows.getLong(2);
        int currentNumber = rows.getInt(3);
        if (rows.wasNull()) {
          currentNumber = initialSp(connection, stateId, number);
        }

        currentState = new CharacterProgressionDao.State(number, identifier, currentNumber);
      }
    }

    return currentState;
  }

  public static int initialSp(Connection connection, long initialSpId, int index) throws Exception {
    int number = 0;

    for (int currentIndex = 2; currentIndex <= index; currentIndex++) {
      number = Math.addExact(number, pointsAt(connection, initialSpId, currentIndex));
    }

    return number;
  }

  private static int pointsAt(Connection connection, long pointsAtId, int pointsAtIndex)
      throws Exception {
    try (PreparedStatement findSkillPointPerLevelInfo =
        connection.prepareStatement(
            "SELECT p.LevelRange,p.GainSkillPoint FROM SkillPointPerLevelInfo p JOIN SkillPointInfo owner ON p._parent_table='SkillPointInfo' AND p._parent_row_id=CAST(owner.row_id AS TEXT) JOIN ClassInfo ci ON ci.Id=owner.Id JOIN game_character ch ON CAST(ci.ClassType AS INTEGER)=ch.class_id WHERE ch.id=? ORDER BY p.row_id")) {
      findSkillPointPerLevelInfo.setLong(1, pointsAtId);

      try (ResultSet rows = findSkillPointPerLevelInfo.executeQuery()) {
        while (rows.next()) {
          double[] amounts = SdbSectorReader.parseVec(rows.getString(1));
          if (amounts != null
              && amounts.length == 2
              && (double) pointsAtIndex >= amounts[0]
              && (double) pointsAtIndex <= amounts[1]) {
            return rows.getInt(2);
          }
        }
      }
    }

    throw new IllegalStateException(
        "No configured SP growth for character " + pointsAtId + " level " + pointsAtIndex);
  }

  public CharacterProgressionDao.Change grant(
      long grantId, String grantKey, long inputGrantId, String inputGrantKey) {
    try {
      CharacterProgressionDao.Change change;
      try (Connection connection = this.db.open();
          Statement statement = connection.createStatement(); ) {
        statement.execute("PRAGMA busy_timeout=5000");
        statement.execute("BEGIN IMMEDIATE");

        try {
          CharacterProgressionDao.Change currentChange =
              grant(connection, grantId, grantKey, inputGrantId, inputGrantKey);
          statement.execute("COMMIT");
          change = currentChange;
        } catch (Exception failure) {
          statement.execute("ROLLBACK");
          throw failure;
        }
      }

      return change;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Grant experience failed", currentFailure);
    }
  }

  public static CharacterProgressionDao.Change grant(
      Connection connection, long grantId, String grantKey, long inputGrantId, String inputGrantKey)
      throws Exception {
    if (!(grantKey != null
        && !grantKey.isBlank()
        && inputGrantKey != null
        && !inputGrantKey.isBlank()
        && inputGrantId >= 0L)) {
      throw new IllegalArgumentException("Invalid experience event");
    }

    CharacterProgressionDao.State currentState = state(connection, grantId);

    try (PreparedStatement findCharacterExpEvent =
        connection.prepareStatement(
            "SELECT COALESCE(base_amount,amount),source FROM character_exp_event WHERE character_id=? AND event_key=?")) {
      findCharacterExpEvent.setLong(1, grantId);
      findCharacterExpEvent.setString(2, grantKey);

      try (ResultSet rows = findCharacterExpEvent.executeQuery()) {
        if (rows.next()) {
          if (rows.getLong(1) != inputGrantId || !inputGrantKey.equals(rows.getString(2))) {
            throw new IllegalArgumentException(
                "Experience event identity reused with different data");
          }

          return new CharacterProgressionDao.Change(false, currentState, currentState, 0L);
        }
      }
    }

    long identifier = inputGrantId;
    int number = ExperiencePolicy.get(connection);
    inputGrantId = Math.multiplyExact(inputGrantId, number);
    if (inputGrantId > 4294967295L) {
      throw new IllegalArgumentException(
          "Experience award exceeds the native notification uint32 range");
    }

    int currentNumber = readMaximumLevel(connection);

    if (currentState.level() >= 1
        && currentState.level() <= currentNumber
        && currentState.exp() >= 0L) {
      int currentLevel = currentState.level();
      int currentSkillPoints = currentState.skillPoints();

      long currentIdentifier;
      for (currentIdentifier = Math.addExact(currentState.exp(), inputGrantId);
          currentLevel < currentNumber && currentIdentifier >= required(connection, currentLevel);
          currentSkillPoints =
              Math.addExact(currentSkillPoints, pointsAt(connection, grantId, ++currentLevel))) {
        currentIdentifier -= required(connection, currentLevel);
      }

      currentIdentifier = Math.min(currentIdentifier, required(connection, currentLevel));
      if (currentIdentifier > 2147483647L) {
        throw new IllegalStateException("GameXp exceeds the native signed 32-bit field");
      } else {
        CharacterProgressionDao.State localState =
            new CharacterProgressionDao.State(currentLevel, currentIdentifier, currentSkillPoints);

        persistExperienceGrant(
            connection,
            grantId,
            grantKey,
            inputGrantId,
            inputGrantKey,
            currentState,
            currentLevel,
            currentIdentifier,
            currentSkillPoints,
            identifier,
            number);
        return new CharacterProgressionDao.Change(true, currentState, localState, inputGrantId);
      }
    } else {
      throw new IllegalStateException("Invalid stored character level/experience");
    }
  }

  private static int readMaximumLevel(Connection connection) throws Exception {
    int currentNumber;
    try (Statement statement = connection.createStatement();
        ResultSet currentRows =
            statement.executeQuery(
                "SELECT value FROM gameplay_setting WHERE key='progression.max_level'"); ) {
      if (!currentRows.next()) {
        throw new IllegalStateException("No maximum level");
      }

      currentNumber = Integer.parseInt(currentRows.getString(1));
    }
    return currentNumber;
  }

  public static long required(Connection connection, int requiredIndex) throws Exception {
    long identifier;
    try (PreparedStatement findCharacterExpCurve =
        connection.prepareStatement("SELECT required_exp FROM character_exp_curve WHERE level=?")) {
      findCharacterExpCurve.setInt(1, requiredIndex);

      try (ResultSet rows = findCharacterExpCurve.executeQuery()) {
        if (!rows.next() || rows.getLong(1) <= 0L) {
          throw new IllegalStateException("Missing experience curve for level " + requiredIndex);
        }

        identifier = rows.getLong(1);
      }
    }

    return identifier;
  }

  public static record Change(
      boolean applied,
      CharacterProgressionDao.State before,
      CharacterProgressionDao.State after,
      long amount) {}

  public static record State(int level, long exp, int skillPoints) {}

  private static void persistExperienceGrant(
      Connection connection,
      long grantId,
      String grantKey,
      long inputGrantId,
      String inputGrantKey,
      CharacterProgressionDao.State currentState,
      int currentLevel,
      long currentIdentifier,
      int currentSkillPoints,
      long identifier,
      int number)
      throws Exception {
    try (PreparedStatement updateGameCharacter =
        connection.prepareStatement(
            "UPDATE game_character SET level=?,exp=?,updated_at=CURRENT_TIMESTAMP WHERE id=?")) {
      updateGameCharacter.setInt(1, currentLevel);
      updateGameCharacter.setLong(2, currentIdentifier);
      updateGameCharacter.setLong(3, grantId);
      if (updateGameCharacter.executeUpdate() != 1) {
        throw new SQLException("Character disappeared");
      }
    }

    SkillGrowthDao.synchronize(connection, grantId);

    try (PreparedStatement insertCharacterProgression =
        connection.prepareStatement(
            "INSERT INTO character_progression(character_id,skill_points) VALUES(?,?) ON CONFLICT(character_id) DO UPDATE SET skill_points=excluded.skill_points,updated_at=CURRENT_TIMESTAMP")) {
      insertCharacterProgression.setLong(1, grantId);
      insertCharacterProgression.setInt(2, currentSkillPoints);
      insertCharacterProgression.executeUpdate();
    }

    try (PreparedStatement insertCharacterExpEvent =
        connection.prepareStatement(
            "INSERT INTO character_exp_event(character_id,event_key,amount,source,old_level,new_level,old_exp,new_exp,old_sp,new_sp,base_amount,multiplier) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)")) {
      insertCharacterExpEvent.setLong(1, grantId);
      insertCharacterExpEvent.setString(2, grantKey);
      insertCharacterExpEvent.setLong(3, inputGrantId);
      insertCharacterExpEvent.setString(4, inputGrantKey);
      insertCharacterExpEvent.setInt(5, currentState.level());
      insertCharacterExpEvent.setInt(6, currentLevel);
      insertCharacterExpEvent.setLong(7, currentState.exp());
      insertCharacterExpEvent.setLong(8, currentIdentifier);
      insertCharacterExpEvent.setInt(9, currentState.skillPoints());
      insertCharacterExpEvent.setInt(10, currentSkillPoints);
      insertCharacterExpEvent.setLong(11, identifier);
      insertCharacterExpEvent.setInt(12, number);
      insertCharacterExpEvent.executeUpdate();
    }
  }
}
