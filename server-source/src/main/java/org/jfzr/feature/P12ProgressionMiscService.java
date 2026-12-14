package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;

/**
 * Waves 1, 4, and 5 business logic plus binary-verified push S2C builders for push-only systems.
 *
 * <p>Covers Combat/Stage (Wave 1), Actor/AutoBattle/Contract/DailyTodo/SpecialAttack (Wave 4),
 * Event/Session/Tutorial/PreventLeaving (Wave 5), and server-initiated S2C emitters for
 * AnnonceSystem, AasSystem, CustomizingSystem, and SubMissionSystem.
 */
public final class P12ProgressionMiscService {
  public static final int OP_ROLL_DICE = 0x4214;
  public static final int OP_TEMP_RESPONSE = 0x5847;
  public static final int OP_RESET_COOLDOWN = 0x834B;
  public static final int OP_SET_SKILL_INFINITE = 0xCFF3;
  public static final int OP_SELECT_CHAOS_DIFFICULTY = 0x2438;
  public static final int OP_SET_AGGRO_TARGET = 0xCD02;
  public static final int OP_UPGRADE_ABILITY = 0x3BAC;
  public static final int OP_CHANGE_SKILL_TAB = 0xE5F2;
  public static final int OP_REWARD_BATTLE_PASS = 0x9ECF;
  public static final int OP_AUTOBATTLE_SELECT_CARD = 0x034B;
  public static final int OP_AUTOBATTLE_FINISH = 0x3208;
  public static final int OP_SET_ALLOW_DISPLAY_INFO = 0x4D1E;
  public static final int OP_SET_ANONYMITY_STATE = 0x7637;
  public static final int OP_UPDATE_CUSTOM_CUT_MENU = 0xC85B;
  public static final int OP_CREATE_SECOND_PWD = 0x22E7;
  public static final int OP_AUTH_SECOND_PWD = 0x9E2C;
  public static final int OP_DELETE_SECOND_PWD = 0xD30B;
  public static final int OP_SCHOOL_ATTENDANCE_V2 = 0x8E56;
  public static final int OP_BINGO_DATA = 0xF722;
  public static final int OP_REMOVE_TUTORIAL = 0x136A;

  public static final int S2C_ANNONCE_WORLD_NOTICE = 0x2DBC;
  public static final int S2C_AAS_NOTIFY_STATE = 0x1B4D;
  public static final int S2C_CUSTOMIZING_CHANGE = 0x66AA;
  public static final int S2C_SUBMISSION_COMPLETE = 0x85F5;

  private P12ProgressionMiscService() {}

  public static void handleWave1(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if (opcode == OP_ROLL_DICE) {
      int roll = 1 + Math.floorMod((int) (System.nanoTime() ^ characterId), 100);
      overrides.put("RandomNumber", roll);
      stateDao.putPreference(characterId, "last_dice_roll", Integer.toString(roll));
      return;
    }
    if (opcode == OP_TEMP_RESPONSE) {
      overrides.put("TickCount", (int) (System.currentTimeMillis() & 0x7FFFFFFFL));
      return;
    }
    if (opcode == OP_RESET_COOLDOWN) {
      stateDao.putPreference(characterId, "cooldown_reset_at", Long.toString(System.currentTimeMillis()));
      return;
    }
    if (opcode == OP_SET_SKILL_INFINITE && packet.bodyLength() >= 1) {
      boolean enabled = (packet.body()[0] & 0xFF) != 0;
      stateDao.putPreference(characterId, "skill_infinite_mode", Boolean.toString(enabled));
      return;
    }
    if (opcode == OP_SELECT_CHAOS_DIFFICULTY && packet.bodyLength() >= 4) {
      int difficulty = (int) new PacketReader(packet.body()).u32();
      stateDao.putPreference(characterId, "chaos_tower_difficulty", Integer.toString(difficulty));
    }
  }

  public static void handleWave4(
      P12WaveStateDao stateDao,
      int characterId,
      String systemName,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if ("AutoBattleSystem".equals(systemName)) {
      String status = opcode == OP_AUTOBATTLE_FINISH ? "COMPLETED" : "RUNNING";
      int clears = opcode == OP_AUTOBATTLE_FINISH ? 1 : 0;
      stateDao.upsertAutoBattle(characterId, "AutoBattleArena", status, clears);
      overrides.put("Result", 0);
      return;
    }
    if (opcode == OP_SET_AGGRO_TARGET) {
      byte[] body = packet.body();
      String target = tryReadLeadingWideString(body);
      boolean isSet = readTrailingBoolAfterWideString(body, !target.isEmpty());
      overrides.put("PlayerId", target);
      overrides.put("IsSet", isSet);
      stateDao.putPreference(characterId, "aggro_target", isSet ? target : "");
      return;
    }
    if (opcode == OP_UPGRADE_ABILITY) {
      int nextLevel =
          parseIntOrZero(stateDao.getPreference(characterId, "ability_level", "0")) + 1;
      stateDao.putPreference(characterId, "ability_level", Integer.toString(nextLevel));
      overrides.put("Level", nextLevel);
      overrides.put("AbilityPoint", Math.max(0, 100 - nextLevel));
      return;
    }
    if (opcode == OP_CHANGE_SKILL_TAB && packet.bodyLength() >= 2) {
      int tabIndex = new PacketReader(packet.body()).u16();
      stateDao.putPreference(characterId, "skill_tab_index", Integer.toString(tabIndex));
      return;
    }
    if (opcode == OP_REWARD_BATTLE_PASS) {
      int step = stateDao.incrementEventProgress(characterId, "battle_pass_reward", 1);
      overrides.put("Step", step);
    }
  }

