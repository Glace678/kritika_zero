// 【模块职责】分流 P12 Wave1 的动作、Buff、角色选择和副本状态。
// 【上游入口与下游输出】P12WaveHandlers 调用；依据会话、权威阶段及对应数据解码业务。
// 【线程模型与不变量】只有已成立上游条件才更新；候选动作不等于命中或通关。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更只能沿原生阶段与字段证据，保留未完成和拒绝分支。

package org.jfzr.feature;

import java.lang.ref.WeakReference;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.redteam.guards.L060_BuffAuthorityGuard;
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
  private static final Set<Integer> ALLOWED_CLIENT_BUFF_HASHES = Set.of();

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

  private static final Map<Database, ConcurrentHashMap<Integer, Long>> VILLAGE_DPS_PEAK_BY_DB =
      new WeakHashMap<>();
  private static volatile WeakReference<Database> lastActiveVillageDpsDb =
      new WeakReference<>(null);

  private P12CombatStageService() {}

  public static long peakVillageDps(int characterId) {
    if (characterId <= 0) {
      return 0L;
    }
    Database activeDb = lastActiveVillageDpsDb.get();
    if (activeDb == null) {
      return 0L;
    }
    ConcurrentHashMap<Integer, Long> cache;
    synchronized (VILLAGE_DPS_PEAK_BY_DB) {
      cache = VILLAGE_DPS_PEAK_BY_DB.get(activeDb);
    }
    return cache == null ? 0L : cache.getOrDefault(characterId, 0L);
  }

  public static long peakVillageDps(P12WaveStateDao stateDao, int characterId) {
    return StageLobbyStateStore.loadPersistedVillageDps(
        stateDao, characterId, villageDpsCacheFor(stateDao));
  }

  public static long currentVillageDps(P12WaveStateDao stateDao, int characterId) {
    return StageLobbyStateStore.loadCurrentVillageDps(stateDao, characterId);
  }

  public static void resetVillageDpsSession(P12WaveStateDao stateDao, int characterId) {
    StageLobbyStateStore.resetVillageDpsSession(stateDao, characterId);
  }

  public static void resetVillageDpsPeak(P12WaveStateDao stateDao, int characterId) {
    if (characterId <= 0) {
      return;
    }
    ConcurrentHashMap<Integer, Long> cache = villageDpsCacheFor(stateDao);
    if (cache != null) {
      cache.remove(characterId);
    }
    StageLobbyStateStore.resetVillageDpsAll(stateDao, characterId);
  }

  public static void resetVillageDpsPeak(Database database) {
    if (database == null) {
      return;
    }
    synchronized (VILLAGE_DPS_PEAK_BY_DB) {
      VILLAGE_DPS_PEAK_BY_DB.remove(database);
      if (lastActiveVillageDpsDb.get() == database) {
        lastActiveVillageDpsDb = new WeakReference<>(null);
      }
    }
  }

  public static void resetVillageDpsPeak() {
    synchronized (VILLAGE_DPS_PEAK_BY_DB) {
      VILLAGE_DPS_PEAK_BY_DB.clear();
      lastActiveVillageDpsDb = new WeakReference<>(null);
    }
  }

  private static ConcurrentHashMap<Integer, Long> villageDpsCacheFor(P12WaveStateDao stateDao) {
    if (stateDao == null || stateDao.database() == null) {
      return null;
    }
    Database db = stateDao.database();
    synchronized (VILLAGE_DPS_PEAK_BY_DB) {
      ConcurrentHashMap<Integer, Long> cache =
          VILLAGE_DPS_PEAK_BY_DB.computeIfAbsent(db, ignored -> new ConcurrentHashMap<>());
      lastActiveVillageDpsDb = new WeakReference<>(db);
      return cache;
    }
  }

  public static void handleWave1(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      String systemName,
      Packet packet,
      Map<String, Object> overrides) {
    handleWave1(null, stateDao, characterId, clientSession, systemName, packet, overrides);
  }

  public static void handleWave1(
      GameContext context,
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
      handleStatus(context, stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    handleStage(context, stateDao, characterId, clientSession, packet, overrides);
  }

  private static void practiceReset(P12WaveStateDao state, Session session, Packet packet) {
    try {
      NativeRequestEnvelope.payload(packet, 0, 0);
    } catch (IllegalArgumentException malformed) {
      log.debug(
          "[Practice] ignored malformed OP_RESET_COOLDOWN account='{}': {}",
          safeAccount(session),
          malformed.getMessage());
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
      StageLobbyStateStore.handleRollDice(stateDao, characterId, packet, overrides);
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
      StagePracticeHandlers.handleVerifyEventOption(
          stateDao, characterId, clientSession, packet, overrides);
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
      StagePracticeHandlers.handleReduceCooldowns(stateDao, clientSession, packet);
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
    if (opcode == OP_BUFF_ADD) {
      processBadge(stateDao, clientSession, packet, overrides);
      return;
    }
    if (opcode == OP_BUFF_IMMUNE) {
      StagePracticeHandlers.handleBuffImmune(clientSession, packet, overrides);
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
      var decoded = P12BinaryWireCodec.decodeReply(route, body);
      int targetSerial = decoded.get("TargetSerial") instanceof Number n ? n.intValue() : 0;
      int hash = decoded.get("Hash") instanceof Number n ? n.intValue() : 0;
      if (L060_BuffAuthorityGuard.shouldSuppressClientBuffEcho(
          actor.channel() != null, dao.database().solo().enabled(),
          targetSerial, actor.playerSerial(), hash, ALLOWED_CLIENT_BUFF_HASHES)) {
        overrides.put("zenith.suppressUnresolvedReply", true);
        return;
      }
      overrides.putAll(decoded);
    }
  }

  private static void handleStatus(
      GameContext context,
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if (opcode == OP_CHANGE_VILLAGE_DPS) {
      StageLobbyStateStore.handleChangeVillageDps(
          context, stateDao, characterId, clientSession, packet, villageDpsCacheFor(stateDao), overrides);
      return;
    }
    if (opcode == OP_APPLY_PRACTICE_STATUS) {
      StagePracticeHandlers.handleApplyPracticeStatus(stateDao, clientSession, packet, overrides);
      return;
    }
    if (opcode == OP_REQUEST_CHANGE_MP) {
      StagePracticeHandlers.handleRequestChangeMp(stateDao, clientSession, packet, overrides);
    }
  }

  private static void handleStage(
      GameContext context,
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if (StageVisitRequests.handleStageArenaAndRank(
        stateDao, characterId, clientSession, opcode, packet, overrides)) {
      return;
    }
    if (StageVisitRequests.handleStageRoleAndReady(stateDao, characterId, clientSession, opcode, packet, overrides)) {
      return;
    }
    StageVisitRequests.handleStageMisc(
        context, stateDao, characterId, clientSession, opcode, packet, overrides);
  }

  public static Packet buildSectorEventPush(int eventHash, int state) {
    return StageVisitRequests.buildSectorEventPush(eventHash, state);
  }

  static String safeAccount(Session clientSession) {
    String account = clientSession.account();
    return account == null ? "" : account;
  }
}
