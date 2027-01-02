/* 【模块职责】维护账号级持久化人机验证码挑战签发、常量时间校验、失败轮换与冷却限流状态。
 * 【上游入口与下游输出】P12EventSessionService 签发 0x8A67、校验 0xABA7 并在活动写路由执行门控，持久化至 p12_captcha_gate_state。
 * 【线程模型与不变量】按 scope_key 同步串行更新状态；无有效挑战时 fail-closed，挂起与冷却状态跨切角、超期与重启持续生效。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改状态机或持久化契约后运行 P12EventCaptchaGateRegression 与 P12SessionSecurityAndLogoffRegression。
 */

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

final class P12SessionCaptchaStore {
  static final int RESULT_OK = 0;
  static final int RESULT_INVALID = 1;
  static final int RESULT_COOLDOWN = 2;
  static final int MAX_FAILURES_BEFORE_COOLDOWN = 3;
  static final int COOLDOWN_SECONDS = 30;
  static final long CHALLENGE_TTL_MS = 5L * 60L * 1000L;

  private static final int KEY_LENGTH = 6;
  private static final int MAX_TRACKED_CHALLENGES = 16_384;
  private static final char[] ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ".toCharArray();
  private static final SecureRandom SECURE_RANDOM = new SecureRandom();
  private static final String DDL_CAPTCHA_GATE_STATE =
      "CREATE TABLE IF NOT EXISTS p12_captcha_gate_state ("
          + "scope_key TEXT PRIMARY KEY, "
          + "pending INTEGER NOT NULL CHECK(pending IN (0, 1)), "
          + "fail_count INTEGER NOT NULL DEFAULT 0 CHECK(fail_count >= 0), "
          + "cooldown_until_ms INTEGER NOT NULL DEFAULT 0 CHECK(cooldown_until_ms >= 0), "
          + "expires_at_ms INTEGER NOT NULL DEFAULT 0 CHECK(expires_at_ms >= 0), "
          + "updated_at INTEGER NOT NULL)";
  private static final String UPSERT_STATE_SQL =
      "INSERT INTO p12_captcha_gate_state "
          + "(scope_key, pending, fail_count, cooldown_until_ms, expires_at_ms, updated_at) "
          + "VALUES (?, ?, ?, ?, ?, ?) "
          + "ON CONFLICT(scope_key) DO UPDATE SET "
          + "pending=excluded.pending, fail_count=excluded.fail_count, "
          + "cooldown_until_ms=excluded.cooldown_until_ms, "
          + "expires_at_ms=excluded.expires_at_ms, updated_at=excluded.updated_at";
  private static final String SELECT_STATE_SQL =
      "SELECT pending, fail_count, cooldown_until_ms, expires_at_ms "
          + "FROM p12_captcha_gate_state WHERE scope_key=?";

  private static final WeakHashMap<Database, Boolean> SCHEMA_READY = new WeakHashMap<>();
  private static final ConcurrentHashMap<String, ChallengeState> CHALLENGES =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<Integer, String> CHAR_TO_SCOPE = new ConcurrentHashMap<>();
  private static volatile LongSupplier clockMs = System::currentTimeMillis;

  private static final class ChallengeState {
    boolean pending;
    String expectedKey = "";
    long expiresAtMs;
    int failCount;
    long cooldownUntilMs;
  }

  private record StateSnapshot(
      boolean pending, int failCount, long cooldownUntilMs, long expiresAtMs, long updatedAt) {}

  private P12SessionCaptchaStore() {}

  static void setClockForTest(LongSupplier customClock) {
    clockMs = customClock == null ? System::currentTimeMillis : customClock;
  }

  static void clearAllForTest() {
    CHALLENGES.clear();
    CHAR_TO_SCOPE.clear();
  }

  static void clearCharacter(int characterId) {
    if (characterId <= 0) {
      return;
    }
    String mappedScope = CHAR_TO_SCOPE.remove(characterId);
    if (mappedScope != null) {
      clearScopeInMemory(mappedScope);
    }
    String charScope = "char:" + characterId;
    if (!charScope.equals(mappedScope)) {
      clearScopeInMemory(charScope);
    }
  }

  static boolean hasPending(int characterId) {
    if (characterId <= 0) {
      return false;
    }
    String mappedScope = CHAR_TO_SCOPE.get(characterId);
    if (mappedScope != null && isPendingInMemory(mappedScope)) {
      return true;
    }
    String charScope = "char:" + characterId;
    return !charScope.equals(mappedScope) && isPendingInMemory(charScope);
  }

