// 【模块职责】封装 L094 团本全员断线超时死锁的原子回收、单角色惰性对账与守护线程周期巡检防御胶囊。
// 【上游入口与下游输出】供 RaidInstanceService 重连/建团/入团前惰性对账及 ServerListenerRun/Bootstrap 周期与启动扫尾调用；下游直连 P12WaveStateDao 事务读写 raid_* 表。
// 【线程模型与不变量】无状态静态入口通过 dao.runAtomic(true, ...) 串行化 SQLite 写事务；宽限期内（<= graceMs）绝不误踢，空库绝不隐式建表，定时异常仅告警不中断调度。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后执行 python3 server-source/build.py 并运行 org.jfzr.loadlab.L094_RaidDisconnectDeadlockTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.pvp.RaidInstanceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Zero-conflict L094 defensive capsule that atomically reclaims expired delayed raid members and
 * disbands zombie IN_PROGRESS raids once all members exceed the disconnect grace window.
 */
public final class L094_RaidDisconnectDeadlockGuard {
  private static final Logger log =
      LoggerFactory.getLogger(L094_RaidDisconnectDeadlockGuard.class);

  public static final long DEFAULT_DISCONNECT_GRACE_MS =
      RaidInstanceService.DEFAULT_DISCONNECT_GRACE_MS;

  private L094_RaidDisconnectDeadlockGuard() {}

  public record SweepReport(
      int scannedRaids, int evictedMembers, int disbandedRaids, int leaderTransfers) {
    static SweepReport empty() {
      return new SweepReport(0, 0, 0, 0);
    }
  }

  public record ReconcileResult(
      boolean cleaned, int raidSerial, boolean raidDisbanded, int newLeaderId, String status) {
    static ReconcileResult noop(int raidSerial, String status) {
      return new ReconcileResult(false, raidSerial, false, 0, status);
    }
  }

  private record CandidateRaid(int raidSerial, int leaderId) {}

  private record MemberRow(int raidSerial, int leaderId, boolean delayed, long logoutTimeMs) {}

  private record NextLeader(int characterId, long accountId) {}

  private record KickVoteRow(
      int initiatorId, int targetId, String yesVoters, String noVoters,
      long startedAt, long expiresAt) {}

  private record SettlementOutcome(boolean disbanded, int newLeaderId) {}

  public static SweepReport sweepExpiredDelayedRaids(P12WaveStateDao dao) {
    return sweepExpiredDelayedRaids(dao, System.currentTimeMillis(), DEFAULT_DISCONNECT_GRACE_MS);
  }

  public static SweepReport sweepExpiredDelayedRaids(
      P12WaveStateDao dao, long nowMs, long graceMs) {
    if (dao == null) {
      return SweepReport.empty();
    }
    long safeGraceMs = Math.max(0L, graceMs);
    return dao.runAtomic(true, conn -> sweepExpiredDelayedRaidsInTx(conn, nowMs, safeGraceMs));
  }

  public static ReconcileResult reconcileCharacterBeforeRaidAction(
      P12WaveStateDao dao, int characterId) {
    return reconcileCharacterBeforeRaidAction(
        dao, characterId, System.currentTimeMillis(), DEFAULT_DISCONNECT_GRACE_MS);
  }

  public static ReconcileResult reconcileCharacterBeforeRaidAction(
      P12WaveStateDao dao, int characterId, long nowMs, long graceMs) {
    if (dao == null || characterId <= 0) {
      return ReconcileResult.noop(0, "INVALID_INPUT");
    }
    long safeGraceMs = Math.max(0L, graceMs);
    return dao.runAtomic(
        true, conn -> reconcileCharacterInTx(conn, characterId, nowMs, safeGraceMs));
  }

  public static ScheduledExecutorService startPeriodicSweeper(
      P12WaveStateDao dao, long intervalSec) {
    return startPeriodicSweeper(dao, intervalSec, DEFAULT_DISCONNECT_GRACE_MS);
  }

