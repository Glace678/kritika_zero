// 【模块职责】压测 L013ScopedPassiveCache 在 16 线程交错读写、切角、版本失效与重启重算下的零串号与零偏差。
// 【上游入口与下游输出】构造隔离 SQLite 与最小 XML 图鉴目录，验证账号层/角色层分离、原子 CAS 拒绝陈旧写入与重启一致性。
// 【线程模型与不变量】16 线程并发无死锁、0 跨角色串号、0 重复累加、陈旧 epoch 写入被原子拒绝、重启重算偏差为 0.0。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py。
package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.expansion.l013.L013CrestProgressionService;
import org.jfzr.expansion.l013.L013ScopedPassiveCache;
import org.jfzr.expansion.l013.L013ScopedPassiveCache.AccountLayerStamp;
import org.jfzr.expansion.l013.L013ScopedPassiveCache.CacheMetrics;
import org.jfzr.expansion.l013.L013ScopedPassiveCache.CharacterLayerStamp;
import org.jfzr.expansion.l013.L013ScopedPassiveCache.ScopedBonusSnapshot;
import org.jfzr.feature.CollectionPassiveService;

public final class L013PassiveCacheIsolationTest {
  private static final int THREAD_COUNT = 16;
  private static final int ITERATIONS_PER_THREAD = 200;
  private static final double EPSILON = 0.0;
  private static int assertions;

  private L013PassiveCacheIsolationTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l013-passive-cache-");
    try {
      Path resourceDir = prepareCatalogs(tempDir.resolve("resources"));
      Path dbPath = tempDir.resolve("l013_cache.db");
      SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
      try (Database db = new Database(dbPath.toString(), solo)) {
        seedDatabase(db);
        L013ScopedPassiveCache cache = new L013ScopedPassiveCache();
        verifyCasRejectsStaleSnapshots(db, resourceDir, cache);
        verifySixteenThreadIsolationStress(db, resourceDir.toString(), cache);
        verifySwitchAndRestartZeroDrift(db, resourceDir.toString(), cache);
      }
      System.out.println("PASS L013PassiveCacheIsolationTest (" + assertions + " assertions)");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void verifyCasRejectsStaleSnapshots(
      Database db, Path resourceDir, L013ScopedPassiveCache cache) {
    Path dbFile = db.file().toAbsolutePath().normalize();
    Path rootPath = resourceDir.toAbsolutePath().normalize();

    long staleAccountEpoch = cache.accountEpoch(1L);
    long freshAccountEpoch = cache.onCollectionChanged(1L);
    check(freshAccountEpoch > staleAccountEpoch, "accountEpoch monotonically increased");

    AccountLayerStamp staleAccountStamp =
        new AccountLayerStamp(dbFile, rootPath, 1L, staleAccountEpoch, 111L);
    boolean staleAccountCommitted =
        cache.commitAccountSnapshot(staleAccountStamp, Map.of("Power", 9999.0));
    check(!staleAccountCommitted, "stale account snapshot rejected by CAS");

    long staleCharEpoch = cache.characterEpoch(1L, 102L);
    long freshCharEpoch = cache.onCharacterCrestChanged(1L, 102L);
    check(freshCharEpoch > staleCharEpoch, "charEpoch monotonically increased");

    CharacterLayerStamp staleCharStamp =
        new CharacterLayerStamp(dbFile, rootPath, 1L, 102L, staleCharEpoch, 222L);
    boolean staleCharCommitted =
        cache.commitCharacterSnapshot(
            staleCharStamp, Map.of(L013ScopedPassiveCache.STAT_CREST_ENHANCE_POWER, 8888.0));
    check(!staleCharCommitted, "stale character snapshot rejected by CAS");

    CacheMetrics metrics = cache.metrics();
    check(metrics.staleWritesRejected() >= 2, "staleWritesRejected recorded both rejections");

    ScopedBonusSnapshot altSnap = cache.resolveSnapshot(db, resourceDir.toString(), 102L);
    check(!altSnap.merged().containsKey(L013ScopedPassiveCache.STAT_CREST_ENHANCE_POWER),
        "rejected stale character snapshot did not leak into alt char 102");
    check(Double.compare(altSnap.merged().getOrDefault("Power", 0.0), 4.5) == 0,
        "rejected stale account snapshot did not overwrite Power=4.5");
  }

  private static void verifySixteenThreadIsolationStress(
      Database db, String resourceRoot, L013ScopedPassiveCache cache) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREAD_COUNT);
    CountDownLatch startGate = new CountDownLatch(1);
    AtomicInteger crossRoleLeaks = new AtomicInteger();
    AtomicInteger duplicateAccumulations = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>();