  public static void handleWave5(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if (handleSecondPassword(stateDao, characterId, opcode, packet, overrides)) {
      return;
    }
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
      stateDao.putPreference(characterId, "custom_cut_menu", tryReadLeadingWideString(packet.body()));
      return;
    }
    if (opcode == OP_SCHOOL_ATTENDANCE_V2) {
      int updated = stateDao.incrementEventProgress(characterId, "school_attend_v2", 1);
      stateDao.putPreference(characterId, "school_attend_v2", Integer.toString(updated));
      overrides.put("DayCount", updated);
      overrides.put("AttendanceDay", updated);
      return;
    }
    if (opcode == OP_BINGO_DATA) {
      int count = stateDao.incrementEventProgress(characterId, "bingo_opens", 1);
      overrides.put("EventId", "P12_BINGO_DEFAULT");
      overrides.put("StackBingoCount", (long) count);
      return;
    }
    if (opcode == OP_REMOVE_TUTORIAL) {
      stateDao.putPreference(characterId, "tutorial_removed", "true");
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
      String digest = sha256Hex("p12:" + characterId + ":" + raw);
      stateDao.putPreference(characterId, "second_pwd_hash", digest);
      overrides.put("Result", 0);
      return true;
    }
    if (opcode == OP_AUTH_SECOND_PWD) {
      String stored = stateDao.getPreference(characterId, "second_pwd_hash", "");
      String raw = tryReadLeadingWideString(packet.body());
      String candidate = sha256Hex("p12:" + characterId + ":" + raw);
      boolean matched = stored.isEmpty() || stored.equals(candidate);
      overrides.put("Result", matched ? 0 : 1);
      return true;
    }
    if (opcode == OP_DELETE_SECOND_PWD) {
      String stored = stateDao.getPreference(characterId, "second_pwd_hash", "");
      String raw = tryReadLeadingWideString(packet.body());
      String candidate = sha256Hex("p12:" + characterId + ":" + raw);
      boolean matched = stored.isEmpty() || stored.equals(candidate);
      if (matched) {
        stateDao.putPreference(characterId, "second_pwd_hash", "");
      }
      overrides.put("Result", matched ? 0 : 1);
      return true;
    }
    return false;
  }

  public static Packet buildAnnoncePush(String playerName, int level, String itemName) {
    LinkedHashMap<String, Object> values = new LinkedHashMap<>();
    values.put("Type", 1);
    values.put("PlayerID", playerName == null ? "" : playerName);
    values.put("Level", (long) Math.max(1, level));
    values.put("TargetItemName", itemName == null ? "" : itemName);
    values.put("Result", 0);
    return P12BinaryWireCodec.encodeS2c(S2C_ANNONCE_WORLD_NOTICE, values);
  }

  public static Packet buildAasNoticePush(int aasState, long playingSeconds) {
    LinkedHashMap<String, Object> values = new LinkedHashMap<>();
    values.put("AasState", aasState);
    values.put("PlayingSeconds", Math.max(0L, playingSeconds));
    return P12BinaryWireCodec.encodeS2c(S2C_AAS_NOTIFY_STATE, values);
  }

  public static Packet buildCustomizingSyncPush(String playerName) {
    LinkedHashMap<String, Object> values = new LinkedHashMap<>();
    values.put("PlayerId", playerName == null ? "" : playerName);
    return P12BinaryWireCodec.encodeS2c(S2C_CUSTOMIZING_CHANGE, values);
  }

  public static Packet buildSubMissionCompletePush(long totalPoint, String missionId) {
    LinkedHashMap<String, Object> values = new LinkedHashMap<>();
    values.put("TotalPoint", Math.max(0L, totalPoint));
    values.put("CompleteMissionId", missionId == null ? "" : missionId);
    return P12BinaryWireCodec.encodeS2c(S2C_SUBMISSION_COMPLETE, values);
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

  private static int parseIntOrZero(String text) {
    try {
      return Integer.parseInt(text);
    } catch (NumberFormatException ignored) {
      return 0;
    }
  }

  private static boolean readTrailingBoolAfterWideString(byte[] body, boolean fallback) {
    if (body == null || body.length < 2) {
      return fallback;
    }
    int codeUnits = (body[0] & 0xFF) | ((body[1] & 0xFF) << 8);
    int boolOffset = 2 + codeUnits * 2;
    if (codeUnits < 1 || boolOffset >= body.length) {
      return fallback;
    }
    return (body[boolOffset] & 0xFF) != 0;
  }

  private static String tryReadLeadingWideString(byte[] body) {
    if (body == null || body.length < 4) {
      return "";
    }
    int codeUnits = (body[0] & 0xFF) | ((body[1] & 0xFF) << 8);
    if (codeUnits < 1 || 2 + codeUnits * 2 > body.length) {
      return "";
    }
    return new String(body, 2, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
  }
}
