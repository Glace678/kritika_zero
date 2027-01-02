// 【模块职责】确定性复现并验证 L011SoulBonusCache 的单连接只读快照隔离、纪元条件回填与容量上限保护。
// 【上下游】驱动 L011SoulBonusCache、L011SoulPassiveBonusEngine 与 L011SoulEquipSetStore，验证并发强化与慢读不毒化/不覆写缓存。
// 【线程模型与不变量】使用 CountDownLatch 精确编排多线程交错；不触碰生产库，结束后清理临时目录与缓存。
// 【安全修改指南】先执行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py，再编译运行本测试类。
package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.expansion.l011.L011SoulBonusCache;
import org.jfzr.expansion.l011.L011SoulEquipSetStore;
import org.jfzr.expansion.l011.L011SoulPassiveBonusEngine;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.WriteTxn;

public final class L011SoulBonusCacheSnapshotEpochTest {
  private static final long OWNER_ID = 101L;
  private static final long SOUL_OID = 1001L;
  private static final double EPS = 1e-9;

  private static int assertions;

  private L011SoulBonusCacheSnapshotEpochTest() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  private static void checkApprox(double actual, double expected, String message) {
    if (Math.abs(actual - expected) > EPS) {
      throw new AssertionError(
          "FAIL: " + message + " (expected=" + expected + ", actual=" + actual + ")");
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l011-cache-snapshot-epoch-test-");
    try {
      String dbPath = tmpDir.resolve("l011-cache.db").toString();
      SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 1, 0);
      try (Database db = new Database(dbPath, solo)) {
        seedFixture(db);
        L011SoulPassiveBonusEngine.setEnabled(true);
        testTornSnapshotDoesNotPoisonCache(db);
        testSlowReadDoesNotClobberAfterInvalidate(db);
        testSlowReadDoesNotClobberAfterInvalidateAll(db);
        testBoundedCacheAndEpochCapacity(db);
      }
      testReadOnlySnapshotDatabase(Path.of(dbPath), solo);
      System.out.println("PASS L011SoulBonusCacheSnapshotEpochTest assertions=" + assertions);
    } finally {
      L011SoulPassiveBonusEngine.setEnabled(true);
      L011SoulBonusCache.invalidateAll();
      deleteRecursive(tmpDir);
    }
  }

  private static void testTornSnapshotDoesNotPoisonCache(Database db) throws Exception {
    resetSoulLevel(db, 0);
    L011SoulBonusCache.invalidateAll();

    CountDownLatch enteredSupplier = new CountDownLatch(1);
    CountDownLatch writerCommitted = new CountDownLatch(1);
    AtomicReference<Map<String, Double>> readerResult = new AtomicReference<>();
    AtomicReference<Throwable> readerError = new AtomicReference<>();

    Thread reader =
        new Thread(
            () -> {
              try {
                Map<String, Double> res =
                    L011SoulBonusCache.getOrCompute(
                        db,
                        OWNER_ID,
                        (conn, owner, page) -> {
                          enteredSupplier.countDown();
                          awaitLatch(writerCommitted, "writerCommitted");
                          int lvl = readSoulLevel(conn, owner, SOUL_OID);
                          double atk = 320.0 * L011SoulPassiveBonusEngine.enhanceMultiplier(lvl);
                          return Map.of("AttackPower", atk);
                        });
                readerResult.set(res);
              } catch (Throwable ex) {
                readerError.set(ex);
              }
            },
            "l011-toctou-reader");
    reader.start();

    awaitLatch(enteredSupplier, "enteredSupplier");
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      execSql(conn, "UPDATE p9_souls SET lvl=15 WHERE owner=101 AND oid=1001");
      tx.commit();
    }
    writerCommitted.countDown();
    reader.join(5000);
    check(!reader.isAlive(), "TOCTOU reader thread must finish");
    check(readerError.get() == null, "TOCTOU reader must not fail: " + readerError.get());

    double readerAtk = readerResult.get().getOrDefault("AttackPower", 0.0);
    checkApprox(
        readerAtk, 320.0, "supplier inside ReadSnapshot must see lvl=0 (320.0), not torn lvl=15");

    Map<String, Double> liveLvl15 = L011SoulPassiveBonusEngine.bonuses(db, OWNER_ID);
    checkApprox(
        liveLvl15.getOrDefault("AttackPower", 0.0),
        800.0,
        "subsequent read at lvl=15 must return 800.0");

