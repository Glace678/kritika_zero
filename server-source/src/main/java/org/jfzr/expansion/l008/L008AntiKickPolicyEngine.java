// 【模块职责】拦截团本踢人发起与投票结算包，执行 Boss 残血/结算/最终阶段硬锁、2 人团防秒踢与既有风控防线。
// 【上游入口与下游输出】由 P12WaveRouter/PartyAndRankActivity 旁路挂载调用；协同 L008RaidGuardStore 与 L008TimeoutAndVoteCoordinator 并推送 0xCD99。
// 【线程模型与不变量】所有状态校验、封存与投票变更在单次 runAtomic 写事务内原子完成；-Djfzr.l008.antikick.enabled=false 可即时回退。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整防黑装备阈值或投票协议解析后运行 L008AntiKickAndVoteGuardTest 与 PhaseEPvpRaidRegression。
package org.jfzr.expansion.l008;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l008.L008RaidGuardStore.GuardState;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.session.Session;

public final class L008AntiKickPolicyEngine {
  public static final String FLAG_ENABLED = "jfzr.l008.antikick.enabled";
  public static final int OP_KICK_MEMBER_ALT = 0x7227;
  public static final int OP_ANSWER_KICK_ALT = 0x7CF9;
  public static final int S2C_RAID_SYSTEM_MESSAGE = 0xCD99;
  public static final String MSG_ANTIKICK_PROTECTED =
      "当前团本处于 Boss 残血/最终阶段或通关结算防飞人保护期，禁止发起或结算踢人投票。";

  private record RaidMeta(
      int raidSerial, String state, int leaderId, int currentPhase, int maxPhases, boolean actorDelayed) {}

  private record KickRequest(int targetId, int claimedRaidSerial) {}

  private record VoteAnswerRequest(boolean valid, boolean approve, int claimedRaidSerial) {}

  private record FullVoteRow(
      int initiatorId, int targetId, String yesVoters, String noVoters, long startedAt, long expiresAt) {}

