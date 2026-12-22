/* 【模块职责】检验没有 NamedNpc 的独立服静态库也能判定首领换相与最终击杀。
 * 【上游入口与下游输出】直接调用 StageInfoDao 并对照隔离 SQLite 夹具。
 * 【线程模型与不变量】每个夹具有独立 DAO；不打开玩家数据或网络。
 * 【安全修改指南】分别验证具名表缺失和存在，并保留普通首领换相的阳性对照。
 */

package org.jfzr.data.dao;

import java.nio.file.Path;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.world.stage.UniversalStageCatalog;

public final class StageBossRanksRegression {
  private static final String STAGE = "Phase20_BossFixture";
  private static final String SECTOR = "A";

  private StageBossRanksRegression() {}

  public static void main(String[] args) throws SQLException {
    Path root = Path.of(args[0]);
    var emptyGraph = new WaveSpawner.View(UniversalStageCatalog.load(root.resolve("no-assets"), null));
    verify(root.resolve("without-named.db"), emptyGraph, false);
    verify(root.resolve("with-named.db"), emptyGraph, true);
    System.out.println("STAGE_BOSS_RANKS optional_table=2 phase_transitions=4 pass");
  }

  private static void verify(Path fixture, WaveSpawner.View graph, boolean namedPresent)
      throws SQLException {
    try (var database = new Database(fixture.toString())) {
      try (var connection = database.open(); var sql = connection.createStatement()) {
        seed(sql, namedPresent);
      }
      var stages = new StageInfoDao(database, graph);
      require(stages.bossNpc("OrdinaryFinal"), "ordinary BOSS");
      require(stages.bossNpc("NamedFinal") == namedPresent, "optional named rank");
      require(!stages.bossNpc(STAGE, SECTOR, "Trash"), "nonboss");
      require(stages.bossNpc(STAGE, SECTOR, "NamedGate") != namedPresent, "optional successor");
      require(!stages.bossNpc(STAGE, SECTOR, "OrdinaryGate"), "ordinary successor");
      require(stages.bossNpc(STAGE, SECTOR, "OrdinaryFinal"), "terminal boss");
      require(stages.bossNpc(STAGE, "Other", "OrdinaryGate"), "successor limited to sector");
    }
  }

  private static void seed(Statement sql, boolean namedPresent) throws SQLException {
    sql.execute("CREATE TABLE Npc(Id TEXT, Rank TEXT)");
    sql.execute("""
        INSERT INTO Npc VALUES ('OrdinaryFinal','BOSS'), ('OrdinaryGate','Boss'),
          ('NamedGate','BOSS'), ('Trash','NORMAL')
        """);
    if (namedPresent) {
      sql.execute("CREATE TABLE NamedNpc(Id TEXT, Rank TEXT)");
      sql.execute("INSERT INTO NamedNpc VALUES ('NamedFinal','Boss')");
    }
    sql.execute("CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
    sql.execute("INSERT INTO StageInfo VALUES (1,'Phase20_BossFixture')");
    sql.execute("CREATE TABLE Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, Id TEXT)");
    sql.execute("INSERT INTO Sector VALUES (2,'StageInfo','1','A')");
    seedPhaseLinks(sql);
  }

  private static void seedPhaseLinks(Statement sql) throws SQLException {
    String parent = "(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT";
    sql.execute("CREATE TABLE AdditionalNpcPopInfosType " + parent + ")");
    sql.execute("INSERT INTO AdditionalNpcPopInfosType VALUES (3,'Sector','2')");
    sql.execute("CREATE TABLE AdditionalNpcPopInfo " + parent + ", Condition_DestroyedNpcId TEXT)");
    sql.execute("""
        INSERT INTO AdditionalNpcPopInfo VALUES
          (4,'AdditionalNpcPopInfosType','3','NamedGate'), (5,'AdditionalNpcPopInfosType','3','OrdinaryGate')
        """);
    sql.execute("CREATE TABLE PopGroupInfo " + parent + ")");
    sql.execute("INSERT INTO PopGroupInfo VALUES (6,'AdditionalNpcPopInfo','4'), (7,'AdditionalNpcPopInfo','5')");
    sql.execute("CREATE TABLE PopInfo " + parent + ", NpcId TEXT)");
    sql.execute("INSERT INTO PopInfo VALUES (8,'PopGroupInfo','6','NamedFinal'), (9,'PopGroupInfo','7','OrdinaryFinal')");
  }

  private static void require(boolean value, String label) {
    if (!value) {
      throw new AssertionError(label);
    }
  }
}