    // Roll back DB to lvl=0 without invalidate: if old VersionKey had been poisoned with 800.0,
    // this would hit the poisoned entry and return 800.0 instead of 320.0.
    resetSoulLevel(db, 0);
    Map<String, Double> afterRevert = L011SoulPassiveBonusEngine.bonuses(db, OWNER_ID);
    boolean cachePoisoned = Math.abs(afterRevert.getOrDefault("AttackPower", 0.0) - 320.0) > EPS;
    check(!cachePoisoned, "CACHE_POISONED=false: old VersionKey must never bind to 800.0");
  }

  private static void testSlowReadDoesNotClobberAfterInvalidate(Database db) throws Exception {
    resetSoulLevel(db, 0);
    L011SoulBonusCache.invalidateAll();

    CountDownLatch slowReaderEntered = new CountDownLatch(1);
    CountDownLatch releaseSlowReader = new CountDownLatch(1);
    AtomicReference<Map<String, Double>> slowResult = new AtomicReference<>();
    AtomicReference<Throwable> slowError = new AtomicReference<>();

    Thread slowReader =
        new Thread(
            () -> {
              try {
                Map<String, Double> res =
                    L011SoulBonusCache.getOrCompute(
                        db,
                        OWNER_ID,
                        (conn, owner, page) -> {
                          int lvl = readSoulLevel(conn, owner, SOUL_OID);
                          slowReaderEntered.countDown();
                          awaitLatch(releaseSlowReader, "releaseSlowReader");
                          double atk = 320.0 * L011SoulPassiveBonusEngine.enhanceMultiplier(lvl);
                          return Map.of("AttackPower", atk);
                        });
                slowResult.set(res);
              } catch (Throwable ex) {
                slowError.set(ex);
              }
            },
            "l011-slow-reader");
    slowReader.start();

    awaitLatch(slowReaderEntered, "slowReaderEntered");
    int nextLevel = L011SoulEquipSetStore.enhanceSoul(db, OWNER_ID, SOUL_OID, 15);
    check(nextLevel == 15, "enhanceSoul must advance soul to lvl=15");

    Map<String, Double> freshBonuses = L011SoulPassiveBonusEngine.bonuses(db, OWNER_ID);
    checkApprox(
        freshBonuses.getOrDefault("AttackPower", 0.0),
        800.0,
        "fresh read after enhance must return 800.0");

    releaseSlowReader.countDown();
    slowReader.join(5000);
    check(!slowReader.isAlive(), "slow reader thread must finish");
    check(slowError.get() == null, "slow reader must not fail: " + slowError.get());
    checkApprox(
        slowResult.get().getOrDefault("AttackPower", 0.0),
        320.0,
        "slow reader returns its own snapshot value 320.0");

    long hitsBefore = L011SoulBonusCache.hits();
    long missesBefore = L011SoulBonusCache.misses();
    Map<String, Double> verifyFresh = L011SoulPassiveBonusEngine.bonuses(db, OWNER_ID);
    boolean freshClobbered =
        L011SoulBonusCache.hits() != hitsBefore + 1
            || L011SoulBonusCache.misses() != missesBefore
            || Math.abs(verifyFresh.getOrDefault("AttackPower", 0.0) - 800.0) > EPS;
    check(
        !freshClobbered,
        "FRESH_CACHE_CLOBBERED=false: slow reader must not clobber post-invalidate cache entry");
  }

  private static void testSlowReadDoesNotClobberAfterInvalidateAll(Database db) throws Exception {
    resetSoulLevel(db, 0);
    L011SoulBonusCache.invalidateAll();

    CountDownLatch slowReaderEntered = new CountDownLatch(1);
    CountDownLatch releaseSlowReader = new CountDownLatch(1);
    AtomicReference<Throwable> slowError = new AtomicReference<>();

    Thread slowReader =
        new Thread(
            () -> {
              try {
                L011SoulBonusCache.getOrCompute(
                    db,
                    OWNER_ID,
                    (conn, owner, page) -> {
                      slowReaderEntered.countDown();
                      awaitLatch(releaseSlowReader, "releaseSlowReader");
                      return Map.of("AttackPower", 320.0);
                    });
              } catch (Throwable ex) {
                slowError.set(ex);
              }
            },
            "l011-slow-reader-all");
    slowReader.start();

    awaitLatch(slowReaderEntered, "slowReaderEntered");
    resetSoulLevel(db, 15);
    L011SoulBonusCache.invalidateAll();

    Map<String, Double> fresh = L011SoulPassiveBonusEngine.bonuses(db, OWNER_ID);
    checkApprox(fresh.getOrDefault("AttackPower", 0.0), 800.0, "post-invalidateAll fresh 800.0");

    releaseSlowReader.countDown();
    slowReader.join(5000);
    check(!slowReader.isAlive(), "slow reader (invalidateAll) must finish");
    check(slowError.get() == null, "slow reader (invalidateAll) must not fail");

    long hitsBefore = L011SoulBonusCache.hits();
    long missesBefore = L011SoulBonusCache.misses();
    Map<String, Double> verify = L011SoulPassiveBonusEngine.bonuses(db, OWNER_ID);
    check(L011SoulBonusCache.hits() == hitsBefore + 1, "post-invalidateAll entry must remain hit");
    check(L011SoulBonusCache.misses() == missesBefore, "post-invalidateAll entry must not miss");
    checkApprox(verify.getOrDefault("AttackPower", 0.0), 800.0, "post-invalidateAll value intact");
  }

  private static void testBoundedCacheAndEpochCapacity(Database db) {
    L011SoulBonusCache.invalidateAll();
    int totalOwners = L011SoulBonusCache.MAX_CACHE_ENTRIES + 256;
    for (int i = 1; i <= totalOwners; i++) {
      long owner = 10_000L + i;
      L011SoulBonusCache.invalidate(owner);
      L011SoulBonusCache.getOrCompute(db, owner, (conn, id, page) -> Map.of("AttackPower", 1.0));
    }
    check(
        L011SoulBonusCache.size() <= L011SoulBonusCache.MAX_CACHE_ENTRIES,
        "CACHE size must stay <= MAX_CACHE_ENTRIES, got=" + L011SoulBonusCache.size());
    check(
        L011SoulBonusCache.epochSize() <= L011SoulBonusCache.MAX_CACHE_ENTRIES,
        "OWNER_EPOCHS size must stay <= MAX_CACHE_ENTRIES, got=" + L011SoulBonusCache.epochSize());

    for (int i = 1; i <= totalOwners; i++) {
      L011SoulBonusCache.invalidate(20_000L + i);
    }
    check(
        L011SoulBonusCache.epochSize() <= L011SoulBonusCache.MAX_CACHE_ENTRIES,
        "OWNER_EPOCHS size after bulk invalidate must stay <= MAX_CACHE_ENTRIES, got="
            + L011SoulBonusCache.epochSize());
  }

  private static void testReadOnlySnapshotDatabase(Path dbPath, SoloBalance solo) {
    L011SoulBonusCache.invalidateAll();
    try (Database roDb = Database.readOnlySnapshot(dbPath, solo)) {
      Map<String, Double> bonuses = L011SoulPassiveBonusEngine.bonuses(roDb, OWNER_ID);
      checkApprox(
          bonuses.getOrDefault("AttackPower", 0.0),
          800.0,
          "readOnlySnapshot database must resolve bonuses without ReadOnlySqlGuard failure");
      L011SoulPassiveBonusEngine.Breakdown breakdown =
          L011SoulPassiveBonusEngine.computeBreakdown(roDb, OWNER_ID);
      checkApprox(
          breakdown.totalBonuses().getOrDefault("AttackPower", 0.0),
          800.0,
          "readOnlySnapshot computeBreakdown must succeed");
    }
  }

  private static void awaitLatch(CountDownLatch latch, String name) {
    try {
      if (!latch.await(5, TimeUnit.SECONDS)) {
        throw new AssertionError("Timed out waiting for latch: " + name);
      }
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted waiting for latch: " + name, ex);
    }
  }

  private static int readSoulLevel(Connection conn, long owner, long oid) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT lvl FROM p9_souls WHERE owner=? AND oid=?")) {
      ps.setLong(1, owner);
      ps.setLong(2, oid);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "soul row must exist for oid=" + oid);
        return rs.getInt(1);
      }
    }
  }

  private static void resetSoulLevel(Database db, int level) throws Exception {
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      execSql(conn, "UPDATE p9_souls SET lvl=" + level + " WHERE owner=101 AND oid=1001");
      tx.commit();
    }
  }

  private static void seedFixture(Database db) throws Exception {
    try (Connection conn = db.open()) {
      execSql(
          conn,
          "CREATE TABLE IF NOT EXISTS account(id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL)",
          "CREATE TABLE IF NOT EXISTS game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
              + " name TEXT UNIQUE NOT NULL, class_id INTEGER NOT NULL DEFAULT 1,"
              + " level INTEGER NOT NULL DEFAULT 60, gold INTEGER NOT NULL DEFAULT 10000)",
          "CREATE TABLE IF NOT EXISTS p3_status_revision(character_id INTEGER PRIMARY KEY, revision INTEGER NOT NULL DEFAULT 0)",
          "CREATE TABLE IF NOT EXISTS SoulInfo(Id TEXT PRIMARY KEY, Grade TEXT, SeriesKey TEXT, SetId TEXT)");
    }
    Phase9Endgame.install(db);
    L011SoulEquipSetStore.ensureSchema(db);
    try (Connection conn = db.open()) {
      execSql(
          conn,
          "INSERT INTO account(id,login) VALUES(1,'l011_cache_user')",
          "INSERT INTO game_character(id,account_id,name,class_id,level,gold) VALUES(101,1,'CacheTester',1,60,10000)",
          "INSERT OR REPLACE INTO p3_status_revision(character_id,revision) VALUES(101,1)",
          "INSERT INTO SoulInfo VALUES('SOUL_MYTH_FIRE','MYTH','SERIES_FIRE','SET_MYTH')",
          "INSERT INTO p9_souls(oid,owner,kind,identified,equipped,lvl)"
              + " VALUES(1001,101,'SOUL_MYTH_FIRE',1,0,0)");
    }
    L011SoulEquipSetStore.equipSoul(db, OWNER_ID, 0, 0, SOUL_OID, 2, 4);
  }

  private static void execSql(Connection conn, String... statements) throws Exception {
    try (Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    }
  }
}
