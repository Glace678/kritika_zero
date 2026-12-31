// 【模块职责】团本踢人发起与投票结算的唯一策略管道，执行 Boss 残血/结算/最终阶段硬锁、2 人团防秒踢、严格 12 字节投票核验与事务外事件/广播。
// 【上游入口与下游输出】L008KickWireAdapter 与 P12WaveRouter/PartyAndRankActivity 统一委派至此；协同 L008RaidGuardStore/L008TimeoutAndVoteCoordinator/L008RaidS2cBroadcaster。
// 【线程模型与不变量】所有状态校验、贡献托管与删库在单次 runAtomic 写事务内原子完成；KICKED 事件与 S2C 广播在事务提交后执行；-Djfzr.l008.antikick.enabled=false 可即时回退。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整防黑装备阈值或投票协议解析后运行 L008AntiKickAndVoteGuardTest 与 L008KickOpcodeAndBroadcastTest。
package org.jfzr.expansion.l008;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l008.L008KickVoteStore.KickVoteRow;
import org.jfzr.expansion.l008.L008KickWireAdapter.KickVotePayload;
import org.jfzr.expansion.l008.L008RaidGuardStore.GuardState;
import org.jfzr.expansion.l008.L008RaidStateReader.RaidFullSnapshot;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.pvp.RaidInstanceService.RaidEvent;
import org.jfzr.pvp.RaidInstanceService.RaidEventType;
import org.jfzr.session.Session;

public final class L008AntiKickPolicyEngine {
  public static final String FLAG_ENABLED = "jfzr.l008.antikick.enabled";
  public static final int OP_KICK_MEMBER_ALT = 0x7227;
  public static final int OP_ANSWER_KICK_ALT = 0x7CF9;
  public static final int S2C_RAID_SYSTEM_MESSAGE = 0xCD99;
  public static final String MSG_ANTIKICK_PROTECTED =
      "当前团本处于 Boss 残血/最终阶段或通关结算防飞人保护期，禁止发起或结算踢人投票。";

  record KickPolicyOutcome(
      int resultCode,
      int voteResult,
      int raidSerial,
      int targetId,
      boolean kicked,
      List<Integer> notifyIds,
      RaidFullSnapshot snapshot,
      String blockedNotice) {
    static KickPolicyOutcome rejected(int resultCode) {
      return new KickPolicyOutcome(resultCode, 0, 0, 0, false, List.of(), null, null);
    }
  }

  private record RaidMeta(int raidSerial, String state, int leaderId, int currentPhase, int maxPhases) {}

  private record KickRequest(int targetId, int claimedRaidSerial) {}

  private record VoteAnswerRequest(boolean valid, boolean approve, long oidPlayer, int claimedRaidSerial) {}

  private L008AntiKickPolicyEngine() {}

  public static boolean isEnabled() {
    return Boolean.parseBoolean(System.getProperty(FLAG_ENABLED, "true"));
  }

  public static boolean supports(int opcode) {
    return opcode == RaidInstanceService.OP_KICK_MEMBER
        || opcode == OP_KICK_MEMBER_ALT
        || opcode == RaidInstanceService.OP_ANSWER_KICK
        || opcode == OP_ANSWER_KICK_ALT
        || opcode == RaidInstanceService.OP_REMOVE_TIMEOUT;
  }

  public static Packet buildRaidNoticePacket(int resultCode, String message) {
    String safeMsg = message == null ? "" : message;
    Map<String, Object> values = new LinkedHashMap<>();
    values.put("Result", resultCode);
    values.put("Message", safeMsg);
    Packet encoded = P12BinaryWireCodec.encodeS2c(S2C_RAID_SYSTEM_MESSAGE, values);
    if (encoded != null) {
      return encoded;
    }
    PacketWriter pw = new PacketWriter();
    pw.u32(resultCode).bytes(RoleListBuilder.wstr(safeMsg));
    return new Packet(S2C_RAID_SYSTEM_MESSAGE, pw.toByteArray());
  }

