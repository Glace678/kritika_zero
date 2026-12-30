/* 【模块职责】隔离活动、教学、会话设置及限时挑战的上行处理。
 * 【上游入口与下游输出】P12WaveHandlers 将 0x8E56、0x6008 等交给 EventRequests，返回原协议回执。
 * 【线程模型与不变量】活动校验完成后才提交 WAL；查询不创建奖励，缺少标识不猜默认活动。
 * 【安全修改指南（供人类与轻量 AI 阅读）】核对 C2S 字段后运行 ZenithSocialRegression；会话认证另行维护。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.data.dao.SessionValuesDao.SecondPasswordOutcome;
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

  private P12EventSessionService() {}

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
    if (handleSecondPassword(stateDao, characterId, clientSession, opcode, packet, overrides)) {
      return;
    }
    if (opcode == OP_LOGOFF && clientSession != null) {
      clientSession.secondPasswordAuthenticated(false);
    }
    if (characterId <= 0) {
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
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (opcode != OP_CREATE_SECOND_PWD
        && opcode != OP_AUTH_SECOND_PWD
        && opcode != OP_DELETE_SECOND_PWD
        && opcode != OP_CHANGE_SECOND_PWD
        && opcode != OP_RESET_SECOND_PWD
        && opcode != OP_DELETE_SECOND_PWD_RESET) {
      return false;
    }
    long nowMs = System.currentTimeMillis();
    SecondPasswordOutcome outcome =
        stateDao.runAtomic(
            true,
            connection -> {
              long accountId = resolveSecondPasswordAccountId(connection, clientSession, characterId);
              return switch (opcode) {
                case OP_CREATE_SECOND_PWD ->
                    SessionValuesDao.createSecondPassword(
                        connection,
                        accountId,
                        P12WireDecoders.tryReadWideString(packet.body()),
                        nowMs);
                case OP_AUTH_SECOND_PWD ->
                    SessionValuesDao.authenticateSecondPassword(
                        connection,
                        accountId,
                        P12WireDecoders.tryReadWideString(packet.body()),
                        nowMs);
                case OP_DELETE_SECOND_PWD ->
                    SessionValuesDao.deleteSecondPassword(
                        connection,
                        accountId,
                        P12WireDecoders.tryReadWideString(packet.body()),
                        nowMs);
                case OP_CHANGE_SECOND_PWD -> {
                  String rawOld = P12WireDecoders.tryReadWideString(packet.body());
                  int nextOff = P12WireDecoders.nextWideStringOffset(packet.body(), 0);
                  String rawNew = P12WireDecoders.tryReadWideStringAt(packet.body(), nextOff);
                  yield SessionValuesDao.changeSecondPassword(
                      connection, accountId, rawOld, rawNew, nowMs);
                }
                case OP_RESET_SECOND_PWD ->
                    SessionValuesDao.requestResetSecondPassword(connection, accountId, nowMs);
                case OP_DELETE_SECOND_PWD_RESET ->
                    SessionValuesDao.deleteSecondPasswordByReset(connection, accountId, nowMs);
                default ->
                    new SecondPasswordOutcome(
                        false, 1, 0, 0, SessionValuesDao.SECOND_PASSWORD_STATE_NOT_CONFIGURED, 0L);
              };
            });

    switch (opcode) {
      case OP_CREATE_SECOND_PWD -> overrides.put("Result", outcome.result());
      case OP_AUTH_SECOND_PWD -> {
        if (outcome.success() && clientSession != null) {
          clientSession.secondPasswordAuthenticated(true);
        }
        overrides.put("RetryCount", outcome.retryCount());
        overrides.put("AuthState", outcome.authState());
        overrides.put("Result", outcome.result());
      }
      case OP_DELETE_SECOND_PWD -> {
        if (outcome.success() && clientSession != null) {
          clientSession.secondPasswordAuthenticated(false);
        }
        overrides.put("RetryCount", outcome.retryCount());
        overrides.put("Result", outcome.result());
      }
      case OP_CHANGE_SECOND_PWD -> {
        overrides.put("RetryCount", outcome.retryCount());
        overrides.put("Result", outcome.result());
      }
      case OP_RESET_SECOND_PWD -> {
        overrides.put("ResetDateTime", outcome.resetDateTimeMicros());
        overrides.put("IsSuccess", outcome.success());
      }
      case OP_DELETE_SECOND_PWD_RESET -> {
        if (outcome.success() && clientSession != null) {
          clientSession.secondPasswordAuthenticated(false);
        }
        overrides.put("IsSuccess", outcome.success());
        overrides.put("OldSecondPasswordState", outcome.oldState());
        overrides.put("OldSecondPasswordResetDateTime", outcome.resetDateTimeMicros());
      }
      default -> {}
    }
    return true;
  }

  private static long resolveSecondPasswordAccountId(
      Connection connection, Session clientSession, int characterId) throws SQLException {
    if (clientSession != null && clientSession.accountId() > 0L) {
      return clientSession.accountId();
    }
    boolean hasGameCharacter = tableExists(connection, "game_character");
    if (hasGameCharacter && characterId > 0) {
      try (PreparedStatement query =
          connection.prepareStatement("SELECT account_id FROM game_character WHERE id=?")) {
        query.setInt(1, characterId);
        try (ResultSet rows = query.executeQuery()) {
          if (rows.next()) {
            long accountId = rows.getLong(1);
            if (accountId > 0L) {
              return accountId;
            }
          }
        }
      }
    }
    boolean hasAccountTable = tableExists(connection, "account");
    if (hasAccountTable && clientSession != null && !clientSession.account().isBlank()) {
      try (PreparedStatement query =
          connection.prepareStatement("SELECT id FROM account WHERE login=?")) {
        query.setString(1, clientSession.account());
        try (ResultSet rows = query.executeQuery()) {
          if (rows.next()) {
            long accountId = rows.getLong(1);
            if (accountId > 0L) {
              return accountId;
            }
          }
        }
      }
    }
    if (clientSession != null
        && clientSession.channel() == null
        && characterId > 0
        && !hasAccountTable
        && !hasGameCharacter) {
      return characterId;
    }
    return -1L;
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