    for (int i = 0; i < THREAD_COUNT; i++) {
      final int workerId = i;
      futures.add(
          pool.submit(
              () -> {
                awaitLatch(startGate);
                runWorkerLoop(
                    workerId, db, resourceRoot, cache, crossRoleLeaks, duplicateAccumulations);
              }));
    }
    startGate.countDown();
    for (Future<?> future : futures) {
      future.get(30, TimeUnit.SECONDS);
    }
    pool.shutdown();
    check(pool.awaitTermination(10, TimeUnit.SECONDS), "16-thread stress pool terminated cleanly");
    check(crossRoleLeaks.get() == 0, "zero cross-role passive leaks under 16-thread churn");
    check(duplicateAccumulations.get() == 0, "zero duplicate bonus accumulation under concurrency");
  }

  private static void runWorkerLoop(
      int workerId,
      Database db,
      String resourceRoot,
      L013ScopedPassiveCache cache,
      AtomicInteger crossRoleLeaks,
      AtomicInteger duplicateAccumulations) {
    for (int iter = 0; iter < ITERATIONS_PER_THREAD; iter++) {
      if (workerId < 8) {
        verifyAltSnapshotUnderLoad(db, resourceRoot, cache, crossRoleLeaks, duplicateAccumulations);
      } else if (workerId < 12) {
        verifyMainSnapshotUnderLoad(db, resourceRoot, cache, duplicateAccumulations);
      } else if (workerId < 14) {
        cache.onCharacterSwitch(1L, 101L, 102L);
        cache.onCharacterSwitch(1L, 102L, 101L);
        cache.onCharacterCrestChanged(1L, 101L);
      } else {
        cache.onCollectionChanged(1L);
        verifyOtherAccountSnapshotUnderLoad(db, resourceRoot, cache, crossRoleLeaks);
      }
    }
  }

  private static void verifyAltSnapshotUnderLoad(
      Database db,
      String resourceRoot,
      L013ScopedPassiveCache cache,
      AtomicInteger crossRoleLeaks,
      AtomicInteger duplicateAccumulations) {
    ScopedBonusSnapshot snap = cache.resolveSnapshot(db, resourceRoot, 102L);
    if (!snap.characterLayer().isEmpty()
        || snap.merged().containsKey(L013ScopedPassiveCache.STAT_CREST_ENHANCE_POWER)
        || snap.merged().containsKey(L013ScopedPassiveCache.STAT_CREST_GROWTH_POWER)) {
      crossRoleLeaks.incrementAndGet();
    }
    if (Double.compare(snap.merged().getOrDefault("Power", -1.0), 4.5) != 0
        || Double.compare(snap.merged().getOrDefault("Speed", -1.0), 0.25) != 0
        || snap.merged().size() != 2) {
      duplicateAccumulations.incrementAndGet();
    }
  }

  private static void verifyMainSnapshotUnderLoad(
      Database db,
      String resourceRoot,
      L013ScopedPassiveCache cache,
      AtomicInteger duplicateAccumulations) {
    ScopedBonusSnapshot snap = cache.resolveSnapshot(db, resourceRoot, 101L);
    if (Double.compare(snap.merged().getOrDefault("Power", -1.0), 4.5) != 0
        || Double.compare(snap.merged().getOrDefault("Speed", -1.0), 0.25) != 0
        || Double.compare(
                snap.merged().getOrDefault(L013ScopedPassiveCache.STAT_CREST_ENHANCE_POWER, -1.0),
                20.0)
            != 0
        || Double.compare(
                snap.merged().getOrDefault(L013ScopedPassiveCache.STAT_CREST_GROWTH_POWER, -1.0),
                9.0)
            != 0
        || snap.merged().size() != 4) {
      duplicateAccumulations.incrementAndGet();
    }
  }

  private static void verifyOtherAccountSnapshotUnderLoad(
      Database db,
      String resourceRoot,
      L013ScopedPassiveCache cache,
      AtomicInteger crossRoleLeaks) {
    ScopedBonusSnapshot snap = cache.resolveSnapshot(db, resourceRoot, 201L);
    if (!snap.merged().equals(Map.of("Power", 4.5)) || !snap.characterLayer().isEmpty()) {
      crossRoleLeaks.incrementAndGet();
    }
  }

  private static void verifySwitchAndRestartZeroDrift(
      Database db, String resourceRoot, L013ScopedPassiveCache liveCache) throws Exception {
    // 角色 102 新增自身强化/成长，再新增账号共享 TRANSFORM 图鉴，随后切角并模拟服务端重启
    L013CrestProgressionService.enhanceCrest(db, 102L, "north", 4, liveCache);
    L013CrestProgressionService.growCrest(db, 102L, "north", 0, 2, liveCache);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO p4_account_collection VALUES(1, 'TRANSFORM', 'Twin:One')");
    }
    liveCache.onCollectionChanged(1L);
    liveCache.onCharacterSwitch(1L, 102L, 101L);

    Map<String, Double> liveMain = liveCache.resolveMergedBonuses(db, resourceRoot, 101L);
    Map<String, Double> liveAlt = liveCache.resolveMergedBonuses(db, resourceRoot, 102L);
    check(Double.compare(liveMain.get("Power"), 6.0) == 0, "main sees updated account Power=6.0");
    check(Double.compare(liveAlt.get("Power"), 6.0) == 0, "alt sees updated account Power=6.0");
    check(Double.compare(liveAlt.get(L013ScopedPassiveCache.STAT_CREST_ENHANCE_POWER), 8.0) == 0,
        "alt enhance power = 8.0");
    check(Double.compare(liveAlt.get(L013ScopedPassiveCache.STAT_CREST_GROWTH_POWER), 3.0) == 0,
        "alt growth power = 3.0");
    check(Double.compare(liveMain.get(L013ScopedPassiveCache.STAT_CREST_ENHANCE_POWER), 8.0) == 0,
        "main enhance power synced to account value 8.0");
    check(Double.compare(liveMain.get(L013ScopedPassiveCache.STAT_CREST_GROWTH_POWER), 3.0) == 0,
        "main growth power synced to account value 3.0");

    // 模拟服务端重启：清空上游缓存并构造全新双层缓存实例重算
    CollectionPassiveService.invalidateAll();
    L013ScopedPassiveCache restartedCache = new L013ScopedPassiveCache();
    Map<String, Double> restartedMain = restartedCache.resolveMergedBonuses(db, resourceRoot, 101L);
    Map<String, Double> restartedAlt = restartedCache.resolveMergedBonuses(db, resourceRoot, 102L);
    assertZeroDrift(liveMain, restartedMain, "main char 101 restart recompute");
    assertZeroDrift(liveAlt, restartedAlt, "alt char 102 restart recompute");
  }

  private static void assertZeroDrift(
      Map<String, Double> expected, Map<String, Double> actual, String label) {
    check(expected.keySet().equals(actual.keySet()), label + " key sets match");
    for (Map.Entry<String, Double> entry : expected.entrySet()) {
      double delta = Math.abs(entry.getValue() - actual.get(entry.getKey()));
      check(delta <= EPSILON, label + " zero drift for " + entry.getKey() + ", delta=" + delta);
    }
  }

  private static Path prepareCatalogs(Path root) throws Exception {
    Path dbDir = Files.createDirectories(root.resolve("Common/Database"));
    String entry =
        """
        <allm><Collections><item><Id value="Twin:One"/>
        <RewardStatus><item><key value="Power"/><value value="%s"/></item></RewardStatus>
        </item></Collections></allm>""";
    String crestXml =
        """
        <allm><CrestCollectionInfo>
          <Crests>
            <item><key value="north"/><value/></item>
            <item><key value="south"/><value/></item>
          </Crests>
          <CollectionGroups><item><Collections><item>
            <Id value="axis"/><Crests><item value="south"/><item value="north"/></Crests>
          </item></Collections></item></CollectionGroups>
          <CollectionEffects><item>
            <Id value="axis"/><Crests><item value="north"/><item value="south"/></Crests>
            <Status><item><key value="Speed"/><value value="0.25"/></item></Status>
          </item></CollectionEffects>
        </CrestCollectionInfo></allm>""";
    Files.writeString(dbDir.resolve("PetCollectionInfo_CN.xml"), entry.formatted("4.5"));
    Files.writeString(dbDir.resolve("TransformCollectionInfo_CN.xml"), entry.formatted("1.5"));
    Files.writeString(dbDir.resolve("CrestCollectionInfo_CN.xml"), crestXml);
    return root;
  }

  private static void seedDatabase(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER)");
      st.execute("INSERT INTO game_character VALUES(101, 1), (102, 1), (201, 2)");
      st.execute("CREATE TABLE p4_account_collection("
          + "account_id INTEGER, category TEXT, collection_id TEXT,"
          + " PRIMARY KEY(account_id, category, collection_id))");
      st.execute("INSERT INTO p4_account_collection VALUES"
          + "(1, 'PET', 'Twin:One'), (1, 'CREST', 'north'), (1, 'CREST', 'south'),"
          + "(1, 'CREST', 'axis'), (2, 'PET', 'Twin:One')");
      st.execute("CREATE TABLE p9_traits(owner INTEGER, k TEXT, v INTEGER NOT NULL CHECK(v>=0),"
          + " PRIMARY KEY(owner, k))");
      // 角色 101 高阶进阶；角色 102 无进阶；账号 2 角色 201 即使存在孤立 trait 但账号未解锁也不应生效
      st.execute("INSERT INTO p9_traits VALUES"
          + "(101, 'crest:north', 1), (101, 'enhance:north', 10), (101, 'growth:north', 6),"
          + "(201, 'enhance:north', 99)");
    }
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Stress worker interrupted", interrupted);
    }
  }

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("L013PassiveCacheIsolationTest failed: " + label);
    }
    assertions++;
  }

  private static void deleteTree(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path p : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
