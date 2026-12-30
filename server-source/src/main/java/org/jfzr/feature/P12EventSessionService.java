/* 【模块职责】隔离活动、教学、会话设置及限时挑战的上行处理。
 * 【上游入口与下游输出】P12WaveHandlers 将 0x8E56、0x6008 等交给 EventRequests，返回原协议回执。
 * 【线程模型与不变量】活动校验完成后才提交 WAL；查询不创建奖励，缺少标识不猜默认活动。
 * 【安全修改指南（供人类与轻量 AI 阅读）】核对 C2S 字段后运行 ZenithSocialRegression；会话认证另行维护。
 */

package org.jfzr.feature;

import io.netty.channel.Channel;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.progression.social.EventRequests;
import org.jfzr.social.community.SocialBody;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

/**
 * Wave 5 domain logic: EventSystem (41 routes), SessionSystem (20 routes), PreventLeavingSystem
 * (2 routes), TutorialSystem (1 route), and (Root) simple player sync (2 routes).
 */
public final class P12EventSessionService {
  public static final int OP_SET_ALLOW_DISPLAY_INFO = 0x4D1E;
  public static final int OP_SET_ANONYMITY_STATE = 0x7637;
  public static final int OP_UPDATE_CUSTOM_CUT_MENU = 0xC85B;
  public static final int OP_UPDATE_CUSTOM_HUD_OFFSET = 0xDEDD;
  public static final int OP_UPDATE_PLAYER_OPTION = 0x5C9F;
  public static final int OP_CREATE_SECOND_PWD = 0x22E7;
  public static final int OP_DELETE_SECOND_PWD_RESET = 0x3B22;
  public static final int OP_RESET_SECOND_PWD = 0x6995;
  public static final int OP_CHANGE_SECOND_PWD = 0x85BE;
  public static final int OP_AUTH_SECOND_PWD = 0x9E2C;
  public static final int OP_DELETE_SECOND_PWD = 0xD30B;
  public static final int OP_CREATE_SECURITY_KB = 0x841D;
  public static final int OP_VALIDATE_CAPTCHA = 0xABA7;
  public static final int OP_LOGOFF = 0x7B9C;

  public static final int OP_EVENT_RESET_BOARD = 0x06B3;
  public static final int OP_EVENT_ATTEND_ROULETTE = 0x06D8;
  public static final int OP_EVENT_FATIGUE = 0x0F7C;
  public static final int OP_EVENT_PAPER_AIRPLANE = 0x12BB;
  public static final int OP_EVENT_CONTINUOUS_ATTEND = 0x1725;
  public static final int OP_EVENT_ATTEND_COUNT = 0x175A;
  public static final int OP_EVENT_BINGO_USE = 0x1A4A;
  public static final int OP_EVENT_PRESENT_READY = 0x1E9B;
  public static final int OP_EVENT_BINGO_STACK_REWARD = 0x20C3;
  public static final int OP_EVENT_KEYPUSH_START = 0x4B53;
  public static final int OP_EVENT_GACHA_GET = 0xE93B;
  public static final int OP_EVENT_GACHA_RESET = 0x5F92;
  public static final int OP_EVENT_LUCKY_DRAW = 0x6008;
  public static final int OP_EVENT_GACHA_PICK = 0x8001;
  public static final int OP_SCHOOL_ATTENDANCE_V2 = 0x8E56;
  public static final int OP_EVENT_KEYPUSH_REWARD = 0x9734;
  public static final int OP_EVENT_BUILDING = 0xA3D1;
  public static final int OP_EVENT_EVOLVE_KRIPET = 0xA5C1;
  public static final int OP_SCHOOL_ATTENDANCE_V1 = 0xD634;
  public static final int OP_EVENT_PUZZLE_INFO = 0xF069;
  public static final int OP_EVENT_KRIPET_EXP = 0xF695;
  public static final int OP_BINGO_DATA = 0xF722;
  public static final int OP_EVENT_PUZZLE_USE = 0xFC22;

