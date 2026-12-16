/*
 * 【模块职责】管理副本执照、难度和入场返回地点。
 * 【上游入口与下游输出】DungeonEntry 检查 allowed，StageLicenseSync 刷新名单，VillageReturnSync 读取落点。
 * 【线程模型与不变量】refresh 在同一事务应用默认执照与查询；碰撞的关卡哈希不默选。
 * 【安全修改指南（供人类与轻量 AI 阅读）】测无执照、含糊哈希及空返回点，不启动真实账号关卡。
 */
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.TreeMap;
import org.jfzr.data.Database;
import org.jfzr.protocol.ItemHash;

public final class StageLicenseDao {
  private final Database database;

  public StageLicenseDao(Database inputDatabase) {
    this.database = inputDatabase;
  }

  public List<StageLicenseDao.License> refresh(long refreshId) {
    try (Connection connection = this.database.open();
        var tx = new org.jfzr.feature.WriteTxn(connection)) {
      List entries;

      try {
        int number;
        String text;
        LicenseCharacter character = readLicenseCharacter(connection, tx, refreshId);
        if (character == null) {
          return List.of();
        }
        number = character.level();
        text = character.classCode();

        ArrayList currentEntries = readAutomaticStageLicenses(connection, text, number);

        appendQuestStageLicenses(connection, refreshId, currentEntries);

        HashSet currentMembers = new HashSet();

        readAlreadyGrantedLicenses(connection, refreshId, currentMembers);

        for (String[] parts :
            (java.lang.Iterable<String[]>) (java.lang.Iterable<?>) (currentEntries)) {
          if (currentMembers.add(parts[0] + "\u0000" + parts[1])) {
            grant(connection, refreshId, parts[0], parts[1], parts[2]);
          }
        }

        List localEntries = list(connection, refreshId);
        tx.commit();
        entries = localEntries;
      } catch (Exception failure) {
        tx.rollback();
        throw failure;
      }

      return entries;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Refresh stage licenses failed", currentFailure);
    }
  }

  private ArrayList readAutomaticStageLicenses(Connection connection, String text, int number)
      throws Exception {
    ArrayList currentEntries = new ArrayList();

    try (PreparedStatement findStageDefaultLicense =
        connection.prepareStatement(
            "SELECT stage_id,difficulty,source FROM stage_default_license WHERE class_code=''"
                + " OR class_code=?")) {
      findStageDefaultLicense.setString(1, text);

      try (ResultSet currentRows = findStageDefaultLicense.executeQuery()) {
        while (currentRows.next()) {
          currentEntries.add(
              new String[] {
                currentRows.getString(1),
                currentRows.getString(2),
                "DEFAULT:" + currentRows.getString(3)
              });
        }
      }
    }

    boolean enabled;
    try (Statement statement = connection.createStatement();
        ResultSet localRows =
            statement.executeQuery(
                "SELECT value FROM gameplay_setting WHERE"
                    + " key='stage_license.level_unlock'"); ) {
      enabled = localRows.next() && Boolean.parseBoolean(localRows.getString(1));
    }

    if (enabled) {
      try (Statement currentStatement = connection.createStatement();
          ResultSet rows2 =
              currentStatement.executeQuery(
                  "SELECT"
                      + (" s.Id,s.MinimumLevelToGetLicense,s.OpenAllDifficultiesByLevelUp,r.diffi"
                          + "culty,e.wire_value")
                      + " FROM StageInfo s JOIN stage_difficulty_rule r ON r.stage_id=s.Id"
                      + " JOIN stage_difficulty_enum e ON e.name=r.difficulty WHERE"
                      + " s.row_id=(SELECT MIN(s2.row_id) FROM StageInfo s2 WHERE s2.Id=s.Id)"
                      + " AND s.StageType='STAGE' AND s.MinimumLevelToGetLicense IS NOT NULL"
                      + " ORDER BY s.row_id,e.wire_value"); ) {
        HashSet members = new HashSet();

        while (rows2.next()) {
          // The MIN(row_id) choice still includes rows with a NULL level. Never promote a later duplicate.
          int currentPositive = positive(rows2.getString(2));
          if (currentPositive < 0 || number < currentPositive) {
            continue;
          }
          String currentText = rows2.getString(1);
          boolean allDifficulties = Boolean.parseBoolean(rows2.getString(3));
          if (allDifficulties || members.add(currentText)) {
            currentEntries.add(
                new String[] {currentText, rows2.getString(4), "LEVEL:" + currentPositive});
          }
        }
      }
    }

    try (PreparedStatement findStageInfo =
            connection.prepareStatement(
                "SELECT Id,MinimumLevelToGetLicense FROM StageInfo WHERE StageType='VILLAGE'"
                    + " AND MinimumLevelToGetLicense IS NOT NULL ORDER BY row_id");
        ResultSet rows3 = findStageInfo.executeQuery(); ) {
      while (rows3.next()) {
        int localPositive = positive(rows3.getString(2));
        if (localPositive >= 0 && number >= localPositive) {
          currentEntries.add(
              new String[] {rows3.getString(1), "NORMAL", "VILLAGE_LEVEL:" + localPositive});
        }
      }
    }
    return currentEntries;
  }

