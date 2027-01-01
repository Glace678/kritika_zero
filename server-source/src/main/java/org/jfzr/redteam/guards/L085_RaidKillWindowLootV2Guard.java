// 【模块职责】L085 团本斩杀防黑奖池与缩编投票作废 V2 防御胶囊：补齐投票结算复核、退队/超时清票作废与贡献者保底解析。
// 【上游入口与下游输出】供 RaidInstanceService (handleKickMember/handleAnswerKick/handleRemoveTimeoutMembers/distributeLootAndLock) 与 RaidInstanceStore (pruneKickVoteOnMemberExit) 单行接线调用，复用既有 raid_* 表。
// 【线程模型与不变量】无状态工具类；所有写操作在 P12WaveStateDao.runAtomic 单写事务内完成；人数 < 3、斩杀期或目标有伤害贡献时立即作废投票并拒绝踢人；超时下限强制 >= 180_000L ms。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 与 org.jfzr.redteam.race.L085_RaidKillWindowAndShrinkBypassTest。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.redteam.guards.L085_RaidKillWindowKickGuard.ContributorSnapshot;
import org.jfzr.redteam.guards.L085_RaidKillWindowKickGuard.KickDecision;
import org.jfzr.redteam.guards.L085_RaidKillWindowKickGuard.RaidState;

public final class L085_RaidKillWindowLootV2Guard {
  public static final int MIN_MEMBERS_FOR_VOTE = 3;
  public static final int VOTE_RESULT_PENDING = 0;
  public static final int VOTE_RESULT_PASSED = 1;
  public static final int VOTE_RESULT_REJECTED = 2;
  public static final long MIN_DISCONNECT_GRACE_MS = L085_RaidKillWindowKickGuard.MIN_DISCONNECT_GRACE_MS;

  public static final String REASON_NO_ACTIVE_VOTE = "no_active_kick_vote";
  public static final String REASON_VOTE_EXPIRED = "kick_vote_expired";
  public static final String REASON_SHRINK_BELOW_MIN_MEMBERS = "kick_vote_voided_below_min_members";
  public static final String REASON_VOTER_NOT_ELIGIBLE = "voter_not_eligible";
  public static final String REASON_ALREADY_VOTED = "already_voted";

  private record KickVoteRecord(
      int raidSerial, int initiatorId, int targetId, String yesVoters,
      String noVoters, long startedAt, long expiresAt) {}

  private record VoteOutcome(KickDecision decision, int voteResult, int targetId) {}

  private L085_RaidKillWindowLootV2Guard() {}

  public static KickDecision handleGuardedKickMember(
      P12WaveStateDao dao, int actorId, byte[] body, Map<String, Object> overrides) {
    return L085_RaidKillWindowKickGuard.handleGuardedKickMember(dao, actorId, body, overrides);
  }

  public static ContributorSnapshot captureContributors(Connection conn, int raidSerial)
      throws SQLException {
    return L085_RaidKillWindowKickGuard.captureContributors(conn, raidSerial);
  }

  public static List<Integer> resolveProtectedLootRecipients(
      Connection conn, int raidSerial, ContributorSnapshot snapshot) throws SQLException {
    return L085_RaidKillWindowKickGuard.resolveProtectedContributors(conn, raidSerial, snapshot);
  }

  public static long sanitizeTimeoutThresholdMs(long clientRequestedMs) {
    return L085_RaidKillWindowKickGuard.sanitizeTimeoutThresholdMs(clientRequestedMs);
  }

  public static KickDecision handleGuardedAnswerKick(
      P12WaveStateDao dao, int voterId, byte[] body, Map<String, Object> overrides) {
    if (dao == null || overrides == null || voterId <= 0 || body == null || body.length < 1) {
      writeAnswerRejection(overrides, VOTE_RESULT_PENDING, 0, L085_RaidKillWindowKickGuard.REASON_INVALID_PARAMS);
      return KickDecision.deny(L085_RaidKillWindowKickGuard.REASON_INVALID_PARAMS);
    }
    boolean approve = body[0] != 0;
    VoteOutcome outcome = dao.runAtomic(true, conn -> executeGuardedAnswerInTx(conn, voterId, approve));
    if (outcome.decision().allowed()) {
      overrides.put("Result", 0);
      overrides.put("VoteResult", outcome.voteResult());
      overrides.put("OidPlayer", (long) outcome.targetId());
      return outcome.decision();
    }
    writeAnswerRejection(overrides, outcome.voteResult(), outcome.targetId(), outcome.decision().reason());
    return outcome.decision();
  }

