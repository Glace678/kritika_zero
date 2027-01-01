/* 【模块职责】为 CharacterDao 的创建与性别更新提供 SQLite 写锁识别、Full-Jitter 有界退避重试与防吞错显式抛错。
 * 【上游入口与下游输出】供 CharacterDao.create 与 updateGender 一行委托接入，直接操作 Database 的 game_character 表。
 * 【线程模型与不变量】无共享可变状态，每次重试使用独立连接；仅在 SQLITE_CONSTRAINT(19) 或槽位/重名冲突时返回 null，锁超限必抛异常。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动错误分类或退避预算后须运行 L099_CharacterWriteRetryGuardTest 验证锁恢复与预算上限。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;

public final class L099_CharacterWriteRetryGuard {
  private static final Logger log = LoggerFactory.getLogger(L099_CharacterWriteRetryGuard.class);
  private static final int PRIMARY_CODE_MASK = 0xFF;
  private static final int MAX_CAUSE_DEPTH = 16;

  private static final String APPEARANCE_COLUMNS =
      "part_head,part_upper,part_lower,part_hand,part_foot,part_face,part_eye,"
          + "color_head,color_upper,color_lower,color_hand,color_foot,color_face,color_eye";

  private static final String INSERT_CHARACTER_SQL =
      "INSERT INTO game_character(account_id,slot_index,name,class_id,level,exp,gold,dia,created_at,updated_at,"
          + APPEARANCE_COLUMNS
          + ") SELECT ?,?,?,?,?,0,0,0,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,? "
          + "WHERE NOT EXISTS(SELECT 1 FROM game_character WHERE (account_id=? AND slot_index=?) "
          + "OR (LOWER(name)=LOWER(?) AND (delete_at IS NULL OR trim(delete_at) = '')) "
          + "OR (account_id=? AND LOWER(name)=LOWER(?))) "
          + "RETURNING id,account_id,slot_index,name,class_id,level,exp,gold,dia,"
          + APPEARANCE_COLUMNS;

  private static final String MAX_EXTRA_SLOTS_SQL =
      "SELECT COALESCE(SUM(e.quantity), 0) FROM p12_cashshop_entitlement e "
          + "JOIN game_character ch ON ch.id = e.character_id "
          + "WHERE ch.account_id = ? AND e.product_key = 'premium_player_slot'";

  private static final String TABLE_EXISTS_SQL =
      "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ? LIMIT 1";

  private static final String UPDATE_GENDER_SQL =
      "UPDATE game_character SET gender = ? WHERE id = ?";

  public static final RetryPolicy DEFAULT_POLICY = new RetryPolicy(8_000L, 25L, 500L, 64, 0);

  private L099_CharacterWriteRetryGuard() {}

  public record RetryPolicy(
      long maxBudgetMs,
      long initialDelayMs,
      long maxDelayMs,
      int maxAttempts,
      int perAttemptBusyTimeoutMs) {
    public RetryPolicy {
      if (maxBudgetMs < 0L) {
        throw new IllegalArgumentException("maxBudgetMs must be >= 0");
      }
      if (initialDelayMs < 1L) {
        throw new IllegalArgumentException("initialDelayMs must be >= 1");
      }
      if (maxDelayMs < initialDelayMs) {
        throw new IllegalArgumentException("maxDelayMs must be >= initialDelayMs");
      }
      if (maxAttempts < 1) {
        throw new IllegalArgumentException("maxAttempts must be >= 1");
      }
      if (perAttemptBusyTimeoutMs < 0) {
        throw new IllegalArgumentException("perAttemptBusyTimeoutMs must be >= 0");
      }
    }
  }

  public static CharacterDao.Character create(
      Database db, long owner, int slot, String name, int classId) {
    return create(db, owner, slot, name, classId, DEFAULT_POLICY, null);
  }

  public static CharacterDao.Character create(
      Database db, long owner, int slot, String name, int classId, RetryPolicy policy) {
    return create(db, owner, slot, name, classId, policy, null);
  }

  public static CharacterDao.Character create(
      Database db,
      long owner,
      int slot,
      String name,
      int classId,
      RetryPolicy policy,
      AtomicInteger retryCounter) {
    Objects.requireNonNull(db, "db");
    Objects.requireNonNull(policy, "policy");
    if (slot < 0) {
      return null;
    }

    long deadlineNanos = System.nanoTime() + policy.maxBudgetMs() * 1_000_000L;
    SQLException lastLockFailure = null;
    for (int attempt = 0; attempt < policy.maxAttempts(); attempt++) {
      try {
        return insertOnce(db, owner, slot, name, classId, policy);
      } catch (SQLException failure) {
        if (isConstraintViolation(failure)) {
          log.warn(
              "Character creation constraint conflict for account={} slot={} name='{}'",
              owner,
              slot,
              name);
          return null;
        }
        if (!isLockContention(failure)) {
          throw new IllegalStateException(
              "创建角色持久化失败: account=" + owner + " slot=" + slot, failure);
        }
        lastLockFailure = failure;
        if (!sleepBeforeRetry(attempt, deadlineNanos, policy, retryCounter, failure)) {
          break;
        }
      }
    }
    throw new IllegalStateException(
        "创建角色在重试预算内持续遇锁失败: account=" + owner + " slot=" + slot,
        lastLockFailure);
  }

  public static void updateGender(Database db, long characterId, int gender) {
    updateGender(db, characterId, gender, DEFAULT_POLICY, null);
  }

  public static void updateGender(Database db, long characterId, int gender, RetryPolicy policy) {
    updateGender(db, characterId, gender, policy, null);
  }

  public static void updateGender(
      Database db,
      long characterId,
      int gender,
      RetryPolicy policy,
      AtomicInteger retryCounter) {
    Objects.requireNonNull(db, "db");
    Objects.requireNonNull(policy, "policy");
    if (characterId <= 0L || gender < 0) {
      throw new IllegalArgumentException(
          "非法更新性别参数 id=" + characterId + ", gender=" + gender);
    }

    long deadlineNanos = System.nanoTime() + policy.maxBudgetMs() * 1_000_000L;
    SQLException lastLockFailure = null;
    for (int attempt = 0; attempt < policy.maxAttempts(); attempt++) {
      try {
        updateGenderOnce(db, characterId, gender, policy);
        return;
      } catch (SQLException failure) {
        if (!isLockContention(failure)) {
          throw new IllegalStateException("更新角色性别持久化失败: id=" + characterId, failure);
        }
        lastLockFailure = failure;
        if (!sleepBeforeRetry(attempt, deadlineNanos, policy, retryCounter, failure)) {
          break;
        }
      }
    }
    throw new IllegalStateException(
        "更新角色性别在重试预算内持续遇锁失败: id=" + characterId, lastLockFailure);
  }

  /** 与 L099_SqliteRetryTxGuard 同口径：识别主码 5(SQLITE_BUSY) / 6(SQLITE_LOCKED) 及扩展码与包装层文本。 */
  public static boolean isLockContention(Throwable failure) {
    Throwable cursor = failure;
    for (int depth = 0; cursor != null && depth < MAX_CAUSE_DEPTH; depth++) {
      if (cursor instanceof SQLException sqlEx && matchesLockSqlException(sqlEx)) {
        return true;
      }
      if (matchesLockMessage(cursor.getMessage())) {
        return true;
      }
      cursor = cursor.getCause();
    }
    return false;
  }

  /** 与 L099_SqliteRetryTxGuard 同口径：识别主码 19(SQLITE_CONSTRAINT) 及扩展码(如 2067)与包装层文本。 */
  public static boolean isConstraintViolation(Throwable failure) {
    Throwable cursor = failure;
    for (int depth = 0; cursor != null && depth < MAX_CAUSE_DEPTH; depth++) {
      if (cursor instanceof SQLException sqlEx && matchesConstraintSqlException(sqlEx)) {
        return true;
      }
      if (matchesConstraintMessage(cursor.getMessage())) {
        return true;
      }
      cursor = cursor.getCause();
    }
    return false;
  }

  public static int primarySqliteCode(SQLException failure) {
    if (failure == null) {
      return 0;
    }
    int rawCode = failure.getErrorCode();
    if (rawCode == 0 && failure instanceof SQLiteException sqliteEx) {
      rawCode = sqliteEx.getResultCode().code;
    }
    return rawCode & PRIMARY_CODE_MASK;
  }

  private static boolean matchesLockSqlException(SQLException sqlEx) {
    int primary = primarySqliteCode(sqlEx);
    if (primary == SQLiteErrorCode.SQLITE_BUSY.code
        || primary == SQLiteErrorCode.SQLITE_LOCKED.code) {
      return true;
    }
    if (sqlEx instanceof SQLiteException sqliteEx) {
      int resultPrimary = sqliteEx.getResultCode().code & PRIMARY_CODE_MASK;
      return resultPrimary == SQLiteErrorCode.SQLITE_BUSY.code
          || resultPrimary == SQLiteErrorCode.SQLITE_LOCKED.code;
    }
    return false;
  }

  private static boolean matchesConstraintSqlException(SQLException sqlEx) {
    if (primarySqliteCode(sqlEx) == SQLiteErrorCode.SQLITE_CONSTRAINT.code) {
      return true;
    }
    if (sqlEx instanceof SQLiteException sqliteEx) {
      return (sqliteEx.getResultCode().code & PRIMARY_CODE_MASK)
          == SQLiteErrorCode.SQLITE_CONSTRAINT.code;
    }
    return false;
  }

  private static boolean matchesLockMessage(String message) {
    if (message == null || message.isEmpty()) {
      return false;
    }
    String lower = message.toLowerCase(Locale.ROOT);
    return lower.contains("sqlite_busy")
        || lower.contains("sqlite_locked")
        || lower.contains("database is locked")
        || lower.contains("database table is locked");
  }

  private static boolean matchesConstraintMessage(String message) {
    if (message == null || message.isEmpty()) {
      return false;
    }
    String lower = message.toLowerCase(Locale.ROOT);
    return lower.contains("sqlite_constraint")
        || lower.contains("unique constraint failed")
        || lower.contains("constraint failed");
  }

  private static CharacterDao.Character insertOnce(
      Database db, long owner, int slot, String name, int classId, RetryPolicy policy)
      throws SQLException {
    try (Connection connection = openConnection(db, policy)) {
      int maxSlots = maxCharacterSlotsInTx(connection, owner);
      if (slot >= maxSlots) {
        return null;
      }
      return executeInsertCharacter(connection, owner, slot, name, classId);
    }
  }

  private static CharacterDao.Character executeInsertCharacter(
      Connection connection, long owner, int slot, String name, int classId) throws SQLException {
    try (PreparedStatement insert = connection.prepareStatement(INSERT_CHARACTER_SQL)) {
      String now = DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(LocalDateTime.now());
      insert.setLong(1, owner);
      insert.setInt(2, slot);
      insert.setString(3, name);
      insert.setInt(4, classId);
      insert.setInt(5, 1);
      insert.setString(6, now);
      insert.setString(7, now);
      for (int i = 0; i < 7; i++) {
        insert.setInt(8 + i, 0);
        insert.setInt(15 + i, 0);
      }
      insert.setLong(22, owner);
      insert.setInt(23, slot);
      insert.setString(24, name);
      insert.setLong(25, owner);
      insert.setString(26, name);
      try (ResultSet rows = insert.executeQuery()) {
        return rows.next() ? readCharacter(rows) : null;
      }
    }
  }

  private static int maxCharacterSlotsInTx(Connection connection, long accountId)
      throws SQLException {
    if (accountId <= 0L || !tableExists(connection, "p12_cashshop_entitlement")) {
      return CharacterDao.MAX_ROLE_PER_ACCOUNT;
    }
    try (PreparedStatement query = connection.prepareStatement(MAX_EXTRA_SLOTS_SQL)) {
      query.setLong(1, accountId);
      try (ResultSet rows = query.executeQuery()) {
        int extraSlots = rows.next() ? Math.max(0, rows.getInt(1)) : 0;
        return CharacterDao.MAX_ROLE_PER_ACCOUNT
            + Math.min(CharacterDao.MAX_EXTRA_ROLE_SLOTS, extraSlots);
      }
    }
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    try (PreparedStatement query = connection.prepareStatement(TABLE_EXISTS_SQL)) {
      query.setString(1, tableName);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void updateGenderOnce(
      Database db, long characterId, int gender, RetryPolicy policy) throws SQLException {
    try (Connection connection = openConnection(db, policy);
        PreparedStatement update = connection.prepareStatement(UPDATE_GENDER_SQL)) {
      update.setInt(1, gender);
      update.setLong(2, characterId);
      int updated = update.executeUpdate();
      if (updated == 0) {
        throw new IllegalStateException("更新性别失败，角色不存在 id=" + characterId);
      }
    }
  }

  private static Connection openConnection(Database db, RetryPolicy policy) throws SQLException {
    Connection connection = db.open();
    if (policy.perAttemptBusyTimeoutMs() <= 0) {
      return connection;
    }
    try (Statement pragma = connection.createStatement()) {
      pragma.execute("PRAGMA busy_timeout=" + policy.perAttemptBusyTimeoutMs());
      return connection;
    } catch (SQLException failure) {
      closeQuietly(connection, failure);
      throw failure;
    }
  }

  private static void closeQuietly(Connection connection, Throwable primary) {
    try {
      connection.close();
    } catch (SQLException suppressed) {
      primary.addSuppressed(suppressed);
    }
  }

  private static boolean sleepBeforeRetry(
      int attempt,
      long deadlineNanos,
      RetryPolicy policy,
      AtomicInteger retryCounter,
      SQLException cause) {
    if (attempt + 1 >= policy.maxAttempts()) {
      return false;
    }
    long remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L;
    if (remainingMs <= 0L) {
      return false;
    }
    long expDelay = computeExponentialCap(policy.initialDelayMs(), policy.maxDelayMs(), attempt);
    long upperBound = Math.max(1L, Math.min(expDelay, remainingMs));
    long sleepMs = ThreadLocalRandom.current().nextLong(1L, upperBound + 1L);
    if (retryCounter != null) {
      retryCounter.incrementAndGet();
    }
    try {
      Thread.sleep(sleepMs);
      return true;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("角色写入退避重试被中断", cause);
    }
  }

  private static long computeExponentialCap(long initialDelayMs, long maxDelayMs, int attempt) {
    long scaled = initialDelayMs;
    int shifts = Math.min(attempt, 10);
    for (int i = 0; i < shifts && scaled < maxDelayMs; i++) {
      scaled = Math.min(maxDelayMs, scaled * 2L);
    }
    return scaled;
  }

  private static CharacterDao.Character readCharacter(ResultSet rows) throws SQLException {
    int[] parts = new int[7];
    int[] colors = new int[7];
    for (int i = 0; i < 7; i++) {
      parts[i] = rows.getInt(10 + i);
      colors[i] = rows.getInt(17 + i);
    }
    return new CharacterDao.Character(
        rows.getLong(1),
        rows.getLong(2),
        rows.getInt(3),
        rows.getString(4),
        rows.getInt(5),
        rows.getInt(6),
        rows.getLong(7),
        rows.getLong(8),
        rows.getLong(9),
        parts,
        colors);
  }
}