  private record GuardedOutcome(
      int resultCode, int voteResult, long oidPlayer, String blockedNotice) {}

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
      handleKickInitiate(dao, characterId, body, overrides, noticeSink, nowMs);
      return true;
    }
    handleVoteAnswer(dao, characterId, body, overrides, noticeSink, nowMs);
    return true;
  }

  private static void handleKickInitiate(
      P12WaveStateDao dao, int actorId, byte[] body, Map<String, Object> overrides,
      Consumer<Packet> noticeSink, long nowMs) {
    KickRequest req = parseKickRequest(body);
    if (actorId <= 0 || req.targetId() <= 0 || req.targetId() == actorId) {
      overrides.put("Result", 1);
      overrides.put("OidPlayer", 0L);
      return;
    }
    L008RaidGuardStore.ensureSchema(dao);
    long minContrib = L008RaidGuardStore.configuredMinContribDamage();
    GuardedOutcome out = dao.runAtomic(true, conn ->
        executeKickInitiateInTx(conn, actorId, req, minContrib, nowMs));
    overrides.put("Result", out.resultCode());
    overrides.put("OidPlayer", out.oidPlayer());
    emitNoticeIfBlocked(out.blockedNotice(), noticeSink);
  }

  private static void handleVoteAnswer(
      P12WaveStateDao dao, int voterId, byte[] body, Map<String, Object> overrides,
      Consumer<Packet> noticeSink, long nowMs) {
    VoteAnswerRequest req = parseVoteAnswerRequest(body);
    if (voterId <= 0 || !req.valid()) {
      overrides.put("Result", 1);
      overrides.put("VoteResult", 0);
      overrides.put("OidPlayer", 0L);
      return;
    }
    L008RaidGuardStore.ensureSchema(dao);
    long minContrib = L008RaidGuardStore.configuredMinContribDamage();
    GuardedOutcome out = dao.runAtomic(true, conn ->
        executeVoteAnswerInTx(conn, voterId, req, minContrib, nowMs));
    overrides.put("Result", out.resultCode());
    overrides.put("VoteResult", out.voteResult());
    overrides.put("OidPlayer", out.oidPlayer());
    emitNoticeIfBlocked(out.blockedNotice(), noticeSink);
  }

  private static GuardedOutcome executeKickInitiateInTx(
      Connection conn, int actorId, KickRequest req, long minContrib, long nowMs) throws SQLException {
    RaidMeta meta = loadActorRaidMetaInTx(conn, actorId, req.claimedRaidSerial());
    if (meta == null || meta.leaderId() == req.targetId()
        || !isMemberInTx(conn, meta.raidSerial(), req.targetId())) {
      return new GuardedOutcome(1, 0, 0L, null);
    }
    if (meta.actorDelayed()) {
      return new GuardedOutcome(RaidInstanceService.COND_INVALID_STATE, 0, 0L, null);
    }
    if ("RECRUITING".equals(meta.state())) {
      return executeRecruitingKickInTx(conn, meta, actorId, req.targetId());
    }
    if (!"IN_PROGRESS".equals(meta.state())) {
      return new GuardedOutcome(RaidInstanceService.COND_INVALID_STATE, 0, 0L, null);
    }
    if (isAntiKickHardLockedInTx(conn, meta, nowMs)) {
      L008RaidGuardStore.snapshotMemberBeforeRemovalInTx(
          conn, meta.raidSerial(), req.targetId(), minContrib, nowMs);
      return new GuardedOutcome(RaidInstanceService.COND_INVALID_STATE, 0, 0L, MSG_ANTIKICK_PROTECTED);
    }
    if (L008TimeoutAndVoteCoordinator.countOnlineMembersInTx(conn, meta.raidSerial()) <= 2) {
      return new GuardedOutcome(RaidInstanceService.COND_INVALID_STATE, 0, 0L, null);
    }
    return startKickVoteInTx(conn, meta.raidSerial(), actorId, req.targetId(), nowMs);
  }

  private static GuardedOutcome executeRecruitingKickInTx(
      Connection conn, RaidMeta meta, int actorId, int targetId) throws SQLException {
    if (meta.leaderId() != actorId) {
      return new GuardedOutcome(1, 0, 0L, null);
    }
    deleteMemberInTx(conn, meta.raidSerial(), targetId);
    L008TimeoutAndVoteCoordinator.onMemberRemovedInTx(conn, meta.raidSerial(), targetId);
    return new GuardedOutcome(0, 0, targetId, null);
  }

  private static GuardedOutcome startKickVoteInTx(
      Connection conn, int raidSerial, int actorId, int targetId, long nowMs) throws SQLException {
    FullVoteRow existing = loadFullVoteInTx(conn, raidSerial);
    if (existing != null && existing.expiresAt() <= nowMs) {
      L008TimeoutAndVoteCoordinator.deleteKickVoteInTx(conn, raidSerial);
      recordKickCooldownsInTx(conn, raidSerial, existing.initiatorId(), existing.targetId(), existing.expiresAt());
      existing = null;
    }
    if (isKickCooldownBlockedInTx(conn, raidSerial, actorId, targetId, nowMs)) {
      return new GuardedOutcome(RaidInstanceService.COND_INVALID_STATE, 0, 0L, null);
    }
    if (existing != null && isMemberInTx(conn, raidSerial, existing.targetId())) {
      return new GuardedOutcome(1, 0, 0L, null);
    }
    if (existing != null) {
      L008TimeoutAndVoteCoordinator.deleteKickVoteInTx(conn, raidSerial);
    }
    upsertVoteInTx(conn, raidSerial, actorId, targetId, String.valueOf(actorId), "",
        nowMs, nowMs + RaidInstanceService.KICK_VOTE_TTL_MS);
    return new GuardedOutcome(0, 0, targetId, null);
  }

  private static GuardedOutcome executeVoteAnswerInTx(
      Connection conn, int voterId, VoteAnswerRequest req, long minContrib, long nowMs)
      throws SQLException {
    RaidMeta meta = loadActorRaidMetaInTx(conn, voterId, req.claimedRaidSerial());
    if (meta == null || meta.actorDelayed() || !"IN_PROGRESS".equals(meta.state())) {
      return new GuardedOutcome(RaidInstanceService.COND_INVALID_STATE, 0, 0L, null);
    }
    FullVoteRow vote = loadFullVoteInTx(conn, meta.raidSerial());
    if (vote == null) {
      return new GuardedOutcome(1, 0, 0L, null);
    }
    if (vote.expiresAt() <= nowMs || !isMemberInTx(conn, meta.raidSerial(), vote.targetId())) {
      L008TimeoutAndVoteCoordinator.deleteKickVoteInTx(conn, meta.raidSerial());
      recordKickCooldownsInTx(conn, meta.raidSerial(), vote.initiatorId(), vote.targetId(), nowMs);
      return new GuardedOutcome(1, 0, 0L, null);
    }
    if (meta.leaderId() == vote.targetId()) {
      L008TimeoutAndVoteCoordinator.deleteKickVoteInTx(conn, meta.raidSerial());
      recordKickCooldownsInTx(conn, meta.raidSerial(), vote.initiatorId(), vote.targetId(), nowMs);
      return new GuardedOutcome(RaidInstanceService.COND_INVALID_STATE, 0, 0L, null);
    }
    if (isAntiKickHardLockedInTx(conn, meta, nowMs)) {
      L008RaidGuardStore.snapshotMemberBeforeRemovalInTx(
          conn, meta.raidSerial(), vote.targetId(), minContrib, nowMs);
      return new GuardedOutcome(RaidInstanceService.COND_INVALID_STATE, 0, 0L, MSG_ANTIKICK_PROTECTED);
    }
    if (voterId == vote.targetId() || isDuplicateVoterOrAccountInTx(conn, meta.raidSerial(), vote, voterId)) {
      return new GuardedOutcome(1, 0, 0L, null);
    }
    return tallyVoteInTx(conn, meta, vote, voterId, req.approve(), minContrib, nowMs);
  }

  private static GuardedOutcome tallyVoteInTx(
      Connection conn, RaidMeta meta, FullVoteRow vote, int voterId,
      boolean approve, long minContrib, long nowMs) throws SQLException {
    int raidSerial = meta.raidSerial();
    if (meta.leaderId() == vote.targetId()) {
      L008TimeoutAndVoteCoordinator.deleteKickVoteInTx(conn, raidSerial);
      recordKickCooldownsInTx(conn, raidSerial, vote.initiatorId(), vote.targetId(), nowMs);
      return new GuardedOutcome(RaidInstanceService.COND_INVALID_STATE, 0, 0L, null);
    }
    Set<Integer> yes = L008TimeoutAndVoteCoordinator.parseVoterIds(vote.yesVoters());
    Set<Integer> no = L008TimeoutAndVoteCoordinator.parseVoterIds(vote.noVoters());
    Set<Integer> onlineEligibleIds =
        L008TimeoutAndVoteCoordinator.loadOnlineEligibleVoterIdsInTx(conn, raidSerial, vote.targetId());
    int onlineEligible = Math.max(1, onlineEligibleIds.size());
    if (approve) {
      yes.add(voterId);
      if (countActiveVoters(yes, onlineEligibleIds) * 2 > onlineEligible) {
        L008RaidGuardStore.snapshotMemberBeforeRemovalInTx(
            conn, raidSerial, vote.targetId(), minContrib, nowMs);
        deleteMemberInTx(conn, raidSerial, vote.targetId());
        L008TimeoutAndVoteCoordinator.deleteKickVoteInTx(conn, raidSerial);
        recordKickCooldownsInTx(conn, raidSerial, vote.initiatorId(), vote.targetId(), nowMs);
        return new GuardedOutcome(0, 1, vote.targetId(), null);
      }
    } else {
      no.add(voterId);
      if (countActiveVoters(no, onlineEligibleIds) * 2 >= onlineEligible) {
        L008TimeoutAndVoteCoordinator.deleteKickVoteInTx(conn, raidSerial);
        recordKickCooldownsInTx(conn, raidSerial, vote.initiatorId(), vote.targetId(), nowMs);
        return new GuardedOutcome(0, 2, vote.targetId(), null);
      }
    }
    upsertVoteInTx(conn, raidSerial, vote.initiatorId(), vote.targetId(),
        L008TimeoutAndVoteCoordinator.joinVoterIds(yes),
        L008TimeoutAndVoteCoordinator.joinVoterIds(no),
        vote.startedAt(), vote.expiresAt());
    return new GuardedOutcome(0, 0, vote.targetId(), null);
  }

  private static int countActiveVoters(Set<Integer> voters, Set<Integer> onlineEligibleIds) {
    int count = 0;
    for (int id : voters) {
      if (onlineEligibleIds.contains(id)) {
        count++;
      }
    }
    return count;
  }

  private static boolean isKickCooldownBlockedInTx(
      Connection conn, int raidSerial, int actorId, int targetId, long nowMs) throws SQLException {
    long initCd = L008RaidGuardStore.configuredKickInitiatorCooldownMs();
    if (initCd > 0L && L008RaidGuardStore.isKickCooldownActiveInTx(
        conn, raidSerial, L008RaidGuardStore.COOLDOWN_SCOPE_INITIATOR, actorId, nowMs)) {
      return true;
    }
    long targetCd = L008RaidGuardStore.configuredKickTargetCooldownMs();
    return targetCd > 0L && L008RaidGuardStore.isKickCooldownActiveInTx(
        conn, raidSerial, L008RaidGuardStore.COOLDOWN_SCOPE_TARGET, targetId, nowMs);
  }

  private static void recordKickCooldownsInTx(
      Connection conn, int raidSerial, int initiatorId, int targetId, long nowMs) throws SQLException {
    L008RaidGuardStore.recordKickCooldownInTx(
        conn, raidSerial, L008RaidGuardStore.COOLDOWN_SCOPE_INITIATOR,
        initiatorId, L008RaidGuardStore.configuredKickInitiatorCooldownMs(), nowMs);
    L008RaidGuardStore.recordKickCooldownInTx(
        conn, raidSerial, L008RaidGuardStore.COOLDOWN_SCOPE_TARGET,
        targetId, L008RaidGuardStore.configuredKickTargetCooldownMs(), nowMs);
  }

  private static boolean isAntiKickHardLockedInTx(Connection conn, RaidMeta meta, long nowMs)
      throws SQLException {
    boolean finalPhaseLocked = meta.maxPhases() > 0 && meta.currentPhase() >= meta.maxPhases() - 1;
    if (finalPhaseLocked) {
      return true;
    }
    GuardState guard = L008RaidGuardStore.loadGuardStateInTx(conn, meta.raidSerial());
    return guard != null && (guard.antikickLocked()
        || guard.bossHpRatioBps() <= guard.antikickThresholdBps()
        || nowMs < guard.settlementLockUntilMs());
  }

  private static boolean isDuplicateVoterOrAccountInTx(
      Connection conn, int raidSerial, FullVoteRow vote, int voterId) throws SQLException {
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
    String sql = "SELECT r.raid_serial, r.state, r.leader_id, r.current_phase, r.max_phases, m.is_delayed "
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
        return new RaidMeta(
            actualSerial, rs.getString(2), rs.getInt(3), rs.getInt(4), rs.getInt(5), rs.getInt(6) != 0);
      }
    }
  }

  private static boolean isMemberInTx(Connection conn, int raidSerial, int characterId)
      throws SQLException {
    String sql = "SELECT 1 FROM raid_member WHERE raid_serial=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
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

  private static FullVoteRow loadFullVoteInTx(Connection conn, int raidSerial) throws SQLException {
    if (!L008RaidGuardStore.hasTable(conn, "raid_kick_vote")) {
      return null;
    }
    String sql = "SELECT initiator_id, target_id, yes_voters, no_voters, started_at, expires_at "
        + "FROM raid_kick_vote WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new FullVoteRow(
            rs.getInt(1), rs.getInt(2), rs.getString(3), rs.getString(4),
            rs.getLong(5), rs.getLong(6));
      }
    }
  }

  private static void upsertVoteInTx(
      Connection conn, int raidSerial, int initiatorId, int targetId,
      String yesVoters, String noVoters, long startedAt, long expiresAt) throws SQLException {
    String sql = "INSERT INTO raid_kick_vote("
        + "raid_serial, initiator_id, target_id, yes_voters, no_voters, started_at, expires_at) "
        + "VALUES(?,?,?,?,?,?,?) "
        + "ON CONFLICT(raid_serial) DO UPDATE SET "
        + "initiator_id=excluded.initiator_id, target_id=excluded.target_id, "
        + "yes_voters=excluded.yes_voters, no_voters=excluded.no_voters, "
        + "started_at=excluded.started_at, expires_at=excluded.expires_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, initiatorId);
      ps.setInt(3, targetId);
      ps.setString(4, yesVoters);
      ps.setString(5, noVoters);
      ps.setLong(6, startedAt);
      ps.setLong(7, expiresAt);
      ps.executeUpdate();
    }
  }

  private static void deleteMemberInTx(Connection conn, int raidSerial, int characterId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "DELETE FROM raid_member WHERE raid_serial=? AND character_id=?")) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      ps.executeUpdate();
    }
  }

  private static KickRequest parseKickRequest(byte[] body) {
    if (body == null || body.length < 4) {
      return new KickRequest(0, 0);
    }
    PacketReader reader = new PacketReader(body);
    if (body.length >= 12) {
      int targetId = (int) reader.u64();
      int raidSerial = (int) reader.u32();
      return new KickRequest(targetId, Math.max(0, raidSerial));
    }
    int targetId = body.length >= 8 ? (int) reader.u64() : (int) reader.u32();
    return new KickRequest(targetId, 0);
  }

  private static VoteAnswerRequest parseVoteAnswerRequest(byte[] body) {
    if (body == null || body.length < 1) {
      return new VoteAnswerRequest(false, false, 0);
    }
    if (body.length >= 12) {
      PacketReader reader = new PacketReader(body);
      reader.u64();
      int vote = (int) reader.u32();
      int raidSerial = body.length >= 16 ? (int) reader.u32() : 0;
      return new VoteAnswerRequest(true, vote != 0, Math.max(0, raidSerial));
    }
    return new VoteAnswerRequest(true, body[0] != 0, 0);
  }

  private static void emitNoticeIfBlocked(String notice, Consumer<Packet> noticeSink) {
    if (notice == null || noticeSink == null) {
      return;
    }
    noticeSink.accept(buildRaidNoticePacket(RaidInstanceService.COND_INVALID_STATE, notice));
  }
}
