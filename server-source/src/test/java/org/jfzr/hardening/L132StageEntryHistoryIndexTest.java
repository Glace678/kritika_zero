// 【模块职责】验证 StageEntryHistory 按 Database 幂等创建 (character_id, id DESC) 复合索引与只读降级。
// 【上游入口与下游输出】通过 StageLicenseDao 调用 StageEntryHistory，在隔离临时 SQLite 库中核对索引、查询计划与业务语义。
// 【线程模型与不变量】每个用例使用独立临时数据库文件，不污染真实存档。
// 【安全修改指南】直接运行 main 入口，覆盖无索引基线、索引创建后计划切换、多角色隔离、空村庄跳过、缺表守卫与只读快照。
package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.StageLicenseDao;

public final class L132StageEntryHistoryIndexTest {
  private static final String INDEX_NAME = "idx_character_dungeon_entry_char_id";
  private static final String VILLAGE_QUERY =
      "SELECT origin_village FROM character_dungeon_entry "
          + "WHERE character_id=? AND origin_village IS NOT NULL AND origin_village<>'' "
          + "ORDER BY id DESC LIMIT 1";
  private static final String POINT_QUERY =
      "SELECT origin_village,origin_sector,origin_x,origin_y,origin_z FROM character_dungeon_entry "
          + "WHERE character_id=? AND origin_village IS NOT NULL AND origin_village<>'' "
          + "ORDER BY id DESC LIMIT 1";

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l132-stage-entry-index-");
    try {
      verifyIndexCreationAndQueryPlan(tempDir);
      verifyMissingTableThenCreated(tempDir);
      verifyReadOnlySnapshotDegradesSafely(tempDir);
      System.out.println("PASS L132StageEntryHistoryIndexTest: all checks passed");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyIndexCreationAndQueryPlan(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("writable.sqlite");
    try (Database db = new Database(dbPath.toString())) {
      createUnindexedSchema(db);
      seedMultiCharacterHistory(db);

      // Baseline before StageEntryHistory runs: no secondary index, full table scan.
      check(!indexExists(db), "index must not exist before StageEntryHistory runs");
      String villagePlanBefore = explainQueryPlan(db, VILLAGE_QUERY, 101L);
      String pointPlanBefore = explainQueryPlan(db, POINT_QUERY, 101L);
      check(villagePlanBefore.contains("SCAN character_dungeon_entry"),
          "expected baseline SCAN for latestOriginVillage, got: " + villagePlanBefore);
      check(pointPlanBefore.contains("SCAN character_dungeon_entry"),
          "expected baseline SCAN for latestOriginPoint, got: " + pointPlanBefore);

      // Trigger index creation via StageLicenseDao -> StageEntryHistory.
      StageLicenseDao dao = new StageLicenseDao(db);
      String village101 = dao.latestOriginVillage(101L);
      check("TownB".equals(village101),
          "character 101 must skip NULL/empty origin_village and return TownB, got: " + village101);
      check("TownA".equals(dao.latestOriginVillage(202L)),
          "character 202 must remain isolated on TownA");
      check(dao.latestOriginVillage(999L) == null,
          "unknown character must return null village");

      // Verify index exists in sqlite_master.
      check(indexExists(db), "idx_character_dungeon_entry_char_id must exist after first read");

      // Verify EXPLAIN QUERY PLAN switches to index SEARCH without TEMP B-TREE.
      String expectedSearch =
          "SEARCH character_dungeon_entry USING INDEX " + INDEX_NAME + " (character_id=?)";
      String villagePlanAfter = explainQueryPlan(db, VILLAGE_QUERY, 101L);
      String pointPlanAfter = explainQueryPlan(db, POINT_QUERY, 101L);
      check(villagePlanAfter.contains(expectedSearch),
          "expected index SEARCH for latestOriginVillage, got: " + villagePlanAfter);
      check(!villagePlanAfter.contains("USE TEMP B-TREE FOR ORDER BY"),
          "unexpected temp B-tree sort for latestOriginVillage: " + villagePlanAfter);
      check(pointPlanAfter.contains(expectedSearch),
          "expected index SEARCH for latestOriginPoint, got: " + pointPlanAfter);
      check(!pointPlanAfter.contains("USE TEMP B-TREE FOR ORDER BY"),
          "unexpected temp B-tree sort for latestOriginPoint: " + pointPlanAfter);

      // Verify recordEntry and latestOriginPoint semantics remain intact.
      StageLicenseDao.ReturnPoint expectedPoint =
          new StageLicenseDao.ReturnPoint(101L, "TownB", "Plaza", 12.5f, 1.0f, -4.25f);
      dao.recordEntry(101L, "Stage03", "Master", "TownB", expectedPoint);
      dao.recordEntry(101L, "Stage04", "Master", "");
      dao.recordEntry(202L, "Stage05", "Normal", "TownA");

      check("TownB".equals(dao.latestOriginVillage(101L)),
          "latestOriginVillage must still skip empty village after recordEntry");
      check(expectedPoint.equals(dao.latestOriginPoint(101L, "TownB")),
          "latestOriginPoint must return registered point for character 101");
      check(dao.latestOriginPoint(101L, "TownA") == null,
          "latestOriginPoint must not return point for mismatched village");
      check(dao.latestOriginPoint(202L, "TownB") == null,
          "latestOriginPoint must preserve character isolation");
    }
  }

  private static void verifyMissingTableThenCreated(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("missing-table.sqlite");
    try (Database db = new Database(dbPath.toString())) {
      StageLicenseDao dao = new StageLicenseDao(db);
      boolean threw = false;
      try {
        dao.latestOriginVillage(1L);
      } catch (IllegalStateException expected) {
        threw = true;
      }
      check(threw, "missing character_dungeon_entry table must still fail the query");
      check(!indexExists(db), "index cannot exist when table does not exist");

      // Now create the table; subsequent call must still create the index (ensured was not set).
      createUnindexedSchema(db);
      dao.recordEntry(1L, "Stage01", "Normal", "TownA");
      check(indexExists(db),
          "index must be created once character_dungeon_entry table exists");
      check("TownA".equals(dao.latestOriginVillage(1L)),
          "recorded entry must be readable after table creation");
    }
  }

  private static void verifyReadOnlySnapshotDegradesSafely(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("readonly-snapshot.sqlite");
    try (Database writable = new Database(dbPath.toString())) {
      createUnindexedSchema(writable);
      seedMultiCharacterHistory(writable);
      check(!indexExists(writable), "snapshot source must not have the index yet");
    }

    try (Database snapshot = Database.readOnlySnapshot(dbPath, SoloBalance.VANILLA)) {
      StageLicenseDao dao = new StageLicenseDao(snapshot);
      String village = dao.latestOriginVillage(101L);
      check("TownB".equals(village),
          "readOnlySnapshot must safely read latestOriginVillage without readonly error, got: "
              + village);
      StageLicenseDao.ReturnPoint point = dao.latestOriginPoint(101L, "TownB");
      check(point != null && "Plaza".equals(point.sector()),
          "readOnlySnapshot must safely read latestOriginPoint without readonly error");
      // Second call hits the cached ensured flag and continues returning cleanly.
      check("TownA".equals(dao.latestOriginVillage(202L)),
          "subsequent readOnlySnapshot calls must succeed cleanly");
      check(!indexExists(snapshot), "readOnlySnapshot must not mutate the database");
    }
  }

  private static void createUnindexedSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT)");
      stmt.execute("CREATE TABLE IF NOT EXISTS Sector(_parent_table TEXT, _parent_row_id TEXT, Id TEXT)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS character_dungeon_entry("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL,"
              + "stage_id TEXT NOT NULL,"
              + "difficulty TEXT NOT NULL,"
              + "origin_village TEXT,"
              + "entered_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      stmt.execute("ALTER TABLE character_dungeon_entry ADD COLUMN origin_sector TEXT");
      stmt.execute("ALTER TABLE character_dungeon_entry ADD COLUMN origin_x REAL");
      stmt.execute("ALTER TABLE character_dungeon_entry ADD COLUMN origin_y REAL");
      stmt.execute("ALTER TABLE character_dungeon_entry ADD COLUMN origin_z REAL");
      stmt.execute("INSERT INTO StageInfo VALUES(1, 'TownA', 'VILLAGE'), (2, 'TownB', 'VILLAGE')");
      stmt.execute("INSERT INTO Sector VALUES('StageInfo', '1', 'Gate'), ('StageInfo', '2', 'Plaza')");
    }
  }

  private static void seedMultiCharacterHistory(Database db) throws Exception {
    String insertSql =
        "INSERT INTO character_dungeon_entry("
            + "character_id, stage_id, difficulty, origin_village, origin_sector, origin_x, origin_y, origin_z)"
            + " VALUES(?, ?, ?, ?, ?, ?, ?, ?)";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(insertSql)) {
      insertRow(ps, 101L, "Stage01", "Normal", "TownA", "Gate", 1.0f, 0.0f, 2.0f);
      insertRow(ps, 202L, "Stage01", "Normal", "TownA", "Gate", 3.0f, 0.0f, 4.0f);
      insertRow(ps, 101L, "Stage02", "Hard", "TownB", "Plaza", 5.0f, 1.0f, 6.0f);
      insertRow(ps, 101L, "Stage02", "Hard", null, null, null, null, null);
      insertRow(ps, 101L, "Stage02", "Hard", "", null, null, null, null);
      for (int i = 0; i < 50; i++) {
        insertRow(ps, 300L + i, "Stage01", "Normal", "TownA", "Gate", 0.0f, 0.0f, 0.0f);
      }
    }
  }

  private static void insertRow(
      PreparedStatement ps,
      long characterId,
      String stageId,
      String difficulty,
      String village,
      String sector,
      Float x,
      Float y,
      Float z) throws Exception {
    ps.setLong(1, characterId);
    ps.setString(2, stageId);
    ps.setString(3, difficulty);
    ps.setObject(4, village);
    ps.setObject(5, sector);
    ps.setObject(6, x);
    ps.setObject(7, y);
    ps.setObject(8, z);
    ps.executeUpdate();
  }

  private static boolean indexExists(Database db) throws Exception {
    String sql =
        "SELECT 1 FROM sqlite_master WHERE type='index' AND tbl_name='character_dungeon_entry' "
            + "AND name='" + INDEX_NAME + "' LIMIT 1";
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery(sql)) {
      return rs.next();
    }
  }

  private static String explainQueryPlan(Database db, String query, long characterId) throws Exception {
    List<String> lines = new ArrayList<>();
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("EXPLAIN QUERY PLAN " + query)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          lines.add(rs.getString("detail"));
        }
      }
    }
    return String.join(" | ", lines);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      List<Path> paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path path : paths) {
        Files.deleteIfExists(path);
      }
    }
  }
}
