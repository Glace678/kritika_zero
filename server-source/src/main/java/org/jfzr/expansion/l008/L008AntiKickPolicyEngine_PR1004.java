// 【模块职责】拦截团本踢人发起与投票结算，强制校验残血/结算/最终阶段硬锁、2人团禁秒踢及在线分母结算。
// 【上游入口与下游输出】由 P12 路由前置拦截 0x4701/0x7227/0x97F0/0x7CF9/0xD9CF，读写 SQLite 并推送 0xCD99 通知。
// 【线程模型与不变量】所有状态校验与投票变更在同一 P12WaveStateDao.runAtomic 写事务完成，阻断残血竞态。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿弱化残血单向锁或跨实例校验；修改后运行 L008AntiKickAndVoteGuardTest_PR1004。
package org.jfzr.expansion.l008;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L008AntiKickPolicyEngine_PR1004 {
  public static final int OP_KICK_MEMBER = RaidInstanceService.OP_KICK_MEMBER;
  public static final int OP_KICK_MEMBER_ALT = 0x7227;
  public static final int OP_ANSWER_KICK = RaidInstanceService.OP_ANSWER_KICK;
  public static final int OP_ANSWER_KICK_ALT = 0x7CF9;
  public static final int OP_REMOVE_TIMEOUT = RaidInstanceService.OP_REMOVE_TIMEOUT;
  public static final int S2C_RAID_NOTICE = 0xCD99;

  private static final Logger log = LoggerFactory.getLogger(L008AntiKickPolicyEngine_PR1004.class);
  private static final BiConsumer<List<Integer>, Packet> DEFAULT_NOTICE_SINK =
      (memberIds, packet) -> log.info(
          "[l008] notice 0xCD99 queued for members={} bytes={}",
          memberIds.size(), packet.bodyLength());
  private static volatile BiConsumer<List<Integer>, Packet> noticeSink = DEFAULT_NOTICE_SINK;

  private record RaidContext(
      int raidSerial, String state, int leaderId, int currentPhase, int maxPhases) {}

  private record KickResult(
      boolean ok, int raidSerial, int targetId, int conditionResult,
      String lockReason, List<Integer> noticeMembers) {}

  private record AnswerResult(
      boolean ok, int raidSerial, int targetId, int voteResult, int conditionResult,
      String lockReason, List<Integer> noticeMembers) {}

  private L008AntiKickPolicyEngine_PR1004() {}

  public static void setNoticeSink(BiConsumer<List<Integer>, Packet> sink) {
    noticeSink = sink == null ? DEFAULT_NOTICE_SINK : sink;
  }

  public static boolean supports(int opcode) {
    return opcode == OP_KICK_MEMBER
        || opcode == OP_KICK_MEMBER_ALT
        || opcode == OP_ANSWER_KICK
        || opcode == OP_ANSWER_KICK_ALT
        || opcode == OP_REMOVE_TIMEOUT;
  }

  public static boolean tryIntercept(
      P12WaveStateDao dao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides) {
    return tryIntercept(dao, characterId, session, packet, overrides, System.currentTimeMillis());
  }

  public static boolean tryIntercept(
      P12WaveStateDao dao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides, long nowMs) {
    if (!L008RaidGuardStore_PR1004.isEnabled() || dao == null || packet == null || overrides == null) {
      return false;
    }
    int op = packet.opcode();
    if (!supports(op)) {
      return false;
    }
    byte[] body = packet.body() == null ? new byte[0] : packet.body();
    if (op == OP_REMOVE_TIMEOUT) {
      return L008TimeoutAndVoteCoordinator_PR1004.handleRemoveTimeout(
          dao, characterId, body, overrides, nowMs);
    }
    if (op == OP_KICK_MEMBER || op == OP_KICK_MEMBER_ALT) {
      handleKickPacket(dao, characterId, body, overrides, nowMs);
      return true;
    }
    handleAnswerKickPacket(dao, characterId, body, overrides, nowMs);
    return true;
  }

  public static void handleKickPacket(
      P12WaveStateDao dao, int actorId, byte[] body, Map<String, Object> overrides, long nowMs) {
    int targetId = readTargetId(body);
    int claimedSerial = readOptionalKickRaidSerial(body);
    handleKickRequest(dao, actorId, claimedSerial, targetId, overrides, nowMs);
  }

  public static void handleKickRequest(
      P12WaveStateDao dao, int actorId, int claimedRaidSerial, int targetId,
      Map<String, Object> overrides, long nowMs) {
    if (actorId <= 0 || targetId <= 0 || targetId == actorId) {
      writeKickFailure(overrides, RaidInstanceService.COND_INVALID_STATE, "");
      return;
    }
    long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
    long minContrib = L008RaidGuardStore_PR1004.configuredMinContribDamage();
    KickResult result = dao.runAtomic(true, conn ->
        executeKickInTx(conn, actorId, claimedRaidSerial, targetId, minContrib, ts));
    if (!result.ok()) {
      writeKickFailure(overrides, result.conditionResult(), result.lockReason());
      if (!result.lockReason().isEmpty()) {
        pushAntiKickNotice(result.raidSerial(), result.lockReason(), result.noticeMembers());
      }
      return;
    }
    overrides.put("Result", 0);
    overrides.put("OidPlayer", (long) result.targetId());
  }

  public static void handleAnswerKickPacket(
      P12WaveStateDao dao, int voterId, byte[] body, Map<String, Object> overrides, long nowMs) {
    if (voterId <= 0 || body == null || body.length < 1) {
      writeAnswerFailure(overrides, RaidInstanceService.COND_INVALID_STATE, "");
      return;
    }
    boolean approve = body[0] != 0;
    int claimedSerial = body.length >= 5 ? (int) new PacketReader(body, 1).u32() : 0;
    handleAnswerKickRequest(dao, voterId, claimedSerial, approve, overrides, nowMs);
  }

  public static void handleAnswerKickRequest(
      P12WaveStateDao dao, int voterId, int claimedRaidSerial, boolean approve,
      Map<String, Object> overrides, long nowMs) {
    if (voterId <= 0) {
      writeAnswerFailure(overrides, RaidInstanceService.COND_INVALID_STATE, "");
      return;
    }
    long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
    long minContrib = L008RaidGuardStore_PR1004.configuredMinContribDamage();
    AnswerResult result = dao.runAtomic(true, conn ->
        executeAnswerInTx(conn, voterId, claimedRaidSerial, approve, minContrib, ts));
    if (!result.ok()) {
      writeAnswerFailure(overrides, result.conditionResult(), result.lockReason());
      if (!result.lockReason().isEmpty()) {
        pushAntiKickNotice(result.raidSerial(), result.lockReason(), result.noticeMembers());
      }
      return;
    }
    overrides.put("Result", 0);
    overrides.put("VoteResult", result.voteResult());
    overrides.put("OidPlayer", (long) result.targetId());
  }

  public static Packet encodeAntiKickNotice(int raidSerial, String lockReason) {
    String msg = "团本处于残血/结算防飞人保护期(" + lockReason + ")，当前禁止踢人或结算踢人投票。";
    PacketWriter writer = new PacketWriter();
    writer.u32(raidSerial);
    writer.bytes(RoleListBuilder.wstr(lockReason == null ? "" : lockReason));
    writer.bytes(RoleListBuilder.wstr(msg));
    return new Packet(S2C_RAID_NOTICE, writer.toByteArray());
  }

  private static KickResult executeKickInTx(
      Connection conn, int actorId, int claimedRaidSerial, int targetId,
      long minContrib, long now) throws SQLException {
    L008RaidGuardStore_PR1004.ensureSchema(conn);
    if (!hasCoreRaidTables(conn)) {
      return kickFail(0, RaidInstanceService.COND_INVALID_STATE, "", List.of());
    }
    RaidContext raid = loadLatestRaidForMemberInTx(conn, actorId);
    if (!isValidActorRaid(raid, claimedRaidSerial)) {
      return kickFail(0, RaidInstanceService.COND_INVALID_STATE, "", List.of());
    }
    if (raid.leaderId() == targetId || !isMemberInTx(conn, raid.raidSerial(), targetId)) {
      return kickFail(raid.raidSerial(), RaidInstanceService.COND_INVALID_STATE, "", List.of());
    }
    if ("RECRUITING".equals(raid.state())) {
      return executeRecruitingKickInTx(conn, raid, actorId, targetId);
    }
    return executeInProgressKickInTx(conn, raid, actorId, targetId, minContrib, now);
  }

  private static KickResult executeRecruitingKickInTx(
      Connection conn, RaidContext raid, int actorId, int targetId) throws SQLException {
    if (raid.leaderId() != actorId) {
      return kickFail(raid.raidSerial(), RaidInstanceService.COND_INVALID_STATE, "", List.of());
    }
    L008TimeoutAndVoteCoordinator_PR1004.deleteMemberInTx(conn, raid.raidSerial(), targetId);
    L008TimeoutAndVoteCoordinator_PR1004.reconcileKickVoteOnMemberExitInTx(
        conn, raid.raidSerial(), targetId);
    return new KickResult(true, raid.raidSerial(), targetId, 0, "", List.of());
  }

  private static KickResult executeInProgressKickInTx(
      Connection conn, RaidContext raid, int actorId, int targetId,
      long minContrib, long now) throws SQLException {
    String lockReason = evaluateHardLockInTx(conn, raid, now);
    if (!lockReason.isEmpty()) {
      List<Integer> members = loadMemberIdsInTx(conn, raid.raidSerial());
      return kickFail(raid.raidSerial(), RaidInstanceService.COND_INVALID_STATE, lockReason, members);
    }
    int onlineMembers = L008TimeoutAndVoteCoordinator_PR1004.countOnlineMembersInTx(conn, raid.raidSerial());
    if (onlineMembers <= 2) {
      return kickFail(raid.raidSerial(), RaidInstanceService.COND_INVALID_STATE, "", List.of());
    }
    L008TimeoutAndVoteCoordinator_PR1004.VoteRow existing =
        L008TimeoutAndVoteCoordinator_PR1004.loadKickVoteInTx(conn, raid.raidSerial());
    if (existing != null && existing.expiresAt() > now && isMemberInTx(conn, raid.raidSerial(), existing.targetId())) {
      return kickFail(raid.raidSerial(), RaidInstanceService.COND_INVALID_STATE, "", List.of());
    }
    if (existing != null) {
      L008TimeoutAndVoteCoordinator_PR1004.deleteKickVoteInTx(conn, raid.raidSerial());
    }
    L008RaidGuardStore_PR1004.syncMemberContribEscrowInTx(conn, raid.raidSerial(), minContrib, now);
    L008TimeoutAndVoteCoordinator_PR1004.upsertKickVoteInTx(
        conn, raid.raidSerial(), actorId, targetId,
        String.valueOf(actorId), "", now, now + RaidInstanceService.KICK_VOTE_TTL_MS);
    return new KickResult(true, raid.raidSerial(), targetId, 0, "", List.of());
  }

  private static AnswerResult executeAnswerInTx(
      Connection conn, int voterId, int claimedRaidSerial, boolean approve,
      long minContrib, long now) throws SQLException {
    L008RaidGuardStore_PR1004.ensureSchema(conn);
    if (!hasCoreRaidTables(conn)) {
      return answerFail(0, RaidInstanceService.COND_INVALID_STATE, "", List.of());
    }
    RaidContext raid = loadLatestRaidForMemberInTx(conn, voterId);
    if (!isValidActorRaid(raid, claimedRaidSerial) || !"IN_PROGRESS".equals(raid.state())) {
      return answerFail(0, RaidInstanceService.COND_INVALID_STATE, "", List.of());
    }
    String lockReason = evaluateHardLockInTx(conn, raid, now);
    if (!lockReason.isEmpty()) {
      List<Integer> members = loadMemberIdsInTx(conn, raid.raidSerial());
      return answerFail(
          raid.raidSerial(), RaidInstanceService.COND_INVALID_STATE, lockReason, members);
    }
    L008TimeoutAndVoteCoordinator_PR1004.VoteRow vote =
        L008TimeoutAndVoteCoordinator_PR1004.loadKickVoteInTx(conn, raid.raidSerial());
    if (vote == null) {
      return answerFail(raid.raidSerial(), RaidInstanceService.COND_INVALID_STATE, "", List.of());
    }
    if (vote.expiresAt() <= now || !isMemberInTx(conn, raid.raidSerial(), vote.targetId())) {
      L008TimeoutAndVoteCoordinator_PR1004.deleteKickVoteInTx(conn, raid.raidSerial());
      return answerFail(raid.raidSerial(), RaidInstanceService.COND_INVALID_STATE, "", List.of());
    }
    return tallyVoteInTx(conn, raid, vote, voterId, approve, minContrib, now);
  }

  private static AnswerResult tallyVoteInTx(
      Connection conn, RaidContext raid, L008TimeoutAndVoteCoordinator_PR1004.VoteRow vote, int voterId,
      boolean approve, long minContrib, long now) throws SQLException {
    if (voterId == vote.targetId() || isMemberDelayedInTx(conn, raid.raidSerial(), voterId)) {
      return answerFail(raid.raidSerial(), RaidInstanceService.COND_INVALID_STATE, "", List.of());
    }
    Set<Integer> yes = filterOnlineVotersInTx(
        conn, raid.raidSerial(), L008TimeoutAndVoteCoordinator_PR1004.parseVoterIds(vote.yesVoters()));
    Set<Integer> no = filterOnlineVotersInTx(
        conn, raid.raidSerial(), L008TimeoutAndVoteCoordinator_PR1004.parseVoterIds(vote.noVoters()));
    if (yes.contains(voterId) || no.contains(voterId)) {
      return answerFail(raid.raidSerial(), RaidInstanceService.COND_INVALID_STATE, "", List.of());
    }
    if (approve) {
      yes.add(voterId);
    } else {
      no.add(voterId);
    }
    int eligibleOnline = L008TimeoutAndVoteCoordinator_PR1004.countOnlineEligibleVotersInTx(
        conn, raid.raidSerial(), vote.targetId());
    int divisor = Math.max(1, eligibleOnline);
    if (yes.size() * 2 > divisor) {
      L008RaidGuardStore_PR1004.syncMemberContribEscrowInTx(conn, raid.raidSerial(), minContrib, now);
      L008TimeoutAndVoteCoordinator_PR1004.deleteMemberInTx(conn, raid.raidSerial(), vote.targetId());
      L008TimeoutAndVoteCoordinator_PR1004.deleteKickVoteInTx(conn, raid.raidSerial());
      return new AnswerResult(true, raid.raidSerial(), vote.targetId(), 1, 0, "", List.of());
    }
    if (no.size() * 2 >= divisor) {
      L008TimeoutAndVoteCoordinator_PR1004.deleteKickVoteInTx(conn, raid.raidSerial());
      return new AnswerResult(true, raid.raidSerial(), vote.targetId(), 2, 0, "", List.of());
    }
    L008TimeoutAndVoteCoordinator_PR1004.upsertKickVoteInTx(
        conn, raid.raidSerial(), vote.initiatorId(), vote.targetId(),
        L008TimeoutAndVoteCoordinator_PR1004.joinVoterIds(yes),
        L008TimeoutAndVoteCoordinator_PR1004.joinVoterIds(no),
        vote.startedAt(), vote.expiresAt());
    return new AnswerResult(true, raid.raidSerial(), vote.targetId(), 0, 0, "", List.of());
  }

  private static String evaluateHardLockInTx(Connection conn, RaidContext raid, long now)
      throws SQLException {
    L008RaidGuardStore_PR1004.GuardState guard =
        L008RaidGuardStore_PR1004.loadGuardStateInTx(conn, raid.raidSerial());
    if (guard != null) {
      if (now < guard.settlementLockUntilMs()) {
        return L008RaidGuardStore_PR1004.REASON_SETTLEMENT_WINDOW;
      }
      if (guard.antikickLocked() || guard.bossHpRatioBps() <= guard.antikickThresholdBps()) {
        return guard.lockReason().isEmpty()
            ? L008RaidGuardStore_PR1004.REASON_BOSS_LOW_HP
            : guard.lockReason();
      }
      return "";
    }
    int finalPhaseThreshold = Math.max(0, raid.maxPhases() - 1);
    if (raid.currentPhase() >= finalPhaseThreshold) {
      return L008RaidGuardStore_PR1004.REASON_FINAL_PHASE;
    }
    return "";
  }

  private static boolean isValidActorRaid(RaidContext raid, int claimedRaidSerial) {
    if (raid == null) {
      return false;
    }
    if (!"RECRUITING".equals(raid.state()) && !"IN_PROGRESS".equals(raid.state())) {
      return false;
    }
    return claimedRaidSerial <= 0 || claimedRaidSerial == raid.raidSerial();
  }

  private static boolean hasCoreRaidTables(Connection conn) throws SQLException {
    return L008RaidGuardStore_PR1004.tableExists(conn, "raid_instance")
        && L008RaidGuardStore_PR1004.tableExists(conn, "raid_member")
        && L008RaidGuardStore_PR1004.tableExists(conn, "raid_kick_vote");
  }

  private static RaidContext loadLatestRaidForMemberInTx(Connection conn, int characterId)
      throws SQLException {
    String sql = "SELECT r.raid_serial, r.state, r.leader_id, r.current_phase, r.max_phases "
        + "FROM raid_instance r JOIN raid_member m ON r.raid_serial = m.raid_serial "
        + "WHERE m.character_id = ? ORDER BY r.raid_serial DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new RaidContext(
            rs.getInt(1), rs.getString(2), rs.getInt(3), rs.getInt(4), rs.getInt(5));
      }
    }
  }

  private static boolean isMemberInTx(Connection conn, int raidSerial, int characterId)
      throws SQLException {
    String sql = "SELECT 1 FROM raid_member WHERE raid_serial = ? AND character_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean isMemberDelayedInTx(Connection conn, int raidSerial, int characterId)
      throws SQLException {
    String sql = "SELECT is_delayed FROM raid_member WHERE raid_serial = ? AND character_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return !rs.next() || rs.getInt(1) != 0;
      }
    }
  }

  private static Set<Integer> filterOnlineVotersInTx(
      Connection conn, int raidSerial, Set<Integer> rawIds) throws SQLException {
    Set<Integer> filtered = new LinkedHashSet<>();
    for (int id : rawIds) {
      if (!isMemberDelayedInTx(conn, raidSerial, id)) {
        filtered.add(id);
      }
    }
    return filtered;
  }

  private static List<Integer> loadMemberIdsInTx(Connection conn, int raidSerial)
      throws SQLException {
    List<Integer> ids = new ArrayList<>();
    String sql = "SELECT character_id FROM raid_member WHERE raid_serial = ? ORDER BY character_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          ids.add(rs.getInt(1));
        }
      }
    }
    return ids;
  }

  private static int readTargetId(byte[] body) {
    if (body == null || body.length < 4) {
      return 0;
    }
    PacketReader reader = new PacketReader(body);
    return body.length >= 8 ? (int) reader.u64() : (int) reader.u32();
  }

  private static int readOptionalKickRaidSerial(byte[] body) {
    if (body == null || body.length < 12) {
      return 0;
    }
    return (int) new PacketReader(body, 8).u32();
  }

  private static void pushAntiKickNotice(int raidSerial, String lockReason, List<Integer> members) {
    if (members == null || members.isEmpty()) {
      return;
    }
    Packet notice = encodeAntiKickNotice(raidSerial, lockReason);
    noticeSink.accept(members, notice);
  }

  private static KickResult kickFail(
      int raidSerial, int cond, String lockReason, List<Integer> members) {
    return new KickResult(false, raidSerial, 0, cond, lockReason, members);
  }

  private static AnswerResult answerFail(
      int raidSerial, int cond, String lockReason, List<Integer> members) {
    return new AnswerResult(false, raidSerial, 0, 0, cond, lockReason, members);
  }

  private static void writeKickFailure(
      Map<String, Object> overrides, int conditionResult, String lockReason) {
    overrides.put("Result", 1);
    overrides.put("ConditionResult", conditionResult);
    overrides.put("OidPlayer", 0L);
    if (lockReason != null && !lockReason.isEmpty()) {
      overrides.put("LockReason", lockReason);
    }
  }

  private static void writeAnswerFailure(
      Map<String, Object> overrides, int conditionResult, String lockReason) {
    overrides.put("Result", 1);
    overrides.put("ConditionResult", conditionResult);
    overrides.put("VoteResult", 0);
    overrides.put("OidPlayer", 0L);
    if (lockReason != null && !lockReason.isEmpty()) {
      overrides.put("LockReason", lockReason);
    }
  }
}
