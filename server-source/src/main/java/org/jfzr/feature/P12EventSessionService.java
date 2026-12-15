/*
 * 【模块职责】隔离活动、教学、会话设置及限时挑战的上行处理。
 * 【上游入口与下游输出】P12WaveHandlers 将 0x8E56、0x6008 等交给 EventRequests，返回原协议回执。
 * 【线程模型与不变量】活动校验完成后才提交 WAL；查询不创建奖励，缺少标识不猜默认活动。
 * 【安全修改指南（供人类与轻量 AI 阅读）】核对 C2S 字段后运行 ZenithSocialRegression；会话认证另行维护。
 */
package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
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
  public static final int OP_EVENT_KEYPUSH_START = 0x4B53;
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

  public static void handleWave5(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      String systemName,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if ("SessionSystem".equals(systemName)) {
      handleSession(stateDao, characterId, opcode, packet, overrides);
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
          OP_EVENT_CONTINUOUS_ATTEND, OP_EVENT_ATTEND_COUNT,
          OP_EVENT_LUCKY_DRAW, OP_EVENT_PRESENT_READY -> true;
      default -> false;
    };
  }

  private static void handleSession(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (handleSecondPassword(stateDao, characterId, opcode, packet, overrides)) {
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
          characterId, "custom_cut_menu", tryReadLeadingWideString(packet.body()));
      return;
    }
    if (opcode == OP_UPDATE_CUSTOM_HUD_OFFSET || opcode == OP_UPDATE_PLAYER_OPTION) {
      stateDao.putPreference(
          characterId, "session_pref_" + Integer.toHexString(opcode), "SAVED");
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
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (opcode == OP_CREATE_SECOND_PWD) {
      String raw = tryReadLeadingWideString(packet.body());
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
      String rawOld = tryReadLeadingWideString(packet.body());
      int nextOff = nextWideStringOffset(packet.body(), 0);
      String rawNew = tryReadWideStringAt(packet.body(), nextOff);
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
    stateDao.incrementEventProgress(characterId, "event_" + Integer.toHexString(opcode), 1);
  }

  private static boolean handleEventAttendanceAndBingo(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (opcode == OP_EVENT_CONTINUOUS_ATTEND || opcode == OP_EVENT_ATTEND_COUNT) {
      new SocialBody(packet).done();
      int days = stateDao.loadEventProgress(characterId, "continuous_attend");
      overrides.put("ContinuousAttendCount", days);
      overrides.put("AttendCount", days);
      overrides.put("AttendRoulettePosition", stateDao.loadEventProgress(characterId, "attendance_position"));
      return true;
    }
    if (opcode == OP_EVENT_ATTEND_ROULETTE) {
      int days = stateDao.incrementEventProgress(characterId, "continuous_attend", 1);
      overrides.put("ContinuousAttendCount", days);
      overrides.put("AttendCount", days);
      overrides.put("AttendRoulettePosition", days % 12);
      overrides.put("Count", 1);
      return true;
    }
    if (opcode == OP_BINGO_DATA || opcode == OP_EVENT_BINGO_USE || opcode == OP_EVENT_RESET_BOARD) {
      return handleEventBingo(stateDao, characterId, opcode, packet.body(), overrides);
    }
    if (opcode == OP_EVENT_FATIGUE) {
      overrides.put("IsActive", true);
      stateDao.incrementEventProgress(characterId, "fatigue_event_checks", 1);
      return true;
    }
    return false;
  }

  private static boolean handleEventBingo(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      byte[] body,
      Map<String, Object> overrides) {
    int count = stateDao.incrementEventProgress(characterId, "bingo_opens", 1);
    if (opcode == OP_BINGO_DATA) {
      overrides.put("EventId", "P12_BINGO_DEFAULT");
      overrides.put("StackBingoCount", count);
      return true;
    }
    if (opcode == OP_EVENT_BINGO_USE) {
      int selected = body != null && body.length >= 4 ? readIntAt(body, 0) : 7;
      int tabIndex = body != null && body.length >= 8 ? readIntAt(body, 4) : 0;
      int slotIndex = body != null && body.length >= 10 ? readI16At(body, 8) : 0;
      overrides.put("TabIndex", tabIndex);
      overrides.put("SlotIndex", slotIndex);
      overrides.put("SelectedNumber", selected);
      overrides.put("BingoStackCount", count);
      return true;
    }
    int boardOff = nextWideStringOffset(body, 0);
    int boardNum =
        boardOff > 0 && body != null && boardOff + 4 <= body.length
            ? readIntAt(body, boardOff)
            : Math.max(1, count);
    overrides.put("BoardNumber", boardNum);
    return true;
  }

  private static boolean handleEventGachaAndMinigames(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (opcode == OP_EVENT_GACHA_PICK || opcode == OP_EVENT_GACHA_RESET) {
      int opens = stateDao.incrementEventProgress(characterId, "gacha_board_ops", 1);
      overrides.put("Index", opens % 16);
      overrides.put("RewardLevel", 1);
      overrides.put("IsOpened", true);
      overrides.put("GachaBoardResetCount", opens);
      return true;
    }
    if (opcode == OP_EVENT_PUZZLE_INFO || opcode == OP_EVENT_PUZZLE_USE) {
      int piece = stateDao.incrementEventProgress(characterId, "puzzle_pieces", 1);
      overrides.put("BoardNumber", 1);
      overrides.put("SelectedPieceNumber", piece % 9);
      overrides.put("RewardItemCount", 1);
      return true;
    }
    if (opcode == OP_EVENT_PAPER_AIRPLANE
        || opcode == OP_EVENT_KEYPUSH_START
        || opcode == OP_EVENT_KEYPUSH_REWARD
        || opcode == OP_EVENT_BUILDING) {
      int score = stateDao.incrementEventProgress(characterId, "event_minigame_score", 10);
      overrides.put("CurrentDistance", score);
      overrides.put("MaxDistance", Math.max(100, score));
      overrides.put("IsJackpot", score % 50 == 0);
      overrides.put("PlayCount", score / 10);
      overrides.put("HighestScore", score * 10);
      overrides.put("BuildingFloorCount", Math.max(1, score / 10));
      return true;
    }
    if (opcode == OP_EVENT_EVOLVE_KRIPET || opcode == OP_EVENT_KRIPET_EXP) {
      int exp = stateDao.incrementEventProgress(characterId, "kripet_exp", 50);
      int idx = packet.bodyLength() >= 4 ? (int) new PacketReader(packet.body()).u32() : 0;
      overrides.put("Index", idx);
      overrides.put("PetIndex", idx);
      overrides.put("ResultExp", exp);
      overrides.put("MaxExp", 1000);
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
    return verifySecondPasswordRaw(stateDao, characterId, tryReadLeadingWideString(body));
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
      byte[] raw = digest.digest(input.getBytes(StandardCharsets.UTF_8));
      StringBuilder builder = new StringBuilder(raw.length * 2);
      for (byte value : raw) {
        builder.append(String.format("%02x", value));
      }
      return builder.toString();
    } catch (NoSuchAlgorithmException failure) {
      throw new IllegalStateException("SHA-256 unavailable", failure);
    }
  }

  private static int readIntAt(byte[] body, int offset) {
    return (body[offset] & 0xFF)
        | ((body[offset + 1] & 0xFF) << 8)
        | ((body[offset + 2] & 0xFF) << 16)
        | ((body[offset + 3] & 0xFF) << 24);
  }

  private static int readI16At(byte[] body, int offset) {
    return (short) ((body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8));
  }

  private static String tryReadLeadingWideString(byte[] body) {
    return tryReadWideStringAt(body, 0);
  }

  private static String tryReadWideStringAt(byte[] body, int offset) {
    if (body == null || offset < 0 || offset + 4 > body.length) {
      return "";
    }
    int codeUnits = (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
    if (codeUnits < 1 || offset + 2 + codeUnits * 2 > body.length) {
      return "";
    }
    return new String(body, offset + 2, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
  }

  private static int nextWideStringOffset(byte[] body, int offset) {
    if (body == null || offset < 0 || offset + 2 > body.length) {
      return -1;
    }
    int codeUnits = (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
    int next = offset + 2 + codeUnits * 2;
    return codeUnits >= 1 && next <= body.length ? next : -1;
  }
}
