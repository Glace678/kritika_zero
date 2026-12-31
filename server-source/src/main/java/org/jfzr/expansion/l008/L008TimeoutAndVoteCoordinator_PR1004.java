// 【模块职责】拦截 0xD9CF 强制校验团长身份与服务端 180s 断线宽限阈值，并在成员离队/被踢/超时时维护投票活性。
// 【上游入口与下游输出】由路由层拦截 0xD9CF 并通过 RaidInstanceService.setEventListener 订阅团本事件，更新 SQLite 状态。
// 【线程模型与不变量】无状态协调器；所有变更走 P12WaveStateDao.runAtomic，延迟成员不计入在线法定投票分母。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿信任客户端 thresholdMs；修改后运行 L008AntiKickAndVoteGuardTest_PR1004。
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
import java.util.stream.Collectors;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.RaidInstanceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L008TimeoutAndVoteCoordinator_PR1004 {
  public static final String PROP_DISCONNECT_GRACE_MS = "jfzr.l008.disconnectGraceMs";
  private static final Logger log = LoggerFactory.getLogger(L008TimeoutAndVoteCoordinator_PR1004.class);

  private record TimeoutOutcome(int raidSerial, boolean authorized, List<Integer> removedIds) {}

  private record RaidLeaderState(int raidSerial, int leaderId, String state) {}

  record VoteRow(
      int raidSerial, int initiatorId, int targetId,
      String yesVoters, String noVoters, long startedAt, long expiresAt) {}

  private L008TimeoutAndVoteCoordinator_PR1004() {}

  public static long enforcedGraceMs() {
    long floor = RaidInstanceService.DEFAULT_DISCONNECT_GRACE_MS;
    String raw = System.getProperty(PROP_DISCONNECT_GRACE_MS);
    if (raw == null || raw.isBlank()) {
      return floor;
    }
    try {
      return Math.max(floor, Long.parseLong(raw.trim()));
    } catch (NumberFormatException ignored) {
      return floor;
    }
  }

  public static RaidInstanceService.RaidEventListener installEventListener(P12WaveStateDao dao) {
    RaidInstanceService.RaidEventListener previous = RaidInstanceService.eventListener();
    RaidInstanceService.RaidEventListener wrapped = event -> {
      if (previous != null) {
        previous.onEvent(event);
      }
      handleRaidEvent(dao, event);
    };
    RaidInstanceService.setEventListener(wrapped);
    return previous;
  }

  public static void handleRaidEvent(P12WaveStateDao dao, RaidInstanceService.RaidEvent event) {
    if (!L008RaidGuardStore_PR1004.isEnabled() || dao == null || event == null || event.raidSerial() <= 0) {
      return;
    }
    RaidInstanceService.RaidEventType type = event.type();
    if (type == RaidInstanceService.RaidEventType.DISBANDED
        || type == RaidInstanceService.RaidEventType.FAILED) {
      clearKickVote(dao, event.raidSerial());
      return;
    }
    if (type == RaidInstanceService.RaidEventType.LEFT
        || type == RaidInstanceService.RaidEventType.KICKED) {
      int affectedId = event.targetId() > 0 ? event.targetId() : event.actorId();
      if (affectedId > 0) {
        reconcileVoteOnMemberExit(dao, event.raidSerial(), affectedId);
      }
    }
  }

  public static void onMemberDelayedOrDisconnected(
      P12WaveStateDao dao, int raidSerial, int characterId) {
    if (!L008RaidGuardStore_PR1004.isEnabled() || dao == null || raidSerial <= 0 || characterId <= 0) {
      return;
    }
    reconcileVoteOnMemberExit(dao, raidSerial, characterId);
  }

  public static boolean handleRemoveTimeout(
      P12WaveStateDao dao, int actorId, byte[] ignoredClientBody,
      Map<String, Object> overrides, long nowMs) {
    if (!L008RaidGuardStore_PR1004.isEnabled()) {
      return false;
    }
    if (dao == null || overrides == null) {
      return true;
    }
    if (actorId <= 0) {
      writeTimeoutRejection(overrides);
      return true;
    }
    long now = nowMs > 0L ? nowMs : System.currentTimeMillis();
    long cutoffMs = now - enforcedGraceMs();
    long minContrib = L008RaidGuardStore_PR1004.configuredMinContribDamage();
    TimeoutOutcome outcome = dao.runAtomic(true, conn ->
        removeTimedOutInTx(conn, actorId, cutoffMs, minContrib, now));
    if (outcome == null || !outcome.authorized()) {
      writeTimeoutRejection(overrides);
      return true;
    }
    writeTimeoutSuccess(overrides, outcome.raidSerial(), outcome.removedIds());
    return true;
  }

  public static void reconcileVoteOnMemberExit(
      P12WaveStateDao dao, int raidSerial, int characterId) {
    if (dao == null || raidSerial <= 0 || characterId <= 0) {
      return;
    }
    dao.runAtomic(true, conn -> {
      reconcileKickVoteOnMemberExitInTx(conn, raidSerial, characterId);
      return null;
    });
  }

  public static int countOnlineEligibleVotersInTx(
      Connection conn, int raidSerial, int targetId) throws SQLException {
    String sql = "SELECT COUNT(*) FROM raid_member "
        + "WHERE raid_serial = ? AND is_delayed = 0 AND character_id != ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, targetId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  public static int countOnlineMembersInTx(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT COUNT(*) FROM raid_member WHERE raid_serial = ? AND is_delayed = 0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static void reconcileKickVoteOnMemberExitInTx(
      Connection conn, int raidSerial, int leavingCharId) throws SQLException {
    if (!L008RaidGuardStore_PR1004.tableExists(conn, "raid_kick_vote")) {
      return;
    }
    VoteRow vote = loadKickVoteInTx(conn, raidSerial);
    if (vote == null) {
      return;
    }
    if (vote.targetId() == leavingCharId) {
      deleteKickVoteInTx(conn, raidSerial);
      return;
    }
    Set<Integer> yes = parseVoterIds(vote.yesVoters());
    Set<Integer> no = parseVoterIds(vote.noVoters());
    boolean changed = yes.remove(leavingCharId) | no.remove(leavingCharId);
    if (!changed) {
      return;
    }
    if (yes.isEmpty() && no.isEmpty()) {
      deleteKickVoteInTx(conn, raidSerial);
      return;
    }
    updateKickVoteVotersInTx(conn, raidSerial, joinVoterIds(yes), joinVoterIds(no));
  }

  private static TimeoutOutcome removeTimedOutInTx(
      Connection conn, int actorId, long cutoffMs, long minContrib, long now) throws SQLException {
    L008RaidGuardStore_PR1004.ensureSchema(conn);
    if (!L008RaidGuardStore_PR1004.tableExists(conn, "raid_instance")
        || !L008RaidGuardStore_PR1004.tableExists(conn, "raid_member")) {
      return null;
    }
    RaidLeaderState raid = findActiveRaidForActorInTx(conn, actorId);
    if (raid == null) {
      return null;
    }
    if (raid.leaderId() != actorId) {
      log.warn("[l008] audit reject 0xD9CF non-leader actor={} leader={} raid={}",
          actorId, raid.leaderId(), raid.raidSerial());
      return new TimeoutOutcome(raid.raidSerial(), false, List.of());
    }
    List<Integer> timedOut = loadTimedOutMembersInTx(conn, raid.raidSerial(), cutoffMs);
    for (int memberId : timedOut) {
      L008RaidGuardStore_PR1004.snapshotSingleMemberContribInTx(
          conn, raid.raidSerial(), memberId, minContrib, now);
      deleteMemberInTx(conn, raid.raidSerial(), memberId);
      reconcileKickVoteOnMemberExitInTx(conn, raid.raidSerial(), memberId);
    }
    return new TimeoutOutcome(raid.raidSerial(), true, timedOut);
  }

  private static RaidLeaderState findActiveRaidForActorInTx(Connection conn, int actorId)
      throws SQLException {
    String sql = "SELECT r.raid_serial, r.leader_id, r.state "
        + "FROM raid_instance r JOIN raid_member m ON r.raid_serial = m.raid_serial "
        + "WHERE m.character_id = ? AND r.state IN ('RECRUITING', 'IN_PROGRESS') "
        + "ORDER BY r.raid_serial DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, actorId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new RaidLeaderState(rs.getInt(1), rs.getInt(2), rs.getString(3));
      }
    }
  }

  private static List<Integer> loadTimedOutMembersInTx(
      Connection conn, int raidSerial, long cutoffMs) throws SQLException {
    List<Integer> ids = new ArrayList<>();
    String sql = "SELECT character_id FROM raid_member "
        + "WHERE raid_serial = ? AND is_delayed = 1 "
        + "AND logout_time_ms > 0 AND logout_time_ms <= ? "
        + "ORDER BY character_id ASC";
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

  static void deleteMemberInTx(Connection conn, int raidSerial, int characterId)
      throws SQLException {
    String sql = "DELETE FROM raid_member WHERE raid_serial = ? AND character_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      ps.executeUpdate();
    }
  }

  static void upsertKickVoteInTx(
      Connection conn, int raidSerial, int initiatorId, int targetId,
      String yesVoters, String noVoters, long startedAt, long expiresAt) throws SQLException {
    String sql = "INSERT INTO raid_kick_vote("
        + "raid_serial, initiator_id, target_id, yes_voters, no_voters, started_at, expires_at) "
        + "VALUES(?,?,?,?,?,?,?) "
        + "ON CONFLICT(raid_serial) DO UPDATE SET "
        + "initiator_id = excluded.initiator_id, target_id = excluded.target_id, "
        + "yes_voters = excluded.yes_voters, no_voters = excluded.no_voters, "
        + "started_at = excluded.started_at, expires_at = excluded.expires_at";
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

  private static void clearKickVote(P12WaveStateDao dao, int raidSerial) {
    dao.runAtomic(true, conn -> {
      if (L008RaidGuardStore_PR1004.tableExists(conn, "raid_kick_vote")) {
        deleteKickVoteInTx(conn, raidSerial);
      }
      return null;
    });
  }

  static VoteRow loadKickVoteInTx(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT initiator_id, target_id, yes_voters, no_voters, started_at, expires_at "
        + "FROM raid_kick_vote WHERE raid_serial = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new VoteRow(
            raidSerial, rs.getInt(1), rs.getInt(2),
            rs.getString(3), rs.getString(4), rs.getLong(5), rs.getLong(6));
      }
    }
  }

  static void deleteKickVoteInTx(Connection conn, int raidSerial) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "DELETE FROM raid_kick_vote WHERE raid_serial = ?")) {
      ps.setInt(1, raidSerial);
      ps.executeUpdate();
    }
  }

  private static void updateKickVoteVotersInTx(
      Connection conn, int raidSerial, String yesVoters, String noVoters) throws SQLException {
    String sql = "UPDATE raid_kick_vote SET yes_voters = ?, no_voters = ? WHERE raid_serial = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, yesVoters);
      ps.setString(2, noVoters);
      ps.setInt(3, raidSerial);
      ps.executeUpdate();
    }
  }

  private static void writeTimeoutRejection(Map<String, Object> overrides) {
    overrides.put("Result", 1);
    overrides.put("ConditionResult", RaidInstanceService.COND_INVALID_STATE);
    overrides.put("RaidSerial", 0);
    overrides.put("RemovedCount", 0);
  }

  private static void writeTimeoutSuccess(
      Map<String, Object> overrides, int raidSerial, List<Integer> removed) {
    List<byte[]> encodedIds = new ArrayList<>(removed.size());
    for (int id : removed) {
      PacketWriter writer = new PacketWriter();
      writer.u64(id);
      encodedIds.add(writer.toByteArray());
    }
    overrides.put("Result", 0);
    overrides.put("RaidSerial", raidSerial);
    overrides.put("TimeoutMembers", P12BinaryWireCodec.ContainerPayload.arrayOf(encodedIds, 0));
    overrides.put("RemovedCount", removed.size());
  }

  static Set<Integer> parseVoterIds(String raw) {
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

  static String joinVoterIds(Set<Integer> ids) {
    return ids.stream().map(String::valueOf).collect(Collectors.joining(","));
  }
}
