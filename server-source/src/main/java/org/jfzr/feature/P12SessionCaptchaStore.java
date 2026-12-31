/* 【模块职责】维护角色级人机验证码挑战签发、常量时间校验、失败轮换与冷却限流状态。
 * 【上游入口与下游输出】P12EventSessionService 签发 0x8A67 并校验 0xABA7，通过后回写偏好并解除 FairPlay 高风险标记。
 * 【线程模型与不变量】按 characterId 同步串行更新单角色状态；无有效挑战时默认 fail-closed，冷却期内拒绝任何提交。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改状态机或冷却参数后运行 P12SessionSecurityAndLogoffRegression 与 P12SessionPrefsAndMiscEventRegression。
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
  private static final ConcurrentHashMap<Integer, ChallengeState> CHALLENGES =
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
  }

  static void clearCharacter(int characterId) {
    if (characterId <= 0) {
      return;
    }
    ChallengeState state = CHALLENGES.remove(characterId);
    if (state != null) {
      synchronized (state) {
        state.expectedKey = "";
        state.expiresAtMs = 0L;
        state.failCount = 0;
        state.cooldownUntilMs = 0L;
      }
    }
  }

  static boolean hasPending(int characterId) {
    if (characterId <= 0) {
      return false;
    }
    ChallengeState state = CHALLENGES.get(characterId);
    if (state == null) {
      return false;
    }
    synchronized (state) {
      long now = clockMs.getAsLong();
      return state.expectedKey != null && !state.expectedKey.isEmpty() && now <= state.expiresAtMs;
    }
  }

  static Packet pendingChallengePacket(int characterId) {
    if (characterId <= 0) {
      return null;
    }
    ChallengeState state = CHALLENGES.get(characterId);
    if (state == null) {
      return null;
    }
    String key;
    synchronized (state) {
      long now = clockMs.getAsLong();
      if (state.expectedKey == null || state.expectedKey.isEmpty() || now > state.expiresAtMs) {
        CHALLENGES.remove(characterId, state);
        state.expectedKey = "";
        state.expiresAtMs = 0L;
        state.failCount = 0;
        state.cooldownUntilMs = 0L;
        return null;
      }
      key = state.expectedKey;
    }
    return P12BinaryWireCodec.encodeS2c(
        P12EventSessionService.OP_ISSUE_CAPTCHA, Map.of("Key", key));
  }

  static Packet issueChallenge(P12WaveStateDao stateDao, int characterId, String explicitKey) {
    if (characterId <= 0) {
      throw new IllegalArgumentException("characterId must be positive");
    }
    evictIfOversized();
    String key = normalizeKey(explicitKey);
    if (key.isEmpty()) {
      key = generateKey();
    }
    long now = clockMs.getAsLong();
    ChallengeState state = CHALLENGES.computeIfAbsent(characterId, ignored -> new ChallengeState());
    synchronized (state) {
      state.expectedKey = key;
      state.expiresAtMs = now + CHALLENGE_TTL_MS;
      state.failCount = 0;
      state.cooldownUntilMs = 0L;
    }
    if (stateDao != null) {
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
    if (characterId <= 0) {
      fillReply(overrides, RESULT_INVALID, 0, 0, "");
      return;
    }
    ChallengeState state = CHALLENGES.get(characterId);
    if (state == null) {
      fillReply(overrides, RESULT_INVALID, 0, 0, "");
      return;
    }
    String submitted = normalizeKey(extractSubmittedAnswer(packet));
    long now = clockMs.getAsLong();
    boolean passed;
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
        CHALLENGES.remove(characterId, state);
        state.expectedKey = "";
        state.failCount = 0;
        state.cooldownUntilMs = 0L;
        fillReply(overrides, RESULT_OK, 0, 0, "");
        passed = true;
      } else {
        handleMismatchLocked(state, now, overrides);
        passed = false;
      }
    }
    if (passed) {
      if (stateDao != null) {
        stateDao.putPreference(characterId, "captcha_validated", "true");
      }
      FairPlayReportBridge.clearHighRisk(clientSession);
    } else if (stateDao != null) {
      stateDao.putPreference(characterId, "captcha_validated", "false");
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
    long now = clockMs.getAsLong();
    CHALLENGES.entrySet().removeIf(entry -> {
      ChallengeState state = entry.getValue();
      synchronized (state) {
        return now > state.expiresAtMs && now >= state.cooldownUntilMs;
      }
    });
  }
}
