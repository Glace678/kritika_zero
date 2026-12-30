/* 【模块职责】隔离活动、教学、会话设置及限时挑战的上行处理。
 * 【上游入口与下游输出】P12WaveHandlers 将 0x8E56、0x6008 等交给 EventRequests，返回原协议回执。
 * 【线程模型与不变量】活动校验完成后才提交 WAL；查询不创建奖励，缺少标识不猜默认活动。
 * 【安全修改指南（供人类与轻量 AI 阅读）】核对 C2S 字段后运行 ZenithSocialRegression；会话认证另行维护。
 */

package org.jfzr.feature;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.SessionValuesDao;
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
  public static final int OP_REFRESH_LICENSE = 0x67B6;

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

  private static final int DEFAULT_SECOND_PWD_MAX_RETRIES = 5;
  private static final long DEFAULT_SECOND_PWD_LOCK_MS = 15L * 60L * 1000L;
  private static final long DEFAULT_SECOND_PWD_RESET_COOLDOWN_MS = 72L * 3600L * 1000L;
  private static final Map<String, Long> AUTHENTICATED_SECOND_PWD_SESSIONS =
      Collections.synchronizedMap(new WeakHashMap<>());

  private P12EventSessionService() {}

  public static boolean isSecondPasswordAuthenticated(Session clientSession) {
    if (clientSession == null || clientSession.id() == null || clientSession.accountId() <= 0) {
      return false;
    }
    Long authedAccount = AUTHENTICATED_SECOND_PWD_SESSIONS.get(clientSession.id());
    return authedAccount != null && authedAccount.longValue() == clientSession.accountId();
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
    if (handleSecondPassword(stateDao, clientSession, opcode, packet, overrides)) {
      return;
    }
    if (opcode == OP_CREATE_SECURITY_KB) {
      int seed = (int) (System.nanoTime() ^ characterId) & 0x7FFFFFFF;
      overrides.put("Seed", seed);
      stateDao.putPreference(characterId, "sec_kb_seed", Integer.toString(seed));
      return;
    }
    if (opcode == OP_VALIDATE_CAPTCHA) {
      overrides.put("FailCount", 0);
      overrides.put("RemainSeconds", 0);
      overrides.put("NewCaptchaKey", "");
      stateDao.putPreference(characterId, "captcha_validated", "true");
      return;
    }
    handleSessionPreferences(stateDao, characterId, opcode, packet);
  }

  private static void handleSessionPreferences(
      P12WaveStateDao stateDao, int characterId, int opcode, Packet packet) {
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
    if (opcode == OP_LOGOFF || opcode == OP_REFRESH_LICENSE) {
      stateDao.putPreference(
          characterId, "session_last_op", Integer.toHexString(opcode));
    }
  }

  private static boolean handleSecondPassword(
      P12WaveStateDao stateDao,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (!isSecondPasswordOpcode(opcode)) {
      return false;
    }
    long accountId = clientSession != null ? clientSession.accountId() : 0L;
    if (accountId <= 0) {
      fillInvalidAccountSecondPasswordReply(opcode, overrides);
      return true;
    }
    SessionValuesDao sessionDao = new SessionValuesDao(stateDao.database());
    long nowMs = System.currentTimeMillis();
    int maxRetries = Math.max(1, Integer.getInteger("jfzr.secondPassword.maxRetries", DEFAULT_SECOND_PWD_MAX_RETRIES));
    long lockMs = Math.max(0L, Long.getLong("jfzr.secondPassword.lockMs", DEFAULT_SECOND_PWD_LOCK_MS));
    if (opcode == OP_CREATE_SECOND_PWD) {
      String raw = P12WireDecoders.tryReadWideString(packet.body());
      boolean created = sessionDao.createSecondPassword(accountId, raw);
      overrides.put("Result", created ? 0 : 1);
      return true;
    }
    if (opcode == OP_AUTH_SECOND_PWD) {
      String raw = P12WireDecoders.tryReadWideString(packet.body());
      var res = sessionDao.authenticateSecondPassword(accountId, raw, nowMs, maxRetries, lockMs);
      if (res.success() && clientSession.id() != null) {
        AUTHENTICATED_SECOND_PWD_SESSIONS.put(clientSession.id(), accountId);
      }
      overrides.put("RetryCount", res.retryCount());
      overrides.put("AuthState", res.success() ? 1 : 0);
      overrides.put("Result", res.success() ? 0 : 1);
      return true;
    }
    if (opcode == OP_CHANGE_SECOND_PWD) {
      String rawOld = P12WireDecoders.tryReadWideString(packet.body());
      int nextOff = P12WireDecoders.nextWideStringOffset(packet.body(), 0);
      String rawNew = P12WireDecoders.tryReadWideStringAt(packet.body(), nextOff);
      var res = sessionDao.changeSecondPassword(accountId, rawOld, rawNew, nowMs, maxRetries, lockMs);
      overrides.put("RetryCount", res.retryCount());
      overrides.put("Result", res.success() ? 0 : 1);
      return true;
    }
    return handleSecondPasswordDeleteOrReset(sessionDao, clientSession, accountId, opcode, packet, nowMs, maxRetries, lockMs, overrides);
  }

  private static boolean handleSecondPasswordDeleteOrReset(
      SessionValuesDao sessionDao,
      Session clientSession,
      long accountId,
      int opcode,
      Packet packet,
      long nowMs,
      int maxRetries,
      long lockMs,
      Map<String, Object> overrides) {
    if (opcode == OP_DELETE_SECOND_PWD) {
      String raw = P12WireDecoders.tryReadWideString(packet.body());
      var res = sessionDao.deleteSecondPassword(accountId, raw, nowMs, maxRetries, lockMs);
      if (res.success() && clientSession.id() != null) {
        AUTHENTICATED_SECOND_PWD_SESSIONS.remove(clientSession.id());
      }
      overrides.put("RetryCount", res.retryCount());
      overrides.put("Result", res.success() ? 0 : 1);
      return true;
    }
    if (opcode == OP_RESET_SECOND_PWD) {
      long cooldownMs = Math.max(0L, Long.getLong("jfzr.secondPassword.resetCooldownMs", DEFAULT_SECOND_PWD_RESET_COOLDOWN_MS));
      var res = sessionDao.requestResetSecondPassword(accountId, nowMs, cooldownMs);
      overrides.put("ResetDateTime", res.resetEffectiveAtMs());
      overrides.put("IsSuccess", res.success());
      return true;
    }
    var res = sessionDao.completeResetSecondPassword(accountId, nowMs);
    if (res.success() && clientSession.id() != null) {
      AUTHENTICATED_SECOND_PWD_SESSIONS.remove(clientSession.id());
    }
    overrides.put("IsSuccess", res.success());
    overrides.put("OldSecondPasswordState", res.oldState());
    overrides.put("OldSecondPasswordResetDateTime", res.resetEffectiveAtMs());
    return true;
  }

  private static boolean isSecondPasswordOpcode(int opcode) {
    return opcode == OP_CREATE_SECOND_PWD
        || opcode == OP_AUTH_SECOND_PWD
        || opcode == OP_CHANGE_SECOND_PWD
        || opcode == OP_DELETE_SECOND_PWD
        || opcode == OP_RESET_SECOND_PWD
        || opcode == OP_DELETE_SECOND_PWD_RESET;
  }

  private static void fillInvalidAccountSecondPasswordReply(
      int opcode, Map<String, Object> overrides) {
    if (opcode == OP_CREATE_SECOND_PWD) {
      overrides.put("Result", 1);
      return;
    }
    if (opcode == OP_AUTH_SECOND_PWD) {
      overrides.put("RetryCount", 0);
      overrides.put("AuthState", 0);
      overrides.put("Result", 1);
      return;
    }
    if (opcode == OP_CHANGE_SECOND_PWD || opcode == OP_DELETE_SECOND_PWD) {
      overrides.put("RetryCount", 0);
      overrides.put("Result", 1);
      return;
    }
    if (opcode == OP_RESET_SECOND_PWD) {
      overrides.put("ResetDateTime", 0L);
      overrides.put("IsSuccess", false);
      return;
    }
    overrides.put("IsSuccess", false);
    overrides.put("OldSecondPasswordState", 3);
    overrides.put("OldSecondPasswordResetDateTime", 0L);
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
}
