/* 【模块职责】汇总角色体力和账号会话状态，并处理染色点购买。
 * 【上游入口与下游输出】RoleBusinessFrames 与 LoginBusinessFrames 读取展示，DyePointService 传购买请求。
 * 【线程模型与不变量】按业务日维护体力，购买入口 BEGIN IMMEDIATE 内绑定账号键与产品。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用虚拟账号验证跨日、未知商品和余额不足，不接触真实凭据或余额。
 */

package org.jfzr.data.dao;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import org.jfzr.data.Database;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.LoginProtocolCodec;

public final class SessionValuesDao {
  public static final int SECOND_PASSWORD_STATE_CONFIGURED = 0;
  public static final int SECOND_PASSWORD_STATE_NOT_CONFIGURED = 3;
  public static final int SECOND_PASSWORD_MAX_FAILURES = 5;
  public static final long DEFAULT_SECOND_PASSWORD_LOCKOUT_MS = 30L * 60_000L;
  public static final long DEFAULT_SECOND_PASSWORD_RESET_COOLDOWN_MS = 72L * 3600_000L;
  public static final String PROP_SECOND_PASSWORD_LOCKOUT_MS = "jfzr.secondPassword.lockoutMs";
  public static final String PROP_SECOND_PASSWORD_RESET_COOLDOWN_MS =
      "jfzr.secondPassword.resetCooldownMs";

  private static final String PBKDF2_ALGORITHM = "PBKDF2WithHmacSHA256";
  private static final String HASH_PREFIX = "pbkdf2_sha256";
  private static final int PBKDF2_ITERATIONS = 65_536;
  private static final int PBKDF2_SALT_BYTES = 16;
  private static final int PBKDF2_KEY_BITS = 256;
  private static final SecureRandom SECURE_RANDOM = new SecureRandom();
  private static final Set<String> SECOND_PASSWORD_SCHEMA_INITIALIZED =
      ConcurrentHashMap.newKeySet();
  private static final Object SECOND_PASSWORD_SCHEMA_LOCK = new Object();
  private static final AtomicLong SECOND_PASSWORD_SCHEMA_ENSURE_COUNT = new AtomicLong();
  private static final DateTimeFormatter CLOCK_SEC = DateTimeFormatter.ofPattern("H:mm:ss");
  private static final DateTimeFormatter CLOCK_MIN = DateTimeFormatter.ofPattern("H:mm");
  private static final LocalDateTime MAX_RESET_EFFECTIVE_UTC =
      LocalDateTime.of(9999, 12, 31, 23, 59, 59);
  private static final long MAX_RESET_EFFECTIVE_EPOCH_MS =
      MAX_RESET_EFFECTIVE_UTC.toInstant(ZoneOffset.UTC).toEpochMilli();
  private final Database db;

  public SessionValuesDao(Database inputDb) {
    this.db = inputDb;
  }

  public SessionValuesDao.Fatigue fatigue(long fatigueId, VipEffectsDao.Active active) {
    return this.fatigue(fatigueId, active, DailyGrants.businessDay());
  }

  public Fatigue fatigue(long character, VipEffectsDao.Active active, LocalDate day) {
    try (var connection = db.open()) {
      resetFatigueDay(connection, character, day);
      return readFatigue(connection, character, active);
    } catch (SQLException failure) {
      throw new IllegalStateException("Read character fatigue failed", failure);
    }
  }