  public static boolean tryIntercept(
      P12WaveStateDao dao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides) {
    return tryIntercept(dao, characterId, session, packet, overrides, null, System.currentTimeMillis());
  }

  public static boolean tryIntercept(
      P12WaveStateDao dao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides, Consumer<Packet> noticeSink) {
    return tryIntercept(dao, characterId, session, packet, overrides, noticeSink, System.currentTimeMillis());
  }

  public static boolean tryIntercept(
      P12WaveStateDao dao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides, Consumer<Packet> noticeSink, long nowMs) {
    if (!isEnabled() || dao == null || packet == null || overrides == null) {
      return false;
    }
    int op = packet.opcode();
    if (!supports(op)) {
      return false;
    }
    byte[] body = packet.body() == null ? new byte[0] : packet.body();
    if (op == RaidInstanceService.OP_REMOVE_TIMEOUT) {
      L008TimeoutAndVoteCoordinator.handleRemoveTimeoutGuarded(dao, characterId, body, overrides, nowMs);
      return true;
    }
    if (op == RaidInstanceService.OP_KICK_MEMBER || op == OP_KICK_MEMBER_ALT) {
      KickPolicyOutcome out = executeKickInitiate(dao, characterId, body, noticeSink, nowMs);
      overrides.put("Result", out.resultCode());
      overrides.put("OidPlayer", (long) out.targetId());
      return true;
    }
    KickPolicyOutcome out = executeVoteAnswer(dao, characterId, body, noticeSink, nowMs);
    overrides.put("Result", out.resultCode());
    overrides.put("VoteResult", out.voteResult());
    overrides.put("OidPlayer", (long) out.targetId());
    return true;
  }

  static KickPolicyOutcome executeKickInitiate(
      P12WaveStateDao dao, int actorId, byte[] body, Consumer<Packet> noticeSink, long nowMs) {
    KickRequest req = parseKickRequest(body);
    if (dao == null || actorId <= 0 || req.targetId() <= 0 || req.targetId() == actorId) {
      return KickPolicyOutcome.rejected(1);
    }
    L008RaidGuardStore.ensureSchema(dao);
    long minContrib = L008RaidGuardStore.configuredMinContribDamage();
    KickPolicyOutcome out = dao.runAtomic(true, conn ->
        executeKickInitiateInTx(conn, actorId, req, minContrib, nowMs));
    emitPostCommitEffects(out, actorId, "KICK_EXECUTED", noticeSink, nowMs);
    return out;
  }

  static KickPolicyOutcome executeVoteAnswer(
      P12WaveStateDao dao, int voterId, byte[] body, Consumer<Packet> noticeSink, long nowMs) {
    VoteAnswerRequest req = parseVoteAnswerRequest(body);
    if (dao == null || voterId <= 0 || !req.valid()) {
      return KickPolicyOutcome.rejected(1);
    }
    L008RaidGuardStore.ensureSchema(dao);
    long minContrib = L008RaidGuardStore.configuredMinContribDamage();
    KickPolicyOutcome out = dao.runAtomic(true, conn ->
        executeVoteAnswerInTx(conn, voterId, req, minContrib, nowMs));
    emitPostCommitEffects(out, voterId, "KICK_VOTE_PASSED", noticeSink, nowMs);
    return out;
  }

