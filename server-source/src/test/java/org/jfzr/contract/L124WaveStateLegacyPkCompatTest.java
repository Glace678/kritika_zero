/* 【模块职责】锁定旧版 p12_guild_competition 双列主键跨赛季写入冲突与新库三列主键对照契约。
 * 【上游入口与下游输出】独立 main 入口；在隔离临时 SQLite 库中加载 l124_r4_wavestate_legacy_guild_comp.sql 并经 P12WaveStateDao 触发升级与对照断言。
 * 【线程模型与不变量】旧库与新库各占独立临时文件并在 finally 彻底清理（含 -wal/-shm）；历史行逐字段 0 丢失，严禁吞错。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不修改生产代码；若未来 WaveStateSchema.java 完成三列主键重建，按失败提示切换为全绿 PASS 断言。
 */
package org.jfzr.contract;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;

public final class L124WaveStateLegacyPkCompatTest {
  private static final String FIXTURE_RESOURCE =
      "/contract/legacy_schemas/l124_r4_wavestate_legacy_guild_comp.sql";
  private static final String TABLE_NAME = "p12_guild_competition";
  private static final int SAMPLE_CHAR_ID = 101;
  private static final String SAMPLE_MODE = "RAID";
  private static final int LEGACY_SCORE = 999;
  private static final int LEGACY_STAGE_CLEARED = 5;
  private static final long LEGACY_UPDATED_AT = 1_700_000_000_000L;
  private static final String DEFAULT_SEASON = "CURRENT";
  private static final String SECOND_SEASON = "S2";
  private static final String EXPECTED_PK_ERR = "SQLITE_CONSTRAINT_PRIMARYKEY";
  private static final String EXPECTED_PK_COLS =
      "p12_guild_competition.character_id, p12_guild_competition.mode";
  private static final long MAX_ELAPSED_MS = 2_000L;

  private record CompetitionRow(
      int characterId,
      String mode,
      int score,
      int stageCleared,
      String seasonKey,
      long updatedAt) {}

  private record LegacyDiagResult(String preDdl, String postDdl, String pkErrorMessage) {}

  private L124WaveStateLegacyPkCompatTest() {}

  public static void main(String[] args) throws Exception {
    long startNs = System.nanoTime();
    Path workDir = Files.createTempDirectory("l124-wavestate-pk-compat-");
    Path legacyDb = workDir.resolve("legacy_guild_comp.db");
    Path freshDb = workDir.resolve("fresh_guild_comp.db");
    try {
      LegacyDiagResult diag = verifyLegacyGuildCompUpgrade(legacyDb);
      verifyFreshGuildCompControl(freshDb);
      long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
      require(
          elapsedMs <= MAX_ELAPSED_MS,
          "runtime exceeded budget: " + elapsedMs + "ms > " + MAX_ELAPSED_MS + "ms");
      printSummary(diag, elapsedMs);
    } finally {
      deleteDbFiles(legacyDb);
      deleteDbFiles(freshDb);
      deleteDirectoryQuietly(workDir);
    }
  }

  private static LegacyDiagResult verifyLegacyGuildCompUpgrade(Path legacyDb) throws Exception {
    String fixtureSql = loadFixtureSql();
    String preDdl;
    String postDdl;
    try (Database db = new Database(legacyDb.toString())) {
      executeSqlScript(db, fixtureSql);
      preDdl = readTableDdl(db, TABLE_NAME);
      assertPreUpgradeLegacyShape(db, preDdl);

      db.applySchema();
      P12WaveStateDao dao = new P12WaveStateDao(db);
      int rowCount = dao.countTableRows(TABLE_NAME, SAMPLE_CHAR_ID);
      require(rowCount == 1, "Pass 1: expected 1 legacy row, got " + rowCount);

      postDdl = readTableDdl(db, TABLE_NAME);
      assertPostUpgradeLegacyShape(db, postDdl);
      verifyIntegrityAndForeignKeys(db, "legacy/pass1");
      assertLegacyHistoricalRowIntact(db, "legacy/pass1");
    }

    String pkErrorMessage;
    try (Database dbPass2 = new Database(legacyDb.toString())) {
      dbPass2.applySchema();
      P12WaveStateDao daoPass2 = new P12WaveStateDao(dbPass2);
      int rowCountPass2 = daoPass2.countTableRows(TABLE_NAME, SAMPLE_CHAR_ID);
      require(rowCountPass2 == 1, "Pass 2: expected 1 legacy row, got " + rowCountPass2);

      String pass2Ddl = readTableDdl(dbPass2, TABLE_NAME);
      require(postDdl.equals(pass2Ddl), "Pass 2 DDL drifted: p1=" + postDdl + " p2=" + pass2Ddl);
      verifyIntegrityAndForeignKeys(dbPass2, "legacy/pass2");
      assertLegacyHistoricalRowIntact(dbPass2, "legacy/pass2");

      pkErrorMessage = assertSecondSeasonTriggersLegacyPkConflict(daoPass2);
      verifyIntegrityAndForeignKeys(dbPass2, "legacy/after-s2-reject");
      assertLegacyHistoricalRowIntact(dbPass2, "legacy/after-s2-reject");
    }
    return new LegacyDiagResult(preDdl, postDdl, pkErrorMessage);
  }

