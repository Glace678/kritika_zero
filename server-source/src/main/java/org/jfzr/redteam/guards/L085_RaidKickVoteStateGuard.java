// 【模块职责】团本投票踢人状态机防御胶囊：同事务复核队长/团本状态、活跃成员交集重算计票、离队/断线清理选票与孤儿队长兜底。
// 【上游入口与下游输出】供 RaidInstanceService.handleAnswerKick / onDisconnectRaidAtomic 与 RaidInstanceStore.leaveRaidWithOutcome 接线调用，复用现有 SQLite 表。
// 【线程模型与不变量】无状态辅助类；写路径全部运行在 P12WaveStateDao.runAtomic 写事务内，确保 raid_instance.leader_id 恒指向存活成员且无僵尸票。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动后执行 python3 server-source/build.py 与 org.jfzr.redteam.race.WorldBossRaidRewardRaceTest 验证四项不变量。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.pvp.RaidInstanceService;

public final class L085_RaidKickVoteStateGuard {
  public static final int VOTE_RESULT_PENDING = 0;
  public static final int VOTE_RESULT_PASSED = 1;
  public static final int VOTE_RESULT_REJECTED = 2;
  private static final int MIN_MEMBERS_FOR_VOTE = 3;

  private record RaidStateInfo(String state, int leaderId) {}

  private record NextLeader(int characterId, long accountId) {}

  private record KickVoteRecord(
      int raidSerial, int initiatorId, int targetId, String yesVoters,
      String noVoters, long startedAt, long expiresAt) {}

  private L085_RaidKickVoteStateGuard() {}

  public static void handleGuardedAnswerKick(
      P12WaveStateDao dao, int voterId, byte[] body, Map<String, Object> overrides) {
    if (dao == null || overrides == null) {
      return;
    }
    if (voterId <= 0 || body == null || body.length < 1) {
      writeVoteOverrides(overrides, 1, VOTE_RESULT_PENDING, 0);
      return;
    }
    boolean approve = body[0] != 0;
    int[] res = {0, VOTE_RESULT_PENDING, 0}; // [ok, voteResult, targetId]
    int[] raidHolder = {0};
    dao.runAtomic(true, conn -> {
      executeGuardedVoteInTx(conn, voterId, approve, res, raidHolder);
      return null;
    });
    if (res[0] == 1 && res[1] == VOTE_RESULT_PASSED) {
      emitKickedEvent(raidHolder[0], voterId, res[2]);
    }
    writeVoteOverrides(overrides, res[0] == 1 ? 0 : 1, res[1], res[2]);
  }

  public static void pruneVoteOnMemberExit(
      Connection conn, int raidSerial, int departedMemberId) throws SQLException {
    if (conn == null || raidSerial <= 0 || departedMemberId <= 0) {
      return;
    }
    if (!PvpMatchService.hasTable(conn, "raid_kick_vote")) {
      return;
    }
    KickVoteRecord vote = loadKickVote(conn, raidSerial);
    if (vote == null) {
      return;
    }
    if (departedMemberId == vote.targetId()) {
      deleteKickVote(conn, raidSerial);
      return;
    }
    Set<Integer> activeMembers = loadActiveMemberIds(conn, raidSerial);
    if (!activeMembers.contains(vote.targetId()) || activeMembers.size() < MIN_MEMBERS_FOR_VOTE) {
      deleteKickVote(conn, raidSerial);
      return;
    }
    Set<Integer> activeEligible = buildActiveEligibleVoters(activeMembers, vote.targetId());
    Set<Integer> yes = parseVoterIds(vote.yesVoters());
    Set<Integer> no = parseVoterIds(vote.noVoters());
    yes.remove(departedMemberId);
    no.remove(departedMemberId);
    yes.retainAll(activeEligible);
    no.retainAll(activeEligible);
    if (yes.isEmpty()) {
      deleteKickVote(conn, raidSerial);
      return;
    }
    String nextYes = joinVoterIds(yes);
    String nextNo = joinVoterIds(no);
    if (!nextYes.equals(vote.yesVoters()) || !nextNo.equals(vote.noVoters())) {
      upsertKickVote(
          conn, raidSerial, vote.initiatorId(), vote.targetId(),
          nextYes, nextNo, vote.startedAt(), vote.expiresAt());
    }
  }

