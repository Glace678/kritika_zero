// 【模块职责】分流 P12 Wave1 的动作、Buff、角色选择和副本状态。
// 【上游入口与下游输出】P12WaveHandlers 调用；依据会话、权威阶段及对应数据解码业务。
// 【线程模型与不变量】只有已成立上游条件才更新；候选动作不等于命中或通关。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更只能沿原生阶段与字段证据，保留未完成和拒绝分支。

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Wave 1 combat and stage business logic: ActionSystem, BuffSystem, StatusSystem, StageSystem,
 * and SectorSpecificEventSystem.
 *
 * <p>Persists combat progression, arena clear counters, cooldown policies, village DPS records,
 * and stage selection state into {@link P12WaveStateDao}. Paid effects live only in a room.
 * The client presentation packet is never an entitlement to a buff.
 */
public final class P12CombatStageService {
  public static final int OP_VERIFY_EVENT_OPTION = 0x2765;
  public static final int OP_ROLL_DICE = 0x4214;
  public static final int OP_TEMP_RESPONSE = 0x5847;
  public static final int OP_RESET_COOLDOWN = 0x834B;
  public static final int OP_REDUCE_COOLDOWNS = 0x961B;
  public static final int OP_SET_SKILL_INFINITE = 0xCFF3;
  public static final int OP_IGNORE_COOLDOWN = 0xE0FB;

  public static final int OP_BUFF_IMMUNE = 0xABEE;
  public static final int OP_BUFF_ADD = 0xBB4E;

  public static final int OP_CHANGE_VILLAGE_DPS = 0x140C;
  public static final int OP_APPLY_PRACTICE_STATUS = 0x92D2;
  public static final int OP_REQUEST_CHANGE_MP = 0xEE0B;

  public static final int OP_SEARCH_ARENA_RANK = 0x17F1;
  public static final int OP_AVAILABLE_START_STAGE = 0x1825;
  public static final int OP_ROLE_CHANGE_READY = 0x1B9D;
  public static final int OP_TELEPORT_GUIDE_POPUP = 0x23BE;
  public static final int OP_SELECT_CHAOS_DIFFICULTY = 0x2438;
  public static final int OP_REQUEST_ARENA_INFO = 0x282D;
  public static final int OP_INTRUSION_NPC_POP = 0x2997;
  public static final int OP_STAGE_RESTART_READY = 0x2A96;
  public static final int OP_RENEW_NPC_SUMMON = 0x3B4C;
  public static final int OP_ROLE_COMBAT_SELECT = 0x4D2F;
  public static final int OP_JOIN_TEST_VILLAGE = 0x584E;
  public static final int OP_ROLE_COMBAT_CANCEL = 0x6516;
  public static final int OP_REQUEST_GRADED_REWARD = 0x7408;
  public static final int OP_REQUEST_ROLE_SELECT = 0x749E;
  public static final int OP_START_EVENT_STAGE = 0x81A0;
  public static final int OP_REQUEST_ARENA_CLEAR_COUNT = 0x8212;
  public static final int OP_ADD_ACTION_COMMAND = 0x87C3;
  public static final int OP_JOIN_TEST_STAGE = 0xACDF;
  public static final int OP_WATCH_STAGE = 0xB88A;
  public static final int OP_REQUEST_RECHALLENGE = 0xBDD4;
  public static final int OP_MONSTER_WAVE_RANK = 0xC215;
  public static final int OP_TRANSFORM_MONSTER = 0xD509;
  public static final int OP_LIST_ACCOUNT_STAGE_LIMIT = 0xD9DC;
  public static final int OP_RENEW_PRACTICE = 0xDBCD;
  public static final int OP_SEARCH_MONSTER_WAVE_RANK = 0xE252;
  public static final int OP_NPC_HUNTING_END = 0xEB76;
  public static final int OP_REQUEST_ARENA_RANK = 0xF27F;

  public static final int S2C_SECTOR_EVENT_START = 0x5C63;
  public static final String GM_ACCOUNTS_PROP = "jfzr.gm.accounts";
  private static final Logger log = LoggerFactory.getLogger(P12CombatStageService.class);

  private static final ConcurrentHashMap<Integer, Long> VILLAGE_DPS_PEAK =
      new ConcurrentHashMap<>();

  private P12CombatStageService() {}

  public static long peakVillageDps(int characterId) {
    return VILLAGE_DPS_PEAK.getOrDefault(characterId, 0L);
  }

