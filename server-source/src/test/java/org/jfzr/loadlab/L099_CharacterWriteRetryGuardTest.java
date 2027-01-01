/* 【模块职责】实弹回归验证 L099_CharacterWriteRetryGuard 在 SQLITE_BUSY 锁争用、约束冲突与预算耗尽下的行为契约。
 * 【上游入口与下游输出】在临时隔离 SQLite WAL 库上直接驱动 L099_CharacterWriteRetryGuard 并校验落盘结果与异常抛出。
 * 【线程模型与不变量】使用外部 JDBC 连接显式持有 BEGIN IMMEDIATE 写锁模拟竞争，测试结束后清理全部临时库文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整重试预算或错误分类规则时同步校验扩展错误码与锁恢复断言。
 */

package org.jfzr.loadlab;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.redteam.guards.L099_CharacterWriteRetryGuard;
import org.jfzr.redteam.guards.L099_CharacterWriteRetryGuard.RetryPolicy;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;

public final class L099_CharacterWriteRetryGuardTest {
  private L099_CharacterWriteRetryGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l099-char-write-guard-");
    Path dbPath = workDir.resolve("guard_verify.db");
    try {
      verifyErrorCodeClassification();
      try (Database db = new Database(dbPath.toString())) {
        db.applySchema();
        AccountDao accounts = new AccountDao(db);
        long account1 = accounts.findOrCreate("l099_user_1", "").id();
        long account2 = accounts.findOrCreate("l099_user_2", "").id();

        long createdId = verifyTransientBusyRecovery(db, dbPath, account1);
        verifyConstraintConflictsReturnNull(db, account1, account2);
        verifyPremiumSlotExpansionContract(db, account1, createdId);
        verifyPendingDeleteAndCaseInsensitiveNameContract(db, account1, account2);
        verifyUpdateGenderValidationContract(db);
        verifyBudgetExhaustionThrows(db, dbPath, account1, createdId);
      }
      verifyNonLockPersistenceFailureThrows(workDir);
      System.out.println(
          "L099_CHARACTER_WRITE_RETRY_GUARD_OK: classifier, transient-busy-create, transient-busy-gender, constraint-null-contract, premium-slot-expansion, pending-delete-name-contract, gender-validation-contract, budget-exhaustion-throw, non-lock-throw");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(workDir);
    }
  }

  private static void verifyErrorCodeClassification() {
    SQLException busyPrimary = new SQLException("busy", null, SQLiteErrorCode.SQLITE_BUSY.code);
    SQLException busySnapshot =
        new SQLException("busy snapshot", null, SQLiteErrorCode.SQLITE_BUSY_SNAPSHOT.code);
    SQLException lockedPrimary =
        new SQLException("locked", null, SQLiteErrorCode.SQLITE_LOCKED.code);
    SQLException lockedShared =
        new SQLException("shared cache", null, SQLiteErrorCode.SQLITE_LOCKED_SHAREDCACHE.code);
    SQLiteException sqliteBusy =
        new SQLiteException("busy ext", SQLiteErrorCode.SQLITE_BUSY_RECOVERY);

    require(L099_CharacterWriteRetryGuard.isLockContention(busyPrimary), "SQLITE_BUSY(5) 应判为锁争用");
    require(
        L099_CharacterWriteRetryGuard.isLockContention(busySnapshot),
        "SQLITE_BUSY_SNAPSHOT(517) 应判为锁争用");
    require(
        L099_CharacterWriteRetryGuard.isLockContention(lockedPrimary), "SQLITE_LOCKED(6) 应判为锁争用");
    require(
        L099_CharacterWriteRetryGuard.isLockContention(lockedShared),
        "SQLITE_LOCKED_SHAREDCACHE(262) 应判为锁争用");
    require(
        L099_CharacterWriteRetryGuard.isLockContention(new RuntimeException("wrap", sqliteBusy)),
        "包装层 SQLiteException(261) 应判为锁争用");
    require(
        !L099_CharacterWriteRetryGuard.isConstraintViolation(busySnapshot),
        "SQLITE_BUSY_SNAPSHOT 不得误判为约束冲突");

    SQLException constraintPrimary =
        new SQLException("constraint", null, SQLiteErrorCode.SQLITE_CONSTRAINT.code);
    SQLException constraintUnique =
        new SQLException("unique", null, SQLiteErrorCode.SQLITE_CONSTRAINT_UNIQUE.code);
    SQLiteException sqliteConstraint =
        new SQLiteException("unique ext", SQLiteErrorCode.SQLITE_CONSTRAINT_UNIQUE);
    SQLException msgOnlyBusy = new SQLException("database is locked", null, 0);
    SQLException msgOnlyUnique =
        new SQLException("UNIQUE constraint failed: game_character.name", null, 0);
    SQLException corrupt = new SQLException("corrupt", null, SQLiteErrorCode.SQLITE_CORRUPT.code);

    require(
        L099_CharacterWriteRetryGuard.isConstraintViolation(constraintPrimary),
        "SQLITE_CONSTRAINT(19) 应判为约束冲突");
    require(
        L099_CharacterWriteRetryGuard.isConstraintViolation(constraintUnique),
        "SQLITE_CONSTRAINT_UNIQUE(2067) 应判为约束冲突");
    require(
        L099_CharacterWriteRetryGuard.isConstraintViolation(
            new RuntimeException("wrap", sqliteConstraint)),
        "包装层 SQLITE_CONSTRAINT_UNIQUE 应判为约束冲突");
    require(
        !L099_CharacterWriteRetryGuard.isLockContention(constraintUnique),
        "SQLITE_CONSTRAINT_UNIQUE 不得误判为锁争用");
    require(
        L099_CharacterWriteRetryGuard.isLockContention(msgOnlyBusy),
        "无错误码包装文本 database is locked 应判为锁争用");
    require(
        L099_CharacterWriteRetryGuard.isConstraintViolation(msgOnlyUnique),
        "无错误码包装文本 UNIQUE constraint failed 应判为约束冲突");
    require(
        !L099_CharacterWriteRetryGuard.isLockContention(corrupt)
            && !L099_CharacterWriteRetryGuard.isConstraintViolation(corrupt),
        "SQLITE_CORRUPT(11) 不得归类为锁或约束");
  }

  private static long verifyTransientBusyRecovery(Database db, Path dbPath, long accountId)
      throws Exception {
    RetryPolicy recoveryPolicy = new RetryPolicy(3_000L, 20L, 80L, 40, 40);
    AtomicInteger createRetries = new AtomicInteger();

    CharacterDao.Character created =
        runUnderTimedWriteLock(
            dbPath,
            accountId,
            260L,
            () ->
                L099_CharacterWriteRetryGuard.create(
                    db, accountId, 0, "BusyRecoveredHero", 1, recoveryPolicy, createRetries));
    require(created != null, "短时写锁释放后 create 必须重试落盘成功，不得返回 null");
    require(
        createRetries.get() >= 1,
        "create 在短时写锁下应真实触发至少一次 SQLITE_BUSY 退避重试，实际=" + createRetries.get());
    require(
        new CharacterDao(db).findById(created.id()) != null, "create 成功后数据库中必须存在该角色行");

    AtomicInteger genderRetries = new AtomicInteger();
    runUnderTimedWriteLock(
        dbPath,
        accountId,
        260L,
        () -> {
          L099_CharacterWriteRetryGuard.updateGender(
              db, created.id(), 2, recoveryPolicy, genderRetries);
          return Boolean.TRUE;
        });
    require(
        genderRetries.get() >= 1,
        "updateGender 在短时写锁下应真实触发至少一次 SQLITE_BUSY 退避重试，实际=" + genderRetries.get());
    require(readGender(db, created.id()) == 2, "updateGender 退避成功后数据库 gender 必须落盘为 2");
    return created.id();
  }

  private static void verifyConstraintConflictsReturnNull(
      Database db, long account1, long account2) throws Exception {
    RetryPolicy fastPolicy = new RetryPolicy(1_000L, 15L, 50L, 10, 40);

    AtomicInteger slotConflictRetries = new AtomicInteger();
    CharacterDao.Character sameSlot =
        L099_CharacterWriteRetryGuard.create(
            db, account1, 0, "DifferentNameSameSlot", 1, fastPolicy, slotConflictRetries);
    require(sameSlot == null, "同账号同槽位冲突必须返回 null");
    require(slotConflictRetries.get() == 0, "槽位业务冲突不应触发锁重试");

    AtomicInteger nameConflictRetries = new AtomicInteger();
    CharacterDao.Character sameName =
        L099_CharacterWriteRetryGuard.create(
            db, account2, 0, "BusyRecoveredHero", 1, fastPolicy, nameConflictRetries);
    require(sameName == null, "跨账号重名冲突必须返回 null");
    require(nameConflictRetries.get() == 0, "重名业务冲突不应触发锁重试");

    require(
        L099_CharacterWriteRetryGuard.create(db, account1, -1, "BadSlotNeg", 1, fastPolicy) == null,
        "负槽位必须返回 null");
    require(
        L099_CharacterWriteRetryGuard.create(
                db, account1, CharacterDao.MAX_ROLE_PER_ACCOUNT, "BadSlotMax", 1, fastPolicy)
            == null,
        "超上限槽位必须返回 null");

    AtomicInteger sqlConstraintRetries = new AtomicInteger();
    CharacterDao.Character nullName =
        L099_CharacterWriteRetryGuard.create(
            db, account2, 1, null, 1, fastPolicy, sqlConstraintRetries);
    require(nullName == null, "触发 SQLITE_CONSTRAINT(NOT NULL) 必须返回 null 保留原契约");
    require(sqlConstraintRetries.get() == 0, "SQLITE_CONSTRAINT 不得误判为锁争用重试");
  }

  private static void verifyPremiumSlotExpansionContract(
      Database db, long accountId, long existingCharId) throws Exception {
    RetryPolicy fastPolicy = new RetryPolicy(1_000L, 15L, 50L, 10, 40);
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS p12_cashshop_entitlement ("
              + "character_id INTEGER NOT NULL,"
              + "product_key TEXT NOT NULL,"
              + "quantity INTEGER NOT NULL DEFAULT 1,"
              + "expires_at INTEGER NOT NULL DEFAULT 0,"
              + "updated_at INTEGER NOT NULL,"
              + "PRIMARY KEY (character_id, product_key))");
    }
    try (Connection conn = db.open();
        PreparedStatement insert =
            conn.prepareStatement(
                "INSERT INTO p12_cashshop_entitlement"
                    + "(character_id, product_key, quantity, expires_at, updated_at) "
                    + "VALUES(?, 'premium_player_slot', ?, 0, ?)")) {
      insert.setLong(1, existingCharId);
      insert.setInt(2, 2);
      insert.setLong(3, System.currentTimeMillis());
      insert.executeUpdate();
    }

    AtomicInteger slot8Retries = new AtomicInteger();
    CharacterDao.Character slot8 =
        L099_CharacterWriteRetryGuard.create(
            db, accountId, 8, "PremiumSlot8Hero", 1, fastPolicy, slot8Retries);
    require(slot8 != null && slot8.slot() == 8, "拥有 premium_player_slot 权益时应允许创建 8 号槽位角色");
    require(slot8Retries.get() == 0, "正常扩展槽位建角不应触发重试");
    require(new CharacterDao(db).findById(slot8.id()) != null, "8 号槽位角色必须落盘可查");

    AtomicInteger overflowRetries = new AtomicInteger();
    CharacterDao.Character slot10 =
        L099_CharacterWriteRetryGuard.create(
            db, accountId, 10, "PremiumSlot10Overflow", 1, fastPolicy, overflowRetries);
    require(slot10 == null, "超出基础 8 + 扩展 2 上限的 10 号槽位必须返回 null");
    require(overflowRetries.get() == 0, "超限槽位返回 null 不得触发重试");
  }

  private static void verifyPendingDeleteAndCaseInsensitiveNameContract(
      Database db, long account1, long account2) throws Exception {
    RetryPolicy fastPolicy = new RetryPolicy(1_000L, 15L, 50L, 10, 40);

    AtomicInteger activeCaseRetries = new AtomicInteger();
    CharacterDao.Character caseDup =
        L099_CharacterWriteRetryGuard.create(
            db, account2, 2, "busyrecoveredhero", 1, fastPolicy, activeCaseRetries);
    require(caseDup == null, "活跃角色名大小写无关冲突必须返回 null");
    require(activeCaseRetries.get() == 0, "大小写重名冲突不应触发重试");

    CharacterDao.Character pending =
        L099_CharacterWriteRetryGuard.create(db, account1, 3, "PendingDelHero", 1, fastPolicy);
    require(pending != null, "预置待删角色应创建成功");
    try (Connection conn = db.open();
        PreparedStatement markDelete =
            conn.prepareStatement(
                "UPDATE game_character SET delete_at = datetime('now', '+72 hours') WHERE id = ?")) {
      markDelete.setLong(1, pending.id());
      require(markDelete.executeUpdate() == 1, "标记待删角色 delete_at 应命中 1 行");
    }

    AtomicInteger pendingDupRetries = new AtomicInteger();
    CharacterDao.Character pendingDup =
        L099_CharacterWriteRetryGuard.create(
            db, account1, 4, "pendingdelhero", 1, fastPolicy, pendingDupRetries);
    require(pendingDup == null, "同账号存在待删角色 PendingDelHero 时必须阻止创建 pendingdelhero");
    require(pendingDupRetries.get() == 0, "同账号待删重名拦截不得触发重试");
  }

  private static void verifyUpdateGenderValidationContract(Database db) {
    RetryPolicy fastPolicy = new RetryPolicy(1_000L, 15L, 50L, 10, 40);

    AtomicInteger invalidArgRetries = new AtomicInteger();
    boolean invalidArgThrew = false;
    try {
      L099_CharacterWriteRetryGuard.updateGender(db, -1L, -2, fastPolicy, invalidArgRetries);
    } catch (IllegalArgumentException expected) {
      invalidArgThrew = true;
    }
    require(invalidArgThrew, "updateGender(-1, -2) 必须立即抛出 IllegalArgumentException");
    require(invalidArgRetries.get() == 0, "非法参数校验失败不得触发任何重试");

    AtomicInteger missingCharRetries = new AtomicInteger();
    boolean missingCharThrew = false;
    try {
      L099_CharacterWriteRetryGuard.updateGender(db, 999999L, 1, fastPolicy, missingCharRetries);
    } catch (IllegalStateException expected) {
      missingCharThrew =
          expected.getMessage() != null && expected.getMessage().contains("角色不存在");
    }
    require(missingCharThrew, "updateGender(999999, 1) 必须立即抛出角色不存在 IllegalStateException");
    require(missingCharRetries.get() == 0, "更新 0 行角色不存在异常不得触发锁重试");
  }

  private static void verifyBudgetExhaustionThrows(
      Database db, Path dbPath, long accountId, long existingCharId) throws Exception {
    RetryPolicy tightPolicy = new RetryPolicy(220L, 20L, 60L, 20, 40);
    try (Connection locker = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        Statement lockStmt = locker.createStatement()) {
      acquireWriteLock(locker, lockStmt, accountId);
      try {
        boolean createThrew = false;
        try {
          L099_CharacterWriteRetryGuard.create(db, accountId, 2, "LockedOutHero", 1, tightPolicy);
        } catch (IllegalStateException expected) {
          createThrew = L099_CharacterWriteRetryGuard.isLockContention(expected);
        }
        require(createThrew, "create 超出重试总预算时必须显式抛出携带锁原因的 IllegalStateException");

        boolean genderThrew = false;
        try {
          L099_CharacterWriteRetryGuard.updateGender(db, existingCharId, 1, tightPolicy);
        } catch (IllegalStateException expected) {
          genderThrew = L099_CharacterWriteRetryGuard.isLockContention(expected);
        }
        require(genderThrew, "updateGender 超出重试总预算时必须显式抛出携带锁原因的 IllegalStateException");
      } finally {
        lockStmt.execute("ROLLBACK");
      }
    }
    require(readGender(db, existingCharId) == 2, "超限失败后数据库原有 gender 值 2 应保持不变");
  }

  private static void verifyNonLockPersistenceFailureThrows(Path workDir) throws Exception {
    Path closedPath = workDir.resolve("closed_case.db");
    Database closedDb = new Database(closedPath.toString());
    closedDb.applySchema();
    closedDb.close();
    try {
      RetryPolicy fastPolicy = new RetryPolicy(500L, 10L, 30L, 5, 20);
      boolean createThrew = false;
      try {
        L099_CharacterWriteRetryGuard.create(closedDb, 1L, 0, "ClosedDbHero", 1, fastPolicy);
      } catch (IllegalStateException expected) {
        createThrew = true;
      }
      require(createThrew, "非锁持久化错误（数据库已关闭）时 create 必须显式抛出 IllegalStateException");

      boolean invalidArgBeforeOpen = false;
      try {
        L099_CharacterWriteRetryGuard.updateGender(closedDb, -1L, -2, fastPolicy);
      } catch (IllegalArgumentException expected) {
        invalidArgBeforeOpen = true;
      }
      require(invalidArgBeforeOpen, "updateGender 非法参数必须在打开连接前即抛出 IllegalArgumentException");

      boolean genderThrew = false;
      try {
        L099_CharacterWriteRetryGuard.updateGender(closedDb, 1L, 1, fastPolicy);
      } catch (IllegalStateException expected) {
        genderThrew = true;
      }
      require(genderThrew, "非锁持久化错误（数据库已关闭）时 updateGender 必须显式抛出 IllegalStateException");
    } finally {
      Files.deleteIfExists(closedPath);
      Files.deleteIfExists(Path.of(closedPath + "-wal"));
      Files.deleteIfExists(Path.of(closedPath + "-shm"));
    }
  }

  @FunctionalInterface
  private interface ThrowingSupplier<T> {
    T get() throws Exception;
  }

  private static <T> T runUnderTimedWriteLock(
      Path dbPath, long accountId, long holdMs, ThrowingSupplier<T> action) throws Exception {
    CountDownLatch lockAcquired = new CountDownLatch(1);
    AtomicReference<Throwable> holderFailure = new AtomicReference<>();
    Thread holder =
        new Thread(
            () -> {
              try (Connection locker = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
                  Statement stmt = locker.createStatement()) {
                acquireWriteLock(locker, stmt, accountId);
                lockAcquired.countDown();
                Thread.sleep(holdMs);
                stmt.execute("COMMIT");
              } catch (Throwable failure) {
                holderFailure.set(failure);
                lockAcquired.countDown();
              }
            },
            "l099-write-lock-holder");
    holder.start();
    require(lockAcquired.await(5, TimeUnit.SECONDS), "外部写锁线程未能在 5s 内获取 BEGIN IMMEDIATE");
    if (holderFailure.get() != null) {
      throw new IllegalStateException("外部写锁线程初始化失败", holderFailure.get());
    }
    try {
      return action.get();
    } finally {
      holder.join(5_000L);
      if (holderFailure.get() != null) {
        throw new IllegalStateException("外部写锁线程执行异常", holderFailure.get());
      }
    }
  }

  private static void acquireWriteLock(Connection locker, Statement stmt, long accountId)
      throws SQLException {
    stmt.execute("BEGIN IMMEDIATE");
    try (PreparedStatement touch =
        locker.prepareStatement("UPDATE account SET last_login_at = datetime('now') WHERE id = ?")) {
      touch.setLong(1, accountId);
      touch.executeUpdate();
    }
  }

  private static int readGender(Database db, long characterId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement query =
            conn.prepareStatement("SELECT gender FROM game_character WHERE id = ?")) {
      query.setLong(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        require(rows.next(), "未查到目标角色 id=" + characterId);
        return rows.getInt(1);
      }
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
