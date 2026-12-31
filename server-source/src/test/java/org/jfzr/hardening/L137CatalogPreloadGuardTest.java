// 【模块职责】验证 GameCatalogIndexes.preloadStages 在失败态快速失败及合法降级边界。
// 【上游入口与下游输出】在隔离临时 SQLite 上驱动 GameContext.preloadStages，校验索引快照与异常链。
// 【线程模型与不变量】每个用例使用独立库与上下文，执行后恢复系统属性并清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行 L137CatalogPreloadGuardTest，覆盖中途异常、物理缓存异常、幂等重入与合法降级。

package org.jfzr.hardening;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Comparator;
import java.util.stream.Stream;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;

public final class L137CatalogPreloadGuardTest {
  private static final String PROP_SQL_FALLBACK = "jfzr.p14.stageSqlFallback";
  private static final String PROP_PHYSICS = "jfzr.p9.physics";
  private static final String PROP_EXPLORATION_LAYOUT = "jfzr.p14.exploration.layout";

  private L137CatalogPreloadGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l137-catalog-preload-guard-");
    Path resDir = Files.createDirectories(work.resolve("resources"));
    try {
      caseProjectionFailureMarksContextPoisoned(work, resDir);
      casePhysicsCacheFailureMarksContextPoisoned(work, resDir);
      caseNormalPreloadAndIdempotentReentry(work, resDir);
      caseSqlFallbackSkipsWithoutFailureState(work, resDir);
      caseIncompatibleSchemaNullSnapshotIsNotFailure(work, resDir);
      System.out.println("L137_CATALOG_PRELOAD_GUARD_OK cases=5");
    } finally {
      clearPreloadProps();
      deleteTree(work);
    }
  }

  private static void caseProjectionFailureMarksContextPoisoned(Path work, Path resDir)
      throws Exception {
    clearPreloadProps();
    Path dbFile = work.resolve("projection-failure.sqlite");
    ServerConfig config = loadConfig(work, dbFile, resDir);
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      seedCompatibleTables(db, true);
      try (GameContext ctx = constructContext(config, db)) {
        System.setProperty(PROP_EXPLORATION_LAYOUT, work.resolve("nonexistent-layout.json").toString());
        Throwable firstFailure = expectFailure(ctx::preloadStages);
        check(firstFailure instanceof IllegalStateException,
            "expected exploration preload IllegalStateException, got: " + firstFailure);
        check(stageEntryIndex(ctx) == null, "stageEntryIndex must stay null after projection failure");

        // Clearing the bad property must NOT allow silent reuse of the partially preloaded context.
        System.clearProperty(PROP_EXPLORATION_LAYOUT);
        assertFailFastOnRetry(ctx, firstFailure);

        // Enabling stageSqlFallback after a prior failure must still fail-fast.
        System.setProperty(PROP_SQL_FALLBACK, "true");
        assertFailFastOnRetry(ctx, firstFailure);
      }
    } finally {
      clearPreloadProps();
    }
  }

  private static void casePhysicsCacheFailureMarksContextPoisoned(Path work, Path resDir)
      throws Exception {
    clearPreloadProps();
    Path dbFile = work.resolve("physics-failure.sqlite");
    ServerConfig config = loadConfig(work, dbFile, resDir);
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      // Compatible with StageEntryIndex.read, but missing Sector.SectorPath so StagePreloadCache.get fails.
      seedCompatibleTables(db, false);
      try (GameContext ctx = constructContext(config, db)) {
        System.setProperty(PROP_PHYSICS, "true");
        Throwable firstFailure = expectFailure(ctx::preloadStages);
        check(firstFailure instanceof IllegalStateException,
            "expected StagePreloadCache IllegalStateException, got: " + firstFailure);
        check(stageEntryIndex(ctx) == null, "stageEntryIndex must stay null after physics cache failure");

        // Disabling physics flag on retry must still fail-fast.
        System.clearProperty(PROP_PHYSICS);
        assertFailFastOnRetry(ctx, firstFailure);
      }
    } finally {
      clearPreloadProps();
    }
  }

  private static void caseNormalPreloadAndIdempotentReentry(Path work, Path resDir)
      throws Exception {
    clearPreloadProps();
    Path dbFile = work.resolve("normal-preload.sqlite");
    ServerConfig config = loadConfig(work, dbFile, resDir);
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      seedCompatibleTables(db, true);
      try (GameContext ctx = constructContext(config, db)) {
        check(stageEntryIndex(ctx) == null, "stageEntryIndex should be null before preload");
        ctx.preloadStages();
        Object firstSnapshot = stageEntryIndex(ctx);
        check(firstSnapshot != null, "stageEntryIndex should be populated after normal preload");
        ctx.preloadStages();
        check(stageEntryIndex(ctx) == firstSnapshot, "second preloadStages must be idempotent");
      }
    } finally {
      clearPreloadProps();
    }
  }

  private static void caseSqlFallbackSkipsWithoutFailureState(Path work, Path resDir)
      throws Exception {
    clearPreloadProps();
    Path dbFile = work.resolve("sql-fallback.sqlite");
    ServerConfig config = loadConfig(work, dbFile, resDir);
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      seedCompatibleTables(db, true);
      try (GameContext ctx = constructContext(config, db)) {
        System.setProperty(PROP_SQL_FALLBACK, "true");
        ctx.preloadStages();
        check(stageEntryIndex(ctx) == null, "sql fallback must leave stageEntryIndex null");

        System.clearProperty(PROP_SQL_FALLBACK);
        ctx.preloadStages();
        check(stageEntryIndex(ctx) != null, "normal preload after sql fallback skip must succeed");
      }
    } finally {
      clearPreloadProps();
    }
  }

  private static void caseIncompatibleSchemaNullSnapshotIsNotFailure(Path work, Path resDir)
      throws Exception {
    clearPreloadProps();
    Path dbFile = work.resolve("incompatible-schema.sqlite");
    ServerConfig config = loadConfig(work, dbFile, resDir);
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      try (GameContext ctx = constructContext(config, db)) {
        ctx.preloadStages();
        check(stageEntryIndex(ctx) == null, "incompatible schema must keep stageEntryIndex null");
        // Legitimate null snapshot fallback must not enter preloadFailure state.
        ctx.preloadStages();
        check(stageEntryIndex(ctx) == null, "repeat call on incompatible schema must still succeed cleanly");
      }
    } finally {
      clearPreloadProps();
    }
  }

  private static void assertFailFastOnRetry(GameContext ctx, Throwable expectedCause) {
    Throwable retryFailure = expectFailure(ctx::preloadStages);
    check(retryFailure instanceof IllegalStateException,
        "retry must throw IllegalStateException, got: " + retryFailure);
    check("Stage catalog preload previously failed".equals(retryFailure.getMessage()),
        "unexpected fail-fast message: " + retryFailure.getMessage());
    check(retryFailure.getCause() == expectedCause,
        "fail-fast exception must preserve original preloadFailure cause");
    check(stageEntryIndex(ctx) == null, "stageEntryIndex must remain null after fail-fast retry");
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static Throwable expectFailure(ThrowingRunnable action) {
    try {
      action.run();
    } catch (Throwable thrown) {
      return thrown;
    }
    throw new AssertionError("expected exception was not thrown");
  }

  private static ServerConfig loadConfig(Path work, Path dbFile, Path resDir) {
    System.setProperty("jfzr.db.path", dbFile.toString());
    System.setProperty("jfzr.resource.root", resDir.toString());
    System.setProperty("jfzr.log.dir", work.resolve("logs").toString());
    return ServerConfig.load();
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static Object stageEntryIndex(GameContext ctx) {
    try {
      Method method = GameContext.class.getDeclaredMethod("stageEntryIndex");
      method.setAccessible(true);
      return method.invoke(ctx);
    } catch (Exception failure) {
      throw new AssertionError("failed to inspect stageEntryIndex", failure);
    }
  }

  private static void seedCompatibleTables(Database db, boolean includePhysicsColumns)
      throws Exception {
    try (Connection conn = db.open(); Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, RandomSector_Enable TEXT,"
              + " IsStageLevelByPlayer TEXT, Level TEXT, StageType TEXT, MaxDailyPlayCount TEXT,"
              + " StartingPosition TEXT, StartingRectangle TEXT, StartingSectorId TEXT)");
      stmt.execute(
          "INSERT INTO StageInfo VALUES(1,'GuardStage01','false','false','10','STAGE','5',"
              + "'(1,2)',NULL,'Sector01')");
      if (includePhysicsColumns) {
        stmt.execute(
            "CREATE TABLE Sector(row_id INTEGER PRIMARY KEY, Id TEXT, _parent_table TEXT,"
                + " _parent_row_id TEXT, SectorCenterPosition TEXT, SectorPath TEXT,"
                + " IsBossSector TEXT)");
        stmt.execute(
            "INSERT INTO Sector VALUES(1,'Sector01','StageInfo','1','(0,0,0)',"
                + "'maps/guard.exportedmap','false')");
      } else {
        stmt.execute(
            "CREATE TABLE Sector(row_id INTEGER PRIMARY KEY, Id TEXT, _parent_table TEXT,"
                + " _parent_row_id TEXT, SectorCenterPosition TEXT)");
        stmt.execute(
            "INSERT INTO Sector VALUES(1,'Sector01','StageInfo','1','(0,0,0)')");
      }
    }
  }

  private static void clearPreloadProps() {
    System.clearProperty(PROP_SQL_FALLBACK);
    System.clearProperty(PROP_PHYSICS);
    System.clearProperty(PROP_EXPLORATION_LAYOUT);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteTree(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