  private static void verifyFreshGuildCompControl(Path freshDb) throws Exception {
    try (Database db = new Database(freshDb.toString())) {
      db.applySchema();
      P12WaveStateDao dao = new P12WaveStateDao(db);
      require(
          dao.countTableRows(TABLE_NAME, SAMPLE_CHAR_ID) == 0,
          "fresh DB must start with 0 rows");

      String freshDdl = readTableDdl(db, TABLE_NAME);
      require(
          freshDdl != null && freshDdl.contains("PRIMARY KEY (character_id, mode, season_key)"),
          "fresh DB must define PRIMARY KEY (character_id, mode, season_key), got: " + freshDdl);

      dao.upsertGuildCompetition(SAMPLE_CHAR_ID, SAMPLE_MODE, LEGACY_SCORE, LEGACY_STAGE_CLEARED);
      CompetitionRow first = loadRow(db, SAMPLE_CHAR_ID, SAMPLE_MODE, DEFAULT_SEASON);
      require(first != null, "fresh DB CURRENT row missing after first upsert");
      require(first.score() == LEGACY_SCORE, "fresh DB first upsert score mismatch");
      require(first.stageCleared() == LEGACY_STAGE_CLEARED, "fresh DB first upsert stage mismatch");

      dao.upsertGuildCompetition(SAMPLE_CHAR_ID, SAMPLE_MODE, 1234, 7);
      require(
          dao.countTableRows(TABLE_NAME, SAMPLE_CHAR_ID) == 1,
          "fresh DB idempotent upsert must keep 1 row");
      CompetitionRow updated = loadRow(db, SAMPLE_CHAR_ID, SAMPLE_MODE, DEFAULT_SEASON);
      require(updated != null && updated.score() == 1234 && updated.stageCleared() == 7,
          "fresh DB idempotent upsert did not update score/stage_cleared");

      insertSeasonRow(dao, SAMPLE_CHAR_ID, SAMPLE_MODE, 2500, 10, SECOND_SEASON, 1_700_000_000_200L);
      require(
          dao.countTableRows(TABLE_NAME, SAMPLE_CHAR_ID) == 2,
          "fresh DB must allow CURRENT and S2 rows to coexist");

      dao.upsertGuildCompetition(SAMPLE_CHAR_ID, SAMPLE_MODE, 1300, 8);
      CompetitionRow currentAfterS2 = loadRow(db, SAMPLE_CHAR_ID, SAMPLE_MODE, DEFAULT_SEASON);
      CompetitionRow s2AfterCurrentUpsert = loadRow(db, SAMPLE_CHAR_ID, SAMPLE_MODE, SECOND_SEASON);
      require(
          currentAfterS2 != null
              && currentAfterS2.score() == 1300
              && currentAfterS2.stageCleared() == 8,
          "fresh DB CURRENT row mismatch after multi-season upsert");
      require(
          s2AfterCurrentUpsert != null
              && s2AfterCurrentUpsert.score() == 2500
              && s2AfterCurrentUpsert.stageCleared() == 10,
          "fresh DB S2 row must remain untouched when CURRENT is upserted");

      verifyIntegrityAndForeignKeys(db, "fresh/control");
    }
  }

  private static void assertPreUpgradeLegacyShape(Database db, String preDdl) throws SQLException {
    require(
        preDdl != null && preDdl.contains("PRIMARY KEY (character_id, mode)"),
        "legacy fixture must declare PRIMARY KEY (character_id, mode), got: " + preDdl);
    Set<String> cols = tableColumns(db, TABLE_NAME);
    require(!cols.contains("season_key"), "legacy fixture must omit season_key before upgrade");
  }