  public static ScheduledExecutorService startPeriodicSweeper(
      P12WaveStateDao dao, long intervalSec, long graceMs) {
    Objects.requireNonNull(dao, "dao");
    long safeIntervalSec = Math.max(1L, intervalSec);
    long safeGraceMs = Math.max(0L, graceMs);
    ScheduledExecutorService scheduler =
        Executors.newSingleThreadScheduledExecutor(
            runnable -> {
              Thread thread = new Thread(runnable, "l094-raid-disconnect-sweeper");
              thread.setDaemon(true);
              return thread;
            });
    scheduler.scheduleWithFixedDelay(
        () -> runSweepSafely(dao, safeGraceMs),
        safeIntervalSec,
        safeIntervalSec,
        TimeUnit.SECONDS);
    return scheduler;
  }

  private static void runSweepSafely(P12WaveStateDao dao, long graceMs) {
    try {
      SweepReport report = sweepExpiredDelayedRaids(dao, System.currentTimeMillis(), graceMs);
      if (report.evictedMembers() > 0 || report.disbandedRaids() > 0) {
        log.info(
            "[L094] swept expired delayed raids: scanned={} evicted={} disbanded={} transfers={}",
            report.scannedRaids(),
            report.evictedMembers(),
            report.disbandedRaids(),
            report.leaderTransfers());
      }
    } catch (Throwable failure) {
      log.warn("[L094] periodic raid disconnect sweep failed: {}", failure.toString());
    }
  }

  private static SweepReport sweepExpiredDelayedRaidsInTx(
      Connection conn, long nowMs, long graceMs) throws SQLException {
    if (!hasRaidTablesWithDelayColumns(conn)) {
      return SweepReport.empty();
    }
    List<CandidateRaid> candidates = loadCandidateRaids(conn, nowMs, graceMs);
    if (candidates.isEmpty()) {
      return SweepReport.empty();
    }
    int evictedMembers = 0;
    int disbandedRaids = 0;
    int leaderTransfers = 0;
    for (CandidateRaid raid : candidates) {
      List<Integer> expiredIds = loadExpiredMemberIds(conn, raid.raidSerial(), nowMs, graceMs);
      boolean leaderRemoved = removeExpiredMembers(conn, raid, expiredIds);
      evictedMembers += expiredIds.size();
      SettlementOutcome settlement = settleRaidAfterEviction(conn, raid.raidSerial(), leaderRemoved, nowMs);
      if (settlement.disbanded()) {
        disbandedRaids++;
      } else if (settlement.newLeaderId() > 0) {
        leaderTransfers++;
      }
    }
    return new SweepReport(candidates.size(), evictedMembers, disbandedRaids, leaderTransfers);
  }

  private static ReconcileResult reconcileCharacterInTx(
      Connection conn, int characterId, long nowMs, long graceMs) throws SQLException {
    if (!hasRaidTablesWithDelayColumns(conn)) {
      return ReconcileResult.noop(0, "SCHEMA_ABSENT");
    }
    MemberRow row = loadActiveInProgressMember(conn, characterId);
    if (row == null) {
      return ReconcileResult.noop(0, "NO_ACTIVE_IN_PROGRESS_RAID");
    }
    if (!row.delayed()) {
      return ReconcileResult.noop(row.raidSerial(), "MEMBER_ONLINE");
    }
    if (row.logoutTimeMs() <= 0L || (nowMs - row.logoutTimeMs()) <= graceMs) {
      return ReconcileResult.noop(row.raidSerial(), "WITHIN_GRACE_PERIOD");
    }
    deleteMember(conn, row.raidSerial(), characterId);
    pruneKickVoteOnMemberExit(conn, row.raidSerial(), characterId);
    boolean leaderRemoved = row.leaderId() == characterId;
    SettlementOutcome settlement =
        settleRaidAfterEviction(conn, row.raidSerial(), leaderRemoved, nowMs);
    return new ReconcileResult(
        true,
        row.raidSerial(),
        settlement.disbanded(),
        settlement.newLeaderId(),
        "EXPIRED_MEMBER_CLEANED");
  }

