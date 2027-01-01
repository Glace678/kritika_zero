// 【模块职责】增强版 L085 团本孤儿队长防护与零成员空团复活拦截防御胶囊，补齐移交清票、投票复核、空团终态清零与重启成员资格校验。
// 【上游入口与下游输出】供 RaidInstanceService.handleChangeLeader / handleAnswerKick / handleLifecycleOpcode 与 RaidInstanceStore 接线调用，复用现有 SQLite 表。
// 【线程模型与不变量】无状态辅助类；写路径全部在 P12WaveStateDao.runAtomic 写事务内原子执行，保证 leader_id 恒指向存活成员且 0 成员空团不可复活。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后执行 python3 server-source/build.py 与 org.jfzr.redteam.race.L085_RaidOrphanLeaderAndEmptyReviveTest 验证全量不变量。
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

public final class L085_RaidLeaderAndReviveV2Guard {
  public static final int VOTE_RESULT_PENDING = 0;
  public static final int VOTE_RESULT_PASSED = 1;
  public static final int VOTE_RESULT_REJECTED = 2;
  private static final int MIN_MEMBERS_FOR_VOTE = 3;

  private record RaidStateInfo(String state, int leaderId) {}

  private record MemberCandidate(int characterId, long accountId, boolean delayed) {}

  private record KickVoteRecord(
      int raidSerial, int initiatorId, int targetId, String yesVoters,
      String noVoters, long startedAt, long expiresAt) {}

  private L085_RaidLeaderAndReviveV2Guard() {}

  public static void handleGuardedChangeLeader(
      P12WaveStateDao dao, int actorId, int targetId, Map<String, Object> overrides) {
    if (dao == null || overrides == null) {
      return;
    }
    if (actorId <= 0 || targetId <= 0 || targetId == actorId) {
      writeLeaderOverrides(overrides, false, 0, 0L);
      return;
    }
    long[] out = {0L, 0L};
    dao.runAtomic(true, conn -> {
      executeGuardedChangeLeaderInTx(conn, actorId, targetId, System.currentTimeMillis(), out);
      return null;
    });
    boolean ok = out[0] > 0L;
    if (ok) {
      emitEvent(RaidInstanceService.RaidEventType.LEADER_CHANGED, (int) out[0], actorId, targetId, "");
    }
    writeLeaderOverrides(overrides, ok, (int) out[0], out[1]);
  }

