// 【模块职责】基于 SQLite 管理团队副本组建、招募审批、队伍治理、阶段推进、每周锁定与战利品分配。
// 【上游入口与下游输出】P12SocialService 与 P12RaidQueries 按 28 个 RaidSystem opcode 委派至此；对外暴露战斗回调与事件监听。
// 【线程模型与不变量】所有变更走 runAtomic；只读列表绝不创建表，也不返回硬编码假成员或假等级。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更锁定周期、路由状态机或阶段回调后运行 PhaseEPvpRaidRegression 与 RaidListReadOnlyRegression。
package org.jfzr.pvp;

import io.netty.channel.Channel;
import io.netty.channel.EventLoop;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.WeekFields;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.stream.Collectors;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.P12RaidQueries;
import org.jfzr.feature.SoloRaidDirector;
import org.jfzr.net.WriteBatchScope;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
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
  private static final String MEMBER_LOOT_SAVEPOINT = "raid_member_loot";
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
  public static final int S2C_SET_RAID_PARTY = 22158;
  public static final int S2C_START_RAID = 27799;
  public static final int S2C_REQUEST_JOIN_RAID = 39482;
  public static final int S2C_EDIT_RAID = 52857;
  public static final int S2C_CHANGE_LEADER = 61217;
  public static final int S2C_UPDATE_ALL_RAID_STAGE_STATE = 64411;
  public static final int S2C_LEAVE_RAID = 64893;

  private static final Logger log = LoggerFactory.getLogger(RaidInstanceService.class);
  private static final ConcurrentHashMap<Integer, Session> ACTIVE_SESSIONS = new ConcurrentHashMap<>();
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

  private static final int MAX_MEMBER_LEVEL = 200;
  private static final long MAX_VILLAGE_DPS = 1_000_000_000_000L;
  private static final int MAX_OVER_POWER = 100_000_000;

  static long toDotNetTicks(long epochMs) {
    return epochMs <= 0L ? 0L : (epochMs + DOTNET_EPOCH_OFFSET_MS) * 10_000L;
  }

  private record JoinResult(RaidActionResult action, boolean newlyJoined, RaidInstanceStore.RaidSnapshot snapshot) {}

  private record AdvanceResult(
      int nextPhase, int maxPhases, int progressPoint, long updatedAtMs,
      List<Integer> memberIds, List<RaidInstanceStore.StageStateRecord> stageStates) {}

  private record DisconnectEvent(
      int raidSerial, String leavingAccount, long newLeaderAccountId, boolean isDelay,
      long logoutTime, RaidInstanceStore.RaidSnapshot snapshot) {}

  private record RemovedMemberInfo(int characterId, String playerName, boolean wasLeader) {}

  private record TimeoutRemovalResult(
      int raidSerial, List<RemovedMemberInfo> removed, int newLeaderId,
      long newLeaderAccountId, String terminalState, RaidInstanceStore.RaidSnapshot snapshot) {}

  private record LeaveOpOutcome(
      boolean ok, boolean delayed, long newLeaderAccountId, long logoutTicks,
      RaidInstanceStore.RaidSnapshot snapshot) {}

  private record AutoJoinOutcome(int raidSerial, RaidInstanceStore.RaidSnapshot snapshot) {}

  static boolean hasActiveSession(int characterId) {
    return characterId > 0 && ACTIVE_SESSIONS.containsKey(characterId);
  }

  private static void registerActiveSession(int characterId, Session session) {
    if (session == null || characterId <= 0) {
      return;
    }
    Channel channel = session.channel();
    if (channel == null || !channel.isActive() || session.isRevoked()
        || session.characterId() != characterId) {
      ACTIVE_SESSIONS.remove(characterId, session);
      return;
    }
    ACTIVE_SESSIONS.put(characterId, session);
  }

  private static boolean isDeliverableSession(int targetCharId, Session session) {
    if (session == null) {
      return false;
    }
    Channel channel = session.channel();
    if (channel == null || !channel.isActive() || session.isRevoked()
        || session.characterId() != targetCharId) {
      ACTIVE_SESSIONS.remove(targetCharId, session);
      return false;
    }
    return true;
  }

  static void deliverToMemberAsync(int targetCharId, Packet packet) {
    if (targetCharId <= 0 || packet == null) {
      return;
    }
    Session session = ACTIVE_SESSIONS.get(targetCharId);
    if (!isDeliverableSession(targetCharId, session)) {
      return;
    }
    Channel channel = session.channel();
    EventLoop loop = channel.eventLoop();
    if (loop == null) {
      ACTIVE_SESSIONS.remove(targetCharId, session);
      return;
    }
    int opcode = packet.opcode();
    byte[] bodyCopy = packet.body() == null ? new byte[0] : packet.body().clone();
    Runnable sendTask = () -> sendOnEventLoop(targetCharId, session, opcode, bodyCopy);
    if (loop.inEventLoop()) {
      sendTask.run();
      return;
    }
    try {
      loop.execute(sendTask);
    } catch (RejectedExecutionException rejected) {
      ACTIVE_SESSIONS.remove(targetCharId, session);
      log.debug("[raid] eventLoop rejected broadcast char={} op=0x{}",
          targetCharId, Integer.toHexString(opcode));
    } catch (RuntimeException failure) {
      log.warn("[raid] broadcast schedule failed char={} op=0x{} err={}",
          targetCharId, Integer.toHexString(opcode), failure.getMessage());
    }
  }

  private static void sendOnEventLoop(
      int targetCharId, Session session, int opcode, byte[] bodyCopy) {
    if (!isDeliverableSession(targetCharId, session)) {
      return;
    }
    try {
      if (session.gate() != null && session.gate().intercept(opcode, bodyCopy)) {
        return;
      }
      byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, bodyCopy);
      if (session.cryptEnabled()) {
        session.enc().encodeInPlace(
            frame, FrameCodec.CRYPT_OFFSET, frame.length - FrameCodec.CRYPT_OFFSET);
      }
      session.countTx(frame.length);
      session.countTxFrame();
      WriteBatchScope.write(session.channel(), frame);
    } catch (RuntimeException failure) {
      log.warn("[raid] broadcast write failed char={} op=0x{} err={}",
          targetCharId, Integer.toHexString(opcode), failure.getMessage());
    }
  }

  private static void broadcastToMembers(
      List<Integer> memberIds, int excludeCharId, Packet... packets) {
    if (memberIds == null || memberIds.isEmpty() || packets == null || packets.length == 0) {
      return;
    }
    for (int memberId : memberIds) {
      if (memberId <= 0 || memberId == excludeCharId) {
        continue;
      }
      for (Packet pkt : packets) {
        if (pkt != null) {
          deliverToMemberAsync(memberId, pkt);
        }
      }
    }
  }

  private static long resolveClearLimitTicks(RaidInstanceStore.RaidSnapshot snap) {
    SoloRaidDirector.RegionSpec spec = SoloRaidDirector.resolveRegionSpec(snap.regionId());
    SoloRaidDirector.RegionMetadata xmlMeta = SoloRaidDirector.resolveRegionMetadata(spec.regionId());
    int clearLimitSeconds = !xmlMeta.stageIds().isEmpty() ? xmlMeta.clearLimitSeconds() : spec.clearLimitSeconds();
    return snap.createdAt() > 0L
        ? toDotNetTicks(snap.createdAt() + clearLimitSeconds * 1000L) : 0L;
  }

  private static Packet encodeSetRaidInfo(RaidInstanceStore.RaidSnapshot snap) {
    SoloRaidDirector.RegionSpec spec = SoloRaidDirector.resolveRegionSpec(snap.regionId());
    long clearLimitTicks = resolveClearLimitTicks(snap);
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("Serial", snap.raidSerial());
    fields.put("LeaderOidAccount", snap.leaderAccountId());
    fields.put("Members", RaidWire.encodeMembers(snap.members()));
    fields.put("Title", snap.title() == null ? "" : snap.title());
    fields.put("RaidState", RaidWire.raidStateCode(snap.state()));
    fields.put("RegionId", snap.regionId() == null ? "" : snap.regionId());
    fields.put("WaitingVillageId", spec.waitingVillageId() == null ? "" : spec.waitingVillageId());
    fields.put("IsRecruit", snap.isRecruit());
    fields.put("StepNumber", snap.currentPhase());
    fields.put("ClearLimitTime", clearLimitTicks);
    fields.put("StageInfos", RaidWire.encodeStageInfosMap(
        snap.currentPhase(), snap.maxPhases(), snap.progressPoint(), snap.state(), snap.stageStates()));
    fields.put("ProgressPoint", snap.progressPoint());
    return P12BinaryWireCodec.encodeS2c(S2C_SET_RAID_INFO, fields);
  }

  private static Packet encodeChangeRaidReadyState(int actorCharId, boolean ready) {
    return P12BinaryWireCodec.encodeS2c(S2C_CHANGE_RAID_READY_STATE, Map.of(
        "Result", 0, "MemberState", ready ? 2 : 1, "OidPlayer", (long) actorCharId));
  }

  private static Packet encodeStartRaid(RaidInstanceStore.RaidSnapshot snap) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("Result", 0);
    fields.put("FailPlayerIds", ContainerPayload.arrayOf(List.of(), 0));
    fields.put("ClearLimitTime", resolveClearLimitTicks(snap));
    fields.put("RaidStageInfos", RaidWire.encodeStageInfosMap(
        snap.currentPhase(), snap.maxPhases(), snap.progressPoint(), snap.state(), snap.stageStates()));
    return P12BinaryWireCodec.encodeS2c(S2C_START_RAID, fields);
  }

  private static Packet encodeLeaveRaid(
      int raidSerial, int leavingCharId, String account, long newLeaderAccountId,
      boolean isDelay, long logoutTicks) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("Result", 0);
    fields.put("RaidSerial", raidSerial);
    fields.put("OidPlayer", (long) leavingCharId);
    fields.put("AccountId", account == null ? "" : account);
    fields.put("ChangeLeaderOidAccount", newLeaderAccountId);
    fields.put("IsDelay", isDelay);
    fields.put("LogoutTime", logoutTicks);
    return P12BinaryWireCodec.encodeS2c(S2C_LEAVE_RAID, fields);
  }

  private static Packet encodeEditRaid(String title, boolean isRecruit) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("Result", 0);
    fields.put("Title", title == null ? "" : title);
    fields.put("IsRecruit", isRecruit);
    fields.put("BlockExpiration", 0L);
    return P12BinaryWireCodec.encodeS2c(S2C_EDIT_RAID, fields);
  }

  private static Packet encodeChangeLeader(int raidSerial, long newLeaderAccountId) {
    return P12BinaryWireCodec.encodeS2c(S2C_CHANGE_LEADER, Map.of(
        "Result", 0, "RaidSerial", raidSerial, "ChangeLeaderOidAccount", newLeaderAccountId));
  }

  private static Packet encodeSetRaidParty(int partyIndex, int targetId) {
    return P12BinaryWireCodec.encodeS2c(S2C_SET_RAID_PARTY, Map.of(
        "Result", 0, "NewPartyType", (long) partyIndex, "OidPlayer", (long) targetId));
  }

  private static Packet encodeRequestJoinRaid(
      int raidSerial, String playerName, int requesterCharId, long requesterAccountId,
      int classType, int level, String regionId, int currentStep) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("RaidSerial", raidSerial);
    fields.put("Result", 0);
    fields.put("ConditionResult", 0);
    fields.put("PlayerId", playerName == null ? "" : playerName);
    fields.put("OidPlayer", (long) requesterCharId);
    fields.put("OidAccount", requesterAccountId);
    fields.put("ClassType", classType);
    fields.put("Level", Math.max(1, level));
    fields.put("VillageDps", 0L);
    fields.put("IsOvercome", false);
    fields.put("OverPower", 0);
    fields.put("RegionId", regionId == null ? "" : regionId);
    fields.put("CurrentStep", currentStep);
    return P12BinaryWireCodec.encodeS2c(S2C_REQUEST_JOIN_RAID, fields);
  }

  private static Packet encodeRaidFail() {
    return P12BinaryWireCodec.encodeS2c(S2C_RAID_FAIL, Map.of("IsSuccess", true));
  }

  private static Packet encodeUpdateAllRaidStageState(long startTimeTicks, ContainerPayload stageList) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("ChangeStateStageList", stageList != null ? stageList : RaidWire.encodeStageStates(0, 0, 0, 0));
    fields.put("StageStateStartTime", startTimeTicks);
    return P12BinaryWireCodec.encodeS2c(S2C_UPDATE_ALL_RAID_STAGE_STATE, fields);
  }

  private static Packet encodeKickMember(int targetId) {
    return P12BinaryWireCodec.encodeS2c(S2C_KICK_MEMBER, Map.of(
        "Result", 0, "OidPlayer", (long) targetId));
  }

  private static Packet encodeAnswerKick(int voteResult, int targetId) {
    return P12BinaryWireCodec.encodeS2c(S2C_ANSWER_KICK_MEMBER, Map.of(
        "Result", 0, "VoteResult", voteResult, "OidPlayer", (long) targetId));
  }

  private static Packet encodeCancelKick(int targetId) {
    return P12BinaryWireCodec.encodeS2c(S2C_CANCEL_KICK_MEMBER, Map.of(
        "Result", 0, "OidPlayer", (long) targetId));
  }

  private static List<Integer> withTargetRecipient(List<Integer> memberIds, int targetId) {
    List<Integer> recipients = new ArrayList<>(memberIds == null ? List.of() : memberIds);
    if (targetId > 0 && !recipients.contains(targetId)) {
      recipients.add(targetId);
    }
    return recipients;
  }

  private static Packet encodeUpdateAllRaidStageState(long now) {
    return P12BinaryWireCodec.encodeS2c(S2C_UPDATE_ALL_RAID_STAGE_STATE, Map.of("StageStateStartTime", now));
  }

  private static Packet encodeInviteJoinRaidRequester(
      RaidInstanceStore.RaidSnapshot snap, int inviterCharId, long inviterAccountId,
      String inviterName, int classType, int level) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("RaidSerial", snap.raidSerial());
    fields.put("Result", 0);
    fields.put("ConditionResult", 0);
    fields.put("PlayerId", inviterName == null ? "" : inviterName);
    fields.put("OidPlayer", (long) inviterCharId);
    fields.put("OidAccount", inviterAccountId);
    fields.put("ClassType", classType);
    fields.put("Level", Math.max(1, level));
    fields.put("VillageDps", 0L);
    fields.put("IsOvercome", false);
    fields.put("OverPower", 0);
    fields.put("RegionId", snap.regionId() == null ? "" : snap.regionId());
    fields.put("CurrentStep", snap.currentPhase());
    return P12BinaryWireCodec.encodeS2c(S2C_INVITE_JOIN_RAID_REQUESTER, fields);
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
    if (dao == null || regionId == null || regionId.isBlank()) {
      return;
    }
    String safeRegion = regionId.trim();
    dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      RaidInstanceStore.upsertEntryRequirement(conn, safeRegion, minLevel, minOverPower);
      return null;
    });
  }

  public static RaidEntryRequirement entryRequirement(P12WaveStateDao dao, String regionId) {
    if (dao == null || regionId == null || regionId.isBlank()) {
      return new RaidEntryRequirement(
          RaidInstanceStore.DEFAULT_MIN_LEVEL, RaidInstanceStore.DEFAULT_MIN_OVERPOWER);
    }
    try (Connection conn = dao.database().open()) {
      return RaidInstanceStore.loadEntryRequirement(conn, regionId.trim());
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load raid entry requirement", failure);
    }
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

  private static void emitEvent(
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
    return createRaidWithPolicy(
        dao, leaderId, leaderAccountId, leaderName, title, regionId, maxPhases, isRecruit,
        EntryPolicy.LEGACY).raidSerial();
  }

  public static RaidActionResult createRaidWithPolicy(
      P12WaveStateDao dao, int leaderId, long leaderAccountId, String leaderName,
      String title, String regionId, int maxPhases, EntryPolicy policy) {
    return createRaidWithPolicy(
        dao, leaderId, leaderAccountId, leaderName, title, regionId, maxPhases, true, policy);
  }

  public static RaidActionResult createRaidWithPolicy(
      P12WaveStateDao dao, int leaderId, long leaderAccountId, String leaderName,
      String title, String regionId, int maxPhases, boolean isRecruit, EntryPolicy policy) {
    String normalizedRegion = SoloRaidDirector.normalizeRegionId(regionId);
    if (dao == null || leaderId <= 0 || normalizedRegion == null) {
      return RaidActionResult.fail(0, COND_INVALID_STATE, "Invalid raid creation parameters");
    }
    String safeTitle = title == null || title.isBlank() ? normalizedRegion + "-Raid" : title.trim();
    int phases = Math.max(1, maxPhases);
    return dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      RaidActionResult reqCheck =
          RaidInstanceStore.validateEntryRequirements(conn, leaderId, normalizedRegion, policy);
      if (!reqCheck.success()) {
        return reqCheck;
      }
      if (RaidInstanceStore.findActiveRaid(conn, leaderId) > 0) {
        return RaidActionResult.fail(0, COND_INVALID_STATE, "Character already in an active raid");
      }
      if (RaidInstanceStore.isLockedOut(conn, leaderId, normalizedRegion, weekKey(Instant.now()))) {
        return RaidActionResult.fail(
            0, COND_MEMBER_LOCKED_OUT, "Leader already locked out this week");
      }
      long now = System.currentTimeMillis();
      String sql = "INSERT INTO raid_instance(title,region_id,leader_id,leader_account_id,"
          + "state,current_phase,max_phases,is_recruit,progress_point,created_at,updated_at) "
          + "VALUES(?,?,?,?,'RECRUITING',0,?,?,0,?,?)";
      int serial = 0;
      try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
        ps.setString(1, safeTitle);
        ps.setString(2, normalizedRegion);
        ps.setInt(3, leaderId);
        ps.setLong(4, leaderAccountId);
        ps.setInt(5, phases);
        ps.setInt(6, isRecruit ? 1 : 0);
        ps.setLong(7, now);
        ps.setLong(8, now);
        ps.executeUpdate();
        try (ResultSet keys = ps.getGeneratedKeys()) {
          serial = keys.next() ? keys.getInt(1) : 0;
        }
      }
      int lvl = RaidInstanceStore.loadMemberLevel(conn, leaderId);
      RaidInstanceStore.insertMember(
          conn, serial, leaderId, leaderAccountId, leaderName, 1, lvl, now, true);
      return RaidActionResult.ok(serial);
    });
  }

  public static boolean joinRaid(
      P12WaveStateDao dao, int raidSerial, int characterId, long accountId,
      String playerName, int classType, String weekKey) {
    return joinRaidWithPolicy(
        dao, raidSerial, characterId, accountId, playerName, classType, weekKey, EntryPolicy.LEGACY)
        .success();
  }

  public static RaidActionResult joinRaidWithPolicy(
      P12WaveStateDao dao, int raidSerial, int characterId, long accountId,
      String playerName, int classType, String weekKey, EntryPolicy policy) {
    String normalizedWeek = SoloRaidDirector.normalizeWeekKey(weekKey);
    if (dao == null || raidSerial <= 0 || characterId <= 0 || normalizedWeek == null) {
      return RaidActionResult.fail(
          Math.max(0, raidSerial), COND_INVALID_STATE, "Invalid raid join parameters");
    }
    JoinResult result = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      String region = SoloRaidDirector.normalizeRegionId(
          RaidInstanceStore.loadRecruitingRegion(conn, raidSerial));
      if (region == null) {
        return new JoinResult(
            RaidActionResult.fail(raidSerial, COND_INVALID_STATE, "Raid is not recruiting"), false, null);
      }
      if (RaidInstanceStore.isLockedOut(conn, characterId, region, normalizedWeek)) {
        return new JoinResult(
            RaidActionResult.fail(raidSerial, COND_MEMBER_LOCKED_OUT, "Character already locked out this week"),
            false, null);
      }
      if (RaidInstanceStore.isMember(conn, raidSerial, characterId)) {
        return new JoinResult(RaidActionResult.ok(raidSerial), false, null);
      }
      RaidActionResult reqCheck =
          RaidInstanceStore.validateEntryRequirements(conn, characterId, region, policy);
      if (!reqCheck.success()) {
        return new JoinResult(
            RaidActionResult.fail(raidSerial, reqCheck.conditionResult(), reqCheck.message()), false, null);
      }
      if (RaidInstanceStore.findActiveRaid(conn, characterId) > 0) {
        return new JoinResult(
            RaidActionResult.fail(raidSerial, COND_INVALID_STATE, "Character already in another active raid"),
            false, null);
      }
      int cap = resolveMaxMembers(region);
      if (RaidInstanceStore.countMembers(conn, raidSerial) >= cap) {
        return new JoinResult(
            RaidActionResult.fail(raidSerial, COND_INVALID_STATE, "Raid member cap reached"), false, null);
      }
      int lvl = RaidInstanceStore.loadMemberLevel(conn, characterId);
      long now = System.currentTimeMillis();
      RaidInstanceStore.insertMember(
          conn, raidSerial, characterId, accountId, playerName, classType, lvl, now);
      return new JoinResult(
          RaidActionResult.ok(raidSerial), true, RaidInstanceStore.loadRaidSnapshot(conn, raidSerial));
    });
    if (result.newlyJoined() && result.snapshot() != null) {
      broadcastToMembers(
          result.snapshot().memberIds(), characterId, encodeSetRaidInfo(result.snapshot()));
      emitEvent(RaidEventType.JOINED, raidSerial, characterId, characterId, playerName);
    }
    return result.action();
  }

  public static boolean startRaid(
      P12WaveStateDao dao, int raidSerial, int actorId, String weekKey) {
    return startRaidWithPolicy(dao, raidSerial, actorId, weekKey, StartRaidPolicy.LEGACY).success();
  }

  public static RaidActionResult startRaidWithPolicy(
      P12WaveStateDao dao, int raidSerial, int actorId, String weekKey, StartRaidPolicy policy) {
    String normalizedWeek = SoloRaidDirector.normalizeWeekKey(weekKey);
    if (dao == null || raidSerial <= 0 || actorId <= 0 || normalizedWeek == null) {
      return RaidActionResult.fail(
          Math.max(0, raidSerial), COND_INVALID_STATE, "Invalid start raid parameters");
    }
    RaidInstanceStore.RaidSnapshot[] snapOut = new RaidInstanceStore.RaidSnapshot[1];
    RaidActionResult action = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      RaidActionResult res = RaidInstanceStore.startRaidWithPolicy(
          conn, raidSerial, actorId, normalizedWeek, System.currentTimeMillis(), policy);
      if (res.success()) {
        snapOut[0] = RaidInstanceStore.loadRaidSnapshot(conn, raidSerial);
      }
      return res;
    });
    if (action.success() && snapOut[0] != null) {
      broadcastToMembers(
          snapOut[0].memberIds(), 0, encodeStartRaid(snapOut[0]), encodeSetRaidInfo(snapOut[0]));
      emitEvent(RaidEventType.STARTED, raidSerial, actorId, 0, normalizedWeek);
    }
    return action;
  }

  public static boolean retryFailedRaid(P12WaveStateDao dao, int raidSerial, int leaderId) {
    if (dao == null || raidSerial <= 0 || leaderId <= 0) {
      return false;
    }
    return dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      return RaidInstanceStore.retryFailedRaid(
          conn, raidSerial, leaderId, System.currentTimeMillis());
    });
  }

  public static boolean recordMemberDamage(
      P12WaveStateDao dao, int raidSerial, int characterId, long damage) {
    if (dao == null || raidSerial <= 0 || characterId <= 0 || damage <= 0L) {
      return false;
    }
    return dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      return RaidInstanceStore.addMemberDamage(conn, raidSerial, characterId, damage);
    });
  }

  // 边界外集成点说明：生产战斗主链路调用 advancePhase 与 settleCombatClear 属于战斗关卡模块接线，需由战斗主链路归属方在关卡结算处接入。
  public static int advancePhase(P12WaveStateDao dao, int raidSerial, int progressDelta) {
    return advancePhaseInternal(dao, raidSerial, 0, progressDelta, "");
  }

  public static int advancePhase(
      P12WaveStateDao dao, int raidSerial, int expectedPhase, int progressDelta, String stageId) {
    if (expectedPhase <= 0) {
      return -1;
    }
    return advancePhaseInternal(dao, raidSerial, expectedPhase, progressDelta, stageId);
  }

  private static int advancePhaseInternal(
      P12WaveStateDao dao, int raidSerial, int expectedPhase, int progressDelta, String stageId) {
    if (dao == null || raidSerial <= 0) {
      return -1;
    }
    AdvanceResult result = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      int current = 0;
      int max = 0;
      String state = "";
      int progress = 0;
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT current_phase, max_phases, state, progress_point FROM raid_instance WHERE raid_serial=?")) {
        ps.setInt(1, raidSerial);
        try (ResultSet rs = ps.executeQuery()) {
          if (!rs.next()) {
            return new AdvanceResult(-1, 0, 0, 0L, List.of(), List.of());
          }
          current = rs.getInt(1);
          max = rs.getInt(2);
          state = rs.getString(3);
          progress = rs.getInt(4);
        }
      }
      if (!"IN_PROGRESS".equals(state) || current >= max) {
        return new AdvanceResult(-1, 0, 0, 0L, List.of(), List.of());
      }
      if (expectedPhase > 0 && current != expectedPhase) {
        return new AdvanceResult(-1, 0, 0, 0L, List.of(), List.of());
      }
      int delta = Math.max(0, progressDelta);
      int next = current + 1;
      int nextProgress = progress + delta;
      long now = System.currentTimeMillis();
      try (PreparedStatement up = conn.prepareStatement(
          "UPDATE raid_instance SET current_phase=?, progress_point=progress_point+?, "
              + "updated_at=? WHERE raid_serial=? AND state='IN_PROGRESS' "
              + "AND current_phase=? AND current_phase < max_phases")) {
        up.setInt(1, next);
        up.setInt(2, delta);
        up.setLong(3, now);
        up.setInt(4, raidSerial);
        up.setInt(5, current);
        if (up.executeUpdate() != 1) {
          return new AdvanceResult(-1, 0, 0, 0L, List.of(), List.of());
        }
      }
      int completedPhase = Math.max(1, current);
      RaidInstanceStore.upsertStageState(conn, raidSerial, completedPhase, stageId, 2, nextProgress, now);
      if (next > completedPhase) {
        RaidInstanceStore.upsertStageState(conn, raidSerial, next, "", 1, nextProgress, now);
      }
      return new AdvanceResult(
          next, max, nextProgress, now,
          RaidInstanceStore.loadMemberIds(conn, raidSerial),
          List.copyOf(RaidInstanceStore.loadStageStates(conn, raidSerial)));
    });
    if (result.nextPhase() >= 0 && !result.memberIds().isEmpty()) {
      ContainerPayload stageList = RaidWire.encodeStageStates(
          raidSerial, result.nextPhase(), result.maxPhases(), result.progressPoint(),
          "IN_PROGRESS", result.stageStates());
      broadcastToMembers(
          result.memberIds(), 0,
          encodeUpdateAllRaidStageState(toDotNetTicks(result.updatedAtMs()), stageList));
    }
    if (result.nextPhase() > 0) {
      emitEvent(RaidEventType.STAGE_ADVANCED, raidSerial, 0, result.nextPhase(), stageId);
    }
    return result.nextPhase();
  }

  public static boolean recordCombatDamage(
      P12WaveStateDao dao, int raidSerial, int characterId, long damage) {
    return recordMemberDamage(dao, raidSerial, characterId, damage);
  }

  public static StageStateSnapshot completeCurrentStage(
      P12WaveStateDao dao, int raidSerial, String stageId, int progressDelta) {
    int next = advancePhaseInternal(dao, raidSerial, 0, Math.max(1, progressDelta), stageId);
    if (next < 0) {
      return null;
    }
    return syncStageStates(dao, raidSerial);
  }

  // 边界外集成点说明：生产战斗主链路调用 settleCombatClear 属于战斗关卡模块接线，需由战斗主链路归属方在最终关卡结算处接入。
  public static RaidClearOutcome settleCombatClear(
      P12WaveStateDao dao, int raidSerial, String weekKey,
      long goldPool, long diaPool, String bossItemId) {
    RaidClearOutcome outcome = completeRaidClear(dao, raidSerial, weekKey, goldPool, diaPool, bossItemId);
    emitEvent(RaidEventType.CLEARED, raidSerial, 0, 0, outcome.regionId());
    return outcome;
  }

  public static StageStateSnapshot syncStageStates(P12WaveStateDao dao, int raidSerial) {
    if (dao == null || raidSerial <= 0) {
      return null;
    }
    try (Connection conn = dao.database().open()) {
      if (!hasRaidTable(conn)) {
        return null;
      }
      return readStageStateSnapshot(conn, raidSerial);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to sync raid stage states", failure);
    }
  }

  private static StageStateSnapshot readStageStateSnapshot(Connection conn, int raidSerial)
      throws SQLException {
    RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, raidSerial);
    if (detail == null) {
      return null;
    }
    List<RaidInstanceStore.StageStateRecord> rows = RaidInstanceStore.loadStageStates(conn, raidSerial);
    List<StageEntry> entries = new ArrayList<>(rows.size());
    long latestTs = detail.updatedAt();
    for (var row : rows) {
      entries.add(new StageEntry(
          row.phaseNumber(), row.stageId(), row.stageState(), row.progressPoint(), row.updatedAt()));
      if (row.updatedAt() > latestTs) {
        latestTs = row.updatedAt();
      }
    }
    return new StageStateSnapshot(
        detail.raidSerial(), detail.currentPhase(), detail.maxPhases(),
        detail.progressPoint(), detail.state(), latestTs, List.copyOf(entries));
  }

  public static RaidClearOutcome completeRaidClear(
      P12WaveStateDao dao, int raidSerial, String weekKey,
      long goldPool, long diaPool, String bossItemId) {
    int qty = bossItemId == null || bossItemId.isBlank() ? 0 : 1;
    return completeRaidClear(dao, raidSerial, weekKey, goldPool, diaPool, bossItemId, qty);
  }

  public static RaidClearOutcome completeRaidClear(
      P12WaveStateDao dao, int raidSerial, String weekKey,
      long goldPool, long diaPool, String bossItemId, int bossItemQty) {
    String normalizedWeek = SoloRaidDirector.normalizeWeekKey(weekKey);
    String itemId = bossItemId == null || bossItemId.isBlank() ? "" : bossItemId;
    boolean invalidQty = itemId.isEmpty() ? bossItemQty < 0 : bossItemQty <= 0;
    if (dao == null || raidSerial <= 0 || normalizedWeek == null
        || goldPool < 0L || diaPool < 0L || invalidQty) {
      throw new BusinessRejectionException("Invalid raid clear parameters");
    }
    return dao.runAtomic(true,
        conn -> completeClearAtomic(conn, raidSerial, normalizedWeek, goldPool, diaPool, itemId, bossItemQty));
  }

  private static RaidClearOutcome completeClearAtomic(
      Connection conn, int raidSerial, String weekKey,
      long goldPool, long diaPool, String bossItemId, int bossItemQty) throws SQLException {
    RaidInstanceStore.ensureSchema(conn);
    String region = "";
    String state = "";
    int currentPhase = 0;
    int maxPhases = 0;
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT region_id, state, current_phase, max_phases FROM raid_instance WHERE raid_serial=?")) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Raid not found: " + raidSerial);
        }
        region = rs.getString(1);
        state = rs.getString(2);
        currentPhase = rs.getInt(3);
        maxPhases = rs.getInt(4);
      }
    }
    String normalizedRegion = SoloRaidDirector.normalizeRegionId(region);
    if (normalizedRegion == null) {
      throw new BusinessRejectionException("Invalid raid clear parameters");
    }
    if (!"IN_PROGRESS".equals(state)) {
      throw new BusinessRejectionException("Raid cannot settle while " + state + ": " + raidSerial);
    }
    if (currentPhase < maxPhases) {
      throw new BusinessRejectionException(
          "Raid phases incomplete (" + currentPhase + "/" + maxPhases + "): " + raidSerial);
    }
    return distributeLootAndLock(
        conn, raidSerial, normalizedRegion, weekKey, goldPool, diaPool, bossItemId, bossItemQty);
  }

  // Note: preserves existing wallet ledger; authoritative RewardInventory migration belongs to a separate cross-boundary wave.
  private static RaidClearOutcome distributeLootAndLock(
      Connection conn, int raidSerial, String region, String weekKey,
      long goldPool, long diaPool, String bossItemId, int bossItemQty) throws SQLException {
    long now = System.currentTimeMillis();
    List<Integer> contributors = RaidInstanceStore.loadContributingMemberIds(conn, raidSerial);
    List<Integer> eligible = new ArrayList<>();
    List<Integer> locked = new ArrayList<>();
    for (int id : contributors) {
      if (RaidInstanceStore.isLockedOut(conn, id, region, weekKey)) {
        locked.add(id);
      } else {
        eligible.add(id);
      }
    }
    if (eligible.isEmpty()) {
      throw new BusinessRejectionException("No eligible contributing members for raid: " + raidSerial);
    }
    List<RaidLootGrant> grants = new ArrayList<>();
    List<Integer> inventoryFullMembers = new ArrayList<>();
    int count = eligible.size();
    for (int i = 0; i < count; i++) {
      int id = eligible.get(i);
      long gold = (goldPool / count) + (i < (goldPool % count) ? 1L : 0L);
      long dia = (diaPool / count) + (i < (diaPool % count) ? 1L : 0L);
      if (grantMemberLootWithSavepoint(
          conn, raidSerial, region, weekKey, id, gold, dia, bossItemId, bossItemQty, now)) {
        grants.add(new RaidLootGrant(id, gold, dia, bossItemId));
      } else {
        inventoryFullMembers.add(id);
      }
    }
    if (!inventoryFullMembers.isEmpty()) {
      log.warn("[raid] clear rolled back due to full inventory: raidSerial={} region={} fullMembers={}",
          raidSerial, region, inventoryFullMembers);
      throw new BusinessRejectionException("raid_inventory_full");
    }
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE raid_instance SET state='CLEARED', current_phase=max_phases, updated_at=? "
            + "WHERE raid_serial=?")) {
      up.setLong(1, now);
      up.setInt(2, raidSerial);
      up.executeUpdate();
    }
    return new RaidClearOutcome(raidSerial, region, weekKey, grants, locked, inventoryFullMembers);
  }

  private static boolean grantMemberLootWithSavepoint(
      Connection conn, int raidSerial, String region, String weekKey,
      int characterId, long gold, long dia, String bossItemId, int bossItemQty, long now)
      throws SQLException {
    execSavepointSql(conn, "SAVEPOINT " + MEMBER_LOOT_SAVEPOINT);
    try {
      RaidInstanceStore.upsertLockout(conn, characterId, region, weekKey, raidSerial, now);
      RaidInstanceStore.insertLoot(conn, raidSerial, region, weekKey, characterId, gold, dia, bossItemId, now);
      PvpMatchStore.creditWalletIfPresent(conn, characterId, gold, dia);
      if (!bossItemId.isEmpty()) {
        RewardInventory.give(conn, characterId, bossItemId, bossItemQty);
      }
      execSavepointSql(conn, "RELEASE SAVEPOINT " + MEMBER_LOOT_SAVEPOINT);
      return true;
    } catch (RewardInventory.Full full) {
      rollbackAndReleaseSavepoint(conn);
      return false;
    } catch (SQLException | RuntimeException failure) {
      cleanupSavepointOnError(conn, failure);
      throw failure;
    } catch (Exception failure) {
      cleanupSavepointOnError(conn, failure);
      throw new SQLException("Raid reward inventory grant failed", failure);
    }
  }

  private static void execSavepointSql(Connection conn, String sql) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(sql);
    }
  }

  private static void rollbackAndReleaseSavepoint(Connection conn) throws SQLException {
    execSavepointSql(conn, "ROLLBACK TO SAVEPOINT " + MEMBER_LOOT_SAVEPOINT);
    execSavepointSql(conn, "RELEASE SAVEPOINT " + MEMBER_LOOT_SAVEPOINT);
  }

  private static void cleanupSavepointOnError(Connection conn, Throwable failure) {
    try {
      rollbackAndReleaseSavepoint(conn);
    } catch (SQLException cleanupFailure) {
      failure.addSuppressed(cleanupFailure);
    }
  }

  public static boolean hasRaidTable(Connection conn) throws SQLException {
    return PvpMatchService.hasTable(conn, "raid_instance");
  }

  public static List<RaidSummary> listRaidsReadOnly(P12WaveStateDao dao, int limit) {
    if (dao == null || limit <= 0) {
      return List.of();
    }
    try (Connection conn = dao.database().open()) {
      if (!hasRaidTable(conn)) {
        return List.of();
      }
      return readSummaries(conn, limit);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to list raids", failure);
    }
  }

  private static List<RaidSummary> readSummaries(Connection conn, int limit) throws SQLException {
    String sql = "SELECT r.raid_serial, r.title, r.region_id, r.leader_id, r.state, "
        + "r.current_phase, r.max_phases, (SELECT COUNT(*) FROM raid_member m WHERE m.raid_serial=r.raid_serial) "
        + "FROM raid_instance r WHERE r.state NOT IN ('DISBANDED') ORDER BY r.raid_serial DESC LIMIT ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, Math.min(100, limit));
      return OrderedResults.read(ps, (row, ordinal) -> new RaidSummary(
          row.getInt(1), row.getString(2), row.getString(3), row.getInt(4),
          row.getString(5), row.getInt(6), row.getInt(7), row.getInt(8)));
    }
  }

  public static boolean isLockedOut(
      P12WaveStateDao dao, int characterId, String regionId, String weekKey) {
    String normalizedRegion = SoloRaidDirector.normalizeRegionId(regionId);
    String normalizedWeek = SoloRaidDirector.normalizeWeekKey(weekKey);
    if (dao == null || characterId <= 0 || normalizedRegion == null || normalizedWeek == null) {
      return false;
    }
    try (Connection conn = dao.database().open()) {
      return RaidInstanceStore.isLockedOut(conn, characterId, normalizedRegion, normalizedWeek);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query raid lockout", failure);
    }
  }

  public static boolean failRaid(P12WaveStateDao dao, int raidSerial) {
    if (dao == null || raidSerial <= 0) {
      return false;
    }
    List<Integer> members = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      if (!RaidInstanceStore.failRaid(conn, raidSerial, System.currentTimeMillis())) {
        return null;
      }
      return RaidInstanceStore.loadMemberIds(conn, raidSerial);
    });
    if (members == null) {
      return false;
    }
    broadcastToMembers(members, 0, encodeRaidFail());
    emitEvent(RaidEventType.FAILED, raidSerial, 0, 0, "");
    return true;
  }

  public static boolean failRaid(P12WaveStateDao dao, int raidSerial, int actorId) {
    if (dao == null || raidSerial <= 0 || actorId <= 0) {
      return false;
    }
    List<Integer> members = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      if (!RaidInstanceStore.failRaidByLeader(conn, raidSerial, actorId, System.currentTimeMillis())) {
        return null;
      }
      return RaidInstanceStore.loadMemberIds(conn, raidSerial);
    });
    if (members == null) {
      return false;
    }
    broadcastToMembers(members, actorId, encodeRaidFail());
    emitEvent(RaidEventType.FAILED, raidSerial, actorId, 0, "");
    return true;
  }

  public static boolean markMemberDelayed(
      P12WaveStateDao dao, int raidSerial, int characterId, long logoutTimeMs) {
    if (dao == null || raidSerial <= 0 || characterId <= 0) {
      return false;
    }
    long ts = logoutTimeMs > 0L ? logoutTimeMs : System.currentTimeMillis();
    return dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      return RaidInstanceStore.markMemberDelayed(conn, raidSerial, characterId, ts);
    });
  }

  public static Map<String, Object> queryRaidListOverridesReadOnly(
      P12WaveStateDao dao, byte[] requestBody) {
    if (dao == null) {
      return Map.of("IsSuccess", false);
    }
    RaidWire.ListQueryReq req = RaidWire.decodeRaidListQuery(requestBody);
    if (!req.valid()) {
      return Map.of("IsSuccess", false);
    }
    try (Connection conn = dao.database().open()) {
      if (!hasRaidTable(conn)) {
        return Map.of("IsSuccess", false);
      }
      int total = RaidInstanceStore.countRaidsReadOnly(conn, req.regionId());
      int totalPages = total == 0 ? 0 : (total + RaidWire.DEFAULT_PAGE_SIZE - 1) / RaidWire.DEFAULT_PAGE_SIZE;
      int page = Math.max(1, req.page());
      int offset = (page - 1) * RaidWire.DEFAULT_PAGE_SIZE;
      List<RaidInstanceStore.RaidDetail> raids = total == 0
          ? List.of()
          : RaidInstanceStore.listRaidDetailsReadOnly(conn, req.regionId(), offset, RaidWire.DEFAULT_PAGE_SIZE);
      Map<String, Object> out = new LinkedHashMap<>();
      out.put("IsSuccess", true);
      out.put("RaidListInfo", RaidWire.encodeRaidListInfo(raids));
      out.put("CurrentPage", (long) page);
      out.put("TotalPage", totalPages);
      return out;
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query raid list", failure);
    }
  }

  public static void handlePacket(
      P12WaveStateDao dao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides) {
    if (dao == null || packet == null || overrides == null) {
      return;
    }
    registerActiveSession(characterId, session);
    int op = packet.opcode();
    if (op == OP_REFRESH_WORLD_BOSS) {
      WorldBossQueries.refreshWorldBoss(dao, characterId, session, overrides, Instant.now());
      return;
    }
    byte[] body = packet.body() == null ? new byte[0] : packet.body();
    String account = session != null && session.account() != null ? session.account() : "";
    long accountId = resolveAccountId(session, characterId);
    if (op == OP_REQ_RAID_LIST) {
      overrides.putAll(queryRaidListOverridesReadOnly(dao, body));
      return;
    }
    if (op == OP_REQ_JOIN_LIST || op == OP_REG_JOIN_LIST) {
      handleRequesterListOpcode(dao, characterId, op, body, overrides);
      return;
    }
    if (op == OP_CREATE_RAID) {
      handleCreateRaidOpcode(dao, characterId, accountId, account, body, overrides);
      return;
    }
    if (op == OP_START_RAID || op == OP_RAID_FAIL || op == OP_UPDATE_STAGE_STATE) {
      handleLifecycleOpcode(dao, characterId, op, body, overrides);
      return;
    }
    if (op == OP_LEAVE_RAID || op == OP_CHANGE_READY || op == OP_JOIN_WAITING
        || op == OP_LEAVE_WAITING || op == OP_AUTO_JOIN_DELAY) {
      handleMemberStateOpcode(dao, characterId, account, op, body, overrides);
      return;
    }
    handleManagementOpcode(dao, characterId, accountId, account, op, body, overrides);
  }

  private static void handleRegisterRequester(
      P12WaveStateDao dao, int characterId, long accountId, String account,
      byte[] body, Map<String, Object> overrides) {
    String regionId = SoloRaidDirector.normalizeRegionId(PvpPacketHandler.tryReadWideString(body, 0));
    if (characterId <= 0 || regionId == null) {
      overrides.put("Result", 1);
      overrides.put("ConditionResult", COND_INVALID_STATE);
      overrides.put("RegionId", "");
      return;
    }
    int classType = readTrailingIntAfterWstr(body, 1);
    String wk = weekKey(Instant.now());
    RaidActionResult outcome = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      if (RaidInstanceStore.findActiveRaid(conn, characterId) > 0) {
        return RaidActionResult.fail(0, COND_INVALID_STATE, "Character already in another active raid");
      }
      if (RaidInstanceStore.isLockedOut(conn, characterId, regionId, wk)) {
        return RaidActionResult.fail(0, COND_MEMBER_LOCKED_OUT, "Character already locked out this week");
      }
      RaidActionResult reqCheck = RaidInstanceStore.validateEntryRequirements(
          conn, characterId, regionId, EntryPolicy.STRICT);
      if (!reqCheck.success()) {
        return reqCheck;
      }
      int lvl = RaidInstanceStore.loadMemberLevel(conn, characterId);
      RaidInstanceStore.upsertJoinRequester(
          conn, 0, characterId, accountId, account, regionId, lvl, classType, System.currentTimeMillis());
      return RaidActionResult.ok(0);
    });
    boolean ok = outcome.success();
    overrides.put("Result", ok ? 0 : 1);
    overrides.put("RegionId", ok ? regionId : "");
    if (!ok) {
      overrides.put("ConditionResult", outcome.conditionResult());
      if (!outcome.message().isEmpty()) {
        overrides.put("BlockReason", outcome.message());
        overrides.put("Message", outcome.message());
        overrides.put("RaidSystemMessage", outcome.message());
      }
    }
  }

  private static void handleUnregisterRequester(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    if (characterId <= 0) {
      overrides.put("Result", 1);
      return;
    }
    int raidSerial = body.length >= 4 ? (int) new PacketReader(body).u32() : -1;
    int deleted = dao.runAtomic(true, conn -> {
      if (!PvpMatchService.hasTable(conn, "raid_join_requester")) {
        return 0;
      }
      return RaidInstanceStore.deleteJoinRequesterCount(conn, characterId, raidSerial);
    });
    overrides.put("Result", deleted > 0 ? 0 : 1);
  }

  private static void handleRequestJoinRaid(
      P12WaveStateDao dao, int characterId, long accountId, String account,
      byte[] body, Map<String, Object> overrides) {
    int raidSerial = body.length >= 4 ? (int) new PacketReader(body).u32() : 0;
    int classType = body.length >= 8 ? (int) new PacketReader(body, 4).u32() : 1;
    if (characterId <= 0 || raidSerial <= 0) {
      overrides.put("RaidSerial", raidSerial);
      overrides.put("Result", 1);
      overrides.put("ConditionResult", 1);
      return;
    }
    String wk = weekKey(Instant.now());
    RaidInstanceStore.RaidDetail detail = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      RaidInstanceStore.RaidDetail raid = RaidInstanceStore.loadRaidDetail(conn, raidSerial);
      if (raid == null || !"RECRUITING".equals(raid.state()) || !raid.isRecruit()) {
        return null;
      }
      if (RaidInstanceStore.findActiveRaid(conn, characterId) > 0
          || RaidInstanceStore.isLockedOut(conn, characterId, raid.regionId(), wk)) {
        return null;
      }
      if (RaidInstanceStore.countMembers(conn, raidSerial) >= resolveMaxMembers(raid.regionId())) {
        return null;
      }
      int lvl = RaidInstanceStore.loadMemberLevel(conn, characterId);
      RaidInstanceStore.upsertJoinRequester(
          conn, raidSerial, characterId, accountId, account, raid.regionId(),
          lvl, classType, System.currentTimeMillis());
      return raid;
    });
    overrides.put("RaidSerial", raidSerial);
    overrides.put("Result", detail != null ? 0 : 1);
    overrides.put("ConditionResult", detail != null ? 0 : 1);
    overrides.put("PlayerId", account);
    overrides.put("OidPlayer", (long) characterId);
    overrides.put("OidAccount", accountId);
    overrides.put("ClassType", classType);
    if (detail != null) {
      overrides.put("RegionId", detail.regionId());
      overrides.put("CurrentStep", (long) detail.currentPhase());
    }
  }

  private static void handleInviteRequester(
      P12WaveStateDao dao, int leaderId, long leaderAccountId, String leaderName,
      byte[] body, Map<String, Object> overrides) {
    int targetId = readTargetId(body);
    if (leaderId <= 0 || targetId <= 0 || targetId == leaderId) {
      overrides.put("Result", 1);
      overrides.put("ConditionResult", 1);
      return;
    }
    String wk = weekKey(Instant.now());
    RaidInstanceStore.RaidDetail raid = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      int active = RaidInstanceStore.findActiveRaid(conn, leaderId);
      if (active <= 0) {
        return null;
      }
      RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, active);
      if (detail == null || detail.leaderId() != leaderId || !"RECRUITING".equals(detail.state())) {
        return null;
      }
      RaidInstanceStore.RequesterRecord seeker = RaidInstanceStore.loadJoinRequester(conn, 0, targetId);
      if (seeker == null) {
        seeker = RaidInstanceStore.loadJoinRequester(conn, active, targetId);
      }
      if (seeker == null || RaidInstanceStore.findActiveRaid(conn, targetId) > 0
          || RaidInstanceStore.isLockedOut(conn, targetId, detail.regionId(), wk)) {
        return null;
      }
      if (RaidInstanceStore.countMembers(conn, active) >= resolveMaxMembers(detail.regionId())) {
        return null;
      }
      long now = System.currentTimeMillis();
      RaidInstanceStore.upsertJoinInvite(
          conn, active, targetId, leaderId, leaderAccountId, leaderName,
          detail.regionId(), now, now + INVITE_TTL_MS);
      return detail;
    });
    if (raid != null) {
      emitEvent(RaidEventType.INVITED, raid.raidSerial(), leaderId, targetId, raid.regionId());
    }
    overrides.put("RaidSerial", raid != null ? raid.raidSerial() : 0);
    overrides.put("Result", raid != null ? 0 : 1);
    overrides.put("ConditionResult", raid != null ? 0 : 1);
    overrides.put("PlayerId", leaderName);
    overrides.put("OidPlayer", (long) leaderId);
    overrides.put("OidAccount", leaderAccountId);
    if (raid != null) {
      overrides.put("RegionId", raid.regionId());
      overrides.put("CurrentStep", (long) raid.currentPhase());
    }
  }

  private static void handleAnswerJoinRaid(
      P12WaveStateDao dao, int leaderId, byte[] body, Map<String, Object> overrides) {
    int[] parsed = readTargetAndFlag(body);
    int targetId = parsed[0];
    int answerType = parsed[1];
    if (leaderId <= 0 || targetId <= 0 || answerType < 0) {
      overrides.put("Result", 1);
      return;
    }
    boolean accept = answerType != 0;
    RaidInstanceStore.RequesterRecord req = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      int active = RaidInstanceStore.findActiveRaid(conn, leaderId);
      if (active <= 0) {
        return null;
      }
      RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, active);
      if (detail == null || detail.leaderId() != leaderId || !"RECRUITING".equals(detail.state())) {
        return null;
      }
      RaidInstanceStore.RequesterRecord found = RaidInstanceStore.loadJoinRequester(conn, active, targetId);
      if (found != null && !accept) {
        RaidInstanceStore.deleteJoinRequesterCount(conn, targetId, active);
      }
      return found;
    });
    if (req == null) {
      overrides.put("Result", 1);
      return;
    }
    if (!accept) {
      overrides.put("Result", 0);
      overrides.put("AnswerType", 0);
      overrides.put("RaidSerial", req.raidSerial());
      overrides.put("AcceptedOidPlayer", 0L);
      return;
    }
    String wk = weekKey(Instant.now());
    boolean joined = joinRaid(
        dao, req.raidSerial(), req.characterId(), req.accountId(), req.playerName(), req.classType(), wk);
    if (!joined) {
      overrides.put("Result", 1);
      overrides.put("RaidSerial", req.raidSerial());
      return;
    }
    dao.runAtomic(true, conn -> {
      RaidInstanceStore.deleteJoinRequester(conn, req.characterId());
      RaidInstanceStore.deleteAllInvitesForCharacter(conn, req.characterId());
      return null;
    });
    overrides.put("Result", 0);
    overrides.put("AnswerType", 1);
    overrides.put("RaidSerial", req.raidSerial());
    overrides.put("AcceptedOidPlayer", (long) req.characterId());
    overrides.put("OidPlayer", (long) req.characterId());
    overrides.put("OidAccount", req.accountId());
    overrides.put("PlayerId", req.playerName());
    overrides.put("ClassType", req.classType());
    overrides.put("Level", (long) req.level());
    overrides.put("MemberState", 1);
  }

  private static void handleAnswerRequesterInvite(
      P12WaveStateDao dao, int characterId, long accountId, String account,
      byte[] body, Map<String, Object> overrides) {
    if (characterId <= 0 || body.length < 8) {
      overrides.put("Result", 1);
      return;
    }
    PacketReader reader = new PacketReader(body);
    int raidSerial = (int) reader.u32();
    int answerType = (int) reader.u32();
    if (raidSerial <= 0) {
      overrides.put("Result", 1);
      return;
    }
    boolean accept = answerType != 0;
    long now = System.currentTimeMillis();
    String wk = weekKey(Instant.now());
    int[] statusOut = {0}; // 0=fail, 1=declined, 2=accepted
    RaidInstanceStore.MemberRow[] addedOut = new RaidInstanceStore.MemberRow[1];
    RaidInstanceStore.RaidSnapshot[] snapOut = new RaidInstanceStore.RaidSnapshot[1];
    dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      RaidInstanceStore.InviteRecord found = RaidInstanceStore.loadJoinInvite(conn, raidSerial, characterId);
      if (found == null || !"PENDING".equals(found.status())) {
        return null;
      }
      if (found.expiresAt() < now) {
        RaidInstanceStore.deleteJoinInvite(conn, raidSerial, characterId);
        return null;
      }
      if (!accept) {
        RaidInstanceStore.deleteJoinInvite(conn, raidSerial, characterId);
        statusOut[0] = 1;
        return null;
      }
      RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, raidSerial);
      String region = detail != null ? SoloRaidDirector.normalizeRegionId(detail.regionId()) : null;
      if (detail == null || !"RECRUITING".equals(detail.state()) || !detail.isRecruit() || region == null) {
        return null;
      }
      if (RaidInstanceStore.isLockedOut(conn, characterId, region, wk)
          || RaidInstanceStore.findActiveRaid(conn, characterId) > 0
          || RaidInstanceStore.countMembers(conn, raidSerial) >= resolveMaxMembers(region)) {
        return null;
      }
      if (!RaidInstanceStore.validateEntryRequirements(
          conn, characterId, region, EntryPolicy.STRICT).success()) {
        return null;
      }
      RaidInstanceStore.RequesterRecord seeker = RaidInstanceStore.loadJoinRequester(conn, 0, characterId);
      int classType = seeker != null ? seeker.classType() : 1;
      int level = RaidInstanceStore.loadMemberLevel(conn, characterId);
      RaidInstanceStore.insertMember(
          conn, raidSerial, characterId, accountId, account, classType, level, now);
      RaidInstanceStore.deleteJoinRequester(conn, characterId);
      RaidInstanceStore.deleteAllInvitesForCharacter(conn, characterId);
      addedOut[0] = RaidInstanceStore.loadMember(conn, raidSerial, characterId);
      snapOut[0] = RaidInstanceStore.loadRaidSnapshot(conn, raidSerial);
      statusOut[0] = 2;
      return null;
    });
    if (statusOut[0] == 0) {
      overrides.put("Result", 1);
      overrides.put("RaidSerial", raidSerial);
      return;
    }
    if (statusOut[0] == 1) {
      overrides.put("Result", 0);
      overrides.put("AnswerType", 0);
      overrides.put("RaidSerial", raidSerial);
      overrides.put("AnswerPlayerId", account);
      return;
    }
    RaidInstanceStore.MemberRow added = addedOut[0];
    if (snapOut[0] != null) {
      broadcastToMembers(snapOut[0].memberIds(), 0, encodeSetRaidInfo(snapOut[0]));
      emitEvent(RaidEventType.JOINED, raidSerial, characterId, characterId, account);
    }
    overrides.put("Result", 0);
    overrides.put("AnswerType", 1);
    overrides.put("RaidSerial", raidSerial);
    overrides.put("AcceptedOidPlayer", (long) characterId);
    overrides.put("OidPlayer", (long) characterId);
    overrides.put("OidAccount", accountId);
    overrides.put("PlayerId", account);
    overrides.put("AnswerPlayerId", account);
    overrides.put("ClassType", added != null ? added.classType() : 1);
    overrides.put("Level", added != null ? (long) added.level() : 1L);
    overrides.put("MemberState", added != null ? added.wireMemberState() : 1);
  }

  private static boolean handleManagementPackets(
      P12WaveStateDao dao, int characterId, long accountId, String account,
      int op, byte[] body, Map<String, Object> overrides) {
    if (op == OP_EDIT_RAID) {
      handleEditRaid(dao, characterId, body, overrides);
      return true;
    }
    if (op == OP_CHANGE_LEADER) {
      handleChangeLeader(dao, characterId, body, overrides);
      return true;
    }
    if (op == OP_SET_RAID_PARTY) {
      handleSetRaidParty(dao, characterId, body, overrides);
      return true;
    }
    if (op == OP_KICK_MEMBER) {
      handleKickMember(dao, characterId, body, overrides);
      return true;
    }
    if (op == OP_ANSWER_KICK) {
      handleAnswerKick(dao, characterId, body, overrides);
      return true;
    }
    if (op == OP_CANCEL_KICK) {
      handleCancelKick(dao, characterId, overrides);
      return true;
    }
    if (op == OP_REMOVE_TIMEOUT) {
      handleRemoveTimeoutMembers(dao, characterId, body, overrides);
      return true;
    }
    if (op == OP_AUTO_JOIN_DELAY) {
      handleAutoJoinDelay(dao, characterId, body, overrides);
      return true;
    }
    if (op == OP_UPDATE_MEMBER_INFO) {
      handleUpdateMemberInfo(dao, characterId, body, overrides);
      return true;
    }
    return false;
  }

  private static void handleEditRaid(
      P12WaveStateDao dao, int actorId, byte[] body, Map<String, Object> overrides) {
    String title = PvpPacketHandler.tryReadWideString(body, 0);
    if (actorId <= 0 || title.isEmpty() || title.length() > MAX_TITLE_LENGTH) {
      overrides.put("Result", 1);
      overrides.put("Title", "");
      overrides.put("IsRecruit", false);
      return;
    }
    boolean isRecruit = readTrailingBoolAfterWstr(body, true);
    int updatedRaid = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      int active = RaidInstanceStore.findActiveRaid(conn, actorId);
      if (active <= 0) {
        return 0;
      }
      boolean ok = RaidInstanceStore.editRaid(
          conn, active, actorId, title, isRecruit, System.currentTimeMillis());
      return ok ? active : 0;
    });
    if (updatedRaid > 0) {
      emitEvent(RaidEventType.EDITED, updatedRaid, actorId, 0, title);
    }
    overrides.put("Result", updatedRaid > 0 ? 0 : 1);
    overrides.put("Title", updatedRaid > 0 ? title : "");
    overrides.put("IsRecruit", updatedRaid > 0 && isRecruit);
  }

  private static void handleChangeLeader(
      P12WaveStateDao dao, int actorId, byte[] body, Map<String, Object> overrides) {
    int targetId = readTargetId(body);
    if (actorId <= 0 || targetId <= 0 || targetId == actorId) {
      overrides.put("Result", 1);
      overrides.put("RaidSerial", 0);
      overrides.put("ChangeLeaderOidAccount", 0L);
      return;
    }
    long[] out = {0L, -1L};
    RaidInstanceStore.RaidSnapshot[] snapOut = new RaidInstanceStore.RaidSnapshot[1];
    dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      int active = RaidInstanceStore.findActiveRaid(conn, actorId);
      if (active <= 0) {
        return null;
      }
      RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, active);
      if (detail == null || detail.leaderId() != actorId
          || (!"RECRUITING".equals(detail.state()) && !"IN_PROGRESS".equals(detail.state()))) {
        return null;
      }
      RaidInstanceStore.MemberDetail target = RaidInstanceStore.loadMemberDetail(conn, active, targetId);
      if (target == null || target.isDelayed()) {
        return null;
      }
      RaidInstanceStore.transferLeader(
          conn, active, new RaidInstanceStore.NextLeader(target.characterId(), target.accountId()),
          System.currentTimeMillis());
      out[0] = active;
      out[1] = target.accountId();
      snapOut[0] = RaidInstanceStore.loadRaidSnapshot(conn, active);
      return null;
    });
    boolean ok = out[0] > 0L;
    if (ok) {
      emitEvent(RaidEventType.LEADER_CHANGED, (int) out[0], actorId, targetId, "");
      if (snapOut[0] != null) {
        broadcastToMembers(
            snapOut[0].memberIds(), actorId,
            encodeChangeLeader((int) out[0], out[1]), encodeSetRaidInfo(snapOut[0]));
      }
    }
    overrides.put("Result", ok ? 0 : 1);
    overrides.put("RaidSerial", (int) out[0]);
    overrides.put("ChangeLeaderOidAccount", ok ? out[1] : 0L);
  }

  private static void handleSetRaidParty(
      P12WaveStateDao dao, int actorId, byte[] body, Map<String, Object> overrides) {
    int[] parsed = readTargetAndFlag(body);
    int targetId = parsed[0];
    int partyIndex = parsed[1];
    if (actorId <= 0 || targetId <= 0 || partyIndex < 0 || partyIndex > MAX_PARTY_INDEX) {
      overrides.put("Result", 1);
      overrides.put("NewPartyType", 0L);
      overrides.put("OidPlayer", 0L);
      return;
    }
    RaidInstanceStore.RaidSnapshot[] snapOut = new RaidInstanceStore.RaidSnapshot[1];
    int updatedRaid = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      int active = RaidInstanceStore.findActiveRaid(conn, actorId);
      if (active <= 0) {
        return 0;
      }
      RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, active);
      if (detail == null || detail.leaderId() != actorId || !"RECRUITING".equals(detail.state())) {
        return 0;
      }
      if (!RaidInstanceStore.setMemberParty(conn, active, targetId, partyIndex)) {
        return 0;
      }
      snapOut[0] = RaidInstanceStore.loadRaidSnapshot(conn, active);
      return active;
    });
    if (updatedRaid > 0) {
      emitEvent(RaidEventType.PARTY_CHANGED, updatedRaid, actorId, targetId, String.valueOf(partyIndex));
      if (snapOut[0] != null) {
        broadcastToMembers(
            snapOut[0].memberIds(), actorId,
            encodeSetRaidParty(partyIndex, targetId), encodeSetRaidInfo(snapOut[0]));
      }
    }
    overrides.put("Result", updatedRaid > 0 ? 0 : 1);
    overrides.put("NewPartyType", updatedRaid > 0 ? (long) partyIndex : 0L);
    overrides.put("OidPlayer", updatedRaid > 0 ? (long) targetId : 0L);
  }

  private static void handleKickMember(
      P12WaveStateDao dao, int actorId, byte[] body, Map<String, Object> overrides) {
    int targetId = readTargetId(body);
    if (actorId <= 0 || targetId <= 0 || targetId == actorId) {
      overrides.put("Result", 1);
      overrides.put("OidPlayer", 0L);
      return;
    }
    int[] outcome = {0, 0}; // [raidSerial, kickedDirectly(1)/voteStarted(2)]
    String[] targetAccountOut = {""};
    RaidInstanceStore.RaidSnapshot[] snapOut = new RaidInstanceStore.RaidSnapshot[1];
    dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      int active = RaidInstanceStore.findActiveRaid(conn, actorId);
      if (active <= 0) {
        return null;
      }
      RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, active);
      if (detail == null || detail.leaderId() == targetId
          || !RaidInstanceStore.isMember(conn, active, targetId)) {
        return null;
      }
      if ("RECRUITING".equals(detail.state())) {
        if (detail.leaderId() != actorId) {
          return null;
        }
        RaidInstanceStore.MemberProfile targetProfile =
            RaidInstanceStore.loadMemberProfile(conn, active, targetId);
        targetAccountOut[0] = targetProfile != null && targetProfile.playerName() != null
            ? targetProfile.playerName() : "";
        RaidInstanceStore.removeMember(conn, active, targetId);
        snapOut[0] = RaidInstanceStore.loadRaidSnapshot(conn, active);
        outcome[0] = active;
        outcome[1] = 1;
        return null;
      }
      if (!"IN_PROGRESS".equals(detail.state())) {
        return null;
      }
      long now = System.currentTimeMillis();
      RaidInstanceStore.KickVoteRecord existing = RaidInstanceStore.loadKickVote(conn, active);
      if (existing != null && existing.expiresAt() > now) {
        return null;
      }
      if (existing != null) {
        RaidInstanceStore.deleteKickVote(conn, active);
      }
      if (RaidInstanceStore.countMembers(conn, active) < 3) {
        return null;
      }
      RaidInstanceStore.upsertKickVote(
          conn, active, actorId, targetId, String.valueOf(actorId), "", now, now + KICK_VOTE_TTL_MS);
      snapOut[0] = RaidInstanceStore.loadRaidSnapshot(conn, active);
      outcome[0] = active;
      outcome[1] = 2;
      return null;
    });
    if (outcome[1] == 1 && snapOut[0] != null) {
      emitEvent(RaidEventType.KICKED, outcome[0], actorId, targetId, "direct");
      Packet leavePkt = encodeLeaveRaid(outcome[0], targetId, targetAccountOut[0], 0L, false, 0L);
      broadcastToMembers(
          withTargetRecipient(snapOut[0].memberIds(), targetId),
          actorId, leavePkt, encodeSetRaidInfo(snapOut[0]));
    } else if (outcome[1] == 2 && snapOut[0] != null) {
      broadcastToMembers(
          snapOut[0].memberIds(), actorId, encodeKickMember(targetId), encodeSetRaidInfo(snapOut[0]));
    }
    overrides.put("Result", outcome[0] > 0 ? 0 : 1);
    overrides.put("OidPlayer", outcome[0] > 0 ? (long) targetId : 0L);
  }

  private static void handleAnswerKick(
      P12WaveStateDao dao, int voterId, byte[] body, Map<String, Object> overrides) {
    if (voterId <= 0 || body.length < 1) {
      overrides.put("Result", 1);
      overrides.put("VoteResult", 0);
      overrides.put("OidPlayer", 0L);
      return;
    }
    boolean approve = body[0] != 0;
    int[] res = {0, 0, 0}; // [ok, voteResult(0=pending,1=passed,2=rejected), targetId]
    int[] raidHolder = {0};
    String[] targetAccountOut = {""};
    RaidInstanceStore.RaidSnapshot[] snapOut = new RaidInstanceStore.RaidSnapshot[1];
    dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      int active = RaidInstanceStore.findActiveRaid(conn, voterId);
      if (active <= 0) {
        return null;
      }
      RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, active);
      RaidInstanceStore.KickVoteRecord vote = RaidInstanceStore.loadKickVote(conn, active);
      long now = System.currentTimeMillis();
      if (vote == null) {
        return null;
      }
      if (vote.expiresAt() <= now
          || detail == null || !"IN_PROGRESS".equals(detail.state())
          || !RaidInstanceStore.isMember(conn, active, vote.targetId())) {
        RaidInstanceStore.deleteKickVote(conn, active);
        return null;
      }
      if (voterId == vote.targetId()) {
        return null;
      }
      Set<Integer> eligibleSet = new LinkedHashSet<>(RaidInstanceStore.loadMemberIds(conn, active));
      eligibleSet.remove(vote.targetId());
      if (!eligibleSet.contains(voterId)) {
        return null;
      }
      Set<Integer> yes = parseVoterIds(vote.yesVoters());
      Set<Integer> no = parseVoterIds(vote.noVoters());
      yes.retainAll(eligibleSet);
      no.retainAll(eligibleSet);
      if (yes.contains(voterId) || no.contains(voterId)) {
        return null;
      }
      if (approve) {
        yes.add(voterId);
      } else {
        no.add(voterId);
      }
      int eligible = Math.max(1, eligibleSet.size());
      raidHolder[0] = active;
      res[0] = 1;
      res[2] = vote.targetId();
      if (yes.size() * 2 > eligible) {
        RaidInstanceStore.MemberProfile targetProfile =
            RaidInstanceStore.loadMemberProfile(conn, active, vote.targetId());
        targetAccountOut[0] = targetProfile != null && targetProfile.playerName() != null
            ? targetProfile.playerName() : "";
        RaidInstanceStore.removeMember(conn, active, vote.targetId());
        RaidInstanceStore.deleteKickVote(conn, active);
        res[1] = 1;
      } else if (no.size() * 2 >= eligible) {
        RaidInstanceStore.deleteKickVote(conn, active);
        res[1] = 2;
      } else {
        RaidInstanceStore.upsertKickVote(
            conn, active, vote.initiatorId(), vote.targetId(),
            joinVoterIds(yes), joinVoterIds(no), vote.startedAt(), vote.expiresAt());
        res[1] = 0;
      }
      snapOut[0] = RaidInstanceStore.loadRaidSnapshot(conn, active);
      return null;
    });
    if (res[0] == 1 && snapOut[0] != null) {
      if (res[1] == 1) {
        emitEvent(RaidEventType.KICKED, raidHolder[0], voterId, res[2], "vote");
        Packet leavePkt = encodeLeaveRaid(raidHolder[0], res[2], targetAccountOut[0], 0L, false, 0L);
        broadcastToMembers(
            withTargetRecipient(snapOut[0].memberIds(), res[2]),
            voterId, encodeAnswerKick(1, res[2]), leavePkt, encodeSetRaidInfo(snapOut[0]));
      } else {
        broadcastToMembers(snapOut[0].memberIds(), voterId, encodeAnswerKick(res[1], res[2]));
      }
    }
    overrides.put("Result", res[0] == 1 ? 0 : 1);
    overrides.put("VoteResult", res[1]);
    overrides.put("OidPlayer", (long) res[2]);
  }

  private static void handleCancelKick(
      P12WaveStateDao dao, int actorId, Map<String, Object> overrides) {
    if (actorId <= 0) {
      overrides.put("Result", 1);
      overrides.put("OidPlayer", 0L);
      return;
    }
    RaidInstanceStore.RaidSnapshot[] snapOut = new RaidInstanceStore.RaidSnapshot[1];
    int targetId = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      int active = RaidInstanceStore.findActiveRaid(conn, actorId);
      if (active <= 0) {
        return 0;
      }
      RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, active);
      RaidInstanceStore.KickVoteRecord vote = RaidInstanceStore.loadKickVote(conn, active);
      if (detail == null || vote == null) {
        return 0;
      }
      long now = System.currentTimeMillis();
      if (vote.expiresAt() <= now) {
        RaidInstanceStore.deleteKickVote(conn, active);
        return 0;
      }
      if (vote.initiatorId() != actorId && detail.leaderId() != actorId) {
        return 0;
      }
      RaidInstanceStore.deleteKickVote(conn, active);
      snapOut[0] = RaidInstanceStore.loadRaidSnapshot(conn, active);
      return vote.targetId();
    });
    if (targetId > 0 && snapOut[0] != null) {
      broadcastToMembers(snapOut[0].memberIds(), actorId, encodeCancelKick(targetId));
    }
    overrides.put("Result", targetId > 0 ? 0 : 1);
    overrides.put("OidPlayer", (long) targetId);
  }

  private static void handleRemoveTimeoutMembers(
      P12WaveStateDao dao, int actorId, byte[] body, Map<String, Object> overrides) {
    if (actorId <= 0) {
      rejectTimeoutRemoval(overrides);
      return;
    }
    long clientThresholdMs = DEFAULT_DISCONNECT_GRACE_MS;
    if (body != null && body.length >= 8) {
      clientThresholdMs = new PacketReader(body).u64();
    } else if (body != null && body.length >= 4) {
      clientThresholdMs = new PacketReader(body).u32();
    }
    long effectiveThresholdMs = Math.max(DEFAULT_DISCONNECT_GRACE_MS, clientThresholdMs);
    long now = System.currentTimeMillis();
    long cutoffMs = now - effectiveThresholdMs;
    TimeoutRemovalResult res = dao.runAtomic(true,
        conn -> removeTimeoutMembersAtomic(conn, actorId, cutoffMs, now));
    if (res == null) {
      rejectTimeoutRemoval(overrides);
      return;
    }
    if (!res.removed().isEmpty()) {
      broadcastTimeoutRemovals(res, actorId);
    }
    List<byte[]> encodedIds = new ArrayList<>(res.removed().size());
    for (RemovedMemberInfo info : res.removed()) {
      PacketWriter w = new PacketWriter();
      w.u64(info.characterId());
      encodedIds.add(w.toByteArray());
    }
    overrides.put("Result", 0);
    overrides.put("RaidSerial", res.raidSerial());
    overrides.put("TimeoutMembers", P12BinaryWireCodec.ContainerPayload.arrayOf(encodedIds, 0));
    overrides.put("RemovedCount", res.removed().size());
  }

  private static void rejectTimeoutRemoval(Map<String, Object> overrides) {
    overrides.put("Result", 1);
    overrides.put("RaidSerial", 0);
    overrides.put("RemovedCount", 0);
  }

  private static TimeoutRemovalResult removeTimeoutMembersAtomic(
      Connection conn, int actorId, long cutoffMs, long now) throws SQLException {
    RaidInstanceStore.ensureSchema(conn);
    int active = RaidInstanceStore.findActiveRaid(conn, actorId);
    if (active <= 0) {
      return null;
    }
    RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, active);
    RaidInstanceStore.MemberDetail actor = RaidInstanceStore.loadMemberDetail(conn, active, actorId);
    if (detail == null || actor == null) {
      return null;
    }
    if (!canRemoveTimeoutMembers(conn, detail, actor, cutoffMs)) {
      return null;
    }
    List<Integer> timedOut = RaidInstanceStore.loadTimedOutMemberIds(conn, active, cutoffMs);
    if (timedOut.isEmpty()) {
      return new TimeoutRemovalResult(active, List.of(), 0, 0L, null, null);
    }
    List<RemovedMemberInfo> removed = new ArrayList<>(timedOut.size());
    boolean leaderRemoved = false;
    for (int id : timedOut) {
      RaidInstanceStore.MemberProfile profile = RaidInstanceStore.loadMemberProfile(conn, active, id);
      String name = profile != null && profile.playerName() != null ? profile.playerName() : "";
      boolean wasLeader = id == detail.leaderId();
      RaidInstanceStore.removeMember(conn, active, id);
      removed.add(new RemovedMemberInfo(id, name, wasLeader));
      if (wasLeader) {
        leaderRemoved = true;
      }
    }
    return finalizeTimeoutRemoval(conn, active, detail, removed, leaderRemoved, now);
  }

  private static boolean canRemoveTimeoutMembers(
      Connection conn, RaidInstanceStore.RaidDetail detail,
      RaidInstanceStore.MemberDetail actor, long cutoffMs) throws SQLException {
    if (detail.leaderId() == actor.characterId()) {
      return true;
    }
    if (actor.isDelayed()) {
      return false;
    }
    RaidInstanceStore.MemberDetail leader =
        RaidInstanceStore.loadMemberDetail(conn, detail.raidSerial(), detail.leaderId());
    return leader != null && leader.isDelayed()
        && leader.logoutTimeMs() > 0L && leader.logoutTimeMs() <= cutoffMs;
  }

  private static TimeoutRemovalResult finalizeTimeoutRemoval(
      Connection conn, int active, RaidInstanceStore.RaidDetail detail,
      List<RemovedMemberInfo> removed, boolean leaderRemoved, long now) throws SQLException {
    int newLeaderId = 0;
    long newLeaderAccountId = 0L;
    String terminalState = null;
    RaidInstanceStore.NextLeader next = RaidInstanceStore.findNextOnlineMember(conn, active);
    if (next == null) {
      if ("IN_PROGRESS".equals(detail.state())) {
        RaidInstanceStore.failRaidInTx(conn, active, now);
        terminalState = "FAILED";
      } else {
        RaidInstanceStore.disbandRaid(conn, active, now);
        terminalState = "DISBANDED";
      }
    } else if (leaderRemoved) {
      RaidInstanceStore.transferLeader(conn, active, next, now);
      newLeaderId = next.characterId();
      newLeaderAccountId = next.accountId();
    }
    RaidInstanceStore.RaidSnapshot snap = RaidInstanceStore.loadRaidSnapshot(conn, active);
    return new TimeoutRemovalResult(
        active, List.copyOf(removed), newLeaderId, newLeaderAccountId, terminalState, snap);
  }

  private static void broadcastTimeoutRemovals(TimeoutRemovalResult res, int actorId) {
    for (RemovedMemberInfo info : res.removed()) {
      emitEvent(RaidEventType.KICKED, res.raidSerial(), actorId, info.characterId(), "TIMEOUT");
    }
    if (res.newLeaderId() > 0) {
      emitEvent(RaidEventType.LEADER_CHANGED, res.raidSerial(), actorId, res.newLeaderId(), "");
    }
    if ("FAILED".equals(res.terminalState())) {
      emitEvent(RaidEventType.FAILED, res.raidSerial(), actorId, 0, "TIMEOUT");
    } else if ("DISBANDED".equals(res.terminalState())) {
      emitEvent(RaidEventType.DISBANDED, res.raidSerial(), actorId, 0, "TIMEOUT");
    }
    RaidInstanceStore.RaidSnapshot snap = res.snapshot();
    if (snap == null || snap.memberIds().isEmpty()) {
      return;
    }
    List<Packet> packets = new ArrayList<>(res.removed().size() + 1);
    for (RemovedMemberInfo info : res.removed()) {
      long leaderAcct = info.wasLeader() ? res.newLeaderAccountId() : 0L;
      packets.add(encodeLeaveRaid(
          res.raidSerial(), info.characterId(), info.playerName(), leaderAcct, false, 0L));
    }
    if (!"DISBANDED".equals(snap.state()) && !"FAILED".equals(snap.state())) {
      packets.add(encodeSetRaidInfo(snap));
    }
    broadcastToMembers(snap.memberIds(), 0, packets.toArray(Packet[]::new));
  }

  private static void handleAutoJoinDelay(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    if (characterId <= 0) {
      overrides.put("Result", 1);
      overrides.put("RaidSerial", 0);
      overrides.put("OidPlayer", 0L);
      return;
    }
    int reqSerial = body != null && body.length >= 4 ? (int) new PacketReader(body).u32() : 0;
    long now = System.currentTimeMillis();
    AutoJoinOutcome outcome = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      int active = RaidInstanceStore.findDelayedActiveRaid(conn, characterId, reqSerial);
      if (active <= 0) {
        return new AutoJoinOutcome(0, null);
      }
      RaidInstanceStore.MemberDetail member = RaidInstanceStore.loadMemberDetail(conn, active, characterId);
      if (member == null || !member.isDelayed()) {
        return new AutoJoinOutcome(0, null);
      }
      if (member.logoutTimeMs() > 0L && (now - member.logoutTimeMs()) > DEFAULT_DISCONNECT_GRACE_MS) {
        return new AutoJoinOutcome(0, null);
      }
      if (!RaidInstanceStore.restoreDelayedMember(conn, active, characterId)) {
        return new AutoJoinOutcome(0, null);
      }
      return new AutoJoinOutcome(active, RaidInstanceStore.loadRaidSnapshot(conn, active));
    });
    int rejoinedSerial = outcome.raidSerial();
    if (rejoinedSerial > 0) {
      emitEvent(RaidEventType.DELAY_REJOINED, rejoinedSerial, characterId, characterId, "");
      if (outcome.snapshot() != null) {
        broadcastToMembers(outcome.snapshot().memberIds(), characterId, encodeSetRaidInfo(outcome.snapshot()));
      }
    }
    overrides.put("Result", rejoinedSerial > 0 ? 0 : 1);
    overrides.put("RaidSerial", rejoinedSerial);
    overrides.put("OidPlayer", rejoinedSerial > 0 ? (long) characterId : 0L);
  }

  private static void handleRequestSimpleInfo(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    int reqSerial = body.length >= 4 ? (int) new PacketReader(body).u32() : 0;
    try (Connection conn = dao.database().open()) {
      if (!hasRaidTable(conn)) {
        overrides.put("Result", 1);
        overrides.put("Serial", 0);
        overrides.put("Title", "");
        return;
      }
      int targetSerial = reqSerial > 0 ? reqSerial : RaidInstanceStore.findActiveRaid(conn, characterId);
      if (targetSerial <= 0) {
        overrides.put("Result", 1);
        overrides.put("Serial", 0);
        overrides.put("Title", "");
        return;
      }
      RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, targetSerial);
      if (detail == null) {
        overrides.put("Result", 1);
        overrides.put("Serial", 0);
        overrides.put("Title", "");
        return;
      }
      List<RaidInstanceStore.MemberDetail> members = RaidInstanceStore.loadMemberDetails(conn, targetSerial);
      overrides.put("Result", 0);
      overrides.put("Serial", detail.raidSerial());
      overrides.put("Title", detail.title());
      overrides.put("Members", encodeMembersPayload(members));
      overrides.put("MemberCount", members.size());
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load raid simple info", failure);
    }
  }

  private static void handleUpdateMemberInfo(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    if (characterId <= 0) {
      overrides.put("Result", 1);
      overrides.put("MemberCount", 0);
      return;
    }
    int level = -1;
    long villageDps = -1L;
    int overPower = -1;
    if (body.length >= 16) {
      PacketReader r = new PacketReader(body);
      long rawLevel = r.u32();
      long rawDps = r.u64();
      long rawOverPower = r.u32();
      level = rawLevel <= 0L ? -1 : (int) Math.min(rawLevel, MAX_MEMBER_LEVEL);
      villageDps = rawDps < 0L ? 0L : Math.min(rawDps, MAX_VILLAGE_DPS);
      overPower = rawOverPower < 0L ? 0 : (int) Math.min(rawOverPower, MAX_OVER_POWER);
    }
    final int fLevel = level;
    final long fDps = villageDps;
    final int fOverPower = overPower;
    final boolean hasUpdate = body.length >= 16;
    int[] raidHolder = {0};
    RaidInstanceStore.RaidSnapshot[] snapOut = new RaidInstanceStore.RaidSnapshot[1];
    List<RaidInstanceStore.MemberRow> members = dao.runAtomic(hasUpdate, conn -> {
      if (!hasUpdate && !hasRaidTable(conn)) {
        return List.of();
      }
      if (hasUpdate) {
        RaidInstanceStore.ensureSchema(conn);
      }
      int active = RaidInstanceStore.findActiveRaid(conn, characterId);
      if (active <= 0) {
        return hasUpdate ? null : List.of();
      }
      raidHolder[0] = active;
      if (hasUpdate) {
        int resolvedLevel = fLevel > 0 ? fLevel : RaidInstanceStore.loadMemberLevel(conn, characterId);
        // 禁止经 UpdateRaidMemberInfo 绕过 ChangeRaidReadyState / JoinWaitingVillage 直接改写准备态与等待区标志
        RaidInstanceStore.updateMemberProfile(
            conn, active, characterId, resolvedLevel, fDps, fOverPower, null, null);
        snapOut[0] = RaidInstanceStore.loadRaidSnapshot(conn, active);
      }
      return RaidInstanceStore.loadMembers(conn, active);
    });
    if (members == null) {
      overrides.put("Result", 1);
      overrides.put("MemberCount", 0);
      return;
    }
    if (hasUpdate && snapOut[0] != null) {
      broadcastToMembers(snapOut[0].memberIds(), characterId, encodeSetRaidInfo(snapOut[0]));
    }
    overrides.put("Result", 0);
    overrides.put("RaidSerial", raidHolder[0]);
    overrides.put("UpdateMemberInfos", RaidWire.encodeMembers(members));
    overrides.put("MemberCount", members.size());
  }

  private static long resolveAccountId(Session session, int characterId) {
    if (session != null && session.accountId() > 0L) {
      return session.accountId();
    }
    return Math.max(0L, characterId);
  }

  private static void handleCreateRaidOpcode(
      P12WaveStateDao dao, int characterId, long accountId, String account, byte[] body,
      Map<String, Object> overrides) {
    RaidWire.CreateRaidReq req = RaidWire.decodeCreateRaid(body);
    if (!req.valid()) {
      putCreateRaidFailure(overrides, account, COND_INVALID_STATE, "Invalid raid request");
      return;
    }
    SoloRaidDirector.RegionSpec spec = SoloRaidDirector.resolveRegionSpec(req.regionId());
    SoloRaidDirector.RegionMetadata xmlMeta = SoloRaidDirector.resolveRegionMetadata(spec.regionId());
    int maxPhases = !xmlMeta.stageIds().isEmpty() ? xmlMeta.maxPhases() : spec.maxPhases();
    int clearLimitSeconds = !xmlMeta.stageIds().isEmpty() ? xmlMeta.clearLimitSeconds() : spec.clearLimitSeconds();
    RaidActionResult outcome = createRaidWithPolicy(
        dao, characterId, accountId, account, req.title(), spec.regionId(), maxPhases,
        req.isRecruit(), EntryPolicy.STRICT);
    if (!outcome.success() || outcome.raidSerial() <= 0) {
      putCreateRaidFailure(overrides, account, outcome.conditionResult(), outcome.message());
      return;
    }
    int serial = outcome.raidSerial();
    RaidInstanceStore.RaidDetail[] detailHolder = new RaidInstanceStore.RaidDetail[1];
    List<RaidInstanceStore.MemberRow> members = dao.runAtomic(false, conn -> {
      detailHolder[0] = RaidInstanceStore.loadRaidDetail(conn, serial);
      return RaidInstanceStore.loadMembers(conn, serial);
    });
    RaidInstanceStore.RaidDetail detail = detailHolder[0];
    if (detail == null) {
      putCreateRaidFailure(overrides, account, COND_INVALID_STATE, "Failed to load raid detail");
      return;
    }
    overrides.put("Result", 0);
    overrides.put("ConditionResult", 0);
    overrides.put("Serial", detail.raidSerial());
    overrides.put("LeaderOidAccount", detail.leaderAccountId());
    overrides.put("Members", RaidWire.encodeMembers(members));
    overrides.put("Title", detail.title());
    overrides.put("RaidState", RaidWire.raidStateCode(detail.state()));
    overrides.put("RegionId", detail.regionId());
    overrides.put("WaitingVillageId", spec.waitingVillageId());
    overrides.put("IsRecruit", detail.isRecruit());
    overrides.put("StepNumber", (long) Math.max(1, detail.currentPhase()));
    overrides.put("ClearLimitTime", toDotNetTicks(detail.createdAt() + clearLimitSeconds * 1000L));
    overrides.put("StageInfos", RaidWire.encodeStageInfosMap(
        detail.currentPhase(), detail.maxPhases(), detail.progressPoint(), detail.state(), List.of()));
    overrides.put("ProgressPoint", (long) detail.progressPoint());
    overrides.put("AccountId", account);
    overrides.put("BlockReason", "");
    overrides.put("BlockExpiration", 0L);
  }

  private static void putCreateRaidFailure(
      Map<String, Object> overrides, String account, int conditionResult, String message) {
    overrides.put("Result", 1);
    overrides.put("ConditionResult", conditionResult);
    overrides.put("Serial", 0);
    overrides.put("LeaderOidAccount", 0L);
    overrides.put("Members", RaidWire.encodeMembers(List.of()));
    overrides.put("Title", "");
    overrides.put("RaidState", 0);
    overrides.put("RegionId", "");
    overrides.put("WaitingVillageId", "");
    overrides.put("IsRecruit", false);
    overrides.put("StepNumber", 0L);
    overrides.put("ClearLimitTime", 0L);
    overrides.put("StageInfos", RaidWire.encodeStageInfosMap(0, 0, 0));
    overrides.put("ProgressPoint", 0L);
    overrides.put("AccountId", account);
    overrides.put("BlockReason", message == null ? "" : message);
    overrides.put("BlockExpiration", 0L);
  }

  private static void handleRequesterListOpcode(
      P12WaveStateDao dao, int characterId, int op, byte[] body, Map<String, Object> overrides) {
    RaidWire.ListQueryReq req = op == OP_REQ_JOIN_LIST
        ? RaidWire.decodeJoinListQuery(body)
        : RaidWire.decodeRaidListQuery(body);
    if (!req.valid()) {
      if (op == OP_REQ_JOIN_LIST) {
        overrides.put("Result", 1);
        overrides.put("Requesters", RaidWire.encodeRequesters(List.of()));
      } else {
        overrides.put("IsSuccess", false);
        overrides.put("Requesters", RaidWire.encodeRequesters(List.of()));
        overrides.put("CurrentPage", 0L);
        overrides.put("TotalPage", 0);
      }
      return;
    }
    try (Connection conn = dao.database().open()) {
      boolean hasReqTable = PvpMatchService.hasTable(conn, "raid_join_requester");
      int raidFilter = req.raidSerial();
      if (op == OP_REQ_JOIN_LIST && raidFilter == 0 && hasRaidTable(conn) && characterId > 0) {
        raidFilter = RaidInstanceStore.findActiveRaid(conn, characterId);
      }
      if (!hasReqTable || (op == OP_REQ_JOIN_LIST && raidFilter <= 0)) {
        if (op == OP_REQ_JOIN_LIST) {
          overrides.put("Result", 1);
          overrides.put("Requesters", RaidWire.encodeRequesters(List.of()));
          overrides.put("RequesterCount", 0);
        } else {
          overrides.put("IsSuccess", false);
          overrides.put("Requesters", RaidWire.encodeRequesters(List.of()));
          overrides.put("RequesterCount", 0);
          overrides.put("CurrentPage", 0L);
          overrides.put("TotalPage", 0);
        }
        return;
      }
      int total = RaidInstanceStore.countRequestersReadOnly(conn, raidFilter, req.regionId());
      int totalPages = total == 0 ? 0 : (total + RaidWire.DEFAULT_PAGE_SIZE - 1) / RaidWire.DEFAULT_PAGE_SIZE;
      int page = Math.max(1, req.page());
      int offset = (page - 1) * RaidWire.DEFAULT_PAGE_SIZE;
      List<RaidInstanceStore.RequesterRow> rows = total == 0
          ? List.of()
          : RaidInstanceStore.listRequestersReadOnly(
              conn, raidFilter, req.regionId(), offset, RaidWire.DEFAULT_PAGE_SIZE);
      ContainerPayload payload = RaidWire.encodeRequesters(rows);
      if (op == OP_REQ_JOIN_LIST) {
        overrides.put("Result", 0);
        overrides.put("Requesters", payload);
        overrides.put("RequesterCount", total);
      } else {
        overrides.put("IsSuccess", true);
        overrides.put("Requesters", payload);
        overrides.put("RequesterCount", total);
        overrides.put("CurrentPage", (long) page);
        overrides.put("TotalPage", totalPages);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query raid requesters", failure);
    }
  }

  private static void handleLifecycleOpcode(
      P12WaveStateDao dao, int characterId, int op, byte[] body, Map<String, Object> overrides) {
    RaidWire.SerialReq req = RaidWire.decodeOptionalSerial(body);
    if (!req.valid()) {
      putLifecycleFailure(op, overrides);
      return;
    }
    String wk = weekKey(Instant.now());
    RaidInstanceStore.RaidDetail[] completedDetail = new RaidInstanceStore.RaidDetail[1];
    StageStateSnapshot[] stageSnap = new StageStateSnapshot[1];
    RaidInstanceStore.RaidSnapshot[] snapOut = new RaidInstanceStore.RaidSnapshot[1];
    boolean[] wasRetry = {false};
    RaidActionResult outcome = dao.runAtomic(true, conn -> {
      if (!hasRaidTable(conn)) {
        return RaidActionResult.fail(0, COND_INVALID_STATE, "Raid table not initialized");
      }
      int active = req.raidSerial() > 0 ? req.raidSerial() : RaidInstanceStore.findActiveRaid(conn, characterId);
      if (active <= 0 && op == OP_UPDATE_STAGE_STATE) {
        active = RaidInstanceStore.findLatestStageReadableRaid(conn, characterId);
      }
      if (active <= 0) {
        return RaidActionResult.fail(0, COND_INVALID_STATE, "No active raid found");
      }
      long now = System.currentTimeMillis();
      RaidActionResult res;
      if (op == OP_START_RAID) {
        RaidInstanceStore.RaidStateInfo info = RaidInstanceStore.loadRaidStateInfo(conn, active);
        if (info != null && "FAILED".equals(info.state())) {
          wasRetry[0] = true;
          res = RaidInstanceStore.retryFailedRaid(conn, active, characterId, now)
              ? RaidActionResult.ok(active)
              : RaidActionResult.fail(active, COND_INVALID_STATE, "Only leader can retry failed raid");
        } else {
          res = RaidInstanceStore.startRaidWithPolicy(
              conn, active, characterId, wk, now, StartRaidPolicy.STRICT);
        }
      } else if (op == OP_RAID_FAIL) {
        res = RaidInstanceStore.failRaidByLeader(conn, active, characterId, now)
            ? RaidActionResult.ok(active)
            : RaidActionResult.fail(active, COND_INVALID_STATE, "Raid fail rejected");
      } else if (!RaidInstanceStore.isStageReadableByMember(conn, active, characterId)) {
        res = RaidActionResult.fail(active, COND_INVALID_STATE, "Stage state update rejected");
      } else {
        completedDetail[0] = RaidInstanceStore.loadRaidDetail(conn, active);
        stageSnap[0] = readStageStateSnapshot(conn, active);
        res = completedDetail[0] != null
            ? RaidActionResult.ok(active)
            : RaidActionResult.fail(active, COND_INVALID_STATE, "Raid detail missing");
      }
      if (res.success()) {
        snapOut[0] = RaidInstanceStore.loadRaidSnapshot(conn, active);
      }
      return res;
    });
    if (op == OP_RAID_FAIL) {
      overrides.put("IsSuccess", outcome.success());
      if (outcome.success() && snapOut[0] != null) {
        broadcastToMembers(snapOut[0].memberIds(), characterId, encodeRaidFail());
        emitEvent(RaidEventType.FAILED, outcome.raidSerial(), characterId, 0, "");
      }
      return;
    }
    if (op == OP_START_RAID) {
      overrides.put("Result", outcome.success() ? 0 : 1);
      overrides.put("ConditionResult", outcome.conditionResult());
      if (!outcome.success() && !outcome.message().isEmpty()) {
        overrides.put("Message", outcome.message());
        overrides.put("RaidSystemMessage", outcome.message());
      } else if (outcome.success() && snapOut[0] != null) {
        if (wasRetry[0]) {
          broadcastToMembers(snapOut[0].memberIds(), 0, encodeSetRaidInfo(snapOut[0]));
        } else {
          broadcastToMembers(
              snapOut[0].memberIds(), 0, encodeStartRaid(snapOut[0]), encodeSetRaidInfo(snapOut[0]));
          emitEvent(RaidEventType.STARTED, outcome.raidSerial(), characterId, 0, wk);
        }
      }
      return;
    }
    if (!outcome.success() || completedDetail[0] == null) {
      putLifecycleFailure(op, overrides);
      return;
    }
    RaidInstanceStore.RaidDetail d = completedDetail[0];
    long startTs = stageSnap[0] != null && stageSnap[0].stageStateStartTimeMs() > 0L
        ? stageSnap[0].stageStateStartTimeMs() : Math.max(1L, d.updatedAt());
    long startTicks = toDotNetTicks(startTs);
    List<RaidInstanceStore.StageStateRecord> stageRows =
        snapOut[0] != null ? snapOut[0].stageStates() : List.of();
    ContainerPayload stageList = RaidWire.encodeStageStates(
        d.raidSerial(), d.currentPhase(), d.maxPhases(), d.progressPoint(), d.state(), stageRows);
    overrides.put("Result", 0);
    overrides.put("RaidSerial", d.raidSerial());
    overrides.put("CurrentPhase", d.currentPhase());
    overrides.put("MaxPhases", d.maxPhases());
    overrides.put("ProgressPoint", d.progressPoint());
    overrides.put("ChangeStateStageList", stageList);
    overrides.put("StageStateStartTime", startTicks);
    if (snapOut[0] != null) {
      broadcastToMembers(
          snapOut[0].memberIds(), characterId, encodeUpdateAllRaidStageState(startTicks, stageList));
    }
  }

  private static void putLifecycleFailure(int op, Map<String, Object> overrides) {
    if (op == OP_RAID_FAIL) {
      overrides.put("IsSuccess", false);
      return;
    }
    if (op == OP_START_RAID) {
      overrides.put("Result", 1);
      return;
    }
    overrides.put("Result", 1);
    overrides.put("ChangeStateStageList", RaidWire.encodeStageStates(0, 0, 0, 0));
    overrides.put("StageStateStartTime", 0L);
  }

  private static void handleMemberStateOpcode(
      P12WaveStateDao dao, int characterId, String account, int op, byte[] body,
      Map<String, Object> overrides) {
    long oidPlayer = Math.max(0L, characterId);
    if (op == OP_LEAVE_RAID) {
      handleLeaveRaidOpcode(dao, characterId, oidPlayer, account, body, overrides);
      return;
    }
    if (op == OP_CHANGE_READY) {
      handleChangeReadyOpcode(dao, characterId, oidPlayer, body, overrides);
      return;
    }
    if (op == OP_AUTO_JOIN_DELAY) {
      handleAutoJoinDelay(dao, characterId, body, overrides);
      return;
    }
    RaidWire.SerialReq req = RaidWire.decodeOptionalSerial(body);
    if (!req.valid()) {
      overrides.put("Result", 1);
      overrides.put("RaidSerial", 0);
      overrides.put("OidPlayer", oidPlayer);
      return;
    }
    int[] serialOut = {0};
    RaidInstanceStore.RaidSnapshot[] snapOut = new RaidInstanceStore.RaidSnapshot[1];
    boolean ok = dao.runAtomic(true, conn -> {
      if (!hasRaidTable(conn)) {
        return false;
      }
      int active = req.raidSerial() > 0 ? req.raidSerial() : RaidInstanceStore.findActiveRaid(conn, characterId);
      if (active <= 0 || !RaidInstanceStore.isMember(conn, active, characterId)) {
        return false;
      }
      RaidInstanceStore.RaidStateInfo info = RaidInstanceStore.loadRaidStateInfo(conn, active);
      if (info == null || !"RECRUITING".equals(info.state())) {
        return false;
      }
      serialOut[0] = active;
      if (op == OP_AUTO_JOIN_DELAY) {
        if (!RaidInstanceStore.setMemberActive(conn, active, characterId)) {
          return false;
        }
        snapOut[0] = RaidInstanceStore.loadRaidSnapshot(conn, active);
        return true;
      }
      RaidInstanceStore.updateMemberFlag(conn, "in_waiting_village", active, characterId, op == OP_JOIN_WAITING);
      snapOut[0] = RaidInstanceStore.loadRaidSnapshot(conn, active);
      return true;
    });
    overrides.put("Result", ok ? 0 : 1);
    overrides.put("RaidSerial", serialOut[0]);
    overrides.put("OidPlayer", oidPlayer);
    if (ok && snapOut[0] != null && (op == OP_JOIN_WAITING || op == OP_LEAVE_WAITING)) {
      broadcastToMembers(snapOut[0].memberIds(), characterId, encodeSetRaidInfo(snapOut[0]));
    }
  }

  private static void handleLeaveRaidOpcode(
      P12WaveStateDao dao, int characterId, long oidPlayer, String account, byte[] body,
      Map<String, Object> overrides) {
    RaidWire.LeaveReq req = RaidWire.decodeLeave(body);
    if (!req.valid()) {
      putLeaveRaidOverrides(overrides, 1, 0, oidPlayer, account, 0L, false, 0L);
      return;
    }
    int[] serialOut = {0};
    long now = System.currentTimeMillis();
    LeaveOpOutcome outcome = dao.runAtomic(true,
        conn -> leaveRaidOpcodeAtomic(conn, req, characterId, now, serialOut));
    boolean actualDelay = outcome.ok() && outcome.delayed();
    long logoutTicks = actualDelay ? outcome.logoutTicks() : 0L;
    putLeaveRaidOverrides(
        overrides, outcome.ok() ? 0 : 1, serialOut[0], oidPlayer, account,
        outcome.newLeaderAccountId(), actualDelay, logoutTicks);
    if (outcome.ok() && outcome.snapshot() != null) {
      emitEvent(RaidEventType.LEFT, serialOut[0], characterId, characterId, actualDelay ? "DELAY" : "");
      Packet leavePkt = encodeLeaveRaid(
          serialOut[0], characterId, account, outcome.newLeaderAccountId(), actualDelay, logoutTicks);
      String state = outcome.snapshot().state();
      if (!"DISBANDED".equals(state) && !"FAILED".equals(state)) {
        broadcastToMembers(outcome.snapshot().memberIds(), characterId, leavePkt, encodeSetRaidInfo(outcome.snapshot()));
      } else {
        broadcastToMembers(outcome.snapshot().memberIds(), characterId, leavePkt);
      }
    }
  }

  private static LeaveOpOutcome leaveRaidOpcodeAtomic(
      Connection conn, RaidWire.LeaveReq req, int characterId, long now, int[] serialOut)
      throws SQLException {
    if (!hasRaidTable(conn)) {
      return new LeaveOpOutcome(false, false, 0L, 0L, null);
    }
    int active = req.raidSerial() > 0 ? req.raidSerial() : RaidInstanceStore.findActiveRaid(conn, characterId);
    if (active <= 0) {
      return new LeaveOpOutcome(false, false, 0L, 0L, null);
    }
    serialOut[0] = active;
    RaidInstanceStore.RaidStateInfo stateInfo = RaidInstanceStore.loadRaidStateInfo(conn, active);
    if (stateInfo == null) {
      return new LeaveOpOutcome(false, false, 0L, 0L, null);
    }
    if (req.isDelay() && "IN_PROGRESS".equals(stateInfo.state())) {
      if (!RaidInstanceStore.markMemberDelayed(conn, active, characterId, now)) {
        return new LeaveOpOutcome(false, false, 0L, 0L, null);
      }
      return new LeaveOpOutcome(
          true, true, 0L, toDotNetTicks(now), RaidInstanceStore.loadRaidSnapshot(conn, active));
    }
    RaidInstanceStore.LeaveOutcome res =
        RaidInstanceStore.leaveRaidWithOutcome(conn, active, characterId, now);
    RaidInstanceStore.RaidSnapshot snap =
        res.removed() ? RaidInstanceStore.loadRaidSnapshot(conn, active) : null;
    return new LeaveOpOutcome(res.removed(), false, res.newLeaderAccountId(), 0L, snap);
  }

  private static void putLeaveRaidOverrides(
      Map<String, Object> overrides, int result, int raidSerial, long oidPlayer, String account,
      long newLeaderAccountId, boolean isDelay, long logoutTime) {
    overrides.put("Result", result);
    overrides.put("RaidSerial", raidSerial);
    overrides.put("OidPlayer", oidPlayer);
    overrides.put("AccountId", account);
    overrides.put("ChangeLeaderOidAccount", newLeaderAccountId);
    overrides.put("IsDelay", isDelay);
    overrides.put("LogoutTime", logoutTime);
  }

  private static void handleChangeReadyOpcode(
      P12WaveStateDao dao, int characterId, long oidPlayer, byte[] body, Map<String, Object> overrides) {
    RaidWire.ReadyStateReq req = RaidWire.decodeReadyState(body);
    if (!req.valid()) {
      overrides.put("Result", 1);
      overrides.put("MemberState", 0);
      overrides.put("OidPlayer", oidPlayer);
      return;
    }
    int[] memberStateOut = {0};
    boolean[] nextReadyOut = {false};
    RaidInstanceStore.RaidSnapshot[] snapOut = new RaidInstanceStore.RaidSnapshot[1];
    boolean ok = dao.runAtomic(true, conn -> {
      if (!hasRaidTable(conn)) {
        return false;
      }
      int active = RaidInstanceStore.findActiveRaid(conn, characterId);
      if (active <= 0) {
        return false;
      }
      RaidInstanceStore.RaidStateInfo info = RaidInstanceStore.loadRaidStateInfo(conn, active);
      if (info == null || !"RECRUITING".equals(info.state())) {
        return false;
      }
      RaidInstanceStore.MemberRow row = RaidInstanceStore.loadMember(conn, active, characterId);
      if (row == null) {
        return false;
      }
      boolean nextReady = req.explicit() ? req.ready() : !row.isReady();
      RaidInstanceStore.updateMemberFlag(conn, "is_ready", active, characterId, nextReady);
      memberStateOut[0] = nextReady ? 2 : 1;
      nextReadyOut[0] = nextReady;
      snapOut[0] = RaidInstanceStore.loadRaidSnapshot(conn, active);
      return true;
    });
    overrides.put("Result", ok ? 0 : 1);
    overrides.put("MemberState", memberStateOut[0]);
    overrides.put("OidPlayer", oidPlayer);
    if (ok && snapOut[0] != null) {
      broadcastToMembers(
          snapOut[0].memberIds(), characterId, encodeChangeRaidReadyState(characterId, nextReadyOut[0]));
    }
  }

  private static void handleManagementOpcode(
      P12WaveStateDao dao, int characterId, long accountId, String account, int op, byte[] body,
      Map<String, Object> overrides) {
    switch (op) {
      case OP_EDIT_RAID -> handleEditRaidOpcode(dao, characterId, body, overrides);
      case OP_KICK_MEMBER -> handleKickMember(dao, characterId, body, overrides);
      case OP_CANCEL_KICK -> handleCancelKick(dao, characterId, overrides);
      case OP_ANSWER_KICK -> handleAnswerKick(dao, characterId, body, overrides);
      case OP_SET_RAID_PARTY -> handleSetRaidParty(dao, characterId, body, overrides);
      case OP_CHANGE_LEADER -> handleChangeLeader(dao, characterId, body, overrides);
      case OP_REMOVE_TIMEOUT -> handleRemoveTimeoutMembers(dao, characterId, body, overrides);
      case OP_UPDATE_MEMBER_INFO -> handleUpdateMemberInfo(dao, characterId, body, overrides);
      case OP_REQ_SIMPLE_INFO -> handleSimpleInfoOpcode(dao, body, overrides);
      case OP_REG_REQUESTER -> handleRegisterRequester(dao, characterId, accountId, account, body, overrides);
      case OP_UNREG_REQUESTER -> handleUnregisterRequester(dao, characterId, body, overrides);
      case OP_REQ_JOIN_RAID -> handleRequestJoinRaidOpcode(dao, characterId, accountId, account, body, overrides);
      case OP_INVITE_REQUESTER -> handleInviteRequesterOpcode(dao, characterId, accountId, account, body, overrides);
      case OP_ANSWER_REQUESTER -> handleAnswerRequesterInvite(dao, characterId, accountId, account, body, overrides);
      case OP_ANSWER_JOIN -> handleAnswerJoinOpcode(dao, characterId, account, op, body, overrides);
      default -> overrides.put("Result", 1);
    }
  }

  private static void handleEditRaidOpcode(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    RaidWire.EditRaidReq req = RaidWire.decodeEditRaid(body);
    RaidInstanceStore.RaidSnapshot[] snapOut = new RaidInstanceStore.RaidSnapshot[1];
    boolean[] wasRetry = {false};
    boolean ok = dao.runAtomic(true, conn -> {
      if (!hasRaidTable(conn)) {
        return false;
      }
      int active = RaidInstanceStore.findActiveRaid(conn, characterId);
      if (active <= 0) {
        return false;
      }
      RaidInstanceStore.RaidStateInfo info = RaidInstanceStore.loadRaidStateInfo(conn, active);
      if (info != null && "FAILED".equals(info.state()) && (body == null || body.length == 0)) {
        if (RaidInstanceStore.retryFailedRaid(conn, active, characterId, System.currentTimeMillis())) {
          wasRetry[0] = true;
          snapOut[0] = RaidInstanceStore.loadRaidSnapshot(conn, active);
          return true;
        }
        return false;
      }
      if (req.valid() && req.title().length() <= MAX_TITLE_LENGTH && RaidInstanceStore.updateRaidMeta(
          conn, active, characterId, req.title(), req.isRecruit(), System.currentTimeMillis())) {
        snapOut[0] = RaidInstanceStore.loadRaidSnapshot(conn, active);
        return true;
      }
      return false;
    });
    if (ok && snapOut[0] != null) {
      if (wasRetry[0]) {
        broadcastToMembers(snapOut[0].memberIds(), characterId, encodeSetRaidInfo(snapOut[0]));
      } else {
        emitEvent(RaidEventType.EDITED, snapOut[0].raidSerial(), characterId, 0, req.title());
        broadcastToMembers(
            snapOut[0].memberIds(), characterId,
            encodeEditRaid(req.title(), req.isRecruit()), encodeSetRaidInfo(snapOut[0]));
      }
    }
    overrides.put("Result", ok ? 0 : 1);
    overrides.put("Title", ok && req.valid() ? req.title() : "");
    overrides.put("IsRecruit", ok && req.valid() && req.isRecruit());
    overrides.put("BlockExpiration", 0L);
  }

  private static void handleKickOpcode(
      P12WaveStateDao dao, int characterId, int op, byte[] body, Map<String, Object> overrides) {
    RaidWire.TargetPlayerReq req = RaidWire.decodeTargetPlayer(body);
    boolean ok = req.valid() && dao.runAtomic(true, conn -> {
      if (!hasRaidTable(conn)) {
        return false;
      }
      int active = req.raidSerial() > 0 ? req.raidSerial() : RaidInstanceStore.findActiveRaid(conn, characterId);
      if (active <= 0) {
        return false;
      }
      if (op == OP_KICK_MEMBER) {
        return RaidInstanceStore.kickMember(conn, active, characterId, (int) req.oidPlayer());
      }
      RaidInstanceStore.RaidStateInfo info = RaidInstanceStore.loadRaidStateInfo(conn, active);
      return info != null && info.leaderId() == characterId
          && RaidInstanceStore.isMember(conn, active, (int) req.oidPlayer());
    });
    overrides.put("Result", ok ? 0 : 1);
    overrides.put("OidPlayer", req.valid() ? req.oidPlayer() : 0L);
  }

  private static void handleAnswerKickOpcode(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    RaidWire.KickVoteReq req = RaidWire.decodeKickVote(body);
    boolean ok = req.valid() && dao.runAtomic(true, conn -> {
      if (!hasRaidTable(conn)) {
        return false;
      }
      int active = RaidInstanceStore.findActiveRaid(conn, characterId);
      if (active <= 0 || !RaidInstanceStore.isMember(conn, active, (int) req.oidPlayer())) {
        return false;
      }
      if (req.voteResult() == 1) {
        RaidInstanceStore.kickMember(conn, active, characterId, (int) req.oidPlayer());
      }
      return true;
    });
    overrides.put("Result", ok ? 0 : 1);
    overrides.put("VoteResult", ok ? req.voteResult() : 0);
    overrides.put("OidPlayer", req.valid() ? req.oidPlayer() : 0L);
  }

  private static void handleSetPartyOpcode(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    RaidWire.SetPartyReq req = RaidWire.decodeSetParty(body);
    boolean ok = req.valid() && dao.runAtomic(true, conn -> {
      if (!hasRaidTable(conn)) {
        return false;
      }
      int active = RaidInstanceStore.findActiveRaid(conn, characterId);
      RaidInstanceStore.RaidStateInfo info = active > 0 ? RaidInstanceStore.loadRaidStateInfo(conn, active) : null;
      return info != null && info.leaderId() == characterId && "RECRUITING".equals(info.state())
          && RaidInstanceStore.updateMemberParty(conn, active, (int) req.oidPlayer(), req.newPartyType());
    });
    overrides.put("Result", ok ? 0 : 1);
    overrides.put("NewPartyType", ok ? (long) req.newPartyType() : 0L);
    overrides.put("OidPlayer", req.valid() ? req.oidPlayer() : 0L);
  }

  private static void handleChangeLeaderOpcode(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    RaidWire.TargetPlayerReq req = RaidWire.decodeTargetPlayer(body);
    int[] serialOut = {0};
    long newLeaderAccount = !req.valid() ? 0L : dao.runAtomic(true, conn -> {
      if (!hasRaidTable(conn)) {
        return 0L;
      }
      int active = req.raidSerial() > 0 ? req.raidSerial() : RaidInstanceStore.findActiveRaid(conn, characterId);
      if (active <= 0) {
        return 0L;
      }
      serialOut[0] = active;
      return RaidInstanceStore.changeLeaderByTarget(
          conn, active, characterId, req.oidPlayer(), System.currentTimeMillis());
    });
    overrides.put("Result", newLeaderAccount > 0L ? 0 : 1);
    overrides.put("RaidSerial", serialOut[0]);
    overrides.put("ChangeLeaderOidAccount", newLeaderAccount);
  }

  private static void handleRemoveTimeoutOpcode(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    RaidWire.SerialReq req = RaidWire.decodeOptionalSerial(body);
    int[] serialOut = {0};
    List<Integer> removed = !req.valid() ? List.of() : dao.runAtomic(true, conn -> {
      if (!hasRaidTable(conn)) {
        return List.of();
      }
      int active = req.raidSerial() > 0 ? req.raidSerial() : RaidInstanceStore.findActiveRaid(conn, characterId);
      if (active <= 0) {
        return List.of();
      }
      serialOut[0] = active;
      return RaidInstanceStore.removeTimeoutMembers(conn, active, System.currentTimeMillis());
    });
    overrides.put("RaidSerial", serialOut[0]);
    overrides.put("TimeoutMembers", RaidWire.encodeTimeoutMembers(removed));
  }

  private static void handleUpdateMemberInfoOpcode(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    RaidWire.SerialReq req = RaidWire.decodeOptionalSerial(body);
    List<RaidInstanceStore.MemberRow> members = !req.valid() ? List.of() : dao.runAtomic(false, conn -> {
      if (!hasRaidTable(conn)) {
        return List.of();
      }
      int active = req.raidSerial() > 0 ? req.raidSerial() : RaidInstanceStore.findActiveRaid(conn, characterId);
      return active > 0 ? RaidInstanceStore.loadMembers(conn, active) : List.of();
    });
    overrides.put("UpdateMemberInfos", RaidWire.encodeMembers(members));
  }

  private static void handleSimpleInfoOpcode(
      P12WaveStateDao dao, byte[] body, Map<String, Object> overrides) {
    RaidWire.SerialReq req = RaidWire.decodeRequiredSerial(body);
    if (!req.valid()) {
      overrides.put("Result", 1);
      overrides.put("Serial", 0);
      overrides.put("Title", "");
      overrides.put("Members", RaidWire.encodeMembers(List.of()));
      overrides.put("MemberCount", 0);
      return;
    }
    try (Connection conn = dao.database().open()) {
      if (!hasRaidTable(conn)) {
        overrides.put("Result", 1);
        overrides.put("Serial", 0);
        overrides.put("Title", "");
        overrides.put("Members", RaidWire.encodeMembers(List.of()));
        overrides.put("MemberCount", 0);
        return;
      }
      RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, req.raidSerial());
      if (detail == null) {
        overrides.put("Result", 1);
        overrides.put("Serial", 0);
        overrides.put("Title", "");
        overrides.put("Members", RaidWire.encodeMembers(List.of()));
        overrides.put("MemberCount", 0);
        return;
      }
      List<RaidInstanceStore.MemberRow> members = RaidInstanceStore.loadMembers(conn, req.raidSerial());
      overrides.put("Result", 0);
      overrides.put("Serial", detail.raidSerial());
      overrides.put("Title", detail.title());
      overrides.put("Members", RaidWire.encodeMembers(members));
      overrides.put("MemberCount", members.size());
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load raid simple info", failure);
    }
  }

  private static void handleUnregisterRequesterOpcode(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    RaidWire.RegionReq req = RaidWire.decodeOptionalRegion(body);
    boolean ok = req.valid() && characterId > 0 && dao.runAtomic(true, conn -> {
      if (!PvpMatchService.hasTable(conn, "raid_join_requester")) {
        return false;
      }
      return RaidInstanceStore.deleteJoinRequester(conn, characterId, req.raidSerial(), req.regionId()) > 0;
    });
    overrides.put("Result", ok ? 0 : 1);
  }

  private static void handleRequestJoinRaidOpcode(
      P12WaveStateDao dao, int characterId, long accountId, String account, byte[] body,
      Map<String, Object> overrides) {
    int raidSerial = 0;
    int classType = 1;
    boolean validBody = false;
    if (body != null && (body.length == 4 || body.length == 8)) {
      PacketReader r = new PacketReader(body);
      raidSerial = (int) r.u32();
      if (body.length == 8) {
        classType = Math.max(1, (int) r.u32());
      }
      validBody = raidSerial > 0;
    }
    final int targetSerial = raidSerial;
    final int safeClass = classType;
    RaidInstanceStore.RaidDetail[] detailOut = new RaidInstanceStore.RaidDetail[1];
    int[] lvlOut = {1};
    RaidActionResult outcome = (!validBody || characterId <= 0)
        ? RaidActionResult.fail(0, COND_INVALID_STATE, "Invalid join request")
        : dao.runAtomic(true, conn -> {
          RaidInstanceStore.ensureSchema(conn);
          RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, targetSerial);
          if (detail == null || !"RECRUITING".equals(detail.state()) || !detail.isRecruit()) {
            return RaidActionResult.fail(targetSerial, COND_INVALID_STATE, "Raid is not recruiting");
          }
          if (RaidInstanceStore.isLockedOut(conn, characterId, detail.regionId(), weekKey(Instant.now()))) {
            return RaidActionResult.fail(
                targetSerial, COND_MEMBER_LOCKED_OUT, "Character already locked out this week");
          }
          RaidActionResult reqCheck = RaidInstanceStore.validateEntryRequirements(
              conn, characterId, detail.regionId(), EntryPolicy.STRICT);
          if (!reqCheck.success()) {
            return RaidActionResult.fail(targetSerial, reqCheck.conditionResult(), reqCheck.message());
          }
          if (RaidInstanceStore.findActiveRaid(conn, characterId) > 0) {
            return RaidActionResult.fail(
                targetSerial, COND_INVALID_STATE, "Character already in another active raid");
          }
          if (RaidInstanceStore.countMembers(conn, targetSerial) >= resolveMaxMembers(detail.regionId())) {
            return RaidActionResult.fail(targetSerial, COND_INVALID_STATE, "Raid member cap reached");
          }
          lvlOut[0] = RaidInstanceStore.loadMemberLevel(conn, characterId);
          RaidInstanceStore.upsertJoinRequester(
              conn, targetSerial, characterId, accountId, account,
              detail.regionId(), lvlOut[0], safeClass, System.currentTimeMillis());
          detailOut[0] = detail;
          return RaidActionResult.ok(targetSerial);
        });
    boolean ok = outcome.success();
    putRequesterOrInviterReply(
        overrides, ok, ok ? targetSerial : 0, account, Math.max(0L, characterId), accountId,
        safeClass, lvlOut[0], ok && detailOut[0] != null ? detailOut[0].regionId() : "",
        ok && detailOut[0] != null ? Math.max(1, detailOut[0].currentPhase()) : 0);
    overrides.put("ConditionResult", outcome.conditionResult());
    if (!ok && !outcome.message().isEmpty()) {
      overrides.put("BlockReason", outcome.message());
      overrides.put("Message", outcome.message());
      overrides.put("RaidSystemMessage", outcome.message());
    }
    if (ok && detailOut[0] != null && detailOut[0].leaderId() > 0
        && detailOut[0].leaderId() != characterId) {
      deliverToMemberAsync(detailOut[0].leaderId(), encodeRequestJoinRaid(
          targetSerial, account, characterId, accountId, safeClass, lvlOut[0],
          detailOut[0].regionId(), Math.max(1, detailOut[0].currentPhase())));
    }
  }

  private static void handleInviteRequesterOpcode(
      P12WaveStateDao dao, int characterId, long accountId, String account, byte[] body,
      Map<String, Object> overrides) {
    RaidWire.TargetPlayerReq req = RaidWire.decodeTargetPlayer(body);
    RaidInstanceStore.RaidDetail[] detailOut = new RaidInstanceStore.RaidDetail[1];
    RaidInstanceStore.RaidSnapshot[] snapOut = new RaidInstanceStore.RaidSnapshot[1];
    RaidInstanceStore.MemberProfile[] inviterOut = new RaidInstanceStore.MemberProfile[1];
    int[] lvlOut = {1};
    RaidActionResult outcome = (!req.valid() || characterId <= 0)
        ? RaidActionResult.fail(0, COND_INVALID_STATE, "Invalid invite request")
        : dao.runAtomic(true, conn -> {
          if (!hasRaidTable(conn)) {
            return RaidActionResult.fail(0, COND_INVALID_STATE, "Raid table unavailable");
          }
          int active = req.raidSerial() > 0 ? req.raidSerial() : RaidInstanceStore.findActiveRaid(conn, characterId);
          RaidInstanceStore.RaidDetail detail = active > 0 ? RaidInstanceStore.loadRaidDetail(conn, active) : null;
          if (detail == null || detail.leaderId() != characterId || !"RECRUITING".equals(detail.state()) || !detail.isRecruit() || SoloRaidDirector.normalizeRegionId(detail.regionId()) == null) {
            return RaidActionResult.fail(Math.max(0, active), COND_INVALID_STATE, "Raid is not recruiting");
          }
          int targetId = (int) req.oidPlayer();
          if (targetId <= 0 || targetId == characterId
              || RaidInstanceStore.findActiveRaid(conn, targetId) > 0
              || RaidInstanceStore.countMembers(conn, active) >= resolveMaxMembers(detail.regionId())) {
            return RaidActionResult.fail(active, COND_INVALID_STATE, "Invite target unavailable");
          }
          if (RaidInstanceStore.isLockedOut(conn, targetId, detail.regionId(), weekKey(Instant.now()))) {
            return RaidActionResult.fail(active, COND_MEMBER_LOCKED_OUT, "Character already locked out this week");
          }
          RaidActionResult reqCheck = RaidInstanceStore.validateEntryRequirements(
              conn, targetId, detail.regionId(), EntryPolicy.STRICT);
          if (!reqCheck.success()) {
            return RaidActionResult.fail(active, reqCheck.conditionResult(), reqCheck.message());
          }
          RaidInstanceStore.ensureSchema(conn);
          long now = System.currentTimeMillis();
          RaidInstanceStore.upsertJoinInvite(
              conn, active, targetId, characterId, accountId, account,
              detail.regionId(), now, now + INVITE_TTL_MS);
          lvlOut[0] = RaidInstanceStore.loadMemberLevel(conn, characterId);
          detailOut[0] = detail;
          snapOut[0] = RaidInstanceStore.loadRaidSnapshot(conn, active);
          inviterOut[0] = RaidInstanceStore.loadMemberProfile(conn, active, characterId);
          return RaidActionResult.ok(active);
        });
    boolean ok = outcome.success();
    if (ok && detailOut[0] != null) {
      emitEvent(RaidEventType.INVITED, detailOut[0].raidSerial(), characterId, (int) req.oidPlayer(),
          detailOut[0].regionId());
    }
    putRequesterOrInviterReply(
        overrides, ok, ok && detailOut[0] != null ? detailOut[0].raidSerial() : 0, account,
        Math.max(0L, characterId), accountId, 1, lvlOut[0],
        ok && detailOut[0] != null ? detailOut[0].regionId() : "",
        ok && detailOut[0] != null ? Math.max(1, detailOut[0].currentPhase()) : 0);
    overrides.put("ConditionResult", outcome.conditionResult());
    if (!ok && !outcome.message().isEmpty()) {
      overrides.put("BlockReason", outcome.message());
      overrides.put("Message", outcome.message());
      overrides.put("RaidSystemMessage", outcome.message());
    }
    if (!ok || snapOut[0] == null || req.oidPlayer() <= 0L || req.oidPlayer() > Integer.MAX_VALUE
        || req.oidPlayer() == characterId) {
      return;
    }
    int targetCharId = (int) req.oidPlayer();
    if (!ACTIVE_SESSIONS.containsKey(targetCharId)) {
      log.info("[raid] invite target not in active raid sessions; raidSerial={} inviter={} target={}",
          snapOut[0].raidSerial(), characterId, targetCharId);
      return;
    }
    int classType = inviterOut[0] != null ? inviterOut[0].classType() : 1;
    int level = inviterOut[0] != null ? inviterOut[0].level() : lvlOut[0];
    String inviterName = inviterOut[0] != null && !inviterOut[0].playerName().isEmpty()
        ? inviterOut[0].playerName() : account;
    deliverToMemberAsync(targetCharId, encodeInviteJoinRaidRequester(
        snapOut[0], characterId, accountId, inviterName, classType, level));
  }

  private static void putRequesterOrInviterReply(
      Map<String, Object> overrides, boolean ok, int raidSerial, String playerName, long oidPlayer,
      long oidAccount, int classType, int level, String regionId, int currentStep) {
    overrides.put("RaidSerial", raidSerial);
    overrides.put("Result", ok ? 0 : 1);
    overrides.put("ConditionResult", 0);
    overrides.put("PlayerId", ok ? playerName : "");
    overrides.put("OidPlayer", ok ? oidPlayer : 0L);
    overrides.put("OidAccount", ok ? oidAccount : 0L);
    overrides.put("ClassType", ok ? classType : 0);
    overrides.put("Level", ok ? (long) level : 0L);
    overrides.put("VillageDps", 0L);
    overrides.put("IsOvercome", false);
    overrides.put("OverPower", 0L);
    overrides.put("RegionId", regionId);
    overrides.put("CurrentStep", (long) currentStep);
  }

  private static void handleAnswerJoinOpcode(
      P12WaveStateDao dao, int characterId, String account, int op, byte[] body,
      Map<String, Object> overrides) {
    RaidWire.JoinAnswerReq req = RaidWire.decodeJoinAnswer(body);
    RaidInstanceStore.MemberRow[] addedOut = new RaidInstanceStore.MemberRow[1];
    RaidInstanceStore.RaidSnapshot[] snapOut = new RaidInstanceStore.RaidSnapshot[1];
    int[] serialOut = {0};
    RaidActionResult outcome = !req.valid()
        ? RaidActionResult.fail(0, COND_INVALID_STATE, "Invalid join answer request")
        : dao.runAtomic(true, conn -> {
          if (!hasRaidTable(conn)) {
            return RaidActionResult.fail(0, COND_INVALID_STATE, "Raid table unavailable");
          }
          int raidSerial = req.raidSerial() > 0
              ? req.raidSerial() : RaidInstanceStore.findActiveRaid(conn, characterId);
          if (raidSerial <= 0) {
            return RaidActionResult.fail(0, COND_INVALID_STATE, "Active raid not found");
          }
          RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, raidSerial);
          if (detail == null || detail.leaderId() != characterId || !"RECRUITING".equals(detail.state()) || !detail.isRecruit() || SoloRaidDirector.normalizeRegionId(detail.regionId()) == null) {
            return RaidActionResult.fail(raidSerial, COND_INVALID_STATE, "Raid is not recruiting");
          }
          int targetId = (int) req.oidPlayer();
          RaidInstanceStore.RequesterRow requester = RaidInstanceStore.loadRequester(conn, raidSerial, targetId);
          String detailRegion = SoloRaidDirector.normalizeRegionId(detail.regionId());
          String reqRegion = requester != null ? SoloRaidDirector.normalizeRegionId(requester.regionId()) : null;
          if (requester == null || !detailRegion.equals(reqRegion)) {
            return RaidActionResult.fail(raidSerial, COND_INVALID_STATE, "Requester not found");
          }
          serialOut[0] = raidSerial;
          if (req.answerType() == 1) {
            if (RaidInstanceStore.findActiveRaid(conn, targetId) > 0
                || RaidInstanceStore.countMembers(conn, raidSerial) >= resolveMaxMembers(detail.regionId())) {
              return RaidActionResult.fail(raidSerial, COND_INVALID_STATE, "Target cannot join raid");
            }
            if (RaidInstanceStore.isLockedOut(conn, targetId, detail.regionId(), weekKey(Instant.now()))) {
              return RaidActionResult.fail(
                  raidSerial, COND_MEMBER_LOCKED_OUT, "Character already locked out this week");
            }
            RaidActionResult reqCheck = RaidInstanceStore.validateEntryRequirements(
                conn, targetId, detail.regionId(), EntryPolicy.STRICT);
            if (!reqCheck.success()) {
              return RaidActionResult.fail(raidSerial, reqCheck.conditionResult(), reqCheck.message());
            }
            long now = System.currentTimeMillis();
            RaidInstanceStore.insertMember(
                conn, raidSerial, targetId, requester.accountId(), requester.playerName(),
                requester.classType(), requester.level(), now);
            addedOut[0] = RaidInstanceStore.loadMember(conn, raidSerial, targetId);
            snapOut[0] = RaidInstanceStore.loadRaidSnapshot(conn, raidSerial);
          }
          RaidInstanceStore.deleteJoinRequester(conn, targetId, raidSerial, detail.regionId());
          if (req.answerType() == 1) {
            RaidInstanceStore.deleteAllInvitesForCharacter(conn, targetId);
          }
          return RaidActionResult.ok(raidSerial);
        });
    boolean ok = outcome.success();
    RaidInstanceStore.MemberRow m = addedOut[0];
    if (ok && m != null && snapOut[0] != null) {
      broadcastToMembers(snapOut[0].memberIds(), 0, encodeSetRaidInfo(snapOut[0]));
      emitEvent(RaidEventType.JOINED, serialOut[0], m.characterId(), m.characterId(), m.playerName());
    }
    overrides.put("Result", ok ? 0 : 1);
    if (!ok) {
      overrides.put("ConditionResult", outcome.conditionResult());
      if (!outcome.message().isEmpty()) {
        overrides.put("BlockReason", outcome.message());
        overrides.put("Message", outcome.message());
        overrides.put("RaidSystemMessage", outcome.message());
      }
    }
    overrides.put("AnswerType", req.valid() ? req.answerType() : 0);
    overrides.put("OidAccount", m != null ? m.accountId() : 0L);
    overrides.put("OidPlayer", m != null ? (long) m.characterId() : 0L);
    overrides.put("PlayerId", m != null ? m.playerName() : "");
    overrides.put("MemberState", m != null ? m.wireMemberState() : 0);
    overrides.put("LogoutTime", 0L);
    overrides.put("ClassType", m != null ? m.classType() : 0);
    overrides.put("Level", m != null ? (long) m.level() : 0L);
    overrides.put("VillageDps", 0L);
    overrides.put("IsJoinWaitingVillage", m != null && m.inWaitingVillage());
    overrides.put("IsOvercome", false);
    overrides.put("PartyType", m != null ? (long) m.partyIndex() : 0L);
    overrides.put("OverPower", 0L);
    overrides.put("IsPayment", false);
    overrides.put("AcceptedOidPlayer", m != null ? (long) m.characterId() : 0L);
    overrides.put("RaidSerial", ok ? serialOut[0] : 0);
    if (op == OP_ANSWER_REQUESTER) {
      overrides.put("AnswerPlayerId", account);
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

    record CreateRaidReq(boolean valid, String title, String regionId, boolean isRecruit) {}
    record ListQueryReq(boolean valid, String regionId, int page, int raidSerial) {}
    record ReadyStateReq(boolean valid, boolean explicit, boolean ready) {}
    record EditRaidReq(boolean valid, String title, boolean isRecruit) {}
    record TargetPlayerReq(boolean valid, long oidPlayer, int raidSerial) {}
    record SetPartyReq(boolean valid, long oidPlayer, int newPartyType) {}
    record JoinAnswerReq(boolean valid, int raidSerial, long oidPlayer, int answerType) {}
    record KickVoteReq(boolean valid, long oidPlayer, int voteResult) {}
    record SerialReq(boolean valid, int raidSerial) {}
    record LeaveReq(boolean valid, int raidSerial, boolean isDelay) {}
    record RegionReq(boolean valid, String regionId, int raidSerial) {}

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

    static CreateRaidReq decodeCreateRaid(byte[] body) {
      if (body == null || body.length == 0) {
        return new CreateRaidReq(true, "", "", true);
      }
      PacketReader reader = new PacketReader(body);
      String title = readWideStringSafe(reader);
      if (title == null) {
        return new CreateRaidReq(false, "", "", true);
      }
      String regionId = "";
      boolean isRecruit = true;
      if (reader.remaining() > 0) {
        regionId = readWideStringSafe(reader);
        if (regionId == null) {
          return new CreateRaidReq(false, "", "", true);
        }
      }
      if (reader.remaining() > 0) {
        if (reader.remaining() != 1) {
          return new CreateRaidReq(false, "", "", true);
        }
        int flag = reader.u8();
        if (flag > 1) {
          return new CreateRaidReq(false, "", "", true);
        }
        isRecruit = flag == 1;
      }
      return new CreateRaidReq(true, title, regionId, isRecruit);
    }

    static ListQueryReq decodeRaidListQuery(byte[] body) {
      if (body == null || body.length == 0) {
        return new ListQueryReq(true, "", 1, 0);
      }
      PacketReader reader = new PacketReader(body);
      if (reader.remaining() == 4) {
        return new ListQueryReq(true, "", Math.max(1, (int) reader.u32()), 0);
      }
      String regionId = readWideStringSafe(reader);
      if (regionId == null) {
        return new ListQueryReq(false, "", 1, 0);
      }
      int page = 1;
      if (reader.remaining() == 4) {
        page = Math.max(1, (int) reader.u32());
      } else if (reader.remaining() != 0) {
        return new ListQueryReq(false, "", 1, 0);
      }
      return new ListQueryReq(true, regionId, page, 0);
    }

    static ListQueryReq decodeJoinListQuery(byte[] body) {
      if (body == null || body.length == 0) {
        return new ListQueryReq(true, "", 1, 0);
      }
      PacketReader reader = new PacketReader(body);
      if (reader.remaining() < 4) {
        return new ListQueryReq(false, "", 1, 0);
      }
      int raidSerial = Math.max(0, (int) reader.u32());
      if (reader.remaining() == 4) {
        return new ListQueryReq(true, "", Math.max(1, (int) reader.u32()), raidSerial);
      }
      String regionId = "";
      int page = 1;
      if (reader.remaining() > 0) {
        regionId = readWideStringSafe(reader);
        if (regionId == null) {
          return new ListQueryReq(false, "", 1, 0);
        }
      }
      if (reader.remaining() == 4) {
        page = Math.max(1, (int) reader.u32());
      } else if (reader.remaining() != 0) {
        return new ListQueryReq(false, "", 1, 0);
      }
      return new ListQueryReq(true, regionId, page, raidSerial);
    }

    static ReadyStateReq decodeReadyState(byte[] body) {
      if (body == null || body.length == 0) {
        return new ReadyStateReq(true, false, false);
      }
      PacketReader reader = new PacketReader(body);
      if (reader.remaining() == 1) {
        int raw = reader.u8();
        return raw <= 1 ? new ReadyStateReq(true, true, raw == 1) : new ReadyStateReq(false, false, false);
      }
      if (reader.remaining() == 4) {
        return new ReadyStateReq(true, true, reader.u32() != 0L);
      }
      return new ReadyStateReq(false, false, false);
    }

    static EditRaidReq decodeEditRaid(byte[] body) {
      if (body == null || body.length == 0) {
        return new EditRaidReq(false, "", false);
      }
      PacketReader reader = new PacketReader(body);
      String title = readWideStringSafe(reader);
      if (title == null || title.isBlank() || reader.remaining() != 1) {
        return new EditRaidReq(false, "", false);
      }
      int flag = reader.u8();
      return flag <= 1 ? new EditRaidReq(true, title, flag == 1) : new EditRaidReq(false, "", false);
    }

    static TargetPlayerReq decodeTargetPlayer(byte[] body) {
      if (body == null || (body.length != 8 && body.length != 12)) {
        return new TargetPlayerReq(false, 0L, 0);
      }
      PacketReader reader = new PacketReader(body);
      long oidPlayer = reader.u64();
      int raidSerial = reader.remaining() == 4 ? (int) reader.u32() : 0;
      return oidPlayer > 0L
          ? new TargetPlayerReq(true, oidPlayer, Math.max(0, raidSerial))
          : new TargetPlayerReq(false, 0L, 0);
    }

    static SetPartyReq decodeSetParty(byte[] body) {
      if (body == null || body.length != 12) {
        return new SetPartyReq(false, 0L, 0);
      }
      PacketReader reader = new PacketReader(body);
      long oidPlayer = reader.u64();
      int party = (int) reader.u32();
      return oidPlayer > 0L && party >= 0 && party <= 3
          ? new SetPartyReq(true, oidPlayer, party)
          : new SetPartyReq(false, 0L, 0);
    }

    static JoinAnswerReq decodeJoinAnswer(byte[] body) {
      if (body == null) {
        return new JoinAnswerReq(false, 0, 0L, 0);
      }
      if (body.length == 12) {
        PacketReader reader = new PacketReader(body);
        long oidPlayer = reader.u64();
        int answerType = (int) reader.u32();
        return oidPlayer > 0L && (answerType == 0 || answerType == 1)
            ? new JoinAnswerReq(true, 0, oidPlayer, answerType)
            : new JoinAnswerReq(false, 0, 0L, 0);
      }
      if (body.length != 16) {
        return new JoinAnswerReq(false, 0, 0L, 0);
      }
      PacketReader reader = new PacketReader(body);
      int raidSerial = (int) reader.u32();
      long oidPlayer = reader.u64();
      int answerType = (int) reader.u32();
      return raidSerial > 0 && oidPlayer > 0L && (answerType == 0 || answerType == 1)
          ? new JoinAnswerReq(true, raidSerial, oidPlayer, answerType)
          : new JoinAnswerReq(false, 0, 0L, 0);
    }

    static KickVoteReq decodeKickVote(byte[] body) {
      if (body == null || body.length != 12) {
        return new KickVoteReq(false, 0L, 0);
      }
      PacketReader reader = new PacketReader(body);
      long oidPlayer = reader.u64();
      int vote = (int) reader.u32();
      return oidPlayer > 0L && (vote == 0 || vote == 1)
          ? new KickVoteReq(true, oidPlayer, vote)
          : new KickVoteReq(false, 0L, 0);
    }

    static SerialReq decodeOptionalSerial(byte[] body) {
      if (body == null || body.length == 0) {
        return new SerialReq(true, 0);
      }
      if (body.length != 4) {
        return new SerialReq(false, 0);
      }
      int serial = (int) new PacketReader(body).u32();
      return serial > 0 ? new SerialReq(true, serial) : new SerialReq(false, 0);
    }

    static SerialReq decodeRequiredSerial(byte[] body) {
      if (body == null || body.length != 4) {
        return new SerialReq(false, 0);
      }
      int serial = (int) new PacketReader(body).u32();
      return serial > 0 ? new SerialReq(true, serial) : new SerialReq(false, 0);
    }

    static LeaveReq decodeLeave(byte[] body) {
      if (body == null || body.length == 0) {
        return new LeaveReq(true, 0, false);
      }
      PacketReader reader = new PacketReader(body);
      if (body.length == 1) {
        int d = reader.u8();
        return d <= 1 ? new LeaveReq(true, 0, d == 1) : new LeaveReq(false, 0, false);
      }
      if (body.length == 4) {
        int serial = (int) reader.u32();
        return serial > 0 ? new LeaveReq(true, serial, false) : new LeaveReq(false, 0, false);
      }
      if (body.length == 5) {
        int serial = (int) reader.u32();
        int d = reader.u8();
        return serial > 0 && d <= 1 ? new LeaveReq(true, serial, d == 1) : new LeaveReq(false, 0, false);
      }
      return new LeaveReq(false, 0, false);
    }

    static RegionReq decodeRequiredRegion(byte[] body) {
      if (body == null || body.length == 0) {
        return new RegionReq(false, "", 0);
      }
      PacketReader reader = new PacketReader(body);
      String region = readWideStringSafe(reader);
      if (region == null || region.isBlank()) {
        return new RegionReq(false, "", 0);
      }
      int serial = 0;
      if (reader.remaining() == 4) {
        serial = Math.max(0, (int) reader.u32());
      } else if (reader.remaining() != 0) {
        return new RegionReq(false, "", 0);
      }
      return new RegionReq(true, region, serial);
    }

    static RegionReq decodeOptionalRegion(byte[] body) {
      if (body == null || body.length == 0) {
        return new RegionReq(true, "", 0);
      }
      if (body.length == 4) {
        return new RegionReq(true, "", Math.max(0, (int) new PacketReader(body).u32()));
      }
      PacketReader reader = new PacketReader(body);
      String region = readWideStringSafe(reader);
      return region != null && reader.remaining() == 0
          ? new RegionReq(true, region, 0)
          : new RegionReq(false, "", 0);
    }

    static int raidStateCode(String state) {
      if (state == null) {
        return 0;
      }
      return switch (state) {
        case "IN_PROGRESS" -> 1;
        case "CLEARED" -> 2;
        case "FAILED" -> 3;
        case "DISBANDED" -> 4;
        default -> 0;
      };
    }

    static ContainerPayload encodeRaidListInfo(List<RaidInstanceStore.RaidDetail> raids) {
      List<byte[]> items = new ArrayList<>(raids.size());
      for (RaidInstanceStore.RaidDetail r : raids) {
        PacketWriter w = new PacketWriter();
        w.u32(r.raidSerial())
            .bytes(RoleListBuilder.wstr(r.title()))
            .bytes(RoleListBuilder.wstr(r.regionId()))
            .u64(r.leaderAccountId())
            .u32(raidStateCode(r.state()))
            .u32(r.currentPhase())
            .u32(r.maxPhases())
            .u32(r.memberCount())
            .u8(r.isRecruit() ? 1 : 0);
        items.add(w.toByteArray());
      }
      return ContainerPayload.arrayOf(items, RAID_LIST_ELEM_TYPE16);
    }

    static ContainerPayload encodeMembers(List<RaidInstanceStore.MemberRow> members) {
      List<byte[]> items = new ArrayList<>(members.size());
      for (RaidInstanceStore.MemberRow m : members) {
        PacketWriter w = new PacketWriter();
        w.u64(m.accountId())
            .u64(m.characterId())
            .bytes(RoleListBuilder.wstr(m.playerName()))
            .u32(m.wireMemberState())
            .u16(LOGOUT_TIME_TAG16)
            .u16(DATETIME_TYPE_TAG16)
            .u64(toDotNetTicks(m.logoutTimeMs()))
            .u32(m.classType())
            .u32(m.level())
            .u64(Math.max(0L, m.villageDps()))
            .u8(m.inWaitingVillage() ? 1 : 0)
            .u8(0)
            .u32(m.partyIndex())
            .u32(Math.max(0, m.overPower()))
            .u8(0);
        items.add(w.toByteArray());
      }
      return ContainerPayload.arrayOf(items, MEMBER_ELEM_TYPE16);
    }

    static ContainerPayload encodeRequesters(List<RaidInstanceStore.RequesterRow> requesters) {
      List<byte[]> items = new ArrayList<>(requesters.size());
      for (RaidInstanceStore.RequesterRow r : requesters) {
        PacketWriter w = new PacketWriter();
        w.bytes(RoleListBuilder.wstr(r.playerName()))
            .u64(r.characterId())
            .u64(r.accountId())
            .u32(r.classType())
            .u32(r.level())
            .u64(0L)
            .u8(0)
            .u32(0)
            .bytes(RoleListBuilder.wstr(r.regionId()))
            .u32(1);
        items.add(w.toByteArray());
      }
      return ContainerPayload.arrayOf(items, REQUESTER_ELEM_TYPE16);
    }

    static ContainerPayload encodeStageStates(
        int raidSerial, int currentPhase, int maxPhases, int progressPoint) {
      return encodeStageStates(raidSerial, currentPhase, maxPhases, progressPoint, "IN_PROGRESS", List.of());
    }

    static ContainerPayload encodeStageStates(
        int raidSerial, int currentPhase, int maxPhases, int progressPoint,
        String raidState, List<RaidInstanceStore.StageStateRecord> stageRows) {
      int phases = Math.max(0, maxPhases);
      Map<Integer, RaidInstanceStore.StageStateRecord> byPhase = indexStageRows(stageRows);
      List<byte[]> items = new ArrayList<>(phases);
      for (int stage = 1; stage <= phases; stage++) {
        RaidInstanceStore.StageStateRecord row = byPhase.get(stage);
        int state = resolveStageWireState(stage, currentPhase, raidState, row);
        int progress = resolveStageProgress(stage, currentPhase, progressPoint, row);
        PacketWriter w = new PacketWriter();
        w.u32(raidSerial).u32(stage).u32(state).u32(progress);
        items.add(w.toByteArray());
      }
      return ContainerPayload.arrayOf(items, STAGE_STATE_ELEM_TYPE16);
    }

    static ContainerPayload encodeStageInfosMap(int currentPhase, int maxPhases, int progressPoint) {
      return encodeStageInfosMap(currentPhase, maxPhases, progressPoint, "IN_PROGRESS", List.of());
    }

    static ContainerPayload encodeStageInfosMap(
        int currentPhase, int maxPhases, int progressPoint,
        String raidState, List<RaidInstanceStore.StageStateRecord> stageRows) {
      int phases = Math.max(0, maxPhases);
      Map<Integer, RaidInstanceStore.StageStateRecord> byPhase = indexStageRows(stageRows);
      List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(phases);
      for (int stage = 1; stage <= phases; stage++) {
        RaidInstanceStore.StageStateRecord row = byPhase.get(stage);
        int state = resolveStageWireState(stage, currentPhase, raidState, row);
        int progress = resolveStageProgress(stage, currentPhase, progressPoint, row);
        byte[] key = new PacketWriter().u32(stage).toByteArray();
        byte[] val = new PacketWriter().u32(state).u32(progress).toByteArray();
        entries.add(Map.entry(key, val));
      }
      return ContainerPayload.mapOf(entries, 0, STAGE_INFO_VAL_TYPE16);
    }

    private static Map<Integer, RaidInstanceStore.StageStateRecord> indexStageRows(
        List<RaidInstanceStore.StageStateRecord> stageRows) {
      if (stageRows == null || stageRows.isEmpty()) {
        return Map.of();
      }
      Map<Integer, RaidInstanceStore.StageStateRecord> byPhase = new LinkedHashMap<>();
      for (RaidInstanceStore.StageStateRecord row : stageRows) {
        if (row != null && row.phaseNumber() > 0) {
          byPhase.put(row.phaseNumber(), row);
        }
      }
      return byPhase;
    }

    private static int resolveStageWireState(
        int stage, int currentPhase, String raidState, RaidInstanceStore.StageStateRecord row) {
      boolean cleared = "CLEARED".equals(raidState);
      if (row != null) {
        return cleared ? Math.max(2, row.stageState()) : row.stageState();
      }
      if (stage < currentPhase) {
        return 2;
      }
      if (stage == currentPhase && currentPhase > 0) {
        return cleared ? 2 : 1;
      }
      return 0;
    }

    private static int resolveStageProgress(
        int stage, int currentPhase, int progressPoint, RaidInstanceStore.StageStateRecord row) {
      if (row != null) {
        return Math.max(0, row.progressPoint());
      }
      return stage <= currentPhase ? Math.max(0, progressPoint) : 0;
    }

    static ContainerPayload encodeTimeoutMembers(List<Integer> memberIds) {
      List<byte[]> items = new ArrayList<>(memberIds.size());
      for (int id : memberIds) {
        items.add(new PacketWriter().u64(id).toByteArray());
      }
      return ContainerPayload.arrayOf(items, 0);
    }
  }

  public static void onDisconnect(P12WaveStateDao dao, int characterId) {
    if (characterId > 0) {
      ACTIVE_SESSIONS.remove(characterId);
    }
    if (dao == null || characterId <= 0) {
      return;
    }
    List<DisconnectEvent> events = dao.runAtomic(true, conn -> onDisconnectAtomic(conn, characterId));
    for (DisconnectEvent ev : events) {
      Packet leavePkt = encodeLeaveRaid(
          ev.raidSerial(), characterId, ev.leavingAccount(),
          ev.newLeaderAccountId(), ev.isDelay(), ev.logoutTime());
      String state = ev.snapshot().state();
      if (!"DISBANDED".equals(state) && !"FAILED".equals(state)) {
        broadcastToMembers(ev.snapshot().memberIds(), characterId, leavePkt, encodeSetRaidInfo(ev.snapshot()));
      } else {
        broadcastToMembers(ev.snapshot().memberIds(), characterId, leavePkt);
      }
    }
  }

  private static List<DisconnectEvent> onDisconnectAtomic(Connection conn, int characterId)
      throws SQLException {
    if (!hasRaidTable(conn)) {
      return List.of();
    }
    if (PvpMatchService.hasTable(conn, "raid_join_requester")) {
      RaidInstanceStore.deleteJoinRequester(conn, characterId);
    }
    RaidInstanceStore.deleteAllInvitesForCharacter(conn, characterId);
    if (!PvpMatchService.hasTable(conn, "raid_member")) {
      return List.of();
    }
    List<Integer> activeRaids = RaidInstanceStore.findActiveRaids(conn, characterId);
    if (activeRaids.isEmpty()) {
      return List.of();
    }
    long now = System.currentTimeMillis();
    List<DisconnectEvent> events = new ArrayList<>(activeRaids.size());
    for (int raidSerial : activeRaids) {
      DisconnectEvent ev = onDisconnectRaidAtomic(conn, raidSerial, characterId, now);
      if (ev != null) {
        events.add(ev);
      }
    }
    return events;
  }

  private static DisconnectEvent onDisconnectRaidAtomic(
      Connection conn, int raidSerial, int characterId, long now) throws SQLException {
    RaidInstanceStore.RaidStateInfo info = RaidInstanceStore.loadRaidStateInfo(conn, raidSerial);
    if (info == null) {
      return null;
    }
    boolean recruitOrFailed = "RECRUITING".equals(info.state()) || "FAILED".equals(info.state());
    boolean inProgress = "IN_PROGRESS".equals(info.state());
    if (!recruitOrFailed && !inProgress) {
      return null;
    }
    RaidInstanceStore.MemberProfile leaving =
        RaidInstanceStore.loadMemberProfile(conn, raidSerial, characterId);
    String leavingAccount = leaving != null && leaving.playerName() != null ? leaving.playerName() : "";
    if (inProgress) {
      RaidInstanceStore.MemberDetail member =
          RaidInstanceStore.loadMemberDetail(conn, raidSerial, characterId);
      if (member == null || member.isDelayed()) {
        return null;
      }
      if (!RaidInstanceStore.markMemberDelayed(conn, raidSerial, characterId, now)) {
        return null;
      }
      RaidInstanceStore.RaidSnapshot snap = RaidInstanceStore.loadRaidSnapshot(conn, raidSerial);
      if (snap == null || snap.memberIds().isEmpty()) {
        return null;
      }
      return new DisconnectEvent(raidSerial, leavingAccount, 0L, true, toDotNetTicks(now), snap);
    }
    RaidInstanceStore.removeMember(conn, raidSerial, characterId);
    RaidInstanceStore.pruneKickVoteOnMemberExit(conn, raidSerial, characterId);
    RaidInstanceStore.NextLeader next = RaidInstanceStore.findNextOnlineMember(conn, raidSerial);
    long newLeaderAccountId = 0L;
    if (next == null) {
      RaidInstanceStore.disbandRaid(conn, raidSerial, now);
    } else if (info.leaderId() == characterId) {
      RaidInstanceStore.transferLeader(conn, raidSerial, next, now);
      newLeaderAccountId = next.accountId();
    }
    RaidInstanceStore.RaidSnapshot snap = RaidInstanceStore.loadRaidSnapshot(conn, raidSerial);
    if (snap == null || snap.memberIds().isEmpty()) {
      return null;
    }
    return new DisconnectEvent(raidSerial, leavingAccount, newLeaderAccountId, false, 0L, snap);
  }

  private static int resolveMaxMembers(String regionId) {
    SoloRaidDirector.RegionMetadata meta = SoloRaidDirector.resolveRegionMetadata(regionId);
    return Math.max(1, Math.min(MAX_RAID_MEMBERS, meta.maxMembers()));
  }

  private static int findActiveRaidReadOnly(P12WaveStateDao dao, int characterId) {
    try (Connection conn = dao.database().open()) {
      if (!hasRaidTable(conn) || !PvpMatchService.hasTable(conn, "raid_member")) {
        return 0;
      }
      return RaidInstanceStore.findActiveRaid(conn, characterId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to inspect active raid", failure);
    }
  }

  private static int readTargetId(byte[] body) {
    if (body == null || body.length < 4) {
      return 0;
    }
    PacketReader r = new PacketReader(body);
    return body.length >= 8 ? (int) r.u64() : (int) r.u32();
  }

  private static int[] readTargetAndFlag(byte[] body) {
    if (body == null || body.length < 8) {
      return new int[] {0, -1};
    }
    PacketReader r = new PacketReader(body);
    int target = body.length >= 12 ? (int) r.u64() : (int) r.u32();
    int flag = (int) r.u32();
    return new int[] {target, flag};
  }

  private static String readSecondWideString(byte[] body) {
    if (body == null || body.length < 4) {
      return "";
    }
    Object[] first = RoleListBuilder.readWstr(body, 0);
    int next = first[1] instanceof Integer off ? off : body.length;
    return PvpPacketHandler.tryReadWideString(body, next);
  }

  private static int readTrailingIntAfterWstr(byte[] body, int fallback) {
    if (body == null || body.length < 2) {
      return fallback;
    }
    Object[] first = RoleListBuilder.readWstr(body, 0);
    int next = first[1] instanceof Integer off ? off : body.length;
    return body.length >= next + 4 ? (int) new PacketReader(body, next).u32() : fallback;
  }

  private static boolean readTrailingBoolAfterWstr(byte[] body, boolean fallback) {
    if (body == null || body.length < 2) {
      return fallback;
    }
    Object[] first = RoleListBuilder.readWstr(body, 0);
    int next = first[1] instanceof Integer off ? off : body.length;
    return body.length >= next + 1 ? body[next] != 0 : fallback;
  }

  private static Set<Integer> parseVoterIds(String raw) {
    Set<Integer> ids = new LinkedHashSet<>();
    if (raw == null || raw.isBlank()) {
      return ids;
    }
    for (String part : raw.split(",")) {
      String trimmed = part.trim();
      if (!trimmed.isEmpty()) {
        ids.add(Integer.parseInt(trimmed));
      }
    }
    return ids;
  }

  private static String joinVoterIds(Set<Integer> ids) {
    return ids.stream().map(String::valueOf).collect(Collectors.joining(","));
  }

  private static P12BinaryWireCodec.ContainerPayload encodeRequestersPayload(
      List<P12RaidQueries.JoinRequesterEntry> items) {
    List<byte[]> encoded = new ArrayList<>(items.size());
    for (var req : items) {
      PacketWriter w = new PacketWriter();
      w.bytes(RoleListBuilder.wstr(req.playerName()));
      w.u64(req.characterId());
      w.u64(req.accountId());
      w.u32(req.classType());
      w.u32(req.level());
      w.bytes(RoleListBuilder.wstr(req.regionId()));
      encoded.add(w.toByteArray());
    }
    return P12BinaryWireCodec.ContainerPayload.arrayOf(encoded, 0);
  }

  private static P12BinaryWireCodec.ContainerPayload encodeMembersPayload(
      List<RaidInstanceStore.MemberDetail> members) {
    List<byte[]> encoded = new ArrayList<>(members.size());
    for (var m : members) {
      PacketWriter w = new PacketWriter();
      w.u64(m.accountId());
      w.u64(m.characterId());
      w.bytes(RoleListBuilder.wstr(m.playerName()));
      w.u32(m.memberState());
      w.u32(m.classType());
      w.u32(m.level());
      w.u64(m.villageDps());
      w.u32(m.partyIndex());
      w.u32(m.overPower());
      w.u8(m.isReady() ? 1 : 0);
      w.u8(m.inWaitingVillage() ? 1 : 0);
      encoded.add(w.toByteArray());
    }
    return P12BinaryWireCodec.ContainerPayload.arrayOf(encoded, 0);
  }

  private static P12BinaryWireCodec.ContainerPayload encodeStageStatesPayload(
      List<StageEntry> stages) {
    List<byte[]> encoded = new ArrayList<>(stages.size());
    for (var s : stages) {
      PacketWriter w = new PacketWriter();
      w.u32(s.phaseNumber());
      w.bytes(RoleListBuilder.wstr(s.stageId()));
      w.u32(s.stageState());
      w.u32(s.progressPoint());
      w.u64(s.updatedAtMs());
      encoded.add(w.toByteArray());
    }
    return P12BinaryWireCodec.ContainerPayload.arrayOf(encoded, 0);
  }
}
