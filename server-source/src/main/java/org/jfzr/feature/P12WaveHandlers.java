package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;

/**
 * Stateful Wave 1-5 business logic and reply field builders on top of P12BinaryWireCodec.
 *
 * <p>Symbol table:
 * C2S = client-to-server opcode; S2C = server-to-client reply opcode;
 * DAO = SQLite WAL persistence object ({@link P12WaveStateDao});
 * Result = 0 indicates protocol success (verified from capture census).
 */
public final class P12WaveHandlers {
  public static final int OP_ROLL_DICE = 0x4214;
  public static final int OP_TEMP_RESPONSE = 0x5847;
  public static final int OP_SET_SKILL_INFINITE = 0xCFF3;
  public static final int OP_SELECT_CHAOS_DIFFICULTY = 0x2438;
  public static final int OP_CASH_EXCHANGE_MY_LIST = 0xB13B;
  public static final int OP_CASH_EXCHANGE_GOLD_LIST = 0xE583;
  public static final int OP_ADD_FRIEND = 0x0E4C;
  public static final int OP_DELETE_FRIEND = 0xD891;
  public static final int OP_ADD_BLOCKING = 0xF391;
  public static final int OP_DELETE_BLOCKING = 0x2A79;
  public static final int OP_CHANGE_MEMO = 0xE95A;
  public static final int OP_UPDATE_FRIEND_OPTION = 0x72DA;
  public static final int OP_SET_AGGRO_TARGET = 0xCD02;
  public static final int OP_CHANGE_SKILL_TAB = 0xE5F2;
  public static final int OP_SET_ALLOW_DISPLAY_INFO = 0x4D1E;
  public static final int OP_SET_ANONYMITY_STATE = 0x7637;
  public static final int OP_UPDATE_CUSTOM_CUT_MENU = 0xC85B;
  public static final int OP_SCHOOL_ATTENDANCE_V2 = 0x8E56;

  private P12WaveHandlers() {}

  public static Map<String, Object> applyBusinessLogic(
      P12WaveStateDao stateDao,
      Session clientSession,
      P12BinaryWireCodec.RouteSchema routeSchema,
      Packet packet) {
    LinkedHashMap<String, Object> overrides = new LinkedHashMap<>();
    int characterId = Math.max(0, clientSession.characterId());
    populateCommonIdentity(overrides, clientSession);
    switch (routeSchema.wave()) {
      case 1 -> handleWave1CombatStage(stateDao, characterId, packet, overrides);
      case 2 -> handleWave2Economy(stateDao, characterId, packet, overrides);
      case 3 -> handleWave3Social(stateDao, characterId, clientSession, packet, overrides);
      case 4 -> handleWave4Progression(stateDao, characterId, packet, overrides);
      default -> handleWave5Misc(stateDao, characterId, packet, overrides);
    }
    return overrides;
  }

  private static void populateCommonIdentity(
      Map<String, Object> overrides, Session clientSession) {
    String accountName = clientSession.account();
    String safeAccount = accountName == null ? "" : accountName;
    overrides.put("Result", 0);
    overrides.put("PlayerSerial", clientSession.playerSerial());
    overrides.put("RequesterPlayerId", safeAccount);
    overrides.put("RequesterAccountId", safeAccount);
    overrides.put("OidPlayer", (long) Math.max(0, clientSession.characterId()));
  }

  private static void handleWave1CombatStage(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if (opcode == OP_ROLL_DICE) {
      int roll = 1 + Math.floorMod((int) (System.nanoTime() ^ characterId), 100);
      overrides.put("RandomNumber", roll);
      stateDao.putPreference(characterId, "last_dice_roll", Integer.toString(roll));
      return;
    }
    if (opcode == OP_TEMP_RESPONSE) {
      int tick = (int) (System.currentTimeMillis() & 0x7FFFFFFFL);
      overrides.put("TickCount", tick);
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

  private static void handleWave2Economy(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if (opcode == OP_CASH_EXCHANGE_MY_LIST || opcode == OP_CASH_EXCHANGE_GOLD_LIST) {
      overrides.put("MaxExchangeRate", 1.0F);
      overrides.put("MinExchangeRate", 1.0F);
      overrides.put("AvgExchangeRate", 1.0F);
      stateDao.putPreference(characterId, "cash_exchange_last_query", Integer.toHexString(opcode));
    }
  }

  private static void handleWave3Social(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if (opcode == OP_UPDATE_FRIEND_OPTION && packet.bodyLength() >= 1) {
      boolean deny = (packet.body()[0] & 0xFF) != 0;
      stateDao.putPreference(characterId, "friend_apply_deny", Boolean.toString(deny));
      return;
    }
    String targetName = tryReadLeadingWideString(packet.body());
    if (targetName.isEmpty()) {
      return;
    }
    overrides.put("TargetPlayerId", targetName);
    overrides.put("CharacterName", targetName);
    if (opcode == OP_ADD_FRIEND) {
      stateDao.upsertFriendRelation(characterId, targetName, "FRIEND", "");
      return;
    }
    if (opcode == OP_ADD_BLOCKING) {
      stateDao.upsertFriendRelation(characterId, targetName, "BLOCKED", "");
      return;
    }
    if (opcode == OP_DELETE_FRIEND || opcode == OP_DELETE_BLOCKING) {
      stateDao.deleteFriendRelation(characterId, targetName);
      return;
    }
    if (opcode == OP_CHANGE_MEMO) {
      String memo = tryReadSecondWideString(packet.body());
      overrides.put("Memo", memo);
      stateDao.upsertFriendRelation(characterId, targetName, "FRIEND", memo);
    }
  }

  private static void handleWave4Progression(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if (opcode == OP_SET_AGGRO_TARGET) {
      String target = tryReadLeadingWideString(packet.body());
      overrides.put("PlayerId", target);
      overrides.put("IsSet", !target.isEmpty());
      stateDao.putPreference(characterId, "aggro_target", target);
      return;
    }
    if (opcode == OP_CHANGE_SKILL_TAB && packet.bodyLength() >= 2) {
      int tabIndex = new PacketReader(packet.body()).u16();
      stateDao.putPreference(characterId, "skill_tab_index", Integer.toString(tabIndex));
    }
  }

  private static void handleWave5Misc(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    int opcode = packet.opcode();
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
      String cutMenu = tryReadLeadingWideString(packet.body());
      stateDao.putPreference(characterId, "custom_cut_menu", cutMenu);
      return;
    }
    if (opcode == OP_SCHOOL_ATTENDANCE_V2) {
      int previous = parseIntOrZero(stateDao.getPreference(characterId, "school_attend_v2", "0"));
      int updated = previous + 1;
      stateDao.putPreference(characterId, "school_attend_v2", Integer.toString(updated));
      overrides.put("f1", updated);
    }
  }

  private static int parseIntOrZero(String text) {
    try {
      return Integer.parseInt(text);
    } catch (NumberFormatException ignored) {
      return 0;
    }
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

  private static String tryReadSecondWideString(byte[] body) {
    if (body == null || body.length < 8) {
      return "";
    }
    int firstUnits = (body[0] & 0xFF) | ((body[1] & 0xFF) << 8);
    int offset = 2 + firstUnits * 2;
    if (firstUnits < 1 || offset + 4 > body.length) {
      return "";
    }
    int secondUnits = (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
    if (secondUnits < 1 || offset + 2 + secondUnits * 2 > body.length) {
      return "";
    }
    return new String(body, offset + 2, (secondUnits - 1) * 2, StandardCharsets.UTF_16LE);
  }
}