  public static boolean clearKickVoteTargeting(
      Connection conn, int raidSerial, int newLeaderId) throws SQLException {
    if (conn == null || raidSerial <= 0 || newLeaderId <= 0
        || !PvpMatchService.hasTable(conn, "raid_kick_vote")) {
      return false;
    }
    return executeTwoIntUpdate(
        conn, "DELETE FROM raid_kick_vote WHERE raid_serial=? AND target_id=?",
        raidSerial, newLeaderId) > 0;
  }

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
    int[] res = {0, VOTE_RESULT_PENDING, 0};
    int[] raidHolder = {0};
    dao.runAtomic(true, conn -> {
      executeGuardedVoteInTx(conn, voterId, approve, res, raidHolder);
      return null;
    });
    if (res[0] == 1 && res[1] == VOTE_RESULT_PASSED) {
      emitEvent(RaidInstanceService.RaidEventType.KICKED, raidHolder[0], voterId, res[2], "vote");
    }
    int resultCode = res[0] == 1 ? 0 : 1;
    writeVoteOverrides(overrides, resultCode, res[1], res[2]);
  }

  public static boolean ensureValidLeaderAfterRemoval(
      Connection conn, int raidSerial, int removedId, long now) throws SQLException {
    if (conn == null || raidSerial <= 0 || !hasCoreTables(conn)) {
      return false;
    }
    RaidStateInfo info = loadRaidStateInfo(conn, raidSerial);
    if (info == null) {
      return false;
    }
    if (info.leaderId() != removedId && isMember(conn, raidSerial, info.leaderId())) {
      return false;
    }
    MemberCandidate next = findNextMember(conn, raidSerial);
    if (next != null) {
      applyLeaderTransfer(conn, raidSerial, next.characterId(), next.accountId(), now);
      clearKickVoteTargeting(conn, raidSerial, next.characterId());
      return true;
    }
    String terminalState = "IN_PROGRESS".equals(info.state()) ? "FAILED" : "DISBANDED";
    markEmptyTerminalState(conn, raidSerial, terminalState, now);
    return true;
  }

  public static void markEmptyTerminalState(
      Connection conn, int raidSerial, String terminalState, long now) throws SQLException {
    if (conn == null || raidSerial <= 0) {
      return;
    }
    if (!"FAILED".equals(terminalState) && !"DISBANDED".equals(terminalState)) {
      throw new IllegalArgumentException("Unsupported terminal raid state: " + terminalState);
    }
    if (!PvpMatchService.hasTable(conn, "raid_instance")) {
      return;
    }
    String sql = "UPDATE raid_instance SET state=?, leader_id=0, leader_account_id=0, "
        + "is_recruit=0, updated_at=? WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, terminalState);
      ps.setLong(2, now);
      ps.setInt(3, raidSerial);
      ps.executeUpdate();
    }
    if (PvpMatchService.hasTable(conn, "raid_kick_vote")) {
      executeIntUpdate(conn, "DELETE FROM raid_kick_vote WHERE raid_serial=?", raidSerial);
    }
  }

  public static boolean guardRetryFailedRaid(
      Connection conn, int raidSerial, int actorId, long now) throws SQLException {
    if (conn == null || raidSerial <= 0 || actorId <= 0 || !hasCoreTables(conn)) {
      return false;
    }
    int memberCount = queryInt(conn, "SELECT COUNT(*) FROM raid_member WHERE raid_serial=?", raidSerial);
    if (!isMember(conn, raidSerial, actorId) || memberCount <= 0) {
      return false;
    }
    String sql = "UPDATE raid_instance SET state='RECRUITING', current_phase=0, progress_point=0, "
        + "is_recruit=1, updated_at=? WHERE raid_serial=? AND leader_id=? AND state='FAILED'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, now);
      ps.setInt(2, raidSerial);
      ps.setInt(3, actorId);
      if (ps.executeUpdate() != 1) {
        return false;
      }
    }
    resetMembersAndTransientState(conn, raidSerial);
    return true;
  }

  private static void executeGuardedChangeLeaderInTx(
      Connection conn, int actorId, int targetId, long now, long[] out) throws SQLException {
    if (!hasCoreTables(conn)) {
      return;
    }
    int active = findActiveRaid(conn, actorId);
    if (active <= 0) {
      return;
    }
    RaidStateInfo info = loadRaidStateInfo(conn, active);
    if (info == null || info.leaderId() != actorId
        || (!"RECRUITING".equals(info.state()) && !"IN_PROGRESS".equals(info.state()))) {
      return;
    }
    MemberCandidate target = loadMemberCandidate(conn, active, targetId);
    if (target == null || target.delayed()) {
      return;
    }
    applyLeaderTransfer(conn, active, target.characterId(), target.accountId(), now);
    clearKickVoteTargeting(conn, active, target.characterId());
    out[0] = active;
    out[1] = target.accountId();
  }

  private static void executeGuardedVoteInTx(
      Connection conn, int voterId, boolean approve, int[] res, int[] raidHolder)
      throws SQLException {
    if (!hasCoreTables(conn) || !PvpMatchService.hasTable(conn, "raid_kick_vote")) {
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
      executeIntUpdate(conn, "DELETE FROM raid_kick_vote WHERE raid_serial=?", active);
      return;
    }
    RaidStateInfo stateInfo = loadRaidStateInfo(conn, active);
    Set<Integer> activeMembers = loadActiveMemberIds(conn, active);
    if (isVoteInvalidated(stateInfo, activeMembers, vote.targetId())) {
      executeIntUpdate(conn, "DELETE FROM raid_kick_vote WHERE raid_serial=?", active);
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
    if (activeMembers.size() < MIN_MEMBERS_FOR_VOTE || !activeMembers.contains(targetId)) {
      return true;
    }
    return stateInfo.leaderId() == targetId;
  }

  private static void tallyGuardedVote(
      Connection conn, int raidSerial, KickVoteRecord vote, Set<Integer> activeMembers,
      int voterId, boolean approve, long now, int[] res, int[] raidHolder) throws SQLException {
    Set<Integer> activeEligible = new LinkedHashSet<>(activeMembers);
    activeEligible.remove(vote.targetId());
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
      executeTwoIntUpdate(conn, "DELETE FROM raid_member WHERE raid_serial=? AND character_id=?",
          raidSerial, vote.targetId());
      ensureValidLeaderAfterRemoval(conn, raidSerial, vote.targetId(), now);
      executeIntUpdate(conn, "DELETE FROM raid_kick_vote WHERE raid_serial=?", raidSerial);
      res[1] = VOTE_RESULT_PASSED;
      return;
    }
    if (no.size() * 2 >= eligible) {
      executeIntUpdate(conn, "DELETE FROM raid_kick_vote WHERE raid_serial=?", raidSerial);
      res[1] = VOTE_RESULT_REJECTED;
      return;
    }
    upsertKickVote(
        conn, raidSerial, vote.initiatorId(), vote.targetId(),
        joinVoterIds(yes), joinVoterIds(no), vote.startedAt(), vote.expiresAt());
    res[1] = VOTE_RESULT_PENDING;
  }

  private static void resetMembersAndTransientState(Connection conn, int raidSerial)
      throws SQLException {
    executeIntUpdate(conn,
        "UPDATE raid_member SET damage_dealt=0, is_ready=0, in_waiting_village=0, "
            + "member_state=1, is_delayed=0, logout_time_ms=0 WHERE raid_serial=?", raidSerial);
    if (PvpMatchService.hasTable(conn, "raid_stage_state")) {
      executeIntUpdate(conn, "DELETE FROM raid_stage_state WHERE raid_serial=?", raidSerial);
    }
    if (PvpMatchService.hasTable(conn, "raid_kick_vote")) {
      executeIntUpdate(conn, "DELETE FROM raid_kick_vote WHERE raid_serial=?", raidSerial);
    }
  }

  private static void applyLeaderTransfer(
      Connection conn, int raidSerial, int newLeaderId, long newLeaderAccountId, long now)
      throws SQLException {
    String sql = "UPDATE raid_instance SET leader_id=?, leader_account_id=?, updated_at=? "
        + "WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, newLeaderId);
      ps.setLong(2, newLeaderAccountId);
      ps.setLong(3, now);
      ps.setInt(4, raidSerial);
      ps.executeUpdate();
    }
    if (TradeModels.columnExists(conn, "raid_member", "is_leader")) {
      executeTwoIntUpdate(conn,
          "UPDATE raid_member SET is_leader = CASE WHEN character_id=? THEN 1 ELSE 0 END "
              + "WHERE raid_serial=?", newLeaderId, raidSerial);
    }
  }

  private static boolean hasCoreTables(Connection conn) throws SQLException {
    return PvpMatchService.hasTable(conn, "raid_instance")
        && PvpMatchService.hasTable(conn, "raid_member");
  }

  private static void writeLeaderOverrides(
      Map<String, Object> overrides, boolean ok, int raidSerial, long accountId) {
    overrides.put("Result", ok ? 0 : 1);
    overrides.put("RaidSerial", ok ? raidSerial : 0);
    overrides.put("ChangeLeaderOidAccount", ok ? accountId : 0L);
  }

  private static void writeVoteOverrides(
      Map<String, Object> overrides, int result, int voteResult, int targetId) {
    overrides.put("Result", result);
    overrides.put("VoteResult", voteResult);
    overrides.put("OidPlayer", (long) targetId);
  }

  private static void emitEvent(
      RaidInstanceService.RaidEventType type, int raidSerial, int actorId, int targetId,
      String detail) {
    RaidInstanceService.RaidEventListener listener = RaidInstanceService.eventListener();
    if (listener != null) {
      listener.onEvent(new RaidInstanceService.RaidEvent(
          type, raidSerial, actorId, targetId, detail, System.currentTimeMillis()));
    }
  }

  private static int findActiveRaid(Connection conn, int characterId) throws SQLException {
    return queryInt(conn, "SELECT r.raid_serial FROM raid_instance r "
        + "JOIN raid_member m ON m.raid_serial=r.raid_serial "
        + "WHERE m.character_id=? AND r.state NOT IN ('CLEARED','DISBANDED') "
        + "ORDER BY r.raid_serial DESC LIMIT 1", characterId);
  }

  private static RaidStateInfo loadRaidStateInfo(Connection conn, int raidSerial)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT state, leader_id FROM raid_instance WHERE raid_serial=?")) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new RaidStateInfo(rs.getString(1), rs.getInt(2)) : null;
      }
    }
  }

  private static MemberCandidate loadMemberCandidate(
      Connection conn, int raidSerial, int characterId) throws SQLException {
    String delayedExpr = TradeModels.columnExists(conn, "raid_member", "is_delayed")
        ? "is_delayed" : "0";
    String sql = "SELECT character_id, account_id, " + delayedExpr
        + " FROM raid_member WHERE raid_serial=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new MemberCandidate(rs.getInt(1), rs.getLong(2), rs.getInt(3) != 0) : null;
      }
    }
  }

  private static MemberCandidate findNextMember(Connection conn, int raidSerial)
      throws SQLException {
    boolean hasDelayed = TradeModels.columnExists(conn, "raid_member", "is_delayed");
    String sql = "SELECT character_id, account_id, " + (hasDelayed ? "is_delayed" : "0")
        + " FROM raid_member WHERE raid_serial=? ORDER BY "
        + (hasDelayed ? "is_delayed ASC, " : "") + "joined_at ASC, character_id ASC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new MemberCandidate(rs.getInt(1), rs.getLong(2), rs.getInt(3) != 0) : null;
      }
    }
  }

  private static Set<Integer> loadActiveMemberIds(Connection conn, int raidSerial)
      throws SQLException {
    Set<Integer> ids = new LinkedHashSet<>();
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT character_id FROM raid_member WHERE raid_serial=? "
            + "ORDER BY joined_at ASC, character_id ASC")) {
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
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM raid_member WHERE raid_serial=? AND character_id=?")) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static int queryInt(Connection conn, String sql, int param) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, param);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void executeIntUpdate(Connection conn, String sql, int param)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, param);
      ps.executeUpdate();
    }
  }

  private static int executeTwoIntUpdate(Connection conn, String sql, int first, int second)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, first);
      ps.setInt(2, second);
      return ps.executeUpdate();
    }
  }

  private static KickVoteRecord loadKickVote(Connection conn, int raidSerial) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT raid_serial,initiator_id,target_id,yes_voters,no_voters,"
            + "started_at,expires_at FROM raid_kick_vote WHERE raid_serial=?")) {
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
