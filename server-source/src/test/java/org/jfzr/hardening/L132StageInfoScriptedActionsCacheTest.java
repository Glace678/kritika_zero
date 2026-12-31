/* 【模块职责】验证 StageInfoDao.scriptedActions 仅缓存静态 catalog() 内的关卡扇区，防止未知键导致无界缓存增长。
 * 【上游入口与下游输出】使用隔离的测试夹具与临时 SQLite 库构造 StageInfoDao，校验未知键不入缓存且已知键复用实例。
 * 【线程模型与不变量】单线程隔离测试，不访问真实运行库；反射只读取 actions 映射大小，不修改内部状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 StageInfoDao 缓存策略或目录归属校验后直接重跑本测试。
 */

package org.jfzr.hardening;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.Map;
import java.util.UUID;
import org.jfzr.data.Database;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.world.stage.StageActionCatalog;
import org.jfzr.world.stage.UniversalStageCatalog;

public final class L132StageInfoScriptedActionsCacheTest {
  private static final String KNOWN_STAGE = "AuthoredRoomRetirement";
  private static final String KNOWN_SECTOR = "Sector01";
  private static final int UNKNOWN_PROBES = 3_000;

  private L132StageInfoScriptedActionsCacheTest() {}

  public static void main(String[] args) throws Exception {
    Path fixtureRoot =
        Path.of("server-source/src/test/fixtures/stage-room-retirement").toAbsolutePath().normalize();
    require(Files.isDirectory(fixtureRoot), "Missing stage fixture directory: " + fixtureRoot);

    UniversalStageCatalog catalog = UniversalStageCatalog.load(fixtureRoot);
    require(
        catalog.stage(KNOWN_STAGE) != null
            && catalog.stage(KNOWN_STAGE).sectors().containsKey(KNOWN_SECTOR),
        "Expected fixture stage/sector in catalog: " + KNOWN_STAGE + "/" + KNOWN_SECTOR);

    WaveSpawner.View view = new WaveSpawner.View(catalog);
    Path tempDb = Files.createTempFile("l132-scripted-actions-", ".sqlite");
    try (Database db = new Database(tempDb.toString())) {
      try (Connection connection = db.open();
          var stmt = connection.createStatement()) {
        stmt.execute(
            "CREATE TABLE Npc (Id TEXT, ActionListId TEXT, RaceId TEXT, Ignorable TEXT, AiScript TEXT)");
      }
      StageInfoDao dao = new StageInfoDao(db, view);
      try (Connection connection = db.open()) {
        verifyUnknownAndNullInputsDoNotPolluteCache(dao, connection);
        verifyKnownSectorIsCachedAndReused(dao, connection);
      }
    } finally {
      Files.deleteIfExists(tempDb);
    }
    System.out.println("L132StageInfoScriptedActionsCacheTest passed=true");
  }

  private static void verifyUnknownAndNullInputsDoNotPolluteCache(
      StageInfoDao dao, Connection connection) throws Exception {
    assertEmptyResult(dao.scriptedActions(connection, null, null), "null/null");
    assertEmptyResult(dao.scriptedActions(connection, null, KNOWN_SECTOR), "null/known");
    assertEmptyResult(dao.scriptedActions(connection, KNOWN_STAGE, null), "known/null");
    assertEmptyResult(dao.scriptedActions(connection, "", ""), "empty/empty");
    assertEmptyResult(dao.scriptedActions(connection, "   ", KNOWN_SECTOR), "blank/known");
    assertEmptyResult(dao.scriptedActions(connection, KNOWN_STAGE, ""), "known/empty");
    assertEmptyResult(
        dao.scriptedActions(connection, KNOWN_STAGE, "UnknownSector"), "known/unknownSector");

    for (int i = 0; i < UNKNOWN_PROBES; i++) {
      String randomStage = "UnknownStage_" + i + "_" + UUID.randomUUID();
      String randomSector = "UnknownSector_" + i + "_" + UUID.randomUUID();
      assertEmptyResult(
          dao.scriptedActions(connection, randomStage, randomSector),
          randomStage + "/" + randomSector);
    }

    int cacheSize = actionsCacheSize(dao);
    require(
        cacheSize == 0,
        "Expected actions cache size to remain 0 after unknown/null probes, got " + cacheSize);
  }

  private static void verifyKnownSectorIsCachedAndReused(StageInfoDao dao, Connection connection)
      throws Exception {
    StageActionCatalog first = dao.scriptedActions(connection, KNOWN_STAGE, KNOWN_SECTOR);
    require(first != null, "Expected non-null StageActionCatalog for known stage/sector");
    require(
        actionsCacheSize(dao) == 1,
        "Expected actions cache size to be 1 after caching known stage/sector");

    StageActionCatalog second = dao.scriptedActions(connection, KNOWN_STAGE, KNOWN_SECTOR);
    require(first == second, "Expected second call for known stage/sector to reuse cached instance");
    require(
        actionsCacheSize(dao) == 1,
        "Expected actions cache size to remain 1 after cache hit");

    assertEmptyResult(
        dao.scriptedActions(connection, "AnotherUnknown_" + UUID.randomUUID(), "Sector99"),
        "post-hit unknown");
    require(
        actionsCacheSize(dao) == 1,
        "Expected actions cache size to remain 1 after subsequent unknown probe");
  }

  private static void assertEmptyResult(StageActionCatalog catalog, String label) {
    require(catalog != null, "Expected non-null empty StageActionCatalog for " + label);
    require(catalog.size() == 0, "Expected 0 compiled programs for " + label);
    require(catalog.nativePrograms() == 0, "Expected 0 native programs for " + label);
    require(catalog.nativeRows() == 0, "Expected 0 native rows for " + label);
    require(catalog.rejectedPrograms() == 0, "Expected 0 rejected programs for " + label);
  }

  private static int actionsCacheSize(StageInfoDao dao) throws Exception {
    Field actionsField = StageInfoDao.class.getDeclaredField("actions");
    actionsField.setAccessible(true);
    Map<?, ?> actionsMap = (Map<?, ?>) actionsField.get(dao);
    return actionsMap.size();
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