  public static void handleWave1(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      String systemName,
      Packet packet,
      Map<String, Object> overrides) {
    if ("ActionSystem".equals(systemName)) {
      if (packet.opcode() == OP_RESET_COOLDOWN) {
        practiceReset(stateDao, clientSession, packet);
        return;
      }
      handleAction(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if ("BuffSystem".equals(systemName)) {
      handleBuff(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if ("StatusSystem".equals(systemName)) {
      handleStatus(stateDao, characterId, packet, overrides);
      return;
    }
    handleStage(stateDao, characterId, clientSession, packet, overrides);
  }

  private static void practiceReset(P12WaveStateDao state, Session session, Packet packet) {
    try {
      NativeRequestEnvelope.payload(packet, 0, 0);
    } catch (IllegalArgumentException malformed) {
      return;
    }
    // The route is one-way. The shared P12 audit counts arrivals, not successful resets.
    session.stageRoom().combat().requestPracticeReset(state.database(), session);
  }

  private static void handleAction(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if (opcode == OP_ROLL_DICE) {
      int roll = 1 + Math.floorMod((int) (System.nanoTime() ^ characterId), 100);
      overrides.put("RandomNumber", roll);
      stateDao.putPreference(characterId, "last_dice_roll", Integer.toString(roll));
      return;
    }
    if (opcode == OP_TEMP_RESPONSE) {
      int tick =
          packet.bodyLength() >= 4
              ? (int) new PacketReader(packet.body()).u32()
              : (int) (System.currentTimeMillis() & 0x7FFFFFFFL);
      overrides.put("TickCount", tick);
      return;
    }
    if (opcode == OP_VERIFY_EVENT_OPTION) {
      stateDao.incrementProgressionLevel(characterId, "action_verify_options", "OK", 1);
      return;
    }
    handleCooldownControls(stateDao, characterId, clientSession, opcode, packet, overrides);
  }

  private static void handleCooldownControls(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (opcode == OP_REDUCE_COOLDOWNS) {
      stateDao.incrementProgressionLevel(characterId, "cooldown_reduces", "REDUCED", 1);
      return;
    }
    if (opcode != OP_SET_SKILL_INFINITE && opcode != OP_IGNORE_COOLDOWN) {
      return;
    }
    if (!hasGmPrivilege(stateDao, clientSession)) {
      log.warn(
          "[Security] rejected unprivileged combat flag op=0x{} account='{}'",
          Integer.toHexString(opcode),
          safeAccount(clientSession));
      overrides.put("Result", 1);
      return;
    }
    if (packet.bodyLength() < 1) {
      overrides.put("Result", 1);
      return;
    }
    boolean enabled = (packet.body()[0] & 0xFF) != 0;
    String key = opcode == OP_SET_SKILL_INFINITE ? "skill_infinite_mode" : "ignore_cooldown";
    if (opcode == OP_SET_SKILL_INFINITE) {
      stateDao.putPreference(characterId, key, Boolean.toString(enabled));
    }
    stateDao.upsertProgressionState(characterId, key, Boolean.toString(enabled), enabled ? 1 : 0);
  }

  public static boolean hasGmPrivilege(P12WaveStateDao stateDao, Session clientSession) {
    if (clientSession == null) {
      return false;
    }
    String account = safeAccount(clientSession);
    if (account.isBlank()) {
      return false;
    }
    boolean listed = isAllowlistedGm(account);
    if (stateDao == null || stateDao.database() == null) {
      return listed;
    }
    return checkDbGmAndStatus(stateDao, account, clientSession.accountId(), listed);
  }

  private static boolean isAllowlistedGm(String account) {
    String configured = System.getProperty(GM_ACCOUNTS_PROP, "");
    if (configured.isBlank()) {
      return false;
    }
    for (String entry : configured.split(",")) {
      if (account.equals(entry.trim())) {
        return true;
      }
    }
    return false;
  }

  private static boolean checkDbGmAndStatus(
      P12WaveStateDao stateDao, String account, long accountId, boolean allowlisted) {
    try (Connection connection = stateDao.database().open()) {
      if (accountId > 0L && tableExists(connection, "account") && isAccountBanned(connection, accountId)) {
        return false;
      }
      if (allowlisted) {
        return true;
      }
      if (!tableExists(connection, "p12_gm_privilege")) {
        return false;
      }
      try (PreparedStatement stmt =
          connection.prepareStatement(
              "SELECT gm_level FROM p12_gm_privilege WHERE account_login = ? LIMIT 1")) {
        stmt.setString(1, account);
        try (ResultSet rows = stmt.executeQuery()) {
          return rows.next() && rows.getInt(1) >= 1;
        }
      }
    } catch (SQLException failure) {
      log.warn("[Security] GM privilege check failed account='{}': {}", account, failure.getMessage());
      return false;
    }
  }

  private static boolean isAccountBanned(Connection connection, long accountId) throws SQLException {
    try (PreparedStatement stmt =
        connection.prepareStatement("SELECT banned FROM account WHERE id = ? LIMIT 1")) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() && rows.getInt(1) != 0;
      }
    }
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    try (PreparedStatement stmt =
        connection.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      stmt.setString(1, tableName);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void handleBuff(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    byte[] body = packet.body();
    int playerSerial = clientSession.playerSerial();
    if (opcode == OP_BUFF_ADD) {
      processBadge(stateDao, clientSession, packet, overrides);
      return;
    }
    if (opcode == OP_BUFF_IMMUNE) {
      int target = body.length >= 4 ? readInt(body, 0) : playerSerial;
      int caster = body.length >= 8 ? readInt(body, 4) : playerSerial;
      int hash = body.length >= 12 ? readInt(body, 8) : 1;
      int level = body.length >= 16 ? readInt(body, 12) : 1;
      int dupCount = body.length >= 20 ? readInt(body, 16) : 1;
      overrides.put("TargetSerial", target);
      overrides.put("CasterSerial", caster);
      overrides.put("Hash", hash);
      overrides.put("Level", level);
      overrides.put("DuplicationCount", dupCount);
      stateDao.incrementProgressionLevel(characterId, "buff_immune_hits", Integer.toString(hash), 1);
    }
  }

  private static void processBadge(
      P12WaveStateDao dao, Session actor, Packet packet, Map<String, Object> overrides) {
    int size = 30;
    if (actor.channel() != null && dao.database().solo().enabled()) {
      // Both::BuffSystem uses the same opcode in either direction. Never echo the client fields.
      overrides.put("zenith.suppressUnresolvedReply", true);
      actor.stageRoom().combat().observeBlessing(dao.database(), actor, packet);
      return;
    }
    // Keep the offline codec check and the unmodified game's direct reply distinct from solo.
    byte[] body = packet.body();
    if (actor.channel() != null) {
      try {
        body = NativeRequestEnvelope.payload(packet, size, size);
      } catch (IllegalArgumentException invalid) {
        overrides.put("zenith.suppressUnresolvedReply", true);
        return;
      }
    }
    if (body.length == size) {
      var route = P12BinaryWireCodec.route(packet.opcode());
      overrides.putAll(P12BinaryWireCodec.decodeReply(route, body));
    }
  }

  private static void handleStatus(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if (opcode == OP_CHANGE_VILLAGE_DPS) {
      long dps = packet.bodyLength() >= 8 ? new PacketReader(packet.body()).u64() : 0L;
      long clamped = Math.max(0L, dps);
      long peak = VILLAGE_DPS_PEAK.merge(characterId, clamped, Math::max);
      stateDao.upsertProgressionState(
          characterId, "village_dps_peak", Long.toString(peak), (int) Math.min(Integer.MAX_VALUE, peak));
      overrides.put("Value", clamped);
      return;
    }
    if (opcode == OP_APPLY_PRACTICE_STATUS) {
      stateDao.incrementProgressionLevel(characterId, "practice_status_applies", "APPLIED", 1);
      return;
    }
    if (opcode == OP_REQUEST_CHANGE_MP) {
      overrides.put("ShowUi", true);
      stateDao.incrementProgressionLevel(characterId, "mp_delta_requests", "OK", 1);
    }
  }

  private static void handleStage(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if (handleStageArenaAndRank(stateDao, characterId, clientSession, opcode, overrides)) {
      return;
    }
    if (handleStageRoleAndReady(stateDao, characterId, clientSession, opcode, packet, overrides)) {
      return;
    }
    handleStageMisc(stateDao, characterId, clientSession, opcode, packet, overrides);
  }

  private static boolean handleStageArenaAndRank(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Map<String, Object> overrides) {
    String playerName = safeAccount(clientSession);
    if (opcode == OP_REQUEST_ARENA_INFO) {
      int cleared = stateDao.loadProgressionLevel(characterId, "arena_clear_floor", 1);
      overrides.put("LastSectorClearTime", 45L);
      overrides.put("ClearFloorNumber", (long) cleared);
      overrides.put("StartedFloorNumber", 1L);
      overrides.put("OneTimeRewardSectorWhenStarted", 1L);
      overrides.put("OneTimeRewardSector", (long) cleared);
      overrides.put("NeedNewArenaInfo", false);
      return true;
    }
    if (opcode == OP_REQUEST_ARENA_CLEAR_COUNT) {
      int clears = stateDao.loadProgressionLevel(characterId, "arena_clear_count", 1);
      overrides.put("ClearCount", (long) clears);
      return true;
    }
    if (org.jfzr.pvp.RankingPersistenceService.supportsStageRank(opcode)) {
      org.jfzr.pvp.RankingPersistenceService.handleStageRank(
          stateDao, characterId, clientSession, opcode, overrides);
      return true;
    }
    return false;
  }

  private static boolean handleStageRoleAndReady(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    int serial = clientSession.playerSerial();
    if (opcode == OP_AVAILABLE_START_STAGE) {
      overrides.put("PlayerId", safeAccount(clientSession));
      return true;
    }
    if (opcode == OP_ROLE_CHANGE_READY) {
      boolean ready = packet.bodyLength() < 1 || (packet.body()[0] & 0xFF) != 0;
      overrides.put("ActorSerial", serial);
      overrides.put("IsReady", ready);
      stateDao.upsertProgressionState(
          characterId, "role_change_ready", Boolean.toString(ready), ready ? 1 : 0);
      return true;
    }
    if (opcode == OP_STAGE_RESTART_READY) {
      int state = packet.bodyLength() >= 4 ? readInt(packet.body(), 0) : 1;
      overrides.put("ReadyPlayerSerial", serial);
      overrides.put("ReadyState", state);
      stateDao.upsertProgressionState(characterId, "stage_restart_ready", "READY", state);
      return true;
    }
    if (opcode == OP_ROLE_COMBAT_SELECT) {
      byte[] body = packet.body();
      String stageId = tryReadWideStringAt(body, 0);
      String safeStage = stageId.isEmpty() ? "Ep01Stage01" : stageId;
      int diffOffset = nextWideStringOffset(body, 0);
      int difficulty =
          diffOffset > 0 && diffOffset + 4 <= body.length ? readInt(body, diffOffset) : 1;
      overrides.put("StageId", safeStage);
      overrides.put("DifficultyType", difficulty);
      stateDao.upsertProgressionState(characterId, "role_combat_stage", safeStage, difficulty);
      return true;
    }
    if (opcode == OP_ROLE_COMBAT_CANCEL) {
      stateDao.upsertProgressionState(characterId, "role_combat_stage", "", 0);
      return true;
    }
    if (opcode == OP_REQUEST_ROLE_SELECT) {
      int roleType = packet.bodyLength() >= 4 ? readInt(packet.body(), 0) : 1;
      overrides.put("RoleType", roleType);
      overrides.put("ActorSerial", serial);
      stateDao.upsertProgressionState(characterId, "selected_role_type", "SELECTED", roleType);
      return true;
    }
    return false;
  }

  private static void handleStageMisc(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (opcode == OP_SELECT_CHAOS_DIFFICULTY && packet.bodyLength() >= 4) {
      int difficulty = readInt(packet.body(), 0);
      stateDao.putPreference(characterId, "chaos_tower_difficulty", Integer.toString(difficulty));
      stateDao.upsertProgressionState(
          characterId, "chaos_tower_difficulty", Integer.toString(difficulty), difficulty);
      return;
    }
    if (opcode == OP_START_EVENT_STAGE) {
      overrides.put("IsValidationPass", true);
      stateDao.incrementProgressionLevel(characterId, "event_stage_runs", "STARTED", 1);
      return;
    }
    if (opcode == OP_REQUEST_GRADED_REWARD) {
      int sectors = stateDao.incrementProgressionLevel(characterId, "arena_clear_floor", "CLEAR", 1);
      stateDao.incrementProgressionLevel(characterId, "arena_clear_count", "CLEAR", 1);
      overrides.put("MvpPlayerId", safeAccount(clientSession));
      overrides.put("MvpPlayerClass", 1);
      overrides.put("ClearedSectorCount", (long) sectors);
      return;
    }
    if (opcode == OP_ADD_ACTION_COMMAND) {
      String command = tryReadWideString(packet.body());
      overrides.put("ActorSerial", clientSession.playerSerial());
      overrides.put("CommandId", command.isEmpty() ? "DEFAULT_CMD" : command);
      return;
    }
    if (opcode == OP_WATCH_STAGE) {
      overrides.put("StageHash", 1);
      overrides.put("SectorId", "Sector01");
      overrides.put("Difficulty", 1);
      overrides.put("SelectedRouteIndex", 0);
      overrides.put("IsPvp", false);
      overrides.put("RoomNumber", 1L);
      return;
    }
    if (opcode == OP_TRANSFORM_MONSTER) {
      overrides.put("IsValiationPass", true);
      overrides.put("IsMovePosition", false);
      overrides.put("NpcId", "Monster_Default");
      return;
    }
    handleStageNavigationAndCounters(stateDao, characterId, opcode, packet, overrides);
  }

  private static void handleStageNavigationAndCounters(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (opcode == OP_JOIN_TEST_VILLAGE) {
      String target = tryReadWideStringAt(packet.body(), 0);
      stateDao.upsertProgressionState(
          characterId, "last_test_village", target.isEmpty() ? "Village01" : target, 1);
      return;
    }
    if (opcode == OP_JOIN_TEST_STAGE) {
      byte[] body = packet.body();
      int stageHash = body.length >= 4 ? readInt(body, 0) : 0;
      String sectorId = tryReadWideStringAt(body, 4);
      int diffOff = nextWideStringOffset(body, 4);
      int difficulty = diffOff > 0 && diffOff + 4 <= body.length ? readInt(body, diffOff) : 1;
      String label = sectorId.isEmpty() ? "Stage_" + stageHash : sectorId;
      stateDao.upsertProgressionState(characterId, "last_test_stage", label, difficulty);
      return;
    }
    if (opcode == OP_REQUEST_RECHALLENGE || opcode == OP_TELEPORT_GUIDE_POPUP) {
      stateDao.incrementProgressionLevel(characterId, "stage_rechallenges", "OK", 1);
      return;
    }
    if (opcode == OP_LIST_ACCOUNT_STAGE_LIMIT) {
      overrides.put("Index", 1L);
      return;
    }
    if (opcode == OP_NPC_HUNTING_END) {
      overrides.put("EndType", 0);
      stateDao.incrementProgressionLevel(characterId, "npc_hunting_clears", "DONE", 1);
      return;
    }
    if (opcode == OP_INTRUSION_NPC_POP
        || opcode == OP_RENEW_NPC_SUMMON
        || opcode == OP_RENEW_PRACTICE) {
      stateDao.incrementProgressionLevel(
          characterId, "stage_event_" + Integer.toHexString(opcode), "OK", 1);
    }
  }

  public static Packet buildSectorEventPush(int eventHash, int state) {
    if (!P12BinaryWireCodec.supportsS2c(S2C_SECTOR_EVENT_START)) {
      return null;
    }
    LinkedHashMap<String, Object> values = new LinkedHashMap<>();
    values.put("EventHash", eventHash);
    values.put("State", state);
    return P12BinaryWireCodec.encodeS2c(S2C_SECTOR_EVENT_START, values);
  }

  private static String safeAccount(Session clientSession) {
    String account = clientSession.account();
    return account == null ? "" : account;
  }

  private static int readInt(byte[] body, int offset) {
    return (body[offset] & 0xFF)
        | ((body[offset + 1] & 0xFF) << 8)
        | ((body[offset + 2] & 0xFF) << 16)
        | ((body[offset + 3] & 0xFF) << 24);
  }

  private static int readU16(byte[] body, int offset) {
    return (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
  }

  private static String tryReadWideString(byte[] body) {
    return tryReadWideStringAt(body, 0);
  }

  private static String tryReadWideStringAt(byte[] body, int offset) {
    if (body == null || offset < 0 || offset + 4 > body.length) {
      return "";
    }
    int codeUnits = readU16(body, offset);
    if (codeUnits < 1 || offset + 2 + codeUnits * 2 > body.length) {
      return "";
    }
    return new String(body, offset + 2, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
  }

  private static int nextWideStringOffset(byte[] body, int offset) {
    if (body == null || offset < 0 || offset + 2 > body.length) {
      return -1;
    }
    int codeUnits = readU16(body, offset);
    int next = offset + 2 + codeUnits * 2;
    return codeUnits >= 1 && next <= body.length ? next : -1;
  }
}
