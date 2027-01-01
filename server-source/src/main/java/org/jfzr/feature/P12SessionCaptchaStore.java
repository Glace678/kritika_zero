/* 【模块职责】维护账号级人机验证码挑战签发、常量时间校验、失败轮换与冷却限流状态，并在 TTL 过期后保持 fail-closed 挂起阻断。
 * 【上游入口与下游输出】P12EventSessionService 签发 0x8A67 并校验 0xABA7，联动 L054_CaptchaGateGuard 与 FairPlayReportBridge 同步门控与高风险标记。
 * 【线程模型与不变量】按账号键（无账号时回退角色键）同步串行更新状态；无有效挑战时默认 fail-closed，TTL 过期不自动放行，冷却期内拒绝任何提交。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改状态机或冷却参数后运行 GameHandlerCaptchaGateRegression、L054_CaptchaGateGuardTest 与 P12SessionSecurityAndLogoffRegression。
 */

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L054_CaptchaGateGuard;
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
  private static final ConcurrentHashMap<String, ChallengeState> CHALLENGES =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<Integer, String> CHAR_TO_KEY =
      new ConcurrentHashMap<>();
  private static volatile LongSupplier clockMs = System::currentTimeMillis;

  private static final class ChallengeState {
    String expectedKey;
    long expiresAtMs;
    int failCount;
    long cooldownUntilMs;
  }

  private P12SessionCaptchaStore() {}

  static void setClockForTest(LongSupplier customClock) {
    clockMs = customClock == null ? System::currentTimeMillis : customClock;
  }

  static void clearAllForTest() {
    CHALLENGES.clear();
    CHAR_TO_KEY.clear();
  }

  static boolean hasIdentity(Session session) {
    return sessionKey(session) != null;
  }

  static void clearCharacter(int characterId) {
    if (characterId <= 0) {
      return;
    }
    clearKey(charKey(characterId));
    String mapped = CHAR_TO_KEY.remove(characterId);
    if (mapped != null) {
      clearKey(mapped);
    }
  }

  static void clearAccount(Session session) {
    String key = sessionKey(session);
    if (key != null) {
      clearKey(key);
    }
    if (session != null && session.characterId() > 0) {
      clearKey(charKey(session.characterId()));
      CHAR_TO_KEY.remove(session.characterId());
    }
  }

  static boolean hasPending(int characterId) {
    if (characterId <= 0) {
      return false;
    }
    if (isStatePending(CHALLENGES.get(charKey(characterId)))) {
      return true;
    }
    String mapped = CHAR_TO_KEY.get(characterId);
    return mapped != null && isStatePending(CHALLENGES.get(mapped));
  }

  static boolean hasPending(Session session) {
    if (session == null) {
      return false;
    }
    String key = sessionKey(session);
    if (key != null && isStatePending(CHALLENGES.get(key))) {
      return true;
    }
    return session.characterId() > 0 && hasPending(session.characterId());
  }

  static boolean hasUnexpiredPending(Session session) {
    if (session == null) {
      return false;
    }
    ChallengeState state = lookupState(session, session.characterId());
    if (state == null) {
      return false;
    }
    synchronized (state) {
      long now = clockMs.getAsLong();
      return state.expectedKey != null && !state.expectedKey.isEmpty() && now <= state.expiresAtMs;
    }
  }

  static Packet issueChallenge(P12WaveStateDao stateDao, int characterId, String explicitKey) {
    if (characterId <= 0) {
      throw new IllegalArgumentException("characterId must be positive");
    }
    return issueForKey(stateDao, charKey(characterId), characterId, null, explicitKey);
  }

  static Packet issueChallenge(P12WaveStateDao stateDao, Session session, String explicitKey) {
    String key = sessionKey(session);
    if (key == null) {
      throw new IllegalArgumentException("session must have account or positive characterId");
    }
    int characterId = session.characterId();
    if (characterId > 0) {
      CHAR_TO_KEY.put(characterId, key);
    }
    Packet packet = issueForKey(stateDao, key, characterId, session, explicitKey);
    L054_CaptchaGateGuard.onCaptchaIssued(session);
    return packet;
  }

  private static Packet issueForKey(
      P12WaveStateDao stateDao,
      String storeKey,
      int characterId,
      Session session,
      String explicitKey) {
    evictIfOversized();
    String key = normalizeKey(explicitKey);
    if (key.isEmpty()) {
      key = generateKey();
    }
    long now = clockMs.getAsLong();
    ChallengeState state = CHALLENGES.computeIfAbsent(storeKey, ignored -> new ChallengeState());
    synchronized (state) {
      state.expectedKey = key;
      state.expiresAtMs = now + CHALLENGE_TTL_MS;
      state.failCount = 0;
      state.cooldownUntilMs = 0L;
    }
    if (stateDao != null && characterId > 0) {
      stateDao.putPreference(characterId, "captcha_validated", "false");
    }
    return P12BinaryWireCodec.encodeS2c(
        P12EventSessionService.OP_ISSUE_CAPTCHA, Map.of("Key", key));
  }

  static void validate(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    String resolvedKey = resolveChallengeKey(clientSession, characterId);
    ChallengeState state = resolvedKey == null ? null : CHALLENGES.get(resolvedKey);
    if (state == null) {
      fillReply(overrides, RESULT_INVALID, 0, 0, "");
      return;
    }
    String submitted = normalizeKey(extractSubmittedAnswer(packet));
    long now = clockMs.getAsLong();
    boolean passed;
    boolean wrongAnswer = false;
    synchronized (state) {
      if (state.expectedKey == null || state.expectedKey.isEmpty()) {
        fillReply(overrides, RESULT_INVALID, state.failCount, 0, "");
        return;
      }
      if (now < state.cooldownUntilMs) {
        int remainSec = (int) Math.max(1L, (state.cooldownUntilMs - now + 999L) / 1000L);
        fillReply(overrides, RESULT_COOLDOWN, state.failCount, remainSec, "");
        return;
      }
      if (now > state.expiresAtMs) {
        String rotated = rotateKeyLocked(state, now);
        fillReply(overrides, RESULT_INVALID, state.failCount, 0, rotated);
        passed = false;
      } else if (!submitted.isEmpty() && constantTimeEquals(state.expectedKey, submitted)) {
        CHALLENGES.remove(resolvedKey, state);
        removeCharAliasesForKey(resolvedKey);
        state.expectedKey = "";
        state.failCount = 0;
        state.cooldownUntilMs = 0L;
        fillReply(overrides, RESULT_OK, 0, 0, "");
        passed = true;
      } else {
        handleMismatchLocked(state, now, overrides);
        passed = false;
        wrongAnswer = true;
      }
    }
    finishValidation(stateDao, characterId, clientSession, passed, wrongAnswer);
  }

  private static void finishValidation(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      boolean passed,
      boolean wrongAnswer) {
    if (passed) {
      if (stateDao != null && characterId > 0) {
        stateDao.putPreference(characterId, "captcha_validated", "true");
      }
      L054_CaptchaGateGuard.onCaptchaValidated(clientSession);
      FairPlayReportBridge.clearHighRisk(clientSession);
      return;
    }
    if (stateDao != null && characterId > 0) {
      stateDao.putPreference(characterId, "captcha_validated", "false");
    }
    if (wrongAnswer && clientSession != null) {
      L054_CaptchaGateGuard.recordFailure(clientSession);
    }
  }

  private static boolean isStatePending(ChallengeState state) {
    if (state == null) {
      return false;
    }
    synchronized (state) {
      return state.expectedKey != null && !state.expectedKey.isEmpty();
    }
  }

  private static ChallengeState lookupState(Session session, int characterId) {
    String key = resolveChallengeKey(session, characterId);
    return key == null ? null : CHALLENGES.get(key);
  }

  private static String resolveChallengeKey(Session session, int characterId) {
    String acctKey = sessionKey(session);
    if (acctKey != null && CHALLENGES.containsKey(acctKey)) {
      return acctKey;
    }
    if (characterId > 0) {
      String cKey = charKey(characterId);
      if (CHALLENGES.containsKey(cKey)) {
        return cKey;
      }
      String mapped = CHAR_TO_KEY.get(characterId);
      if (mapped != null && CHALLENGES.containsKey(mapped)) {
        return mapped;
      }
    }
    return null;
  }

  private static void clearKey(String key) {
    ChallengeState state = CHALLENGES.remove(key);
    removeCharAliasesForKey(key);
    if (state != null) {
      synchronized (state) {
        state.expectedKey = "";
        state.expiresAtMs = 0L;
        state.failCount = 0;
        state.cooldownUntilMs = 0L;
      }
    }
  }

  private static void removeCharAliasesForKey(String storeKey) {
    CHAR_TO_KEY.entrySet().removeIf(entry -> storeKey.equals(entry.getValue()));
  }

  private static String sessionKey(Session session) {
    if (session == null) {
      return null;
    }
    if (session.accountId() > 0L) {
      return "aid:" + session.accountId();
    }
    String account = session.account();
    if (account != null && !account.isBlank()) {
      return "acc:" + account.trim().toLowerCase(Locale.ROOT);
    }
    if (session.characterId() > 0) {
      return charKey(session.characterId());
    }
    return null;
  }

  private static String charKey(int characterId) {
    return "char:" + characterId;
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
      Map<String, Object> overrides,
      int result,
      int failCount,
      int remainSeconds,
      String newCaptchaKey) {
    overrides.put("Result", result);
    overrides.put("FailCount", failCount);
    overrides.put("RemainSeconds", remainSeconds);
    overrides.put("NewCaptchaKey", newCaptchaKey);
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
    CHALLENGES.entrySet().removeIf(entry -> {
      ChallengeState state = entry.getValue();
      synchronized (state) {
        return state.expectedKey == null || state.expectedKey.isEmpty();
      }
    });
  }
}
