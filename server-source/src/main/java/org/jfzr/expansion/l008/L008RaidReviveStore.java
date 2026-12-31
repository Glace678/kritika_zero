// 【模块职责】管理 l008_raid_revive_quota 与 l008_raid_revive_claim 两张 SQLite 原子配额账本表。
// 【上游入口与下游输出】L008RaidReviveCoordinator 调用预占、提交、回滚与团灭标记；底层委托 P12WaveStateDao.runAtomic。
// 【线程模型与不变量】所有写操作在 BEGIN IMMEDIATE 原子事务内执行条件更新，确保跨阶段汇总绝不超发。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更表结构或条件更新后运行 L008ReviveQuotaTest 并发与回滚用例。

package org.jfzr.expansion.l008;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;

/**
 * Isolated SQLite atomic quota ledger for raid-wide and phase-scoped revive limits.
 */
public final class L008RaidReviveStore {
  public static final String STATUS_RESERVED = "RESERVED";
  public static final String STATUS_COMMITTED = "COMMITTED";
  public static final String STATUS_ROLLED_BACK = "ROLLED_BACK";
  public static final long DEFAULT_RESERVATION_TTL_MS = 15_000L;

  private static final String CREATE_QUOTA_TABLE_SQL =
      "CREATE TABLE IF NOT EXISTS l008_raid_revive_quota ("
          + "raid_serial INTEGER NOT NULL, "
          + "phase_number INTEGER NOT NULL, "
          + "raid_limit INTEGER NOT NULL, "
          + "raid_used INTEGER NOT NULL DEFAULT 0, "
          + "phase_limit INTEGER NOT NULL, "
          + "phase_used INTEGER NOT NULL DEFAULT 0, "
          + "wipe_triggered INTEGER NOT NULL DEFAULT 0, "
          + "updated_at INTEGER NOT NULL, "
          + "PRIMARY KEY (raid_serial, phase_number))";

  private static final String CREATE_CLAIM_TABLE_SQL =
      "CREATE TABLE IF NOT EXISTS l008_raid_revive_claim ("
          + "raid_serial INTEGER NOT NULL, "
          + "character_id INTEGER NOT NULL, "
          + "run_id TEXT NOT NULL, "
          + "death_ordinal INTEGER NOT NULL, "
          + "phase_number INTEGER NOT NULL DEFAULT 0, "
          + "claimed_at_ms INTEGER NOT NULL, "
          + "cooldown_until_ms INTEGER NOT NULL, "
          + "status TEXT NOT NULL, "
          + "PRIMARY KEY (raid_serial, character_id, run_id, death_ordinal))";

  private static final String ALTER_CLAIM_ADD_PHASE_SQL =
      "ALTER TABLE l008_raid_revive_claim ADD COLUMN phase_number INTEGER NOT NULL DEFAULT 0";

  private record PendingClaimRow(
      int characterId,
      String runId,
      long deathOrdinal,
      int phaseNumber,
      long claimedAtMs,
      long cooldownUntilMs) {}

  private static final Map<Database, Boolean> SCHEMA_READY =
      Collections.synchronizedMap(new WeakHashMap<>());

  private final P12WaveStateDao dao;

  public L008RaidReviveStore(P12WaveStateDao inputDao) {
    if (inputDao == null) {
      throw new IllegalArgumentException("P12WaveStateDao must not be null");
    }
    this.dao = inputDao;
  }

  public enum ReserveOutcome {
    RESERVED,
    QUOTA_EXHAUSTED,
    PHASE_QUOTA_EXHAUSTED,
    RAID_WIPED,
    DUPLICATE_CLAIM,
    NOT_INITIALIZED
  }

  public record QuotaSnapshot(
      int raidSerial,
      int phaseNumber,
      int raidLimit,
      int raidUsed,
      int phaseLimit,
      int phaseUsed,
      boolean wipeTriggered,
      long updatedAt) {}

  public record ActiveRaidInfo(int raidSerial, int currentPhase) {}

