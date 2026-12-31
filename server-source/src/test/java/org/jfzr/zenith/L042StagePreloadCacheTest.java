// 【模块职责】验证 StagePreloadCache 的硬上限截断、路径白名单、Singleflight 去重与负查询保护。
// 【上游入口与下游输出】直接调用 StagePreloadCache 与临时 SQLite 数据库，输出四项断言结果。
// 【线程模型与不变量】并发测试使用真实线程与同步栅栏，所有临时库在 finally 中清理且不污染仓库。
// 【安全修改指南（供人类与轻量 AI 阅读）】扩展限制或校验规则后同步运行本测试与 StagePreloadRegression。

package org.jfzr.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.physics.StagePreloadCache;
import org.jfzr.physics.StagePreloadCache.Limits;

public final class L042StagePreloadCacheTest {
  private static final int SYNTHETIC_TOTAL = 20_500;
  private static final int CONCURRENT_THREADS = 100;
  private static final int FORGED_QUERIES = 100_000;

  public static void main(String[] args) throws Exception {
    testHardLimits();
    testPathAndKeyValidation();
    testSingleflightAndRetry();
    testNegativeCacheFlood();
    System.out.println("L042_STAGE_PRELOAD_CACHE_TEST ALL PASS");
  }

  private static void testHardLimits() throws Exception {
    Path dbPath = Files.createTempFile("l042-limits-", ".db");
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath)) {
      createSchema(conn);
      populateSyntheticSectors(conn, SYNTHETIC_TOTAL);

      StagePreloadCache defaultCap = StagePreloadCache.read(conn);
      var diag = defaultCap.diagnostics();
      check(defaultCap.all().size() == StagePreloadCache.MAX_SECTORS, "默认条目硬上限截断失败");
      check(diag.loadedSectors() == StagePreloadCache.MAX_SECTORS, "诊断已加载条数不一致");
      check(diag.rejectedByLimit() == SYNTHETIC_TOTAL - StagePreloadCache.MAX_SECTORS, "超限拒绝计数错误");
      check(diag.estimatedBytes() <= StagePreloadCache.MAX_ESTIMATED_BYTES, "估算字节超出默认上限");
      check(defaultCap.get("Stage00001", "Sector01") != null, "热点首条合法记录不应被丢弃");

      StagePreloadCache countCap = StagePreloadCache.read(conn, new Limits(50, StagePreloadCache.MAX_ESTIMATED_BYTES, 64));
      check(countCap.all().size() == 50, "自定义条目上限未生效");
      check(countCap.diagnostics().rejectedByLimit() == SYNTHETIC_TOTAL - 50, "自定义条目上限拒绝计数错误");

      StagePreloadCache byteCap = StagePreloadCache.read(conn, new Limits(StagePreloadCache.MAX_SECTORS, 2048L, 64));
      check(byteCap.diagnostics().estimatedBytes() <= 2048L, "自定义字节上限未生效");
      check(!byteCap.all().isEmpty() && byteCap.all().size() < 50, "自定义字节上限截断条数异常");
      check(byteCap.diagnostics().rejectedByLimit() > 0, "自定义字节上限应记录拒绝数");
    } finally {
      deleteSqliteFiles(dbPath);
    }
    System.out.println("L042_CASE_1_HARD_LIMITS PASS");
  }

  private static void testPathAndKeyValidation() throws Exception {
    Path dbPath = Files.createTempFile("l042-paths-", ".db");
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath)) {
      createSchema(conn);
      insertRow(conn, 1, "Ep05Stage03", "Sector06", "Map/Rg05_St03_06.exportedmap", "false");
      insertRow(conn, 2, "Ep05Stage0B", "Sector01", "Rg05_St0B_01.exportedmap", "true");
      insertRow(conn, 3, "Rg08_Adv02", "Sector04", "Map/Sub/Rg08_Adv02_0405.EXPORTEDMAP", "false");

      String overlong = "S".repeat(StagePreloadCache.MAX_KEY_LENGTH + 1);
      List<String[]> malicious = List.of(
          new String[] {"Bad1", "S1", "Map/.exportedmap"},
          new String[] {"Bad2", "S1", ".exportedmap"},
          new String[] {"Bad3", "S1", "../../etc/evil.exportedmap"},
          new String[] {"Bad4", "S1", "Map/../evil.exportedmap"},
          new String[] {"Bad5", "S1", "/etc/evil.exportedmap"},
          new String[] {"Bad6", "S1", "C:/evil.exportedmap"},
          new String[] {"Bad7", "S1", "Map\\evil.exportedmap"},
          new String[] {"Bad8", "S1", "Map/evil\0.exportedmap"},
          new String[] {"Bad9", "S1", "Map//evil.exportedmap"},
          new String[] {"", "S1", "Map/Valid.exportedmap"},
          new String[] {"   ", "S1", "Map/Valid.exportedmap"},
          new String[] {"Bad10", "", "Map/Valid.exportedmap"},
          new String[] {"Bad11", "   ", "Map/Valid.exportedmap"},
          new String[] {overlong, "S1", "Map/Valid.exportedmap"},
          new String[] {"Bad12", overlong, "Map/Valid.exportedmap"});
      int rowId = 10;
      for (String[] row : malicious) {
        insertRow(conn, rowId++, row[0], row[1], row[2], "false");
      }

      StagePreloadCache cache = StagePreloadCache.read(conn);
      check(cache.all().size() == 3, "非法路径或键值未被完全拦截: actual=" + cache.all().size());
      check(cache.diagnostics().rejectedInvalid() == malicious.size(), "非法记录拒绝计数不一致");
      check("Rg05_St03_06".equals(cache.get("Ep05Stage03", "Sector06").map()), "合法记录1读取失败");
      check("Rg05_St0B_01".equals(cache.get("Ep05Stage0B", "Sector01").map()), "合法记录2读取失败");
      check("Rg08_Adv02_0405".equals(cache.get("Rg08_Adv02", "Sector04").map()), "合法记录3读取失败");
    } finally {
      deleteSqliteFiles(dbPath);
    }
    System.out.println("L042_CASE_2_PATH_VALIDATION PASS");
  }

  private static void testSingleflightAndRetry() throws Exception {
    expectIllegalArgument(() -> StagePreloadCache.get(null), "get(null) 必须抛出 IllegalArgumentException");
    testConcurrentSingleflightOnSameDb();
    testRealDatabaseConcurrentGetAndRetry();
    testDistinctDatabasesDoNotBlockEachOther();
    System.out.println("L042_CASE_3_SINGLEFLIGHT_RETRY PASS");
  }

  private static void testConcurrentSingleflightOnSameDb() throws Exception {
    Path dbPath = Files.createTempFile("l042-sf-", ".db");
    try (Database db = new Database(dbPath.toString())) {
      seedSingleSector(db, "StageSF", "Sector01", "Map/SfMap.exportedmap");
      var loadCount = new AtomicInteger();
      var insideLoader = new CountDownLatch(1);
      var releaseLoader = new CountDownLatch(1);
      var startGate = new CountDownLatch(1);

      try (ExecutorService pool = Executors.newFixedThreadPool(CONCURRENT_THREADS)) {
        List<Future<StagePreloadCache>> futures = new ArrayList<>(CONCURRENT_THREADS);
        for (int i = 0; i < CONCURRENT_THREADS; i++) {
          futures.add(pool.submit(() -> {
            startGate.await();
            return StagePreloadCache.getOrLoad(db, target -> {
              loadCount.incrementAndGet();
              insideLoader.countDown();
              awaitQuietly(releaseLoader);
              return readFromDb(target);
            });
          }));
        }
        startGate.countDown();
        check(insideLoader.await(10, TimeUnit.SECONDS), "Singleflight 加载未触发");
        releaseLoader.countDown();
        assertAllSameInstance(futures);
      }
      check(loadCount.get() == 1, "百并发冷启动应仅回源加载 1 次: actual=" + loadCount.get());
    } finally {
      deleteSqliteFiles(dbPath);
    }
  }

  private static void testRealDatabaseConcurrentGetAndRetry() throws Exception {
    Path dbPath = Files.createTempFile("l042-real-retry-", ".db");
    try (Database db = new Database(dbPath.toString())) {
      createBrokenSchema(db);
      expectIllegalState(() -> StagePreloadCache.get(db), "损坏表结构时首次加载应抛异常");
      repairAndSeedSchema(db, "StageRetry", "Sector01", "Map/RetryMap.exportedmap");

      var startGate = new CountDownLatch(1);
      try (ExecutorService pool = Executors.newFixedThreadPool(CONCURRENT_THREADS)) {
        List<Future<StagePreloadCache>> futures = new ArrayList<>(CONCURRENT_THREADS);
        for (int i = 0; i < CONCURRENT_THREADS; i++) {
          futures.add(pool.submit(() -> {
            startGate.await();
            return StagePreloadCache.get(db);
          }));
        }
        startGate.countDown();
        StagePreloadCache shared = assertAllSameInstance(futures);
        check("RetryMap".equals(shared.get("StageRetry", "Sector01").map()), "重试后未加载到合法扇区");
      }
    } finally {
      deleteSqliteFiles(dbPath);
    }
  }

  private static void testDistinctDatabasesDoNotBlockEachOther() throws Exception {
    Path pathA = Files.createTempFile("l042-iso-a-", ".db");
    Path pathB = Files.createTempFile("l042-iso-b-", ".db");
    try (Database dbA = new Database(pathA.toString());
        Database dbB = new Database(pathB.toString())) {
      seedSingleSector(dbA, "StageA", "Sec1", "Map/MapA.exportedmap");
      seedSingleSector(dbB, "StageB", "Sec1", "Map/MapB.exportedmap");
      var enteredA = new CountDownLatch(1);
      var releaseA = new CountDownLatch(1);
      try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
        Future<StagePreloadCache> futureA = pool.submit(() ->
            StagePreloadCache.getOrLoad(dbA, target -> {
              enteredA.countDown();
              awaitQuietly(releaseA);
              return readFromDb(target);
            }));
        check(enteredA.await(10, TimeUnit.SECONDS), "dbA 未进入加载");
        StagePreloadCache cacheB = StagePreloadCache.get(dbB);
        check("MapB".equals(cacheB.get("StageB", "Sec1").map()), "dbB 不应被 dbA 阻塞");
        releaseA.countDown();
        check("MapA".equals(futureA.get(10, TimeUnit.SECONDS).get("StageA", "Sec1").map()), "dbA 加载结果错误");
      }
    } finally {
      deleteSqliteFiles(pathA);
      deleteSqliteFiles(pathB);
    }
  }

  private static void testNegativeCacheFlood() throws Exception {
    Path dbPath = Files.createTempFile("l042-neg-", ".db");
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath)) {
      createSchema(conn);
      insertRow(conn, 1, "Ep05Stage03", "Sector06", "Map/Rg05_St03_06.exportedmap", "false");
      insertRow(conn, 2, "Ep05Stage0B", "Sector01", "Map/Rg05_St0B_01.exportedmap", "true");
      insertRow(conn, 3, "Rg08_Adv02", "Sector04", "Map/Rg08_Adv02_0405.exportedmap", "false");
      StagePreloadCache cache = StagePreloadCache.read(conn);

      for (int i = 0; i < FORGED_QUERIES; i++) {
        check(cache.get("ForgedStage_" + i, "Sector01") == null, "伪造键不应命中");
      }
      check(cache.get("ForgedStage_" + (FORGED_QUERIES - 1), "Sector01") == null, "重复伪造键应走负缓存");
      check(cache.get(null, "Sector01") == null, "null 键应被查询预检拒绝");
      check(cache.get("   ", "Sector01") == null, "空白键应被查询预检拒绝");
      check(cache.get("S".repeat(StagePreloadCache.MAX_KEY_LENGTH + 5), "Sector01") == null, "超长键应被拒绝");
      check(cache.get("../evil", "Sector01") == null, "含斜杠键应被拒绝");

      for (int round = 0; round < 1_000; round++) {
        check("Rg05_St03_06".equals(cache.get("Ep05Stage03", "Sector06").map()), "热点1命中率跌落");
        check("Rg05_St0B_01".equals(cache.get("Ep05Stage0B", "Sector01").map()), "热点2命中率跌落");
        check("Rg08_Adv02_0405".equals(cache.get("Rg08_Adv02", "Sector04").map()), "热点3命中率跌落");
      }

      var diag = cache.diagnostics();
      check(diag.negativeCacheSize() <= StagePreloadCache.MAX_NEGATIVE_ENTRIES, "负缓存超过硬上限");
      check(diag.negativeMisses() >= FORGED_QUERIES, "负查询计数异常");
      check(diag.negativeHits() >= 1, "重复负查询未命中负缓存窗口");
      check(diag.invalidQueries() == 4, "非法查询预检计数异常: " + diag.invalidQueries());
      check(diag.positiveHits() == 3_000, "热点正查询命中次数异常: " + diag.positiveHits());
    } finally {
      deleteSqliteFiles(dbPath);
    }
    System.out.println("L042_CASE_4_NEGATIVE_CACHE_FLOOD PASS");
  }

  private static StagePreloadCache assertAllSameInstance(List<Future<StagePreloadCache>> futures)
      throws Exception {
    StagePreloadCache first = null;
    for (Future<StagePreloadCache> future : futures) {
      StagePreloadCache current = future.get(15, TimeUnit.SECONDS);
      check(current != null, "并发获取缓存返回 null");
      if (first == null) {
        first = current;
      } else {
        check(current == first, "同 Database 并发请求未共享同一缓存实例");
      }
    }
    return first;
  }

  private static StagePreloadCache readFromDb(Database db) {
    try (Connection conn = db.open()) {
      return StagePreloadCache.read(conn);
    } catch (SQLException failure) {
      throw new IllegalStateException(failure);
    }
  }

  private static void createSchema(Connection conn) throws SQLException {
    try (var sql = conn.createStatement()) {
      sql.execute("CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT)");
      sql.execute("CREATE TABLE Sector(row_id INTEGER PRIMARY KEY,_parent_table TEXT,"
          + "_parent_row_id TEXT,Id TEXT,SectorPath TEXT,IsBossSector TEXT)");
    }
  }

  private static void createBrokenSchema(Database db) throws SQLException {
    try (Connection conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT)");
      sql.execute("CREATE TABLE Sector(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,Id TEXT)");
    }
  }

  private static void repairAndSeedSchema(Database db, String stage, String sector, String path)
      throws SQLException {
    try (Connection conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("DROP TABLE Sector");
      sql.execute("CREATE TABLE Sector(row_id INTEGER PRIMARY KEY,_parent_table TEXT,"
          + "_parent_row_id TEXT,Id TEXT,SectorPath TEXT,IsBossSector TEXT)");
      insertRow(conn, 1, stage, sector, path, "false");
    }
  }

  private static void seedSingleSector(Database db, String stage, String sector, String path)
      throws SQLException {
    try (Connection conn = db.open()) {
      createSchema(conn);
      insertRow(conn, 1, stage, sector, path, "false");
    }
  }

  private static void populateSyntheticSectors(Connection conn, int total) throws SQLException {
    conn.setAutoCommit(false);
    try (PreparedStatement stageStmt = conn.prepareStatement("INSERT INTO StageInfo VALUES(?,?)");
        PreparedStatement sectorStmt = conn.prepareStatement(
            "INSERT INTO Sector VALUES(?,'StageInfo',?,?,?,'false')")) {
      for (int i = 1; i <= total; i++) {
        String stageId = String.format("Stage%05d", i);
        stageStmt.setInt(1, i);
        stageStmt.setString(2, stageId);
        stageStmt.addBatch();
        sectorStmt.setInt(1, i);
        sectorStmt.setString(2, Integer.toString(i));
        sectorStmt.setString(3, "Sector01");
        sectorStmt.setString(4, "Map/Synth_" + i + ".exportedmap");
        sectorStmt.addBatch();
      }
      stageStmt.executeBatch();
      sectorStmt.executeBatch();
      conn.commit();
    } finally {
      conn.setAutoCommit(true);
    }
  }

  private static void insertRow(
      Connection conn, int rowId, String stage, String sector, String path, String boss)
      throws SQLException {
    try (PreparedStatement stageStmt = conn.prepareStatement("INSERT INTO StageInfo VALUES(?,?)");
        PreparedStatement sectorStmt = conn.prepareStatement(
            "INSERT INTO Sector VALUES(?,'StageInfo',?,?,?,?)")) {
      stageStmt.setInt(1, rowId);
      stageStmt.setString(2, stage);
      stageStmt.executeUpdate();
      sectorStmt.setInt(1, rowId);
      sectorStmt.setString(2, Integer.toString(rowId));
      sectorStmt.setString(3, sector);
      sectorStmt.setString(4, path);
      sectorStmt.setString(5, boss);
      sectorStmt.executeUpdate();
    }
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      if (!latch.await(15, TimeUnit.SECONDS)) {
        throw new IllegalStateException("latch wait timed out");
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(interrupted);
    }
  }

  private static void expectIllegalArgument(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError(message);
  }

  private static void expectIllegalState(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      return;
    }
    throw new AssertionError(message);
  }

  private static void deleteSqliteFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath.toString() + "-wal"));
    Files.deleteIfExists(Path.of(dbPath.toString() + "-shm"));
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