  public static boolean consumeFatigue(
      Connection connection, long character, VipEffectsDao.Active active, LocalDate day, int cost)
      throws SQLException {
    if (cost < 0) {
      throw new IllegalArgumentException("Fatigue cost must not be negative: " + cost);
    }
    if (cost == 0) {
      return true;
    }
    resetFatigueDay(connection, character, day);
    int baseMax;
    int baseSpent;
    int memberSpent;
    String querySql =
        "SELECT r.base_max,f.base_spent,f.membership_spent FROM character_fatigue f "
            + "CROSS JOIN fatigue_rule r WHERE f.character_id=? AND r.id=1";
    try (var query = connection.prepareStatement(querySql)) {
      query.setLong(1, character);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing fatigue rule");
        }
        baseMax = rows.getInt(1);
        baseSpent = rows.getInt(2);
        memberSpent = rows.getInt(3);
      }
    }
    int memberMax = readVipBonusFatigue(active, connection);
    int baseAvail = Math.max(0, baseMax - baseSpent);
    int memberAvail = memberMax < 0 ? 0 : Math.max(0, memberMax - memberSpent);
    if ((long) baseAvail + memberAvail < cost) {
      return false;
    }
    int baseDelta = Math.min(baseAvail, cost);
    int memberDelta = cost - baseDelta;
    return applyFatigueSpend(
        connection, character, day, baseDelta, memberDelta, baseMax, memberMax);
  }

  private static boolean applyFatigueSpend(
      Connection connection,
      long character,
      LocalDate day,
      int baseDelta,
      int memberDelta,
      int baseMax,
      int memberMax)
      throws SQLException {
    String sql =
        "UPDATE character_fatigue SET base_spent=base_spent+?,membership_spent=membership_spent+? "
            + "WHERE character_id=? AND business_day=? AND base_spent+?<=? "
            + "AND (?=0 OR membership_spent+?<=?)";
    try (var update = connection.prepareStatement(sql)) {
      update.setInt(1, baseDelta);
      update.setInt(2, memberDelta);
      update.setLong(3, character);
      update.setString(4, day.toString());
      update.setInt(5, baseDelta);
      update.setInt(6, baseMax);
      update.setInt(7, memberDelta);
      update.setInt(8, memberDelta);
      update.setInt(9, Math.max(0, memberMax));
      return update.executeUpdate() == 1;
    }
  }

  private static void resetFatigueDay(Connection connection, long character, LocalDate day) throws SQLException {
    // A request started before midnight can arrive after the new day has already spent fatigue.
    String sql = """
        INSERT INTO character_fatigue(character_id,business_day) VALUES(?,?)
        ON CONFLICT(character_id) DO UPDATE SET business_day=excluded.business_day,base_spent=0,membership_spent=0
        WHERE character_fatigue.business_day<excluded.business_day
        """;
    try (var update = connection.prepareStatement(sql)) {
      update.setLong(1, character);
      update.setString(2, day.toString());
      update.executeUpdate();
    }
  }

  private Fatigue readFatigue(Connection connection, long character, VipEffectsDao.Active active)
      throws SQLException {
    String sql = "SELECT r.base_max,f.base_spent,f.membership_spent FROM character_fatigue f "
        + "CROSS JOIN fatigue_rule r WHERE f.character_id=? AND r.id=1";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, character);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing fatigue rule");
        }
        int baseMax = rows.getInt(1);
        int baseSpent = rows.getInt(2);
        int memberSpent = rows.getInt(3);
        int memberMax = readVipBonusFatigue(active, connection);
        if (db.solo().enabled()) {
          baseSpent = 0;
          memberSpent = 0;
        }
        int member = memberMax < 0 ? -1 : Math.max(0, memberMax - memberSpent);
        return new Fatigue(Math.max(0, baseMax - baseSpent), member, baseMax, memberMax,
            Math.addExact(baseSpent, memberSpent));
      }
    }
  }

  private static int readVipBonusFatigue(VipEffectsDao.Active active, Connection connection) throws SQLException {
    if (!active.membership()) {
      return -1;
    }
    String sql = "SELECT f.bonus FROM vip_fatigue_rule f JOIN vip_level_rule r "
        + "ON r.tier=f.vip_step AND r.sub=f.step_level WHERE r.level=?";
    try (var query = connection.prepareStatement(sql)) {
      query.setInt(1, active.level());
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing VIP fatigue rule");
        }
        return rows.getInt(1);
      }
    }
  }

  public int secondPasswordState(long secondPasswordStateId) {
    try {
      int number;
      try (Connection connection = this.db.open()) {
        if (!tableExists(connection, "account_secondary_password_state")) {
          return SECOND_PASSWORD_STATE_NOT_CONFIGURED;
        }
        try (PreparedStatement findAccountSecondaryPasswordState =
            connection.prepareStatement(
                "SELECT is_configured FROM account_secondary_password_state WHERE account_id=?")) {
          findAccountSecondaryPasswordState.setLong(1, secondPasswordStateId);

          try (ResultSet rows = findAccountSecondaryPasswordState.executeQuery()) {
            number =
                rows.next() && rows.getInt(1) != 0
                    ? SECOND_PASSWORD_STATE_CONFIGURED
                    : SECOND_PASSWORD_STATE_NOT_CONFIGURED;
          }
        }
      }

      return number;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read account secondary-password state failed", sqlFailure);
    }
  }

  public boolean isAnonymity(long accountId) {
    return readAnonymityState(accountId).orElse(false);
  }

  public static boolean updateAnonymity(Database db, long accountId, boolean anonymous) {
    if (db == null || accountId <= 0L) {
      return false;
    }
    try (var connection = db.open();
        var write = WriteTxn.withFiveSecondWait(connection)) {
      if (!tableExists(connection, "account_login_profile")) {
        return false;
      }
      String sql =
          "INSERT INTO account_login_profile(account_id,is_anonymity) SELECT ?,? WHERE "
              + "(NOT EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name='account') "
              + "OR EXISTS(SELECT 1 FROM account WHERE id=?)) "
              + "ON CONFLICT(account_id) DO UPDATE SET is_anonymity=excluded.is_anonymity";
      boolean updated;
      try (PreparedStatement upsert = connection.prepareStatement(sql)) {
        upsert.setLong(1, accountId);
        upsert.setInt(2, anonymous ? 1 : 0);
        upsert.setLong(3, accountId);
        updated = upsert.executeUpdate() > 0;
      }
      write.commit();
      return updated;
    } catch (SQLException failure) {
      if (isMissingSchema(failure)) {
        return false;
      }
      throw new IllegalStateException("Update anonymity state failed", failure);
    }
  }

  public static void ensureSecurityOption(Connection connection, long ensureSecurityOptionId)
      throws SQLException {
    boolean configured = false;
    if (tableExists(connection, "account_secondary_password_state")) {
      try (PreparedStatement query =
          connection.prepareStatement(
              "SELECT is_configured FROM account_secondary_password_state WHERE account_id=?")) {
        query.setLong(1, ensureSecurityOptionId);
        try (ResultSet rows = query.executeQuery()) {
          configured = rows.next() && rows.getInt(1) != 0;
        }
      }
    }
    syncSecurityOption(connection, ensureSecurityOptionId, configured);
  }

  public record SecondPasswordOutcome(
      boolean success,
      int result,
      int retryCount,
      int authState,
      int oldState,
      long resetDateTimeMicros) {}

  private record SecondPasswordRow(
      boolean isConfigured,
      String passwordHash,
      int failCount,
      long lockedUntilMs,
      long resetRequestedAtMs,
      long resetEffectiveAtMs) {}

  public SecondPasswordOutcome createSecondPassword(long accountId, String rawPassword) {
    return runSecondPasswordTxn(
        connection -> createSecondPassword(connection, accountId, rawPassword, System.currentTimeMillis()));
  }

  public SecondPasswordOutcome authenticateSecondPassword(
      long accountId, String rawPassword, long nowMs) {
    return runSecondPasswordTxn(
        connection -> authenticateSecondPassword(connection, accountId, rawPassword, nowMs));
  }

  public SecondPasswordOutcome changeSecondPassword(
      long accountId, String oldPassword, String newPassword, long nowMs) {
    return runSecondPasswordTxn(
        connection -> changeSecondPassword(connection, accountId, oldPassword, newPassword, nowMs));
  }

  public SecondPasswordOutcome deleteSecondPassword(
      long accountId, String rawPassword, long nowMs) {
    return runSecondPasswordTxn(
        connection -> deleteSecondPassword(connection, accountId, rawPassword, nowMs));
  }

  public SecondPasswordOutcome requestResetSecondPassword(long accountId, long nowMs) {
    return runSecondPasswordTxn(
        connection -> requestResetSecondPassword(connection, accountId, nowMs));
  }

  public SecondPasswordOutcome deleteSecondPasswordByReset(long accountId, long nowMs) {
    return runSecondPasswordTxn(
        connection -> deleteSecondPasswordByReset(connection, accountId, nowMs));
  }

  @FunctionalInterface
  private interface SecondPasswordTxnWork {
    SecondPasswordOutcome execute(Connection connection) throws SQLException;
  }

  public static long secondPasswordSchemaEnsureCount() {
    return SECOND_PASSWORD_SCHEMA_ENSURE_COUNT.get();
  }

  public static void invalidateSecondPasswordSchemaCache(Database db) {
    if (db != null) {
      SECOND_PASSWORD_SCHEMA_INITIALIZED.remove(schemaCacheKey(db));
    }
  }

  public static void ensureSecondPasswordSchema(Database db) {
    if (db == null) {
      return;
    }
    String key = schemaCacheKey(db);
    if (SECOND_PASSWORD_SCHEMA_INITIALIZED.contains(key)) {
      return;
    }
    try (Connection connection = db.open()) {
      ensureSecondPasswordSchemaIfNeeded(db, connection);
    } catch (SQLException failure) {
      throw new IllegalStateException("Initialize account secondary-password schema failed", failure);
    }
  }

  private static String schemaCacheKey(Database db) {
    if (db != null && db.file() != null) {
      return db.file().toAbsolutePath().normalize().toString();
    }
    return "db#" + System.identityHashCode(db);
  }

  private static void ensureSecondPasswordSchemaIfNeeded(Database db, Connection connection)
      throws SQLException {
    if (db == null) {
      ensureSecondPasswordSchema(connection);
      SECOND_PASSWORD_SCHEMA_ENSURE_COUNT.incrementAndGet();
      return;
    }
    String key = schemaCacheKey(db);
    if (SECOND_PASSWORD_SCHEMA_INITIALIZED.contains(key)) {
      return;
    }
    synchronized (SECOND_PASSWORD_SCHEMA_LOCK) {
      if (SECOND_PASSWORD_SCHEMA_INITIALIZED.contains(key)) {
        return;
      }
      ensureSecondPasswordSchema(connection);
      SECOND_PASSWORD_SCHEMA_ENSURE_COUNT.incrementAndGet();
      SECOND_PASSWORD_SCHEMA_INITIALIZED.add(key);
    }
  }

  private SecondPasswordOutcome runSecondPasswordTxn(SecondPasswordTxnWork work) {
    try (Connection connection = this.db.open()) {
      ensureSecondPasswordSchemaIfNeeded(this.db, connection);
      for (int attempt = 0; attempt < 2; attempt++) {
        try (WriteTxn write = WriteTxn.withFiveSecondWait(connection)) {
          SecondPasswordOutcome outcome = work.execute(connection);
          write.commit();
          return outcome;
        } catch (SQLException failure) {
          if (attempt == 0 && isMissingSchema(failure)) {
            invalidateSecondPasswordSchemaCache(this.db);
            ensureSecondPasswordSchemaIfNeeded(this.db, connection);
            continue;
          }
          throw failure;
        }
      }
      throw new IllegalStateException("Account secondary-password update failed");
    } catch (SQLException failure) {
      throw new IllegalStateException("Account secondary-password update failed", failure);
    }
  }

  public static void ensureSecondPasswordSchema(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(
          "CREATE TABLE IF NOT EXISTS account_secondary_password_state("
              + "account_id INTEGER PRIMARY KEY,"
              + "is_configured INTEGER NOT NULL DEFAULT 0 CHECK(is_configured IN(0,1)),"
              + "password_hash TEXT NOT NULL DEFAULT '',"
              + "fail_count INTEGER NOT NULL DEFAULT 0,"
              + "locked_until_ms INTEGER NOT NULL DEFAULT 0,"
              + "reset_requested_at_ms INTEGER NOT NULL DEFAULT 0,"
              + "reset_effective_at_ms INTEGER NOT NULL DEFAULT 0,"
              + "updated_at TEXT NOT NULL DEFAULT '')");
    }
    Set<String> cols = tableColumns(connection, "account_secondary_password_state");
    ensureColumn(connection, cols, "password_hash", "TEXT NOT NULL DEFAULT ''");
    ensureColumn(connection, cols, "fail_count", "INTEGER NOT NULL DEFAULT 0");
    ensureColumn(connection, cols, "locked_until_ms", "INTEGER NOT NULL DEFAULT 0");
    ensureColumn(connection, cols, "reset_requested_at_ms", "INTEGER NOT NULL DEFAULT 0");
    ensureColumn(connection, cols, "reset_effective_at_ms", "INTEGER NOT NULL DEFAULT 0");
    ensureColumn(connection, cols, "updated_at", "TEXT NOT NULL DEFAULT ''");
  }

  public static SecondPasswordOutcome createSecondPassword(
      Connection connection, long accountId, String rawPassword, long nowMs) throws SQLException {
    if (accountId <= 0L || rawPassword == null || rawPassword.isEmpty()) {
      return new SecondPasswordOutcome(
          false, 1, 0, 0, SECOND_PASSWORD_STATE_NOT_CONFIGURED, 0L);
    }
    SecondPasswordRow existing = loadSecondPasswordRow(connection, accountId);
    if (existing != null && existing.isConfigured() && !existing.passwordHash().isEmpty()) {
      return new SecondPasswordOutcome(
          false,
          1,
          existing.failCount(),
          0,
          SECOND_PASSWORD_STATE_CONFIGURED,
          toAppleMicros(existing.resetEffectiveAtMs()));
    }
    String hashed = hashSecondPassword(rawPassword);
    try (PreparedStatement upsert =
        connection.prepareStatement(
            "INSERT INTO account_secondary_password_state("
                + "account_id,is_configured,password_hash,fail_count,locked_until_ms,"
                + "reset_requested_at_ms,reset_effective_at_ms,updated_at) "
                + "VALUES(?,1,?,0,0,0,0,CURRENT_TIMESTAMP) "
                + "ON CONFLICT(account_id) DO UPDATE SET "
                + "is_configured=1,password_hash=excluded.password_hash,"
                + "fail_count=0,locked_until_ms=0,reset_requested_at_ms=0,"
                + "reset_effective_at_ms=0,updated_at=CURRENT_TIMESTAMP")) {
      upsert.setLong(1, accountId);
      upsert.setString(2, hashed);
      upsert.executeUpdate();
    }
    syncSecurityOption(connection, accountId, true);
    syncLoginProfileResetTime(connection, accountId, null);
    return new SecondPasswordOutcome(true, 0, 0, 0, SECOND_PASSWORD_STATE_NOT_CONFIGURED, 0L);
  }

  public static SecondPasswordOutcome authenticateSecondPassword(
      Connection connection, long accountId, String rawPassword, long nowMs) throws SQLException {
    if (accountId <= 0L) {
      return new SecondPasswordOutcome(
          false, 1, 0, 0, SECOND_PASSWORD_STATE_NOT_CONFIGURED, 0L);
    }
    SecondPasswordRow row = loadSecondPasswordRow(connection, accountId);
    if (row == null || !row.isConfigured() || row.passwordHash().isEmpty()) {
      return new SecondPasswordOutcome(
          false, 1, 0, 0, SECOND_PASSWORD_STATE_NOT_CONFIGURED, 0L);
    }
    long resetMicros = toAppleMicros(row.resetEffectiveAtMs());
    if (row.lockedUntilMs() > nowMs) {
      return new SecondPasswordOutcome(
          false, 1, row.failCount(), 0, SECOND_PASSWORD_STATE_CONFIGURED, resetMicros);
    }
    int baseFailCount =
        (row.lockedUntilMs() > 0L && row.lockedUntilMs() <= nowMs) ? 0 : row.failCount();
    if (verifySecondPasswordHash(rawPassword, row.passwordHash())) {
      updateFailState(connection, accountId, 0, 0L);
      return new SecondPasswordOutcome(
          true, 0, 0, 1, SECOND_PASSWORD_STATE_CONFIGURED, resetMicros);
    }
    int nextFail = baseFailCount + 1;
    long nextLock =
        nextFail >= SECOND_PASSWORD_MAX_FAILURES
            ? saturatingAddMillis(nowMs, lockoutMillis())
            : 0L;
    updateFailState(connection, accountId, nextFail, nextLock);
    return new SecondPasswordOutcome(
        false, 1, nextFail, 0, SECOND_PASSWORD_STATE_CONFIGURED, resetMicros);
  }

  public static SecondPasswordOutcome changeSecondPassword(
      Connection connection,
      long accountId,
      String oldPassword,
      String newPassword,
      long nowMs)
      throws SQLException {
    if (accountId <= 0L) {
      return new SecondPasswordOutcome(
          false, 1, 0, 0, SECOND_PASSWORD_STATE_NOT_CONFIGURED, 0L);
    }
    SecondPasswordRow row = loadSecondPasswordRow(connection, accountId);
    if (row == null || !row.isConfigured() || row.passwordHash().isEmpty()) {
      return new SecondPasswordOutcome(
          false, 1, 0, 0, SECOND_PASSWORD_STATE_NOT_CONFIGURED, 0L);
    }
    long resetMicros = toAppleMicros(row.resetEffectiveAtMs());
    if (row.lockedUntilMs() > nowMs) {
      return new SecondPasswordOutcome(
          false, 1, row.failCount(), 0, SECOND_PASSWORD_STATE_CONFIGURED, resetMicros);
    }
    int baseFailCount =
        (row.lockedUntilMs() > 0L && row.lockedUntilMs() <= nowMs) ? 0 : row.failCount();
    if (newPassword == null || newPassword.isEmpty()) {
      return new SecondPasswordOutcome(
          false, 1, baseFailCount, 0, SECOND_PASSWORD_STATE_CONFIGURED, resetMicros);
    }
    if (!verifySecondPasswordHash(oldPassword, row.passwordHash())) {
      int nextFail = baseFailCount + 1;
      long nextLock =
          nextFail >= SECOND_PASSWORD_MAX_FAILURES
              ? saturatingAddMillis(nowMs, lockoutMillis())
              : 0L;
      updateFailState(connection, accountId, nextFail, nextLock);
      return new SecondPasswordOutcome(
          false, 1, nextFail, 0, SECOND_PASSWORD_STATE_CONFIGURED, resetMicros);
    }
    String newHash = hashSecondPassword(newPassword);
    try (PreparedStatement update =
        connection.prepareStatement(
            "UPDATE account_secondary_password_state "
                + "SET password_hash=?,fail_count=0,locked_until_ms=0,"
                + "reset_requested_at_ms=0,reset_effective_at_ms=0,updated_at=CURRENT_TIMESTAMP "
                + "WHERE account_id=?")) {
      update.setString(1, newHash);
      update.setLong(2, accountId);
      update.executeUpdate();
    }
    syncLoginProfileResetTime(connection, accountId, null);
    return new SecondPasswordOutcome(true, 0, 0, 0, SECOND_PASSWORD_STATE_CONFIGURED, 0L);
  }

  public static SecondPasswordOutcome deleteSecondPassword(
      Connection connection, long accountId, String rawPassword, long nowMs) throws SQLException {
    if (accountId <= 0L) {
      return new SecondPasswordOutcome(
          false, 1, 0, 0, SECOND_PASSWORD_STATE_NOT_CONFIGURED, 0L);
    }
    SecondPasswordRow row = loadSecondPasswordRow(connection, accountId);
    if (row == null || !row.isConfigured() || row.passwordHash().isEmpty()) {
      return new SecondPasswordOutcome(
          false, 1, 0, 0, SECOND_PASSWORD_STATE_NOT_CONFIGURED, 0L);
    }
    long resetMicros = toAppleMicros(row.resetEffectiveAtMs());
    if (row.lockedUntilMs() > nowMs) {
      return new SecondPasswordOutcome(
          false, 1, row.failCount(), 0, SECOND_PASSWORD_STATE_CONFIGURED, resetMicros);
    }
    int baseFailCount =
        (row.lockedUntilMs() > 0L && row.lockedUntilMs() <= nowMs) ? 0 : row.failCount();
    if (!verifySecondPasswordHash(rawPassword, row.passwordHash())) {
      int nextFail = baseFailCount + 1;
      long nextLock =
          nextFail >= SECOND_PASSWORD_MAX_FAILURES
              ? saturatingAddMillis(nowMs, lockoutMillis())
              : 0L;
      updateFailState(connection, accountId, nextFail, nextLock);
      return new SecondPasswordOutcome(
          false, 1, nextFail, 0, SECOND_PASSWORD_STATE_CONFIGURED, resetMicros);
    }
    clearSecondPasswordState(connection, accountId);
    return new SecondPasswordOutcome(true, 0, 0, 0, SECOND_PASSWORD_STATE_CONFIGURED, 0L);
  }

  public static SecondPasswordOutcome requestResetSecondPassword(
      Connection connection, long accountId, long nowMs) throws SQLException {
    if (accountId <= 0L) {
      return new SecondPasswordOutcome(
          false, 1, 0, 0, SECOND_PASSWORD_STATE_NOT_CONFIGURED, 0L);
    }
    SecondPasswordRow row = loadSecondPasswordRow(connection, accountId);
    if (row == null || !row.isConfigured() || row.passwordHash().isEmpty()) {
      return new SecondPasswordOutcome(
          false, 1, 0, 0, SECOND_PASSWORD_STATE_NOT_CONFIGURED, 0L);
    }
    if (row.resetEffectiveAtMs() > 0L) {
      return new SecondPasswordOutcome(
          false,
          1,
          row.failCount(),
          0,
          SECOND_PASSWORD_STATE_CONFIGURED,
          toAppleMicros(row.resetEffectiveAtMs()));
    }
    long cooldownMs = resetCooldownMillis();
    LocalDateTime effectiveUtc = resolveResetEffectiveUtc(nowMs, cooldownMs);
    long effectiveMs = effectiveUtc.toInstant(ZoneOffset.UTC).toEpochMilli();
    String resetIso = effectiveUtc.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
    long resetMicros = LoginProtocolCodec.appleMicroseconds(effectiveUtc);
    try (PreparedStatement update =
        connection.prepareStatement(
            "UPDATE account_secondary_password_state "
                + "SET reset_requested_at_ms=?,reset_effective_at_ms=?,updated_at=CURRENT_TIMESTAMP "
                + "WHERE account_id=?")) {
      update.setLong(1, nowMs);
      update.setLong(2, effectiveMs);
      update.setLong(3, accountId);
      update.executeUpdate();
    }
    syncLoginProfileResetTime(connection, accountId, resetIso);
    return new SecondPasswordOutcome(
        true, 0, row.failCount(), 0, SECOND_PASSWORD_STATE_CONFIGURED, resetMicros);
  }

  public static SecondPasswordOutcome deleteSecondPasswordByReset(
      Connection connection, long accountId, long nowMs) throws SQLException {
    if (accountId <= 0L) {
      return new SecondPasswordOutcome(
          false, 1, 0, 0, SECOND_PASSWORD_STATE_NOT_CONFIGURED, 0L);
    }
    SecondPasswordRow row = loadSecondPasswordRow(connection, accountId);
    if (row == null || !row.isConfigured() || row.passwordHash().isEmpty()) {
      return new SecondPasswordOutcome(
          false, 1, 0, 0, SECOND_PASSWORD_STATE_NOT_CONFIGURED, 0L);
    }
    long resetEffectiveAtMs = row.resetEffectiveAtMs();
    long oldResetMicros = toAppleMicros(resetEffectiveAtMs);
    if (resetEffectiveAtMs <= 0L || nowMs < resetEffectiveAtMs) {
      return new SecondPasswordOutcome(
          false, 1, row.failCount(), 0, SECOND_PASSWORD_STATE_CONFIGURED, oldResetMicros);
    }
    clearSecondPasswordState(connection, accountId);
    return new SecondPasswordOutcome(
        true, 0, 0, 0, SECOND_PASSWORD_STATE_CONFIGURED, oldResetMicros);
  }

  private static void clearSecondPasswordState(Connection connection, long accountId)
      throws SQLException {
    try (PreparedStatement update =
        connection.prepareStatement(
            "UPDATE account_secondary_password_state "
                + "SET is_configured=0,password_hash='',fail_count=0,locked_until_ms=0,"
                + "reset_requested_at_ms=0,reset_effective_at_ms=0,updated_at=CURRENT_TIMESTAMP "
                + "WHERE account_id=?")) {
      update.setLong(1, accountId);
      update.executeUpdate();
    }
    syncSecurityOption(connection, accountId, false);
    syncLoginProfileResetTime(connection, accountId, null);
  }

  private static void updateFailState(
      Connection connection, long accountId, int failCount, long lockedUntilMs) throws SQLException {
    try (PreparedStatement update =
        connection.prepareStatement(
            "UPDATE account_secondary_password_state "
                + "SET fail_count=?,locked_until_ms=?,updated_at=CURRENT_TIMESTAMP "
                + "WHERE account_id=?")) {
      update.setInt(1, failCount);
      update.setLong(2, lockedUntilMs);
      update.setLong(3, accountId);
      update.executeUpdate();
    }
  }

  private static SecondPasswordRow loadSecondPasswordRow(Connection connection, long accountId)
      throws SQLException {
    try (PreparedStatement query =
        connection.prepareStatement(
            "SELECT is_configured,password_hash,fail_count,locked_until_ms,"
                + "reset_requested_at_ms,reset_effective_at_ms "
                + "FROM account_secondary_password_state WHERE account_id=?")) {
      query.setLong(1, accountId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        String hash = rows.getString(2);
        return new SecondPasswordRow(
            rows.getInt(1) != 0,
            hash == null ? "" : hash,
            rows.getInt(3),
            rows.getLong(4),
            rows.getLong(5),
            rows.getLong(6));
      }
    }
  }

  private static void syncSecurityOption(
      Connection connection, long accountId, boolean configured) throws SQLException {
    if (!tableExists(connection, "account_protocol_option")) {
      return;
    }
    String existingPath = null;
    boolean hasOpArray = false;
    try (PreparedStatement check =
        connection.prepareStatement(
            "SELECT json_type(json_value,'$.OP') FROM account_protocol_option WHERE account_id=?")) {
      check.setLong(1, accountId);
      try (ResultSet rows = check.executeQuery()) {
        if (!rows.next()) {
          return;
        }
        hasOpArray = "array".equals(rows.getString(1));
      }
    }
    if (!hasOpArray) {
      return;
    }
    try (PreparedStatement find =
        connection.prepareStatement(
            "SELECT fullkey FROM json_each("
                + "(SELECT json_value FROM account_protocol_option WHERE account_id=?),'$.OP') "
                + "WHERE json_extract(value,'$.Name')='SecondPassword_NotUse' LIMIT 1")) {
      find.setLong(1, accountId);
      try (ResultSet rows = find.executeQuery()) {
        if (rows.next()) {
          existingPath = rows.getString(1);
        }
      }
    }
    String targetValue = configured ? "false" : "true";
    if (existingPath != null) {
      try (PreparedStatement update =
          connection.prepareStatement(
              "UPDATE account_protocol_option "
                  + "SET json_value=json_set(json_value,?,?),updated_at=CURRENT_TIMESTAMP "
                  + "WHERE account_id=?")) {
        update.setString(1, existingPath + ".Value");
        update.setString(2, targetValue);
        update.setLong(3, accountId);
        update.executeUpdate();
      }
    } else {
      try (PreparedStatement insert =
          connection.prepareStatement(
              "UPDATE account_protocol_option "
                  + "SET json_value=json_insert(json_value,'$.OP[#]',"
                  + "json_object('Name','SecondPassword_NotUse','Value',?)),"
                  + "updated_at=CURRENT_TIMESTAMP WHERE account_id=?")) {
        insert.setString(1, targetValue);
        insert.setLong(2, accountId);
        insert.executeUpdate();
      }
    }
  }

  private static void syncLoginProfileResetTime(
      Connection connection, long accountId, String resetIsoOrNull) throws SQLException {
    if (!tableExists(connection, "account_login_profile")) {
      return;
    }
    Set<String> cols = tableColumns(connection, "account_login_profile");
    if (!cols.contains("second_password_reset")) {
      return;
    }
    try (PreparedStatement update =
        connection.prepareStatement(
            "UPDATE account_login_profile SET second_password_reset=? WHERE account_id=?")) {
      if (resetIsoOrNull == null) {
        update.setNull(1, Types.VARCHAR);
      } else {
        update.setString(1, resetIsoOrNull);
      }
      update.setLong(2, accountId);
      update.executeUpdate();
    }
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    try (PreparedStatement query =
        connection.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      query.setString(1, tableName);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static Set<String> tableColumns(Connection connection, String tableName)
      throws SQLException {
    Set<String> cols = new HashSet<>();
    try (PreparedStatement query =
        connection.prepareStatement("SELECT name FROM pragma_table_info(?)")) {
      query.setString(1, tableName);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          cols.add(rows.getString(1));
        }
      }
    }
    return cols;
  }

  private static void ensureColumn(
      Connection connection, Set<String> existingColumns, String columnName, String columnDef)
      throws SQLException {
    if (!existingColumns.contains(columnName)) {
      try (Statement statement = connection.createStatement()) {
        statement.execute(
            "ALTER TABLE account_secondary_password_state ADD COLUMN "
                + columnName
                + " "
                + columnDef);
      }
      existingColumns.add(columnName);
    }
  }

  private static long saturatingAddMillis(long baseMs, long durationMs) {
    if (durationMs > 0L && baseMs > Long.MAX_VALUE - durationMs) {
      return Long.MAX_VALUE;
    }
    if (durationMs < 0L && baseMs < Long.MIN_VALUE - durationMs) {
      return Long.MIN_VALUE;
    }
    return baseMs + durationMs;
  }

  private static LocalDateTime resolveResetEffectiveUtc(long nowMs, long cooldownMs) {
    long rawEffectiveMs = saturatingAddMillis(nowMs, cooldownMs);
    long clampedMs = Math.min(rawEffectiveMs, MAX_RESET_EFFECTIVE_EPOCH_MS);
    LocalDateTime effectiveUtc =
        LocalDateTime.ofInstant(Instant.ofEpochMilli(clampedMs), ZoneOffset.UTC);
    if (cooldownMs > 0L && effectiveUtc.getNano() > 0) {
      effectiveUtc = effectiveUtc.truncatedTo(ChronoUnit.SECONDS).plusSeconds(1);
    } else {
      effectiveUtc = effectiveUtc.truncatedTo(ChronoUnit.SECONDS);
    }
    return effectiveUtc.isAfter(MAX_RESET_EFFECTIVE_UTC) ? MAX_RESET_EFFECTIVE_UTC : effectiveUtc;
  }

  private static long toAppleMicros(long epochMillis) {
    if (epochMillis <= 0L) {
      return 0L;
    }
    long safeEpochMillis = Math.min(epochMillis, MAX_RESET_EFFECTIVE_EPOCH_MS);
    LocalDateTime utc =
        LocalDateTime.ofInstant(Instant.ofEpochMilli(safeEpochMillis), ZoneOffset.UTC)
            .truncatedTo(ChronoUnit.SECONDS);
    return LoginProtocolCodec.appleMicroseconds(utc);
  }

  private static long lockoutMillis() {
    return parsePositiveLongProperty(
        PROP_SECOND_PASSWORD_LOCKOUT_MS, DEFAULT_SECOND_PASSWORD_LOCKOUT_MS);
  }

  private static long resetCooldownMillis() {
    return parseNonNegativeLongProperty(
        PROP_SECOND_PASSWORD_RESET_COOLDOWN_MS, DEFAULT_SECOND_PASSWORD_RESET_COOLDOWN_MS);
  }

  private static long parsePositiveLongProperty(String key, long fallback) {
    String raw = System.getProperty(key);
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      long parsed = Long.parseLong(raw.trim());
      return parsed > 0L ? parsed : fallback;
    } catch (NumberFormatException ignored) {
      return fallback;
    }
  }

  private static long parseNonNegativeLongProperty(String key, long fallback) {
    String raw = System.getProperty(key);
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      long parsed = Long.parseLong(raw.trim());
      return parsed >= 0L ? parsed : fallback;
    } catch (NumberFormatException ignored) {
      return fallback;
    }
  }

  public static String hashSecondPassword(String rawPassword) {
    if (rawPassword == null || rawPassword.isEmpty()) {
      throw new IllegalArgumentException("Second password must not be empty");
    }
    byte[] salt = new byte[PBKDF2_SALT_BYTES];
    SECURE_RANDOM.nextBytes(salt);
    byte[] derived = derivePbkdf2(rawPassword, salt, PBKDF2_ITERATIONS, PBKDF2_KEY_BITS);
    return HASH_PREFIX
        + "$"
        + PBKDF2_ITERATIONS
        + "$"
        + Base64.getEncoder().encodeToString(salt)
        + "$"
        + Base64.getEncoder().encodeToString(derived);
  }

  public static boolean verifySecondPasswordHash(String rawPassword, String storedHash) {
    if (rawPassword == null || rawPassword.isEmpty() || storedHash == null || storedHash.isEmpty()) {
      return false;
    }
    String[] parts = storedHash.split("\\$");
    if (parts.length != 4 || !HASH_PREFIX.equals(parts[0])) {
      return false;
    }
    int iterations;
    byte[] salt;
    byte[] expected;
    try {
      iterations = Integer.parseInt(parts[1]);
      if (iterations <= 0) {
        return false;
      }
      salt = Base64.getDecoder().decode(parts[2]);
      expected = Base64.getDecoder().decode(parts[3]);
    } catch (IllegalArgumentException malformed) {
      return false;
    }
    if (salt.length == 0 || expected.length == 0) {
      return false;
    }
    byte[] actual = derivePbkdf2(rawPassword, salt, iterations, expected.length * 8);
    return MessageDigest.isEqual(expected, actual);
  }

  private static byte[] derivePbkdf2(
      String rawPassword, byte[] salt, int iterations, int keyBits) {
    PBEKeySpec spec = new PBEKeySpec(rawPassword.toCharArray(), salt, iterations, keyBits);
    try {
      SecretKeyFactory factory = SecretKeyFactory.getInstance(PBKDF2_ALGORITHM);
      return factory.generateSecret(spec).getEncoded();
    } catch (GeneralSecurityException failure) {
      throw new IllegalStateException("PBKDF2WithHmacSHA256 unavailable", failure);
    } finally {
      spec.clearPassword();
    }
  }

  public boolean updateAnonymityState(long accountId, boolean anonymous) {
    return updateAnonymity(this.db, accountId, anonymous);
  }

  public Optional<Boolean> readAnonymityState(long accountId) {
    if (accountId <= 0) {
      return Optional.empty();
    }
    try (var connection = db.open();
        var query =
            connection.prepareStatement(
                "SELECT is_anonymity FROM account_login_profile WHERE account_id=?")) {
      query.setLong(1, accountId);
      try (var rows = query.executeQuery()) {
        return rows.next() ? Optional.of(rows.getInt(1) != 0) : Optional.empty();
      }
    } catch (SQLException failure) {
      if (isMissingSchema(failure)) {
        return Optional.empty();
      }
      throw new IllegalStateException("Read anonymity state failed", failure);
    }
  }

  public static boolean isMissingSchemaThrowable(Throwable failure) {
    for (Throwable current = failure; current != null; current = current.getCause()) {
      if (current instanceof SQLException sqlFailure && isMissingSchema(sqlFailure)) {
        return true;
      }
    }
    return false;
  }

  private static boolean isMissingSchema(SQLException failure) {
    String msg = failure.getMessage();
    if (msg == null) {
      return false;
    }
    String lower = msg.toLowerCase(Locale.ROOT);
    return lower.contains("no such table") || lower.contains("no such column");
  }

  public int dyePoints(long account) {
    try (var connection = db.open()) {
      return dyePoints(connection, account);
    } catch (SQLException failure) {
      throw new IllegalStateException("Read dye points failed", failure);
    }
  }

  private static int dyePoints(Connection connection, long account) throws SQLException {
    try (var query = connection.prepareStatement("SELECT points FROM account_dye_point WHERE account_id=?")) {
      query.setLong(1, account);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  public DyePurchase buyDye(long account, long product) {
    return buyDye(account, -1L, product, null);
  }

  public DyePurchase buyDye(long account, long characterId, long product) {
    return buyDye(account, characterId, product, null);
  }

  public static String resolveDyeRequestKey(
      org.jfzr.economy.zenith.CashPointJournal.ReplayKeyWindow window,
      long account,
      long characterId,
      long product) {
    return resolveDyeRequestKey(window, account, characterId, Long.toString(account), product);
  }

  public static String resolveDyeRequestKey(
      org.jfzr.economy.zenith.CashPointJournal.ReplayKeyWindow window,
      long account,
      long characterId,
      String scope,
      long product) {
    if (window == null) {
      return null;
    }
    String actorKey = account + ":" + characterId;
    String safeScope = (scope == null || scope.isBlank()) ? Long.toString(account) : scope;
    return window.resolve("dye-e036", actorKey, safeScope, Long.toString(product));
  }

  public DyePurchase buyDye(long account, long characterId, long product, String requestKey) {
    try (var connection = db.open(); var write = WriteTxn.withFiveSecondWait(connection)) {
      int before = dyePoints(connection, account);
      int cash = readDyeAccountCash(connection, account);
      var offer = dyeOffer(connection, product);
      if (offer == null
          || offer.points <= 0
          || offer.policy.effectivePrice() <= 0
          || !InventoryCapacityDao.isDirectPolicyAllowed(
              connection, offer.policy, account, characterId, product, false)
          || cash < offer.policy.effectivePrice()
          || (long) before + offer.points > Integer.MAX_VALUE) {
        return new DyePurchase(false, before, before, 0, cash);
      }
      if (!InventoryCapacityDao.reserveDirectStock(connection, product, offer.policy)) {
        return new DyePurchase(false, before, before, 0, cash);
      }
      int price = offer.policy.effectivePrice();
      int after = Math.addExact(before, offer.points);
      int cashAfter = cash - price;
      debitDyeCurrency(connection, account, price, cashAfter, after, requestKey);
      recordDyePurchase(connection, account, product, offer.points, price, before, after);
      write.commit();
      return new DyePurchase(true, before, after, price, cashAfter);
    } catch (SQLException failure) {
      throw new IllegalStateException("Purchase dye points failed", failure);
    }
  }

  private static int readDyeAccountCash(Connection connection, long account) throws SQLException {
    try (var query = connection.prepareStatement("SELECT cash_point FROM account WHERE id=?")) {
      query.setLong(1, account);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown purchase account");
        }
        return rows.getInt(1);
      }
    }
  }

  private record DyeOffer(int points, InventoryCapacityDao.DirectPolicy policy) {}

  private static DyeOffer dyeOffer(Connection connection, long product) throws SQLException {
    var cols = InventoryCapacityDao.tableColumns(connection, "direct_purchase_product");
    String sql = "SELECT d.points,p.price,p.discount_price,"
        + InventoryCapacityDao.policySelectColumns(cols)
        + " FROM dye_point_product d JOIN direct_purchase_product p ON p.oid_product=d.oid_product"
        + " WHERE d.oid_product=? AND p.enabled=1 AND p.is_cash_usable=1";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, product);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        var policy = InventoryCapacityDao.readDirectPolicy(
            rows, 4, rows.getInt(2), rows.getInt(3), cols.contains("sold_count"));
        return new DyeOffer(rows.getInt(1), policy);
      }
    }
  }

  private static void debitDyeCurrency(
      Connection connection, long account, int price, int cashAfter, int after, String requestKey)
      throws SQLException {
    String debit = "UPDATE account SET cash_point=cash_point-? WHERE id=? AND cash_point>=?";
    try (var update = connection.prepareStatement(debit)) {
      update.setInt(1, price);
      update.setLong(2, account);
      update.setInt(3, price);
      if (update.executeUpdate() != 1) {
        throw new IllegalStateException("Dye purchase cash changed");
      }
    }
    org.jfzr.economy.zenith.CashPointJournal.consume(
        connection, 0xE036, requestKey, account, "dye_point", price, 0L, cashAfter, 0L);
    String credit = "INSERT INTO account_dye_point VALUES(?,?) "
        + "ON CONFLICT(account_id) DO UPDATE SET points=excluded.points";
    try (var update = connection.prepareStatement(credit)) {
      update.setLong(1, account);
      update.setInt(2, after);
      if (update.executeUpdate() != 1) {
        throw new IllegalStateException("Dye points were not saved");
      }
    }
  }

  private static void recordDyePurchase(
      Connection connection, long account, long product, int points, int price, int before, int after)
      throws SQLException {
    String sql = "INSERT INTO dye_point_purchase(account_id,oid_product,cash_cost,points_added,old_points,new_points)"
        + " VALUES(?,?,?,?,?,?)";
    try (var insert = connection.prepareStatement(sql)) {
      insert.setLong(1, account);
      insert.setLong(2, product);
      insert.setInt(3, price);
      insert.setInt(4, points);
      insert.setInt(5, before);
      insert.setInt(6, after);
      if (insert.executeUpdate() != 1) {
        throw new IllegalStateException("Dye purchase receipt was not recorded");
      }
    }
  }

  public record DyePurchase(boolean success, int before, int after, int price, int cash) {}

  public record Fatigue(int base, int membership, int baseMax, int membershipMax, int spent) {}

  static boolean withinLimitWeek(String raw, DayOfWeek currentDay) {
    if (raw == null || raw.isBlank()) {
      return true;
    }
    EnumSet<DayOfWeek> allowed = EnumSet.noneOf(DayOfWeek.class);
    for (String token : raw.trim().split("[,;|/\\s]+")) {
      if (token.isEmpty() || !addDayToken(allowed, token)) {
        return false;
      }
    }
    return !allowed.isEmpty() && allowed.contains(currentDay);
  }

  private static boolean addDayToken(EnumSet<DayOfWeek> target, String token) {
    int dash = token.indexOf('-');
    if (dash < 0) {
      DayOfWeek day = parseDayOfWeek(token);
      if (day == null) {
        return false;
      }
      target.add(day);
      return true;
    }
    DayOfWeek start = parseDayOfWeek(token.substring(0, dash));
    DayOfWeek end = parseDayOfWeek(token.substring(dash + 1));
    if (start == null || end == null) {
      return false;
    }
    DayOfWeek cursor = start;
    target.add(cursor);
    while (cursor != end) {
      cursor = cursor.plus(1);
      target.add(cursor);
    }
    return true;
  }

  private static DayOfWeek parseDayOfWeek(String raw) {
    return switch (raw.trim().toUpperCase(Locale.ROOT)) {
      case "1", "MON", "MONDAY" -> DayOfWeek.MONDAY;
      case "2", "TUE", "TUES", "TUESDAY" -> DayOfWeek.TUESDAY;
      case "3", "WED", "WEDNESDAY" -> DayOfWeek.WEDNESDAY;
      case "4", "THU", "THUR", "THURS", "THURSDAY" -> DayOfWeek.THURSDAY;
      case "5", "FRI", "FRIDAY" -> DayOfWeek.FRIDAY;
      case "6", "SAT", "SATURDAY" -> DayOfWeek.SATURDAY;
      case "0", "7", "SUN", "SUNDAY" -> DayOfWeek.SUNDAY;
      default -> null;
    };
  }

  static boolean withinLimitTime(String raw, LocalTime currentTime) {
    if (raw == null || raw.isBlank()) {
      return true;
    }
    boolean matched = false;
    for (String window : raw.trim().split("[,;]+")) {
      String trimmed = window.trim();
      if (trimmed.isEmpty()) {
        return false;
      }
      Boolean hit = matchesTimeWindow(trimmed, currentTime);
      if (hit == null) {
        return false;
      }
      if (hit) {
        matched = true;
      }
    }
    return matched;
  }

  private static Boolean matchesTimeWindow(String window, LocalTime currentTime) {
    int sep = window.indexOf('-');
    if (sep < 0) {
      sep = window.indexOf('~');
    }
    if (sep <= 0 || sep >= window.length() - 1) {
      return null;
    }
    LocalTime start = parseClockTime(window.substring(0, sep));
    LocalTime end = parseClockTime(window.substring(sep + 1));
    if (start == null || end == null) {
      return null;
    }
    if (!start.isAfter(end)) {
      return !currentTime.isBefore(start) && !currentTime.isAfter(end);
    }
    return !currentTime.isBefore(start) || !currentTime.isAfter(end);
  }

  private static LocalTime parseClockTime(String raw) {
    String value = raw.trim();
    if ("24:00".equals(value) || "24:00:00".equals(value)) {
      return LocalTime.MAX;
    }
    try {
      return value.chars().filter(ch -> ch == ':').count() == 2
          ? LocalTime.parse(value, CLOCK_SEC)
          : LocalTime.parse(value, CLOCK_MIN);
    } catch (DateTimeParseException invalid) {
      return null;
    }
  }
}
