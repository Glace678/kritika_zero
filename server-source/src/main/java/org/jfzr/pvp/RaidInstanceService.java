// 【模块职责】保留团队副本的公开 Java 契约、事件监听与 28 个协议操作的分派。
// 【上游与下游】P12SocialService 与 P12RaidQueries 进入此处；实际建团、招募、战斗、发奖各归相应领域类。
// 【线程与不变量】可见签名、事件及协议形状不变；写事务和投递分别由真实领域类负责。
// 【修改指南】改玩法进入对应领域类，而不是在入口再写一套 SQL；用组队和周锁重放核查。
package org.jfzr.pvp;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.WeekFields;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;
import org.jfzr.world.zenithboss.WorldBossQueries;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class RaidInstanceService {
  public static final int OP_REFRESH_WORLD_BOSS = 0x1ABF;
  public static final int OP_RAID_FAIL = 0x365A;
  public static final int OP_UPDATE_STAGE_STATE = 0x437E;
  public static final int OP_UNREG_REQUESTER = 0x4434;
  public static final int OP_KICK_MEMBER = 0x4701;
  public static final int OP_INVITE_REQUESTER = 0x490E;
  public static final int OP_LEAVE_WAITING = 0x535F;
  public static final int OP_AUTO_JOIN_DELAY = 0x555D;
  public static final int OP_REQ_JOIN_LIST = 0x5785;
  public static final int OP_UPDATE_MEMBER_INFO = 0x57F0;
  public static final int OP_EDIT_RAID = 0x59A3;
  public static final int OP_CREATE_RAID = 0x685A;
  public static final int OP_ANSWER_REQUESTER = 0x6B4A;
  public static final int OP_CANCEL_KICK = 0x723E;
  public static final int OP_SET_RAID_PARTY = 0x855B;
  public static final int OP_REQ_JOIN_RAID = 0x92F8;
  public static final int OP_ANSWER_KICK = 0x97F0;
  public static final int OP_JOIN_WAITING = 0xA120;
  public static final int OP_REQ_RAID_LIST = 0xA177;
  public static final int OP_REG_JOIN_LIST = 0xBB13;
  public static final int OP_START_RAID = 0xC4F9;
  public static final int OP_LEAVE_RAID = 0xCA63;
  public static final int OP_CHANGE_LEADER = 0xD5DC;
  public static final int OP_REMOVE_TIMEOUT = 0xD9CF;
  public static final int OP_REG_REQUESTER = 0xE520;
  public static final int OP_REQ_SIMPLE_INFO = 0xF20B;
  public static final int OP_CHANGE_READY = 0xFCD8;
  public static final int OP_ANSWER_JOIN = 0xFD46;

  public static final Set<Integer> SUPPORTED_OPCODES = Set.of(
      OP_REFRESH_WORLD_BOSS, OP_RAID_FAIL, OP_UPDATE_STAGE_STATE, OP_UNREG_REQUESTER,
      OP_KICK_MEMBER, OP_INVITE_REQUESTER, OP_LEAVE_WAITING, OP_AUTO_JOIN_DELAY,
      OP_REQ_JOIN_LIST, OP_UPDATE_MEMBER_INFO, OP_EDIT_RAID, OP_CREATE_RAID,
      OP_ANSWER_REQUESTER, OP_CANCEL_KICK, OP_SET_RAID_PARTY, OP_REQ_JOIN_RAID,
      OP_ANSWER_KICK, OP_JOIN_WAITING, OP_REQ_RAID_LIST, OP_REG_JOIN_LIST,
      OP_START_RAID, OP_LEAVE_RAID, OP_CHANGE_LEADER, OP_REMOVE_TIMEOUT,
      OP_REG_REQUESTER, OP_REQ_SIMPLE_INFO, OP_CHANGE_READY, OP_ANSWER_JOIN);

  public static final int MAX_RAID_MEMBERS = 8;
  public static final int COND_OK = 0;
  public static final int COND_LEVEL_TOO_LOW = 1;
  public static final int COND_OVERPOWER_TOO_LOW = 2;
  public static final int COND_MEMBER_LOCKED_OUT = 3;
  public static final int COND_MEMBER_NOT_READY = 4;
  public static final int COND_MEMBER_NOT_IN_WAITING = 5;
  public static final int COND_INVALID_STATE = 6;
  public static final int S2C_SET_RAID_INFO = 1074;
  public static final int S2C_ANSWER_KICK_MEMBER = 5834;
  public static final int S2C_RAID_FAIL = 10862;
  public static final int S2C_KICK_MEMBER = 12843;
  public static final int S2C_INVITE_JOIN_RAID_REQUESTER = 13710;
  public static final int S2C_CANCEL_KICK_MEMBER = 21388;
  public static final int S2C_CHANGE_RAID_READY_STATE = 21479;
  public static final int S2C_START_RAID = 27799;
  public static final int S2C_UPDATE_ALL_RAID_STAGE_STATE = 64411;
  public static final int S2C_LEAVE_RAID = 64893;

  static final Logger log = LoggerFactory.getLogger(RaidInstanceService.class);
  public static final int MAX_TITLE_LENGTH = 64;
  public static final int MAX_PARTY_INDEX = 3;
  public static final long INVITE_TTL_MS = 300_000L;
  public static final long KICK_VOTE_TTL_MS = 60_000L;
  public static final long DEFAULT_DISCONNECT_GRACE_MS = 180_000L;
  private static final long DOTNET_EPOCH_OFFSET_MS = 62_135_596_800_000L;

  public enum RaidEventType {
    JOINED, LEFT, KICKED, EDITED, PARTY_CHANGED, LEADER_CHANGED,
    STARTED, STAGE_ADVANCED, CLEARED, FAILED, DISBANDED, DELAY_REJOINED, INVITED
  }

  public record RaidEvent(
      RaidEventType type, int raidSerial, int actorId, int targetId,
      String detail, long timestampMs) {}

  @FunctionalInterface
  public interface RaidEventListener {
    void onEvent(RaidEvent event);
  }

  private static final RaidEventListener NOOP_LISTENER = event -> {};
  private static volatile RaidEventListener eventListener = NOOP_LISTENER;

  private RaidInstanceService() {}

  static long toDotNetTicks(long epochMs) {
    return epochMs <= 0L ? 0L : (epochMs + DOTNET_EPOCH_OFFSET_MS) * 10_000L;
  }

  static boolean hasActiveSession(int characterId) {
    return RaidSessionDelivery.hasActiveSession(characterId);
  }

  static void deliverToMemberAsync(int targetCharId, Packet packet) {
    RaidSessionDelivery.deliverToMemberAsync(targetCharId, packet);
  }

  public enum EntryPolicy {
    LEGACY,
    STRICT,
    STRICT_REQUIRE_PROFILE
  }

  public enum StartRaidPolicy {
    LEGACY,
    STRICT
  }

  public record RaidEntryRequirement(int minLevel, long minOverPower) {}

  public record RaidActionResult(
      boolean success, int raidSerial, int conditionResult, String message) {
    static RaidActionResult ok(int raidSerial) {
      return new RaidActionResult(true, raidSerial, COND_OK, "");
    }

    static RaidActionResult fail(int raidSerial, int conditionResult, String message) {
      return new RaidActionResult(
          false, raidSerial, conditionResult, message == null ? "" : message);
    }
  }

  public record RaidSummary(
      int raidSerial, String title, String regionId, int leaderId,
      String state, int currentPhase, int maxPhases, int memberCount) {}

  public record RaidLootGrant(int characterId, long goldReward, long diaReward, String itemId) {}

  public record RaidClearOutcome(
      int raidSerial, String regionId, String weekKey, List<RaidLootGrant> grants,
      List<Integer> lockedOutMembers, List<Integer> inventoryFullMembers) {
    public RaidClearOutcome(
        int raidSerial, String regionId, String weekKey, List<RaidLootGrant> grants,
        List<Integer> lockedOutMembers) {
      this(raidSerial, regionId, weekKey, grants, lockedOutMembers, List.of());
    }
  }

  public static void configureEntryRequirement(
      P12WaveStateDao dao, String regionId, int minLevel, long minOverPower) {
    RaidDirectory.configureEntryRequirement(dao, regionId, minLevel, minOverPower);
  }

  public static RaidEntryRequirement entryRequirement(P12WaveStateDao dao, String regionId) {
    return RaidDirectory.entryRequirement(dao, regionId);
  }

  public record StageEntry(
      int phaseNumber, String stageId, int stageState, int progressPoint, long updatedAtMs) {}

  public record StageStateSnapshot(
      int raidSerial, int currentPhase, int maxPhases, int progressPoint,
      String state, long stageStateStartTimeMs, List<StageEntry> stages) {}

  public static void setEventListener(RaidEventListener listener) {
    eventListener = listener == null ? NOOP_LISTENER : listener;
  }

  public static RaidEventListener eventListener() {
    return eventListener;
  }

  static void emitEvent(
      RaidEventType type, int raidSerial, int actorId, int targetId, String detail) {
    eventListener.onEvent(new RaidEvent(
        type, raidSerial, actorId, targetId, detail == null ? "" : detail, System.currentTimeMillis()));
  }

  public static boolean supports(int opcode) {
    return SUPPORTED_OPCODES.contains(opcode);
  }

  public static String weekKey(Instant instant) {
    var date = instant.atZone(ZoneOffset.UTC).toLocalDate();
    int year = date.get(WeekFields.ISO.weekBasedYear());
    int week = date.get(WeekFields.ISO.weekOfWeekBasedYear());
    return String.format("%d-W%02d", year, week);
  }

  public static int createRaid(
      P12WaveStateDao dao, int leaderId, long leaderAccountId, String leaderName,
      String title, String regionId, int maxPhases) {
    return createRaid(dao, leaderId, leaderAccountId, leaderName, title, regionId, maxPhases, true);
  }

  public static int createRaid(
      P12WaveStateDao dao, int leaderId, long leaderAccountId, String leaderName,
      String title, String regionId, int maxPhases, boolean isRecruit) {
    return RaidFormation.createRaidWithPolicy(
        dao, leaderId, leaderAccountId, leaderName, title, regionId, maxPhases, isRecruit,
        EntryPolicy.LEGACY).raidSerial();
  }

  public static RaidActionResult createRaidWithPolicy(
      P12WaveStateDao dao, int leaderId, long leaderAccountId, String leaderName,
      String title, String regionId, int maxPhases, EntryPolicy policy) {
    return RaidFormation.createRaidWithPolicy(dao, leaderId, leaderAccountId, leaderName, title, regionId, maxPhases, policy);
  }

  public static RaidActionResult createRaidWithPolicy(
      P12WaveStateDao dao, int leaderId, long leaderAccountId, String leaderName,
      String title, String regionId, int maxPhases, boolean isRecruit, EntryPolicy policy) {
    return RaidFormation.createRaidWithPolicy(dao, leaderId, leaderAccountId, leaderName, title, regionId, maxPhases, isRecruit, policy);
  }

  public static boolean joinRaid(
      P12WaveStateDao dao, int raidSerial, int characterId, long accountId,
      String playerName, int classType, String weekKey) {
    return RaidFormation.joinRaidWithPolicy(
        dao, raidSerial, characterId, accountId, playerName, classType, weekKey, EntryPolicy.LEGACY)
        .success();
  }

  public static RaidActionResult joinRaidWithPolicy(
      P12WaveStateDao dao, int raidSerial, int characterId, long accountId,
      String playerName, int classType, String weekKey, EntryPolicy policy) {
    return RaidFormation.joinRaidWithPolicy(dao, raidSerial, characterId, accountId, playerName, classType, weekKey, policy);
  }

  public static boolean startRaid(
      P12WaveStateDao dao, int raidSerial, int actorId, String weekKey) {
    return RaidFormation.startRaidWithPolicy(dao, raidSerial, actorId, weekKey, StartRaidPolicy.LEGACY).success();
  }

  public static RaidActionResult startRaidWithPolicy(
      P12WaveStateDao dao, int raidSerial, int actorId, String weekKey, StartRaidPolicy policy) {
    return RaidFormation.startRaidWithPolicy(dao, raidSerial, actorId, weekKey, policy);
  }

  public static boolean retryFailedRaid(P12WaveStateDao dao, int raidSerial, int leaderId) {
    return RaidCombatProgress.retryFailedRaid(dao, raidSerial, leaderId);
  }

  public static boolean recordMemberDamage(
      P12WaveStateDao dao, int raidSerial, int characterId, long damage) {
    return RaidCombatProgress.recordMemberDamage(dao, raidSerial, characterId, damage);
  }

  // 边界外集成点说明：生产战斗主链路调用 advancePhase 与 settleCombatClear 属于战斗关卡模块接线，需由战斗主链路归属方在关卡结算处接入。
  public static int advancePhase(P12WaveStateDao dao, int raidSerial, int progressDelta) {
    return RaidCombatProgress.advancePhaseInternal(dao, raidSerial, 0, progressDelta, "");
  }

  public static int advancePhase(
      P12WaveStateDao dao, int raidSerial, int expectedPhase, int progressDelta, String stageId) {
    if (expectedPhase <= 0) {
      return -1;
    }
    return RaidCombatProgress.advancePhaseInternal(dao, raidSerial, expectedPhase, progressDelta, stageId);
  }

  public static boolean recordCombatDamage(
      P12WaveStateDao dao, int raidSerial, int characterId, long damage) {
    return RaidCombatProgress.recordCombatDamage(dao, raidSerial, characterId, damage);
  }

  public static StageStateSnapshot completeCurrentStage(
      P12WaveStateDao dao, int raidSerial, String stageId, int progressDelta) {
    return RaidCombatProgress.completeCurrentStage(dao, raidSerial, stageId, progressDelta);
  }

  public static RaidClearOutcome settleCombatClear(
      P12WaveStateDao dao, int raidSerial, String weekKey,
      long goldPool, long diaPool, String bossItemId) {
    return RaidCombatProgress.settleCombatClear(dao, raidSerial, weekKey, goldPool, diaPool, bossItemId);
  }

  public static StageStateSnapshot syncStageStates(P12WaveStateDao dao, int raidSerial) {
    return RaidCombatProgress.syncStageStates(dao, raidSerial);
  }

  public static RaidClearOutcome completeRaidClear(
      P12WaveStateDao dao, int raidSerial, String weekKey,
      long goldPool, long diaPool, String bossItemId) {
    return RaidLootSettlement.completeRaidClear(dao, raidSerial, weekKey, goldPool, diaPool, bossItemId);
  }

  public static RaidClearOutcome completeRaidClear(
      P12WaveStateDao dao, int raidSerial, String weekKey,
      long goldPool, long diaPool, String bossItemId, int bossItemQty) {
    return RaidLootSettlement.completeRaidClear(dao, raidSerial, weekKey, goldPool, diaPool, bossItemId, bossItemQty);
  }

  public static boolean hasRaidTable(Connection conn) throws SQLException {
    return RaidDirectory.hasRaidTable(conn);
  }

  public static List<RaidSummary> listRaidsReadOnly(P12WaveStateDao dao, int limit) {
    return RaidDirectory.listRaidsReadOnly(dao, limit);
  }

  public static boolean isLockedOut(
      P12WaveStateDao dao, int characterId, String regionId, String weekKey) {
    return RaidDirectory.isLockedOut(dao, characterId, regionId, weekKey);
  }

  public static boolean failRaid(P12WaveStateDao dao, int raidSerial) {
    return RaidCombatProgress.failRaid(dao, raidSerial);
  }

  public static boolean failRaid(P12WaveStateDao dao, int raidSerial, int actorId) {
    return RaidCombatProgress.failRaid(dao, raidSerial, actorId);
  }

  public static boolean markMemberDelayed(
      P12WaveStateDao dao, int raidSerial, int characterId, long logoutTimeMs) {
    return RaidCombatProgress.markMemberDelayed(dao, raidSerial, characterId, logoutTimeMs);
  }

  public static Map<String, Object> queryRaidListOverridesReadOnly(
      P12WaveStateDao dao, byte[] requestBody) {
    return RaidDirectory.queryRaidListOverridesReadOnly(dao, requestBody);
  }

  public static void handlePacket(
      P12WaveStateDao dao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides) {
    if (dao == null || packet == null || overrides == null) {
      return;
    }
    RaidSessionDelivery.registerActiveSession(characterId, session);
    int op = packet.opcode();
    if (op == OP_REFRESH_WORLD_BOSS) {
      WorldBossQueries.refreshWorldBoss(dao, characterId, session, overrides, Instant.now());
      return;
    }
    byte[] body = packet.body() == null ? new byte[0] : packet.body();
    String account = session != null && session.account() != null ? session.account() : "";
    long accountId = resolveAccountId(session, characterId);
    if (op == OP_REQ_RAID_LIST) {
      overrides.putAll(RaidDirectory.queryRaidListOverridesReadOnly(dao, body));
      return;
    }
    if (op == OP_REQ_JOIN_LIST || op == OP_REG_JOIN_LIST) {
      RaidApplications.handleRequesterListOpcode(dao, characterId, op, body, overrides);
      return;
    }
    if (op == OP_CREATE_RAID) {
      RaidLifecyclePackets.handleCreateRaidOpcode(dao, characterId, accountId, account, body, overrides);
      return;
    }
    if (op == OP_START_RAID || op == OP_RAID_FAIL || op == OP_UPDATE_STAGE_STATE) {
      RaidLifecyclePackets.handleLifecycleOpcode(dao, characterId, op, body, overrides);
      return;
    }
    if (op == OP_LEAVE_RAID || op == OP_CHANGE_READY || op == OP_JOIN_WAITING
        || op == OP_LEAVE_WAITING || op == OP_AUTO_JOIN_DELAY) {
      RaidMemberStatePackets.handleMemberStateOpcode(dao, characterId, account, op, body, overrides);
      return;
    }
    handleManagementOpcode(dao, characterId, accountId, account, op, body, overrides);
  }

  private static long resolveAccountId(Session session, int characterId) {
    if (session != null && session.accountId() > 0L) {
      return session.accountId();
    }
    return Math.max(0L, characterId);
  }

  private static void handleManagementOpcode(
      P12WaveStateDao dao, int characterId, long accountId, String account, int op, byte[] body,
      Map<String, Object> overrides) {
    switch (op) {
      case OP_EDIT_RAID -> RaidDirectory.handleEditRaidOpcode(dao, characterId, body, overrides);
      case OP_KICK_MEMBER -> RaidMemberVotes.handleKickMember(dao, characterId, body, overrides);
      case OP_CANCEL_KICK -> RaidMemberVotes.handleCancelKick(dao, characterId, overrides);
      case OP_ANSWER_KICK -> RaidMemberVotes.handleAnswerKick(dao, characterId, body, overrides);
      case OP_SET_RAID_PARTY -> RaidMemberVotes.handleSetRaidParty(dao, characterId, body, overrides);
      case OP_CHANGE_LEADER -> RaidMemberVotes.handleChangeLeader(dao, characterId, body, overrides);
      case OP_REMOVE_TIMEOUT -> RaidMemberRecovery.handleRemoveTimeoutMembers(dao, characterId, body, overrides);
      case OP_UPDATE_MEMBER_INFO -> RaidMemberStatePackets.handleUpdateMemberInfo(dao, characterId, body, overrides);
      case OP_REQ_SIMPLE_INFO -> RaidDirectory.handleSimpleInfoOpcode(dao, body, overrides);
      case OP_REG_REQUESTER -> RaidApplications.handleRegisterRequester(dao, characterId, accountId, account, body, overrides);
      case OP_UNREG_REQUESTER -> RaidApplications.handleUnregisterRequester(dao, characterId, body, overrides);
      case OP_REQ_JOIN_RAID -> RaidApplications.handleRequestJoinRaidOpcode(dao, characterId, accountId, account, body, overrides);
      case OP_INVITE_REQUESTER -> RaidInvitations.handleInviteRequesterOpcode(dao, characterId, accountId, account, body, overrides);
      case OP_ANSWER_REQUESTER -> RaidInvitations.handleAnswerRequesterInvite(dao, characterId, accountId, account, body, overrides);
      case OP_ANSWER_JOIN -> RaidApplications.handleAnswerJoinOpcode(dao, characterId, account, op, body, overrides);
      default -> overrides.put("Result", 1);
    }
  }

  public static final class RaidWire {
    public static final int DEFAULT_PAGE_SIZE = 20;
    public static final int RAID_LIST_ELEM_TYPE16 = OpcodeHash.hash16("Apple::Raid::RaidListInfo");
    public static final int MEMBER_ELEM_TYPE16 = 35970;
    public static final int REQUESTER_ELEM_TYPE16 = 62467;
    public static final int STAGE_STATE_ELEM_TYPE16 = OpcodeHash.hash16("Apple::Raid::RaidStageStateInfo");
    public static final int STAGE_INFO_VAL_TYPE16 = OpcodeHash.hash16("Apple::Raid::RaidStageInfo");
    public static final int LOGOUT_TIME_TAG16 = 9145;
    public static final int DATETIME_TYPE_TAG16 = 30425;
    private static final int MAX_WIDE_CODE_UNITS = 256;

    private RaidWire() {}

    public static String readWideStringSafe(PacketReader reader) {
      if (reader == null || reader.remaining() < 2) {
        return null;
      }
      int codeUnits = reader.u16();
      if (codeUnits < 1 || codeUnits > MAX_WIDE_CODE_UNITS || codeUnits * 2 > reader.remaining()) {
        return null;
      }
      byte[] raw = reader.bytes(codeUnits * 2);
      if (raw[raw.length - 1] != 0 || raw[raw.length - 2] != 0) {
        return null;
      }
      return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
    }
  }

  public static void onDisconnect(P12WaveStateDao dao, int characterId) {
    RaidSessionDelivery.onDisconnect(dao, characterId);
  }
}