  public static final int OP_PREVENT_LEAVING_REWARD = 0x15A9;
  public static final int OP_PREVENT_LEAVING_EXPIRE = 0xE2DB;
  public static final int OP_REMOVE_TUTORIAL = 0x136A;

  private static final int MAX_SECURITY_KB_SEED = 0x00FFFFFF;
  private static final int CAPTCHA_COOLDOWN_STEP_SECONDS = 5;
  private static final int MAX_CAPTCHA_COOLDOWN_SECONDS = 300;
  private static final SecureRandom SECURE_RANDOM = new SecureRandom();
  private static final ConcurrentHashMap<String, Integer> SECURITY_KB_SEEDS = new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<String, CaptchaState> CAPTCHA_CHALLENGES = new ConcurrentHashMap<>();

  private record CaptchaState(
      String captchaKey, String expectedAnswer, long expiresAtMs, int failCount, long cooldownUntilMs) {}

  private P12EventSessionService() {}

  public static int currentSecurityKeyboardSeed(String sessionId) {
    if (sessionId == null || sessionId.isEmpty()) {
      return 0;
    }
    Integer seed = SECURITY_KB_SEEDS.get(sessionId);
    return seed == null ? 0 : seed;
  }

  public static String issueCaptchaChallenge(String sessionId, String expectedAnswer, long ttlMs) {
    if (sessionId == null || sessionId.isEmpty() || expectedAnswer == null || expectedAnswer.isEmpty()) {
      throw new IllegalArgumentException("sessionId and expectedAnswer must be non-empty");
    }
    String captchaKey = randomCaptchaKey();
    CAPTCHA_CHALLENGES.put(
        sessionId, new CaptchaState(captchaKey, expectedAnswer, System.currentTimeMillis() + ttlMs, 0, 0L));
    return captchaKey;
  }

  public static byte[] loadCustomHudOffset(P12WaveStateDao stateDao, int characterId) {
    return P12SessionPreferenceStore.loadRawPayload(
        stateDao, characterId, OP_UPDATE_CUSTOM_HUD_OFFSET);
  }

  public static byte[] loadPlayerOption(P12WaveStateDao stateDao, int characterId) {
    return P12SessionPreferenceStore.loadRawPayload(
        stateDao, characterId, OP_UPDATE_PLAYER_OPTION);
  }

  public static void handleWave5(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      String systemName,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if ("SessionSystem".equals(systemName)) {
      handleSession(stateDao, characterId, clientSession, opcode, packet, overrides);
      return;
    }
    try {
      SocialBody.require(characterId > 0 && characterId == clientSession.characterId(), "missing actor");
      if (!"EventSystem".equals(systemName) || needsEventBody(opcode)) {
        packet = SocialBody.businessPacket(clientSession, packet);
      }
      if ("TutorialSystem".equals(systemName)) {
        EventRequests.tutorial(stateDao, characterId, clientSession, packet, overrides);
        return;
      }
      if ("PreventLeavingSystem".equals(systemName)) {
        EventRequests.timeAttack(stateDao, characterId, packet);
        return;
      }
      if ("EventSystem".equals(systemName)) {
        if (opcode == OP_SCHOOL_ATTENDANCE_V1 || opcode == OP_SCHOOL_ATTENDANCE_V2) {
          EventRequests.school(stateDao, characterId, clientSession, packet, overrides);
          return;
        }
        handleEvent(stateDao, characterId, opcode, packet, overrides);
        return;
      }
      // 两种 SimplePlayerInfo 均为单个 PlayerId 上报，非角色选择、授权或授奖命令。
      SocialBody body = new SocialBody(packet);
      body.id();
      body.done();
    } catch (BusinessRejectionException rejected) {
      SocialBody.reject(packet, overrides);
    }
  }

  private static boolean needsEventBody(int opcode) {
    return switch (opcode) {
      case OP_SCHOOL_ATTENDANCE_V1, OP_SCHOOL_ATTENDANCE_V2,
          OP_EVENT_CONTINUOUS_ATTEND, OP_EVENT_ATTEND_COUNT, OP_EVENT_LUCKY_DRAW, OP_EVENT_PRESENT_READY, OP_EVENT_EVOLVE_KRIPET, OP_EVENT_KRIPET_EXP, OP_EVENT_PUZZLE_INFO, OP_EVENT_PUZZLE_USE, OP_EVENT_ATTEND_ROULETTE -> true;
      default -> false;
    };
  }