  public static boolean pruneOrVoidKickVoteOnExit(
      Connection conn, int raidSerial, int departedMemberId) throws SQLException {
    if (conn == null || raidSerial <= 0 || departedMemberId <= 0
        || !PvpMatchService.hasTable(conn, "raid_kick_vote")) {
      return false;
    }
    KickVoteRecord vote = loadKickVote(conn, raidSerial);
    if (vote == null) {
      return false;
    }
    if (departedMemberId == vote.targetId()) {
      deleteKickVote(conn, raidSerial);
      return true;
    }
    Set<Integer> activeMembers = loadActiveMemberIds(conn, raidSerial);
    activeMembers.remove(departedMemberId);
    if (!activeMembers.contains(vote.targetId()) || activeMembers.size() < MIN_MEMBERS_FOR_VOTE) {
      deleteKickVote(conn, raidSerial);
      return true;
    }
    return pruneVoteBallots(conn, raidSerial, vote, activeMembers, departedMemberId);
  }

  public static void handleGuardedRemoveTimeout(
      P12WaveStateDao dao, int actorId, byte[] body, Map<String, Object> overrides) {
    if (dao == null || overrides == null || actorId <= 0) {
      writeTimeoutFailure(overrides);
      return;
    }
    long effectiveThresholdMs = parseAndSanitizeThreshold(body);
    int[] raidHolder = {0};
    List<Integer> removed = dao.runAtomic(true,
        conn -> executeGuardedRemoveTimeoutInTx(conn, actorId, effectiveThresholdMs, raidHolder));
    if (removed == null) {
      writeTimeoutFailure(overrides);
      return;
    }
    overrides.put("Result", 0);
    overrides.put("RaidSerial", raidHolder[0]);
    overrides.put("TimeoutMembers", P12BinaryWireCodec.ContainerPayload.arrayOf(encodeMemberIds(removed), 0));
    overrides.put("RemovedCount", removed.size());
    overrides.put("EffectiveThresholdMs", effectiveThresholdMs);
  }

  private static VoteOutcome executeGuardedAnswerInTx(Connection conn, int voterId, boolean approve)
      throws SQLException {
    if (!RaidInstanceService.hasRaidTable(conn) || !PvpMatchService.hasTable(conn, "raid_kick_vote")) {
      return rejectOutcome(L085_RaidKillWindowKickGuard.REASON_INVALID_STATE, VOTE_RESULT_PENDING, 0);
    }
    int active = findActiveRaid(conn, voterId);
    if (active <= 0) {
      return rejectOutcome(L085_RaidKillWindowKickGuard.REASON_INVALID_STATE, VOTE_RESULT_PENDING, 0);
    }
    KickVoteRecord vote = loadKickVote(conn, active);
    if (vote == null) {
      return rejectOutcome(REASON_NO_ACTIVE_VOTE, VOTE_RESULT_PENDING, 0);
    }
    if (vote.expiresAt() <= System.currentTimeMillis()) {
      deleteKickVote(conn, active);
      return rejectOutcome(REASON_VOTE_EXPIRED, VOTE_RESULT_REJECTED, vote.targetId());
    }
    RaidState detail = loadRaidState(conn, active);
    Set<Integer> activeMembers = loadActiveMemberIds(conn, active);
    String invalidReason = evaluateVoteInvalidation(conn, active, detail, activeMembers, vote.targetId());
    if (invalidReason != null) {
      deleteKickVote(conn, active);
      return rejectOutcome(invalidReason, VOTE_RESULT_REJECTED, vote.targetId());
    }
    if (voterId == vote.targetId() || !activeMembers.contains(voterId)) {
      return rejectOutcome(REASON_VOTER_NOT_ELIGIBLE, VOTE_RESULT_PENDING, vote.targetId());
    }
    return tallyVoteInTx(conn, active, vote, activeMembers, voterId, approve);
  }

  private static String evaluateVoteInvalidation(
      Connection conn, int raidSerial, RaidState detail, Set<Integer> activeMembers, int targetId)
      throws SQLException {
    if (detail == null || !"IN_PROGRESS".equals(detail.state())) {
      return L085_RaidKillWindowKickGuard.REASON_INVALID_STATE;
    }
    if (!activeMembers.contains(targetId)) {
      return L085_RaidKillWindowKickGuard.REASON_NOT_MEMBER;
    }
    if (detail.leaderId() == targetId) {
      return L085_RaidKillWindowKickGuard.REASON_CANNOT_KICK_LEADER;
    }
    if (activeMembers.size() < MIN_MEMBERS_FOR_VOTE) {
      return REASON_SHRINK_BELOW_MIN_MEMBERS;
    }
    KickDecision decision = L085_RaidKillWindowKickGuard.canKickInProgress(conn, raidSerial, targetId, detail);
    return decision.allowed() ? null : decision.reason();
  }