  static boolean isBlocked(P12WaveStateDao stateDao, int characterId, Session clientSession) {
    if (characterId <= 0 && (clientSession == null || clientSession.accountId() <= 0L)) {
      return false;
    }
    long now = clockMs.getAsLong();
    String primaryScope = resolveScopeKey(stateDao, clientSession, characterId);
    if (isScopeBlocked(stateDao, primaryScope, now)) {
      return true;
    }
    String charScope = "char:" + characterId;
    return characterId > 0 && !charScope.equals(primaryScope)
        && isScopeBlocked(stateDao, charScope, now);
  }

  static boolean hasActiveKey(P12WaveStateDao stateDao, int characterId, Session clientSession) {
    if (characterId <= 0 && (clientSession == null || clientSession.accountId() <= 0L)) {
      return false;
    }
    long now = clockMs.getAsLong();
    String primaryScope = resolveScopeKey(stateDao, clientSession, characterId);
    if (hasActiveKeyInMemory(primaryScope, now)) {
      return true;
    }
    String charScope = "char:" + characterId;
    return characterId > 0 && !charScope.equals(primaryScope)
        && hasActiveKeyInMemory(charScope, now);
  }

  static String resolveScopeKey(P12WaveStateDao stateDao, Session clientSession, int characterId) {
    if (clientSession != null && clientSession.accountId() > 0L) {
      String scope = "aid:" + clientSession.accountId();
      if (characterId > 0) {
        CHAR_TO_SCOPE.put(characterId, scope);
      }
      return scope;
    }
    if (characterId > 0) {
      String cached = CHAR_TO_SCOPE.get(characterId);
      if (cached != null && cached.startsWith("aid:")) {
        return cached;
      }
      long accountId = lookupAccountId(stateDao, characterId);
      if (accountId > 0L) {
        String scope = "aid:" + accountId;
        CHAR_TO_SCOPE.put(characterId, scope);
        return scope;
      }
    }
    String fallback = "char:" + characterId;
    if (characterId > 0) {
      CHAR_TO_SCOPE.putIfAbsent(characterId, fallback);
    }
    return fallback;
  }

  static Packet issueChallenge(P12WaveStateDao stateDao, int characterId, String explicitKey) {
    return issueChallenge(stateDao, null, characterId, explicitKey);
  }

  static Packet issueChallenge(
      P12WaveStateDao stateDao, Session clientSession, int characterId, String explicitKey) {
    if (characterId <= 0) {
      throw new IllegalArgumentException("characterId must be positive");
    }
    evictIfOversized();
    String key = normalizeKey(explicitKey);
    if (key.isEmpty()) {
      key = generateKey();
    }
    long now = clockMs.getAsLong();
    String scopeKey = resolveScopeKey(stateDao, clientSession, characterId);
    ChallengeState state = getOrLoadState(stateDao, scopeKey);
    if (state == null) {
      state = CHALLENGES.computeIfAbsent(scopeKey, ignored -> new ChallengeState());
    }
    StateSnapshot snapshot;
    synchronized (state) {
      boolean preservePenalty = state.pending || now < state.cooldownUntilMs;
      state.pending = true;
      state.expectedKey = key;
      state.expiresAtMs = now + CHALLENGE_TTL_MS;
      if (!preservePenalty) {
        state.failCount = 0;
        state.cooldownUntilMs = 0L;
      }
      snapshot = new StateSnapshot(true, state.failCount, state.cooldownUntilMs, state.expiresAtMs, now);
    }
    persistState(stateDao, scopeKey, snapshot);
    if (stateDao != null) {
      stateDao.putPreference(characterId, "captcha_validated", "false");
    }
    return P12BinaryWireCodec.encodeS2c(
        P12EventSessionService.OP_ISSUE_CAPTCHA, Map.of("Key", key));
  }