  public void ensureSchema() {
    Database db = dao.database();
    if (Boolean.TRUE.equals(SCHEMA_READY.get(db))) {
      return;
    }
    dao.runAtomic(true, conn -> {
      try (Statement stmt = conn.createStatement()) {
        stmt.execute(CREATE_QUOTA_TABLE_SQL);
        stmt.execute(CREATE_CLAIM_TABLE_SQL);
        ensureClaimPhaseColumn(stmt);
      }
      return null;
    });
    SCHEMA_READY.put(db, Boolean.TRUE);
  }

  private static void ensureClaimPhaseColumn(Statement stmt) throws SQLException {
    try {
      stmt.execute(ALTER_CLAIM_ADD_PHASE_SQL);
    } catch (SQLException ex) {
      String msg = ex.getMessage();
      if (msg == null || !msg.toLowerCase(Locale.ROOT).contains("duplicate column")) {
        throw ex;
      }
    }
  }

  /**
   * Initializes or advances quota configuration for a raid phase, carrying over cross-phase
   * {@code SUM(phase_used)} and {@code MAX(wipe_triggered)}.
   */
  public QuotaSnapshot initQuota(
      int raidSerial, int phaseNumber, int raidLimit, int phaseLimit, long nowMs) {
    validateQuotaParams(raidSerial, phaseNumber, raidLimit, phaseLimit);
    ensureSchema();
    return dao.runAtomic(true, conn -> upsertPhaseQuota(
        conn, raidSerial, phaseNumber, raidLimit, phaseLimit, nowMs));
  }

  /**
   * Atomically reserves one raid/phase revive slot and records a {@code RESERVED} idempotency row.
   */
  public ReserveOutcome reserveQuota(
      int raidSerial,
      int phaseNumber,
      int characterId,
      String runId,
      long deathOrdinal,
      long nowMs) {
    return reserveQuota(
        raidSerial,
        phaseNumber,
        characterId,
        runId,
        deathOrdinal,
        nowMs,
        DEFAULT_RESERVATION_TTL_MS,
        L008RaidRevivePolicy.DEFAULT_REVIVE_COOLDOWN_MS);
  }

  /**
   * Atomically reconciles stale reservations for {@code raidSerial} and reserves one raid/phase
   * revive slot.
   */
  public ReserveOutcome reserveQuota(
      int raidSerial,
      int phaseNumber,
      int characterId,
      String runId,
      long deathOrdinal,
      long nowMs,
      long reservationTtlMs,
      long cooldownWindowMs) {
    if (raidSerial <= 0 || phaseNumber < 0 || characterId <= 0
        || runId == null || runId.isBlank() || deathOrdinal < 1L) {
      return ReserveOutcome.NOT_INITIALIZED;
    }
    long safeTtl = Math.max(0L, reservationTtlMs);
    long safeCooldown = Math.max(0L, cooldownWindowMs);
    ensureSchema();
    return dao.runAtomic(true, conn -> executeReserve(
        conn, raidSerial, phaseNumber, characterId, runId, deathOrdinal, nowMs, safeTtl, safeCooldown));
  }

  /**
   * Reconciles all {@code RESERVED} claims for {@code raidSerial} against {@code solo_revive_history}:
   * witnessed claims are promoted to {@code COMMITTED}; unwitnessed claims past {@code reservationTtlMs}
   * are rolled back and their phase/raid quota is restored.
   */
  public int reconcileStaleReservations(
      int raidSerial, long nowMs, long reservationTtlMs, long cooldownWindowMs) {
    if (raidSerial <= 0) {
      return 0;
    }
    long safeTtl = Math.max(0L, reservationTtlMs);
    long safeCooldown = Math.max(0L, cooldownWindowMs);
    ensureSchema();
    return dao.runAtomic(
        true,
        conn -> reconcileExpiredReservations(conn, raidSerial, nowMs, safeTtl, safeCooldown));
  }

