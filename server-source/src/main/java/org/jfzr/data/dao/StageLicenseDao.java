/* 【模块职责】管理副本执照、难度和入场返回地点。
 * 【上游入口与下游输出】DungeonEntry 检查 allowed，StageLicenseSync 刷新名单，VillageReturnSync 读取落点。
 * 【线程模型与不变量】refresh 先只读比对、仅缺执照时以 5 秒忙等写事务补授；碰撞的关卡哈希不默选。
 * 【安全修改指南（供人类与轻量 AI 阅读）】测无执照、含糊哈希及空返回点，不启动真实账号关卡。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.ItemHash;

public final class StageLicenseDao {
  private final Database database;
  private final StageEntryHistory entries;

  public StageLicenseDao(Database inputDatabase) {
    this.database = inputDatabase;
    this.entries = new StageEntryHistory(inputDatabase);
  }

  public List<License> refresh(long characterId) {
    try (var connection = database.open()) {
      enableFiveSecondBusyTimeout(connection);
      LicenseCharacter character = readLicenseCharacter(connection, characterId);
      if (character == null) {
        return List.of();
      }
      var candidates = StageLicenseGrants.forCharacter(
          connection, characterId, character.classCode(), character.level());
      var known = StageLicenseGrants.existing(connection, characterId);
      if (!hasMissingCandidates(candidates, known)) {
        return list(connection, characterId);
      }
      return grantMissingLicenses(connection, characterId, candidates);
    } catch (Exception failure) {
      throw new IllegalStateException("Refresh stage licenses failed", failure);
    }
  }

  private static void enableFiveSecondBusyTimeout(Connection connection) throws SQLException {
    try (Statement settings = connection.createStatement()) {
      settings.execute("PRAGMA busy_timeout=5000");
    }
  }

  private static boolean hasMissingCandidates(
      List<StageLicenseGrants.Grant> candidates, Set<StageLicenseGrants.Key> known) {
    for (var candidate : candidates) {
      if (!known.contains(candidate.key())) {
        return true;
      }
    }
    return false;
  }

  private static List<License> grantMissingLicenses(
      Connection connection, long characterId, List<StageLicenseGrants.Grant> candidates)
      throws Exception {
    try (var tx = WriteTxn.withFiveSecondWait(connection)) {
      var currentKnown = StageLicenseGrants.existing(connection, characterId);
      for (var candidate : candidates) {
        if (currentKnown.add(candidate.key())) {
          grant(connection, characterId, candidate.stage(), candidate.difficulty(), candidate.source());
        }
      }
      var licenses = list(connection, characterId);
      tx.commit();
      return licenses;
    }
  }

  static void grant(Connection connection, long owner, String stage, String difficulty,
      String source) throws SQLException {
    if (!configured(connection, stage, difficulty)) {
      return;
    }

    String sql = """
        INSERT OR IGNORE INTO character_stage_license(character_id,stage_id,difficulty,oid,license_type,source)
        SELECT ?,?,?,COALESCE(MAX(oid),0)+1,0,? FROM character_stage_license
        """;
    try (var insert = connection.prepareStatement(sql)) {
      insert.setLong(1, owner);
      insert.setString(2, stage);
      insert.setString(3, difficulty);
      insert.setString(4, source);
      int changed = insert.executeUpdate();
      if (changed != 0 && changed != 1) {
        throw new SQLException("Unexpected stage license write count");
      }
    }
    if (!stored(connection, owner, stage, difficulty)) {
      throw new SQLException("Stage license was not persisted: " + stage + "/" + difficulty);
    }
  }

  private static boolean configured(Connection connection, String stage, String difficulty)
      throws SQLException {
    String sql = "SELECT 1 FROM StageInfo WHERE Id=? AND EXISTS(SELECT 1 FROM stage_difficulty_enum"
        + " WHERE name=?) LIMIT 1";
    try (var query = connection.prepareStatement(sql)) {
      query.setString(1, stage);
      query.setString(2, difficulty);
      try (var row = query.executeQuery()) {
        return row.next();
      }
    }
  }

  private static boolean stored(Connection connection, long owner, String stage, String difficulty)
      throws SQLException {
    String sql = "SELECT 1 FROM character_stage_license WHERE character_id=? AND stage_id=? AND difficulty=?";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, owner);
      query.setString(2, stage);
      query.setString(3, difficulty);
      try (var row = query.executeQuery()) {
        return row.next();
      }
    }
  }

  private static List<StageLicenseDao.License> list(Connection connection, long listId)
      throws Exception {
    var sortedLookup = new TreeMap<String, License>();

    try (PreparedStatement findCharacterStageLicense =
        connection.prepareStatement(
            "SELECT l.stage_id,l.difficulty,e.wire_value,l.oid,l.license_type FROM"
                + " character_stage_license l JOIN stage_difficulty_enum e ON e.name=l.difficulty"
                + " WHERE l.character_id=? ORDER BY e.wire_value,l.oid")) {
      findCharacterStageLicense.setLong(1, listId);

      try (ResultSet rows = findCharacterStageLicense.executeQuery()) {
        while (rows.next()) {
          sortedLookup.put(
              rows.getString(1),
              new StageLicenseDao.License(
                  rows.getString(1),
                  rows.getString(2),
                  rows.getInt(3),
                  rows.getLong(4),
                  rows.getInt(5)));
        }
      }
    }

    return List.copyOf(sortedLookup.values());
  }

  public StageLicenseDao.Stage stageByHash(int stageByHashIndex) {
    try (Connection connection = this.database.open();
        Statement statement = connection.createStatement();
        ResultSet rows =
            statement.executeQuery(
                "SELECT"
                    + " Id,row_id,StageType,MinimumLevelToGetLicense,EnterLevelRange,OpenAllDifficultiesByLevelUp"
                    + " FROM StageInfo ORDER BY row_id"); ) {
      Stage found = null;
      while (rows.next()) {
        String id = rows.getString(1);
        if (id == null || ItemHash.of(id) != stageByHashIndex) {
          continue;
        }
        if (found == null) {
          found = new Stage(id, rows.getInt(2), rows.getString(3), rows.getString(4), rows.getString(5),
              Boolean.parseBoolean(rows.getString(6)));
        } else if (!found.id().equals(id)) {
          throw new IllegalStateException("Ambiguous stage hash");
        }
      }
      return found;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Resolve stage hash failed", sqlFailure);
    }
  }

  public String difficulty(int difficultyIndex) {
    String text;
    try (Connection connection = this.database.open();
        PreparedStatement findStageDifficultyEnum =
            connection.prepareStatement(
                "SELECT name FROM stage_difficulty_enum WHERE wire_value=?"); ) {
      findStageDifficultyEnum.setInt(1, difficultyIndex);

      try (ResultSet rows = findStageDifficultyEnum.executeQuery()) {
        text = rows.next() ? rows.getString(1) : null;
      }
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read difficulty enum failed", sqlFailure);
    }
    return text;
  }

  public boolean recordClear(long character, String run, String stage, String difficulty) {
    try (Connection connection = database.open(); var tx = WriteTxn.withFiveSecondWait(connection)) {
      StageLicenseClear.Result outcome = StageLicenseClear.record(connection, character, run, stage, difficulty);
      if (outcome == StageLicenseClear.Result.UNCONFIGURED) {
        throw new IllegalArgumentException("Unconfigured cleared difficulty");
      }
      tx.commit();
      return outcome == StageLicenseClear.Result.RECORDED;
    } catch (Exception failure) {
      throw new IllegalStateException("Record stage clear failed", failure);
    }
  }

  public boolean hasStageClear(long characterId, String stageId) {
    if (characterId <= 0L || stageId == null || stageId.isBlank()) {
      return false;
    }
    try (Connection connection = database.open();
        PreparedStatement query =
            connection.prepareStatement(
                "SELECT 1 FROM character_stage_clear WHERE character_id=? AND stage_id=? LIMIT 1")) {
      query.setLong(1, characterId);
      query.setString(2, stageId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read stage clear failed", failure);
    }
  }

  public boolean allowed(long allowedId, String allowedKey, String inputAllowedKey) {
    List<StageLicenseDao.License> licenseList = this.refresh(allowedId);

    boolean enabled;
    try (Connection connection = this.database.open();
        PreparedStatement findStageDifficultyRule =
            connection.prepareStatement(
                "SELECT e.wire_value FROM stage_difficulty_rule r JOIN stage_difficulty_enum e ON"
                    + " e.name=r.difficulty WHERE r.stage_id=? AND r.difficulty=?"); ) {
      findStageDifficultyRule.setString(1, allowedKey);
      findStageDifficultyRule.setString(2, inputAllowedKey);

      try (ResultSet rows = findStageDifficultyRule.executeQuery()) {
        if (!rows.next()) {
          return false;
        }

        int number = rows.getInt(1);
        enabled =
            licenseList.stream()
                .anyMatch(
                    inputLicense ->
                        inputLicense.stageId().equals(allowedKey)
                            && inputLicense.wire() >= number);
      }
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Validate stage license failed", sqlFailure);
    }
    return enabled;
  }

  public void recordEntry(long character, String stage, String difficulty, String village) {
    entries.recordEntry(character, stage, difficulty, village);
  }

  public void recordEntry(long character, String stage, String difficulty, String village, ReturnPoint point) {
    entries.recordEntry(character, stage, difficulty, village, point);
  }

  public void recordEntry(Connection connection, long character, String stage, String difficulty,
      String village, ReturnPoint point) throws SQLException {
    entries.recordEntry(connection, character, stage, difficulty, village, point);
  }

  public ReturnPoint latestOriginPoint(long character, String village) {
    return entries.latestOriginPoint(character, village);
  }

  public String latestOriginVillage(long character) {
    return entries.latestOriginVillage(character);
  }

  public static record License(String stageId, String difficulty, int wire, long oid, int type) {}

  public static record ReturnPoint(
      long characterId, String village, String sector, float x, float y, float z) {
    public ReturnPoint {
      if (characterId <= 0 || village == null || village.isBlank() || sector == null || sector.isBlank()
          || !Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) {
        throw new IllegalArgumentException("Invalid village return point");
      }
    }

    public float[] position() {
      return new float[] {this.x, this.y, this.z};
    }
  }

  public static record Stage(
      String id, int row, String type, String minimumLevel, String enterLevels, boolean openAll) {}

  private static LicenseCharacter readLicenseCharacter(
      Connection connection, long characterId) throws SQLException {
    try (PreparedStatement findGameCharacter =
        connection.prepareStatement(
            "SELECT ch.level,ci.Id FROM game_character ch JOIN ClassInfo ci ON"
                + " CAST(ci.ClassType AS INTEGER)=ch.class_id WHERE ch.id=? ORDER BY"
                + " ci.row_id LIMIT 1")) {
      findGameCharacter.setLong(1, characterId);

      try (ResultSet rows = findGameCharacter.executeQuery()) {
        return rows.next() ? new LicenseCharacter(rows.getInt(1), rows.getString(2)) : null;
      }
    }
  }

  private record LicenseCharacter(int level, String classCode) {}

}
