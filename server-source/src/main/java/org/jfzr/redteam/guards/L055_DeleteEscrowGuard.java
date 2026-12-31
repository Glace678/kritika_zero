// 【模块职责】提供托管期原子删角防御胶囊，在单事务内串联 EscrowGuard 检查、PENDING 交易邀请处置与软删写入。
// 【上游入口与下游输出】供 CharacterLifecycle.onDeletePlayer、CharacterDao.purgeExpiredByLogin 与 TradeTransactionService 接线复用。
// 【线程模型与不变量】所有删角判定与写库在同一 BEGIN IMMEDIATE 事务内串行化，不吞 SQLException，严格保证“已软删”与“存在活跃托管”互斥。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改事务逻辑或托管检查后，运行 L055_DeleteEscrowFuzzTest 与 server-source/test.py。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.economy.EscrowGuard;
import org.jfzr.economy.TradeModels;

/**
 * Atomic character-deletion escrow guard capsule (L055).
 *
 * <p>Serializes escrow inspection, {@code PENDING} trade invite cleanup, and {@code delete_at}
 * updates inside a single SQLite {@code BEGIN IMMEDIATE} transaction so concurrent escrow creation
 * and character deletion cannot interleave.
 */
public final class L055_DeleteEscrowGuard {
  private static final int BUSY_RETRY_LIMIT = 25;
  private static final long BUSY_RETRY_MS = 20L;

  private L055_DeleteEscrowGuard() {}

  public enum Status {
    DELETED,
    ALREADY_PENDING,
    BLOCKED_ESCROW,
    EXPIRED,
    NOT_FOUND
  }

  public record DeleteGuardResult(
      Status status,
      long characterId,
      String characterName,
      LocalDateTime deleteAt,
      List<String> blockingSources) {
    public DeleteGuardResult {
      Objects.requireNonNull(status, "status");
      blockingSources = blockingSources == null ? List.of() : List.copyOf(blockingSources);
    }

    public boolean allowed() {
      return status == Status.DELETED || status == Status.ALREADY_PENDING;
    }

    public boolean blockedByEscrow() {
      return status == Status.BLOCKED_ESCROW;
    }

    public boolean alreadyPending() {
      return status == Status.ALREADY_PENDING;
    }

    static DeleteGuardResult deleted(long id, String name, LocalDateTime deadline) {
      return new DeleteGuardResult(Status.DELETED, id, name, deadline, List.of());
    }

    static DeleteGuardResult alreadyPending(long id, String name, LocalDateTime deadline) {
      return new DeleteGuardResult(Status.ALREADY_PENDING, id, name, deadline, List.of());
    }

    static DeleteGuardResult blocked(long id, String name, List<String> sources) {
      return new DeleteGuardResult(Status.BLOCKED_ESCROW, id, name, null, sources);
    }

    static DeleteGuardResult expired(long id, String name, LocalDateTime deadline) {
      return new DeleteGuardResult(Status.EXPIRED, id, name, deadline, List.of());
    }

    static DeleteGuardResult notFound(String name) {
      return new DeleteGuardResult(Status.NOT_FOUND, 0L, name, null, List.of());
    }
  }

  private record CharacterRow(long id, String name, LocalDateTime deleteAt) {}

  public static DeleteGuardResult markDeletedAtomically(
      Database db, String login, String characterName) {
    return markDeletedAtomically(db, login, characterName, LocalDateTime.now());
  }

  public static DeleteGuardResult markDeletedAtomically(
      Database db, String login, String characterName, LocalDateTime now) {
    Objects.requireNonNull(db, "database");
    Objects.requireNonNull(now, "now");
    if (login == null || login.isBlank() || characterName == null || characterName.isBlank()) {
      return DeleteGuardResult.notFound(characterName);
    }
    for (int attempt = 1; ; attempt++) {
      try {
        return runMarkDeletedOnce(db, login, characterName, now);
      } catch (SQLException failure) {
        if (!isBusy(failure) || attempt >= BUSY_RETRY_LIMIT) {
          throw new IllegalStateException(
              "原子删角事务失败: " + login + "/" + characterName, failure);
        }
        pauseRetry(attempt);
      }
    }
  }

  public static List<String> checkPurgeEligible(Connection conn, long characterId)
      throws SQLException {
    Objects.requireNonNull(conn, "connection");
    return EscrowGuard.listActiveEscrowSources(conn, characterId);
  }