  public static boolean ensureValidLeaderAfterRemoval(
      Connection conn, int raidSerial, int removedId, long now) throws SQLException {
    if (conn == null || raidSerial <= 0) {
      return false;
    }
    if (!PvpMatchService.hasTable(conn, "raid_instance")
        || !PvpMatchService.hasTable(conn, "raid_member")) {
      return false;
    }
    RaidStateInfo info = loadRaidStateInfo(conn, raidSerial);
    if (info == null) {
      return false;
    }
    if (info.leaderId() != removedId && isMember(conn, raidSerial, info.leaderId())) {
      return false;
    }
    NextLeader next = findNextMember(conn, raidSerial);
    if (next != null) {
      transferLeader(conn, raidSerial, next, now);
      return true;
    }
    String nextState = "IN_PROGRESS".equals(info.state()) ? "FAILED" : "DISBANDED";
    updateRaidTerminalState(conn, raidSerial, nextState, now);
    if (PvpMatchService.hasTable(conn, "raid_kick_vote")) {
      deleteKickVote(conn, raidSerial);
    }
    return true;
  }

  private static void executeGuardedVoteInTx(
      Connection conn, int voterId, boolean approve, int[] res, int[] raidHolder)
      throws SQLException {
    if (!hasVoteTables(conn)) {
      return;
    }
    int active = findActiveRaid(conn, voterId);
    if (active <= 0) {
      return;
    }
    KickVoteRecord vote = loadKickVote(conn, active);
    if (vote == null) {
      return;
    }
    long now = System.currentTimeMillis();
    if (vote.expiresAt() <= now) {
      deleteKickVote(conn, active);
      return;
    }
    RaidStateInfo stateInfo = loadRaidStateInfo(conn, active);
    Set<Integer> activeMembers = loadActiveMemberIds(conn, active);
    if (isVoteInvalidated(stateInfo, activeMembers, vote.targetId())) {
      deleteKickVote(conn, active);
      raidHolder[0] = active;
      res[0] = 0;
      res[1] = VOTE_RESULT_REJECTED;
      res[2] = vote.targetId();
      return;
    }
    if (voterId == vote.targetId() || !activeMembers.contains(voterId)) {
      return;
    }
    tallyGuardedVote(conn, active, vote, activeMembers, voterId, approve, now, res, raidHolder);
  }

  private static boolean isVoteInvalidated(
      RaidStateInfo stateInfo, Set<Integer> activeMembers, int targetId) {
    if (stateInfo == null || !"IN_PROGRESS".equals(stateInfo.state())) {
      return true;
    }
    if (!activeMembers.contains(targetId)) {
      return true;
    }
    return stateInfo.leaderId() == targetId;
  }

  private static void tallyGuardedVote(
      Connection conn, int raidSerial, KickVoteRecord vote, Set<Integer> activeMembers,
      int voterId, boolean approve, long now, int[] res, int[] raidHolder) throws SQLException {
    Set<Integer> activeEligible = buildActiveEligibleVoters(activeMembers, vote.targetId());
    Set<Integer> yes = parseVoterIds(vote.yesVoters());
    Set<Integer> no = parseVoterIds(vote.noVoters());
    yes.retainAll(activeEligible);
    no.retainAll(activeEligible);
    if (yes.contains(voterId) || no.contains(voterId)) {
      return;
    }
    if (approve) {
      yes.add(voterId);
    } else {
      no.add(voterId);
    }
    int eligible = Math.max(1, activeEligible.size());
    raidHolder[0] = raidSerial;
    res[0] = 1;
    res[2] = vote.targetId();
    if (yes.size() * 2 > eligible) {
      removeMember(conn, raidSerial, vote.targetId());
      ensureValidLeaderAfterRemoval(conn, raidSerial, vote.targetId(), now);
      deleteKickVote(conn, raidSerial);
      res[1] = VOTE_RESULT_PASSED;
      return;
    }
    if (no.size() * 2 >= eligible) {
      deleteKickVote(conn, raidSerial);
      res[1] = VOTE_RESULT_REJECTED;
      return;
    }
    upsertKickVote(
        conn, raidSerial, vote.initiatorId(), vote.targetId(),
        joinVoterIds(yes), joinVoterIds(no), vote.startedAt(), vote.expiresAt());
    res[1] = VOTE_RESULT_PENDING;
  }

