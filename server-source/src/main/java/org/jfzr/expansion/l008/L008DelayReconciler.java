// 【模块职责】统一团本失败重开延迟标记清零与超时成员驱逐口径，消除 member_state=0 与 is_delayed=1 冲突。
// 【上游入口与下游输出】通过 RaidInstanceService.setEventListener 监听失败/重开事件，或由超时驱逐入口调用。
// 【线程模型与不变量】所有写变更走 P12WaveStateDao.runAtomic；超时查询与删除严格共享 grace_expires_at_ms（无记录回退 cutoff）单一口径。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整超时判定或重开重置后运行 L008DisconnectDelayRejoinTest 与 PhaseEPvpRaidRegression。
package org.jfzr.expansion.l008;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.pvp.RaidInstanceService.RaidEvent;
import org.jfzr.pvp.RaidInstanceService.RaidEventListener;
import org.jfzr.pvp.RaidInstanceService.RaidEventType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L008DelayReconciler {
  private static final Logger log = LoggerFactory.getLogger(L008DelayReconciler.class);

  private record RaidLeaderState(int leaderId, String state) {}

  private record NextLeader(int characterId, long accountId) {}

  private L008DelayReconciler() {}

  public static RaidEventListener installEventListener(P12WaveStateDao dao) {
    RaidEventListener previous = RaidInstanceService.eventListener();
    RaidEventListener chained = event -> {
      if (previous != null) {
        previous.onEvent(event);
      }
      handleRaidEvent(dao, event);
    };
    RaidInstanceService.setEventListener(chained);
    return previous;
  }

  public static void handleRaidEvent(P12WaveStateDao dao, RaidEvent event) {
    if (dao == null || event == null || event.raidSerial() <= 0) {
      return;
    }
    RaidEventType type = event.type();
    if (type != RaidEventType.FAILED
        && type != RaidEventType.DISBANDED
        && type != RaidEventType.CLEARED) {
      return;
    }
    try {
      reconcileAfterFailOrRetry(dao, event.raidSerial());
    } catch (RuntimeException failure) {
      log.warn("[l008] reconcile on event={} raid={} failed: {}",
          type, event.raidSerial(), failure.getMessage());
    }
  }

  public static boolean retryFailedRaidAndReconcile(
      P12WaveStateDao dao, int raidSerial, int leaderId) {
    if (dao == null || raidSerial <= 0 || leaderId <= 0) {
      return false;
    }
    boolean retried = RaidInstanceService.retryFailedRaid(dao, raidSerial, leaderId);
    if (!retried) {
      return false;
    }
    reconcileAfterFailOrRetry(dao, raidSerial);
    return true;
  }

  public static int reconcileAfterFailOrRetry(P12WaveStateDao dao, int raidSerial) {
    if (dao == null || raidSerial <= 0) {
      return 0;
    }
    return dao.runAtomic(true, conn -> reconcileAtomic(conn, raidSerial));
  }

  public static List<Integer> findExpiredDelayedMemberIds(
      P12WaveStateDao dao, int raidSerial, long nowMs, long graceMs) {
    if (dao == null || raidSerial <= 0) {
      return List.of();
    }
    long effectiveNow = nowMs > 0L ? nowMs : System.currentTimeMillis();
    long cutoffMs = computeCutoffMs(effectiveNow, graceMs);
    try (Connection conn = dao.database().open()) {
      if (!L008DisconnectDelayManager.tableExists(conn, "raid_member")) {
        return List.of();
      }
      return queryExpiredMemberIds(conn, raidSerial, effectiveNow, cutoffMs);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query expired delayed raid members", failure);
    }
  }

  public static List<Integer> evictExpiredDelayedMembers(
      P12WaveStateDao dao, int raidSerial, long nowMs, long graceMs) {
    if (dao == null || raidSerial <= 0) {
      return List.of();
    }
    long effectiveNow = nowMs > 0L ? nowMs : System.currentTimeMillis();
    long cutoffMs = computeCutoffMs(effectiveNow, graceMs);
    return dao.runAtomic(true, conn ->
        evictExpiredAtomic(conn, raidSerial, effectiveNow, cutoffMs));
  }

  private static long computeCutoffMs(long nowMs, long graceMs) {
    long effectiveNow = nowMs > 0L ? nowMs : System.currentTimeMillis();
    long effectiveGrace = graceMs > 0L ? graceMs : L008DisconnectDelayManager.DEFAULT_GRACE_MS;
    return effectiveNow - effectiveGrace;
  }

  private static int reconcileAtomic(Connection conn, int raidSerial) throws SQLException {
    if (!L008DisconnectDelayManager.tableExists(conn, "raid_member")) {
      return 0;
    }
    int updated;
    String resetSql = "UPDATE raid_member "
        + "SET is_delayed = 0, logout_time_ms = 0, member_state = 1 "
        + "WHERE raid_serial = ?";
    try (PreparedStatement ps = conn.prepareStatement(resetSql)) {
      ps.setInt(1, raidSerial);
      updated = ps.executeUpdate();
    }
    if (L008DisconnectDelayManager.tableExists(conn, L008DisconnectDelayManager.TABLE_DELAY_SESSION)) {
      try (PreparedStatement del = conn.prepareStatement(
          "DELETE FROM l008_raid_delay_session WHERE raid_serial = ?")) {
        del.setInt(1, raidSerial);
        del.executeUpdate();
      }
    }
    return updated;
  }

  private static List<Integer> evictExpiredAtomic(
      Connection conn, int raidSerial, long nowMs, long cutoffMs) throws SQLException {
    if (!L008DisconnectDelayManager.tableExists(conn, "raid_member")
        || !L008DisconnectDelayManager.tableExists(conn, "raid_instance")) {
      return List.of();
    }
    List<Integer> expired = queryExpiredMemberIds(conn, raidSerial, nowMs, cutoffMs);
    if (expired.isEmpty()) {
      return List.of();
    }
    RaidLeaderState leaderState = loadRaidLeaderState(conn, raidSerial);
    boolean leaderEvicted = leaderState != null && expired.contains(leaderState.leaderId());

    deleteDelayedMembersInTx(conn, raidSerial, expired);
    deleteDelaySessionsForMembers(conn, raidSerial, expired);
    if (leaderEvicted) {
      handleLeaderEvicted(conn, raidSerial, leaderState.state(), nowMs);
    }
    return expired;
  }

  private static void deleteDelayedMembersInTx(
      Connection conn, int raidSerial, List<Integer> memberIds) throws SQLException {
    String deleteSql = "DELETE FROM raid_member "
        + "WHERE raid_serial = ? AND character_id = ? AND is_delayed = 1";
    try (PreparedStatement del = conn.prepareStatement(deleteSql)) {
      for (int characterId : memberIds) {
        del.setInt(1, raidSerial);
        del.setInt(2, characterId);
        del.executeUpdate();
      }
    }
  }

  private static List<Integer> queryExpiredMemberIds(
      Connection conn, int raidSerial, long nowMs, long cutoffMs) throws SQLException {
    boolean hasDelayTable = L008DisconnectDelayManager.tableExists(
        conn, L008DisconnectDelayManager.TABLE_DELAY_SESSION);
    if (hasDelayTable) {
      String sql = "SELECT m.character_id FROM raid_member m "
          + "LEFT JOIN l008_raid_delay_session d "
          + "ON d.raid_serial = m.raid_serial AND d.character_id = m.character_id "
          + "WHERE m.raid_serial = ? AND m.is_delayed = 1 "
          + "AND ((d.grace_expires_at_ms IS NOT NULL AND d.grace_expires_at_ms <= ?) "
          + "OR (d.grace_expires_at_ms IS NULL AND m.logout_time_ms > 0 AND m.logout_time_ms <= ?)) "
          + "ORDER BY m.logout_time_ms ASC, m.character_id ASC";
      return collectExpiredIds(conn, sql, raidSerial, nowMs, cutoffMs, true);
    }
    String fallbackSql = "SELECT character_id FROM raid_member "
        + "WHERE raid_serial = ? AND is_delayed = 1 AND logout_time_ms > 0 AND logout_time_ms <= ? "
        + "ORDER BY logout_time_ms ASC, character_id ASC";
    return collectExpiredIds(conn, fallbackSql, raidSerial, nowMs, cutoffMs, false);
  }

  private static List<Integer> collectExpiredIds(
      Connection conn, String sql, int raidSerial, long nowMs, long cutoffMs, boolean withGrace)
      throws SQLException {
    List<Integer> ids = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      if (withGrace) {
        ps.setLong(2, nowMs);
        ps.setLong(3, cutoffMs);
      } else {
        ps.setLong(2, cutoffMs);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          ids.add(rs.getInt(1));
        }
      }
    }
    return ids;
  }

  private static void deleteDelaySessionsForMembers(
      Connection conn, int raidSerial, List<Integer> memberIds) throws SQLException {
    if (!L008DisconnectDelayManager.tableExists(conn, L008DisconnectDelayManager.TABLE_DELAY_SESSION)) {
      return;
    }
    String sql = "DELETE FROM l008_raid_delay_session WHERE raid_serial = ? AND character_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int characterId : memberIds) {
        ps.setInt(1, raidSerial);
        ps.setInt(2, characterId);
        ps.executeUpdate();
      }
    }
  }

  private static RaidLeaderState loadRaidLeaderState(Connection conn, int raidSerial)
      throws SQLException {
    String sql = "SELECT leader_id, state FROM raid_instance WHERE raid_serial = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new RaidLeaderState(rs.getInt(1), rs.getString(2));
      }
    }
  }

  private static void handleLeaderEvicted(
      Connection conn, int raidSerial, String raidState, long nowMs) throws SQLException {
    NextLeader next = findNextRemainingMember(conn, raidSerial);
    if (next != null) {
      transferLeader(conn, raidSerial, next, nowMs);
      return;
    }
    String terminalState = "IN_PROGRESS".equals(raidState) ? "FAILED" : "DISBANDED";
    String sql = "UPDATE raid_instance SET state = ?, is_recruit = 0, updated_at = ? "
        + "WHERE raid_serial = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, terminalState);
      ps.setLong(2, nowMs);
      ps.setInt(3, raidSerial);
      ps.executeUpdate();
    }
  }

  private static NextLeader findNextRemainingMember(Connection conn, int raidSerial)
      throws SQLException {
    String sql = "SELECT character_id, account_id FROM raid_member WHERE raid_serial = ? "
        + "ORDER BY is_delayed ASC, joined_at ASC, character_id ASC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new NextLeader(rs.getInt(1), rs.getLong(2));
      }
    }
  }

  private static void transferLeader(
      Connection conn, int raidSerial, NextLeader next, long nowMs) throws SQLException {
    String raidSql = "UPDATE raid_instance SET leader_id = ?, leader_account_id = ?, updated_at = ? "
        + "WHERE raid_serial = ?";
    try (PreparedStatement ps = conn.prepareStatement(raidSql)) {
      ps.setInt(1, next.characterId());
      ps.setLong(2, next.accountId());
      ps.setLong(3, nowMs);
      ps.setInt(4, raidSerial);
      ps.executeUpdate();
    }
    String memberSql = "UPDATE raid_member "
        + "SET is_leader = CASE WHEN character_id = ? THEN 1 ELSE 0 END "
        + "WHERE raid_serial = ?";
    try (PreparedStatement ps = conn.prepareStatement(memberSql)) {
      ps.setInt(1, next.characterId());
      ps.setInt(2, raidSerial);
      ps.executeUpdate();
    }
  }
}
