package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;

/**
 * Wave 4 progression business logic plus binary-verified push S2C builders for push-only systems.
 *
 * <p>Covers Actor, AutoBattle, Contract, DailyTodo, Quest, Servant, SpecialAttack, Title (Wave 4),
 * delegates Wave 1 to {@link P12CombatStageService} and Wave 5 to {@link P12EventSessionService},
 * and exposes server-initiated S2C emitters for AnnonceSystem, AasSystem, CustomizingSystem, and
 * SubMissionSystem.
 */
public final class P12ProgressionMiscService {
  public static final int OP_ROLL_DICE = P12CombatStageService.OP_ROLL_DICE;
  public static final int OP_TEMP_RESPONSE = P12CombatStageService.OP_TEMP_RESPONSE;
  public static final int OP_RESET_COOLDOWN = P12CombatStageService.OP_RESET_COOLDOWN;
  public static final int OP_SET_SKILL_INFINITE = P12CombatStageService.OP_SET_SKILL_INFINITE;
  public static final int OP_SELECT_CHAOS_DIFFICULTY =
      P12CombatStageService.OP_SELECT_CHAOS_DIFFICULTY;

  public static final int OP_PRESS_INTERACTIVE_NPC = 0x29DD;
  public static final int OP_EXPIRE_RETURN = 0x2DAA;
  public static final int OP_RELEASE_INTERACTIVE_NPC = 0x3366;
  public static final int OP_UPGRADE_ABILITY = 0x3BAC;
  public static final int OP_SWAP_SELECT_SLOT = 0x3E07;
  public static final int OP_EQUIP_ABILITIES = 0xB95D;
  public static final int OP_SET_AGGRO_TARGET = 0xCD02;
  public static final int OP_ENTER_AUTO_HUNTING = 0xDA0D;
  public static final int OP_REWARD_AUTO_HUNTING = 0x7AF6;
  public static final int OP_CANCEL_AUTO_HUNTING = 0xEDBA;
  public static final int OP_CHANGE_SKILL_TAB = 0xE5F2;

  public static final int OP_REWARD_BATTLE_PASS = 0x9ECF;
  public static final int OP_SELECT_BP_ROYAL = 0xF250;
  public static final int OP_AUTOBATTLE_SELECT_CARD = 0x034B;
  public static final int OP_AUTOBATTLE_FINISH = 0x3208;
  public static final int OP_AUTOBATTLE_ROOM_LIST = 0x4921;
  public static final int OP_AUTOBATTLE_LEAVE = 0x8EFD;
  public static final int OP_AUTOBATTLE_READY = 0xA3D6;
  public static final int OP_AUTOBATTLE_CREATE = 0xCE20;
  public static final int OP_AUTOBATTLE_END = 0xDDCD;
  public static final int OP_AUTOBATTLE_JOIN = 0xEB2A;

  public static final int OP_SPECIAL_ATTACK_START = 0x1B23;
  public static final int OP_SPECIAL_ATTACK_INACTIVATE = 0x421F;
  public static final int OP_SPECIAL_ATTACK_ACTIVATE = 0x6AB1;
  public static final int OP_SERVANT_RIDE = 0xA027;
  public static final int OP_TITLE_EXPIRED = 0x9484;

  public static final int OP_SET_ALLOW_DISPLAY_INFO =
      P12EventSessionService.OP_SET_ALLOW_DISPLAY_INFO;
  public static final int OP_SET_ANONYMITY_STATE = P12EventSessionService.OP_SET_ANONYMITY_STATE;
  public static final int OP_UPDATE_CUSTOM_CUT_MENU =
      P12EventSessionService.OP_UPDATE_CUSTOM_CUT_MENU;
  public static final int OP_CREATE_SECOND_PWD = P12EventSessionService.OP_CREATE_SECOND_PWD;
  public static final int OP_AUTH_SECOND_PWD = P12EventSessionService.OP_AUTH_SECOND_PWD;
  public static final int OP_DELETE_SECOND_PWD = P12EventSessionService.OP_DELETE_SECOND_PWD;
  public static final int OP_SCHOOL_ATTENDANCE_V2 = P12EventSessionService.OP_SCHOOL_ATTENDANCE_V2;
  public static final int OP_BINGO_DATA = P12EventSessionService.OP_BINGO_DATA;
  public static final int OP_REMOVE_TUTORIAL = P12EventSessionService.OP_REMOVE_TUTORIAL;