  private static Set<Integer> buildActiveEligibleVoters(Set<Integer> activeMembers, int targetId) {
    Set<Integer> eligible = new LinkedHashSet<>(activeMembers);
    eligible.remove(targetId);
    return eligible;
  }

  private static boolean hasVoteTables(Connection conn) throws SQLException {
    return PvpMatchService.hasTable(conn, "raid_instance")
        && PvpMatchService.hasTable(conn, "raid_member")
        && PvpMatchService.hasTable(conn, "raid_kick_vote");
  }

  private static void writeVoteOverrides(
      Map<String, Object> overrides, int result, int voteResult, int targetId) {
    overrides.put("Result", result);
    overrides.put("VoteResult", voteResult);
    overrides.put("OidPlayer", (long) targetId);
  }

  private static void emitKickedEvent(int raidSerial, int voterId, int targetId) {
    RaidInstanceService.RaidEventListener listener = RaidInstanceService.eventListener();
    if (listener == null) {
      return;
    }
    listener.onEvent(new RaidInstanceService.RaidEvent(
        RaidInstanceService.RaidEventType.KICKED, raidSerial, voterId, targetId,
        "vote", System.currentTimeMillis()));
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

  private static RaidStateInfo loadRaidStateInfo(Connection conn, int raidSerial)
      throws SQLException {
    String sql = "SELECT state, leader_id FROM raid_instance WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new RaidStateInfo(rs.getString(1), rs.getInt(2)) : null;
      }
    }
  }

  private static Set<Integer> loadActiveMemberIds(Connection conn, int raidSerial)
      throws SQLException {
    Set<Integer> ids = new LinkedHashSet<>();
    String sql = "SELECT character_id FROM raid_member WHERE raid_serial=? "
        + "ORDER BY joined_at ASC, character_id ASC";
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

  private static boolean isMember(Connection conn, int raidSerial, int characterId)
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

  private static KickVoteRecord loadKickVote(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT raid_serial,initiator_id,target_id,yes_voters,no_voters,"
        + "started_at,expires_at FROM raid_kick_vote WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new KickVoteRecord(
            rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getString(4),
            rs.getString(5), rs.getLong(6), rs.getLong(7));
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
    try (PreparedStatement ps = conn.prepareStatement(
        "DELETE FROM raid_kick_vote WHERE raid_serial=?")) {
      ps.setInt(1, raidSerial);
      ps.executeUpdate();
    }
  }

  private static void removeMember(Connection conn, int raidSerial, int characterId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "DELETE FROM raid_member WHERE raid_serial=? AND character_id=?")) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      ps.executeUpdate();
    }
  }

  private static NextLeader findNextMember(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT character_id, account_id FROM raid_member "
        + "WHERE raid_serial=? ORDER BY joined_at ASC, character_id ASC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new NextLeader(rs.getInt(1), rs.getLong(2)) : null;
      }
    }
  }

  private static void transferLeader(
      Connection conn, int raidSerial, NextLeader next, long now) throws SQLException {
    String sql = "UPDATE raid_instance SET leader_id=?, leader_account_id=?, updated_at=? "
        + "WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, next.characterId());
      ps.setLong(2, next.accountId());
      ps.setLong(3, now);
      ps.setInt(4, raidSerial);
      ps.executeUpdate();
    }
    if (!TradeModels.columnExists(conn, "raid_member", "is_leader")) {
      return;
    }
    String syncSql = "UPDATE raid_member SET is_leader = CASE WHEN character_id=? THEN 1 ELSE 0 END "
        + "WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(syncSql)) {
      ps.setInt(1, next.characterId());
      ps.setInt(2, raidSerial);
      ps.executeUpdate();
    }
  }

  private static void updateRaidTerminalState(
      Connection conn, int raidSerial, String state, long now) throws SQLException {
    String sql = "UPDATE raid_instance SET state=?, is_recruit=0, updated_at=? WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, state);
      ps.setLong(2, now);
      ps.setInt(3, raidSerial);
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