  static void validate(
      P12WaveStateDao stateDao, int characterId, Session clientSession,
      Packet packet, Map<String, Object> overrides) {
    if (characterId <= 0) {
      fillReply(overrides, RESULT_INVALID, 0, 0, "");
      return;
    }
    long now = clockMs.getAsLong();
    String scopeKey = resolveEffectiveScopeForValidate(stateDao, clientSession, characterId, now);
    ChallengeState state = getOrLoadState(stateDao, scopeKey);
    if (state == null) {
      fillReply(overrides, RESULT_INVALID, 0, 0, "");
      return;
    }
    String submitted = normalizeKey(extractSubmittedAnswer(packet));
    boolean passed = false;
    StateSnapshot snapshot;
    synchronized (state) {
      if (!state.pending && now >= state.cooldownUntilMs) {
        fillReply(overrides, RESULT_INVALID, state.failCount, 0, "");
        return;
      }
      if (now < state.cooldownUntilMs) {
        int remainSec = (int) Math.max(1L, (state.cooldownUntilMs - now + 999L) / 1000L);
        fillReply(overrides, RESULT_COOLDOWN, state.failCount, remainSec, "");
        return;
      }
      if (state.expectedKey == null || state.expectedKey.isEmpty() || now > state.expiresAtMs) {
        String rotated = rotateKeyLocked(state, now);
        state.pending = true;
        fillReply(overrides, RESULT_INVALID, state.failCount, 0, rotated);
      } else if (!submitted.isEmpty() && constantTimeEquals(state.expectedKey, submitted)) {
        CHALLENGES.remove(scopeKey, state);
        resetStateLocked(state);
        fillReply(overrides, RESULT_OK, 0, 0, "");
        passed = true;
      } else {
        handleMismatchLocked(state, now, overrides);
        state.pending = true;
      }
      snapshot = new StateSnapshot(
          state.pending, state.failCount, state.cooldownUntilMs, state.expiresAtMs, now);
    }
    persistState(stateDao, scopeKey, snapshot);
    if (passed) {
      if (stateDao != null) {
        stateDao.putPreference(characterId, "captcha_validated", "true");
      }
      FairPlayReportBridge.clearHighRisk(clientSession);
    } else if (stateDao != null) {
      stateDao.putPreference(characterId, "captcha_validated", "false");
    }
  }

  private static String resolveEffectiveScopeForValidate(
      P12WaveStateDao stateDao, Session clientSession, int characterId, long now) {
    String primaryScope = resolveScopeKey(stateDao, clientSession, characterId);
    if (isScopeBlocked(stateDao, primaryScope, now)) {
      return primaryScope;
    }
    String charScope = "char:" + characterId;
    if (!charScope.equals(primaryScope) && isScopeBlocked(stateDao, charScope, now)) {
      return charScope;
    }
    return primaryScope;
  }

  private static boolean isScopeBlocked(P12WaveStateDao stateDao, String scopeKey, long now) {
    ChallengeState state = getOrLoadState(stateDao, scopeKey);
    if (state == null) {
      return false;
    }
    synchronized (state) {
      return state.pending || now < state.cooldownUntilMs;
    }
  }

  private static ChallengeState getOrLoadState(P12WaveStateDao stateDao, String scopeKey) {
    ChallengeState cached = CHALLENGES.get(scopeKey);
    if (cached != null) {
      return cached;
    }
    StateSnapshot persisted = loadStateFromDb(stateDao, scopeKey);
    if (persisted == null) {
      return null;
    }
    if (!persisted.pending() && clockMs.getAsLong() >= persisted.cooldownUntilMs()) {
      return null;
    }
    return CHALLENGES.computeIfAbsent(scopeKey, ignored -> {
      ChallengeState loaded = new ChallengeState();
      loaded.pending = persisted.pending();
      loaded.failCount = persisted.failCount();
      loaded.cooldownUntilMs = persisted.cooldownUntilMs();
      loaded.expiresAtMs = persisted.expiresAtMs();
      return loaded;
    });
  }

  private static void ensureSchema(P12WaveStateDao stateDao) {
    if (stateDao == null || stateDao.database() == null) {
      return;
    }
    Database db = stateDao.database();
    synchronized (SCHEMA_READY) {
      if (Boolean.TRUE.equals(SCHEMA_READY.get(db))) {
        return;
      }
      stateDao.runAtomic(true, conn -> {
        try (Statement stmt = conn.createStatement()) {
          stmt.execute(DDL_CAPTCHA_GATE_STATE);
        }
        return Boolean.TRUE;
      });
      SCHEMA_READY.put(db, Boolean.TRUE);
    }
  }

  private static void persistState(
      P12WaveStateDao stateDao, String scopeKey, StateSnapshot snapshot) {
    if (stateDao == null || stateDao.database() == null || snapshot == null) {
      return;
    }
    ensureSchema(stateDao);
    stateDao.runAtomic(true, conn -> {
      try (PreparedStatement stmt = conn.prepareStatement(UPSERT_STATE_SQL)) {
        stmt.setString(1, scopeKey);
        stmt.setInt(2, snapshot.pending() ? 1 : 0);
        stmt.setInt(3, snapshot.failCount());
        stmt.setLong(4, snapshot.cooldownUntilMs());
        stmt.setLong(5, snapshot.expiresAtMs());
        stmt.setLong(6, snapshot.updatedAt());
        stmt.executeUpdate();
      }
      return Boolean.TRUE;
    });
  }