  public static Optional<String> findPendingInviteIdIncludingSoftDeleted(
      Connection conn, long characterId) throws SQLException {
    Objects.requireNonNull(conn, "connection");
    if (characterId <= 0L) {
      throw new IllegalArgumentException("Invalid character id: " + characterId);
    }
    if (!TradeModels.tableExists(conn, "game_character")
        || !TradeModels.tableExists(conn, "trade_sessions")) {
      return Optional.empty();
    }
    String characterName = queryCharacterNameAnyState(conn, characterId);
    if (characterName == null || characterName.isBlank()) {
      return Optional.empty();
    }
    String pendingSql =
        "SELECT trade_id FROM trade_sessions "
            + "WHERE status = 'PENDING' AND TRIM(target_name) = TRIM(?) "
            + "ORDER BY created_at DESC LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(pendingSql)) {
      stmt.setString(1, characterName);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? Optional.ofNullable(rows.getString(1)) : Optional.empty();
      }
    }
  }

  public static int cancelPendingTradeInvites(
      Connection conn, long characterId, String characterName) throws SQLException {
    Objects.requireNonNull(conn, "connection");
    if (characterId <= 0L || !TradeModels.tableExists(conn, "trade_sessions")) {
      return 0;
    }
    String safeName = characterName == null ? "" : characterName.trim();
    String sql =
        "UPDATE trade_sessions SET status = 'ROLLED_BACK', version = version + 1, updated_at = ? "
            + "WHERE status = 'PENDING' AND (initiator_id = ? "
            + "OR (? != '' AND TRIM(target_name) = TRIM(?)))";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, Instant.now().getEpochSecond());
      stmt.setLong(2, characterId);
      stmt.setString(3, safeName);
      stmt.setString(4, safeName);
      return stmt.executeUpdate();
    }
  }

  private static DeleteGuardResult runMarkDeletedOnce(
      Database db, String login, String characterName, LocalDateTime now) throws SQLException {
    try (Connection conn = db.open();
        Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      return executeInTransaction(conn, tx, login, characterName, now);
    }
  }

  private static DeleteGuardResult executeInTransaction(
      Connection conn, Statement tx, String login, String characterName, LocalDateTime now)
      throws SQLException {
    try {
      CharacterRow row = loadCharacter(conn, login, characterName);
      if (row == null) {
        tx.execute("ROLLBACK");
        return DeleteGuardResult.notFound(characterName);
      }
      if (row.deleteAt() != null) {
        return handleExistingDeleteAt(conn, tx, row, now);
      }
      List<String> sources = EscrowGuard.listActiveEscrowSources(conn, row.id());
      if (!sources.isEmpty()) {
        tx.execute("ROLLBACK");
        return DeleteGuardResult.blocked(row.id(), row.name(), sources);
      }
      cancelPendingTradeInvites(conn, row.id(), row.name());
      LocalDateTime deadline = now.plusHours(CharacterDao.DELETE_GRACE_HOURS);
      applySoftDelete(conn, row.id(), deadline, now);
      tx.execute("COMMIT");
      return DeleteGuardResult.deleted(row.id(), row.name(), deadline);
    } catch (Exception | Error failure) {
      rollbackQuietly(tx, failure);
      throw failure;
    }
  }

  private static DeleteGuardResult handleExistingDeleteAt(
      Connection conn, Statement tx, CharacterRow row, LocalDateTime now) throws SQLException {
    if (!row.deleteAt().isAfter(now)) {
      tx.execute("ROLLBACK");
      return DeleteGuardResult.expired(row.id(), row.name(), row.deleteAt());
    }
    int cleaned = 0;
    if (!hasOtherActiveOwnerWithName(conn, row.id(), row.name())) {
      cleaned = cancelPendingTradeInvites(conn, row.id(), row.name());
    }
    tx.execute(cleaned > 0 ? "COMMIT" : "ROLLBACK");
    return DeleteGuardResult.alreadyPending(row.id(), row.name(), row.deleteAt());
  }

  private static CharacterRow loadCharacter(Connection conn, String login, String characterName)
      throws SQLException {
    String sql =
        "SELECT ch.id, ch.name, ch.delete_at FROM game_character ch "
            + "JOIN account a ON a.id = ch.account_id "
            + "WHERE a.login = ? AND ch.name = ? LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, login);
      stmt.setString(2, characterName);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        String storedDeleteAt = rows.getString(3);
        LocalDateTime parsed =
            storedDeleteAt == null || storedDeleteAt.isBlank()
                ? null
                : LocalDateTime.parse(storedDeleteAt.trim());
        return new CharacterRow(rows.getLong(1), rows.getString(2), parsed);
      }
    }
  }

  private static void applySoftDelete(
      Connection conn, long characterId, LocalDateTime deadline, LocalDateTime now)
      throws SQLException {
    String sql =
        "UPDATE game_character SET delete_at = ?, updated_at = ? "
            + "WHERE id = ? AND (delete_at IS NULL OR trim(delete_at) = '')";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, deadline.toString());
      stmt.setString(2, now.toString());
      stmt.setLong(3, characterId);
      if (stmt.executeUpdate() != 1) {
        throw new IllegalStateException(
            "Atomic soft-delete raced for character id=" + characterId);
      }
    }
  }

  private static String queryCharacterNameAnyState(Connection conn, long characterId)
      throws SQLException {
    String sql = "SELECT name FROM game_character WHERE id = ? LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  private static boolean hasOtherActiveOwnerWithName(
      Connection conn, long characterId, String name) throws SQLException {
    if (name == null || name.isBlank()) {
      return false;
    }
    String sql =
        "SELECT 1 FROM game_character "
            + "WHERE id != ? AND TRIM(name) = TRIM(?) AND delete_at IS NULL LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      stmt.setString(2, name);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean isBusy(SQLException error) {
    int code = error.getErrorCode();
    if (code == 5 || code == 6) {
      return true;
    }
    String msg = error.getMessage();
    return msg != null && (msg.contains("SQLITE_BUSY") || msg.contains("database is locked"));
  }

  private static void pauseRetry(int attempt) {
    try {
      Thread.sleep(BUSY_RETRY_MS * Math.min(attempt, 5));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(
          "Interrupted while waiting for SQLite write lock", interrupted);
    }
  }

  private static void rollbackQuietly(Statement tx, Throwable primary) {
    try {
      tx.execute("ROLLBACK");
    } catch (SQLException suppressed) {
      primary.addSuppressed(suppressed);
    }
  }
}