  private static boolean removeExpiredMembers(
      Connection conn, CandidateRaid raid, List<Integer> expiredIds) throws SQLException {
    boolean leaderRemoved = false;
    for (int memberId : expiredIds) {
      deleteMember(conn, raid.raidSerial(), memberId);
      pruneKickVoteOnMemberExit(conn, raid.raidSerial(), memberId);
      if (memberId == raid.leaderId()) {
        leaderRemoved = true;
      }
    }
    return leaderRemoved;
  }

  private static SettlementOutcome settleRaidAfterEviction(
      Connection conn, int raidSerial, boolean leaderRemoved, long nowMs) throws SQLException {
    int onlineCount = countMembersByDelay(conn, raidSerial, 0);
    int delayedCount = countMembersByDelay(conn, raidSerial, 1);
    if (onlineCount == 0 && delayedCount == 0) {
      disbandRaid(conn, raidSerial, nowMs);
      return new SettlementOutcome(true, 0);
    }
    if (onlineCount > 0 && leaderRemoved) {
      NextLeader next = findNextOnlineMember(conn, raidSerial);
      if (next != null) {
        transferLeader(conn, raidSerial, next, nowMs);
        return new SettlementOutcome(false, next.characterId());
      }
    }
    return new SettlementOutcome(false, 0);
  }