  private static KickPolicyOutcome executeKickInitiateInTx(
      Connection conn, int actorId, KickRequest req, long minContrib, long nowMs) throws SQLException {
    RaidMeta meta = loadActorRaidMetaInTx(conn, actorId, req.claimedRaidSerial());
    if (meta == null || meta.leaderId() == req.targetId()
        || !L008KickVoteStore.isMember(conn, meta.raidSerial(), req.targetId())) {
      return KickPolicyOutcome.rejected(1);
    }
    List<Integer> membersBefore = L008KickVoteStore.loadMemberIds(conn, meta.raidSerial());
    if ("RECRUITING".equals(meta.state())) {
      return executeRecruitingKickInTx(conn, meta, actorId, req.targetId(), membersBefore);
    }
    if (!"IN_PROGRESS".equals(meta.state())) {
      return KickPolicyOutcome.rejected(RaidInstanceService.COND_INVALID_STATE);
    }
    if (isAntiKickHardLockedInTx(conn, meta, nowMs)) {
      L008RaidGuardStore.snapshotMemberBeforeRemovalInTx(
          conn, meta.raidSerial(), req.targetId(), minContrib, nowMs);
      return new KickPolicyOutcome(
          RaidInstanceService.COND_INVALID_STATE, 0, meta.raidSerial(), 0,
          false, List.of(), null, MSG_ANTIKICK_PROTECTED);
    }
    if (L008TimeoutAndVoteCoordinator.countOnlineMembersInTx(conn, meta.raidSerial()) <= 2) {
      return KickPolicyOutcome.rejected(RaidInstanceService.COND_INVALID_STATE);
    }
    return startKickVoteInTx(conn, meta.raidSerial(), actorId, req.targetId(), membersBefore, nowMs);
  }

  private static KickPolicyOutcome executeRecruitingKickInTx(
      Connection conn, RaidMeta meta, int actorId, int targetId, List<Integer> membersBefore)
      throws SQLException {
    if (meta.leaderId() != actorId) {
      return KickPolicyOutcome.rejected(1);
    }
    L008KickVoteStore.removeMember(conn, meta.raidSerial(), targetId);
    L008TimeoutAndVoteCoordinator.onMemberRemovedInTx(conn, meta.raidSerial(), targetId);
    RaidFullSnapshot snap = L008RaidStateReader.loadSnapshot(conn, meta.raidSerial());
    return new KickPolicyOutcome(0, 0, meta.raidSerial(), targetId, true, membersBefore, snap, null);
  }

  private static KickPolicyOutcome startKickVoteInTx(
      Connection conn, int raidSerial, int actorId, int targetId,
      List<Integer> membersBefore, long nowMs) throws SQLException {
    L008KickVoteStore.ensureKickVoteTable(conn);
    KickVoteRow existing = L008KickVoteStore.loadKickVote(conn, raidSerial);
    if (existing != null && existing.expiresAt() > nowMs
        && L008KickVoteStore.isMember(conn, raidSerial, existing.targetId())) {
      return KickPolicyOutcome.rejected(1);
    }
    if (existing != null) {
      L008TimeoutAndVoteCoordinator.deleteKickVoteInTx(conn, raidSerial);
    }
    L008KickVoteStore.upsertKickVote(
        conn, raidSerial, actorId, targetId, String.valueOf(actorId), "",
        nowMs, nowMs + RaidInstanceService.KICK_VOTE_TTL_MS);
    return new KickPolicyOutcome(0, 0, raidSerial, targetId, false, membersBefore, null, null);
  }

  private static KickPolicyOutcome executeVoteAnswerInTx(
      Connection conn, int voterId, VoteAnswerRequest req, long minContrib, long nowMs)
      throws SQLException {
    RaidMeta meta = loadActorRaidMetaInTx(conn, voterId, req.claimedRaidSerial());
    if (meta == null) {
      return KickPolicyOutcome.rejected(RaidInstanceService.COND_INVALID_STATE);
    }
    if (!"IN_PROGRESS".equals(meta.state())) {
      L008TimeoutAndVoteCoordinator.deleteKickVoteInTx(conn, meta.raidSerial());
      return KickPolicyOutcome.rejected(RaidInstanceService.COND_INVALID_STATE);
    }
    KickVoteRow vote = loadVoteSafeInTx(conn, meta.raidSerial());
    if (vote == null) {
      return KickPolicyOutcome.rejected(1);
    }
    if (vote.expiresAt() <= nowMs || !L008KickVoteStore.isMember(conn, meta.raidSerial(), vote.targetId())) {
      L008TimeoutAndVoteCoordinator.deleteKickVoteInTx(conn, meta.raidSerial());
      return KickPolicyOutcome.rejected(1);
    }
    if (req.oidPlayer() > 0L && req.oidPlayer() != vote.targetId()) {
      return KickPolicyOutcome.rejected(1);
    }
    if (isAntiKickHardLockedInTx(conn, meta, nowMs)) {
      L008RaidGuardStore.snapshotMemberBeforeRemovalInTx(
          conn, meta.raidSerial(), vote.targetId(), minContrib, nowMs);
      return new KickPolicyOutcome(
          RaidInstanceService.COND_INVALID_STATE, 0, meta.raidSerial(), 0,
          false, List.of(), null, MSG_ANTIKICK_PROTECTED);
    }
    if (voterId == vote.targetId() || isDuplicateVoterOrAccountInTx(conn, meta.raidSerial(), vote, voterId)) {
      return KickPolicyOutcome.rejected(1);
    }
    return tallyVoteInTx(conn, meta.raidSerial(), vote, voterId, req.approve(), minContrib, nowMs);
  }