  private static VoteOutcome tallyVoteInTx(
      Connection conn, int raidSerial, KickVoteRecord vote, Set<Integer> activeMembers,
      int voterId, boolean approve) throws SQLException {
    Set<Integer> eligibleVoters = new LinkedHashSet<>(activeMembers);
    eligibleVoters.remove(vote.targetId());
    Set<Integer> yes = parseVoterIds(vote.yesVoters());
    Set<Integer> no = parseVoterIds(vote.noVoters());
    yes.retainAll(eligibleVoters);
    no.retainAll(eligibleVoters);
    if (yes.contains(voterId) || no.contains(voterId)) {
      return rejectOutcome(REASON_ALREADY_VOTED, VOTE_RESULT_PENDING, vote.targetId());
    }
    if (approve) {
      yes.add(voterId);
    } else {
      no.add(voterId);
    }
    int eligible = Math.max(1, eligibleVoters.size());
    if (yes.size() * 2 > eligible) {
      deleteMember(conn, raidSerial, vote.targetId());
      deleteKickVote(conn, raidSerial);
      return new VoteOutcome(KickDecision.allow(), VOTE_RESULT_PASSED, vote.targetId());
    }
    if (no.size() * 2 >= eligible) {
      deleteKickVote(conn, raidSerial);
      return new VoteOutcome(KickDecision.allow(), VOTE_RESULT_REJECTED, vote.targetId());
    }
    upsertKickVote(conn, raidSerial, vote.initiatorId(), vote.targetId(),
        joinVoterIds(yes), joinVoterIds(no), vote.startedAt(), vote.expiresAt());
    return new VoteOutcome(KickDecision.allow(), VOTE_RESULT_PENDING, vote.targetId());
  }

  private static boolean pruneVoteBallots(
      Connection conn, int raidSerial, KickVoteRecord vote,
      Set<Integer> activeMembers, int departedMemberId) throws SQLException {
    Set<Integer> activeEligible = new LinkedHashSet<>(activeMembers);
    activeEligible.remove(vote.targetId());
    Set<Integer> yes = parseVoterIds(vote.yesVoters());
    Set<Integer> no = parseVoterIds(vote.noVoters());
    yes.remove(departedMemberId);
    no.remove(departedMemberId);
    yes.retainAll(activeEligible);
    no.retainAll(activeEligible);
    if (yes.isEmpty()) {
      deleteKickVote(conn, raidSerial);
      return true;
    }
    String nextYes = joinVoterIds(yes);
    String nextNo = joinVoterIds(no);
    if (!nextYes.equals(vote.yesVoters()) || !nextNo.equals(vote.noVoters())) {
      upsertKickVote(conn, raidSerial, vote.initiatorId(), vote.targetId(),
          nextYes, nextNo, vote.startedAt(), vote.expiresAt());
    }
    return false;
  }

  private static List<Integer> executeGuardedRemoveTimeoutInTx(
      Connection conn, int actorId, long effectiveThresholdMs, int[] raidHolder) throws SQLException {
    if (!RaidInstanceService.hasRaidTable(conn)) {
      return null;
    }
    int active = findActiveRaid(conn, actorId);
    if (active <= 0) {
      return null;
    }
    RaidState detail = loadRaidState(conn, active);
    if (detail == null || detail.leaderId() != actorId) {
      return null;
    }
    raidHolder[0] = active;
    long now = System.currentTimeMillis();
    long cutoffMs = effectiveThresholdMs >= now ? 0L : now - effectiveThresholdMs;
    List<Integer> removed = new ArrayList<>();
    for (int memberId : loadTimedOutMemberIds(conn, active, cutoffMs)) {
      if (shouldProtectTimeoutMember(conn, active, memberId, detail)) {
        continue;
      }
      deleteMember(conn, active, memberId);
      pruneOrVoidKickVoteOnExit(conn, active, memberId);
      removed.add(memberId);
    }
    return removed;
  }

  private static boolean shouldProtectTimeoutMember(
      Connection conn, int raidSerial, int memberId, RaidState detail) throws SQLException {
    if (memberId == detail.leaderId()) {
      return true;
    }
    if (!"IN_PROGRESS".equals(detail.state())) {
      return false;
    }
    return !L085_RaidKillWindowKickGuard.canKickInProgress(conn, raidSerial, memberId, detail).allowed();
  }

