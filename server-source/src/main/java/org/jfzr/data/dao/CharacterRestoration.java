// 【模块职责】恢复尚在冷静期且没有活跃重名的角色。
// 【上游入口与下游输出】CharacterDao 按角色 ID 或账号与角色名定位，写回同一行。
// 【线程模型与不变量】写事务内按真实日期比较，截止时刻本身不可恢复。
// 【安全修改指南】按 ID 和按名称都要覆盖临界时间、坏时间和同名角色。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import org.jfzr.data.Database;

/** A character is restorable strictly before its stored deadline, by either public lookup. */
final class CharacterRestoration {
  private static final String BY_ID = """
      SELECT id, delete_at FROM game_character
      WHERE id=? AND delete_at IS NOT NULL AND trim(delete_at) != '' LIMIT 1
      """;
  private static final String BY_NAME = """
      SELECT c.id, c.delete_at FROM game_character c JOIN account a ON a.id=c.account_id
      WHERE a.login=? AND c.name=? AND c.delete_at IS NOT NULL AND trim(c.delete_at) != ''
      LIMIT 1
      """;
  private static final String RESTORE = """
      UPDATE game_character SET delete_at=NULL, updated_at=?
      WHERE id=? AND delete_at=? AND NOT EXISTS (
        SELECT 1 FROM game_character active WHERE LOWER(active.name)=LOWER(game_character.name)
          AND (active.delete_at IS NULL OR trim(active.delete_at)=''))
      """;
  private CharacterRestoration() {}

  static boolean byId(Database db, long id, LocalDateTime now) {
    return restore(db, now, BY_ID, id);
  }

  static boolean byName(Database db, String login, String name, LocalDateTime now) {
    return restore(db, now, BY_NAME, login, name);
  }

  private static boolean restore(Database db, LocalDateTime now, String lookup, Object... keys) {
    try (var connection = db.open(); var tx = connection.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        Pending role = findPending(connection, lookup, keys);
        boolean restored = role != null && role.canRestore(now) && update(connection, role, now);
        tx.execute("COMMIT");
        return restored;
      } catch (SQLException | RuntimeException failure) {
        TransactionRollback.statement(tx, failure);
        throw failure;
      }
    } catch (SQLException failure) {
      if (CharacterDao.isUniqueConstraintViolation(failure)) {
        return false;
      }
      throw new IllegalStateException("撤销角色删除失败", failure);
    }
  }

  private record Pending(long id, String rawDeadline) {
    boolean canRestore(LocalDateTime now) {
      try {
        return LocalDateTime.parse(rawDeadline).isAfter(now);
      } catch (DateTimeParseException invalidStoredDeadline) {
        return false;
      }
    }
  }

  private static Pending findPending(Connection connection, String sql, Object[] keys)
      throws SQLException {
    try (var query = connection.prepareStatement(sql)) {
      for (int index = 0; index < keys.length; index++) {
        query.setObject(index + 1, keys[index]);
      }
      try (var row = query.executeQuery()) {
        return row.next() ? new Pending(row.getLong(1), row.getString(2)) : null;
      }
    }
  }

  private static boolean update(Connection connection, Pending role, LocalDateTime now)
      throws SQLException {
    try (var update = connection.prepareStatement(RESTORE)) {
      update.setString(1, now.toString());
      update.setLong(2, role.id());
      update.setString(3, role.rawDeadline());
      return update.executeUpdate() == 1;
    }
  }
}
