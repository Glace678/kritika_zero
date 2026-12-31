// 【模块职责】管理角色删除冷静期及其到期清理。
// 【上游入口与下游输出】CharacterDao 调用，读写游戏角色并结算未领邮件。
// 【线程模型与不变量】一个账号一次事务；单角色清理只有在成功回到保存点后才能跳过。
// 【安全修改指南】用隔离库核对托管、退信及回滚，不触碰真实账号。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.economy.EscrowGuard;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import static org.jfzr.data.dao.CharacterDao.DELETE_GRACE_HOURS;
import static org.jfzr.data.dao.CharacterDao.normalizeLogin;

/** Owns the 72-hour grace period, escrow checks, and per-owner cleanup. */
final class CharacterDeletion {
  private static final Logger log = LoggerFactory.getLogger(CharacterDao.class);
  private CharacterDeletion() {}

  private static LocalDateTime deletionDeadline(Database db, String login, String characterName) {
    String sql = """
        SELECT ch.delete_at FROM game_character ch
        JOIN account a ON a.id = ch.account_id
        WHERE LOWER(a.login) = LOWER(?) AND ch.name = ?
        ORDER BY CASE WHEN ch.delete_at IS NULL OR trim(ch.delete_at) = '' THEN 0 ELSE 1 END,
          ch.id ASC
        LIMIT 1""";
    try (var connection = db.open(); var query = connection.prepareStatement(sql)) {
      query.setString(1, normalizeLogin(login));
      query.setString(2, characterName);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        String stored = rows.getString(1);
        return stored == null || stored.isBlank() ? null : LocalDateTime.parse(stored);
      }
    } catch (java.sql.SQLException | java.time.format.DateTimeParseException failure) {
      throw new IllegalStateException(
          "查询角色删除截止时间失败: " + login + "/" + characterName, failure);
    }
  }

  static LocalDateTime deletionDeadlineById(Database db, long characterId) {
    String sql = "SELECT delete_at FROM game_character WHERE id = ? LIMIT 1";
    try (var connection = db.open(); var query = connection.prepareStatement(sql)) {
      query.setLong(1, characterId);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        String stored = rows.getString(1);
        return stored == null || stored.isBlank() ? null : LocalDateTime.parse(stored);
      }
    } catch (java.sql.SQLException | java.time.format.DateTimeParseException failure) {
      throw new IllegalStateException("查询角色删除截止时间失败: id=" + characterId, failure);
    }
  }

  static long deleteRemainingSeconds(Database db, String login, String characterName) {
    LocalDateTime deadline = deletionDeadline(db, login, characterName);
    return deadline == null ? 0L : Math.max(0L, Duration.between(LocalDateTime.now(), deadline).getSeconds());
  }

  static long deleteRemainingSecondsById(Database db, long characterId) {
    LocalDateTime deadline = deletionDeadlineById(db, characterId);
    return deadline == null ? 0L : Math.max(0L, Duration.between(LocalDateTime.now(), deadline).getSeconds());
  }

  static boolean isDeleteExpired(Database db, String login, String characterName) {
    LocalDateTime deadline = deletionDeadline(db, login, characterName);
    return deadline != null && !deadline.isAfter(LocalDateTime.now());
  }

  static boolean isDeleteExpiredById(Database db, long characterId) {
    LocalDateTime deadline = deletionDeadlineById(db, characterId);
    return deadline != null && !deadline.isAfter(LocalDateTime.now());
  }

  static boolean isDeletePending(Database db, String login, String characterName) {
    LocalDateTime deadline = deletionDeadline(db, login, characterName);
    return deadline != null && deadline.isAfter(LocalDateTime.now());
  }

  static boolean isDeletePendingById(Database db, long characterId) {
    LocalDateTime deadline = deletionDeadlineById(db, characterId);
    return deadline != null && deadline.isAfter(LocalDateTime.now());
  }

  static boolean markDeletedById(Database db, long characterId) {
    try (Connection conn = db.open();
        Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        List<String> activeEscrows = EscrowGuard.listActiveEscrowSources(conn, characterId);
        if (!activeEscrows.isEmpty()) {
          log.warn("拒绝按 id 软删角色：characterId={} 存在活跃托管来源={}", characterId, activeEscrows);
          tx.execute("ROLLBACK");
          return false;
        }
        boolean updated = updateDeleteAt(conn, characterId);
        tx.execute("COMMIT");
        return updated;
      } catch (Exception | Error failure) {
        rollbackQuietly(tx, failure);
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("按 id 标记删除失败: " + characterId, currentFailure);
    }
  }

  static boolean markDeleted(Database db, String login, String characterName) {
    try (Connection conn = db.open();
        Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      return commitMarkDeleted(conn, tx, login, characterName);
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "\u6807\u8bb0\u5220\u9664\u5931\u8d25: " + characterName, currentFailure);
    }
  }

  private static boolean commitMarkDeleted(
      Connection conn, Statement tx, String login, String characterName)
      throws java.sql.SQLException {
    try {
      long characterId = findDeletableCharacterId(conn, login, characterName);
      if (characterId <= 0L) {
        tx.execute("ROLLBACK");
        return false;
      }
      List<String> activeEscrows = EscrowGuard.listActiveEscrowSources(conn, characterId);
      if (!activeEscrows.isEmpty()) {
        log.warn(
            "拒绝软删角色：账号='{}' 角色名='{}' characterId={} 存在活跃托管来源={}",
            login,
            characterName,
            characterId,
            activeEscrows);
        tx.execute("ROLLBACK");
        return false;
      }
      boolean updated = updateDeleteAt(conn, characterId);
      tx.execute("COMMIT");
      return updated;
    } catch (Exception | Error failure) {
      rollbackQuietly(tx, failure);
      throw failure;
    }
  }

  private static long findDeletableCharacterId(
      Connection conn, String login, String characterName) throws java.sql.SQLException {
    String sql =
        "SELECT ch.id FROM game_character ch JOIN account a ON a.id = ch.account_id "
            + "WHERE a.login = ? AND ch.name = ? "
            + "AND (ch.delete_at IS NULL OR trim(ch.delete_at) = '') LIMIT 1";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setString(1, login);
      query.setString(2, characterName);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? rows.getLong(1) : -1L;
      }
    }
  }

  private static boolean updateDeleteAt(Connection conn, long characterId)
      throws java.sql.SQLException {
    String sql =
        "UPDATE game_character SET delete_at = ?, updated_at = ? "
            + "WHERE id = ? AND (delete_at IS NULL OR trim(delete_at) = '')";
    try (PreparedStatement update = conn.prepareStatement(sql)) {
      LocalDateTime now = LocalDateTime.now();
      update.setString(1, now.plusHours(DELETE_GRACE_HOURS).toString());
      update.setString(2, now.toString());
      update.setLong(3, characterId);
      return update.executeUpdate() > 0;
    }
  }

  static int purgeExpiredByLogin(Database db, String login) {
    return purgeExpiredByLogin(db, login, LocalDateTime.now());
  }

  static int purgeExpiredByLogin(Database db, String login, LocalDateTime now) {
    if (login == null || login.isBlank()) {
      return 0;
    }
    try (Connection connection = db.open();
        Statement tx = connection.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      return commitPurge(connection, tx, login, now);
    } catch (java.sql.SQLException | DateTimeParseException failure) {
      throw new IllegalStateException("清理已到期删除角色失败: " + login, failure);
    }
  }

  private static int commitPurge(Connection connection, Statement tx, String login, LocalDateTime now)
      throws java.sql.SQLException {
    try {
      List<ExpiredRow> expired = findExpiredRows(connection, login, now);
      int deleted = deleteExpiredRows(connection, tx, login, expired);
      tx.execute("COMMIT");
      return deleted;
    } catch (Exception | Error failure) {
      rollbackQuietly(tx, failure);
      throw failure;
    }
  }

  private static List<ExpiredRow> findExpiredRows(Connection connection, String login, LocalDateTime now)
      throws java.sql.SQLException {
    String sql =
        "SELECT ch.id, ch.account_id, ch.delete_at FROM game_character ch "
            + "JOIN account a ON a.id = ch.account_id "
            + "WHERE LOWER(a.login) = LOWER(?) AND ch.delete_at IS NOT NULL AND trim(ch.delete_at) != ''";
    List<ExpiredRow> expired = new ArrayList<>();
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, normalizeLogin(login));
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          String rawDeleteAt = rows.getString(3);
          if (!LocalDateTime.parse(rawDeleteAt).isAfter(now)) {
            expired.add(new ExpiredRow(rows.getLong(1), rows.getLong(2), rawDeleteAt));
          }
        }
      }
    }
    return expired;
  }

  private static int deleteExpiredRows(
      Connection connection, Statement tx, String login, List<ExpiredRow> expired)
      throws java.sql.SQLException {
    String sql = "DELETE FROM game_character WHERE id = ? AND account_id = ? AND delete_at = ?";
    int deleted = 0;
    try (PreparedStatement delete = connection.prepareStatement(sql)) {
      for (ExpiredRow row : expired) {
        List<String> nonMailEscrows = EscrowGuard.listActiveNonMailEscrowSources(connection, row.id());
        if (!nonMailEscrows.isEmpty()) {
          log.warn(
              "跳过到期角色硬删：账号='{}' characterId={} 存在在途非邮件托管={}",
              login,
              row.id(),
              nonMailEscrows);
          continue;
        }
        deleted += purgeSingleExpiredRow(connection, tx, login, row, delete);
      }
    }
    return deleted;
  }

  private static int purgeSingleExpiredRow(
      Connection connection,
      Statement tx,
      String login,
      ExpiredRow row,
      PreparedStatement delete)
      throws java.sql.SQLException {
    tx.execute("SAVEPOINT sp_purge_char");
    try {
      if (TradeModels.tableExists(connection, "track2_mail")) {
        MailService.returnUnclaimedPlayerMailForCharacter(connection, row.id());
      }
      delete.setLong(1, row.id());
      delete.setLong(2, row.accountId());
      delete.setString(3, row.deleteAt());
      int removed = delete.executeUpdate();
      tx.execute("RELEASE SAVEPOINT sp_purge_char");
      return removed;
    } catch (java.sql.SQLException rowFailure) {
      rollbackRow(tx, rowFailure);
      log.error(
          "到期角色退信清算或物理删除失败，已跳过：账号='{}' characterId={}",
          login,
          row.id(),
          rowFailure);
      return 0;
    }
  }

  private static void rollbackRow(Statement tx, java.sql.SQLException primary)
      throws java.sql.SQLException {
    try {
      tx.execute("ROLLBACK TO SAVEPOINT sp_purge_char");
      tx.execute("RELEASE SAVEPOINT sp_purge_char");
    } catch (java.sql.SQLException suppressed) {
      primary.addSuppressed(suppressed);
      throw primary; // The row may still be partially written: abort the outer transaction.
    }
  }

  private static void rollbackQuietly(Statement tx, Throwable primary) {
    try {
      tx.execute("ROLLBACK");
    } catch (java.sql.SQLException suppressed) {
      primary.addSuppressed(suppressed);
    }
  }

  private record ExpiredRow(long id, long accountId, String deleteAt) {}
}