  private static void assertPostUpgradeLegacyShape(Database db, String postDdl)
      throws SQLException {
    Set<String> cols = tableColumns(db, TABLE_NAME);
    require(cols.contains("season_key"), "WaveStateSchema must add season_key column");
    require(
        indexExists(db, "idx_p12_guild_comp_season"),
        "WaveStateSchema must create idx_p12_guild_comp_season");
    require(
        postDdl != null && postDdl.contains("PRIMARY KEY (character_id, mode)"),
        "expected legacy PRIMARY KEY (character_id, mode) to remain after ALTER TABLE, got: "
            + postDdl);
  }

  private static void assertLegacyHistoricalRowIntact(Database db, String stage)
      throws SQLException {
    long totalRows = queryLong(db, "SELECT COUNT(*) FROM " + TABLE_NAME);
    require(totalRows == 1L, stage + ": expected exactly 1 row in " + TABLE_NAME + ", got " + totalRows);
    CompetitionRow row = loadRow(db, SAMPLE_CHAR_ID, SAMPLE_MODE, DEFAULT_SEASON);
    require(row != null, stage + ": historical row (101, 'RAID', 'CURRENT') missing");
    require(row.characterId() == SAMPLE_CHAR_ID, stage + ": character_id mismatch");
    require(SAMPLE_MODE.equals(row.mode()), stage + ": mode mismatch");
    require(row.score() == LEGACY_SCORE, stage + ": score mismatch: " + row.score());
    require(
        row.stageCleared() == LEGACY_STAGE_CLEARED,
        stage + ": stage_cleared mismatch: " + row.stageCleared());
    require(DEFAULT_SEASON.equals(row.seasonKey()), stage + ": season_key mismatch: " + row.seasonKey());
    require(row.updatedAt() == LEGACY_UPDATED_AT, stage + ": updated_at mismatch: " + row.updatedAt());
  }

  private static String assertSecondSeasonTriggersLegacyPkConflict(P12WaveStateDao dao) {
    RuntimeException caught = null;
    try {
      insertSeasonRow(dao, SAMPLE_CHAR_ID, SAMPLE_MODE, 1500, 8, SECOND_SEASON, 1_700_000_000_100L);
    } catch (RuntimeException expected) {
      caught = expected;
    }

    if (caught == null) {
      throw new AssertionError(
          "Second-season ('S2') insert unexpectedly succeeded on legacy p12_guild_competition DB. "
              + "If WaveStateSchema.java has been fixed in production to rebuild "
              + "PRIMARY KEY (character_id, mode, season_key), switch "
              + "L124WaveStateLegacyPkCompatTest to full green PASS assertions.");
    }

    SQLException sqlCause = findSqlCause(caught);
    require(sqlCause != null, "expected SQLException cause, got: " + caught);
    String message = sqlCause.getMessage() == null ? "" : sqlCause.getMessage();
    require(
        message.contains(EXPECTED_PK_ERR),
        "expected " + EXPECTED_PK_ERR + ", got: " + message);
    require(
        message.contains(EXPECTED_PK_COLS),
        "expected legacy PK columns '" + EXPECTED_PK_COLS + "', got: " + message);
    return message;
  }