  private static void handleSession(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (handleSecondPassword(stateDao, characterId, opcode, packet, overrides)) {
      return;
    }
    if (opcode == OP_CREATE_SECURITY_KB) {
      handleSecurityKeyboard(clientSession, characterId, overrides);
      return;
    }
    if (opcode == OP_VALIDATE_CAPTCHA) {
      handleValidateCaptcha(clientSession, characterId, packet, overrides);
      return;
    }
    handleSessionPreferences(stateDao, characterId, clientSession, opcode, packet, overrides);
  }

  private static void handleSecurityKeyboard(
      Session clientSession, int characterId, Map<String, Object> overrides) {
    int seed = 1 + SECURE_RANDOM.nextInt(MAX_SECURITY_KB_SEED);
    SECURITY_KB_SEEDS.put(sessionKey(clientSession, characterId), seed);
    overrides.put("Result", 0);
    overrides.put("Seed", (float) seed);
  }

  private static void handleValidateCaptcha(
      Session clientSession, int characterId, Packet packet, Map<String, Object> overrides) {
    String key = sessionKey(clientSession, characterId);
    String submitted = P12WireDecoders.tryReadWideString(packet.body());
    long now = System.currentTimeMillis();
    CaptchaState[] failedHolder = new CaptchaState[1];
    boolean[] accepted = new boolean[1];
    CAPTCHA_CHALLENGES.compute(
        key,
        (ignored, state) -> {
          if (isCaptchaMatch(state, submitted, now)) {
            accepted[0] = true;
            return null;
          }
          int nextFails = state == null ? 1 : state.failCount() + 1;
          int remainSec =
              Math.min(MAX_CAPTCHA_COOLDOWN_SECONDS, nextFails * CAPTCHA_COOLDOWN_STEP_SECONDS);
          CaptchaState refreshed =
              new CaptchaState(randomCaptchaKey(), "", 0L, nextFails, now + remainSec * 1000L);
          failedHolder[0] = refreshed;
          return refreshed;
        });
    if (accepted[0]) {
      overrides.put("Result", 0);
      overrides.put("FailCount", 0);
      overrides.put("RemainSeconds", 0);
      overrides.put("NewCaptchaKey", "");
      return;
    }
    int fails = failedHolder[0].failCount();
    int remainSec = Math.min(MAX_CAPTCHA_COOLDOWN_SECONDS, fails * CAPTCHA_COOLDOWN_STEP_SECONDS);
    overrides.put("Result", 1);
    overrides.put("FailCount", fails);
    overrides.put("RemainSeconds", remainSec);
    overrides.put("NewCaptchaKey", failedHolder[0].captchaKey());
  }

  private static boolean isCaptchaMatch(CaptchaState state, String submitted, long now) {
    if (state == null || state.expectedAnswer().isEmpty() || submitted.isEmpty()) {
      return false;
    }
    if (now > state.expiresAtMs() || now < state.cooldownUntilMs()) {
      return false;
    }
    byte[] expectedBytes = state.expectedAnswer().getBytes(StandardCharsets.UTF_8);
    byte[] submittedBytes = submitted.getBytes(StandardCharsets.UTF_8);
    return MessageDigest.isEqual(expectedBytes, submittedBytes);
  }

