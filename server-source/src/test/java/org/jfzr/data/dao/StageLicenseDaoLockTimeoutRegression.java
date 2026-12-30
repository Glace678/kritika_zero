/* 【模块职责】无头回归验证 StageLicenseDao 读写分离无写锁阻塞与 5 秒忙等写事务对抗。
 * 【上游入口与下游输出】使用独立临时 SQLite（WAL）直接驱动 StageLicenseDao.refresh/allowed/recordClear。
 * 【线程模型与不变量】外部独立连接显式持有 BEGIN IMMEDIATE 写锁模拟并发竞争，结束后清理临时目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持短时写锁等待、持久写锁只读无阻塞、并发双检幂等与异常契约完整。
 */

package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;

public final class StageLicenseDaoLockTimeoutRegression {
  private static final String STAGE_A = "LockStageA";
  private static final String STAGE_B = "LockStageB";

  private StageLicenseDaoLockTimeoutRegression() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("stage-license-lock-timeout-");
    Path dbPath = root.resolve("test.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedDb(db);
      StageLicenseDao dao = new StageLicenseDao(db);

      verifyRecordClearWaitsForShortWriteLock(dbPath, db, dao);
      verifyRefreshGrantWaitsForShortWriteLock(dbPath, db, dao);
      verifyReadOnlyRefreshAndAllowedDoNotAcquireWriteLock(dbPath, dao);
      verifyConcurrentRefreshGrantIsIdempotent(db, dao);
      verifyRecordClearValidationAndIdempotency(dao);

      System.out.println("PASS StageLicenseDaoLockTimeoutRegression all 5 scenarios verified");
    } finally {
      deleteRecursively(root);
    }
  }

  private static void verifyRecordClearWaitsForShortWriteLock(
      Path dbPath, Database db, StageLicenseDao dao) throws Exception {
    // Character 1 already holds NORMAL on LockStageA; clearing NORMAL unlocks CHALLENGE.
    CountDownLatch lockHeld = new CountDownLatch(1);
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<Void> holder = pool.submit(() -> {
        holdWriteLock(dbPath, lockHeld, 300L);
        return null;
      });
      require(lockHeld.await(5, TimeUnit.SECONDS), "external write lock should start");

      long startMs = System.currentTimeMillis();
      boolean recorded = dao.recordClear(1L, "run-lock-1", STAGE_A, "NORMAL");
      long elapsedMs = System.currentTimeMillis() - startMs;
      holder.get(5, TimeUnit.SECONDS);

      require(recorded, "recordClear must succeed after waiting for 300ms write lock");
      require(elapsedMs >= 200L && elapsedMs < 4500L,
          "recordClear should wait for lock release within 5s window, elapsedMs=" + elapsedMs);
      require(dao.hasStageClear(1L, STAGE_A), "character_stage_clear row must be persisted");
      require(hasLicenseRow(db, 1L, STAGE_A, "CHALLENGE"),
          "next difficulty CHALLENGE must be unlocked after recordClear");
    } finally {
      pool.shutdownNow();
    }
  }

  private static void verifyRefreshGrantWaitsForShortWriteLock(
      Path dbPath, Database db, StageLicenseDao dao) throws Exception {
    // Character 2 has no rows in character_stage_license yet, so refresh must upgrade to WriteTxn.
    require(!hasLicenseRow(db, 2L, STAGE_A, "NORMAL"), "precondition: char 2 has no license yet");
    CountDownLatch lockHeld = new CountDownLatch(1);
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<Void> holder = pool.submit(() -> {
        holdWriteLock(dbPath, lockHeld, 300L);
        return null;
      });
      require(lockHeld.await(5, TimeUnit.SECONDS), "external write lock should start for refresh");

      long startMs = System.currentTimeMillis();
      List<StageLicenseDao.License> granted = dao.refresh(2L);
      long elapsedMs = System.currentTimeMillis() - startMs;
      holder.get(5, TimeUnit.SECONDS);

      require(elapsedMs >= 200L && elapsedMs < 4500L,
          "refresh upgrade should wait for lock release within 5s window, elapsedMs=" + elapsedMs);
      require(granted.stream().anyMatch(l -> STAGE_A.equals(l.stageId()) && "NORMAL".equals(l.difficulty())),
          "refresh must grant missing default license LockStageA/NORMAL");
      require(hasLicenseRow(db, 2L, STAGE_A, "NORMAL"),
          "granted license must be persisted in character_stage_license");
    } finally {
      pool.shutdownNow();
    }
  }

  private static void verifyReadOnlyRefreshAndAllowedDoNotAcquireWriteLock(
      Path dbPath, StageLicenseDao dao) throws Exception {
    // Character 2 now has all candidate licenses. Hold an external BEGIN IMMEDIATE lock for the
    // entire duration of refresh() and allowed() calls; read-only path must return immediately.
    try (Connection external = openRawConnection(dbPath);
        Statement stmt = external.createStatement()) {
      stmt.execute("BEGIN IMMEDIATE");
      try {
        long startMs = System.currentTimeMillis();
        List<StageLicenseDao.License> licenses = dao.refresh(2L);
        boolean normalAllowed = dao.allowed(2L, STAGE_A, "NORMAL");
        boolean challengeAllowed = dao.allowed(2L, STAGE_A, "CHALLENGE");
        List<StageLicenseDao.License> missingChar = dao.refresh(9999L);
        long elapsedMs = System.currentTimeMillis() - startMs;

        require(elapsedMs < 1500L,
            "read-only refresh/allowed must not block on external write lock, elapsedMs=" + elapsedMs);
        require(licenses.size() == 1 && STAGE_A.equals(licenses.get(0).stageId()),
            "read-only refresh must return complete existing licenses");
        require(normalAllowed, "allowed must return true for owned NORMAL difficulty under write lock");
        require(!challengeAllowed, "allowed must return false for unowned CHALLENGE under write lock");
        require(missingChar.isEmpty(), "refresh for missing character must return empty list under write lock");
      } finally {
        stmt.execute("ROLLBACK");
      }
    }
  }

  private static void verifyConcurrentRefreshGrantIsIdempotent(
      Database db, StageLicenseDao dao) throws Exception {
    // Character 3 has no licenses yet; trigger two concurrent refresh() calls to test double-check.
    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch go = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<List<StageLicenseDao.License>> first = pool.submit(() -> {
        ready.countDown();
        go.await(5, TimeUnit.SECONDS);
        return dao.refresh(3L);
      });
      Future<List<StageLicenseDao.License>> second = pool.submit(() -> {
        ready.countDown();
        go.await(5, TimeUnit.SECONDS);
        return dao.refresh(3L);
      });
      require(ready.await(5, TimeUnit.SECONDS), "both worker threads should be ready");
      go.countDown();

      List<StageLicenseDao.License> r1 = first.get(5, TimeUnit.SECONDS);
      List<StageLicenseDao.License> r2 = second.get(5, TimeUnit.SECONDS);
      require(r1.size() == 1 && r2.size() == 1, "both concurrent refreshes must return 1 license");
      require(r1.get(0).oid() == r2.get(0).oid(),
          "concurrent refresh double-check must converge to same persisted oid");
      require(countLicenseRows(db, 3L) == 1L, "character 3 must have exactly 1 license row");
    } finally {
      pool.shutdownNow();
    }
  }

  private static void verifyRecordClearValidationAndIdempotency(StageLicenseDao dao) {
    // Replaying the same run returns false (UNCHANGED).
    require(!dao.recordClear(1L, "run-lock-1", STAGE_A, "NORMAL"),
        "duplicate runId recordClear must return false");

    // Unconfigured stage/difficulty still fails with IllegalArgumentException cause.
    boolean threwUnconfigured = false;
    try {
      dao.recordClear(1L, "run-unconfigured-1", STAGE_B, "MYTHIC");
    } catch (IllegalStateException expected) {
      threwUnconfigured = expected.getCause() instanceof IllegalArgumentException;
    }
    require(threwUnconfigured,
        "UNCONFIGURED recordClear must fail with IllegalArgumentException cause");
  }

  private static void holdWriteLock(Path dbPath, CountDownLatch lockHeld, long holdMs)
      throws Exception {
    try (Connection conn = openRawConnection(dbPath);
        Statement stmt = conn.createStatement()) {
      stmt.execute("BEGIN IMMEDIATE");
      lockHeld.countDown();
      Thread.sleep(holdMs);
      stmt.execute("ROLLBACK");
    }
  }

  private static Connection openRawConnection(Path dbPath) throws Exception {
    return DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
  }

  private static void seedDb(Database db) throws Exception {
    db.applySchema();
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      s.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT,"
          + " StageType TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT,"
          + " EnterLevelRange TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY,"
          + " wire_value INTEGER, evidence TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT,"
          + " PRIMARY KEY(stage_id, difficulty))");
      s.execute("CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT,"
          + " difficulty TEXT, source TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS quest_stage_license_reward(stage_id TEXT, difficulty TEXT,"
          + " quest_id TEXT, event TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest_history(character_id INTEGER, quest_id TEXT)");
      s.execute("CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER, quest_id TEXT,"
          + " state TEXT, PRIMARY KEY(character_id, quest_id))");
      s.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT,"
          + " difficulty TEXT, oid INTEGER, license_type INTEGER, source TEXT,"
          + " PRIMARY KEY(character_id, stage_id, difficulty))");
      s.execute("CREATE TABLE IF NOT EXISTS character_stage_clear(character_id INTEGER NOT NULL,"
          + " run_id TEXT NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL,"
          + " next_difficulty TEXT, cleared_at TEXT DEFAULT CURRENT_TIMESTAMP,"
          + " PRIMARY KEY(character_id, run_id))");

      s.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('stage_license.level_unlock','false')");
      s.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1,'test'),('CHALLENGE',2,'test')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(1,'LockStageA','STAGE','1','false','1-10')");
      s.execute("INSERT OR IGNORE INTO StageInfo VALUES(2,'LockStageB','STAGE','1','false','1-10')");
      s.execute("INSERT OR IGNORE INTO stage_difficulty_rule VALUES('LockStageA','NORMAL'),('LockStageA','CHALLENGE')");
      s.execute("INSERT OR IGNORE INTO ClassInfo VALUES(1,'WARRIOR','1')");
      s.execute("INSERT OR IGNORE INTO stage_default_license VALUES('WARRIOR','LockStageA','NORMAL','STARTER')");
      s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point) VALUES(1,'lockUser','x',0)");
      s.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold)"
          + " VALUES(1,1,0,'Hero1',1,10,0,0),(2,1,1,'Hero2',1,10,0,0),(3,1,2,'Hero3',1,10,0,0)");
      s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'LockStageA','NORMAL',1,0,'TEST')");
    }
  }

  private static boolean hasLicenseRow(Database db, long charId, String stageId, String difficulty)
      throws Exception {
    try (Connection c = db.open();
        var ps = c.prepareStatement(
            "SELECT 1 FROM character_stage_license WHERE character_id=? AND stage_id=? AND difficulty=?")) {
      ps.setLong(1, charId);
      ps.setString(2, stageId);
      ps.setString(3, difficulty);
      try (var rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static long countLicenseRows(Database db, long charId) throws Exception {
    try (Connection c = db.open();
        var ps = c.prepareStatement(
            "SELECT count(*) FROM character_stage_license WHERE character_id=?")) {
      ps.setLong(1, charId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void deleteRecursively(Path root) {
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort temp cleanup in test teardown.
        }
      });
    } catch (Exception ignored) {
      // Best-effort temp cleanup in test teardown.
    }
  }
}
