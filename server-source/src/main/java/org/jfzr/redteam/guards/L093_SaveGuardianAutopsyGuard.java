/* 【模块职责】在只读连接上执行 SQLite 物理完整性与 P12/Live 交易托管逻辑孤儿尸检。
 * 【上游入口与下游输出】供 SaveGuardianService.healthy/snapshot 1 行接线；只读核验 p12_trade_escrow、trade_escrow_items 与 trade_sessions。
 * 【线程模型与不变量】无状态只读校验，绝不写入或创建数据库；物理与逻辑全部通过才允许封存快照。
 * 【修改后的验证入口】执行 python3 build.py --build-dir build 及 org.jfzr.loadlab.L093_ChaosMidTxCrashRecoveryTest。
 */

package org.jfzr.redteam.guards;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Zero-conflict logical autopsy guard complementing {@code SaveGuardianService.healthy}. Verifies
 * both {@code PRAGMA integrity_check} and business escrow orphan invariants on a read-only SQLite
 * connection so torn databases with orphaned {@code LOCKED} or {@code HELD} rows are never sealed
 * as healthy snapshots.
 */
public final class L093_SaveGuardianAutopsyGuard {
  private static final long MIN_SQLITE_BYTES = 512L;
  private static final int SQLITE_CORRUPT = 11;
  private static final int SQLITE_NOTADB = 26;

  private L093_SaveGuardianAutopsyGuard() {}

  /**
   * Immutable result of a combined physical and logical snapshot autopsy.
   *
   * @param physicallyHealthy {@code true} iff file size >= 512 bytes and {@code PRAGMA
   *     integrity_check} returns single-row {@code ok}
   * @param logicallyHealthy {@code true} iff physical check passed and zero orphaned escrow rows
   *     were detected
   * @param orphanReasons structured diagnostic reasons for each detected physical or logical defect
   */
  public record AutopsyResult(
      boolean physicallyHealthy, boolean logicallyHealthy, List<String> orphanReasons) {
    public AutopsyResult {
      orphanReasons = orphanReasons == null ? List.of() : List.copyOf(orphanReasons);
    }

    public boolean healthy() {
      return physicallyHealthy && logicallyHealthy;
    }

    public String diagnosticSummary() {
      return "physicallyHealthy="
          + physicallyHealthy
          + ", logicallyHealthy="
          + logicallyHealthy
          + ", orphanCount="
          + orphanReasons.size()
          + ", reasons="
          + orphanReasons;
    }
  }

  /**
   * Inspects a SQLite save file assuming no active trades exist in memory (suitable for offline
   * recovery or quiescent snapshot verification).
   */
  public static AutopsyResult inspect(Path dbFile) throws Exception {
    return inspect(dbFile, Set.of());
  }