  private static void handleSessionPreferences(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (opcode == OP_SET_ALLOW_DISPLAY_INFO && packet.bodyLength() >= 9) {
      boolean allowed = (packet.body()[8] & 0xFF) != 0;
      stateDao.putPreference(characterId, "allow_display_info", Boolean.toString(allowed));
      return;
    }
    if (opcode == OP_SET_ANONYMITY_STATE && packet.bodyLength() >= 1) {
      boolean anonymous = (packet.body()[0] & 0xFF) != 0;
      stateDao.putPreference(characterId, "anonymity_state", Boolean.toString(anonymous));
      return;
    }
    if (opcode == OP_UPDATE_CUSTOM_CUT_MENU) {
      stateDao.putPreference(
          characterId, "custom_cut_menu", P12WireDecoders.tryReadWideString(packet.body()));
      return;
    }
    if (opcode == OP_UPDATE_CUSTOM_HUD_OFFSET || opcode == OP_UPDATE_PLAYER_OPTION) {
      P12SessionPreferenceStore.saveRawPayload(stateDao, characterId, opcode, packet.body());
      return;
    }
    if (opcode == OP_LOGOFF) {
      handleLogoff(stateDao, characterId, clientSession, overrides);
    }
  }

  private static void handleLogoff(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Map<String, Object> overrides) {
    overrides.put("Result", 0);
    String key = sessionKey(clientSession, characterId);
    SECURITY_KB_SEEDS.remove(key);
    CAPTCHA_CHALLENGES.remove(key);
    if (clientSession != null) {
      clientSession.shutdownRequested(true);
    }
    if (stateDao != null) {
      stateDao.flush();
    }
    Channel channel = clientSession == null ? null : clientSession.channel();
    if (channel != null && channel.eventLoop() != null) {
      channel.eventLoop().execute(() -> {
        if (channel.isActive()) {
          channel.close();
        }
      });
    }
  }

  private static String sessionKey(Session clientSession, int characterId) {
    if (clientSession != null && clientSession.id() != null && !clientSession.id().isEmpty()) {
      return clientSession.id();
    }
    return "char:" + characterId;
  }

  private static String randomCaptchaKey() {
    byte[] raw = new byte[8];
    SECURE_RANDOM.nextBytes(raw);
    return toHex(raw);
  }

  private static boolean handleSecondPassword(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (opcode == OP_CREATE_SECOND_PWD) {
      String raw = P12WireDecoders.tryReadWideString(packet.body());
      stateDao.putPreference(
          characterId, "second_pwd_hash", sha256Hex("p12:" + characterId + ":" + raw));
      overrides.put("Result", 0);
      return true;
    }
    if (opcode == OP_AUTH_SECOND_PWD || opcode == OP_DELETE_SECOND_PWD) {
      boolean matched = verifySecondPassword(stateDao, characterId, packet.body());
      if (matched && opcode == OP_DELETE_SECOND_PWD) {
        stateDao.putPreference(characterId, "second_pwd_hash", "");
      }
      overrides.put("RetryCount", matched ? 0 : 1);
      overrides.put("AuthState", matched ? 1 : 0);
      overrides.put("Result", matched ? 0 : 1);
      return true;
    }
    if (opcode == OP_CHANGE_SECOND_PWD) {
      String rawOld = P12WireDecoders.tryReadWideString(packet.body());
      int nextOff = P12WireDecoders.nextWideStringOffset(packet.body(), 0);
      String rawNew = P12WireDecoders.tryReadWideStringAt(packet.body(), nextOff);
      boolean matched = verifySecondPasswordRaw(stateDao, characterId, rawOld);
      if (matched && !rawNew.isEmpty()) {
        stateDao.putPreference(
            characterId, "second_pwd_hash", sha256Hex("p12:" + characterId + ":" + rawNew));
      }
      overrides.put("RetryCount", matched ? 0 : 1);
      overrides.put("Result", matched ? 0 : 1);
      return true;
    }
    if (opcode == OP_RESET_SECOND_PWD || opcode == OP_DELETE_SECOND_PWD_RESET) {
      stateDao.putPreference(characterId, "second_pwd_hash", "");
      overrides.put("IsSuccess", true);
      overrides.put("OldSecondPasswordState", 0);
      return true;
    }
    return false;
  }

  private static void handleEvent(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (handleEventAttendanceAndBingo(stateDao, characterId, opcode, packet, overrides)) {
      return;
    }
    if (handleEventGachaAndMinigames(stateDao, characterId, opcode, packet, overrides)) {
      return;
    }
    throw new BusinessRejectionException(
        "unregistered event opcode: 0x" + Integer.toHexString(opcode));
  }