  private static boolean hasRaidTablesWithDelayColumns(Connection conn) throws SQLException {
    return tableExists(conn, "raid_instance")
        && tableExists(conn, "raid_member")
        && TradeModels.columnExists(conn, "raid_member", "is_delayed")
        && TradeModels.columnExists(conn, "raid_member", "logout_time_ms");
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static List<CandidateRaid> loadCandidateRaids(
      Connection conn, long nowMs, long graceMs) throws SQLException {
    String sql = "SELECT DISTINCT r.raid_serial, r.leader_id FROM raid_instance r "
        + "JOIN raid_member m ON m.raid_serial = r.raid_serial "
        + "WHERE r.state = 'IN_PROGRESS' AND m.is_delayed = 1 "
        + "AND m.logout_time_ms > 0 AND (? - m.logout_time_ms) > ? "
        + "ORDER BY r.raid_serial ASC";
    List<CandidateRaid> raids = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nowMs);
      ps.setLong(2, graceMs);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          raids.add(new CandidateRaid(rs.getInt(1), rs.getInt(2)));
        }
      }
    }
    return raids;
  }

  private static List<Integer> loadExpiredMemberIds(
      Connection conn, int raidSerial, long nowMs, long graceMs) throws SQLException {
    String sql = "SELECT character_id FROM raid_member "
        + "WHERE raid_serial = ? AND is_delayed = 1 "
        + "AND logout_time_ms > 0 AND (? - logout_time_ms) > ? "
        + "ORDER BY logout_time_ms ASC, character_id ASC";
    List<Integer> ids = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setLong(2, nowMs);
      ps.setLong(3, graceMs);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          ids.add(rs.getInt(1));
        }
      }
    }
    return ids;
  }

  private static MemberRow loadActiveInProgressMember(Connection conn, int characterId)
      throws SQLException {
    String sql = "SELECT r.raid_serial, r.leader_id, m.is_delayed, m.logout_time_ms "
        + "FROM raid_instance r JOIN raid_member m ON m.raid_serial = r.raid_serial "
        + "WHERE m.character_id = ? AND r.state = 'IN_PROGRESS' "
        + "ORDER BY r.raid_serial DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new MemberRow(
            rs.getInt(1), rs.getInt(2), rs.getInt(3) != 0, rs.getLong(4));
      }
    }
  }

  private static void deleteMember(Connection conn, int raidSerial, int characterId)
      throws SQLException {
    String sql = "DELETE FROM raid_member WHERE raid_serial = ? AND character_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      ps.executeUpdate();
    }
  }

  private static int countMembersByDelay(Connection conn, int raidSerial, int isDelayed)
      throws SQLException {
    String sql = "SELECT COUNT(*) FROM raid_member WHERE raid_serial = ? AND is_delayed = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, isDelayed);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static NextLeader findNextOnlineMember(Connection conn, int raidSerial)
      throws SQLException {
    String sql = "SELECT character_id, account_id FROM raid_member "
        + "WHERE raid_serial = ? AND is_delayed = 0 "
        + "ORDER BY joined_at ASC, character_id ASC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new NextLeader(rs.getInt(1), rs.getLong(2)) : null;
      }
    }
  }

  private static void transferLeader(
      Connection conn, int raidSerial, NextLeader next, long nowMs) throws SQLException {
    String sql = "UPDATE raid_instance SET leader_id = ?, leader_account_id = ?, updated_at = ? "
        + "WHERE raid_serial = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, next.characterId());
      ps.setLong(2, next.accountId());
      ps.setLong(3, nowMs);
      ps.setInt(4, raidSerial);
      ps.executeUpdate();
    }
    if (!TradeModels.columnExists(conn, "raid_member", "is_leader")) {
      return;
    }
    String syncSql = "UPDATE raid_member SET is_leader = CASE WHEN character_id = ? THEN 1 ELSE 0 END "
        + "WHERE raid_serial = ?";
    try (PreparedStatement ps = conn.prepareStatement(syncSql)) {
      ps.setInt(1, next.characterId());
      ps.setInt(2, raidSerial);
      ps.executeUpdate();
    }
  }

  private static void disbandRaid(Connection conn, int raidSerial, long nowMs)
      throws SQLException {
    String sql = "UPDATE raid_instance SET state = 'DISBANDED', is_recruit = 0, updated_at = ? "
        + "WHERE raid_serial = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nowMs);
      ps.setInt(2, raidSerial);
      ps.executeUpdate();
    }
    deleteByRaidSerialIfTableExists(conn, "raid_join_requester", raidSerial);
    deleteByRaidSerialIfTableExists(conn, "raid_join_invite", raidSerial);
    deleteByRaidSerialIfTableExists(conn, "raid_kick_vote", raidSerial);
  }

  private static void deleteByRaidSerialIfTableExists(
      Connection conn, String tableName, int raidSerial) throws SQLException {
    if (!tableExists(conn, tableName)) {
      return;
    }
    try (PreparedStatement ps =
        conn.prepareStatement("DELETE FROM " + tableName + " WHERE raid_serial = ?")) {
      ps.setInt(1, raidSerial);
      ps.executeUpdate();
    }
  }

  private static void pruneKickVoteOnMemberExit(
      Connection conn, int raidSerial, int characterId) throws SQLException {
    if (!tableExists(conn, "raid_kick_vote")) {
      return;
    }
    KickVoteRow vote = loadKickVote(conn, raidSerial);
    if (vote == null) {
      return;
    }
    if (vote.targetId() == characterId) {
      deleteByRaidSerialIfTableExists(conn, "raid_kick_vote", raidSerial);
      return;
    }
    String nextYes = stripVoterId(vote.yesVoters(), characterId);
    String nextNo = stripVoterId(vote.noVoters(), characterId);
    if (nextYes.equals(vote.yesVoters()) && nextNo.equals(vote.noVoters())) {
      return;
    }
    String updateSql = "UPDATE raid_kick_vote SET yes_voters = ?, no_voters = ? WHERE raid_serial = ?";
    try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
      ps.setString(1, nextYes);
      ps.setString(2, nextNo);
      ps.setInt(3, raidSerial);
      ps.executeUpdate();
    }
  }

  private static KickVoteRow loadKickVote(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT initiator_id, target_id, yes_voters, no_voters, started_at, expires_at "
        + "FROM raid_kick_vote WHERE raid_serial = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new KickVoteRow(
            rs.getInt(1), rs.getInt(2), rs.getString(3), rs.getString(4),
            rs.getLong(5), rs.getLong(6));
      }
    }
  }

  private static String stripVoterId(String raw, int characterId) {
    if (raw == null || raw.isBlank()) {
      return "";
    }
    String target = String.valueOf(characterId);
    StringBuilder builder = new StringBuilder();
    for (String part : raw.split(",")) {
      String trimmed = part.trim();
      if (trimmed.isEmpty() || target.equals(trimmed)) {
        continue;
      }
      if (builder.length() > 0) {
        builder.append(',');
      }
      builder.append(trimmed);
    }
    return builder.toString();
  }
}
