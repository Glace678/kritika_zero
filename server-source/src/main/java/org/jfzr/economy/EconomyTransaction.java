package org.jfzr.economy;

import java.sql.*;
import org.jfzr.data.Database;

/** Command is evaluated after SQLite has granted the write reservation. No network IO here. */
final class EconomyTransaction {
  interface Work<T> {
    T run(Connection connection) throws Exception;
  }

  static <T> T write(Database db, Work<T> work) throws Exception {
    try (Connection connection = db.open();
        Statement tx = connection.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      return commitOrRollback(connection, tx, work);
    }
  }

  private static <T> T commitOrRollback(Connection connection, Statement tx, Work<T> work)
      throws Exception {
    try {
      T result = work.run(connection);
      tx.execute("COMMIT");
      return result;
    } catch (Exception | Error original) {
      try {
        tx.execute("ROLLBACK");
      } catch (SQLException rollback) {
        original.addSuppressed(rollback);
      }
      throw original;
    }
  }

  static long wallet(Connection connection, long owner) throws SQLException {
    try (PreparedStatement findGameCharacter =
        connection.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      findGameCharacter.setLong(1, owner);
      try (ResultSet rows = findGameCharacter.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown role");
        }
        return rows.getLong(1);
      }
    }
  }

  static long gold(Connection connection, long owner, long delta) throws SQLException {
    long old = wallet(connection, owner), next = Math.addExact(old, delta);
    if (next < 0 || next > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("Insufficient gold or wallet limit");
    }

    try (var updateGameCharacter =
        connection.prepareStatement("UPDATE game_character SET gold=? WHERE id=? AND gold=?")) {
      updateGameCharacter.setLong(1, next);
      updateGameCharacter.setLong(2, owner);
      updateGameCharacter.setLong(3, old);
      if (updateGameCharacter.executeUpdate() != 1) {
        throw new SQLException("Wallet not updated");
      }
    }
    return next;
  }

  static int change(Connection connection, String sql, Object... args) throws SQLException {
    try (var statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        statement.setObject(i + 1, args[i]);
      }
      return statement.executeUpdate();
    }
  }

  static long lastId(Connection connection) throws SQLException {
    try (var statement = connection.createStatement();
        var rs = statement.executeQuery("SELECT last_insert_rowid()")) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private EconomyTransaction() {}
}
