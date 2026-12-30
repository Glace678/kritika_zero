// 【模块职责】提供团本阶段推进 CAS 去重、终态不可逆保护、会话代际校验与断线 180s 宽限防御胶囊。
// 【上游入口与下游输出】供团本服务维护窗口 1 行委托接线与红队并发测试调用，读写团本 SQLite 表及幂等去重表。
// 【线程模型与不变量】所有库变更经 P12WaveStateDao.runAtomic 串行提交，会话令牌以 ConcurrentHashMap 原子校验。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持枚举态与 180s 宽限常量对齐，改动后运行 WorldBossRaidRewardRaceTest 验证。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.SoloRaidDirector;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.pvp.RaidInstanceService;

/**
 * Independent defense capsule closing multiplayer raid phase-replay (DEFECT-6),
 * terminal-state overwrite (DEFECT-7 Sub-A), and IN_PROGRESS disconnect hard-delete
 * with stale-session eviction (DEFECT-7 Sub-B).
 */
public final class L085_RaidPhaseAndLifecycleGuard {
  public static final long DEFAULT_DISCONNECT_GRACE_MS =
      RaidInstanceService.DEFAULT_DISCONNECT_GRACE_MS;
  public static final String STATE_RECRUITING = "RECRUITING";
  public static final String STATE_IN_PROGRESS = "IN_PROGRESS";
  public static final String STATE_CLEARED = "CLEARED";
  public static final String STATE_DISBANDED = "DISBANDED";
  public static final String STATE_FAILED = "FAILED";
  public static final String REASON_TERMINAL_STATE_LOCKED = "TERMINAL_STATE_LOCKED";

  private static final String DEDUP_TABLE_DDL =
      "CREATE TABLE IF NOT EXISTS l085_raid_phase_dedup ("
          + "raid_serial INTEGER NOT NULL, phase_number INTEGER NOT NULL, "
          + "stage_id TEXT NOT NULL, completed_at INTEGER NOT NULL, "
          + "PRIMARY KEY(raid_serial, phase_number))";
  private static final ConcurrentHashMap<Integer, SessionToken> ACTIVE_SESSIONS =
      new ConcurrentHashMap<>();

  public record SessionToken(Object sessionRef, long generation) {}
  public record PhaseAdvanceResult(boolean accepted, int nextPhase, int progressPoint, String reason) {}
  public record StageCompletionResult(
      boolean accepted, int nextPhase, int progressPoint, String reason,
      RaidInstanceService.StageStateSnapshot snapshot) {}
  public record LeaveGuardResult(
      boolean allowed, boolean removed, String stateBefore, String stateAfter,
      long newLeaderAccountId, String reason) {}
  public record DisconnectGuardResult(
      boolean sessionMatched, int delayedRaids, int removedRaids, String reason) {}
  private record RaidPhaseRow(int currentPhase, int maxPhases, String state, int progressPoint) {}
  private record RaidStateRow(String state, int leaderId) {}
  private record NextLeaderRow(int characterId, long accountId) {}

  private L085_RaidPhaseAndLifecycleGuard() {}

  public static PhaseAdvanceResult advancePhaseGuarded(
      P12WaveStateDao dao, int raidSerial, int expectedPhase, String stageId, int progressDelta) {
    if (dao == null || raidSerial <= 0 || expectedPhase < 1) {
      return new PhaseAdvanceResult(false, -1, 0, "invalid_parameters");
    }
    String safeStageId = stageId == null ? "" : stageId.trim();
    int delta = Math.max(0, progressDelta);
    try {
      return dao.runAtomic(true,
          conn -> advancePhaseAtomic(conn, raidSerial, expectedPhase, safeStageId, delta));
    } catch (BusinessRejectionException rejected) {
      return new PhaseAdvanceResult(false, -1, 0, rejected.getMessage());
    }
  }

  public static StageCompletionResult completeCurrentStageGuarded(
      P12WaveStateDao dao, int raidSerial, int expectedPhase, String stageId, int progressDelta) {
    PhaseAdvanceResult adv =
        advancePhaseGuarded(dao, raidSerial, expectedPhase, stageId, Math.max(1, progressDelta));
    if (!adv.accepted()) {
      return new StageCompletionResult(false, adv.nextPhase(), adv.progressPoint(), adv.reason(), null);
    }
    return new StageCompletionResult(true, adv.nextPhase(), adv.progressPoint(), adv.reason(),
        RaidInstanceService.syncStageStates(dao, raidSerial));
  }