  private static StateSnapshot loadStateFromDb(P12WaveStateDao stateDao, String scopeKey) {
    if (stateDao == null || stateDao.database() == null) {
      return null;
    }
    ensureSchema(stateDao);
    return stateDao.runRead(conn -> {
      try (PreparedStatement stmt = conn.prepareStatement(SELECT_STATE_SQL)) {
        stmt.setString(1, scopeKey);
        try (ResultSet rs = stmt.executeQuery()) {
          if (!rs.next()) {
            return null;
          }
          return new StateSnapshot(rs.getInt(1) != 0, rs.getInt(2), rs.getLong(3), rs.getLong(4), 0L);
        }
      }
    });
  }

  private static long lookupAccountId(P12WaveStateDao stateDao, int characterId) {
    if (stateDao == null || stateDao.database() == null || characterId <= 0) {
      return -1L;
    }
    return stateDao.runRead(conn -> {
      if (!tableExists(conn, "game_character")) {
        return -1L;
      }
      try (PreparedStatement stmt = conn.prepareStatement("SELECT account_id FROM game_character WHERE id=?")) {
        stmt.setInt(1, characterId);
        try (ResultSet rs = stmt.executeQuery()) {
          return rs.next() ? rs.getLong(1) : -1L;
        }
      }
    });
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    try (PreparedStatement query = connection.prepareStatement(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      query.setString(1, tableName);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void clearScopeInMemory(String scopeKey) {
    ChallengeState state = CHALLENGES.remove(scopeKey);
    if (state != null) {
      synchronized (state) {
        resetStateLocked(state);
      }
    }
  }

  private static void resetStateLocked(ChallengeState state) {
    state.pending = false;
    state.expectedKey = "";
    state.expiresAtMs = 0L;
    state.failCount = 0;
    state.cooldownUntilMs = 0L;
  }

  private static boolean isPendingInMemory(String scopeKey) {
    ChallengeState state = CHALLENGES.get(scopeKey);
    if (state == null) {
      return false;
    }
    synchronized (state) {
      return state.pending;
    }
  }

  private static boolean hasActiveKeyInMemory(String scopeKey, long now) {
    ChallengeState state = CHALLENGES.get(scopeKey);
    if (state == null) {
      return false;
    }
    synchronized (state) {
      return state.pending && state.expectedKey != null && !state.expectedKey.isEmpty()
          && now <= state.expiresAtMs;
    }
  }

  private static void handleMismatchLocked(
      ChallengeState state, long now, Map<String, Object> overrides) {
    state.failCount++;
    String rotated = rotateKeyLocked(state, now);
    if (state.failCount >= MAX_FAILURES_BEFORE_COOLDOWN) {
      state.cooldownUntilMs = now + COOLDOWN_SECONDS * 1000L;
      fillReply(overrides, RESULT_COOLDOWN, state.failCount, COOLDOWN_SECONDS, rotated);
      return;
    }
    fillReply(overrides, RESULT_INVALID, state.failCount, 0, rotated);
  }

  private static String rotateKeyLocked(ChallengeState state, long now) {
    String nextKey = generateKey();
    state.expectedKey = nextKey;
    state.expiresAtMs = now + CHALLENGE_TTL_MS;
    return nextKey;
  }

  private static void fillReply(
      Map<String, Object> overrides, int result, int failCount, int remainSeconds, String newKey) {
    overrides.put("Result", result);
    overrides.put("FailCount", failCount);
    overrides.put("RemainSeconds", remainSeconds);
    overrides.put("NewCaptchaKey", newKey);
  }

  private static String extractSubmittedAnswer(Packet packet) {
    if (packet == null || packet.body() == null || packet.body().length == 0) {
      return "";
    }
    return P12WireDecoders.tryReadWideString(packet.body());
  }

  private static String normalizeKey(String raw) {
    return raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
  }

  private static boolean constantTimeEquals(String expected, String submitted) {
    return MessageDigest.isEqual(
        expected.getBytes(StandardCharsets.UTF_8), submitted.getBytes(StandardCharsets.UTF_8));
  }

  private static String generateKey() {
    char[] chars = new char[KEY_LENGTH];
    for (int i = 0; i < KEY_LENGTH; i++) {
      chars[i] = ALPHABET[SECURE_RANDOM.nextInt(ALPHABET.length)];
    }
    return new String(chars);
  }

  private static void evictIfOversized() {
    if (CHALLENGES.size() < MAX_TRACKED_CHALLENGES) {
      return;
    }
    long now = clockMs.getAsLong();
    CHALLENGES.entrySet().removeIf(entry -> {
      ChallengeState state = entry.getValue();
      synchronized (state) {
        return !state.pending && now >= state.cooldownUntilMs;
      }
    });
  }
}