  private static KickPolicyOutcome tallyVoteInTx(
      Connection conn, int raidSerial, KickVoteRow vote, int voterId,
      boolean approve, long minContrib, long nowMs) throws SQLException {
    List<Integer> membersBefore = L008KickVoteStore.loadMemberIds(conn, raidSerial);
    Set<Integer> yes = L008TimeoutAndVoteCoordinator.parseVoterIds(vote.yesVoters());
    Set<Integer> no = L008TimeoutAndVoteCoordinator.parseVoterIds(vote.noVoters());
    if (approve) {
      yes.add(voterId);
    } else {
      no.add(voterId);
    }
    int onlineEligible = Math.max(
        1, L008TimeoutAndVoteCoordinator.countOnlineEligibleVotersInTx(conn, raidSerial, vote.targetId()));
    if (yes.size() * 2 > onlineEligible) {
      L008RaidGuardStore.snapshotMemberBeforeRemovalInTx(
          conn, raidSerial, vote.targetId(), minContrib, nowMs);
      L008KickVoteStore.removeMember(conn, raidSerial, vote.targetId());
      L008TimeoutAndVoteCoordinator.deleteKickVoteInTx(conn, raidSerial);
      RaidFullSnapshot snap = L008RaidStateReader.loadSnapshot(conn, raidSerial);
      return new KickPolicyOutcome(0, 1, raidSerial, vote.targetId(), true, membersBefore, snap, null);
    }
    if (no.size() * 2 >= onlineEligible) {
      L008TimeoutAndVoteCoordinator.deleteKickVoteInTx(conn, raidSerial);
      return new KickPolicyOutcome(0, 2, raidSerial, vote.targetId(), false, membersBefore, null, null);
    }
    L008KickVoteStore.upsertKickVote(
        conn, raidSerial, vote.initiatorId(), vote.targetId(),
        L008TimeoutAndVoteCoordinator.joinVoterIds(yes),
        L008TimeoutAndVoteCoordinator.joinVoterIds(no),
        vote.startedAt(), vote.expiresAt());
    return new KickPolicyOutcome(0, 0, raidSerial, vote.targetId(), false, membersBefore, null, null);
  }

  private static boolean isAntiKickHardLockedInTx(Connection conn, RaidMeta meta, long nowMs)
      throws SQLException {
    GuardState guard = L008RaidGuardStore.loadGuardStateInTx(conn, meta.raidSerial());
    if (guard != null) {
      return guard.antikickLocked()
          || guard.bossHpRatioBps() <= guard.antikickThresholdBps()
          || nowMs < guard.settlementLockUntilMs();
    }
    return meta.maxPhases() > 0 && meta.currentPhase() >= meta.maxPhases() - 1;
  }

  private static boolean isDuplicateVoterOrAccountInTx(
      Connection conn, int raidSerial, KickVoteRow vote, int voterId) throws SQLException {
    Set<Integer> allVoters = L008TimeoutAndVoteCoordinator.parseVoterIds(vote.yesVoters());
    allVoters.addAll(L008TimeoutAndVoteCoordinator.parseVoterIds(vote.noVoters()));
    if (allVoters.contains(voterId)) {
      return true;
    }
    long voterAccount = loadMemberAccountIdInTx(conn, raidSerial, voterId);
    if (voterAccount <= 0L) {
      return false;
    }
    for (int existingId : allVoters) {
      if (loadMemberAccountIdInTx(conn, raidSerial, existingId) == voterAccount) {
        return true;
      }
    }
    return false;
  }