  public static final int S2C_ANNONCE_WORLD_NOTICE = 0x2DBC;
  public static final int S2C_AAS_NOTIFY_STATE = 0x1B4D;
  public static final int S2C_CUSTOMIZING_CHANGE = 0x66AA;
  public static final int S2C_SUBMISSION_COMPLETE = 0x85F5;

  private static final ConcurrentHashMap<Integer, String> AUTOBATTLE_STATE =
      new ConcurrentHashMap<>();

  private P12ProgressionMiscService() {}

  public static String currentAutoBattleState(int characterId) {
    return AUTOBATTLE_STATE.getOrDefault(characterId, "IDLE");
  }

  public static void handleWave1(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      String systemName,
      Packet packet,
      Map<String, Object> overrides) {
    P12CombatStageService.handleWave1(
        stateDao, characterId, clientSession, systemName, packet, overrides);
  }

  public static void handleWave4(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      String systemName,
      Packet packet,
      Map<String, Object> overrides) {
    if ("AutoBattleSystem".equals(systemName)) {
      handleAutoBattle(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if ("ActorSystem".equals(systemName)) {
      handleActor(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if ("DailyTodoSystem".equals(systemName)) {
      handleDailyTodo(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    handleWave4AuxiliarySystems(stateDao, characterId, clientSession, systemName, packet, overrides);
  }

  public static void handleWave5(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      String systemName,
      Packet packet,
      Map<String, Object> overrides) {
    P12EventSessionService.handleWave5(
        stateDao, characterId, clientSession, systemName, packet, overrides);
  }

  private static void handleAutoBattle(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    String account = clientSession.account() == null ? "Player" : clientSession.account();
    String status =
        switch (opcode) {
          case OP_AUTOBATTLE_CREATE -> "ROOM_OPEN";
          case OP_AUTOBATTLE_JOIN -> "JOINED";
          case OP_AUTOBATTLE_READY -> "READY";
          case OP_AUTOBATTLE_SELECT_CARD -> "CARD_SELECT";
          case OP_AUTOBATTLE_FINISH, OP_AUTOBATTLE_END -> "COMPLETED";
          case OP_AUTOBATTLE_LEAVE -> "LEFT";
          default -> "RUNNING";
        };
    int clears =
        (opcode == OP_AUTOBATTLE_FINISH || opcode == OP_AUTOBATTLE_END)
            ? stateDao.incrementProgressionLevel(characterId, "autobattle_clears", status, 1)
            : stateDao.loadProgressionLevel(characterId, "autobattle_clears", 0);
    AUTOBATTLE_STATE.put(characterId, status);
    stateDao.upsertAutoBattle(characterId, "AutoBattleArena", status, clears);
    overrides.put("Result", 0);
    overrides.put("RoomNumber", Math.max(1, characterId));
    overrides.put("OwnerPlayerId", account);
    overrides.put("OwnerLevel", 60L);
    overrides.put("BattleCost", 10L);
    overrides.put("IsRoomOwner", true);
    overrides.put("IsCanBattle", true);
    overrides.put("CurrentRound", Math.max(1, clears));
    overrides.put("WonTeamType", 1);
    overrides.put("WonTeamPlayerId", account);
    overrides.put("MaxPageCount", 1);
    overrides.put("CurrentPageCount", 1);
  }

  private static void handleActor(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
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
      stateDao.upsertProgressionState(characterId, "ability_level", "UPGRADED", nextLevel);
      overrides.put("Level", nextLevel);
      overrides.put("AbilityPoint", Math.max(0, 100 - nextLevel));
      return;
    }
    if (opcode == OP_CHANGE_SKILL_TAB && packet.bodyLength() >= 2) {
      int tabIndex = new PacketReader(packet.body()).u16();
      stateDao.putPreference(characterId, "skill_tab_index", Integer.toString(tabIndex));
      stateDao.upsertProgressionState(characterId, "skill_tab_index", "TAB", tabIndex);
      return;
    }
    handleActorInteractiveAndAutoHunt(stateDao, characterId, clientSession, opcode, packet, overrides);
  }

  private static void handleActorInteractiveAndAutoHunt(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (opcode == OP_PRESS_INTERACTIVE_NPC || opcode == OP_RELEASE_INTERACTIVE_NPC) {
      byte[] body = packet.body();
      int npcSerial = body != null && body.length >= 4 ? (int) new PacketReader(body).u32() : 1;
      int justTime = 1;
      if (opcode == OP_RELEASE_INTERACTIVE_NPC && body != null && body.length >= 8) {
        PacketReader reader = new PacketReader(body);
        reader.u32();
        justTime = (int) reader.u32();
      }
      overrides.put("NpcSerial", npcSerial);
      overrides.put("ActivateOwner", clientSession.playerSerial());
      overrides.put("JustTimeResult", justTime);
      stateDao.upsertProgressionState(characterId, "interactive_npc", "USED", npcSerial);
      return;
    }
    if (opcode == OP_ENTER_AUTO_HUNTING
        || opcode == OP_REWARD_AUTO_HUNTING
        || opcode == OP_CANCEL_AUTO_HUNTING) {
      String state = opcode == OP_CANCEL_AUTO_HUNTING ? "CANCELLED" : "ACTIVE";
      stateDao.upsertProgressionState(characterId, "auto_hunting", state, 1);
      overrides.put("OidPlayer", (long) Math.max(1, characterId));
      return;
    }
    if (opcode == OP_EXPIRE_RETURN) {
      overrides.put("BenefitType", 1);
      stateDao.upsertProgressionState(characterId, "return_benefit", "EXPIRED", 0);
      return;
    }
    stateDao.incrementProgressionLevel(
        characterId, "actor_op_" + Integer.toHexString(opcode), "OK", 1);
  }

  private static void handleDailyTodo(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if (opcode == OP_REWARD_BATTLE_PASS) {
      int step = stateDao.incrementEventProgress(characterId, "battle_pass_reward", 1);
      overrides.put("Grade", 1);
      overrides.put("Level", step);
      return;
    }
    if (opcode == OP_SELECT_BP_ROYAL) {
      overrides.put("RoyalPlayerSerial", (long) Math.max(1, clientSession.playerSerial()));
      stateDao.upsertProgressionState(characterId, "battle_pass_royal", "SELECTED", 1);
    }
  }

  private static void handleWave4AuxiliarySystems(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      String systemName,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if ("SpecialAttackSystem".equals(systemName)) {
      byte[] body = packet.body();
      int serial = clientSession.playerSerial();
      int targetSerial = 1;
      if (opcode == OP_SPECIAL_ATTACK_START) {
        targetSerial = body != null && body.length >= 4 ? (int) new PacketReader(body).u32() : 1;
      } else if (body != null && body.length >= 8) {
        PacketReader reader = new PacketReader(body);
        serial = (int) reader.u32();
        targetSerial = (int) reader.u32();
      } else if (body != null && body.length >= 4) {
        targetSerial = (int) new PacketReader(body).u32();
      }
      overrides.put("Serial", serial);
      overrides.put("TargetSerial", targetSerial);
      stateDao.incrementProgressionLevel(characterId, "special_attacks", "USED", 1);
      return;
    }
    if ("ContractSystem".equals(systemName)) {
      stateDao.upsertProgressionState(
          characterId, "contract_state", Integer.toHexString(opcode), 0);
      return;
    }
    if ("QuestSystem".equals(systemName)) {
      stateDao.incrementProgressionLevel(
          characterId, "quest_aux_" + Integer.toHexString(opcode), "DONE", 1);
      return;
    }
    if ("ServantSystem".equals(systemName)) {
      stateDao.upsertProgressionState(characterId, "servant_riding", "RIDING", 1);
      return;
    }
    if ("TitleSystem".equals(systemName)) {
      stateDao.upsertProgressionState(characterId, "title_expired_checked", "CHECKED", 1);
      return;
    }
    stateDao.incrementProgressionLevel(
        characterId, "w4_" + systemName + "_" + Integer.toHexString(opcode), "OK", 1);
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
