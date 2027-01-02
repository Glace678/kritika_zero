// 【模块职责】强制钳制 0xD9CF 队长权限与 180s 宽限阈值，维护成员离队/超时后的投票活性与在线分母统计。
// 【上游入口与下游输出】由 L008AntiKickPolicyEngine 及 RaidInstanceService 事件监听器调用，经 P12WaveStateDao 读写团本表。
// 【线程模型与不变量】所有清理与超时移除在单次 runAtomic 写事务内完成；客户端 thresholdMs 永远被服务端忽略。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整宽限期或投票清理策略后运行 L008AntiKickAndVoteGuardTest。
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
import org.jfzr.pvp.RaidInstanceService.RaidEvent;
import org.jfzr.pvp.RaidInstanceService.RaidEventListener;
import org.jfzr.pvp.RaidInstanceService.RaidEventType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L008TimeoutAndVoteCoordinator {
  public static final String PROP_DISCONNECT_GRACE_MS = "jfzr.l008.disconnectGraceMs";
  private static final Logger log = LoggerFactory.getLogger(L008TimeoutAndVoteCoordinator.class);

  private record VoteRow(int initiatorId, int targetId, String yesVoters, String noVoters) {}

  private L008TimeoutAndVoteCoordinator() {}

  public static long enforcedDisconnectGraceMs() {
    long configured = RaidInstanceService.DEFAULT_DISCONNECT_GRACE_MS;
    String raw = System.getProperty(PROP_DISCONNECT_GRACE_MS);
    if (raw != null && !raw.isBlank()) {
      try {
        configured = Long.parseLong(raw.trim());
      } catch (NumberFormatException ignored) {
        configured = RaidInstanceService.DEFAULT_DISCONNECT_GRACE_MS;
      }
    }
    return Math.max(RaidInstanceService.DEFAULT_DISCONNECT_GRACE_MS, configured);
  }

  public static void handleRemoveTimeoutGuarded(
      P12WaveStateDao dao, int actorId, byte[] ignoredClientBody, Map<String, Object> overrides) {
    handleRemoveTimeoutGuarded(dao, actorId, ignoredClientBody, overrides, System.currentTimeMillis());
  }

  public static void handleRemoveTimeoutGuarded(
      P12WaveStateDao dao, int actorId, byte[] ignoredClientBody,
      Map<String, Object> overrides, long nowMs) {
    if (dao == null || overrides == null || actorId <= 0) {
      rejectTimeout(overrides);
      return;
    }
    L008RaidGuardStore.ensureSchema(dao);
    long enforcedGraceMs = enforcedDisconnectGraceMs();
    long cutoffMs = nowMs - enforcedGraceMs;
    long minContrib = L008RaidGuardStore.configuredMinContribDamage();
    int[] raidHolder = {0};
    List<Integer> removed = dao.runAtomic(true, conn -> executeRemoveTimeoutInTx(
        conn, actorId, cutoffMs, minContrib, nowMs, raidHolder));
    if (removed == null || removed.isEmpty()) {
      rejectTimeout(overrides);
      return;
    }
    List<byte[]> encodedIds = encodeMemberIds(removed);
    overrides.put("Result", 0);
    overrides.put("RaidSerial", raidHolder[0]);
    overrides.put("TimeoutMembers", P12BinaryWireCodec.ContainerPayload.arrayOf(encodedIds, 0));
    overrides.put("RemovedCount", removed.size());
  }

  public static RaidEventListener createEventListener(
      P12WaveStateDao dao, RaidEventListener delegate) {
    return event -> {
      try {
        handleRaidEvent(dao, event);
      } finally {
        if (delegate != null) {
          delegate.onEvent(event);
        }
      }
    };
  }

  public static void handleRaidEvent(P12WaveStateDao dao, RaidEvent event) {
    if (dao == null || event == null || event.raidSerial() <= 0) {
      return;
    }
    RaidEventType type = event.type();
    if (type == RaidEventType.DISBANDED || type == RaidEventType.FAILED || type == RaidEventType.CLEARED) {
      clearRaidVoteAndCooldowns(dao, event.raidSerial());
      return;
    }
    if (type == RaidEventType.LEADER_CHANGED) {
      int newLeaderId = event.targetId();
      if (newLeaderId > 0) {
        onLeaderChanged(dao, event.raidSerial(), newLeaderId);
      }
      return;
    }
    if (type == RaidEventType.LEFT || type == RaidEventType.KICKED) {
      int memberId = event.targetId() > 0 ? event.targetId() : event.actorId();
      if (memberId > 0) {
        onMemberRemoved(dao, event.raidSerial(), memberId);
      }
    }
  }

  public static void onLeaderChanged(P12WaveStateDao dao, int raidSerial, int newLeaderId) {
    if (dao == null || raidSerial <= 0 || newLeaderId <= 0) {
      return;
    }
    dao.runAtomic(true, conn -> {
      if (!L008RaidGuardStore.hasTable(conn, "raid_kick_vote")) {
        return null;
      }
      VoteRow vote = loadVoteRowInTx(conn, raidSerial);
      if (vote != null && vote.targetId() == newLeaderId) {
        deleteKickVoteInTx(conn, raidSerial);
      }
      return null;
    });
  }

  public static void onMemberRemoved(P12WaveStateDao dao, int raidSerial, int memberId) {
    if (dao == null || raidSerial <= 0 || memberId <= 0) {
      return;
    }
    dao.runAtomic(true, conn -> {
      onMemberRemovedInTx(conn, raidSerial, memberId);
      return null;
    });
  }

  public static void onMemberRemovedInTx(Connection conn, int raidSerial, int memberId)
      throws SQLException {
    if (!L008RaidGuardStore.hasTable(conn, "raid_kick_vote")) {
      return;
    }
    VoteRow vote = loadVoteRowInTx(conn, raidSerial);
    if (vote == null) {
      return;
    }
    if (vote.targetId() == memberId) {
      deleteKickVoteInTx(conn, raidSerial);
      return;
    }
    pruneVoterFromVoteInTx(conn, raidSerial, vote, memberId);
  }

  public static void onMemberDelayed(P12WaveStateDao dao, int raidSerial, int memberId) {
    if (dao == null || raidSerial <= 0 || memberId <= 0) {
      return;
    }
    dao.runAtomic(true, conn -> {
      if (!L008RaidGuardStore.hasTable(conn, "raid_kick_vote")) {
        return null;
      }
      VoteRow vote = loadVoteRowInTx(conn, raidSerial);
      if (vote != null && vote.targetId() != memberId) {
        pruneVoterFromVoteInTx(conn, raidSerial, vote, memberId);
      }
      return null;
    });
  }

  public static void clearKickVote(P12WaveStateDao dao, int raidSerial) {
    if (dao == null || raidSerial <= 0) {
      return;
    }
    dao.runAtomic(true, conn -> {
      deleteKickVoteInTx(conn, raidSerial);
      return null;
    });
  }

  public static void clearRaidVoteAndCooldowns(P12WaveStateDao dao, int raidSerial) {
    if (dao == null || raidSerial <= 0) {
      return;
    }
    dao.runAtomic(true, conn -> {
      deleteKickVoteInTx(conn, raidSerial);
      L008RaidGuardStore.clearRaidKickCooldownsInTx(conn, raidSerial);
      return null;
    });
  }

  public static int countOnlineMembersInTx(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT COUNT(*) FROM raid_member WHERE raid_serial=? AND is_delayed=0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  public static int countOnlineEligibleVotersInTx(Connection conn, int raidSerial, int targetId)
      throws SQLException {
    String sql = "SELECT COUNT(*) FROM raid_member "
        + "WHERE raid_serial=? AND is_delayed=0 AND character_id<>?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, targetId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static Set<Integer> loadOnlineEligibleVoterIdsInTx(Connection conn, int raidSerial, int targetId)
      throws SQLException {
    String sql = "SELECT character_id FROM raid_member "
        + "WHERE raid_serial=? AND is_delayed=0 AND character_id<>?";
    Set<Integer> ids = new LinkedHashSet<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, targetId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          ids.add(rs.getInt(1));
        }
      }
    }
    return ids;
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

  static void deleteKickVoteInTx(Connection conn, int raidSerial) throws SQLException {
    if (!L008RaidGuardStore.hasTable(conn, "raid_kick_vote")) {
      return;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "DELETE FROM raid_kick_vote WHERE raid_serial=?")) {
      ps.setInt(1, raidSerial);
      ps.executeUpdate();
    }
  }

  private static List<Integer> executeRemoveTimeoutInTx(
      Connection conn, int actorId, long cutoffMs, long minContrib, long nowMs, int[] raidHolder)
      throws SQLException {
    if (!L008RaidGuardStore.hasTable(conn, "raid_instance")
        || !L008RaidGuardStore.hasTable(conn, "raid_member")) {
      return null;
    }
    int active = findActiveRaidInTx(conn, actorId);
    if (active <= 0) {
      return null;
    }
    int leaderId = loadLeaderIdInTx(conn, active);
    if (leaderId <= 0 || leaderId != actorId) {
      log.warn("[l008] rejected non-leader 0xD9CF actor={} leader={} raid={}",
          actorId, leaderId, active);
      return null;
    }
    raidHolder[0] = active;
    List<Integer> timedOut = loadTimedOutMemberIdsInTx(conn, active, cutoffMs, leaderId);
    if (timedOut.isEmpty()) {
      return List.of();
    }
    for (int id : timedOut) {
      L008RaidGuardStore.snapshotMemberBeforeRemovalInTx(conn, active, id, minContrib, nowMs);
      deleteMemberInTx(conn, active, id);
      onMemberRemovedInTx(conn, active, id);
    }
    return timedOut;
  }

  private static void pruneVoterFromVoteInTx(
      Connection conn, int raidSerial, VoteRow vote, int memberId) throws SQLException {
    Set<Integer> yes = parseVoterIds(vote.yesVoters());
    Set<Integer> no = parseVoterIds(vote.noVoters());
    boolean changed = yes.remove(memberId) | no.remove(memberId);
    if (!changed) {
      return;
    }
    String sql = "UPDATE raid_kick_vote SET yes_voters=?, no_voters=? WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, joinVoterIds(yes));
      ps.setString(2, joinVoterIds(no));
      ps.setInt(3, raidSerial);
      ps.executeUpdate();
    }
  }

  private static int findActiveRaidInTx(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT m.raid_serial FROM raid_member m "
        + "JOIN raid_instance r ON r.raid_serial = m.raid_serial "
        + "WHERE m.character_id=? AND r.state IN ('RECRUITING', 'IN_PROGRESS') "
        + "ORDER BY r.raid_serial DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int loadLeaderIdInTx(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT leader_id FROM raid_instance WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static List<Integer> loadTimedOutMemberIdsInTx(
      Connection conn, int raidSerial, long cutoffMs, int leaderId) throws SQLException {
    String sql = "SELECT character_id FROM raid_member "
        + "WHERE raid_serial=? AND is_delayed=1 AND logout_time_ms>0 AND logout_time_ms<=? "
        + "AND character_id<>?";
    List<Integer> ids = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setLong(2, cutoffMs);
      ps.setInt(3, leaderId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          ids.add(rs.getInt(1));
        }
      }
    }
    return ids;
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

  private static VoteRow loadVoteRowInTx(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT initiator_id, target_id, yes_voters, no_voters "
        + "FROM raid_kick_vote WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new VoteRow(rs.getInt(1), rs.getInt(2), rs.getString(3), rs.getString(4));
      }
    }
  }

  private static List<byte[]> encodeMemberIds(List<Integer> ids) {
    List<byte[]> encoded = new ArrayList<>(ids.size());
    for (int id : ids) {
      PacketWriter w = new PacketWriter();
      w.u64(id);
      encoded.add(w.toByteArray());
    }
    return encoded;
  }

  private static void rejectTimeout(Map<String, Object> overrides) {
    if (overrides == null) {
      return;
    }
    overrides.put("Result", 1);
    overrides.put("RaidSerial", 0);
    overrides.put("RemovedCount", 0);
  }
}
