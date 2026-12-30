// 【模块职责】基于 SQLite 管理团队副本组建、阶段推进、每周通关锁定与 Boss 真实战利品分配。
// 【上游入口与下游输出】P12SocialService 与 P12RaidQueries 按 28 个 RaidSystem opcode 委派至此。
// 【线程模型与不变量】所有变更走 runAtomic；只读列表绝不创建表，也不返回硬编码假成员或假等级。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更锁定周期或分赃规则后运行 PhaseEPvpRaidRegression。
package org.jfzr.pvp;

import io.netty.channel.Channel;
import io.netty.channel.EventLoop;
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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.net.WriteBatchScope;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;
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

  public static final int S2C_SET_RAID_INFO = 1074;
  public static final int S2C_RAID_FAIL = 10862;
  public static final int S2C_INVITE_JOIN_RAID_REQUESTER = 13710;
  public static final int S2C_CHANGE_RAID_READY_STATE = 21479;
  public static final int S2C_START_RAID = 27799;
  public static final int S2C_UPDATE_ALL_RAID_STAGE_STATE = 64411;
  public static final int S2C_LEAVE_RAID = 64893;

  private static final Logger log = LoggerFactory.getLogger(RaidInstanceService.class);
  private static final ConcurrentHashMap<Integer, Session> ACTIVE_SESSIONS = new ConcurrentHashMap<>();

  private RaidInstanceService() {}

  private record JoinResult(boolean ok, boolean newlyJoined, RaidInstanceStore.RaidSnapshot snapshot) {}

  private record AdvanceResult(int nextPhase, List<Integer> memberIds) {}

  private record MemberEditOutcome(
      int raidSerial, boolean applied, long newLeaderAccountId,
      RaidInstanceStore.RaidSnapshot snapshot) {}

  private record LifecycleOutcome(boolean ok, RaidInstanceStore.RaidSnapshot snapshot) {}

  private record DisconnectEvent(
      int raidSerial, String leavingAccount, long newLeaderAccountId, long logoutTime,
      RaidInstanceStore.RaidSnapshot snapshot) {}

  private record InviteContext(
      RaidInstanceStore.RaidSnapshot snapshot, RaidInstanceStore.MemberProfile inviter) {}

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

  private static int raidStateCode(String state) {
    if (state == null) {
      return 0;
    }
    return switch (state) {
      case "RECRUITING" -> 1;
      case "IN_PROGRESS" -> 2;
      case "CLEARED" -> 3;
      case "FAILED" -> 4;
      case "DISBANDED" -> 5;
      default -> 0;
    };
  }

  private static Packet encodeSetRaidInfo(RaidInstanceStore.RaidSnapshot snap) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("Serial", snap.raidSerial());
    fields.put("LeaderOidAccount", snap.leaderAccountId());
    fields.put("Title", snap.title() == null ? "" : snap.title());
    fields.put("RaidState", raidStateCode(snap.state()));
    fields.put("RegionId", snap.regionId() == null ? "" : snap.regionId());
    fields.put("WaitingVillageId", "");
    fields.put("IsRecruit", snap.isRecruit());
    fields.put("StepNumber", snap.currentPhase());
    fields.put("ClearLimitTime", 0L);
    fields.put("ProgressPoint", snap.progressPoint());
    return P12BinaryWireCodec.encodeS2c(S2C_SET_RAID_INFO, fields);
  }

  private static Packet encodeChangeRaidReadyState(int actorCharId, boolean ready) {
    return P12BinaryWireCodec.encodeS2c(S2C_CHANGE_RAID_READY_STATE, Map.of(
        "Result", 0,
        "MemberState", ready ? 1 : 0,
        "OidPlayer", (long) actorCharId));
  }

  private static Packet encodeStartRaid() {
    return P12BinaryWireCodec.encodeS2c(S2C_START_RAID, Map.of(
        "Result", 0,
        "ClearLimitTime", 0L));
  }

  private static Packet encodeLeaveRaid(
      int raidSerial, int leavingCharId, String account, long newLeaderAccountId,
      boolean isDelay, long logoutTime) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("Result", 0);
    fields.put("RaidSerial", raidSerial);
    fields.put("OidPlayer", (long) leavingCharId);
    fields.put("AccountId", account == null ? "" : account);
    fields.put("ChangeLeaderOidAccount", newLeaderAccountId);
    fields.put("IsDelay", isDelay);
    fields.put("LogoutTime", logoutTime);
    return P12BinaryWireCodec.encodeS2c(S2C_LEAVE_RAID, fields);
  }

  private static Packet encodeRaidFail() {
    return P12BinaryWireCodec.encodeS2c(S2C_RAID_FAIL, Map.of("IsSuccess", true));
  }

  private static Packet encodeUpdateAllRaidStageState(long now) {
    return P12BinaryWireCodec.encodeS2c(S2C_UPDATE_ALL_RAID_STAGE_STATE, Map.of(
        "StageStateStartTime", now));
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

  public record RaidSummary(
      int raidSerial, String title, String regionId, int leaderId,
      String state, int currentPhase, int maxPhases, int memberCount) {}

  public record RaidLootGrant(int characterId, long goldReward, long diaReward, String itemId) {}

  public record RaidClearOutcome(
      int raidSerial, String regionId, String weekKey, List<RaidLootGrant> grants,
      List<Integer> lockedOutMembers) {}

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
    if (dao == null || leaderId <= 0 || regionId == null || regionId.isBlank()) {
      return 0;
    }
    String safeTitle = title == null || title.isBlank() ? regionId + "-Raid" : title;
    int phases = Math.max(1, maxPhases);
    return dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      if (RaidInstanceStore.findActiveRaid(conn, leaderId) > 0
          || RaidInstanceStore.isLockedOut(conn, leaderId, regionId, weekKey(Instant.now()))) {
        return 0;
      }
      long now = System.currentTimeMillis();
      String sql = "INSERT INTO raid_instance(title,region_id,leader_id,leader_account_id,"
          + "state,current_phase,max_phases,is_recruit,progress_point,created_at,updated_at) "
          + "VALUES(?,?,?,?,'RECRUITING',0,?,1,0,?,?)";
      int serial = 0;
      try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
        ps.setString(1, safeTitle);
        ps.setString(2, regionId);
        ps.setInt(3, leaderId);
        ps.setLong(4, leaderAccountId);
        ps.setInt(5, phases);
        ps.setLong(6, now);
        ps.setLong(7, now);
        ps.executeUpdate();
        try (ResultSet keys = ps.getGeneratedKeys()) {
          serial = keys.next() ? keys.getInt(1) : 0;
        }
      }
      int lvl = RaidInstanceStore.loadMemberLevel(conn, leaderId);
      RaidInstanceStore.insertMember(conn, serial, leaderId, leaderAccountId, leaderName, 1, lvl, now);
      return serial;
    });
  }

  public static boolean joinRaid(
      P12WaveStateDao dao, int raidSerial, int characterId, long accountId,
      String playerName, int classType, String weekKey) {
    if (dao == null || raidSerial <= 0 || characterId <= 0) {
      return false;
    }
    JoinResult result = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      String region = RaidInstanceStore.loadRecruitingRegion(conn, raidSerial);
      if (region.isEmpty() || RaidInstanceStore.isLockedOut(conn, characterId, region, weekKey)) {
        return new JoinResult(false, false, null);
      }
      if (RaidInstanceStore.isMember(conn, raidSerial, characterId)) {
        return new JoinResult(true, false, null);
      }
      if (RaidInstanceStore.findActiveRaid(conn, characterId) > 0) {
        return new JoinResult(false, false, null);
      }
      if (RaidInstanceStore.countMembers(conn, raidSerial) >= MAX_RAID_MEMBERS) {
        return new JoinResult(false, false, null);
      }
      int lvl = RaidInstanceStore.loadMemberLevel(conn, characterId);
      long now = System.currentTimeMillis();
      RaidInstanceStore.insertMember(conn, raidSerial, characterId, accountId, playerName, classType, lvl, now);
      return new JoinResult(true, true, RaidInstanceStore.loadRaidSnapshot(conn, raidSerial));
    });
    if (result.newlyJoined() && result.snapshot() != null) {
      broadcastToMembers(
          result.snapshot().memberIds(), characterId, encodeSetRaidInfo(result.snapshot()));
    }
    return result.ok();
  }

  public static boolean startRaid(
      P12WaveStateDao dao, int raidSerial, int actorId, String weekKey) {
    if (dao == null || raidSerial <= 0 || actorId <= 0) {
      return false;
    }
    RaidInstanceStore.RaidSnapshot snapshot = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      if (!RaidInstanceStore.startRaid(conn, raidSerial, actorId, weekKey, System.currentTimeMillis())) {
        return null;
      }
      return RaidInstanceStore.loadRaidSnapshot(conn, raidSerial);
    });
    if (snapshot == null) {
      return false;
    }
    broadcastToMembers(
        snapshot.memberIds(), actorId, encodeStartRaid(), encodeSetRaidInfo(snapshot));
    return true;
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

  public static int advancePhase(P12WaveStateDao dao, int raidSerial, int progressDelta) {
    if (dao == null || raidSerial <= 0) {
      return -1;
    }
    AdvanceResult result = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      int current = 0;
      int max = 0;
      String state = "";
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT current_phase, max_phases, state FROM raid_instance WHERE raid_serial=?")) {
        ps.setInt(1, raidSerial);
        try (ResultSet rs = ps.executeQuery()) {
          if (!rs.next()) {
            return new AdvanceResult(-1, List.of());
          }
          current = rs.getInt(1);
          max = rs.getInt(2);
          state = rs.getString(3);
        }
      }
      if (!"IN_PROGRESS".equals(state)) {
        return new AdvanceResult(-1, List.of());
      }
      int next = current < max ? current + 1 : max;
      try (PreparedStatement up = conn.prepareStatement(
          "UPDATE raid_instance SET current_phase=?, progress_point=progress_point+?, "
              + "updated_at=? WHERE raid_serial=?")) {
        up.setInt(1, next);
        up.setInt(2, Math.max(0, progressDelta));
        up.setLong(3, System.currentTimeMillis());
        up.setInt(4, raidSerial);
        up.executeUpdate();
      }
      return new AdvanceResult(next, RaidInstanceStore.loadMemberIds(conn, raidSerial));
    });
    if (result.nextPhase() >= 0 && !result.memberIds().isEmpty()) {
      broadcastToMembers(
          result.memberIds(), 0, encodeUpdateAllRaidStageState(System.currentTimeMillis()));
    }
    return result.nextPhase();
  }

  public static RaidClearOutcome completeRaidClear(
      P12WaveStateDao dao, int raidSerial, String weekKey,
      long goldPool, long diaPool, String bossItemId) {
    if (dao == null || raidSerial <= 0 || goldPool < 0L || diaPool < 0L) {
      throw new BusinessRejectionException("Invalid raid clear parameters");
    }
    return dao.runAtomic(true,
        conn -> completeClearAtomic(conn, raidSerial, weekKey, goldPool, diaPool, bossItemId));
  }

  private static RaidClearOutcome completeClearAtomic(
      Connection conn, int raidSerial, String weekKey,
      long goldPool, long diaPool, String bossItemId) throws SQLException {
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
    if (!"IN_PROGRESS".equals(state)) {
      throw new BusinessRejectionException("Raid cannot settle while " + state + ": " + raidSerial);
    }
    if (currentPhase < maxPhases) {
      throw new BusinessRejectionException(
          "Raid phases incomplete (" + currentPhase + "/" + maxPhases + "): " + raidSerial);
    }
    return distributeLootAndLock(conn, raidSerial, region, weekKey, goldPool, diaPool, bossItemId);
  }

  private static RaidClearOutcome distributeLootAndLock(
      Connection conn, int raidSerial, String region, String weekKey,
      long goldPool, long diaPool, String bossItemId) throws SQLException {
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
    int count = eligible.size();
    for (int i = 0; i < count; i++) {
      int id = eligible.get(i);
      long gold = (goldPool / count) + (i < (goldPool % count) ? 1L : 0L);
      long dia = (diaPool / count) + (i < (diaPool % count) ? 1L : 0L);
      RaidInstanceStore.upsertLockout(conn, id, region, weekKey, raidSerial, now);
      RaidInstanceStore.insertLoot(conn, raidSerial, region, weekKey, id, gold, dia, bossItemId, now);
      PvpMatchStore.creditWalletIfPresent(conn, id, gold, dia);
      grants.add(new RaidLootGrant(id, gold, dia, bossItemId == null ? "" : bossItemId));
    }
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE raid_instance SET state='CLEARED', current_phase=max_phases, updated_at=? "
            + "WHERE raid_serial=?")) {
      up.setLong(1, now);
      up.setInt(2, raidSerial);
      up.executeUpdate();
    }
    return new RaidClearOutcome(raidSerial, region, weekKey, grants, locked);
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
    if (dao == null || characterId <= 0 || regionId == null || regionId.isBlank()) {
      return false;
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "raid_weekly_lockout")) {
        return false;
      }
      return RaidInstanceStore.isLockedOut(conn, characterId, regionId, weekKey);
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
    return true;
  }

  public static void handlePacket(
      P12WaveStateDao dao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides) {
    if (dao == null || packet == null || overrides == null) {
      return;
    }
    registerActiveSession(characterId, session);
    int op = packet.opcode();
    String account = session != null && session.account() != null ? session.account() : "";
    long accountId = session != null && session.accountId() > 0L
        ? session.accountId()
        : Math.max(0L, characterId);
    if (op == OP_REQ_RAID_LIST || op == OP_REQ_JOIN_LIST || op == OP_REG_JOIN_LIST) {
      List<RaidSummary> raids = listRaidsReadOnly(dao, 50);
      overrides.put("IsSuccess", true);
      overrides.put("CurrentPage", 1L);
      overrides.put("TotalPage", raids.isEmpty() ? 0 : 1);
      return;
    }
    if (op == OP_CREATE_RAID) {
      String title = PvpPacketHandler.tryReadWideString(packet.body(), 0);
      int serial = createRaid(dao, characterId, accountId, account, title, "DEFAULT_RAID", 3);
      overrides.put("RaidSerial", serial);
      overrides.put("Result", serial > 0 ? 0 : 1);
      overrides.put("ConditionResult", 0);
      return;
    }
    if (op == OP_REQ_JOIN_RAID && packet.bodyLength() >= 4) {
      int raidSerial = (int) new PacketReader(packet.body()).u32();
      boolean joined = joinRaid(dao, raidSerial, characterId, accountId, account, 1, weekKey(Instant.now()));
      overrides.put("RaidSerial", joined ? raidSerial : 0);
      overrides.put("ConditionResult", 0);
      overrides.put("PlayerId", account);
      overrides.put("OidPlayer", (long) Math.max(0, characterId));
      overrides.put("OidAccount", accountId);
      overrides.put("Result", joined ? 0 : 1);
      return;
    }
    if (op == OP_INVITE_REQUESTER) {
      handleInviteRequester(dao, characterId, accountId, account, packet, overrides);
      return;
    }
    handleMemberAndLifecyclePacket(dao, characterId, accountId, account, op, overrides);
  }

  private static void handleInviteRequester(
      P12WaveStateDao dao, int characterId, long accountId, String account, Packet packet,
      Map<String, Object> overrides) {
    int targetCharId = parseTargetCharacterId(packet);
    InviteContext ctx = dao.runAtomic(false, conn -> {
      if (!hasRaidTable(conn)) {
        return null;
      }
      int raidSerial = RaidInstanceStore.findActiveRaid(conn, characterId);
      if (raidSerial <= 0) {
        return null;
      }
      RaidInstanceStore.RaidSnapshot snap = RaidInstanceStore.loadRaidSnapshot(conn, raidSerial);
      if (snap == null || !"RECRUITING".equals(snap.state())) {
        return null;
      }
      RaidInstanceStore.MemberProfile inviter =
          RaidInstanceStore.loadMemberProfile(conn, raidSerial, characterId);
      return new InviteContext(snap, inviter);
    });
    boolean valid = ctx != null && targetCharId > 0 && targetCharId != characterId;
    overrides.put("RaidSerial", ctx != null ? ctx.snapshot().raidSerial() : 0);
    overrides.put("ConditionResult", 0);
    overrides.put("PlayerId", account);
    overrides.put("OidPlayer", (long) Math.max(0, characterId));
    overrides.put("OidAccount", accountId);
    overrides.put("RegionId", ctx != null ? ctx.snapshot().regionId() : "");
    overrides.put("CurrentStep", ctx != null ? ctx.snapshot().currentPhase() : 0);
    overrides.put("Result", valid ? 0 : 1);
    if (!valid) {
      return;
    }
    if (!ACTIVE_SESSIONS.containsKey(targetCharId)) {
      log.info("[raid] invite target not in active raid sessions; raidSerial={} inviter={} target={}",
          ctx.snapshot().raidSerial(), characterId, targetCharId);
      return;
    }
    int classType = ctx.inviter() != null ? ctx.inviter().classType() : 1;
    int level = ctx.inviter() != null ? ctx.inviter().level() : 1;
    String inviterName = ctx.inviter() != null && !ctx.inviter().playerName().isEmpty()
        ? ctx.inviter().playerName()
        : account;
    deliverToMemberAsync(targetCharId, encodeInviteJoinRaidRequester(
        ctx.snapshot(), characterId, accountId, inviterName, classType, level));
  }

  private static int parseTargetCharacterId(Packet packet) {
    if (packet == null || packet.body() == null || packet.bodyLength() < 4) {
      return 0;
    }
    PacketReader reader = new PacketReader(packet.body());
    long raw = packet.bodyLength() >= 8 ? reader.u64() : reader.u32();
    return raw > 0L && raw <= Integer.MAX_VALUE ? (int) raw : 0;
  }

  private static void handleMemberAndLifecyclePacket(
      P12WaveStateDao dao, int characterId, long accountId, String account, int op,
      Map<String, Object> overrides) {
    if (op == OP_START_RAID || op == OP_RAID_FAIL || op == OP_UPDATE_STAGE_STATE) {
      handleLifecycleOpcode(dao, characterId, op, overrides);
      return;
    }
    MemberEditOutcome outcome = dao.runAtomic(true, conn -> {
      if (!hasRaidTable(conn)) {
        return new MemberEditOutcome(0, false, 0L, null);
      }
      int raidSerial = RaidInstanceStore.findActiveRaid(conn, characterId);
      if (raidSerial <= 0) {
        return new MemberEditOutcome(0, false, 0L, null);
      }
      if (op == OP_LEAVE_RAID) {
        long newLeaderAccountId = RaidInstanceStore.leaveRaidAndSyncLeader(
            conn, raidSerial, characterId, System.currentTimeMillis());
        RaidInstanceStore.RaidSnapshot snap = RaidInstanceStore.loadRaidSnapshot(conn, raidSerial);
        return new MemberEditOutcome(raidSerial, true, newLeaderAccountId, snap);
      }
      boolean applied = applyMemberEditAtomic(conn, raidSerial, characterId, op);
      RaidInstanceStore.RaidSnapshot snap = applied
          ? RaidInstanceStore.loadRaidSnapshot(conn, raidSerial)
          : null;
      return new MemberEditOutcome(raidSerial, applied, 0L, snap);
    });
    overrides.put("RaidSerial", outcome.raidSerial());
    overrides.put("ConditionResult", 0);
    overrides.put("PlayerId", account);
    overrides.put("OidPlayer", (long) Math.max(0, characterId));
    overrides.put("OidAccount", accountId);
    overrides.put("Result", outcome.raidSerial() > 0 && outcome.applied() ? 0 : 1);
    if (outcome.raidSerial() > 0 && outcome.applied() && outcome.snapshot() != null) {
      broadcastMemberEditPostCommit(op, characterId, account, outcome);
    }
  }

  private static void broadcastMemberEditPostCommit(
      int op, int characterId, String account, MemberEditOutcome outcome) {
    RaidInstanceStore.RaidSnapshot snap = outcome.snapshot();
    if (op == OP_CHANGE_READY) {
      broadcastToMembers(snap.memberIds(), characterId, encodeChangeRaidReadyState(characterId, true));
      return;
    }
    if (op == OP_JOIN_WAITING || op == OP_LEAVE_WAITING) {
      broadcastToMembers(snap.memberIds(), characterId, encodeSetRaidInfo(snap));
      return;
    }
    if (op == OP_LEAVE_RAID) {
      Packet leavePkt = encodeLeaveRaid(
          outcome.raidSerial(), characterId, account, outcome.newLeaderAccountId(), false, 0L);
      if (!"DISBANDED".equals(snap.state())) {
        broadcastToMembers(snap.memberIds(), characterId, leavePkt, encodeSetRaidInfo(snap));
      } else {
        broadcastToMembers(snap.memberIds(), characterId, leavePkt);
      }
    }
  }

  private static void handleLifecycleOpcode(
      P12WaveStateDao dao, int characterId, int op, Map<String, Object> overrides) {
    String wk = weekKey(Instant.now());
    LifecycleOutcome outcome = dao.runAtomic(true, conn -> {
      if (!hasRaidTable(conn)) {
        return new LifecycleOutcome(false, null);
      }
      int active = RaidInstanceStore.findActiveRaid(conn, characterId);
      if (active <= 0) {
        return new LifecycleOutcome(false, null);
      }
      long now = System.currentTimeMillis();
      boolean ok;
      if (op == OP_START_RAID) {
        ok = RaidInstanceStore.startRaid(conn, active, characterId, wk, now);
      } else if (op == OP_RAID_FAIL) {
        ok = RaidInstanceStore.failRaidByLeader(conn, active, characterId, now);
      } else {
        ok = RaidInstanceStore.isLeaderStageCompleted(conn, active, characterId);
      }
      RaidInstanceStore.RaidSnapshot snap = ok
          ? RaidInstanceStore.loadRaidSnapshot(conn, active)
          : null;
      return new LifecycleOutcome(ok, snap);
    });
    if (op == OP_RAID_FAIL) {
      overrides.put("IsSuccess", outcome.ok());
    } else {
      overrides.put("Result", outcome.ok() ? 0 : 1);
      if (op == OP_UPDATE_STAGE_STATE && !outcome.ok()) {
        overrides.put("zenith.suppressUnresolvedReply", true);
      }
    }
    if (outcome.ok() && outcome.snapshot() != null) {
      broadcastLifecyclePostCommit(op, characterId, outcome.snapshot());
    }
  }

  private static void broadcastLifecyclePostCommit(
      int op, int characterId, RaidInstanceStore.RaidSnapshot snap) {
    if (op == OP_START_RAID) {
      broadcastToMembers(snap.memberIds(), characterId, encodeStartRaid(), encodeSetRaidInfo(snap));
      return;
    }
    if (op == OP_RAID_FAIL) {
      broadcastToMembers(snap.memberIds(), characterId, encodeRaidFail());
      return;
    }
    if (op == OP_UPDATE_STAGE_STATE) {
      broadcastToMembers(
          snap.memberIds(), characterId, encodeUpdateAllRaidStageState(System.currentTimeMillis()));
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
          ev.newLeaderAccountId(), true, ev.logoutTime());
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
    if (!"RECRUITING".equals(info.state()) && !"IN_PROGRESS".equals(info.state())) {
      return null;
    }
    RaidInstanceStore.MemberProfile leaving =
        RaidInstanceStore.loadMemberProfile(conn, raidSerial, characterId);
    String leavingAccount = leaving != null && leaving.playerName() != null ? leaving.playerName() : "";
    RaidInstanceStore.removeMember(conn, raidSerial, characterId);
    RaidInstanceStore.NextLeader next = RaidInstanceStore.findNextMember(conn, raidSerial);
    long newLeaderAccountId = 0L;
    if (next == null) {
      if ("RECRUITING".equals(info.state())) {
        RaidInstanceStore.disbandRaid(conn, raidSerial, now);
      } else {
        RaidInstanceStore.failRaidInTx(conn, raidSerial, now);
      }
    } else if (info.leaderId() == characterId) {
      RaidInstanceStore.transferLeader(conn, raidSerial, next, now);
      newLeaderAccountId = next.accountId();
    }
    RaidInstanceStore.RaidSnapshot snap = RaidInstanceStore.loadRaidSnapshot(conn, raidSerial);
    if (snap == null || snap.memberIds().isEmpty()) {
      return null;
    }
    return new DisconnectEvent(raidSerial, leavingAccount, newLeaderAccountId, now, snap);
  }

  private static boolean applyMemberEditAtomic(Connection conn, int active, int characterId, int op)
      throws SQLException {
    if (op == OP_CHANGE_READY) {
      RaidInstanceStore.updateMemberFlag(conn, "is_ready", active, characterId, true);
      return true;
    }
    if (op == OP_JOIN_WAITING || op == OP_LEAVE_WAITING) {
      RaidInstanceStore.updateMemberFlag(
          conn, "in_waiting_village", active, characterId, op == OP_JOIN_WAITING);
      return true;
    }
    return false;
  }
}