  private static long parseAndSanitizeThreshold(byte[] body) {
    long requested = MIN_DISCONNECT_GRACE_MS;
    if (body != null && body.length >= 8) {
      requested = new PacketReader(body).u64();
    } else if (body != null && body.length >= 4) {
      requested = new PacketReader(body).u32();
    }
    return sanitizeTimeoutThresholdMs(requested);
  }

  private static List<byte[]> encodeMemberIds(List<Integer> ids) {
    List<byte[]> encoded = new ArrayList<>(ids.size());
    for (int id : ids) {
      PacketWriter writer = new PacketWriter();
      writer.u64(id);
      encoded.add(writer.toByteArray());
    }
    return encoded;
  }

  private static VoteOutcome rejectOutcome(String reason, int voteResult, int targetId) {
    return new VoteOutcome(KickDecision.deny(reason), voteResult, targetId);
  }

  private static void writeAnswerRejection(
      Map<String, Object> overrides, int voteResult, int targetId, String reason) {
    if (overrides == null) {
      return;
    }
    overrides.put("Result", 1);
    overrides.put("VoteResult", voteResult);
    overrides.put("OidPlayer", (long) targetId);
    overrides.put("RejectReason", reason);
  }

  private static void writeTimeoutFailure(Map<String, Object> overrides) {
    if (overrides == null) {
      return;
    }
    overrides.put("Result", 1);
    overrides.put("RaidSerial", 0);
    overrides.put("RemovedCount", 0);
  }

  private static int findActiveRaid(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT r.raid_serial FROM raid_instance r "
        + "JOIN raid_member m ON m.raid_serial=r.raid_serial "
        + "WHERE m.character_id=? AND r.state NOT IN ('CLEARED','DISBANDED') "
        + "ORDER BY r.raid_serial DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static RaidState loadRaidState(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT raid_serial, leader_id, state, current_phase, max_phases "
        + "FROM raid_instance WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new RaidState(rs.getInt(1), rs.getInt(2), rs.getString(3), rs.getInt(4), rs.getInt(5));
      }
    }
  }

  private static Set<Integer> loadActiveMemberIds(Connection conn, int raidSerial) throws SQLException {
    Set<Integer> ids = new LinkedHashSet<>();
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT character_id FROM raid_member WHERE raid_serial=? ORDER BY character_id ASC")) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          ids.add(rs.getInt(1));
        }
      }
    }
    return ids;
  }

  private static List<Integer> loadTimedOutMemberIds(Connection conn, int raidSerial, long cutoffMs)
      throws SQLException {
    String sql = "SELECT character_id FROM raid_member "
        + "WHERE raid_serial=? AND is_delayed=1 AND logout_time_ms > 0 AND logout_time_ms <= ? "
        + "ORDER BY logout_time_ms ASC, character_id ASC";
    List<Integer> ids = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setLong(2, cutoffMs);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          ids.add(rs.getInt(1));
        }
      }
    }
    return ids;
  }

  private static void deleteMember(Connection conn, int raidSerial, int characterId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "DELETE FROM raid_member WHERE raid_serial=? AND character_id=?")) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      ps.executeUpdate();
    }
  }

  private static KickVoteRecord loadKickVote(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT raid_serial,initiator_id,target_id,yes_voters,no_voters,"
        + "started_at,expires_at FROM raid_kick_vote WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new KickVoteRecord(rs.getInt(1), rs.getInt(2), rs.getInt(3),
            rs.getString(4), rs.getString(5), rs.getLong(6), rs.getLong(7));
      }
    }
  }

  private static void upsertKickVote(
      Connection conn, int raidSerial, int initiatorId, int targetId,
      String yesVoters, String noVoters, long startedAt, long expiresAt) throws SQLException {
    String sql = "INSERT INTO raid_kick_vote(raid_serial,initiator_id,target_id,yes_voters,"
        + "no_voters,started_at,expires_at) VALUES(?,?,?,?,?,?,?) "
        + "ON CONFLICT(raid_serial) DO UPDATE SET initiator_id=excluded.initiator_id,"
        + "target_id=excluded.target_id,yes_voters=excluded.yes_voters,no_voters=excluded.no_voters,"
        + "started_at=excluded.started_at,expires_at=excluded.expires_at";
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

  private static void deleteKickVote(Connection conn, int raidSerial) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("DELETE FROM raid_kick_vote WHERE raid_serial=?")) {
      ps.setInt(1, raidSerial);
      ps.executeUpdate();
    }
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
}