  private static void grant(
      Connection connection,
      long grantId,
      String grantKey,
      String inputGrantKey,
      String localGrantKey)
      throws Exception {
    try (PreparedStatement findStageInfo =
        connection.prepareStatement(
            "SELECT 1 FROM StageInfo WHERE Id=? AND EXISTS(SELECT 1 FROM stage_difficulty_enum"
                + " WHERE name=?) LIMIT 1")) {
      findStageInfo.setString(1, grantKey);
      findStageInfo.setString(2, inputGrantKey);

      try (ResultSet rows = findStageInfo.executeQuery()) {
        if (!rows.next()) {
          return;
        }
      }
    }

    try (PreparedStatement insertCharacterStageLicense =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO"
                + " character_stage_license(character_id,stage_id,difficulty,oid,license_type,source)"
                + " SELECT ?,?,?,COALESCE(MAX(oid),0)+1,0,? FROM character_stage_license")) {
      insertCharacterStageLicense.setLong(1, grantId);
      insertCharacterStageLicense.setString(2, grantKey);
      insertCharacterStageLicense.setString(3, inputGrantKey);
      insertCharacterStageLicense.setString(4, localGrantKey);
      insertCharacterStageLicense.executeUpdate();
    }
  }

  private static List<StageLicenseDao.License> list(Connection connection, long listId)
      throws Exception {
    TreeMap sortedLookup = new TreeMap();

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
      StageLicenseDao.Stage currentStage;

      StageLicenseDao.Stage localStage = null;

      while (rows.next()) {
        String text = rows.getString(1);
        if (text != null && ItemHash.of(text) == stageByHashIndex) {
          if (localStage != null && !localStage.id().equals(text)) {
            throw new IllegalStateException("Ambiguous stage hash");
          }

          if (localStage == null) {
            localStage =
                new StageLicenseDao.Stage(
                    text,
                    rows.getInt(2),
                    rows.getString(3),
                    rows.getString(4),
                    rows.getString(5),
                    Boolean.parseBoolean(rows.getString(6)));
          }
        }
      }

      currentStage = localStage;

      return currentStage;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Resolve stage hash failed", sqlFailure);
    }
  }

  public String difficulty(int difficultyIndex) {
    try {
      String text;
      try (Connection connection = this.database.open();
          PreparedStatement findStageDifficultyEnum =
              connection.prepareStatement(
                  "SELECT name FROM stage_difficulty_enum WHERE wire_value=?"); ) {
        findStageDifficultyEnum.setInt(1, difficultyIndex);

        try (ResultSet rows = findStageDifficultyEnum.executeQuery()) {
          text = rows.next() ? rows.getString(1) : null;
        }
      }

      return text;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read difficulty enum failed", sqlFailure);
    }
  }

  public boolean recordClear(
      long recordClearId,
      String recordClearKey,
      String inputRecordClearKey,
      String localRecordClearKey) {
    if (!(recordClearKey != null && !recordClearKey.isBlank())) {
      throw new IllegalArgumentException("Clear requires a run identity");
    }

    try (Connection connection = this.database.open();
        Statement statement = connection.createStatement(); ) {
      boolean enabled;

      statement.execute("BEGIN IMMEDIATE");

      try {
        int number;
        number = readClearedDifficulty(connection, inputRecordClearKey, localRecordClearKey);

        if (!canRecordClear(connection, statement, recordClearId, inputRecordClearKey, number)) {
          return false;
        }

        String text = null;

        text = readNextClearDifficulty(connection, inputRecordClearKey, number);

        int currentNumber;
        try (PreparedStatement insertCharacterStageClear =
            connection.prepareStatement(
                "INSERT OR IGNORE INTO"
                    + " character_stage_clear(character_id,run_id,stage_id,difficulty,next_difficulty)"
                    + " VALUES(?,?,?,?,?)")) {
          insertCharacterStageClear.setLong(1, recordClearId);
          insertCharacterStageClear.setString(2, recordClearKey);
          insertCharacterStageClear.setString(3, inputRecordClearKey);
          insertCharacterStageClear.setString(4, localRecordClearKey);
          insertCharacterStageClear.setString(5, text);
          currentNumber = insertCharacterStageClear.executeUpdate();
        }

        if (currentNumber > 0 && text != null) {
          grant(
              connection,
              recordClearId,
              inputRecordClearKey,
              text,
              "CLEAR:" + recordClearKey + ":" + localRecordClearKey);
        }

        statement.execute("COMMIT");
        enabled = currentNumber > 0;
      } catch (Exception failure) {
        statement.execute("ROLLBACK");
        throw failure;
      }

      return enabled;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Record stage clear failed", currentFailure);
    }
  }

  public boolean allowed(long allowedId, String allowedKey, String inputAllowedKey) {
    List<StageLicenseDao.License> licenseList = this.refresh(allowedId);

    try {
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
      }

      return enabled;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Validate stage license failed", sqlFailure);
    }
  }

  public void recordEntry(
      long recordEntryId,
      String recordEntryKey,
      String inputRecordEntryKey,
      String localRecordEntryKey) {
    this.recordEntry(recordEntryId, recordEntryKey, inputRecordEntryKey, localRecordEntryKey, null);
  }

  public void recordEntry(
      long recordEntryId,
      String recordEntryKey,
      String inputRecordEntryKey,
      String localRecordEntryKey,
      StageLicenseDao.ReturnPoint returnPoint) {
    if (returnPoint == null
        || returnPoint.characterId() == recordEntryId
            && returnPoint.village().equals(localRecordEntryKey)) {
      try (Connection connection = this.database.open();
          PreparedStatement insertCharacterDungeonEntry =
              connection.prepareStatement(
                  "INSERT INTO"
                      + (" character_dungeon_entry(character_id,stage_id,difficulty,origin_villag"
                          + "e,origin_sector,origin_x,origin_y,origin_z)")
                      + " VALUES(?,?,?,?,?,?,?,?)"); ) {
        insertCharacterDungeonEntry.setLong(1, recordEntryId);
        insertCharacterDungeonEntry.setString(2, recordEntryKey);
        insertCharacterDungeonEntry.setString(3, inputRecordEntryKey);
        insertCharacterDungeonEntry.setString(4, localRecordEntryKey);
        insertCharacterDungeonEntry.setString(5, returnPoint == null ? null : returnPoint.sector());
        if (returnPoint == null) {
          for (int index = 6; index <= 8; index++) {
            insertCharacterDungeonEntry.setNull(index, 7);
          }
        } else {
          insertCharacterDungeonEntry.setFloat(6, returnPoint.x());
          insertCharacterDungeonEntry.setFloat(7, returnPoint.y());
          insertCharacterDungeonEntry.setFloat(8, returnPoint.z());
        }

        insertCharacterDungeonEntry.executeUpdate();
      } catch (SQLException sqlFailure) {
        throw new IllegalStateException("Record dungeon entry failed", sqlFailure);
      }
    } else {
      throw new IllegalArgumentException("Departure point belongs to another character or village");
    }
  }

  public StageLicenseDao.ReturnPoint latestOriginPoint(
      long latestOriginPointId, String latestOriginPointKey) {
    try {
      Object currentValue;
      try (Connection connection = this.database.open();
          PreparedStatement findCharacterDungeonEntry =
              connection.prepareStatement(
                  "SELECT origin_village,origin_sector,origin_x,origin_y,origin_z FROM"
                      + " character_dungeon_entry WHERE character_id=? AND origin_village IS NOT"
                      + " NULL AND origin_village<>'' ORDER BY id DESC LIMIT 1"); ) {
        findCharacterDungeonEntry.setLong(1, latestOriginPointId);

        try (ResultSet rows = findCharacterDungeonEntry.executeQuery()) {
          if (rows.next()
              && Objects.equals(latestOriginPointKey, rows.getString(1))
              && rows.getString(2) != null) {
            return mapLatestOriginPoint(
                connection, latestOriginPointId, latestOriginPointKey, rows);
          }

          currentValue = null;
        }
      }

      return (StageLicenseDao.ReturnPoint) currentValue;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read dungeon departure coordinates failed", sqlFailure);
    }
  }

  public String latestOriginVillage(long latestOriginVillageId) {
    try {
      String text;
      try (Connection connection = this.database.open();
          PreparedStatement findCharacterDungeonEntry =
              connection.prepareStatement(
                  "SELECT origin_village FROM character_dungeon_entry WHERE character_id=? AND"
                      + " origin_village IS NOT NULL AND origin_village<>'' ORDER BY id DESC LIMIT"
                      + " 1"); ) {
        findCharacterDungeonEntry.setLong(1, latestOriginVillageId);

        try (ResultSet rows = findCharacterDungeonEntry.executeQuery()) {
          text = rows.next() ? rows.getString(1) : null;
        }
      }

      return text;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read latest origin village failed", sqlFailure);
    }
  }

  private static int positive(String positiveKey) {
    try {
      return Integer.parseInt(positiveKey);
    } catch (Exception failure) {
      return -1;
    }
  }

  public static record License(String stageId, String difficulty, int wire, long oid, int type) {}

  public static record ReturnPoint(
      long characterId, String village, String sector, float x, float y, float z) {
    public ReturnPoint(long characterId, String village, String sector, float x, float y, float z) {
      if (characterId > 0L
          && village != null
          && !village.isBlank()
          && sector != null
          && !sector.isBlank()
          && Float.isFinite(x)
          && Float.isFinite(y)
          && Float.isFinite(z)) {
        this.characterId = characterId;
        this.village = village;
        this.sector = sector;
        this.x = x;
        this.y = y;
        this.z = z;
      } else {
        throw new IllegalArgumentException("Invalid village return point");
      }
    }

    public float[] position() {
      return new float[] {this.x, this.y, this.z};
    }
  }

  public static record Stage(
      String id, int row, String type, String minimumLevel, String enterLevels, boolean openAll) {}

  private static boolean isKnownVillageSector(
      Connection connection, String latestOriginPointKey, String text) throws SQLException {
    try (PreparedStatement findStageInfo =
        connection.prepareStatement(
            "SELECT 1 FROM StageInfo t JOIN Sector s ON s._parent_table='StageInfo' AND"
                + " s._parent_row_id=CAST(t.row_id AS TEXT) WHERE t.Id=? AND"
                + " t.StageType='VILLAGE' AND s.Id=? LIMIT 1")) {
      findStageInfo.setString(1, latestOriginPointKey);
      findStageInfo.setString(2, text);

      try (ResultSet currentRows = findStageInfo.executeQuery()) {
        return currentRows.next();
      }
    }
  }

  private static LicenseCharacter readLicenseCharacter(
      Connection connection, org.jfzr.feature.WriteTxn tx, long refreshId) throws SQLException {
    try (PreparedStatement findGameCharacter =
        connection.prepareStatement(
            "SELECT ch.level,ci.Id FROM game_character ch JOIN ClassInfo ci ON"
                + " CAST(ci.ClassType AS INTEGER)=ch.class_id WHERE ch.id=? ORDER BY"
                + " ci.row_id LIMIT 1")) {
      findGameCharacter.setLong(1, refreshId);

      try (ResultSet rows = findGameCharacter.executeQuery()) {
        if (!rows.next()) {
          tx.rollback();
          return null;
        }

        return new LicenseCharacter(rows.getInt(1), rows.getString(2));
      }
    }
  }

  private record LicenseCharacter(int level, String classCode) {}

  private static void appendQuestStageLicenses(
      Connection connection, long refreshId, ArrayList currentEntries) throws SQLException {
    try (PreparedStatement findQuestStageLicenseReward =
        connection.prepareStatement(
            "SELECT DISTINCT r.stage_id,r.difficulty,r.quest_id,r.event FROM"
                + " quest_stage_license_reward r WHERE EXISTS(SELECT 1 FROM"
                + " character_quest_history h WHERE h.character_id=? AND"
                + " h.quest_id=r.quest_id) OR (r.event='ACCEPT' AND EXISTS(SELECT 1 FROM"
                + " character_quest q WHERE q.character_id=? AND q.quest_id=r.quest_id AND"
                + " q.state IN ('ACCEPTED','COMPLETABLE','COMPLETED')))")) {
      findQuestStageLicenseReward.setLong(1, refreshId);
      findQuestStageLicenseReward.setLong(2, refreshId);

      try (ResultSet rows4 = findQuestStageLicenseReward.executeQuery()) {
        while (rows4.next()) {
          currentEntries.add(
              new String[] {
                rows4.getString(1),
                rows4.getString(2),
                "QUEST:" + rows4.getString(3) + ":" + rows4.getString(4)
              });
        }
      }
    }
  }

  private static void readAlreadyGrantedLicenses(
      Connection connection, long refreshId, HashSet currentMembers) throws SQLException {
    try (PreparedStatement findCharacterStageLicense =
        connection.prepareStatement(
            "SELECT stage_id,difficulty FROM character_stage_license WHERE character_id=?")) {
      findCharacterStageLicense.setLong(1, refreshId);

      try (ResultSet rows5 = findCharacterStageLicense.executeQuery()) {
        while (rows5.next()) {
          currentMembers.add(rows5.getString(1) + "\u0000" + rows5.getString(2));
        }
      }
    }
  }

  private static int readClearedDifficulty(
      Connection connection, String inputRecordClearKey, String localRecordClearKey)
      throws SQLException {
    try (PreparedStatement findStageDifficultyRule =
        connection.prepareStatement(
            "SELECT e.wire_value FROM stage_difficulty_rule r JOIN stage_difficulty_enum e"
                + " ON e.name=r.difficulty WHERE r.stage_id=? AND r.difficulty=?")) {
      findStageDifficultyRule.setString(1, inputRecordClearKey);
      findStageDifficultyRule.setString(2, localRecordClearKey);

      try (ResultSet rows = findStageDifficultyRule.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unconfigured cleared difficulty");
        }

        return rows.getInt(1);
      }
    }
  }

  private static boolean canRecordClear(
      Connection connection,
      Statement statement,
      long recordClearId,
      String inputRecordClearKey,
      int number)
      throws SQLException {
    try (PreparedStatement findCharacterStageLicense =
        connection.prepareStatement(
            "SELECT 1 FROM character_stage_license l JOIN stage_difficulty_enum e ON"
                + " e.name=l.difficulty WHERE l.character_id=? AND l.stage_id=? AND"
                + " e.wire_value>=? LIMIT 1")) {
      findCharacterStageLicense.setLong(1, recordClearId);
      findCharacterStageLicense.setString(2, inputRecordClearKey);
      findCharacterStageLicense.setInt(3, number);

      try (ResultSet currentRows = findCharacterStageLicense.executeQuery()) {
        if (!currentRows.next()) {
          statement.execute("ROLLBACK");
          return false;
        }
      }
    }
    return true;
  }

  private static String readNextClearDifficulty(
      Connection connection, String inputRecordClearKey, int number) throws SQLException {
    try (PreparedStatement currentFindStageDifficultyRule =
        connection.prepareStatement(
            "SELECT r.difficulty FROM stage_difficulty_rule r JOIN stage_difficulty_enum e"
                + " ON e.name=r.difficulty WHERE r.stage_id=? AND e.wire_value>? ORDER BY"
                + " e.wire_value LIMIT 1")) {
      currentFindStageDifficultyRule.setString(1, inputRecordClearKey);
      currentFindStageDifficultyRule.setInt(2, number);

      try (ResultSet localRows = currentFindStageDifficultyRule.executeQuery()) {
        if (localRows.next()) {
          return localRows.getString(1);
        }
      }
    }
    return null;
  }

  private static StageLicenseDao.ReturnPoint mapLatestOriginPoint(
      Connection connection, long latestOriginPointId, String latestOriginPointKey, ResultSet rows)
      throws SQLException {
    for (int index = 3; index <= 5; index++) {
      if (rows.getObject(index) == null || !Float.isFinite(rows.getFloat(index))) {
        return null;
      }
    }

    String text = rows.getString(2);

    if (!isKnownVillageSector(connection, latestOriginPointKey, text)) {
      return null;
    }

    return new StageLicenseDao.ReturnPoint(
        latestOriginPointId,
        latestOriginPointKey,
        text,
        rows.getFloat(3),
        rows.getFloat(4),
        rows.getFloat(5));
  }
}