  public void commitReservation(
      int raidSerial, int characterId, String runId, long deathOrdinal, long cooldownUntilMs) {
    ensureSchema();
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE l008_raid_revive_claim SET status = ?, cooldown_until_ms = ? "
              + "WHERE raid_serial = ? AND character_id = ? AND run_id = ? AND death_ordinal = ?")) {
        ps.setString(1, STATUS_COMMITTED);
        ps.setLong(2, cooldownUntilMs);
        ps.setInt(3, raidSerial);
        ps.setInt(4, characterId);
        ps.setString(5, runId);
        ps.setLong(6, deathOrdinal);
        ps.executeUpdate();
      }
      return null;
    });
  }

  public void rollbackReservation(
      int raidSerial,
      int phaseNumber,
      int characterId,
      String runId,
      long deathOrdinal,
      long nowMs) {
    ensureSchema();
    dao.runAtomic(true, conn -> {
      int updatedClaims = markClaimRolledBack(conn, raidSerial, characterId, runId, deathOrdinal);
      if (updatedClaims > 0) {
        decrementPhaseUsed(conn, raidSerial, phaseNumber, nowMs);
        syncRaidUsedAcrossPhases(conn, raidSerial, nowMs);
      }
      return null;
    });
  }

  /**
   * Atomically sets {@code wipe_triggered = 1} across all phases of {@code raidSerial}.
   * Returns {@code true} only on the first transition from 0 to 1.
   */
  public boolean markWipeTriggered(int raidSerial, long nowMs) {
    if (raidSerial <= 0) {
      return false;
    }
    ensureSchema();
    return dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE l008_raid_revive_quota SET wipe_triggered = 1, updated_at = ? "
              + "WHERE raid_serial = ? AND wipe_triggered = 0")) {
        ps.setLong(1, nowMs);
        ps.setInt(2, raidSerial);
        return ps.executeUpdate() > 0;
      }
    });
  }

  public boolean isRaidWiped(int raidSerial) {
    if (raidSerial <= 0) {
      return false;
    }
    ensureSchema();
    return dao.runRead(conn -> maxWipeFlag(conn, raidSerial) != 0);
  }

  public QuotaSnapshot readQuotaSnapshot(int raidSerial, int phaseNumber) {
    ensureSchema();
    return dao.runRead(conn -> loadPhaseQuota(conn, raidSerial, phaseNumber));
  }

  public long latestCooldownUntilMs(int raidSerial, int characterId) {
    if (raidSerial <= 0 || characterId <= 0) {
      return 0L;
    }
    ensureSchema();
    return dao.runRead(conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT COALESCE(MAX(cooldown_until_ms), 0) FROM l008_raid_revive_claim "
              + "WHERE raid_serial = ? AND character_id = ? AND status = ?")) {
        ps.setInt(1, raidSerial);
        ps.setInt(2, characterId);
        ps.setString(3, STATUS_COMMITTED);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getLong(1) : 0L;
        }
      }
    });
  }

  /**
   * Read-only lookup of a character's active raid in {@code raid_instance}/{@code raid_member}
   * without touching package-private {@code RaidInstanceStore}.
   */
  public ActiveRaidInfo findActiveRaidReadOnly(int characterId) {
    if (characterId <= 0) {
      return null;
    }
    return dao.runRead(conn -> {
      if (!tableExists(conn, "raid_instance") || !tableExists(conn, "raid_member")) {
        return null;
      }
      String sql =
          "SELECT ri.raid_serial, ri.current_phase FROM raid_instance ri "
              + "JOIN raid_member rm ON ri.raid_serial = rm.raid_serial "
              + "WHERE rm.character_id = ? AND ri.state IN ('IN_PROGRESS', 'STARTED', 'RECRUITING') "
              + "ORDER BY ri.raid_serial DESC LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            return new ActiveRaidInfo(rs.getInt(1), rs.getInt(2));
          }
          return null;
        }
      }
    });
  }

  private QuotaSnapshot upsertPhaseQuota(
      Connection conn, int raidSerial, int phaseNumber, int raidLimit, int phaseLimit, long nowMs)
      throws SQLException {
    int totalUsed = sumPhaseUsed(conn, raidSerial);
    int wiped = maxWipeFlag(conn, raidSerial);
    String sql =
        "INSERT INTO l008_raid_revive_quota("
            + "raid_serial, phase_number, raid_limit, raid_used, phase_limit, phase_used, "
            + "wipe_triggered, updated_at) VALUES(?, ?, ?, ?, ?, 0, ?, ?) "
            + "ON CONFLICT(raid_serial, phase_number) DO UPDATE SET "
            + "raid_limit = excluded.raid_limit, phase_limit = excluded.phase_limit, "
            + "raid_used = ?, wipe_triggered = MAX(wipe_triggered, ?), updated_at = excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, phaseNumber);
      ps.setInt(3, raidLimit);
      ps.setInt(4, totalUsed);
      ps.setInt(5, phaseLimit);
      ps.setInt(6, wiped);
      ps.setLong(7, nowMs);
      ps.setInt(8, totalUsed);
      ps.setInt(9, wiped);
      ps.executeUpdate();
    }
    return loadPhaseQuota(conn, raidSerial, phaseNumber);
  }

  private ReserveOutcome executeReserve(
      Connection conn,
      int raidSerial,
      int phaseNumber,
      int characterId,
      String runId,
      long deathOrdinal,
      long nowMs,
      long reservationTtlMs,
      long cooldownWindowMs)
      throws SQLException {
    reconcileClaimIfReserved(
        conn, raidSerial, characterId, runId, deathOrdinal, nowMs, reservationTtlMs, cooldownWindowMs);
    reconcileExpiredReservations(conn, raidSerial, nowMs, reservationTtlMs, cooldownWindowMs);
    QuotaSnapshot current = loadPhaseQuota(conn, raidSerial, phaseNumber);
    if (current == null) {
      return ReserveOutcome.NOT_INITIALIZED;
    }
    int totalUsed = sumPhaseUsed(conn, raidSerial);
    int wiped = maxWipeFlag(conn, raidSerial);
    if (wiped != 0 || current.wipeTriggered()) {
      return ReserveOutcome.RAID_WIPED;
    }
    if (totalUsed >= current.raidLimit() || current.raidUsed() >= current.raidLimit()) {
      return ReserveOutcome.QUOTA_EXHAUSTED;
    }
    if (current.phaseUsed() >= current.phaseLimit()) {
      return ReserveOutcome.PHASE_QUOTA_EXHAUSTED;
    }
    if (!upsertReservedClaim(
        conn, raidSerial, phaseNumber, characterId, runId, deathOrdinal, nowMs)) {
      return ReserveOutcome.DUPLICATE_CLAIM;
    }
    if (!incrementQuotaConditionally(conn, raidSerial, phaseNumber, nowMs)) {
      markClaimRolledBack(conn, raidSerial, characterId, runId, deathOrdinal);
      return classifyQuotaRejection(conn, raidSerial, phaseNumber);
    }
    syncRaidUsedAcrossPhases(conn, raidSerial, nowMs);
    return ReserveOutcome.RESERVED;
  }

  private boolean upsertReservedClaim(
      Connection conn,
      int raidSerial,
      int phaseNumber,
      int characterId,
      String runId,
      long deathOrdinal,
      long nowMs)
      throws SQLException {
    String existingStatus = readClaimStatus(conn, raidSerial, characterId, runId, deathOrdinal);
    if (STATUS_RESERVED.equals(existingStatus) || STATUS_COMMITTED.equals(existingStatus)) {
      return false;
    }
    String sql =
        "INSERT INTO l008_raid_revive_claim("
            + "raid_serial, character_id, run_id, death_ordinal, phase_number, claimed_at_ms, "
            + "cooldown_until_ms, status) VALUES(?, ?, ?, ?, ?, ?, 0, ?) "
            + "ON CONFLICT(raid_serial, character_id, run_id, death_ordinal) DO UPDATE SET "
            + "phase_number = excluded.phase_number, claimed_at_ms = excluded.claimed_at_ms, "
            + "cooldown_until_ms = 0, status = excluded.status "
            + "WHERE l008_raid_revive_claim.status = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      ps.setString(3, runId);
      ps.setLong(4, deathOrdinal);
      ps.setInt(5, phaseNumber);
      ps.setLong(6, nowMs);
      ps.setString(7, STATUS_RESERVED);
      ps.setString(8, STATUS_ROLLED_BACK);
      return ps.executeUpdate() == 1;
    }
  }

  private boolean reconcileClaimIfReserved(
      Connection conn,
      int raidSerial,
      int characterId,
      String runId,
      long deathOrdinal,
      long nowMs,
      long reservationTtlMs,
      long cooldownWindowMs)
      throws SQLException {
    PendingClaimRow row = loadReservedClaim(conn, raidSerial, characterId, runId, deathOrdinal);
    if (row == null) {
      return false;
    }
    boolean hasHistoryTable = tableExists(conn, "solo_revive_history");
    return reconcileSingleRow(
        conn, raidSerial, row, hasHistoryTable, nowMs, reservationTtlMs, cooldownWindowMs, true);
  }

  private int reconcileExpiredReservations(
      Connection conn,
      int raidSerial,
      long nowMs,
      long reservationTtlMs,
      long cooldownWindowMs)
      throws SQLException {
    List<PendingClaimRow> pending = loadAllReservedClaims(conn, raidSerial);
    if (pending.isEmpty()) {
      return 0;
    }
    boolean hasHistoryTable = tableExists(conn, "solo_revive_history");
    int reconciled = 0;
    boolean anyRolledBack = false;
    for (PendingClaimRow row : pending) {
      int outcome =
          reconcileRowOutcome(
              conn, raidSerial, row, hasHistoryTable, nowMs, reservationTtlMs, cooldownWindowMs);
      if (outcome != 0) {
        reconciled++;
        if (outcome < 0) {
          anyRolledBack = true;
        }
      }
    }
    if (anyRolledBack) {
      syncRaidUsedAcrossPhases(conn, raidSerial, nowMs);
    }
    return reconciled;
  }

  private boolean reconcileSingleRow(
      Connection conn,
      int raidSerial,
      PendingClaimRow row,
      boolean hasHistoryTable,
      long nowMs,
      long reservationTtlMs,
      long cooldownWindowMs,
      boolean syncQuotaImmediately)
      throws SQLException {
    int outcome =
        reconcileRowOutcome(
            conn, raidSerial, row, hasHistoryTable, nowMs, reservationTtlMs, cooldownWindowMs);
    if (outcome < 0 && syncQuotaImmediately) {
      syncRaidUsedAcrossPhases(conn, raidSerial, nowMs);
    }
    return outcome != 0;
  }

  /** Returns 1 if promoted to COMMITTED, -1 if rolled back to ROLLED_BACK, 0 if unchanged. */
  private int reconcileRowOutcome(
      Connection conn,
      int raidSerial,
      PendingClaimRow row,
      boolean hasHistoryTable,
      long nowMs,
      long reservationTtlMs,
      long cooldownWindowMs)
      throws SQLException {
    boolean witnessed =
        hasHistoryTable
            && existsInSoloReviveHistory(conn, row.characterId(), row.runId(), row.deathOrdinal());
    if (witnessed) {
      long nextCooldown = Math.max(row.cooldownUntilMs(), row.claimedAtMs() + cooldownWindowMs);
      int promoted =
          promoteReservedToCommitted(
              conn, raidSerial, row.characterId(), row.runId(), row.deathOrdinal(), nextCooldown);
      return promoted > 0 ? 1 : 0;
    }
    if (nowMs - row.claimedAtMs() < reservationTtlMs) {
      return 0;
    }
    int rolledBack =
        markClaimRolledBack(conn, raidSerial, row.characterId(), row.runId(), row.deathOrdinal());
    if (rolledBack > 0) {
      decrementPhaseUsed(conn, raidSerial, row.phaseNumber(), nowMs);
      return -1;
    }
    return 0;
  }

  private static PendingClaimRow loadReservedClaim(
      Connection conn, int raidSerial, int characterId, String runId, long deathOrdinal)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT phase_number, claimed_at_ms, cooldown_until_ms FROM l008_raid_revive_claim "
            + "WHERE raid_serial = ? AND character_id = ? AND run_id = ? "
            + "AND death_ordinal = ? AND status = ?")) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      ps.setString(3, runId);
      ps.setLong(4, deathOrdinal);
      ps.setString(5, STATUS_RESERVED);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new PendingClaimRow(
            characterId, runId, deathOrdinal, rs.getInt(1), rs.getLong(2), rs.getLong(3));
      }
    }
  }

  private static List<PendingClaimRow> loadAllReservedClaims(Connection conn, int raidSerial)
      throws SQLException {
    List<PendingClaimRow> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT character_id, run_id, death_ordinal, phase_number, claimed_at_ms, cooldown_until_ms "
            + "FROM l008_raid_revive_claim WHERE raid_serial = ? AND status = ?")) {
      ps.setInt(1, raidSerial);
      ps.setString(2, STATUS_RESERVED);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(
              new PendingClaimRow(
                  rs.getInt(1),
                  rs.getString(2),
                  rs.getLong(3),
                  rs.getInt(4),
                  rs.getLong(5),
                  rs.getLong(6)));
        }
      }
    }
    return rows;
  }

  private static boolean existsInSoloReviveHistory(
      Connection conn, int characterId, String runId, long deathOrdinal) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM solo_revive_history "
            + "WHERE character_id = ? AND run_id = ? AND death_ordinal = ? LIMIT 1")) {
      ps.setInt(1, characterId);
      ps.setString(2, runId);
      ps.setLong(3, deathOrdinal);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static int promoteReservedToCommitted(
      Connection conn,
      int raidSerial,
      int characterId,
      String runId,
      long deathOrdinal,
      long cooldownUntilMs)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE l008_raid_revive_claim SET status = ?, cooldown_until_ms = ? "
            + "WHERE raid_serial = ? AND character_id = ? AND run_id = ? "
            + "AND death_ordinal = ? AND status = ?")) {
      ps.setString(1, STATUS_COMMITTED);
      ps.setLong(2, cooldownUntilMs);
      ps.setInt(3, raidSerial);
      ps.setInt(4, characterId);
      ps.setString(5, runId);
      ps.setLong(6, deathOrdinal);
      ps.setString(7, STATUS_RESERVED);
      return ps.executeUpdate();
    }
  }

  private boolean incrementQuotaConditionally(
      Connection conn, int raidSerial, int phaseNumber, long nowMs) throws SQLException {
    String sql =
        "UPDATE l008_raid_revive_quota "
            + "SET raid_used = raid_used + 1, phase_used = phase_used + 1, updated_at = ? "
            + "WHERE raid_serial = ? AND phase_number = ? "
            + "AND wipe_triggered = 0 "
            + "AND raid_used < raid_limit "
            + "AND phase_used < phase_limit "
            + "AND (SELECT COALESCE(SUM(phase_used), 0) FROM l008_raid_revive_quota "
            + "WHERE raid_serial = ?) < raid_limit";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nowMs);
      ps.setInt(2, raidSerial);
      ps.setInt(3, phaseNumber);
      ps.setInt(4, raidSerial);
      return ps.executeUpdate() == 1;
    }
  }

  private ReserveOutcome classifyQuotaRejection(Connection conn, int raidSerial, int phaseNumber)
      throws SQLException {
    QuotaSnapshot snap = loadPhaseQuota(conn, raidSerial, phaseNumber);
    if (snap == null) {
      return ReserveOutcome.NOT_INITIALIZED;
    }
    if (snap.wipeTriggered() || maxWipeFlag(conn, raidSerial) != 0) {
      return ReserveOutcome.RAID_WIPED;
    }
    if (sumPhaseUsed(conn, raidSerial) >= snap.raidLimit() || snap.raidUsed() >= snap.raidLimit()) {
      return ReserveOutcome.QUOTA_EXHAUSTED;
    }
    return ReserveOutcome.PHASE_QUOTA_EXHAUSTED;
  }

  private static int markClaimRolledBack(
      Connection conn, int raidSerial, int characterId, String runId, long deathOrdinal)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE l008_raid_revive_claim SET status = ? "
            + "WHERE raid_serial = ? AND character_id = ? AND run_id = ? "
            + "AND death_ordinal = ? AND status = ?")) {
      ps.setString(1, STATUS_ROLLED_BACK);
      ps.setInt(2, raidSerial);
      ps.setInt(3, characterId);
      ps.setString(4, runId);
      ps.setLong(5, deathOrdinal);
      ps.setString(6, STATUS_RESERVED);
      return ps.executeUpdate();
    }
  }

  private static void decrementPhaseUsed(
      Connection conn, int raidSerial, int phaseNumber, long nowMs) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE l008_raid_revive_quota "
            + "SET phase_used = MAX(0, phase_used - 1), updated_at = ? "
            + "WHERE raid_serial = ? AND phase_number = ?")) {
      ps.setLong(1, nowMs);
      ps.setInt(2, raidSerial);
      ps.setInt(3, phaseNumber);
      ps.executeUpdate();
    }
  }

  private static void syncRaidUsedAcrossPhases(Connection conn, int raidSerial, long nowMs)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE l008_raid_revive_quota "
            + "SET raid_used = (SELECT COALESCE(SUM(phase_used), 0) "
            + "FROM l008_raid_revive_quota WHERE raid_serial = ?), updated_at = ? "
            + "WHERE raid_serial = ?")) {
      ps.setInt(1, raidSerial);
      ps.setLong(2, nowMs);
      ps.setInt(3, raidSerial);
      ps.executeUpdate();
    }
  }

  private static String readClaimStatus(
      Connection conn, int raidSerial, int characterId, String runId, long deathOrdinal)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT status FROM l008_raid_revive_claim "
            + "WHERE raid_serial = ? AND character_id = ? AND run_id = ? AND death_ordinal = ?")) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      ps.setString(3, runId);
      ps.setLong(4, deathOrdinal);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static QuotaSnapshot loadPhaseQuota(Connection conn, int raidSerial, int phaseNumber)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT raid_limit, raid_used, phase_limit, phase_used, wipe_triggered, updated_at "
            + "FROM l008_raid_revive_quota WHERE raid_serial = ? AND phase_number = ?")) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, phaseNumber);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new QuotaSnapshot(
            raidSerial,
            phaseNumber,
            rs.getInt(1),
            rs.getInt(2),
            rs.getInt(3),
            rs.getInt(4),
            rs.getInt(5) != 0,
            rs.getLong(6));
      }
    }
  }

  private static int sumPhaseUsed(Connection conn, int raidSerial) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT COALESCE(SUM(phase_used), 0) FROM l008_raid_revive_quota WHERE raid_serial = ?")) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int maxWipeFlag(Connection conn, int raidSerial) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT COALESCE(MAX(wipe_triggered), 0) FROM l008_raid_revive_quota "
            + "WHERE raid_serial = ?")) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void validateQuotaParams(
      int raidSerial, int phaseNumber, int raidLimit, int phaseLimit) {
    if (raidSerial <= 0 || phaseNumber < 0 || raidLimit < 0 || phaseLimit < 0) {
      throw new IllegalArgumentException(
          "Invalid quota parameters: raidSerial=" + raidSerial
              + ", phase=" + phaseNumber + ", raidLimit=" + raidLimit
              + ", phaseLimit=" + phaseLimit);
    }
  }
}