  private static void insertSeasonRow(
      P12WaveStateDao dao,
      int characterId,
      String mode,
      int score,
      int stageCleared,
      String seasonKey,
      long updatedAt) {
    String sql =
        "INSERT INTO p12_guild_competition "
            + "(character_id, mode, score, stage_cleared, season_key, updated_at) "
            + "VALUES (?, ?, ?, ?, ?, ?)";
    dao.runAtomic(
        true,
        conn -> {
          try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, characterId);
            ps.setString(2, mode);
            ps.setInt(3, score);
            ps.setInt(4, stageCleared);
            ps.setString(5, seasonKey);
            ps.setLong(6, updatedAt);
            ps.executeUpdate();
          }
          return null;
        });
  }

  private static CompetitionRow loadRow(
      Database db, int characterId, String mode, String seasonKey) throws SQLException {
    String sql =
        "SELECT character_id, mode, score, stage_cleared, season_key, updated_at "
            + "FROM p12_guild_competition WHERE character_id = ? AND mode = ? AND season_key = ?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, mode);
      ps.setString(3, seasonKey);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new CompetitionRow(
            rs.getInt(1),
            rs.getString(2),
            rs.getInt(3),
            rs.getInt(4),
            rs.getString(5),
            rs.getLong(6));
      }
    }
  }

  private static void verifyIntegrityAndForeignKeys(Database db, String stage) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      try (ResultSet rs = stmt.executeQuery("PRAGMA integrity_check")) {
        require(rs.next() && "ok".equalsIgnoreCase(rs.getString(1)), stage + ": integrity_check failed");
      }
      try (ResultSet fk = stmt.executeQuery("PRAGMA foreign_key_check")) {
        if (fk.next()) {
          throw new AssertionError(stage + ": foreign_key_check violation on table=" + fk.getString(1));
        }
      }
    }
  }

  private static void printSummary(LegacyDiagResult diag, long elapsedMs) {
    System.out.println("[DIAG-LEGACY-PRE-DDL] " + normalizeWhitespace(diag.preDdl()));
    System.out.println("[DIAG-LEGACY-POST-DDL] " + normalizeWhitespace(diag.postDdl()));
    System.out.println("[DIAG-LEGACY-S2-ERROR] " + diag.pkErrorMessage());
    System.out.println(
        "[PASS-LEGACY-HISTORY] row=(101, 'RAID', 999, 5, 'CURRENT') zero_loss=true idempotent_pass2=ok");
    System.out.println(
        "[PASS-FRESH-CONTROL] pk=(character_id, mode, season_key) seasons=['CURRENT','S2'] upsert_idempotent=ok");
    System.out.printf(
        "L124_WAVESTATE_PK_COMPAT_OK: legacy_pk=PRIMARY KEY (character_id, mode) "
            + "error=%s history_zero_loss=true fresh_control=PASS elapsed_ms=%d%n",
        EXPECTED_PK_ERR, elapsedMs);
  }

  private static String readTableDdl(Database db, String tableName) throws SQLException {
    String sql = "SELECT sql FROM sqlite_master WHERE type = 'table' AND name = ?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static boolean indexExists(Database db, String indexName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type = 'index' AND name = ?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, indexName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static Set<String> tableColumns(Database db, String tableName) throws SQLException {
    Set<String> cols = new HashSet<>();
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + tableName + ")")) {
      while (rs.next()) {
        cols.add(rs.getString("name"));
      }
    }
    return cols;
  }

  private static long queryLong(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static String loadFixtureSql() throws IOException {
    try (InputStream stream =
        L124WaveStateLegacyPkCompatTest.class.getResourceAsStream(FIXTURE_RESOURCE)) {
      if (stream != null) {
        return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
      }
    }
    List<Path> candidates =
        List.of(
            Path.of("server-source/src/test/resources" + FIXTURE_RESOURCE),
            Path.of("src/test/resources" + FIXTURE_RESOURCE));
    for (Path candidate : candidates) {
      if (Files.isRegularFile(candidate)) {
        return Files.readString(candidate, StandardCharsets.UTF_8);
      }
    }
    throw new IllegalStateException("Cannot locate fixture resource: " + FIXTURE_RESOURCE);
  }

  private static void executeSqlScript(Database db, String script) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      for (String sql : splitSimpleSql(script)) {
        stmt.execute(sql);
      }
    }
  }

  private static List<String> splitSimpleSql(String script) {
    StringBuilder cleaned = new StringBuilder();
    for (String line : script.split("\\R")) {
      if (!line.trim().startsWith("--")) {
        cleaned.append(line).append('\n');
      }
    }
    List<String> statements = new ArrayList<>();
    for (String raw : cleaned.toString().split(";")) {
      String sql = raw.trim();
      if (!sql.isEmpty()) {
        statements.add(sql);
      }
    }
    return statements;
  }

  private static SQLException findSqlCause(Throwable failure) {
    Throwable current = failure;
    while (current != null) {
      if (current instanceof SQLException sqlException) {
        return sqlException;
      }
      current = current.getCause();
    }
    return null;
  }

  private static String normalizeWhitespace(String text) {
    return text == null ? "" : text.replaceAll("\\s+", " ").trim();
  }

  private static void deleteDbFiles(Path dbFile) throws IOException {
    Files.deleteIfExists(dbFile);
    Files.deleteIfExists(Path.of(dbFile + "-wal"));
    Files.deleteIfExists(Path.of(dbFile + "-shm"));
  }

  private static void deleteDirectoryQuietly(Path dir) throws IOException {
    if (!Files.exists(dir)) {
      return;
    }
    try (var stream = Files.list(dir)) {
      for (Path entry : stream.toList()) {
        Files.deleteIfExists(entry);
      }
    }
    Files.deleteIfExists(dir);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