  /**
   * Inspects a SQLite save file on a read-only connection, verifying {@code PRAGMA integrity_check}
   * and detecting orphaned {@code p12_trade_escrow(LOCKED)}, {@code trade_escrow_items(HELD)}, and
   * {@code trade_sessions(FIRST_CONFIRMED)} rows not backed by {@code activeMemoryTradeIds}.
   */
  public static AutopsyResult inspect(Path dbFile, Set<String> activeMemoryTradeIds)
      throws Exception {
    Objects.requireNonNull(dbFile, "dbFile");
    Set<String> activeIds = activeMemoryTradeIds == null ? Set.of() : Set.copyOf(activeMemoryTradeIds);
    Path normalized = dbFile.toAbsolutePath().normalize();
    if (!Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS)) {
      throw new NoSuchFileException(normalized.toString());
    }
    if (Files.size(normalized) < MIN_SQLITE_BYTES) {
      return new AutopsyResult(false, false, List.of("sqlite file smaller than 512 bytes"));
    }
    String url = "jdbc:sqlite:" + normalized.toUri() + "?mode=ro";
    try (Connection connection = DriverManager.getConnection(url)) {
      if (!checkPhysicalIntegrity(connection)) {
        return new AutopsyResult(false, false, List.of("PRAGMA integrity_check failed"));
      }
      List<String> orphanReasons = new ArrayList<>();
      inspectP12TradeEscrow(connection, activeIds, orphanReasons);
      inspectTradeEscrowItems(connection, activeIds, orphanReasons);
      inspectTradeSessions(connection, activeIds, orphanReasons);
      return new AutopsyResult(true, orphanReasons.isEmpty(), orphanReasons);
    } catch (SQLException ex) {
      int code = ex.getErrorCode() & 255;
      if (code == SQLITE_CORRUPT || code == SQLITE_NOTADB) {
        return new AutopsyResult(
            false, false, List.of("sqlite corruption error code=" + code));
      }
      throw ex;
    }
  }

  /** Convenience 1-line predicate for {@code SaveGuardianService.healthy}. */
  public static boolean isSnapshotSafe(Path dbFile, Set<String> activeMemoryTradeIds)
      throws Exception {
    return inspect(dbFile, activeMemoryTradeIds).healthy();
  }

  /** Convenience 1-line gate for {@code SaveGuardianService.snapshot}, throwing on any defect. */
  public static void assertSnapshotSafe(Path dbFile, Set<String> activeMemoryTradeIds)
      throws Exception {
    AutopsyResult result = inspect(dbFile, activeMemoryTradeIds);
    if (!result.healthy()) {
      throw new IllegalStateException(
          "Snapshot blocked by L093 logical autopsy: " + result.diagnosticSummary());
    }
  }

  private static boolean checkPhysicalIntegrity(Connection connection) throws SQLException {
    try (Statement stmt = connection.createStatement();
        ResultSet check = stmt.executeQuery("PRAGMA integrity_check")) {
      return check.next() && "ok".equals(check.getString(1)) && !check.next();
    }
  }

  private static void inspectP12TradeEscrow(
      Connection connection, Set<String> activeMemoryTradeIds, List<String> reasons)
      throws SQLException {
    if (!tableExists(connection, "p12_trade_escrow")) {
      return;
    }
    String sql =
        "SELECT trade_id, initiator_id, partner_id FROM p12_trade_escrow "
            + "WHERE state = 'LOCKED' ORDER BY trade_id";
    try (PreparedStatement stmt = connection.prepareStatement(sql);
        ResultSet rows = stmt.executeQuery()) {
      while (rows.next()) {
        String tradeId = rows.getString(1);
        if (!activeMemoryTradeIds.contains(tradeId)) {
          reasons.add(
              "p12_trade_escrow orphan LOCKED trade_id="
                  + tradeId
                  + " initiator="
                  + rows.getInt(2)
                  + " partner="
                  + rows.getInt(3));
        }
      }
    }
  }

  private static void inspectTradeEscrowItems(
      Connection connection, Set<String> activeMemoryTradeIds, List<String> reasons)
      throws SQLException {
    if (!tableExists(connection, "trade_escrow_items")) {
      return;
    }
    boolean hasSessions = tableExists(connection, "trade_sessions");
    String sql =
        hasSessions
            ? "SELECT i.escrow_id, i.trade_id, i.owner_id, i.item_uid, s.status "
                + "FROM trade_escrow_items i "
                + "LEFT JOIN trade_sessions s ON s.trade_id = i.trade_id "
                + "WHERE i.state = 'HELD' ORDER BY i.escrow_id"
            : "SELECT escrow_id, trade_id, owner_id, item_uid, NULL "
                + "FROM trade_escrow_items WHERE state = 'HELD' ORDER BY escrow_id";
    try (PreparedStatement stmt = connection.prepareStatement(sql);
        ResultSet rows = stmt.executeQuery()) {
      while (rows.next()) {
        String tradeId = rows.getString(2);
        String sessionStatus = rows.getString(5);
        boolean terminalSession =
            "COMMITTED".equals(sessionStatus) || "ROLLED_BACK".equals(sessionStatus);
        if (terminalSession || !activeMemoryTradeIds.contains(tradeId)) {
          reasons.add(
              "trade_escrow_items orphan HELD escrow_id="
                  + rows.getLong(1)
                  + " trade_id="
                  + tradeId
                  + " item_uid="
                  + rows.getLong(4)
                  + " session_status="
                  + (sessionStatus == null ? "MISSING" : sessionStatus));
        }
      }
    }
  }

  private static void inspectTradeSessions(
      Connection connection, Set<String> activeMemoryTradeIds, List<String> reasons)
      throws SQLException {
    if (!tableExists(connection, "trade_sessions")) {
      return;
    }
    String sql =
        "SELECT trade_id, initiator_id, partner_id FROM trade_sessions "
            + "WHERE status = 'FIRST_CONFIRMED' ORDER BY trade_id";
    try (PreparedStatement stmt = connection.prepareStatement(sql);
        ResultSet rows = stmt.executeQuery()) {
      while (rows.next()) {
        String tradeId = rows.getString(1);
        if (!activeMemoryTradeIds.contains(tradeId)) {
          reasons.add(
              "trade_sessions orphan FIRST_CONFIRMED trade_id="
                  + tradeId
                  + " initiator="
                  + rows.getInt(2)
                  + " partner="
                  + rows.getInt(3));
        }
      }
    }
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setString(1, tableName);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }
}
