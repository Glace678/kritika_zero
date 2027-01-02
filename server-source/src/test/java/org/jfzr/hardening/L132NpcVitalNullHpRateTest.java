/* 【模块职责】回归验证 NpcVitalDao.maximum 在 LEFT JOIN 缺失 npc_vital_default 行时将 NULL hp_rate 回退为 1.0。
 * 【上游入口与下游输出】在隔离临时 SQLite 库中驱动 NpcVitalDao.maximum，校验子 NPC 回退、根 NPC 保真与脏配置拦截。
 * 【线程模型与不变量】单线程独立临时库运行并自动清理，不触碰生产库；仅 NULL 回退 1.0，显式非正倍率仍抛异常。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 NpcVitalDao 查询或生命公式后重跑本测试，确认缺失默认行与脏倍率语义。
 */

package org.jfzr.hardening;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Comparator;
import java.util.OptionalLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.NpcVitalDao;

public final class L132NpcVitalNullHpRateTest {
  private static final String STAGE_ID = "L132VitalStage";

  private L132NpcVitalNullHpRateTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l132-npc-vital-null-hp-rate-");
    try {
      Path dbPath = tempDir.resolve("npc-vital-l132.db");
      try (Database db = new Database(dbPath.toString())) {
        seedSchemaAndData(db);
        NpcVitalDao dao = new NpcVitalDao(db);

        verifySubNpcWithoutDefaultFallsBackToOne(dao);
        verifyRootNpcWithDefaultPreservesConfiguredRate(dao);
        verifyExplicitNonPositiveHpRateStillThrows(dao);
      }
      System.out.println("L132NpcVitalNullHpRateTest PASSED");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifySubNpcWithoutDefaultFallsBackToOne(NpcVitalDao dao) {
    // 非根节点 SubNpc，无 npc_vital_default 行：basis(200) * classRate(1.5) * raceRate(2.0) * 1.0 = 600
    // 同时验证 little_hp 为 NULL 时不乘以 little_hp_rate(0.5)，hit_counter/absolute_hp 为 NULL 时走等级公式
    OptionalLong subNormal = dao.maximum("SubNpcNoDefault", STAGE_ID);
    require(subNormal.isPresent(), "无 npc_vital_default 行的可战斗子 NPC 应返回有效生命值");
    require(
        subNormal.getAsLong() == 600L,
        "子 NPC 应按默认 hp_rate=1.0 计算生命值 600，实际为: " + subNormal.getAsLong());

    // 带品阶与关卡等级回退的子 NPC：stageLevel(40) + delta(0) = 40，basis(200) * class(1.5) * elite(2.5) * race(2.0) * 1.0 = 1500
    OptionalLong subElite = dao.maximum("SubNpcEliteNoDefault", STAGE_ID);
    require(subElite.isPresent(), "带品阶且无默认行的子 NPC 应返回有效生命值");
    require(
        subElite.getAsLong() == 1500L,
        "精英子 NPC 应按默认 hp_rate=1.0 计算生命值 1500，实际为: " + subElite.getAsLong());
  }

  private static void verifyRootNpcWithDefaultPreservesConfiguredRate(NpcVitalDao dao) {
    // 根 NPC 有 npc_vital_default 行，hp_rate=1.75，little_hp=0：200 * 1.5 * 2.0 * 1.75 = 1050
    OptionalLong rootNormal = dao.maximum("RootNpcWithDefault", STAGE_ID);
    require(rootNormal.isPresent(), "已有默认行的根 NPC 应返回有效生命值");
    require(
        rootNormal.getAsLong() == 1050L,
        "根 NPC 应保持原倍率 1.75 计算结果 1050，实际为: " + rootNormal.getAsLong());

    // 根 NPC 有 npc_vital_default 行，hp_rate=1.75，little_hp=1：200 * 1.5 * 2.0 * 1.75 * 0.5 = 525
    OptionalLong rootLittle = dao.maximum("RootNpcLittleHp", STAGE_ID);
    require(rootLittle.isPresent(), "启用 little_hp 的根 NPC 应返回有效生命值");
    require(
        rootLittle.getAsLong() == 525L,
        "启用 little_hp 的根 NPC 应保持原结果 525，实际为: " + rootLittle.getAsLong());
  }

  private static void verifyExplicitNonPositiveHpRateStillThrows(NpcVitalDao dao) {
    assertIllegalState(dao, "NpcZeroHpRate", "显式配置 hp_rate=0.0 时必须抛出 IllegalStateException");
    assertIllegalState(dao, "NpcNegativeHpRate", "显式配置负数 hp_rate 时必须抛出 IllegalStateException");
  }

  private static void assertIllegalState(NpcVitalDao dao, String npcId, String message) {
    try {
      dao.maximum(npcId, STAGE_ID);
      throw new AssertionError(message);
    } catch (IllegalStateException expected) {
      Throwable cause = expected.getCause();
      require(
          cause instanceof IllegalStateException
              && cause.getMessage() != null
              && cause.getMessage().contains("positive and representable"),
          "预期由 configuredLife 抛出的 IllegalStateException，实际异常为: " + expected);
    }
  }

  private static void seedSchemaAndData(Database db) throws SQLException {
    try (Connection connection = db.open();
        Statement sql = connection.createStatement()) {
      sql.execute(
          "CREATE TABLE Npc(row_id INTEGER PRIMARY KEY, Id TEXT, RaceId TEXT, ClassType TEXT,"
              + " Rank TEXT, Ignorable TEXT, DeltaLevel INTEGER, Level INTEGER,"
              + " _parent_type TEXT)");
      sql.execute(
          "CREATE TABLE npc_vital_default(npc_id TEXT PRIMARY KEY, hit_counter REAL,"
              + " absolute_hp REAL, hp_rate REAL NOT NULL, little_hp INTEGER NOT NULL,"
              + " source TEXT NOT NULL)");
      sql.execute(
          "CREATE TABLE npc_vital_level(level INTEGER NOT NULL, kind TEXT NOT NULL,"
              + " value REAL NOT NULL, PRIMARY KEY(level, kind))");
      sql.execute("CREATE TABLE npc_vital_class(class_type TEXT PRIMARY KEY, rate REAL NOT NULL)");
      sql.execute("CREATE TABLE npc_vital_race(race_id TEXT PRIMARY KEY, hp_rate REAL NOT NULL)");
      sql.execute("CREATE TABLE npc_vital_policy(key TEXT PRIMARY KEY, value REAL NOT NULL)");
      sql.execute("CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Level INTEGER)");

      sql.execute("INSERT INTO StageInfo VALUES (1, '" + STAGE_ID + "', 40)");
      sql.execute("INSERT INTO npc_vital_level VALUES (40, 'Basis', 200.0), (40, 'EliteRate', 2.5)");
      sql.execute("INSERT INTO npc_vital_class VALUES ('WARRIOR', 1.5)");
      sql.execute("INSERT INTO npc_vital_race VALUES ('Beast', 2.0)");
      sql.execute("INSERT INTO npc_vital_policy VALUES ('little_hp_rate', 0.5)");

      sql.execute(
          "INSERT INTO Npc VALUES"
              + " (1, 'SubNpcNoDefault', 'Beast', 'WARRIOR', 'NORMAL', 'true', 0, 40, 'SubNpc'),"
              + " (2, 'SubNpcEliteNoDefault', 'Beast', 'WARRIOR', 'ELITE', 'true', 0, 0, 'SubNpc'),"
              + " (3, 'RootNpcWithDefault', 'Beast', 'WARRIOR', 'NORMAL', 'true', 0, 40, ''),"
              + " (4, 'RootNpcLittleHp', 'Beast', 'WARRIOR', 'NORMAL', 'true', 0, 40, ''),"
              + " (5, 'NpcZeroHpRate', 'Beast', 'WARRIOR', 'NORMAL', 'true', 0, 40, ''),"
              + " (6, 'NpcNegativeHpRate', 'Beast', 'WARRIOR', 'NORMAL', 'true', 0, 40, '')");

      sql.execute(
          "INSERT INTO npc_vital_default VALUES"
              + " ('RootNpcWithDefault', NULL, NULL, 1.75, 0, 'test.xml'),"
              + " ('RootNpcLittleHp', NULL, NULL, 1.75, 1, 'test.xml'),"
              + " ('NpcZeroHpRate', NULL, NULL, 0.0, 0, 'test.xml'),"
              + " ('NpcNegativeHpRate', NULL, NULL, -1.0, 0, 'test.xml')");
    }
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
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
