/* 【模块职责】验证 StageSpawnQueries 三参 bossNpc 在缺失或存在 NamedNpc 表时的 SQL 回退契约。
 * 【上游入口与下游输出】通过临时隔离 SQLite 库与空关卡目录调用 StageInfoDao.bossNpc，不触及生产库。
 * 【线程模型与不变量】每次用例使用独立临时库并自动清理，确保无 NamedNpc 表时不抛出异常且首领衔接判定一致。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 StageSpawnQueries.bossNpc 后重跑本测试，覆盖无表、有表与非首领场景。
 */

package org.jfzr.hardening;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.world.stage.UniversalStageCatalog;

public final class L132StageSpawnNamedNpcFallbackTest {
  private static final String STAGE_ID = "FallbackStageL132";
  private static final String SECTOR_ID = "SectorBoss";

  private L132StageSpawnNamedNpcFallbackTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l132-stage-spawn-named-npc-");
    try {
      Path emptyResources = Files.createDirectories(tempDir.resolve("empty-resources"));
      WaveSpawner.View emptyView =
          new WaveSpawner.View(UniversalStageCatalog.load(emptyResources, null));

      verifyWithoutNamedNpcTable(tempDir.resolve("without-named-npc.db"), emptyView);
      verifyWithNamedNpcTable(tempDir.resolve("with-named-npc.db"), emptyView);
      System.out.println("L132StageSpawnNamedNpcFallbackTest passed");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyWithoutNamedNpcTable(Path dbPath, WaveSpawner.View view)
      throws SQLException {
    try (Database db = new Database(dbPath.toString())) {
      try (var connection = db.open();
          var sql = connection.createStatement()) {
        createBaseSchema(sql);
        sql.execute("INSERT INTO Npc VALUES ('BossPhase1', 'BOSS')");
        sql.execute("INSERT INTO Npc VALUES ('BossPhase2', 'boss')");
        sql.execute("INSERT INTO Npc VALUES ('NormalMob', 'NORMAL')");
        insertStageAndSector(sql);
        insertTrigger(sql, 10, 100, 1000, "BossPhase1", "BossPhase2");
        insertTrigger(sql, 11, 101, 1001, "BossPhase2", "NormalMob");
      }

      StageInfoDao dao = new StageInfoDao(db, view);
      require(
          !dao.bossNpc(STAGE_ID, SECTOR_ID, "BossPhase1"),
          "Phase 1 boss spawning an Npc boss should return false without NamedNpc table");
      require(
          dao.bossNpc(STAGE_ID, SECTOR_ID, "BossPhase2"),
          "Terminal boss should return true without NamedNpc table");
      require(
          !dao.bossNpc(STAGE_ID, SECTOR_ID, "NormalMob"),
          "Non-boss NPC should return false early without NamedNpc table");
    }
  }

  private static void verifyWithNamedNpcTable(Path dbPath, WaveSpawner.View view)
      throws SQLException {
    try (Database db = new Database(dbPath.toString())) {
      try (var connection = db.open();
          var sql = connection.createStatement()) {
        createBaseSchema(sql);
        sql.execute("CREATE TABLE NamedNpc(Id TEXT, Rank TEXT)");
        sql.execute("INSERT INTO Npc VALUES ('BossPhase1', 'BOSS')");
        sql.execute("INSERT INTO Npc VALUES ('NormalMob', 'NORMAL')");
        sql.execute("INSERT INTO NamedNpc VALUES ('NamedBossPhase2', 'BOSS')");
        insertStageAndSector(sql);
        insertTrigger(sql, 20, 200, 2000, "BossPhase1", "NamedBossPhase2");
      }

      StageInfoDao dao = new StageInfoDao(db, view);
      require(
          !dao.bossNpc(STAGE_ID, SECTOR_ID, "BossPhase1"),
          "Phase 1 boss spawning a NamedNpc boss should return false");
      require(
          dao.bossNpc(STAGE_ID, SECTOR_ID, "NamedBossPhase2"),
          "Terminal NamedNpc boss should return true");
      require(
          !dao.bossNpc(STAGE_ID, SECTOR_ID, "NormalMob"),
          "Non-boss NPC should return false early with NamedNpc table");
    }
  }

  private static void createBaseSchema(Statement sql) throws SQLException {
    sql.execute("CREATE TABLE Npc(Id TEXT, Rank TEXT)");
    sql.execute("CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
    sql.execute(
        "CREATE TABLE Sector(row_id INTEGER PRIMARY KEY, Id TEXT, _parent_table TEXT, _parent_row_id TEXT)");
    sql.execute(
        "CREATE TABLE AdditionalNpcPopInfosType(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT)");
    sql.execute(
        "CREATE TABLE AdditionalNpcPopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, Condition_DestroyedNpcId TEXT)");
    sql.execute(
        "CREATE TABLE PopGroupInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT)");
    sql.execute(
        "CREATE TABLE PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, NpcId TEXT)");
  }

  private static void insertStageAndSector(Statement sql) throws SQLException {
    sql.execute("INSERT INTO StageInfo VALUES (1, '" + STAGE_ID + "')");
    sql.execute("INSERT INTO Sector VALUES (1, '" + SECTOR_ID + "', 'StageInfo', '1')");
    sql.execute("INSERT INTO AdditionalNpcPopInfosType VALUES (1, 'Sector', '1')");
  }

  private static void insertTrigger(
      Statement sql,
      int infoRowId,
      int groupRowId,
      int popRowId,
      String destroyedNpcId,
      String spawnedNpcId)
      throws SQLException {
    sql.execute(
        "INSERT INTO AdditionalNpcPopInfo VALUES ("
            + infoRowId
            + ", 'AdditionalNpcPopInfosType', '1', '"
            + destroyedNpcId
            + "')");
    sql.execute(
        "INSERT INTO PopGroupInfo VALUES ("
            + groupRowId
            + ", 'AdditionalNpcPopInfo', '"
            + infoRowId
            + "')");
    sql.execute(
        "INSERT INTO PopInfo VALUES ("
            + popRowId
            + ", 'PopGroupInfo', '"
            + groupRowId
            + "', '"
            + spawnedNpcId
            + "')");
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