  private static PhaseAdvanceResult advancePhaseAtomic(
      Connection conn, int raidSerial, int expectedPhase, String stageId, int delta)
      throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(DEDUP_TABLE_DDL);
    }
    RaidPhaseRow row = loadRaidPhaseRow(conn, raidSerial);
    if (row == null) {
      return new PhaseAdvanceResult(false, -1, 0, "raid_not_found");
    }
    if (!STATE_IN_PROGRESS.equals(row.state())) {
      return new PhaseAdvanceResult(false, row.currentPhase(), row.progressPoint(), "raid_not_in_progress");
    }
    if (row.currentPhase() != expectedPhase || expectedPhase > row.maxPhases()) {
      return new PhaseAdvanceResult(false, row.currentPhase(), row.progressPoint(), "phase_mismatch");
    }
    if (!stageId.isEmpty() && existsRow(conn,
        "SELECT 1 FROM l085_raid_phase_dedup WHERE raid_serial=? AND stage_id=? LIMIT 1",
        raidSerial, stageId)) {
      return new PhaseAdvanceResult(false, row.currentPhase(), row.progressPoint(), "stage_already_completed");
    }
    long now = System.currentTimeMillis();
    if (execUpdate(conn,
        "INSERT OR IGNORE INTO l085_raid_phase_dedup(raid_serial,phase_number,stage_id,completed_at) "
            + "VALUES(?,?,?,?)", raidSerial, expectedPhase, stageId, now) != 1) {
      return new PhaseAdvanceResult(false, row.currentPhase(), row.progressPoint(), "phase_already_completed");
    }
    int nextPhase = expectedPhase < row.maxPhases() ? expectedPhase + 1 : row.maxPhases();
    if (execUpdate(conn,
        "UPDATE raid_instance SET current_phase=?, progress_point=progress_point+?, updated_at=? "
            + "WHERE raid_serial=? AND state='IN_PROGRESS' AND current_phase=?",
        nextPhase, delta, now, raidSerial, expectedPhase) != 1) {
      throw new BusinessRejectionException("phase_mismatch");
    }
    int newProgress = row.progressPoint() + delta;
    upsertStageStateIfPresent(conn, raidSerial, expectedPhase, stageId, 2, newProgress, now);
    if (nextPhase > expectedPhase) {
      upsertStageStateIfPresent(conn, raidSerial, nextPhase, "", 1, newProgress, now);
    }
    return new PhaseAdvanceResult(true, nextPhase, newProgress, "OK");
  }

  public static LeaveGuardResult leaveRaidGuarded(
      P12WaveStateDao dao, int raidSerial, int characterId, long now) {
    if (dao == null || raidSerial <= 0 || characterId <= 0) {
      return new LeaveGuardResult(false, false, "", "", 0L, "INVALID_PARAMETERS");
    }
    long ts = now > 0L ? now : System.currentTimeMillis();
    return dao.runAtomic(true, conn -> leaveRaidAtomic(conn, raidSerial, characterId, ts));
  }

  private static LeaveGuardResult leaveRaidAtomic(
      Connection conn, int raidSerial, int characterId, long now) throws SQLException {
    RaidStateRow info = loadRaidStateRow(conn, raidSerial);
    if (info == null) {
      return new LeaveGuardResult(false, false, "", "", 0L, "RAID_NOT_FOUND");
    }
    if (isTerminalState(info.state())) {
      return new LeaveGuardResult(
          false, false, info.state(), info.state(), 0L, REASON_TERMINAL_STATE_LOCKED);
    }
    if (execUpdate(conn,
        "DELETE FROM raid_member WHERE raid_serial=? AND character_id=?", raidSerial, characterId) == 0) {
      return new LeaveGuardResult(false, false, info.state(), info.state(), 0L, "NOT_A_MEMBER");
    }
    NextLeaderRow next = findNextMember(conn, raidSerial);
    if (next != null) {
      long newLeaderAcc = 0L;
      if (info.leaderId() == characterId) {
        transferLeader(conn, raidSerial, next, now);
        newLeaderAcc = next.accountId();
      }
      return new LeaveGuardResult(true, true, info.state(), info.state(), newLeaderAcc, "OK");
    }
    String nextState = STATE_IN_PROGRESS.equals(info.state()) ? STATE_FAILED : STATE_DISBANDED;
    execUpdate(conn, "UPDATE raid_instance SET state=?, is_recruit=0, updated_at=? WHERE raid_serial=?",
        nextState, now, raidSerial);
    return new LeaveGuardResult(true, true, info.state(), nextState, 0L, "OK");
  }

  public static SessionToken registerSession(int characterId, Object sessionRef, long generation) {
    if (characterId <= 0 || sessionRef == null) {
      throw new IllegalArgumentException("characterId and sessionRef must be valid");
    }
    SessionToken token = new SessionToken(sessionRef, generation);
    ACTIVE_SESSIONS.put(characterId, token);
    return token;
  }

  public static SessionToken activeSession(int characterId) {
    return ACTIVE_SESSIONS.get(characterId);
  }

  public static void clearSessions() {
    ACTIVE_SESSIONS.clear();
  }

  public static DisconnectGuardResult onDisconnectGuarded(
      P12WaveStateDao dao, int characterId, Object expectedSessionRef,
      long expectedGeneration, long now) {
    if (characterId <= 0 || expectedSessionRef == null) {
      return new DisconnectGuardResult(false, 0, 0, "INVALID_PARAMETERS");
    }
    AtomicBoolean matched = new AtomicBoolean(false);
    ACTIVE_SESSIONS.compute(characterId, (id, cur) -> {
      if (cur != null && cur.sessionRef() == expectedSessionRef
          && cur.generation() == expectedGeneration) {
        matched.set(true);
        return null;
      }
      return cur;
    });
    if (!matched.get()) {
      return new DisconnectGuardResult(false, 0, 0, "STALE_SESSION_IGNORED");
    }
    if (dao == null) {
      return new DisconnectGuardResult(true, 0, 0, "SESSION_CLEARED_NO_DAO");
    }
    long ts = now > 0L ? now : System.currentTimeMillis();
    return dao.runAtomic(true, conn -> onDisconnectAtomic(conn, characterId, ts));
  }

  private static DisconnectGuardResult onDisconnectAtomic(
      Connection conn, int characterId, long now) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "raid_instance")
        || !PvpMatchService.hasTable(conn, "raid_member")) {
      return new DisconnectGuardResult(true, 0, 0, "OK");
    }
    int delayed = 0;
    int removed = 0;
    for (int raidSerial : loadActiveRaidSerials(conn, characterId)) {
      RaidStateRow info = loadRaidStateRow(conn, raidSerial);
      if (info == null) {
        continue;
      }
      if (STATE_IN_PROGRESS.equals(info.state())) {
        delayed += execUpdate(conn,
            "UPDATE raid_member SET is_delayed=1, logout_time_ms=?, member_state=2 "
                + "WHERE raid_serial=? AND character_id=?", now, raidSerial, characterId);
      } else if (STATE_RECRUITING.equals(info.state())) {
        removed += removeRecruitingMember(conn, raidSerial, characterId, info.leaderId(), now);
      }
    }
    return new DisconnectGuardResult(true, delayed, removed, "OK");
  }

  public static int evictExpiredDelayedMembers(P12WaveStateDao dao, int raidSerial, long now) {
    if (dao == null || raidSerial <= 0) {
      return 0;
    }
    long ts = now > 0L ? now : System.currentTimeMillis();
    return dao.runAtomic(true, conn -> execUpdate(conn,
        "DELETE FROM raid_member WHERE raid_serial=? AND member_state=2 "
            + "AND logout_time_ms > 0 AND (? - logout_time_ms) > ?",
        raidSerial, ts, DEFAULT_DISCONNECT_GRACE_MS));
  }

  public static List<Integer> loadEligibleContributingMemberIds(
      Connection conn, int raidSerial, long now) throws SQLException {
    long ts = now > 0L ? now : System.currentTimeMillis();
    return queryIntList(conn,
        "SELECT character_id FROM raid_member WHERE raid_serial=? AND damage_dealt > 0 "
            + "AND (member_state = 1 OR (member_state = 2 AND logout_time_ms > 0 "
            + "AND (? - logout_time_ms) <= ?)) ORDER BY character_id ASC",
        raidSerial, ts, DEFAULT_DISCONNECT_GRACE_MS);
  }

  public static RaidInstanceService.RaidClearOutcome completeRaidClearGuarded(
      P12WaveStateDao dao, int raidSerial, String weekKey,
      long goldPool, long diaPool, String bossItemId, long now) {
    String normalizedWeek = SoloRaidDirector.normalizeWeekKey(weekKey);
    if (dao == null || raidSerial <= 0 || normalizedWeek == null || goldPool < 0L || diaPool < 0L) {
      throw new BusinessRejectionException("Invalid raid clear parameters");
    }
    String itemId = bossItemId == null ? "" : bossItemId.trim();
    long ts = now > 0L ? now : System.currentTimeMillis();
    return dao.runAtomic(true, conn ->
        settleClearAtomic(conn, raidSerial, normalizedWeek, goldPool, diaPool, itemId, ts));
  }

  private static RaidInstanceService.RaidClearOutcome settleClearAtomic(
      Connection conn, int raidSerial, String weekKey,
      long goldPool, long diaPool, String itemId, long now) throws SQLException {
    String region = verifyClearableRaid(conn, raidSerial);
    List<Integer> eligible = new ArrayList<>();
    List<Integer> locked = new ArrayList<>();
    boolean hasLockout = PvpMatchService.hasTable(conn, "raid_weekly_lockout");
    for (int id : loadEligibleContributingMemberIds(conn, raidSerial, now)) {
      if (hasLockout && existsRow(conn,
          "SELECT 1 FROM raid_weekly_lockout WHERE character_id=? AND region_id=? "
              + "AND week_key=? AND clear_count > 0", id, region, weekKey)) {
        locked.add(id);
      } else {
        eligible.add(id);
      }
    }
    if (eligible.isEmpty()) {
      throw new BusinessRejectionException("No eligible contributing members for raid: " + raidSerial);
    }
    List<RaidInstanceService.RaidLootGrant> grants =
        distributeRewards(conn, raidSerial, region, weekKey, eligible, goldPool, diaPool, itemId, now);
    if (execUpdate(conn,
        "UPDATE raid_instance SET state='CLEARED', current_phase=max_phases, updated_at=? "
            + "WHERE raid_serial=? AND state='IN_PROGRESS'", now, raidSerial) != 1) {
      throw new BusinessRejectionException("Raid already settled: " + raidSerial);
    }
    return new RaidInstanceService.RaidClearOutcome(
        raidSerial, region, weekKey, grants, locked, List.of());
  }

  private static String verifyClearableRaid(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT region_id, state, current_phase, max_phases FROM raid_instance WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Raid not found: " + raidSerial);
        }
        String region = SoloRaidDirector.normalizeRegionId(rs.getString(1));
        String state = rs.getString(2);
        int cur = rs.getInt(3);
        int max = rs.getInt(4);
        if (region == null) {
          throw new BusinessRejectionException("Invalid raid region: " + raidSerial);
        }
        if (!STATE_IN_PROGRESS.equals(state)) {
          throw new BusinessRejectionException("Raid cannot settle while " + state + ": " + raidSerial);
        }
        if (cur < max) {
          throw new BusinessRejectionException("Raid phases incomplete (" + cur + "/" + max + "): " + raidSerial);
        }
        return region;
      }
    }
  }

  private static List<RaidInstanceService.RaidLootGrant> distributeRewards(
      Connection conn, int raidSerial, String region, String weekKey, List<Integer> eligible,
      long goldPool, long diaPool, String itemId, long now) throws SQLException {
    List<RaidInstanceService.RaidLootGrant> grants = new ArrayList<>(eligible.size());
    boolean hasWallet = PvpMatchService.hasTable(conn, "game_character");
    int count = eligible.size();
    for (int i = 0; i < count; i++) {
      int id = eligible.get(i);
      long gold = (goldPool / count) + (i < (goldPool % count) ? 1L : 0L);
      long dia = (diaPool / count) + (i < (diaPool % count) ? 1L : 0L);
      execUpdate(conn,
          "INSERT INTO raid_weekly_lockout(character_id,region_id,week_key,clear_count,"
              + "last_raid_serial,cleared_at) VALUES(?,?,?,1,?,?) "
              + "ON CONFLICT(character_id,region_id,week_key) DO UPDATE SET "
              + "clear_count=clear_count+1,last_raid_serial=excluded.last_raid_serial,"
              + "cleared_at=excluded.cleared_at", id, region, weekKey, raidSerial, now);
      execUpdate(conn,
          "INSERT INTO raid_loot_log(raid_serial,region_id,week_key,character_id,"
              + "gold_reward,dia_reward,item_id,granted_at) VALUES(?,?,?,?,?,?,?,?)",
          raidSerial, region, weekKey, id, gold, dia, itemId, now);
      if (hasWallet) {
        execUpdate(conn, "UPDATE game_character SET gold=gold+?, dia=dia+? WHERE id=?",
            Math.max(0L, gold), Math.max(0L, dia), id);
      }
      grants.add(new RaidInstanceService.RaidLootGrant(id, gold, dia, itemId));
    }
    return grants;
  }

  private static boolean isTerminalState(String state) {
    return STATE_CLEARED.equals(state) || STATE_DISBANDED.equals(state) || STATE_FAILED.equals(state);
  }

  private static RaidPhaseRow loadRaidPhaseRow(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT current_phase, max_phases, state, progress_point FROM raid_instance WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new RaidPhaseRow(rs.getInt(1), rs.getInt(2), rs.getString(3), rs.getInt(4)) : null;
      }
    }
  }

  private static RaidStateRow loadRaidStateRow(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT state, leader_id FROM raid_instance WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new RaidStateRow(rs.getString(1), rs.getInt(2)) : null;
      }
    }
  }

  private static NextLeaderRow findNextMember(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT character_id, account_id FROM raid_member "
        + "WHERE raid_serial=? ORDER BY joined_at ASC, character_id ASC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new NextLeaderRow(rs.getInt(1), rs.getLong(2)) : null;
      }
    }
  }

  private static List<Integer> loadActiveRaidSerials(Connection conn, int characterId)
      throws SQLException {
    return queryIntList(conn,
        "SELECT r.raid_serial FROM raid_instance r JOIN raid_member m ON m.raid_serial=r.raid_serial "
            + "WHERE m.character_id=? AND r.state IN ('RECRUITING','IN_PROGRESS') "
            + "ORDER BY r.raid_serial ASC", characterId);
  }

  private static void upsertStageStateIfPresent(
      Connection conn, int raidSerial, int phaseNumber, String stageId,
      int stageState, int progressPoint, long now) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "raid_stage_state")) {
      return;
    }
    execUpdate(conn,
        "INSERT INTO raid_stage_state(raid_serial,phase_number,stage_id,stage_state,"
            + "progress_point,updated_at) VALUES(?,?,?,?,?,?) "
            + "ON CONFLICT(raid_serial,phase_number) DO UPDATE SET stage_id=excluded.stage_id,"
            + "stage_state=excluded.stage_state,progress_point=excluded.progress_point,"
            + "updated_at=excluded.updated_at",
        raidSerial, phaseNumber, stageId, stageState, Math.max(0, progressPoint), now);
  }

  private static void transferLeader(
      Connection conn, int raidSerial, NextLeaderRow next, long now) throws SQLException {
    execUpdate(conn,
        "UPDATE raid_instance SET leader_id=?, leader_account_id=?, updated_at=? WHERE raid_serial=?",
        next.characterId(), next.accountId(), now, raidSerial);
    execUpdate(conn,
        "UPDATE raid_member SET is_leader=CASE WHEN character_id=? THEN 1 ELSE 0 END WHERE raid_serial=?",
        next.characterId(), raidSerial);
  }

  private static int removeRecruitingMember(
      Connection conn, int raidSerial, int characterId, int leaderId, long now)
      throws SQLException {
    if (execUpdate(conn,
        "DELETE FROM raid_member WHERE raid_serial=? AND character_id=?", raidSerial, characterId) == 0) {
      return 0;
    }
    NextLeaderRow next = findNextMember(conn, raidSerial);
    if (next == null) {
      execUpdate(conn,
          "UPDATE raid_instance SET state=?, is_recruit=0, updated_at=? WHERE raid_serial=?",
          STATE_DISBANDED, now, raidSerial);
    } else if (leaderId == characterId) {
      transferLeader(conn, raidSerial, next, now);
    }
    return 1;
  }

  private static List<Integer> queryIntList(Connection conn, String sql, Object... params)
      throws SQLException {
    List<Integer> list = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      bindParams(ps, params);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          list.add(rs.getInt(1));
        }
      }
    }
    return list;
  }

  private static boolean existsRow(Connection conn, String sql, Object... params)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      bindParams(ps, params);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static int execUpdate(Connection conn, String sql, Object... params)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      bindParams(ps, params);
      return ps.executeUpdate();
    }
  }

  private static void bindParams(PreparedStatement ps, Object... params) throws SQLException {
    for (int i = 0; i < params.length; i++) {
      Object val = params[i];
      if (val instanceof Integer iv) {
        ps.setInt(i + 1, iv);
      } else if (val instanceof Long lv) {
        ps.setLong(i + 1, lv);
      } else {
        ps.setString(i + 1, String.valueOf(val));
      }
    }
  }
}