  private static RaidMeta loadActorRaidMetaInTx(
      Connection conn, int characterId, int claimedRaidSerial) throws SQLException {
    if (!L008RaidGuardStore.hasTable(conn, "raid_instance")
        || !L008RaidGuardStore.hasTable(conn, "raid_member")) {
      return null;
    }
    String sql = "SELECT r.raid_serial, r.state, r.leader_id, r.current_phase, r.max_phases "
        + "FROM raid_member m JOIN raid_instance r ON r.raid_serial = m.raid_serial "
        + "WHERE m.character_id=? ORDER BY r.raid_serial DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        int actualSerial = rs.getInt(1);
        if (claimedRaidSerial > 0 && claimedRaidSerial != actualSerial) {
          return null;
        }
        return new RaidMeta(actualSerial, rs.getString(2), rs.getInt(3), rs.getInt(4), rs.getInt(5));
      }
    }
  }

  private static long loadMemberAccountIdInTx(Connection conn, int raidSerial, int characterId)
      throws SQLException {
    String sql = "SELECT account_id FROM raid_member WHERE raid_serial=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static KickVoteRow loadVoteSafeInTx(Connection conn, int raidSerial) throws SQLException {
    if (!L008RaidGuardStore.hasTable(conn, "raid_kick_vote")) {
      return null;
    }
    return L008KickVoteStore.loadKickVote(conn, raidSerial);
  }

  private static KickRequest parseKickRequest(byte[] body) {
    if (body == null || body.length < 4) {
      return new KickRequest(0, 0);
    }
    PacketReader reader = new PacketReader(body);
    if (body.length >= 12) {
      int targetId = toPositiveInt(reader.u64());
      int raidSerial = toOptionalSerial(reader.u32());
      return new KickRequest(targetId, raidSerial);
    }
    long rawTarget = body.length >= 8 ? reader.u64() : reader.u32();
    return new KickRequest(toPositiveInt(rawTarget), 0);
  }

  private static VoteAnswerRequest parseVoteAnswerRequest(byte[] body) {
    KickVotePayload parsed = L008KickWireAdapter.decodeKickVoteStrict(body);
    if (!parsed.valid()) {
      return new VoteAnswerRequest(false, false, 0L, 0);
    }
    int raidSerial = 0;
    if (body != null && body.length >= 16) {
      PacketReader reader = new PacketReader(body);
      reader.u64();
      reader.u32();
      raidSerial = toOptionalSerial(reader.u32());
    }
    return new VoteAnswerRequest(true, parsed.approve(), parsed.oidPlayer(), raidSerial);
  }

  private static int toPositiveInt(long raw) {
    return raw > 0L && raw <= Integer.MAX_VALUE ? (int) raw : 0;
  }

  private static int toOptionalSerial(long raw) {
    if (raw <= 0L) {
      return 0;
    }
    return raw <= Integer.MAX_VALUE ? (int) raw : Integer.MAX_VALUE;
  }

  private static void emitPostCommitEffects(
      KickPolicyOutcome out, int actorId, String detail, Consumer<Packet> noticeSink, long nowMs) {
    if (out == null) {
      return;
    }
    if (out.blockedNotice() != null && noticeSink != null) {
      noticeSink.accept(buildRaidNoticePacket(RaidInstanceService.COND_INVALID_STATE, out.blockedNotice()));
    }
    if (!out.kicked()) {
      return;
    }
    RaidInstanceService.eventListener().onEvent(
        new RaidEvent(RaidEventType.KICKED, out.raidSerial(), actorId, out.targetId(), detail, nowMs));
    L008RaidS2cBroadcaster.broadcastSystemMessage(
        out.notifyIds(), 0, 0, "KICK_EXECUTED:" + out.targetId());
    L008RaidS2cBroadcaster.broadcastRaidInfo(out.snapshot(), 0);
  }
}