  private static boolean handleEventAttendanceAndBingo(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (P12AttendanceRouletteService.handleDefault(
        stateDao, characterId, opcode, packet, overrides)) {
      return true;
    }
    if (opcode == OP_BINGO_DATA
        || opcode == OP_EVENT_BINGO_USE
        || opcode == OP_EVENT_RESET_BOARD
        || opcode == OP_EVENT_BINGO_STACK_REWARD) {
      return P12BingoEventService.handle(stateDao, characterId, opcode, packet.body(), overrides);
    }
    if (opcode == OP_EVENT_FATIGUE) {
      boolean active =
          P12EventConfigStore.isEventActive(stateDao, P12EventConfigStore.EVENT_KEY_FATIGUE);
      overrides.put("IsActive", active);
      return true;
    }
    return false;
  }

  private static boolean handleEventGachaAndMinigames(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (opcode == OP_EVENT_GACHA_GET) {
      P12GachaBoardService.handleGetBoard(stateDao, characterId, packet, overrides);
      return true;
    }
    if (opcode == OP_EVENT_GACHA_PICK) {
      P12GachaBoardService.handlePickCell(stateDao, characterId, packet, overrides);
      return true;
    }
    if (opcode == OP_EVENT_GACHA_RESET) {
      P12GachaBoardService.handleResetBoard(stateDao, characterId, packet, overrides);
      return true;
    }
    if (opcode == OP_EVENT_PUZZLE_INFO) {
      P12PuzzleEventService.handlePuzzleInfo(stateDao, characterId, packet, overrides);
      return true;
    }
    if (opcode == OP_EVENT_PUZZLE_USE) {
      P12PuzzleEventService.handleUsePuzzleItem(stateDao, characterId, packet, overrides);
      return true;
    }
    if (opcode == OP_EVENT_PAPER_AIRPLANE) {
      P12MinigameEventService.handlePaperAirplane(stateDao, characterId, packet, overrides);
      return true;
    }
    if (opcode == OP_EVENT_KEYPUSH_START) {
      P12MinigameEventService.handleKeypushStart(stateDao, characterId, packet, overrides);
      return true;
    }
    if (opcode == OP_EVENT_KEYPUSH_REWARD) {
      P12MinigameEventService.handleKeypushReward(stateDao, characterId, packet, overrides);
      return true;
    }
    if (opcode == OP_EVENT_BUILDING) {
      P12MinigameEventService.handleBuilding(stateDao, characterId, packet, overrides);
      return true;
    }
    if (opcode == OP_EVENT_KRIPET_EXP) {
      P12KriPetEventService.useExpCard(stateDao, characterId, packet, overrides);
      return true;
    }
    if (opcode == OP_EVENT_EVOLVE_KRIPET) {
      P12KriPetEventService.evolvePet(stateDao, characterId, packet, overrides);
      return true;
    }
    if (opcode == OP_EVENT_LUCKY_DRAW || opcode == OP_EVENT_PRESENT_READY) {
      EventRequests.recordEvent(stateDao, characterId, packet, overrides);
      return true;
    }
    return false;
  }

  private static boolean verifySecondPassword(
      P12WaveStateDao stateDao, int characterId, byte[] body) {
    return verifySecondPasswordRaw(stateDao, characterId, P12WireDecoders.tryReadWideString(body));
  }

  private static boolean verifySecondPasswordRaw(
      P12WaveStateDao stateDao, int characterId, String raw) {
    String stored = stateDao.getPreference(characterId, "second_pwd_hash", "");
    String candidate = sha256Hex("p12:" + characterId + ":" + raw);
    return stored.isEmpty() || stored.equals(candidate);
  }

  private static String sha256Hex(String input) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      return toHex(digest.digest(input.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException failure) {
      throw new IllegalStateException("SHA-256 unavailable", failure);
    }
  }

  private static String toHex(byte[] raw) {
    StringBuilder builder = new StringBuilder(raw.length * 2);
    for (byte value : raw) {
      builder.append(String.format("%02x", value));
    }
    return builder.toString();
  }
}
